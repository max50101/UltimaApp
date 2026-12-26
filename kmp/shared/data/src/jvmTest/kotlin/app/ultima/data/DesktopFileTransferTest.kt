package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.*
import app.ultima.server.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import org.flywaydb.core.Flyway

class DesktopFileTransferTest {
    private class Vault : CredentialStore {
        val values = mutableMapOf<String, String>()

        override suspend fun read(key: String) = values[key]

        override suspend fun write(key: String, credential: String): Boolean {
            values[key] = credential
            return true
        }

        override suspend fun remove(key: String): Boolean {
            values.remove(key)
            return true
        }
    }

    private class Faults(private val real: SyncTransport) : SyncTransport by real {
        var offline = false
        var loseUploadReply = false
        var corruptDownload = false
        var receiptOffline = false
        var loseReceiptReply = false
        var revokeOffline = false
        var loseTextReply = false

        override suspend fun revokeSharedFile(
            connection: ServerConnection,
            token: String,
            id: String,
        ): SharedFileGrant {
            if (revokeOffline) throw IOException("Offline revoke fixture")
            return real.revokeSharedFile(connection, token, id)
        }

        override suspend fun reportTextReceived(
            connection: ServerConnection,
            token: String,
            request: TextReceiptQuery,
        ): TextReceipts {
            val response = real.reportTextReceived(connection, token, request)
            if (loseTextReply) throw IOException("Lost text receipt reply")
            return response
        }

        override suspend fun reportFileSaved(
            connection: ServerConnection,
            token: String,
            id: String,
            receipt: FileSavedReceipt,
        ): FileReceipt {
            if (receiptOffline) throw IOException("Offline receipt fixture")
            val response = real.reportFileSaved(connection, token, id, receipt)
            if (loseReceiptReply) {
                loseReceiptReply = false
                throw IOException("Lost receipt acknowledgment")
            }
            return response
        }

        override suspend fun inboxFiles(
            connection: ServerConnection,
            token: String,
        ): InboxFileList {
            if (offline) throw IOException("Offline fixture")
            return real.inboxFiles(connection, token)
        }

        override suspend fun beginFileUpload(
            connection: ServerConnection,
            token: String,
            request: StartFileUpload,
        ): InboxFile {
            if (offline) throw IOException("Offline fixture")
            return real.beginFileUpload(connection, token, request)
        }

        override suspend fun uploadFileChunk(
            connection: ServerConnection,
            token: String,
            id: String,
            chunk: FileChunk,
        ): InboxFile {
            val result = real.uploadFileChunk(connection, token, id, chunk)
            if (loseUploadReply) {
                loseUploadReply = false
                throw IOException("Lost upload acknowledgment")
            }
            return result
        }

        override suspend fun downloadFileChunk(
            connection: ServerConnection,
            token: String,
            id: String,
            offset: Long,
            count: Int,
        ): FileChunk {
            if (offline) throw IOException("Offline fixture")
            val chunk = real.downloadFileChunk(connection, token, id, offset, count)
            if (!corruptDownload) return chunk
            val bytes = Base64.getDecoder().decode(chunk.data)
            if (bytes.isNotEmpty()) bytes[0] = (bytes[0].toInt() xor 1).toByte()
            return chunk.copy(data = Base64.getEncoder().encodeToString(bytes))
        }
    }

    private class Client(val transport: Faults, val now: () -> Long) : AutoCloseable {
        val directory = Files.createTempDirectory("ultima-file-client-")
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val vault = Vault()
        var driver = openDesktopDatabase(directory.resolve("ultima.db"))
        var sync = SqlServerSync(driver, dispatcher, transport, vault, now)
        var files = DesktopFileTransfers(driver, dispatcher, sync, transport, directory, now)

        suspend fun reopen() {
            driver.close()
            driver = openDesktopDatabase(directory.resolve("ultima.db"))
            sync = SqlServerSync(driver, dispatcher, transport, vault, now)
            files = DesktopFileTransfers(driver, dispatcher, sync, transport, directory, now)
            sync.reconnect()
        }

        override fun close() {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private suspend fun fixture(
        separateAccounts: Boolean = false,
        block: suspend (Client, Client, () -> Unit) -> Unit,
    ) {
        org.junit.Assume.assumeTrue(
            "Dedicated PostgreSQL required",
            System.getenv("ULTIMA_TEST_DATABASE_URL") != null,
        )
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "desktop_files_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure()
            .dataSource(url, user, password)
            .schemas(schema)
            .defaultSchema(schema)
            .load()
            .migrate()
        val store =
            PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val root = Files.createTempDirectory("ultima-file-server-")
        val server =
            embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store, root) }.start()
        try {
            DesktopSyncTransport().use { real ->
                var time = System.currentTimeMillis()
                Client(Faults(real)) { time }
                    .use { first ->
                        Client(Faults(real)) { time }
                            .use { second ->
                                val connection =
                                    ServerConnection(
                                        "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}",
                                        allowLoopbackHttp = true,
                                    )
                                val identities = IdentityService(store)
                                assertTrue(
                                    first.sync.pair(
                                        connection,
                                        identities.bootstrap("Files").code,
                                        "Desktop",
                                        true,
                                        false,
                                    )
                                )
                                if (separateAccounts) {
                                    assertTrue(
                                        second.sync.pair(
                                            connection,
                                            identities.bootstrap("Recipient account").code,
                                            "Receiver",
                                            true,
                                            false,
                                        )
                                    )
                                } else {
                                    val code = first.sync.createPairing()
                                    assertFalse(
                                        second.sync.pair(connection, code, "Laptop", true, false)
                                    )
                                    first.sync.confirmPairing(
                                        first.sync.devices().second.single().id
                                    )
                                    assertTrue(
                                        second.sync.pair(connection, code, "Laptop", true, false)
                                    )
                                }
                                first.sync.refreshInbox()
                                second.sync.refreshInbox()
                                block(first, second) { time += 5001 }
                            }
                    }
            }
        } finally {
            server.stop(0, 1000)
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun pump(client: Client, tick: () -> Unit, phase: TransferPhase) {
        repeat(40) {
            if (client.files.status().items.any { it.phase == phase }) return
            tick()
            client.files.step()
        }
        fail("Transfer did not reach $phase: ${client.files.status()}")
    }

    @Test
    fun previewVerifiesIncomingChunksWithoutSavingOrReportingASave() = runBlocking<Unit> {
        fixture { first, second, tick ->
            val bytes = ByteArray(FILE_CHUNK_BYTES + 10) { (it % 177).toByte() }
            val source = Files.write(first.directory.resolve("image.png"), bytes)
            val id = first.files.queueUpload(requireNotNull(second.sync.status().account).deviceId, source.toString())
            pump(first, tick, TransferPhase.UPLOADED)
            pump(second, tick, TransferPhase.AVAILABLE)
            val before = second.files.status().items.single()
            assertFailsWith<SyncFailure> { first.files.preview(id) }
            assertContentEquals(bytes, second.files.preview(id))
            second.transport.corruptDownload = true
            assertFailsWith<SyncFailure> { second.files.preview(id) }
            assertEquals(before, second.files.status().items.single())
        }
    }

    @Test
    fun privateSnapshotAndPartialDownloadSurviveLostAckAndDatabaseReopen() =
        runBlocking<Unit> {
            fixture { first, second, tick ->
                val bytes = ByteArray(FILE_CHUNK_BYTES * 2 + 49) { (it % 251).toByte() }
                val source = first.directory.resolve("project.bin")
                Files.write(source, bytes)
                val target = requireNotNull(second.sync.status().account).deviceId
                first.transport.offline = true
                first.files.queueUpload(target, source.toString())
                first.files.step()
                assertEquals(TransferPhase.QUEUED, first.files.status().items.single().phase)
                Files.writeString(
                    source,
                    "The original can now change without altering the snapshot",
                )
                first.transport.offline = false
                first.transport.loseUploadReply = true
                tick()
                first.files.step()
                assertEquals(0L, first.files.status().items.single().progress)
                first.reopen()
                pump(first, tick, TransferPhase.UPLOADED)
                pump(second, tick, TransferPhase.AVAILABLE)
                val id = second.files.status().items.single().id
                val destination = second.directory.resolve("saved.bin")
                second.files.save(id, destination.toString())
                tick()
                second.files.step()
                val progress = second.files.status().items.single().progress
                assertTrue(progress > 0 && progress < bytes.size)
                assertFalse(Files.exists(destination))
                second.transport.offline = true
                tick()
                second.files.step()
                second.reopen()
                assertEquals(progress, second.files.status().items.single().progress)
                second.transport.offline = false
                pump(second, tick, TransferPhase.DOWNLOADED)
                assertContentEquals(bytes, Files.readAllBytes(destination))
                assertEquals(
                    "The original can now change without altering the snapshot",
                    Files.readString(source),
                )
                assertFailsWith<SyncFailure> { second.files.save(id, destination.toString()) }
                first.files.cancel(id)
                pump(first, tick, TransferPhase.CANCELLED)
                assertContentEquals(bytes, Files.readAllBytes(destination))
                tick()
                first.files.step()
                second.files.step()
                assertTrue(
                    Files.list(first.directory.resolve(".ultima-transfer-cache")).use {
                        it.findAny().isEmpty
                    }
                )
            }
        }

    @Test
    fun checksumFailureAndCancellationNeverPublishOrReplaceAUserFile() =
        runBlocking<Unit> {
            fixture { first, second, tick ->
                val bytes = ByteArray(FILE_CHUNK_BYTES + 10) { (it % 199).toByte() }
                val source = first.directory.resolve("notes.bin")
                Files.write(source, bytes)
                first.files.queueUpload(
                    requireNotNull(second.sync.status().account).deviceId,
                    source.toString(),
                )
                pump(first, tick, TransferPhase.UPLOADED)
                pump(second, tick, TransferPhase.AVAILABLE)
                val id = second.files.status().items.single().id
                val existing = second.directory.resolve("existing.bin")
                Files.writeString(existing, "Keep this file")
                assertFailsWith<SyncFailure> { second.files.save(id, existing.toString()) }
                assertEquals("Keep this file", Files.readString(existing))
                val target = second.directory.resolve("verified.bin")
                second.transport.corruptDownload = true
                second.files.save(id, target.toString())
                pump(second, tick, TransferPhase.FAILED)
                assertFalse(Files.exists(target))
                assertFalse(second.files.status().items.single().receiptPending)
                assertNull(second.files.status().items.single().recipientSavedAt)
                second.transport.corruptDownload = false
                second.files.retry(id)
                assertEquals(0L, second.files.status().items.single().progress)
                pump(second, tick, TransferPhase.DOWNLOADED)
                assertContentEquals(bytes, Files.readAllBytes(target))
                tick()
                second.files.step()
                val cancelled = second.directory.resolve("cancelled.bin")
                second.files.save(id, cancelled.toString())
                tick()
                second.files.step()
                second.files.cancel(id)
                tick()
                second.files.step()
                assertEquals(TransferPhase.CANCELLED, second.files.status().items.single().phase)
                assertFalse(Files.exists(cancelled))
                assertContentEquals(bytes, Files.readAllBytes(target))
            }
        }

    @Test
    fun savedReceiptSurvivesOfflineRestartLostReplyAndSenderPolling() =
        runBlocking<Unit> {
            fixture { first, second, tick ->
                val bytes = byteArrayOf(1, 2, 3)
                val source = first.directory.resolve("receipt.bin")
                Files.write(source, bytes)
                first.files.queueUpload(
                    requireNotNull(second.sync.status().account).deviceId,
                    source.toString(),
                )
                pump(first, tick, TransferPhase.UPLOADED)
                pump(second, tick, TransferPhase.AVAILABLE)
                val id = second.files.status().items.single().id
                second.transport.receiptOffline = true
                val target = second.directory.resolve("saved.bin")
                second.files.save(id, target.toString())
                pump(second, tick, TransferPhase.DOWNLOADED)
                assertTrue(second.files.status().items.single().receiptPending)
                repeat(3) {
                    tick()
                    second.files.step()
                }
                assertTrue(second.files.status().items.single().receiptPending)
                assertNull(first.files.status().items.single().recipientSavedAt)
                second.reopen()
                assertTrue(second.files.status().items.single().receiptPending)
                second.transport.receiptOffline = false
                second.transport.loseReceiptReply = true
                repeat(8) {
                    tick()
                    second.files.step()
                }
                assertTrue(second.files.status().items.single().receiptPending)
                second.reopen()
                repeat(8) {
                    tick()
                    second.files.step()
                }
                val savedAt = second.files.status().items.single().recipientSavedAt
                assertNotNull(savedAt)
                assertFalse(second.files.status().items.single().receiptPending)
                first.reopen()
                repeat(14) {
                    tick()
                    first.files.step()
                }
                assertEquals(savedAt, first.files.status().items.single().recipientSavedAt)
                assertContentEquals(bytes, Files.readAllBytes(target))
            }
        }

    @Test
    fun crossUserSaveAndOfflineRevokeSurviveDatabaseReopen() =
        runBlocking<Unit> {
            fixture(separateAccounts = true) { first, second, tick ->
                val bytes = ByteArray(FILE_CHUNK_BYTES * 2 + 20) { (it % 199).toByte() }
                val source = first.directory.resolve("shared.bin")
                Files.write(source, bytes)
                first.files.queueUpload("@share", source.toString())
                pump(first, tick, TransferPhase.UPLOADED)
                assertTrue(first.files.status().items.single().shareable)
                second.files.receiveCode()
                val code = requireNotNull(second.files.status().sharing.code).code
                val file = first.files.status().items.single().id
                first.files.grant(file, code)
                first.files.grant(file, code)
                assertEquals(1, first.files.status().sharing.grants.size)
                pump(second, tick, TransferPhase.AVAILABLE)
                val grant = second.files.status().items.single().id
                val saved = second.directory.resolve("saved-shared.bin")
                second.files.save(grant, saved.toString())
                pump(second, tick, TransferPhase.DOWNLOADED)
                repeat(4) {
                    tick()
                    second.files.step()
                }
                assertNotNull(second.files.status().items.single().recipientSavedAt)
                assertContentEquals(bytes, Files.readAllBytes(saved))
                val partial = second.directory.resolve("revoked-partial.bin")
                second.files.save(grant, partial.toString())
                tick()
                second.files.step()
                assertFalse(Files.exists(partial))
                first.transport.revokeOffline = true
                first.files.revokeGrant(grant)
                tick()
                first.files.step()
                first.reopen()
                assertTrue(first.files.status().sharing.grants.single().revokePending)
                first.transport.revokeOffline = false
                repeat(4) {
                    tick()
                    first.files.step()
                }
                second.reopen()
                repeat(4) {
                    tick()
                    second.files.step()
                }
                assertEquals(TransferPhase.EXPIRED, second.files.status().items.single().phase)
                assertFalse(Files.exists(partial))
                assertContentEquals(bytes, Files.readAllBytes(saved))
                assertEquals("REVOKED", first.files.status().sharing.grants.single().state)
            }
        }

    @Test
    fun textReceiveReceiptRetriesAfterLostReplyAndDatabaseReopen() =
        runBlocking<Unit> {
            fixture { first, second, tick ->
                first.sync.queueText(
                    requireNotNull(second.sync.status().account).deviceId,
                    "Durable text",
                )
                first.sync.refreshInbox()
                assertNull(first.sync.inboxStatus().items.single().receivedAt)
                second.transport.loseTextReply = true
                second.sync.refreshInbox()
                assertEquals(
                    InboxDelivery.RECEIVED,
                    second.sync.inboxStatus().items.single().status,
                )
                second.reopen()
                second.transport.loseTextReply = false
                repeat(13) { tick() }
                second.sync.refreshInbox()
                first.reopen()
                first.sync.refreshInbox()
                assertNotNull(first.sync.inboxStatus().items.single().receivedAt)
                assertEquals("Durable text", second.sync.inboxStatus().items.single().text)
            }
        }
    @Test
    fun aMessageCarriesItsFileWhichStaysAnOrdinaryTransfer() =
        runBlocking<Unit> {
            fixture { first, second, tick ->
                val source = first.directory.resolve("plan.txt")
                Files.writeString(source, "The plan")
                val target = requireNotNull(second.sync.status().account).deviceId
                val file = first.files.queueUpload(target, source.toString())
                first.sync.queueText(target, "", file)
                assertFailsWith<SyncFailure> { first.sync.queueText(target, " ") }
                assertEquals(file, first.sync.inboxStatus().items.single().fileId)
                assertTrue(first.files.status().items.single().attached)

                // The message can arrive before its file: it only names the transfer.
                first.sync.refreshInbox()
                second.sync.refreshInbox()
                val received = second.sync.inboxStatus().items.single()
                assertEquals(InboxDelivery.RECEIVED, received.status)
                assertEquals("", received.text)
                assertEquals(file, received.fileId)
                assertTrue(second.files.status().items.none { it.id == file })

                pump(first, tick, TransferPhase.UPLOADED)
                pump(second, tick, TransferPhase.AVAILABLE)
                val arrived = second.files.status().items.single()
                assertEquals(file, arrived.id)
                assertTrue(arrived.attached)

                second.reopen()
                assertEquals(file, second.sync.inboxStatus().items.single().fileId)
            }
        }

}
