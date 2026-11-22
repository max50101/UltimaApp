package app.ultima.server

import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import app.ultima.domain.PairingLink
import app.ultima.domain.ServerConnection
import app.ultima.domain.SyncFailure
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import org.flywaydb.core.Flyway

fun main(args: Array<String>) {
    val configuration = ServerConfiguration(System.getenv())
    Flyway.configure()
        .dataSource(
            configuration.databaseUrl,
            configuration.databaseUser,
            configuration.databasePassword,
        )
        .load()
        .migrate()
    val store =
        PgStore(
            configuration.databaseUrl,
            configuration.databaseUser,
            configuration.databasePassword,
        )
    if (runAdministrativeCommand(args, IdentityService(store), configuration)) return
    startServer(configuration, store)
}

private fun runAdministrativeCommand(
    args: Array<String>,
    identities: IdentityService,
    configuration: ServerConfiguration,
): Boolean {
    if (args.isEmpty()) return false
    require(args[0] in setOf("bootstrap", "recover-pairing")) { "Unknown command" }
    require(args.size == 2) { "Usage: bootstrap <account name> | recover-pairing <account UUID>" }
    val ticket =
        when (args[0]) {
            "bootstrap" -> identities.bootstrap(args[1])
            else -> identities.recoveryPairing(args[1])
        }
    println("One-use pairing code (expires in five minutes): ${ticket.code}")
    // The link carries the same code plus the address and fingerprint, so nothing else is typed.
    try {
        connectionLink(configuration, ticket.code)?.let {
            println("Connection link (same code; paste it into Devices on the new device): $it")
        }
    } catch (_: SyncFailure) {
        System.err.println(
            "No connection link: ULTIMA_PUBLIC_URL must look like https://192.168.0.100:8443."
        )
    }
    return true
}

/**
 * The link of ADR-030 for a code created on the server host, or null when the server does not know
 * its public address or serves no certificate of its own; the bare code is then used as before.
 */
internal fun connectionLink(configuration: ServerConfiguration, code: String): String? {
    val url = configuration.publicUrl ?: return null
    val keyStorePath = configuration.keyStorePath ?: return null
    val certificate =
        loadKeys(keyStorePath, configuration.keyStorePassword())
            .getCertificate(configuration.keyAlias) ?: return null
    // The same value devices compare: SHA-256 of the served certificate.
    val fingerprint =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") {
            "%02x".format(it)
        }
    return PairingLink(ServerConnection(url, fingerprint), code).encode()
}

private fun loadKeys(path: String, password: CharArray): KeyStore =
    KeyStore.getInstance("PKCS12").apply { File(path).inputStream().use { load(it, password) } }

private fun startServer(configuration: ServerConfiguration, store: PgStore) {
    val keyStorePath = configuration.keyStorePath
    if (keyStorePath == null) {
        // HTTP is for local development; publishing outside loopback requires HTTPS.
        embeddedServer(Netty, host = configuration.host, port = configuration.port) {
                foundation(store, configuration.blobDirectory)
            }
            .start(wait = true)
        return
    }
    val password = configuration.keyStorePassword()
    val keys = loadKeys(keyStorePath, password)
    require(keys.isKeyEntry(configuration.keyAlias)) { "TLS key alias is missing" }
    embeddedServer(
            Netty,
            environment = applicationEnvironment(),
            configure = {
                sslConnector(keys, configuration.keyAlias, { password }, { password }) {
                    host = configuration.host
                    port = configuration.port
                }
            },
        ) {
            foundation(store, configuration.blobDirectory)
        }
        .start(wait = true)
}
