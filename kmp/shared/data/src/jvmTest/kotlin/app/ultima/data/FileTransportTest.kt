package app.ultima.data

import app.ultima.domain.ServerConnection
import app.ultima.protocol.*
import app.ultima.server.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway

/** Real HTTP chunk delivery through the same authenticated transport used by the desktop. */
class FileTransportTest {
    private fun id() = UUID.randomUUID().toString()

    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun chunk(offset: Long, bytes: ByteArray) =
        FileChunk(offset, Base64.getEncoder().encodeToString(bytes))

    @Test
    fun interruptedUploadAndDownloadResumeAndKeepRecipientAuthorization() =
        runBlocking<Unit> {
            org.junit.Assume.assumeTrue(
                "Dedicated PostgreSQL required",
                System.getenv("ULTIMA_TEST_DATABASE_URL") != null,
            )
            val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
            val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
            val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
            val schema = "file_client_" + id().replace("-", "")
            Flyway.configure()
                .dataSource(url, user, password)
                .schemas(schema)
                .defaultSchema(schema)
                .load()
                .migrate()
            val store =
                PgStore(
                    url + (if ('?' in url) "&" else "?") + "currentSchema=$schema",
                    user,
                    password,
                )
            val root = Files.createTempDirectory("ultima-file-http-")
            val server =
                embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store, root) }
                    .start()
            try {
                val identities = IdentityService(store)
                val first =
                    identities.join(
                        JoinRequest(identities.bootstrap("File transport").code, id(), "Desktop")
                    )
                val senderToken = requireNotNull(first.credential)
                val owner = store.authenticate(senderToken)
                val ticket = identities.createPairing(owner)
                val join = JoinRequest(ticket.code, id(), "Laptop")
                identities.join(join)
                identities.confirm(owner, ticket.id)
                val second = identities.join(join)
                val targetToken = requireNotNull(second.credential)
                val targetId = requireNotNull(second.identity).deviceId
                val port = server.engine.resolvedConnectors().first().port
                val connection =
                    ServerConnection("http://127.0.0.1:$port", allowLoopbackHttp = true)
                val bytes = ByteArray(FILE_CHUNK_BYTES + 123) { (it % 251).toByte() }
                val request =
                    StartFileUpload(id(), targetId, "example.bin", bytes.size.toLong(), hash(bytes))
                DesktopSyncTransport().use { transport ->
                    transport.beginFileUpload(connection, senderToken, request)
                    assertTrue(transport.inboxFiles(connection, targetToken).files.isEmpty())
                    val lost =
                        object : SyncTransport by transport {
                            override suspend fun uploadFileChunk(
                                connection: ServerConnection,
                                token: String,
                                id: String,
                                chunk: FileChunk,
                            ): InboxFile {
                                transport.uploadFileChunk(connection, token, id, chunk)
                                throw IOException("Reply lost after durable upload")
                            }
                        }
                    assertFailsWith<IOException> {
                        lost.uploadFileChunk(
                            connection,
                            senderToken,
                            request.id,
                            chunk(0, bytes.copyOfRange(0, FILE_CHUNK_BYTES)),
                        )
                    }
                }
                DesktopSyncTransport().use { resumed ->
                    assertEquals(
                        FILE_CHUNK_BYTES.toLong(),
                        resumed.beginFileUpload(connection, senderToken, request).offset,
                    )
                    assertEquals(
                        FILE_CHUNK_BYTES.toLong(),
                        resumed
                            .uploadFileChunk(
                                connection,
                                senderToken,
                                request.id,
                                chunk(0, bytes.copyOfRange(0, FILE_CHUNK_BYTES)),
                            )
                            .offset,
                    )
                    assertEquals(
                        409,
                        assertFailsWith<TransportFailure> {
                                resumed.finishFileUpload(connection, senderToken, request.id)
                            }
                            .status,
                    )
                    resumed.uploadFileChunk(
                        connection,
                        senderToken,
                        request.id,
                        chunk(
                            FILE_CHUNK_BYTES.toLong(),
                            bytes.copyOfRange(FILE_CHUNK_BYTES, bytes.size),
                        ),
                    )
                    assertEquals(
                        FileDeliveryState.READY,
                        resumed.finishFileUpload(connection, senderToken, request.id).state,
                    )
                    val offered = resumed.inboxFiles(connection, targetToken).files.single()
                    assertEquals(request.sha256, offered.sha256)
                    assertEquals(
                        404,
                        assertFailsWith<TransportFailure> {
                                resumed.downloadFileChunk(connection, senderToken, request.id, 0)
                            }
                            .status,
                    )
                    assertEquals(
                        401,
                        assertFailsWith<TransportFailure> {
                                resumed.fileStatus(connection, "invalid", request.id)
                            }
                            .status,
                    )
                    val firstChunk =
                        Base64.getDecoder()
                            .decode(
                                resumed
                                    .downloadFileChunk(connection, targetToken, request.id, 0)
                                    .data
                            )
                    DesktopSyncTransport().use { receiverRestart ->
                        val rest =
                            Base64.getDecoder()
                                .decode(
                                    receiverRestart
                                        .downloadFileChunk(
                                            connection,
                                            targetToken,
                                            request.id,
                                            firstChunk.size.toLong(),
                                        )
                                        .data
                                )
                        assertContentEquals(bytes, firstChunk + rest)
                        assertEquals(request.sha256, hash(firstChunk + rest))
                    }
                    assertEquals(
                        400,
                        assertFailsWith<TransportFailure> {
                                resumed.downloadFileChunk(
                                    connection,
                                    targetToken,
                                    request.id,
                                    bytes.size + 1L,
                                )
                            }
                            .status,
                    )
                    assertEquals(
                        403,
                        assertFailsWith<TransportFailure> {
                                resumed.cancelFileUpload(connection, targetToken, request.id)
                            }
                            .status,
                    )
                    assertTrue(
                        resumed.cancelFileUpload(connection, senderToken, request.id).accepted
                    )
                    assertEquals(
                        410,
                        assertFailsWith<TransportFailure> {
                                resumed.downloadFileChunk(connection, targetToken, request.id, 0)
                            }
                            .status,
                    )
                    assertTrue(resumed.inboxFiles(connection, targetToken).files.isEmpty())
                }
            } finally {
                server.stop(0, 1000)
                root.toFile().deleteRecursively()
            }
        }
}
