package app.ultima.platform.desktop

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
internal class TerminalAppCommands {
    @Volatile var directory: String? = null
        private set

    suspend fun serve(handle: suspend (String) -> String) = withContext(Dispatchers.IO) {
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
                    Files.setPosixFilePermissions(Files.writeString(cli, CLIENT), mode)
                    directory = dir.toString()
                    while (isActive) {
                        runInterruptible { server.accept() }.use clientSession@{ client ->
                            try {
                                client.configureBlocking(false)
                                val command = readCommand(client) ?: return@clientSession
                                val response = ByteBuffer.wrap((handle(command) + "\n").encodeToByteArray())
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
        val bytes = ByteBuffer.allocate(64)
        while (bytes.hasRemaining()) {
            val n = client.read(bytes)
            if (n < 0) return@withTimeoutOrNull bytes.array().decodeToString(0, bytes.position())
            if (n == 0) delay(10)
        }
        null
    }

    private companion object {
        const val CLIENT = """#!/usr/bin/python3 -I
import os, socket, sys
args = sys.argv[1:]
if args not in (['apps'], ['stop']) and not (len(args) == 2 and args[0] == 'open' and args[1] in ('telegram','chrome','chromium','studio')):
    sys.exit('Usage: ultima apps | ultima open telegram|chrome|chromium|studio | ultima stop')
try:
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(50)
        client.connect(os.path.join(os.path.dirname(os.path.realpath(__file__)), 'commands.sock'))
        client.sendall(' '.join(args).encode())
        client.shutdown(socket.SHUT_WR)
        reply = client.makefile().read(4096)
        if not reply:
            sys.exit('Ultima did not answer.')
        print(reply, end='')
        if args[0] == 'open' and not reply.startswith('Sharing '):
            sys.exit(1)
except OSError:
    sys.exit('Ultima session unavailable. Open a new Ultima terminal.')
"""
    }
}
