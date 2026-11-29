package app.ultima.platform.desktop

import app.ultima.domain.FocusApplication
import app.ultima.domain.FocusFailure
import app.ultima.domain.focusSiteDomain
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit

internal data class ProxySetting(val mode: String, val autoconfigUrl: String)

/**
 * The desktop proxy setting Ultima may change without root: the current user's on Linux, the
 * Mac's network services on macOS. A setting in mode "none" with no URL is free; any other mode
 * that carries Ultima's own URL is Ultima's, and writing "none" removes only that.
 */
internal interface ProxySettings {
    fun read(): ProxySetting?

    fun write(setting: ProxySetting): Boolean
}

internal class GnomeProxySettings(private val gsettings: Path = Path.of("/usr/bin/gsettings")) :
    ProxySettings {
    private val schema = "org.gnome.system.proxy"

    override fun read(): ProxySetting? {
        val lines = run("list-recursively", schema)?.lines() ?: return null
        fun value(key: String) =
            lines
                .firstOrNull { it.startsWith("$schema $key ") }
                ?.removePrefix("$schema $key ")
                ?.trim()
                ?.removeSurrounding("'")
        return ProxySetting(value("mode") ?: return null, value("autoconfig-url") ?: return null)
    }

    override fun write(setting: ProxySetting): Boolean =
        run("set", schema, "autoconfig-url", setting.autoconfigUrl) != null &&
            run("set", schema, "mode", setting.mode) != null

    private fun run(vararg arguments: String): String? {
        if (!Files.isExecutable(gsettings)) return null
        val process =
            try {
                ProcessBuilder(listOf(gsettings.toString()) + arguments)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            } catch (_: java.io.IOException) {
                return null
            }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor()
            return null
        }
        return output.takeIf { process.exitValue() == 0 }
    }
}

/** What a platform says when its proxy setting cannot be used. */
internal data class SiteBlockerTexts(
    val requires: String,
    val unreadable: String,
    val manualRemoval: String,
) {
    companion object {
        val LINUX =
            SiteBlockerTexts(
                "Unavailable: requires a GNOME or Pantheon session with gsettings.",
                "Website blocking is unavailable: gsettings failed.",
                "Could not remove the website block. Set the system network proxy to None.",
            )
        val MAC =
            SiteBlockerTexts(
                "Unavailable: the network proxy settings of this Mac could not be read.",
                "Website blocking is unavailable: the network proxy settings could not be read.",
                "Could not remove the website block. In System Settings, Network, open the details of each connection and switch off Automatic proxy configuration under Proxies.",
            )
    }
}

/** True on a GNOME or Pantheon session outside a sandbox, where [GnomeProxySettings] applies. */
internal fun gnomeSession(desktop: String, sandboxed: Boolean) =
    !sandboxed && desktop.split(':').any { it in setOf("GNOME", "Pantheon") }

// Chrome ignored a file:// script from this setting in the 2026-11-21 test; data: works.
private const val PREFIX = "data:application/x-ns-proxy-autoconfig;base64,"
private const val MARKER = "// Ultima focus"

/** True for an auto-config URL that Ultima wrote. */
internal fun ultimaProxyUrl(url: String): Boolean =
    url.startsWith(PREFIX) &&
        try {
            String(Base64.getDecoder().decode(url.removePrefix(PREFIX))).startsWith(MARKER)
        } catch (_: IllegalArgumentException) {
            false
        }

/**
 * Blocks catalogued and user-entered websites for the current user by pointing the desktop proxy setting at
 * a generated auto-config script that sends those domains to a dead local proxy. Voluntary and best
 * effort: it covers browsers that follow the system proxy setting and is never applied over a proxy
 * the user configured. The platform supplies the setting ([ProxySettings]) and its wording. The setting outlives a crash until [release] runs on the next start.
 */
internal class SiteBlocker(
    private val settings: ProxySettings,
    private val supported: Boolean,
    private val texts: SiteBlockerTexts,
    private val now: () -> Long = System::nanoTime,
) {
    private val catalog =
        mapOf(
            "twitch" to listOf("twitch.tv", "ttvnw.net", "jtvnw.net"),
            "youtube" to
                listOf(
                    "youtube.com",
                    "youtu.be",
                    "youtube-nocookie.com",
                    "googlevideo.com",
                    "ytimg.com",
                    "youtubei.googleapis.com",
                ),
        )
    private val names = mapOf("twitch" to "Twitch", "youtube" to "YouTube")
    private var applied: String? = null
    private var lastCheck = 0L
    private var released = false

    /** True for ids this adapter blocks: catalogued websites and `site:` targets. */
    fun handles(id: String) = id in catalog || focusSiteDomain(id) != null

    fun capability(): List<FocusApplication> {
        val current = if (supported) settings.read() else null
        val available = current != null && (free(current) || ours(current))
        val detail =
            when {
                available ->
                    "Blocked in browsers that follow the system proxy setting; other apps and a VPN are not covered."
                current != null -> "Unavailable: a system proxy is already configured."
                else -> texts.requires
            }
        return catalog.keys.map {
            FocusApplication(it, "${names.getValue(it)} (website)", available, detail)
        }
    }

    /** Returns null when the selected sites are blocked, or the reason they are not. */
    fun apply(selected: Set<String>): String? {
        if (!supported) return "Website blocking is unavailable on this configuration."
        val wanted = ProxySetting("auto", url(selected))
        val timestamp = now()
        if (applied == wanted.autoconfigUrl && timestamp - lastCheck in 0 until RECHECK_NANOS)
            return null
        val current = settings.read() ?: return texts.unreadable
        if (current != wanted) {
            if (!free(current) && !ours(current))
                return "Website blocking is unavailable: a system proxy is already configured and Ultima does not change it."
            if (!settings.write(wanted))
                return "Website blocking is unavailable: the proxy setting could not be changed."
        }
        applied = wanted.autoconfigUrl
        lastCheck = timestamp
        released = false
        return null
    }

    /** Restores “no proxy”, but only when the current setting is the one Ultima wrote. */
    fun release() {
        if (released) return
        applied = null
        if (!supported) return
        val current = settings.read() ?: return
        if (ours(current) && !settings.write(ProxySetting("none", "")))
            throw FocusFailure(texts.manualRemoval)
        released = true
    }

    private fun free(setting: ProxySetting) =
        setting.mode == "none" && setting.autoconfigUrl.isEmpty()

    private fun ours(setting: ProxySetting): Boolean = ultimaProxyUrl(setting.autoconfigUrl)

    private fun url(selected: Set<String>): String {
        // User-entered domains are re-validated here, so only [a-z0-9.-] reaches the script.
        val domains =
            selected.sorted().flatMap { catalog[it] ?: listOfNotNull(focusSiteDomain(it)) }
        val script =
            """
            $MARKER
            function FindProxyForURL(url, host) {
              var blocked = [${domains.joinToString(",") { "\"$it\"" }}];
              for (var i = 0; i < blocked.length; i++)
                if (host == blocked[i] || dnsDomainIs(host, "." + blocked[i])) return "PROXY 127.0.0.1:9";
              return "DIRECT";
            }
            """
                .trimIndent()
        return PREFIX + Base64.getEncoder().encodeToString(script.toByteArray())
    }

    private companion object {
        const val RECHECK_NANOS = 5_000_000_000L
    }
}
