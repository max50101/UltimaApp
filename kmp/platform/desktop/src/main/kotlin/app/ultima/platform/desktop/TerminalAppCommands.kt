package app.ultima.platform.desktop

import app.ultima.domain.TerminalCommands
import app.ultima.domain.TerminalFolder
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.*

/** A private local endpoint for a workspace's shells. No shell text is evaluated by the app. */
class TerminalAppCommands : TerminalCommands {
    var files: TerminalFiles? = null
    var resultDirectory: (String) -> String? = { null }
    @Volatile var directory: String? = null
        private set

    override suspend fun serve(folder: () -> TerminalFolder, handle: suspend (String) -> String) = withContext(Dispatchers.IO) {
        try {
            val mode = PosixFilePermissions.fromString("rwx------")
            val dir = Files.createTempDirectory(Path.of("/tmp"), "ultima-apps-", PosixFilePermissions.asFileAttribute(mode))
            val socket = dir.resolve("commands.sock")
            val cli = dir.resolve("ultima")
            try {
                dir.toFile().deleteOnExit()
                cli.toFile().deleteOnExit()
                socket.toFile().deleteOnExit()
                ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                    server.bind(UnixDomainSocketAddress.of(socket))
                    val script = checkNotNull(TerminalAppCommands::class.java.getResource("ultima.py")).readText()
                    Files.setPosixFilePermissions(Files.writeString(cli, script), mode)
                    directory = dir.toString()
                    while (isActive) {
                        runInterruptible { server.accept() }.use clientSession@{ client ->
                            try {
                                client.configureBlocking(false)
                                val command = readCommand(client) ?: return@clientSession
                                val reply = if (command == "results-skill") {
                                    checkNotNull(TerminalAppCommands::class.java.getResource("SKILL.md")).readText()
                                } else if (command.startsWith("results-directory\t")) {
                                    resultDirectory(command.substringAfter('\t')).orEmpty()
                                } else if (command.startsWith("file\t")) {
                                    files?.execute(folder(), command) ?: "File access unavailable."
                                } else handle(command)
                                val response = ByteBuffer.wrap((reply + "\n").encodeToByteArray())
                                withTimeoutOrNull(1000) {
                                    while (response.hasRemaining()) if (client.write(response) == 0) delay(10)
                                }
                            } catch (_: IOException) {
                                // A terminal closed before the reply.
                            }
                        }
                    }
                }
            } finally {
                directory = null
                Files.deleteIfExists(cli)
                Files.deleteIfExists(socket)
                Files.deleteIfExists(dir)
            }
        } catch (_: IOException) {
            // An unavailable local command helper must not interrupt existing shells.
        }
    }

    private suspend fun readCommand(client: SocketChannel): String? = withTimeoutOrNull(1500) {
        val bytes = ByteBuffer.allocate(16384)
        while (bytes.hasRemaining()) {
            val n = client.read(bytes)
            if (n < 0) return@withTimeoutOrNull bytes.array().decodeToString(0, bytes.position())
            if (n == 0) delay(10)
        }
        null
    }

}
