package app.ultima.data

import app.ultima.domain.*
import app.ultima.server.*
import app.ultima.protocol.AccountJoinPoll
import app.ultima.protocol.AccountJoinStatus
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway

/**
 * Joining an account by its ID (ADR-032) with two real clients against the real server over TLS.
 * The new device records the certificate on its first call; both devices must show the same code.
 */
class AccountJoinFlowTest {
    private class Vault : CredentialStore {
        val values = mutableMapOf<String, String>()

        override suspend fun read(key: String) = values[key]

        override suspend fun write(key: String, credential: String): Boolean {
            values[key] = credential
            return true
        }

        override suspend fun remove(key: String) = values.remove(key) != null
    }

    private class Client(transport: SyncTransport) : AutoCloseable {
        val driver = openDesktopDatabase(Files.createTempDirectory("ultima-join-").resolve("ultima.db"))
        val sync =
            SqlServerSync(
                driver,
                Dispatchers.IO.limitedParallelism(1),
                transport,
                Vault(),
                System::currentTimeMillis,
                joinRandom = { size -> ByteArray(size).also(SecureRandom()::nextBytes) },
            )

        override fun close() = driver.close()
    }

    @Test
    fun aDeviceJoinsByAccountIdAfterBothShowTheSameCodeAndAllowAndOnlyThen() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "join_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val (keys, storePassword, pin) = certificate()
        val server =
            embeddedServer(Netty, environment = applicationEnvironment(), configure = {
                sslConnector(keys, "ultima", { storePassword }, { storePassword }) {
                    host = "127.0.0.1"
                    port = 0
                }
            }) { foundation(store) }.start()
        try {
            val endpoint = "https://localhost:${server.engine.resolvedConnectors().first().port}"
            DesktopSyncTransport().use { transport ->
                Client(transport).use { first ->
                    Client(transport).use { laptop ->
                        Client(transport).use { stranger ->
                            assertTrue(first.sync.pair(ServerConnection(endpoint, pin), IdentityService(store).bootstrap("Personal").code, "Desktop", true, false))
                            val number = DriverManager.getConnection(url, user, password).use { sql ->
                                sql.createStatement().executeQuery("SELECT number FROM $schema.account").use { it.next(); it.getString(1) }
                            }
                            val accountId = AccountId(number)
                            // The connected device learns the number from the server, to show it.
                            assertEquals(accountId, first.sync.status().accountNumber)

                            // Without consent to link local records nothing is sent; plain HTTP is refused.
                            assertFailsWith<SyncFailure> { laptop.sync.startJoin(endpoint, accountId, "Laptop", false, true) }
                            assertFailsWith<SyncFailure> { laptop.sync.startJoin("http://127.0.0.1:1", accountId, "Laptop", true, true) }

                            val started = laptop.sync.startJoin(endpoint, accountId, "Laptop", true, true)
                            assertEquals(JoinRequestState.WAITING_FOR_APPROVER, started.state)
                            assertNull(started.code)
                            // Nothing to reveal before the connected device answered.
                            assertEquals(JoinRequestState.WAITING_FOR_APPROVER, laptop.sync.advanceJoin().state)

                            val answered = first.sync.joinRequests().single()
                            assertEquals("Laptop", answered.deviceName)
                            assertNull(answered.code)
                            // Allow is refused while this device has not computed the code.
                            assertFailsWith<SyncFailure> { first.sync.allowJoin(answered.id) }

                            val shown = laptop.sync.advanceJoin()
                            assertEquals(JoinRequestState.READY_TO_COMPARE, shown.state)
                            val code = assertNotNull(shown.code)
                            assertTrue(Regex("[0-9]{6}").matches(code))
                            val compare = first.sync.joinRequests().single()
                            assertEquals(code, compare.code)
                            assertFalse(laptop.sync.status().connected)

                            first.sync.allowJoin(compare.id)
                            val joined = laptop.sync.advanceJoin()
                            assertEquals(JoinRequestState.ALLOWED, joined.state)
                            val status = laptop.sync.status()
                            assertTrue(status.connected)
                            val account = assertNotNull(status.account)
                            assertEquals(first.sync.status().account!!.accountId, account.accountId)
                            // The workspace pins the certificate the join request was sent over.
                            assertEquals(pin, account.connection.certificatePin)
                            assertEquals(accountId, status.accountNumber)
                            assertTrue(first.sync.devices().first.any { it.name == "Laptop" })
                            assertTrue(first.sync.joinRequests().isEmpty())
                            assertFailsWith<SyncFailure> { laptop.sync.advanceJoin() }

                            // A declined request ends on the new device and issues nothing.
                            stranger.sync.startJoin(endpoint, accountId, "Stranger", true, true)
                            val unwanted = first.sync.joinRequests().single()
                            first.sync.declineJoin(unwanted.id)
                            assertEquals(JoinRequestState.DECLINED, stranger.sync.advanceJoin().state)
                            assertFalse(stranger.sync.status().connected)
                            assertFailsWith<SyncFailure> { stranger.sync.advanceJoin() }

                            // A number without an account waits like a real one and never connects.
                            stranger.sync.startJoin(endpoint, AccountId(if (number == "000000001") "000000002" else "000000001"), "Stranger", true, true)
                            assertEquals(JoinRequestState.WAITING_FOR_APPROVER, stranger.sync.advanceJoin().state)
                            assertTrue(first.sync.joinRequests().isEmpty())
                            stranger.sync.cancelJoin()
                            assertFailsWith<SyncFailure> { stranger.sync.advanceJoin() }
                        }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    /**
     * What a false server can do between the new device and the real server (plan step 4). The new
     * device talks to a server with another certificate that relays every call to the real one;
     * the connected device talks to the real server. The user sees different codes and declines.
     */
    private enum class Attack {
        /** Relays every call unchanged. */
        RELAY,

        /**
         * Tries to learn the new device's value before the connected device answers: it invents
         * an answer of its own, takes the reveal, and passes it on only once the real answer exists.
         * It always shows the new device its invented answer.
         */
        EARLY_ANSWER,
    }

    @Test
    fun aFalseServerThatRelaysEverythingGetsDifferentCodesAndNoCredential() = falseServer(Attack.RELAY)

    @Test
    fun aFalseServerThatInventsTheAnswerFirstGetsDifferentCodesAndNoCredential() = falseServer(Attack.EARLY_ANSWER)

    private fun falseServer(attack: Attack) = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "join_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val (keys, storePassword, pin) = certificate()
        val (falseKeys, falsePassword, falsePin) = certificate()
        assertNotEquals(pin, falsePin)
        // The real server, with a plain loopback connector only the false server uses to relay.
        val server =
            embeddedServer(Netty, environment = applicationEnvironment(), configure = {
                sslConnector(keys, "ultima", { storePassword }, { storePassword }) {
                    host = "127.0.0.1"
                    port = 0
                }
                connector {
                    host = "127.0.0.1"
                    port = 0
                }
            }) { foundation(store) }.start()
        val connectors = server.engine.resolvedConnectors()
        val upstream = "http://127.0.0.1:" + connectors.first { it.type == ConnectorType.HTTP }.port
        val relay = FalseServer(upstream, attack)
        val impostor =
            embeddedServer(Netty, environment = applicationEnvironment(), configure = {
                sslConnector(falseKeys, "ultima", { falsePassword }, { falsePassword }) {
                    host = "127.0.0.1"
                    port = 0
                }
            }) { routing { route("{...}") { handle { relay.handle(call) } } } }.start()
        try {
            val real = "https://localhost:" + connectors.first { it.type == ConnectorType.HTTPS }.port
            val fake = "https://localhost:" + impostor.engine.resolvedConnectors().first().port
            DesktopSyncTransport().use { transport ->
                Client(transport).use { first ->
                    Client(transport).use { laptop ->
                        assertTrue(first.sync.pair(ServerConnection(real, pin), IdentityService(store).bootstrap("Personal").code, "Desktop", true, false))
                        val number = DriverManager.getConnection(url, user, password).use { sql ->
                            sql.createStatement().executeQuery("SELECT number FROM $schema.account").use { it.next(); it.getString(1) }
                        }

                        laptop.sync.startJoin(fake, AccountId(number), "Laptop", true, true)
                        var shown: JoinProgress? = null
                        var compare: JoinApproval? = null
                        // Both sides check every few seconds in any order; a few rounds settle it.
                        repeat(4) {
                            shown = laptop.sync.advanceJoin()
                            compare = first.sync.joinRequests().singleOrNull()
                        }
                        val laptopCode = assertNotNull(shown?.code)
                        val approval = assertNotNull(compare)
                        val desktopCode = assertNotNull(approval.code, "The connected device verified the reveal and shows its code")
                        // Equal only by chance, one in a million.
                        assertNotEquals(desktopCode, laptopCode)

                        // The user sees two different codes and declines.
                        first.sync.declineJoin(approval.id)
                        assertEquals(JoinRequestState.DECLINED, laptop.sync.advanceJoin().state)
                        assertFalse(laptop.sync.status().connected)
                        assertNull(laptop.sync.status().account)
                        assertTrue(first.sync.devices().first.none { it.name == "Laptop" })
                        assertNull(relay.credentialSeen, "No credential passed the false server")
                    }
                }
            }
        } finally {
            impostor.stop(0, 1000)
            server.stop(0, 1000)
        }
    }

    /** Relays calls to [upstream] and applies [attack] to the new device's join calls. */
    private class FalseServer(private val upstream: String, private val attack: Attack) {
        private val http = HttpClient.newHttpClient()
        private val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
        private val invented = ByteArray(JoinCheck.VALUE_BYTES).also(SecureRandom()::nextBytes).hex()
        private var heldReveal: String? = null
        var credentialSeen: String? = null

        suspend fun handle(call: ApplicationCall) {
            val path = call.request.uri
            val body = call.receiveText()
            val (status, reply) =
                when {
                    attack == Attack.EARLY_ANSWER && path == "/v1/join/reveal" -> {
                        heldReveal = body
                        200 to fake(body, JoinRequestState.READY_TO_COMPARE)
                    }
                    attack == Attack.EARLY_ANSWER && path == "/v1/join/status" -> earlyStatus(call, body)
                    else -> forward(call, path, body)
                }
            if (path == "/v1/join/status" && status == 200)
                json.decodeFromString<AccountJoinStatus>(reply).credential?.let { credentialSeen = it }
            if (status == 204) call.respond(HttpStatusCode.NoContent)
            else call.respondText(reply, ContentType.Application.Json, HttpStatusCode.fromValue(status))
        }

        private suspend fun earlyStatus(call: ApplicationCall, body: String): Pair<Int, String> {
            var (status, reply) = forward(call, "/v1/join/status", body)
            if (status != 200) return status to reply
            var real = json.decodeFromString<AccountJoinStatus>(reply)
            val held = heldReveal
            if (held == null && real.state == JoinRequestState.WAITING_FOR_APPROVER.name)
                return 200 to fake(body, JoinRequestState.WAITING_FOR_REVEAL)
            if (held != null && real.state == JoinRequestState.WAITING_FOR_REVEAL.name) {
                val revealed = forward(call, "/v1/join/reveal", held)
                if (revealed.first != 200) return revealed
                real = json.decodeFromString(revealed.second)
            }
            if (held != null && real.state == JoinRequestState.WAITING_FOR_APPROVER.name)
                return 200 to fake(body, JoinRequestState.READY_TO_COMPARE)
            // Keep showing the invented answer, or the new device notices the change.
            return 200 to json.encodeToString(real.copy(approverValue = invented))
        }

        private fun fake(body: String, state: JoinRequestState): String {
            json.decodeFromString<AccountJoinPoll>(body)
            return json.encodeToString(
                AccountJoinStatus(state.name, System.currentTimeMillis() + 60_000, approverValue = invented)
            )
        }

        private suspend fun forward(call: ApplicationCall, path: String, body: String): Pair<Int, String> {
            val request =
                HttpRequest.newBuilder(URI(upstream + path))
                    .method(
                        call.request.httpMethod.value,
                        if (call.request.httpMethod == HttpMethod.Get) HttpRequest.BodyPublishers.noBody()
                        else HttpRequest.BodyPublishers.ofString(body),
                    )
                    .header("Content-Type", "application/json")
                    .apply { call.request.headers[HttpHeaders.Authorization]?.let { header(HttpHeaders.Authorization, it) } }
                    .build()
            val response = withContext(Dispatchers.IO) { http.send(request, HttpResponse.BodyHandlers.ofString()) }
            return response.statusCode() to response.body()
        }

        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }

    /** A self-signed certificate for `localhost`, as the server's own setup makes one. */
    private fun certificate(): Triple<KeyStore, CharArray, String> {
        val directory = Files.createTempDirectory("ultima-join-tls-")
        val file = directory.resolve("keys.p12")
        val password = UUID.randomUUID().toString()
        val process =
            ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "ultima", "-keyalg", "RSA", "-keystore", file.toString(),
                    "-storetype", "PKCS12", "-storepass:env", "ULTIMA_TEST_STOREPASS",
                    "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "1",
                )
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply { environment()["ULTIMA_TEST_STOREPASS"] = password }
                .start()
        assertTrue(process.waitFor(15, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        val keys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, password.toCharArray()) } }
        val pin = MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("ultima").encoded).joinToString("") { "%02x".format(it) }
        return Triple(keys, password.toCharArray(), pin)
    }
}
