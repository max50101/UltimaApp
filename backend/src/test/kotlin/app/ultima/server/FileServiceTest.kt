package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.files.*
import app.ultima.server.persistence.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import org.flywaydb.core.Flyway

class FileServiceTest {
    private fun id() = UUID.randomUUID().toString()

    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun chunk(offset: Long, bytes: ByteArray) =
        FileChunk(offset, Base64.getEncoder().encodeToString(bytes))

    private fun database(targetVersion: String? = null): PgStore {
        org.junit.Assume.assumeTrue(
            "Dedicated PostgreSQL required",
            System.getenv("ULTIMA_TEST_DATABASE_URL") != null,
        )
        val url = System.getenv("ULTIMA_TEST_DATABASE_URL")
        val user = System.getenv("ULTIMA_TEST_DATABASE_USER")
        val password = System.getenv("ULTIMA_TEST_DATABASE_PASSWORD")
        val schema = "files_" + id().replace("-", "")
        val migrations =
            Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema)
        if (targetVersion != null) migrations.target(targetVersion)
        migrations.load().migrate()
        return PgStore(
            url + (if ('?' in url) "&" else "?") + "currentSchema=$schema",
            user,
            password,
        )
    }

    private fun device(identity: IdentityService): Principal {
        val reply = identity.join(JoinRequest(identity.bootstrap("Files").code, id(), "Desktop"))
        val who = requireNotNull(reply.identity)
        return Principal(
            UUID.fromString(who.accountId),
            UUID.fromString(who.deviceId),
            sha256(requireNotNull(reply.credential)),
        )
    }

    private fun paired(identity: IdentityService, owner: Principal): Principal {
        val ticket = identity.createPairing(owner)
        val request = JoinRequest(ticket.code, id(), "Laptop")
        identity.join(request)
        identity.confirm(owner, ticket.id)
        val reply = identity.join(request)
        val who = requireNotNull(reply.identity)
        return Principal(
            UUID.fromString(who.accountId),
            UUID.fromString(who.deviceId),
            sha256(requireNotNull(reply.credential)),
        )
    }

    @Test
    fun resumedBytesPublishOnlyAfterVerificationAndOnlyToTheRecipient() {
        val db = database()
        val identity = IdentityService(db)
        val sender = device(identity)
        val target = paired(identity, sender)
        val other = paired(identity, sender)
        val stranger = device(identity)
        val root = Files.createTempDirectory("ultima-file-service-")
        try {
            val bytes = ByteArray(300000) { (it % 251).toByte() }
            val request =
                StartFileUpload(
                    id(),
                    target.deviceId.toString(),
                    "project.bin",
                    bytes.size.toLong(),
                    hash(bytes),
                )
            val service = FileService(db, DiskBlobStore(root))
            assertEquals(service.begin(sender, request), service.begin(sender, request))
            assertEquals(
                403,
                assertFailsWith<ApiFailure> {
                        service.upload(target, request.id, chunk(0, byteArrayOf(1)))
                    }
                    .status,
            )
            assertEquals(
                403,
                assertFailsWith<ApiFailure> {
                        service.begin(
                            sender,
                            request.copy(
                                id = id(),
                                recipientDeviceId = stranger.deviceId.toString(),
                            ),
                        )
                    }
                    .status,
            )
            assertEquals(
                409,
                assertFailsWith<ApiFailure> {
                        service.begin(sender, request.copy(fileName = "changed"))
                    }
                    .status,
            )
            assertEquals(
                404,
                assertFailsWith<ApiFailure> { service.download(target, request.id, 0, 1) }.status,
            )
            val first = chunk(0, bytes.copyOfRange(0, 200000))
            service.upload(sender, request.id, first)
            val restarted = FileService(db, DiskBlobStore(root))
            assertEquals(200000L, restarted.begin(sender, request).offset)
            assertEquals(200000L, restarted.upload(sender, request.id, first).offset)
            assertEquals(
                409,
                assertFailsWith<ApiFailure> {
                        restarted.upload(sender, request.id, chunk(0, byteArrayOf(99)))
                    }
                    .status,
            )
            assertEquals(
                409,
                assertFailsWith<ApiFailure> {
                        restarted.upload(sender, request.id, chunk(250000, byteArrayOf(1)))
                    }
                    .status,
            )
            restarted.upload(
                sender,
                request.id,
                chunk(200000, bytes.copyOfRange(200000, bytes.size)),
            )
            assertEquals(FileDeliveryState.READY, restarted.finish(sender, request.id).state)
            assertEquals(FileDeliveryState.READY, restarted.finish(sender, request.id).state)
            assertEquals(request.id, restarted.list(target).files.single().id)
            assertTrue(restarted.list(other).files.isEmpty())
            assertTrue(restarted.list(stranger).files.isEmpty())
            assertEquals(
                404,
                assertFailsWith<ApiFailure> { restarted.download(other, request.id, 0, 1) }.status,
            )
            assertEquals(
                404,
                assertFailsWith<ApiFailure> { restarted.download(stranger, request.id, 0, 1) }
                    .status,
            )
            // The same client ID in another account must use independent server-generated bytes.
            val strangerTarget = paired(identity, stranger)
            val differentBytes = "Separate account data".toByteArray()
            val different =
                request.copy(
                    recipientDeviceId = strangerTarget.deviceId.toString(),
                    size = differentBytes.size.toLong(),
                    sha256 = hash(differentBytes),
                )
            restarted.begin(stranger, different)
            restarted.upload(stranger, different.id, chunk(0, differentBytes))
            restarted.finish(stranger, different.id)
            assertContentEquals(
                differentBytes,
                Base64.getDecoder()
                    .decode(restarted.download(strangerTarget, different.id, 0, 100).data),
            )
            val a =
                Base64.getDecoder().decode(restarted.download(target, request.id, 0, 200000).data)
            val b =
                Base64.getDecoder()
                    .decode(restarted.download(target, request.id, 200000, 200000).data)
            assertContentEquals(bytes, a + b)
            identity.revoke(sender, target.deviceId.toString())
            assertEquals(
                401,
                assertFailsWith<ApiFailure> { restarted.download(target, request.id, 0, 1) }.status,
            )
            restarted.cancel(sender, request.id)
            restarted.cancel(sender, request.id)
            assertEquals(
                410,
                assertFailsWith<ApiFailure> { restarted.begin(sender, request) }.status,
            )
            restarted.cancel(stranger, request.id)
            assertTrue(Files.list(root).use { it.findAny().isEmpty })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun crashWindowsRecoverWithoutPublishingUncheckedContent() {
        val db = database()
        val identity = IdentityService(db)
        val sender = device(identity)
        val target = paired(identity, sender)
        val root = Files.createTempDirectory("ultima-file-recovery-")
        try {
            val bytes = "Recover exactly".toByteArray()
            val request =
                StartFileUpload(
                    id(),
                    target.deviceId.toString(),
                    "recovery.txt",
                    bytes.size.toLong(),
                    hash(bytes),
                )
            val disk = DiskBlobStore(root)
            var failWrite = true
            var failReady = true
            val faultyDisk =
                object : BlobStore by disk {
                    override fun append(key: String, offset: Long, data: ByteArray) {
                        disk.append(key, offset, data)
                        if (failWrite) {
                            failWrite = false
                            throw IOException("Interrupted before SQL offset")
                        }
                    }
                }
            val faultyDb =
                object : ServerDatabase {
                    override fun <T> readWrite(
                        principal: Principal?,
                        block: (RepositorySession) -> T,
                    ): T =
                        db.readWrite(principal) { session ->
                            block(
                                object : RepositorySession by session {
                                    override val files =
                                        object : FileRepository by session.files {
                                            override fun state(
                                                account: UUID,
                                                id: String,
                                                state: FileDeliveryState,
                                            ) {
                                                if (state == FileDeliveryState.READY && failReady) {
                                                    failReady = false
                                                    throw IllegalStateException(
                                                        "Interrupted after rename"
                                                    )
                                                }
                                                session.files.state(account, id, state)
                                            }
                                        }
                                }
                            )
                        }
                }
            val service = FileService(faultyDb, faultyDisk)
            service.begin(sender, request)
            assertEquals(
                503,
                assertFailsWith<ApiFailure> { service.upload(sender, request.id, chunk(0, bytes)) }
                    .status,
            )
            assertEquals(0L, service.status(sender, request.id).offset)
            service.upload(sender, request.id, chunk(0, bytes))
            assertFailsWith<IllegalStateException> { service.finish(sender, request.id) }
            assertEquals(FileDeliveryState.UPLOADING, service.status(sender, request.id).state)
            val recovered = FileService(db, DiskBlobStore(root))
            assertEquals(FileDeliveryState.READY, recovered.finish(sender, request.id).state)
            assertContentEquals(
                bytes,
                Base64.getDecoder().decode(recovered.download(target, request.id, 0, 100).data),
            )
            val wrong = request.copy(id = id(), sha256 = hash(byteArrayOf(1)))
            recovered.begin(sender, wrong)
            recovered.upload(sender, wrong.id, chunk(0, bytes))
            assertEquals(
                409,
                assertFailsWith<ApiFailure> { recovered.finish(sender, wrong.id) }.status,
            )
            assertEquals(
                404,
                assertFailsWith<ApiFailure> { recovered.download(target, wrong.id, 0, 1) }.status,
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun boundsQuotaExpiryAndFailedPurgeRetainReservations() {
        val db = database()
        val identity = IdentityService(db)
        val sender = device(identity)
        val target = paired(identity, sender)
        val root = Files.createTempDirectory("ultima-file-bounds-")
        try {
            val disk = DiskBlobStore(root)
            var failDelete = false
            var now = 1000L
            val blobs =
                object : BlobStore by disk {
                    override fun delete(key: String) {
                        if (failDelete) throw IOException("Storage offline")
                        disk.delete(key)
                    }
                }
            val service = FileService(db, blobs) { now }
            val request =
                StartFileUpload(
                    id(),
                    target.deviceId.toString(),
                    "large.bin",
                    FILE_MAX_BYTES,
                    "0".repeat(64),
                )
            for (name in listOf("../outside", "a/b", "a\\b", "..", "a\u0000b", "é".repeat(200))) {
                assertEquals(
                    400,
                    assertFailsWith<ApiFailure> {
                            service.begin(sender, request.copy(id = id(), fileName = name))
                        }
                        .status,
                )
            }
            assertEquals(
                400,
                assertFailsWith<ApiFailure> {
                        service.begin(sender, request.copy(size = FILE_MAX_BYTES + 1))
                    }
                    .status,
            )
            assertEquals(
                400,
                assertFailsWith<ApiFailure> {
                        service.begin(sender, request.copy(sha256 = "invalid"))
                    }
                    .status,
            )
            val uploads = (0..3).map { service.begin(sender, request.copy(id = id())) }
            assertEquals(
                429,
                assertFailsWith<ApiFailure> {
                        service.begin(sender, request.copy(id = id(), size = 1))
                    }
                    .status,
            )
            failDelete = true
            assertEquals(
                503,
                assertFailsWith<ApiFailure> { service.cancel(sender, uploads.first().id) }.status,
            )
            assertEquals(
                FILE_ACCOUNT_QUOTA,
                db.readWrite(sender) { it.files.reservedBytes(sender.accountId) },
            )
            failDelete = false
            service.begin(sender, request.copy(id = id(), size = 1))
            now += 7 * 86400000L
            service.list(target)
            assertEquals(0L, db.readWrite(sender) { it.files.reservedBytes(sender.accountId) })
            assertEquals(
                410,
                assertFailsWith<ApiFailure> {
                        service.begin(sender, request.copy(id = uploads.last().id))
                    }
                    .status,
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun scheduledSweepRemovesExpiredBodiesAndPartialBytesWithoutRecipientAccess() = runBlocking {
        val db = database()
        val identities = IdentityService(db)
        val sender = device(identities)
        val target = paired(identities, sender)
        val root = Files.createTempDirectory("ultima-retention-")
        try {
            var time = 1000L
            val files = FileService(db, DiskBlobStore(root)) { time }
            val texts = InboxService(db) { time }
            val bytes = byteArrayOf(1, 2, 3)
            fun request() =
                StartFileUpload(id(), target.deviceId.toString(), "test.bin", 3, hash(bytes))
            val ready = request()
            val partial = request()
            files.begin(sender, ready)
            files.upload(sender, ready.id, chunk(0, bytes))
            files.finish(sender, ready.id)
            files.begin(sender, partial)
            files.upload(sender, partial.id, chunk(0, byteArrayOf(1)))
            val text = SendInboxText(id(), target.deviceId.toString(), "Expire this body")
            texts.send(sender, text)
            time += 6 * 86400000L
            val live = request()
            files.begin(sender, live)
            files.upload(sender, live.id, chunk(0, bytes))
            files.finish(sender, live.id)
            val liveText = text.copy(id = id(), text = "Keep this body")
            texts.send(sender, liveText)
            time += 2 * 86400000L
            assertEquals(0, InboxRetention(db, DiskBlobStore(root), { time }).sweep().failures)
            db.readWrite { session ->
                for (id in listOf(ready.id, partial.id)) {
                    val record = requireNotNull(session.files.find(sender.accountId, id))
                    assertEquals(FileDeliveryState.EXPIRED, record.file.state)
                    assertTrue(record.purged)
                }
                assertTrue(requireNotNull(session.inbox.find(sender.accountId, text.id)).expired)
                assertEquals(1L, session.files.reservedCount(sender.accountId))
                assertEquals(1L, session.inbox.count(sender.accountId))
                assertEquals(
                    "Keep this body",
                    session.inbox.find(sender.accountId, liveText.id)?.message?.text,
                )
            }
            assertEquals(1L, Files.list(root).use { it.count() })
            assertEquals(410, assertFailsWith<ApiFailure> { files.begin(sender, ready) }.status)
            assertEquals(410, assertFailsWith<ApiFailure> { texts.send(sender, text) }.status)
            assertEquals(0, InboxRetention(db, DiskBlobStore(root), { time }).sweep().failures)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun failedDeletionRetainsQuotaAndDoesNotStarveOtherAccountsOrText() = runBlocking {
        val db = database()
        val identities = IdentityService(db)
        val root = Files.createTempDirectory("ultima-retention-retry-")
        try {
            var time = 1000L
            val disk = DiskBlobStore(root)
            val owners = (1..3).map { device(identities) }
            val ids = owners.map { owner ->
                val target = paired(identities, owner)
                val request =
                    StartFileUpload(
                        id(),
                        target.deviceId.toString(),
                        "partial.bin",
                        3,
                        hash(byteArrayOf(1, 2, 3)),
                    )
                FileService(db, disk) { time }
                    .apply {
                        begin(owner, request)
                        upload(owner, request.id, chunk(0, byteArrayOf(1)))
                    }
                InboxService(db) { time }
                    .send(
                        owner,
                        SendInboxText(
                            id(),
                            target.deviceId.toString(),
                            "Expiry survives storage failure",
                        ),
                    )
                request.id
            }
            val blocked = db.readWrite {
                requireNotNull(it.files.find(owners[0].accountId, ids[0])).blobKey
            }
            val flaky =
                object : BlobStore by disk {
                    override fun delete(key: String) {
                        disk.delete(key)
                        if (key == blocked) throw IOException("Fixture failure after deletion")
                    }
                }
            time += 8 * 86400000L
            val retention = InboxRetention(db, flaky, { time }, batchSize = 1)
            var cursor: UUID? = null
            var failures = 0
            repeat(3) {
                val batch = retention.sweep(cursor)
                cursor = batch.next
                failures += batch.failures
            }
            assertEquals(1, failures)
            db.readWrite { session ->
                owners.forEachIndexed { index, owner ->
                    assertEquals(0L, session.inbox.count(owner.accountId))
                    val file = requireNotNull(session.files.find(owner.accountId, ids[index]))
                    assertEquals(FileDeliveryState.EXPIRED, file.file.state)
                    assertEquals(index != 0, file.purged)
                    assertEquals(
                        if (index == 0) 3L else 0L,
                        session.files.reservedBytes(owner.accountId),
                    )
                }
            }
            // A fresh worker replays already-deleted bytes safely and releases the reservation.
            assertEquals(0, InboxRetention(db, disk, { time }).sweep().failures)
            assertEquals(0L, db.readWrite { it.files.reservedCount(owners[0].accountId) })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun cleanupWorkerRunsImmediatelyAndStopsWithTheApplication() = runBlocking {
        val db = database()
        val identities = IdentityService(db)
        val owner = device(identities)
        val target = paired(identities, owner)
        val request = SendInboxText(id(), target.deviceId.toString(), "Expired before startup")
        InboxService(db) { 1L }.send(owner, request)
        val worker = CompletableDeferred<Job>()
        val server =
            embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                    worker.complete(
                        startInboxCleanup(InboxRetention(db, null), intervalMillis = 20)
                    )
                }
                .start()
        try {
            withTimeout(5000) {
                while (db.readWrite { it.inbox.count(owner.accountId) } != 0L) delay(10)
            }
        } finally {
            server.stop(0, 1000)
        }
        withTimeout(5000) { worker.await().join() }
        assertTrue(worker.await().isCancelled)
    }

    @Test
    fun saveReceiptsAreRecipientScopedIdempotentAndSurviveExpiry() {
        val db = database()
        val identity = IdentityService(db)
        val sender = device(identity)
        val target = paired(identity, sender)
        val other = paired(identity, sender)
        val stranger = device(identity)
        val root = Files.createTempDirectory("ultima-receipts-")
        try {
            var time = 1000L
            val service = FileService(db, DiskBlobStore(root)) { time }
            val bytes = byteArrayOf(1, 2, 3)
            val request =
                StartFileUpload(id(), target.deviceId.toString(), "notes.bin", 3, hash(bytes))
            val query = FileReceiptQuery(listOf(request.id))
            service.begin(sender, request)
            assertNull(service.receipts(sender, query).receipts.single().savedAt)
            assertEquals(
                409,
                assertFailsWith<ApiFailure> {
                        service.saved(target, request.id, FileSavedReceipt(request.sha256))
                    }
                    .status,
            )
            service.upload(sender, request.id, chunk(0, bytes))
            service.finish(sender, request.id)
            assertEquals(
                409,
                assertFailsWith<ApiFailure> {
                        service.saved(target, request.id, FileSavedReceipt(hash(byteArrayOf(4))))
                    }
                    .status,
            )
            for (unauthorized in listOf(sender, other, stranger)) {
                assertEquals(
                    404,
                    assertFailsWith<ApiFailure> {
                            service.saved(
                                unauthorized,
                                request.id,
                                FileSavedReceipt(request.sha256),
                            )
                        }
                        .status,
                )
            }
            for (unauthorized in listOf(target, other, stranger)) {
                assertNull(service.receipts(unauthorized, query).receipts.single().savedAt)
            }
            service.cancel(sender, request.id)
            time += 8 * 86400000L
            val receipt = service.saved(target, request.id, FileSavedReceipt(request.sha256))
            assertEquals(time, receipt.savedAt)
            time += 1000
            assertEquals(
                receipt,
                service.saved(target, request.id, FileSavedReceipt(request.sha256)),
            )
            assertEquals(receipt, service.receipts(sender, query).receipts.single())
            val missing = id()
            val mixed =
                service.receipts(sender, FileReceiptQuery(listOf(request.id, missing))).receipts
            assertEquals(receipt, mixed.first())
            assertEquals(FileReceipt(missing), mixed.last())
            assertEquals(
                400,
                assertFailsWith<ApiFailure> {
                        service.receipts(sender, FileReceiptQuery(List(101) { id() }))
                    }
                    .status,
            )
            assertEquals(
                400,
                assertFailsWith<ApiFailure> {
                        service.receipts(sender, FileReceiptQuery(listOf(request.id, request.id)))
                    }
                    .status,
            )
            identity.revoke(sender, target.deviceId.toString())
            assertEquals(
                401,
                assertFailsWith<ApiFailure> {
                        service.saved(target, request.id, FileSavedReceipt(request.sha256))
                    }
                    .status,
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun receiptMigrationPreservesLegacyFilesAndOnlyTrustsPreviouslyReadyRows() {
        val db = database("8")
        val identity = IdentityService(db)
        val sender = device(identity)
        val target = paired(identity, sender)
        val readyId = id()
        val cancelledId = id()
        val hash = hash(byteArrayOf(1, 2, 3))
        val url = db.transaction { connection ->
            for ((fileId, state) in listOf(readyId to "READY", cancelledId to "CANCELLED")) {
                connection.execute(
                    "INSERT INTO inbox_file(account_id,id,sender_id,sender_name,recipient_id,file_name,size,sha256,blob_key,upload_offset,state,created_at,expires_at) VALUES(?,?,?,?,?,'legacy.bin',3,?,?,3,?,1,9999999999999)",
                    sender.accountId,
                    UUID.fromString(fileId),
                    sender.deviceId,
                    "Desktop",
                    target.deviceId,
                    hash,
                    UUID.randomUUID(),
                    state,
                )
            }
            connection.metaData.url
        }
        val schema = db.transaction { connection ->
            connection.rows("SELECT current_schema()") { it.getString(1) }.single()
        }
        Flyway.configure()
            .dataSource(
                url,
                System.getenv("ULTIMA_TEST_DATABASE_USER"),
                System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"),
            )
            .schemas(schema)
            .defaultSchema(schema)
            .load()
            .migrate()
        db.readWrite { session ->
            val ready = requireNotNull(session.files.find(sender.accountId, readyId))
            assertEquals(3L, ready.file.offset)
            assertTrue(ready.verified)
            assertNull(ready.savedAt)
            assertFalse(requireNotNull(session.files.find(sender.accountId, cancelledId)).verified)
        }
    }
}
