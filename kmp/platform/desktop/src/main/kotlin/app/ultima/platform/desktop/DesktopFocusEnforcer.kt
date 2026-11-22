package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Routes each selected distraction to the adapter for its kind: closed applications or websites. */
class DesktopFocusEnforcer
internal constructor(private val apps: FocusEnforcer, private val sites: LinuxSiteBlocker) :
    FocusEnforcer {
    constructor(
        directory: Path
    ) : this(
        LinuxFocusEnforcer(directory),
        LinuxSiteBlocker(
            GnomeProxySettings(),
            System.getenv("XDG_CURRENT_DESKTOP").orEmpty(),
            System.getenv("FLATPAK_ID") != null || System.getenv("SNAP") != null,
        ),
    )

    override suspend fun capability() = merge(apps.capability())

    override suspend fun refreshCapability() = merge(apps.refreshCapability())

    private suspend fun merge(capability: FocusCapability): FocusCapability {
        val websites = withContext(Dispatchers.IO) { sites.capability() }
        val available = websites.any { it.available }
        return FocusCapability(
            capability.available || available,
            capability.applications + websites,
            capability.message,
            websites = available,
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
    }
}
