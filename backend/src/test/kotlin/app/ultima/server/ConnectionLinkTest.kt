package app.ultima.server

import app.ultima.domain.PairingLink
import app.ultima.domain.SyncFailure
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConnectionLinkTest {
    private val code = "ab".repeat(32)
    private val password = "test-password"

    private fun configuration(vararg extra: Pair<String, String>) =
        ServerConfiguration(
            mapOf(
                "ULTIMA_DATABASE_URL" to "jdbc:postgresql://unused/unused",
                "ULTIMA_DATABASE_USER" to "unused",
                "ULTIMA_DATABASE_PASSWORD" to "unused",
            ) + extra
        )

    /** A key store made the way the LAN profile makes it (backend/scripts/lan-certificate.sh). */
    private fun keyStore(): File {
        val directory = Files.createTempDirectory("ultima-link").toFile().apply { deleteOnExit() }
        val store = File(directory, "server.p12").apply { deleteOnExit() }
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val exit =
            ProcessBuilder(
                    keytool, "-genkeypair", "-alias", "ultima", "-keyalg", "EC",
                    "-groupname", "secp256r1", "-validity", "1", "-dname", "CN=Ultima test",
                    "-ext", "SAN=ip:192.168.0.100", "-storetype", "PKCS12",
                    "-keystore", store.path, "-storepass", password,
                )
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
                .waitFor()
        assertEquals(0, exit)
        return store
    }

    @Test
    fun linkCarriesTheAddressTheServedFingerprintAndTheCode() {
        val store = keyStore()
        val link =
            connectionLink(
                configuration(
                    "ULTIMA_PUBLIC_URL" to "https://192.168.0.100:8443/",
                    "ULTIMA_TLS_KEYSTORE" to store.path,
                    "ULTIMA_TLS_PASSWORD" to password,
                ),
                code,
            )
        val parsed = PairingLink.parse(link!!)
        val certificate =
            KeyStore.getInstance("PKCS12")
                .apply { store.inputStream().use { load(it, password.toCharArray()) } }
                .getCertificate("ultima")
        val expected =
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") {
                "%02x".format(it)
            }
        assertEquals("https://192.168.0.100:8443", parsed.connection.endpoint)
        assertEquals(expected, parsed.connection.certificatePin)
        assertEquals(code, parsed.code)
    }

    @Test
    fun noLinkWithoutAddressOrCertificate() {
        val store = keyStore()
        assertNull(
            connectionLink(
                configuration("ULTIMA_TLS_KEYSTORE" to store.path, "ULTIMA_TLS_PASSWORD" to password),
                code,
            )
        )
        assertNull(connectionLink(configuration("ULTIMA_PUBLIC_URL" to "https://192.168.0.100:8443"), code))
    }

    @Test
    fun unusableAddressIsRefused() {
        val store = keyStore()
        listOf("http://192.168.0.100:8443", "https://192.168.0.100:8443/path", "192.168.0.100").forEach {
            assertFailsWith<SyncFailure> {
                connectionLink(
                    configuration(
                        "ULTIMA_PUBLIC_URL" to it,
                        "ULTIMA_TLS_KEYSTORE" to store.path,
                        "ULTIMA_TLS_PASSWORD" to password,
                    ),
                    code,
                )
            }
        }
    }
}
