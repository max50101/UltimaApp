package app.ultima.server

import java.nio.file.Path

/** Environment parsing is kept outside HTTP setup and application services. */
internal class ServerConfiguration(private val environment: Map<String, String>) {
    val databaseUrl: String =
        requireNotNull(environment["ULTIMA_DATABASE_URL"]) { "ULTIMA_DATABASE_URL is required" }
    val databaseUser: String = requireNotNull(environment["ULTIMA_DATABASE_USER"])
    val databasePassword: String = requireNotNull(environment["ULTIMA_DATABASE_PASSWORD"])
    val blobDirectory: Path
        get() =
            Path.of(
                    (environment["ULTIMA_BLOB_DIRECTORY"] ?: "data/blobs").also {
                        require(it.isNotBlank()) { "ULTIMA_BLOB_DIRECTORY must not be blank" }
                    }
                )
                .toAbsolutePath()
                .normalize()

    val host: String
        get() = environment["ULTIMA_HOST"] ?: "127.0.0.1"

    /** The address devices use to reach this server; only needed to print connection links. */
    val publicUrl: String?
        get() = environment["ULTIMA_PUBLIC_URL"]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    val keyStorePath: String?
        get() = environment["ULTIMA_TLS_KEYSTORE"]

    val keyAlias: String
        get() = environment["ULTIMA_TLS_ALIAS"] ?: "ultima"

    val port: Int
        get() = (environment["ULTIMA_PORT"] ?: if (keyStorePath == null) "8080" else "8443").toInt()

    fun keyStorePassword(): CharArray =
        requireNotNull(environment["ULTIMA_TLS_PASSWORD"]) {
                "ULTIMA_TLS_PASSWORD is required"
            }
            .toCharArray()
}
