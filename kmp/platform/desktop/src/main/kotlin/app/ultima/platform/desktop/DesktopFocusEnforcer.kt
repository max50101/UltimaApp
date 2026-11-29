package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Routes each selected distraction to the adapter for its kind: closed applications or websites.
 * With [sitesOnly] the platform closes no applications (macOS, ADR-037): application targets are
 * ignored, and a rule protects only when it names a website.
 */
class DesktopFocusEnforcer
internal constructor(
    private val apps: FocusEnforcer,
    private val sites: SiteBlocker,
    private val sitesOnly: Boolean = false,
) : FocusEnforcer {
    constructor(directory: Path) : this(directory, System.getProperty("os.name").orEmpty().startsWith("Mac"))

    private constructor(
        directory: Path,
        mac: Boolean,
    ) : this(
        if (mac) NoApplications else LinuxFocusEnforcer(directory),
        if (mac) SiteBlocker(MacProxySettings(), true, SiteBlockerTexts.MAC)
        else
            SiteBlocker(
                GnomeProxySettings(),
                gnomeSession(
                    System.getenv("XDG_CURRENT_DESKTOP").orEmpty(),
                    System.getenv("FLATPAK_ID") != null || System.getenv("SNAP") != null,
                ),
                SiteBlockerTexts.LINUX,
            ),
        mac,
    )

    override suspend fun capability() = merge(apps.capability())

    override suspend fun refreshCapability() = merge(apps.refreshCapability())

    private suspend fun merge(capability: FocusCapability): FocusCapability {
        val websites = withContext(Dispatchers.IO) { sites.capability() }
        val available = websites.any { it.available }
        return FocusCapability(
            if (sitesOnly) available else capability.available || available,
            if (sitesOnly) websites else capability.applications + websites,
            if (!sitesOnly) capability.message
            else if (available) "$SITES_ONLY Ultima must remain open for a release to remove the block."
            else "${websites.firstOrNull()?.detail.orEmpty()} $APPS_NOT_CLOSED".trim(),
            websites = available,
            closesApplications = !sitesOnly,
        )
    }

    override suspend fun apply(appIds: Set<String>): FocusEnforcement {
        val (selectedSites, selectedApps) = appIds.partition(sites::handles).let {
            it.first.toSet() to it.second.toSet()
        }
        val failure =
            withContext(Dispatchers.IO) {
                if (selectedSites.isEmpty()) null.also { sites.release() }
                else sites.apply(selectedSites)
            }
        if (failure != null) {
            release()
            return FocusEnforcement(false, 0, failure)
        }
        if (sitesOnly)
            return when {
                selectedSites.isEmpty() ->
                    FocusEnforcement(false, 0, "This rule names no website. $APPS_NOT_CLOSED")
                selectedApps.isEmpty() -> FocusEnforcement(true, selectedSites.size, SITES_BLOCKED)
                else ->
                    FocusEnforcement(true, selectedSites.size, "$SITES_BLOCKED $APPS_NOT_CLOSED")
            }
        if (selectedApps.isEmpty()) {
            apps.release()
            return FocusEnforcement(true, selectedSites.size, SITES_BLOCKED)
        }
        val result = apps.apply(selectedApps)
        if (!result.available) {
            withContext(Dispatchers.IO) { sites.release() }
            return result
        }
        return if (selectedSites.isEmpty()) result
        else
            result.copy(
                keptClosed = result.keptClosed + selectedSites.size,
                message = "${result.message} $SITES_BLOCKED",
            )
    }

    override suspend fun gameRunning(appIds: Set<String>): Boolean {
        val selectedApps = appIds.filterNot(sites::handles).toSet()
        return selectedApps.isNotEmpty() && apps.gameRunning(selectedApps)
    }

    override suspend fun release() {
        try {
            apps.release()
        } finally {
            withContext(Dispatchers.IO) { sites.release() }
        }
    }

    private companion object {
        const val SITES_BLOCKED =
            "Selected websites are blocked in browsers that follow the system proxy."
        const val APPS_NOT_CLOSED = "Applications are not closed on this device."
        const val SITES_ONLY =
            "This device blocks websites in browsers that follow the system proxy setting; it does not close applications."
    }
}

/** The application side of a platform where nothing is closed. */
private object NoApplications : FocusEnforcer {
    override suspend fun capability() = FocusCapability(false, emptyList(), "")

    override suspend fun apply(appIds: Set<String>) = FocusEnforcement(false, 0, "")

    override suspend fun gameRunning(appIds: Set<String>) = false

    override suspend fun release() {}
}
