package app.ultima.data

import app.ultima.domain.*
import app.ultima.server.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway

/** The connection link of ADR-030 against the real server; the pairing endpoints are unchanged. */
class PairingLinkFlowTest {
    @Test
    fun automaticRoutePrefersVerifiedLanAndHonorsCancellation() = runBlocking<Unit> {
        DesktopSyncTransport().use { transport ->
            val bridge = "10.8.1.2"
            val probes = mutableListOf<String>()
            assertEquals("", transport.verifiedRoute(bridge) { probes.add(it) })
            assertEquals(listOf(""), probes)
            assertEquals(bridge, transport.verifiedRoute(bridge) {
                if (it.isEmpty()) throw java.security.cert.CertificateException()
                it == bridge
            })
            assertNull(transport.verifiedRoute(bridge) { false })
            assertFailsWith<kotlinx.coroutines.CancellationException> {
                transport.verifiedRoute(bridge) { throw kotlinx.coroutines.CancellationException() }
            }
        }
    }

    @Test
    fun privateVpnRouteIsScopedToThePairedCertificateAndCanBeClearedOffline() = runBlocking<Unit> {
        val pin = "ab".repeat(32)
        val server = ServerConnection("https://192.168.1.2:8443", pin)
        DesktopSyncTransport().use { transport ->
            transport.restoreVpn(pin, "10.8.1.2")
            assertEquals("10.8.1.2", transport.vpnAddress(server))
            assertEquals("", transport.vpnAddress(server.copy(certificatePin = "cd".repeat(32))))
            assertNull(transport.vpnAddress(server.copy(certificatePin = "")))
            assertNull(transport.vpnAddress(server.copy(endpoint = "https://example.org")))
            for (bad in listOf("127.0.0.1", "169.254.1.2", "8.8.8.8", "example.org", "10.8.1.2:8443", "10.0.0.256")) {
                assertFailsWith<SyncFailure> {
                    transport.configureVpn(server, bad) { _, _ -> fail("Invalid route was saved") }
                }
                assertEquals("10.8.1.2", transport.vpnAddress(server))
            }
            transport.configureVpn(server, "") { key, ip ->
                assertEquals(pin, key)
                assertEquals("", ip)
            }
            assertEquals("", transport.vpnAddress(server))
        }
    }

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
        val driver = openDesktopDatabase(Files.createTempDirectory("ultima-link-").resolve("ultima.db"))
        val sync =
            SqlServerSync(driver, Dispatchers.IO.limitedParallelism(1), transport, Vault(), System::currentTimeMillis)

        override fun close() = driver.close()
    }

    @Test
    fun aLinkFromAConnectedDeviceJoinsOnceAfterApprovalAndSaysWhyOtherwise() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "link_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            val connection =
                ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                Client(transport).use { first ->
                    Client(transport).use { second ->
                        Client(transport).use { third ->
                            assertTrue(first.sync.pair(connection, IdentityService(store).bootstrap("Personal").code, "Desktop", true, false))
                            // What "Add a device" shows: built only from what the paired device knows.
                            val text = PairingLink(first.sync.status().account!!.connection, first.sync.createPairing()).encode()

                            val link = PairingLink.parse(text)
                            val target = link.connection.copy(allowLoopbackHttp = true)
                            assertFalse(second.sync.pair(target, link.code, "Laptop", true, true))
                            assertEquals("Laptop", first.sync.devices().second.single().deviceName)
                            first.sync.confirmPairing(first.sync.devices().second.single().id)
                            assertTrue(second.sync.pair(target, link.code, "Laptop", true, true))
                            assertTrue(second.sync.status().connected)

                            // The same link cannot bring in a second device, and the reason is said.
                            val reused = assertFailsWith<SyncFailure> { third.sync.pair(target, link.code, "Stranger", true, true) }
                            assertContains(reused.message.orEmpty(), "invalid, already used or expired")
                            val unknown = assertFailsWith<SyncFailure> { third.sync.pair(target, "0".repeat(64), "Stranger", true, true) }
                            assertContains(unknown.message.orEmpty(), "invalid, already used or expired")

                            // A link for another server never retargets a workspace that is already linked.
                            val elsewhere = PairingLink.parse(PairingLink(ServerConnection("https://other.example"), "ab".repeat(32)).encode())
                            val refused = assertFailsWith<SyncFailure> { second.sync.pair(elsewhere.connection, elsewhere.code, "Laptop", true, true) }
                            assertContains(refused.message.orEmpty(), "another server")
                        }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }
}
