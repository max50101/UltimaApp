package app.ultima.desktop

import app.ultima.domain.ComputerCommand
import app.ultima.domain.ServerConnection
import app.ultima.domain.TerminalHost
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

/** Only the local, pinned server can opt in. Never accept executable names or arguments from a peer. */
internal object LinuxHost {
    private val linux = System.getProperty("os.name") == "Linux"
    private val home = Path.of(System.getProperty("user.home"))
    private val config = home.resolve(".config/ultima")

    suspend fun heartbeat(host: TerminalHost) {
        if (!linux) return
        val runtime = System.getenv("XDG_RUNTIME_DIR")?.let { Path.of(it) } ?: return
        val pid = ProcessHandle.current().pid()
        val sample = runtime.resolve("ultima-host-heartbeat-$pid")
        val tmp = sample.resolveSibling("ultima-host-heartbeat-$pid.tmp")
        try {
            while (currentCoroutineContext().isActive) {
                val count = host.sessions.value.count { it.running }
                withContext(Dispatchers.IO) {
                    try {
                        if (Files.isRegularFile(config.resolve("host-access"))) {
                            Files.writeString(tmp, "$pid ${System.nanoTime() / 1_000_000_000L} $count")
                            Files.move(tmp, sample, StandardCopyOption.ATOMIC_MOVE)
                        } else Files.deleteIfExists(sample)
                    } catch (_: IOException) {
                        // A failed sample must not interrupt the user's session.
                        try { Files.deleteIfExists(sample) } catch (_: IOException) {}
                    }
                }
                delay(12_000)
            }
        } finally {
            // The workspace chooser can remain open without a running terminal worker.
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    Files.deleteIfExists(sample)
                    Files.deleteIfExists(tmp)
                } catch (_: IOException) {}
            }
        }
    }

    suspend fun command(connection: ServerConnection, command: ComputerCommand): String? = withContext(Dispatchers.IO) {
        if (!linux) return@withContext null
        try {
            val registration = Files.readAllLines(config.resolve("lan-host"))
            val pin = connection.certificatePin.replace(":", "").lowercase()
            if (registration.size != 3 || !pin.matches(Regex("[a-f0-9]{64}")) ||
                registration[0] != connection.endpoint || registration[1] != pin ||
                "monitor" !in Files.readAllLines(config.resolve("host-access"))) return@withContext null
            val args = mutableListOf("/usr/bin/python3", "-I", home.resolve(".local/lib/ultima/vpn-watchdog.py").toString())
            if (command == ComputerCommand.STATUS) args.add("--host-report")
            else args.addAll(listOf("--host-action", command.name))
            ensureActive()
            val process = ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                if (!process.waitFor(4, TimeUnit.SECONDS) || process.exitValue() != 0) return@withContext null
                process.inputStream.use { it.readNBytes(512).decodeToString().trim() }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } catch (_: IOException) {
            null
        }
    }
}
