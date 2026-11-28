package app.ultima.server

import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.websocket.*
import java.util.Base64
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.withTimeout
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory

/** The real route, credential check and revocation hook; runs only with the test database. */
class TerminalStreamTest {
    private fun database(): PgStore {
        org.junit.Assume.assumeTrue(
            "Dedicated PostgreSQL test database required",
            System.getenv("ULTIMA_TEST_DATABASE_URL") != null,
        )
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        require(url.startsWith("jdbc:postgresql:"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "test_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        return PgStore(url + if ('?' in url) "&currentSchema=$schema" else "?currentSchema=$schema", user, password)
    }

    private class Device(val id: String, val token: String)

    private fun IdentityService.first(): Pair<Principal, Device> {
        val reply = join(JoinRequest(bootstrap("Account").code, UUID.randomUUID().toString(), "Desktop"))
        val identity = requireNotNull(reply.identity)
        val token = requireNotNull(reply.credential)
        return Principal(UUID.fromString(identity.accountId), UUID.fromString(identity.deviceId), sha256(token)) to
            Device(identity.deviceId, token)
    }

    private fun IdentityService.second(owner: Principal): Device {
        val ticket = createPairing(owner)
        val request = JoinRequest(ticket.code, UUID.randomUUID().toString(), "Laptop")
        join(request)
        confirm(owner, ticket.id)
        return Device(request.deviceId, requireNotNull(join(request).credential))
    }

    private suspend fun DefaultClientWebSocketSession.next(): TerminalFrame =
        withTimeout(10_000) { decodeTerminalFrame((incoming.receive() as Frame.Text).readText()) }

    private suspend fun DefaultClientWebSocketSession.say(frame: TerminalFrame) =
        send(Frame.Text(frame.encode()))

    @Test
    fun credentialsAreCheckedBeforeTheUpgradeAndRevocationEndsALiveStream() = testApplication {
        val store = database()
        val identities = IdentityService(store)
        val (owner, desktop) = identities.first()
        val laptop = identities.second(owner)
        val gone = identities.second(owner)
        identities.revoke(owner, gone.id)
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(logs)
        application { foundation(store) }
        val client = createClient { install(WebSockets) }
        try {
            for (token in listOf(null, "0".repeat(64), gone.token)) {
                // The test client reports only that no socket was opened; the 401 status itself was
                // observed on the real server engine in the spike (terminals-architecture.md).
                assertFails {
                    client.webSocket(TERMINAL_STREAM_PATH, { token?.let { bearerAuth(it) } }) {}
                }
            }
            client.webSocket(TERMINAL_STREAM_PATH, { bearerAuth(desktop.token) }) {
                say(ClientHello(TERMINAL_PROTOCOL_INPUT + 1))
                assertEquals(Failure("unsupported_protocol"), next())
            }

            val secret = "terminal-secret-" + UUID.randomUUID()
            val payload = Base64.getEncoder().encodeToString(secret.toByteArray())
            client.webSocket(TERMINAL_STREAM_PATH, { bearerAuth(desktop.token) }) {
                val source = this
                source.say(ClientHello(TERMINAL_PROTOCOL))
                assertEquals(Hello(TERMINAL_PROTOCOL), source.next())
                assertEquals(Directory(emptyList()), source.next())
                client.webSocket(TERMINAL_STREAM_PATH, { bearerAuth(laptop.token) }) {
                    val viewer = this
                    viewer.say(ClientHello(TERMINAL_PROTOCOL))
                    viewer.next()
                    viewer.next()
                    source.send(Frame.Text("not a frame"))
                    assertEquals(Failure("invalid_frame"), source.next())
                    source.say(Publish("one", "Terminal 1", 80, 24, listOf(laptop.id)))
                    assertEquals(
                        Directory(listOf(TerminalSource(desktop.id, "Desktop", "one", "Terminal 1", 80, 24))),
                        viewer.next(),
                    )
                    assertEquals(Directory(emptyList()), source.next())
                    viewer.say(Attach(desktop.id, "one"))
                    assertEquals(ViewerAttached("one", laptop.id), source.next())
                    source.say(Snapshot("one", laptop.id, 0, 80, 24, payload))
                    source.say(Output("one", secret.length.toLong(), payload))
                    assertEquals(Snapshot("one", laptop.id, 0, 80, 24, payload, desktop.id), viewer.next())
                    assertEquals(Output("one", secret.length.toLong(), payload, desktop.id), viewer.next())

                    // Revoking the viewer over HTTP ends its stream and tells the source.
                    val revoked =
                        client.post("/v1/devices/${laptop.id}/revoke") { bearerAuth(desktop.token) }
                    assertEquals(HttpStatusCode.NoContent, revoked.status)
                    assertEquals(ViewerDetached("one", laptop.id), source.next())
                    assertNotNull(withTimeout(10_000) { viewer.closeReason.await() })
                }
            }
            val logged = logs.list.joinToString("\n") { it.formattedMessage }
            assertFalse(secret in logged || payload in logged)
            assertFalse(desktop.token in logged || laptop.token in logged)
        } finally {
            root.detachAppender(logs)
        }
    }

    @Test
    fun typingPassesTheRealRouteOnlyOnProtocolTwoAndIsNeverLogged() = testApplication {
        val store = database()
        val identities = IdentityService(store)
        val (owner, desktop) = identities.first()
        val laptop = identities.second(owner)
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(logs)
        application { foundation(store) }
        val client = createClient { install(WebSockets) }
        val typed = "echo typed-" + UUID.randomUUID() + "\r"
        val keys = Base64.getEncoder().encodeToString(typed.toByteArray())
        try {
            client.webSocket(TERMINAL_STREAM_PATH, { bearerAuth(desktop.token) }) {
                val source = this
                source.say(ClientHello(TERMINAL_PROTOCOL_INPUT))
                assertEquals(Hello(TERMINAL_PROTOCOL_INPUT), source.next())
                source.next()
                // A protocol 1 viewer is view-only: it is never told it may type, and cannot.
                client.webSocket(TERMINAL_STREAM_PATH, { bearerAuth(laptop.token) }) {
                    val old = this
                    old.say(ClientHello(TERMINAL_PROTOCOL))
                    assertEquals(Hello(TERMINAL_PROTOCOL), old.next())
                    old.next()
                    source.say(Publish("one", "Terminal 1", 80, 24, listOf(laptop.id), input = true))
                    assertEquals(
                        Directory(listOf(TerminalSource(desktop.id, "Desktop", "one", "Terminal 1", 80, 24))),
                        old.next(),
                    )
                    source.next()
                    old.say(Attach(desktop.id, "one"))
                    assertEquals(ViewerAttached("one", laptop.id), source.next())
                    old.say(Input(desktop.id, "one", keys))
                    assertEquals(Failure("invalid_frame"), old.next())
                }
                assertEquals(ViewerDetached("one", laptop.id), source.next())
                client.webSocket(TERMINAL_STREAM_PATH, { bearerAuth(laptop.token) }) {
                    val viewer = this
                    viewer.say(ClientHello(TERMINAL_PROTOCOL_INPUT))
                    assertEquals(Hello(TERMINAL_PROTOCOL_INPUT), viewer.next())
                    assertEquals(
                        Directory(listOf(TerminalSource(desktop.id, "Desktop", "one", "Terminal 1", 80, 24, input = true))),
                        viewer.next(),
                    )
                    viewer.say(Attach(desktop.id, "one"))
                    assertEquals(ViewerAttached("one", laptop.id), source.next())
                    viewer.say(Input(desktop.id, "one", keys))
                    assertEquals(Input(desktop.id, "one", keys, laptop.id), source.next())
                }
            }
            val logged = logs.list.joinToString("\n") { it.formattedMessage }
            assertFalse(typed in logged || keys in logged)
        } finally {
            root.detachAppender(logs)
        }
    }
}
