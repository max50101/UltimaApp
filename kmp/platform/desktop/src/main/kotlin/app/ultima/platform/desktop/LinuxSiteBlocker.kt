package app.ultima.platform.desktop

import app.ultima.domain.FocusApplication
import app.ultima.domain.FocusFailure
import app.ultima.domain.focusSiteDomain
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit

internal data class ProxySetting(val mode: String, val autoconfigUrl: String)

/** The current user's desktop proxy setting; no root and no system file is involved. */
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

/**
 * Blocks catalogued and user-entered websites for the current user by pointing the desktop proxy setting at
 * a generated auto-config script that sends those domains to a dead local proxy. Voluntary and best
 * effort: it covers browsers that follow the system proxy setting and is never applied over a proxy
 * the user configured. The setting outlives a crash until [release] runs on the next start.
 */
internal class LinuxSiteBlocker(
    private val settings: ProxySettings,
    private val desktop: String,
    private val sandboxed: Boolean,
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

    private fun supported() =
        !sandboxed && desktop.split(':').any { it in setOf("GNOME", "Pantheon") }

    fun capability(): List<FocusApplication> {
        val current = if (supported()) settings.read() else null
        val available = current != null && (free(current) || ours(current))
        val detail =
            when {
                available ->
                    "Blocked in browsers that follow the system proxy setting; other apps and a VPN are not covered."
                current != null -> "Unavailable: a system proxy is already configured."
                else -> "Unavailable: requires a GNOME or Pantheon session with gsettings."
            }
        return catalog.keys.map {
            FocusApplication(it, "${names.getValue(it)} (website)", available, detail)
        }
    }

    /** Returns null when the selected sites are blocked, or the reason they are not. */
    fun apply(selected: Set<String>): String? {
        if (!supported()) return "Website blocking is unavailable on this configuration."
        val wanted = ProxySetting("auto", url(selected))
        val timestamp = now()
        if (applied == wanted.autoconfigUrl && timestamp - lastCheck in 0 until RECHECK_NANOS)
            return null
        val current = settings.read() ?: return "Website blocking is unavailable: gsettings failed."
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
        if (!supported()) return
        val current = settings.read() ?: return
        if (ours(current) && !settings.write(ProxySetting("none", "")))
            throw FocusFailure(
                "Could not remove the website block. Set the system network proxy to None."
            )
        released = true
    }

    private fun free(setting: ProxySetting) =
        setting.mode == "none" && setting.autoconfigUrl.isEmpty()

    private fun ours(setting: ProxySetting): Boolean =
        setting.autoconfigUrl.startsWith(PREFIX) &&
            try {
                String(Base64.getDecoder().decode(setting.autoconfigUrl.removePrefix(PREFIX)))
                    .startsWith(MARKER)
            } catch (_: IllegalArgumentException) {
                false
            }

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
        // Chrome ignored a file:// script from this setting in the 2026-11-21 test; data: works.
        const val PREFIX = "data:application/x-ns-proxy-autoconfig;base64,"
        const val MARKER = "// Ultima focus"
        const val RECHECK_NANOS = 5_000_000_000L
    }
}
