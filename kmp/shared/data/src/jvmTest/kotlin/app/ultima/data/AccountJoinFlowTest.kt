package app.ultima.data

import app.ultima.domain.*
import app.ultima.server.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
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
