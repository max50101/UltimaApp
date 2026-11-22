package app.ultima.data

import app.ultima.domain.*
import app.ultima.server.foundation
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.*

class DesktopTlsTest {
    @Test fun pinnedCertificateRetainsHostnameAndExpiryChecks() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("ultima-tls-test-")
        val file = directory.resolve("keys.p12")
        val password = UUID.randomUUID().toString()
        val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "ultima", "-keyalg", "RSA", "-keystore", file.toString(), "-storetype", "PKCS12",
            "-storepass:env", "ULTIMA_TEST_STOREPASS", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "1")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment()["ULTIMA_TEST_STOREPASS"] = password }.start()
        assertTrue(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        val keys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, password.toCharArray()) } }
        val pin = MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("ultima").encoded).joinToString("") { "%02x".format(it) }
        val server = embeddedServer(Netty, environment = applicationEnvironment(), configure = {
            sslConnector(keys, "ultima", { password.toCharArray() }, { password.toCharArray() }) { host = "127.0.0.1"; port = 0 }
        }) { foundation() }.start()
        try {
            val port = server.engine.resolvedConnectors().first().port
            DesktopSyncTransport().use { client ->
                val trusted = ServerConnection("https://localhost:$port", pin)
                // Route is deliberately absent. Reaching HTTP 404 proves the pinned TLS handshake succeeded.
                assertEquals(404, assertFailsWith<TransportFailure> { client.identity(trusted, "test") }.status)
                assertFails { client.identity(trusted.copy(certificatePin = "0".repeat(64)), "test") }
                assertFails { client.identity(trusted.copy(endpoint = "https://127.0.0.1:$port"), "test") }
                assertFails { client.identity(trusted.copy(certificatePin = ""), "test") }
            }
        } finally { server.stop(0, 1000) }
    }
}
