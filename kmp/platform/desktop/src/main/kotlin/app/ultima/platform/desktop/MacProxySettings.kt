package app.ultima.platform.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The automatic proxy configuration of this Mac's network services, through the `networksetup`
 * tool macOS ships (ADR-037). The setting belongs to the Mac, not to one user. Ultima never asks
 * for an administrator password: a change macOS refuses is reported as failed.
 *
 * All services are read as one setting:
 * - "auto" with Ultima's URL: every active service has it switched on and nothing else is set;
 * - "mixed" with Ultima's URL: some service has it switched on, whatever the others have, so the
 *   block is written again where that is allowed, and release still finds it;
 * - "none": no service has a proxy of any kind;
 * - anything else belongs to the user and is left alone.
 *
 * A read spawns several processes and the focus loop asks every second, so the last answer is
 * kept for a while; every change looks at each service again before touching it.
 */
internal class MacProxySettings(
    private val tool: Path = Path.of("/usr/sbin/networksetup"),
    private val now: () -> Long = System::nanoTime,
) : ProxySettings {
    private var cached: ProxySetting? = null
    private var cachedAt = 0L
    private var refusedAt: Long? = null

    @Synchronized
    override fun read(): ProxySetting? {
        val timestamp = now()
        cached?.let {
            val kept = if (ultimaProxyUrl(it.autoconfigUrl)) BLOCKING_NANOS else IDLE_NANOS
            if (timestamp - cachedAt in 0 until kept) return it
        }
        return load().also {
            cached = it
            cachedAt = timestamp
        }
    }

    /**
     * Blocking succeeds only when every active service reads back with the block. After a try
     * that did not take, blocking is not tried again for a while: the focus loop asks every second
     * and macOS may answer each try with a dialog. Removing the block is never held back.
     */
    @Synchronized
    override fun write(setting: ProxySetting): Boolean {
        cached = null
        if (setting.mode != "auto") return unblock()
        if (!ultimaProxyUrl(setting.autoconfigUrl)) return false
        val timestamp = now()
        refusedAt?.let { if (timestamp - it in 0 until RETRY_NANOS) return false }
        return (block(setting.autoconfigUrl) && load() == setting).also {
            refusedAt = if (it) null else timestamp
        }
    }

    private data class Service(val name: String, val enabled: Boolean)

    private data class Automatic(val on: Boolean, val url: String) {
        val ours get() = on && ultimaProxyUrl(url)

        /** Switched on, or saved and switched off: either way writing would lose it. */
        val users get() = url.isNotEmpty() && !ultimaProxyUrl(url)
    }

    /** Stops at the first service macOS does not change, and never writes over the user's. */
    private fun block(url: String): Boolean {
        for (service in (services() ?: return false).filter { it.enabled }) {
            val automatic = automatic(service.name) ?: return false
            if (automatic.users || (other(service.name) ?: return false)) continue
            if (automatic.on && automatic.url == url) continue
            run("-setautoproxyurl", service.name, url) ?: return false
            run("-setautoproxystate", service.name, "on") ?: return false
        }
        return true
    }

    /** Switches Ultima's block off wherever it is on, also on a service disabled meanwhile. */
    private fun unblock(): Boolean {
        val services = services() ?: return false
        var removed = true
        for (service in services) {
            val automatic = automatic(service.name)
            if (automatic == null) {
                if (service.enabled) removed = false
                continue
            }
            if (!automatic.ours) continue
            run("-setautoproxystate", service.name, "off")
            if (automatic(service.name)?.ours != false) removed = false
        }
        return removed
    }

    private fun load(): ProxySetting? {
        val services = services() ?: return null
        val active = services.filter { it.enabled }
        if (active.isEmpty()) return null
        val automatic = active.map { automatic(it.name) ?: return null }
        val users = automatic.any { it.users } || active.any { other(it.name) ?: return null }
        val ours =
            automatic.firstOrNull { it.ours }?.url
                ?: services.filterNot { it.enabled }.firstNotNullOfOrNull { service ->
                    automatic(service.name)?.takeIf { it.ours }?.url
                }
        return when {
            ours == null -> if (users) ProxySetting("manual", "") else FREE
            !users && automatic.all { it.on && it.url == ours } -> ProxySetting("auto", ours)
            else -> ProxySetting("mixed", ours)
        }
    }

    /** Every service; a disabled one is listed with an asterisk. */
    private fun services(): List<Service>? =
        run("-listallnetworkservices")
            ?.lines()
            ?.drop(1)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.map { Service(it.removePrefix("*"), !it.startsWith("*")) }
            ?.filterNot { it.name.isEmpty() || it.name.startsWith("-") }

    private fun automatic(service: String): Automatic? {
        val fields = fields(run("-getautoproxyurl", service) ?: return null)
        return Automatic(
            on(fields["Enabled"] ?: return null),
            (fields["URL"] ?: return null).takeUnless { it == "(null)" }.orEmpty(),
        )
    }

    /** True when the service has a manual proxy or automatic discovery switched on. */
    private fun other(service: String): Boolean? {
        val discovery = run("-getproxyautodiscovery", service) ?: return null
        if (on(discovery.substringAfterLast(':').trim())) return true
        return listOf("-getwebproxy", "-getsecurewebproxy", "-getsocksfirewallproxy").any {
            on(fields(run(it, service) ?: return null)["Enabled"] ?: return null)
        }
    }

    private fun on(value: String) = value.equals("Yes", true) || value.equals("On", true)

    /** `Name: value` lines; the value of a URL keeps its own colons. */
    private fun fields(output: String): Map<String, String> =
        output.lines().filter { ": " in it || it.endsWith(":") }.associate {
            it.substringBefore(':').trim() to it.substringAfter(':').trim()
        }

    private fun run(vararg arguments: String): String? {
        if (!Files.isExecutable(tool)) return null
        val process =
            try {
                ProcessBuilder(listOf(tool.toString()) + arguments)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            } catch (_: java.io.IOException) {
                return null
            }
        return try {
            process.outputStream.close()
            // Every answer is a few short lines, far below what the pipe holds, so waiting first
            // cannot block the tool and a tool that waits for the user is ended.
            if (!process.waitFor(3, TimeUnit.SECONDS)) return null
            val output =
                process.inputStream.use { it.readNBytes(16_384).toString(Charsets.UTF_8) }
            output.takeIf { process.exitValue() == 0 }
        } catch (_: java.io.IOException) {
            null
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private companion object {
        val FREE = ProxySetting("none", "")
        const val IDLE_NANOS = 30_000_000_000L
        const val BLOCKING_NANOS = 10_000_000_000L
        const val RETRY_NANOS = 60_000_000_000L
    }
}
