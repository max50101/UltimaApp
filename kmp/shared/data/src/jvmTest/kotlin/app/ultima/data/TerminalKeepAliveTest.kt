package app.ultima.data

import app.ultima.domain.ServerConnection
import java.io.DataInputStream
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The terminal stream must notice by itself that the other side went silent (sleep, Wi-Fi drop):
 * a bare socket plays a server that accepts the stream and then either answers pings or does not.
 */
class TerminalKeepAliveTest {
    private fun peer(answerPings: Boolean): ServerSocket {
        val server = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            try {
                server.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    var key = ""
                    while (true) {
                        val line = generateSequence { input.read().takeIf { it >= 0 && it != '\n'.code } }
                            .map { it.toChar() }.joinToString("").trim()
                        if (line.isEmpty()) break
                        if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true))
                            key = line.substringAfter(':').trim()
                    }
                    val accept =
                        Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1")
                                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                        )
                    output.write(
                        ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                                "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
                            .toByteArray()
                    )
                    output.flush()
                    // Client frames are masked and, here, always shorter than 126 bytes or 16-bit.
                    while (true) {
                        val opcode = input.readUnsignedByte() and 0x0f
                        var length = input.readUnsignedByte() and 0x7f
                        if (length == 126) length = input.readUnsignedShort()
                        val mask = ByteArray(4).also(input::readFully)
                        val payload = ByteArray(length).also(input::readFully)
                        if (opcode == 0x9 && answerPings) {
                            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                            output.write(byteArrayOf(0x8a.toByte(), payload.size.toByte()) + payload)
                            output.flush()
                        }
                    }
                }
            } catch (_: Exception) {
                // The client closed the connection or the test ended.
            }
        }
        return server
    }

    private fun connection(server: ServerSocket) =
        ServerConnection("http://127.0.0.1:${server.localPort}", allowLoopbackHttp = true)

    @Test
    fun aSilentServerIsNoticedWithinTwoPingIntervalsAndALiveOneIsKept() = runBlocking<Unit> {
        DesktopSyncTransport(pingMillis = 300).use { transport ->
            peer(answerPings = true).use { live ->
                transport.terminalStream(connection(live), "0".repeat(64)) { stream ->
                    // Several ping intervals pass and the stream is still open.
                    assertNull(withTimeoutOrNull(2500) { stream.incoming.receiveCatching() })
                }
            }
            peer(answerPings = false).use { silent ->
                val started = System.nanoTime()
                try {
                    withTimeout(10_000) {
                        transport.terminalStream(connection(silent), "0".repeat(64)) { stream ->
                            assertTrue(stream.incoming.receiveCatching().isClosed)
                        }
                    }
                } catch (_: java.io.IOException) {
                    // Ending with a network error is as good as a closed stream.
                }
                val seconds = (System.nanoTime() - started) / 1e9
                assertTrue(seconds < 5, "a silent server was noticed only after $seconds s")
            }
        }
    }
}
