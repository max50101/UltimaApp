package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.File_job
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import java.nio.file.*
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One bounded transfer step at a time; commands persist intent without waiting on network work. */
class DesktopFileTransfers(
    driver: SqlDriver,
    private val dispatcher: CoroutineDispatcher,
    private val sync: SqlServerSync,
    private val transport: SyncTransport,
    directory: Path,
    private val now: () -> Long = System::currentTimeMillis,
) : FileTransfers {
    private val database = UltimaDatabase(driver)
    private val q = database.fileJobsQueries
    private val sharing = DesktopFileSharing(driver, dispatcher, sync, transport, now)
    private val shared = database.sharingQueries
    private val receipts = database.fileReceiptsQueries
    private val receiptWorker = SqlFileReceipts(driver, dispatcher, sync, transport, now)
    private val files = TransferFiles(directory.resolve(".ultima-transfer-cache"))
    private val worker = Mutex()
    private val preparing = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastList = 0L

    override suspend fun refresh() {
        sync.transferAccount()?.let { account -> db { receipts.refresh(account.accountId) } }
        sharing.refresh()
        lastList = 0L
    }

    override suspend fun receiveCode() = sharing.invite()

    override suspend fun revokeGrant(id: String) = sharing.revoke(id)

    override suspend fun grant(fileId: String, code: String) {
        val a = account()
        val row = job(a.accountId, fileId)
        if (
            row.direction != "OUTGOING" ||
                row.source_device != row.recipient ||
                row.phase != "UPLOADED"
        )
            throw SyncFailure("Choose an uploaded sharing source first.")
        sharing.grant(fileId, code)
    }

    private class ChecksumFailure : Exception()

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    private suspend fun account() =
        sync.transferAccount() ?: throw SyncFailure("Pair and unlock this workspace first.")

    private suspend fun job(owner: String, id: String) = db {
        q.job(owner, id).executeAsOneOrNull()
            ?: throw SyncFailure("Transfer is no longer available.")
    }

    private fun validName(name: String) =
        name.isNotBlank() &&
            name !in setOf(".", "..") &&
            name.toByteArray().size <= 255 &&
            name.none { it == '/' || it == '\\' || it.isISOControl() }

    private fun capacity(owner: String, size: Long) {
        if (
            q.reservedCount(owner).executeAsOne() >= 8 ||
                q.reservedBytes(owner).executeAsOne() + size > FILE_ACCOUNT_QUOTA
        )
            throw SyncFailure(
                "The local file cache is full (8 transfers / 256 MiB). Cancel unfinished transfers or let them complete."
            )
    }

    override suspend fun status(): FileTransferStatus {
        val account = sync.transferAccount() ?: return FileTransferStatus()
        val sharingState = sharing.status(account)
        return db {
            val attached =
                database.inboxQueries.attached(account.accountId).executeAsList().toSet()
            FileTransferStatus(
                true,
                q.recent(account.accountId).executeAsList().map {
                    val receipt = receipts.receipt(account.accountId, it.id).executeAsOneOrNull()
                    FileTransferItem(
                        it.id,
                        it.name,
                        it.peer,
                        it.size,
                        it.progress,
                        TransferDirection.valueOf(it.direction),
                        TransferPhase.valueOf(it.phase),
                        it.destination,
                        it.error,
                        it.direction == "OUTGOING" && it.source_device == it.recipient,
                        receipt?.saved_at,
                        receipt?.pending == 1L,
                        receipt?.error,
                        it.id in attached,
                        it.source_device,
                    )
                },
                q.notice().executeAsOneOrNull(),
                sharingState,
            )
        }
    }

    override suspend fun queueUpload(recipient: String, source: String): String {
        val account = account()
        val peer =
            if (recipient == "@share") PairedDevice(account.deviceId, "Shared file source", false)
            else
                sync.inboxStatus().devices.firstOrNull {
                    it.id == recipient && it.id != account.deviceId
                } ?: throw SyncFailure("Refresh Inbox and choose another paired device.")
        return withContext(Dispatchers.IO) {
            val (path, attributes) = files.source(source)
            val name = Path.of(source).fileName.toString()
            if (!validName(name))
                throw SyncFailure(
                    "Rename the file without path separators/control characters and keep its name within 255 UTF-8 bytes."
                )
            val id = UUID.randomUUID().toString()
            val nonce = UUID.randomUUID().toString()
            preparing.add(id)
            try {
                db {
                    capacity(account.accountId, attributes.size())
                    q.insertJob(
                        account.accountId,
                        id,
                        nonce,
                        "OUTGOING",
                        account.deviceId,
                        peer.id,
                        peer.name,
                        name,
                        attributes.size(),
                        "",
                        "PREPARING",
                        1,
                        now(),
                        0,
                    )
                }
                val hash = files.snapshot(path, attributes, nonce)
                db { q.prepared(hash, account.accountId, id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                db {
                    q.fail(
                        "FAILED",
                        "File preparation failed; the original file was not changed. Cancel this entry and choose it again.",
                        0,
                        0,
                        account.accountId,
                        id,
                    )
                }
                if (failure is SyncFailure) throw failure
                throw SyncFailure("Could not prepare this file. The original is unchanged.")
            } finally {
                preparing.remove(id)
            }
            id
        }
    }

    override suspend fun save(id: String, destination: String) {
        val account = account()
        worker.withLock {
            withContext(Dispatchers.IO) {
                val target = files.canonicalDestination(destination)
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                    throw SyncFailure(
                        "Destination already exists. Choose a different name; existing files are never replaced."
                    )
                val row = job(account.accountId, id)
                if (
                    row.direction != "INCOMING" ||
                        row.phase !in setOf("AVAILABLE", "FAILED", "CANCELLED", "DOWNLOADED")
                )
                    throw SyncFailure("This download is already active or unavailable.")
                if (row.expires_at <= now()) throw SyncFailure("Server delivery expired.")
                files.cleanupStaging(row.nonce, row.destination)
                if (row.restart_required == 1L) {
                    files.cleanup(row.nonce, null)
                    db { q.resetProgress(row.owner_id, row.id) }
                }
                db {
                    if (row.cache_retained == 0L) {
                        capacity(account.accountId, row.size)
                        q.resetProgress(account.accountId, id)
                    }
                    q.save(target.toString(), account.accountId, id)
                }
            }
        }
    }

    override suspend fun retry(id: String) {
        val account = account()
        worker.withLock {
            val row = job(account.accountId, id)
            if (row.phase != "FAILED") return@withLock
            if (row.direction == "OUTGOING" && row.sha256.isBlank())
                throw SyncFailure(
                    "Cancel the interrupted preparation and choose the source file again."
                )
            if (row.direction == "INCOMING" && row.destination == null)
                throw SyncFailure("Choose Save as first.")
            if (row.restart_required == 1L) {
                withContext(Dispatchers.IO) { files.cleanup(row.nonce, row.destination) }
                db { q.resetProgress(account.accountId, id) }
            }
            db {
                q.phase(
                    if (row.direction == "OUTGOING") "QUEUED" else "DOWNLOADING",
                    account.accountId,
                    id,
                )
            }
        }
    }

    override suspend fun cancel(id: String) {
        val account = account()
        db {
            val row =
                q.job(account.accountId, id).executeAsOneOrNull()
                    ?: throw SyncFailure("File is unavailable.")
            if (row.phase in setOf("DOWNLOADED", "CANCELLED", "EXPIRED")) return@db
            q.phase(
                if (row.direction == "OUTGOING") "CANCEL_PENDING" else "CANCELLED",
                account.accountId,
                id,
            )
        }
    }

    private suspend fun <T> connection(
        owner: String,
        block: suspend (LinkedAccount, String) -> T,
    ): T = sync.withFileConnection(owner, block)

    private fun validate(ticket: InboxFile, row: File_job) {
        if (
            ticket.id != row.id ||
                ticket.senderDeviceId != row.source_device ||
                ticket.recipientDeviceId != row.recipient ||
                ticket.fileName != row.name ||
                ticket.size != row.size ||
                ticket.sha256 != row.sha256 ||
                ticket.offset !in 0..row.size ||
                (ticket.state == FileDeliveryState.READY && ticket.offset != row.size) ||
                ticket.expiresAt <= ticket.createdAt ||
                ticket.state !in setOf(FileDeliveryState.UPLOADING, FileDeliveryState.READY)
        )
            throw SyncFailure("Server returned inconsistent file metadata.")
    }

    private suspend fun upload(row: File_job) {
        val ticket =
            connection(row.owner_id) { a, t ->
                val request = StartFileUpload(row.id, row.recipient, row.name, row.size, row.sha256)
                if (row.source_device == row.recipient)
                    transport.beginSharedFileUpload(a.connection, t, request)
                else transport.beginFileUpload(a.connection, t, request)
            }
        validate(ticket, row)
        if (job(row.owner_id, row.id).phase == "CANCEL_PENDING") return
        if (ticket.state == FileDeliveryState.READY) {
            db {
                q.progress(row.size, "UPLOADED", ticket.expiresAt, row.owner_id, row.id)
                if (row.source_device != row.recipient) receipts.watch(row.owner_id, row.id)
            }
            return
        }
        if (ticket.offset == row.size) {
            val finished =
                connection(row.owner_id) { a, t ->
                    transport.finishFileUpload(a.connection, t, row.id)
                }
            validate(finished, row)
            if (finished.state != FileDeliveryState.READY)
                throw SyncFailure("Server did not verify the uploaded file.")
            db {
                q.progress(row.size, "UPLOADED", finished.expiresAt, row.owner_id, row.id)
                if (row.source_device != row.recipient) receipts.watch(row.owner_id, row.id)
            }
        } else {
            val count = minOf(FILE_CHUNK_BYTES.toLong(), row.size - ticket.offset).toInt()
            val bytes =
                withContext(Dispatchers.IO) {
                    files.read(row.nonce, ticket.offset, count, row.size)
                }
            val ack =
                connection(row.owner_id) { a, t ->
                    transport.uploadFileChunk(
                        a.connection,
                        t,
                        row.id,
                        FileChunk(ticket.offset, Base64.getEncoder().encodeToString(bytes)),
                    )
                }
            validate(ack, row)
            if (ack.offset < ticket.offset + count)
                throw SyncFailure("Server did not commit the file chunk.")
            db { q.progress(ack.offset, "UPLOADING", ack.expiresAt, row.owner_id, row.id) }
        }
    }

    private suspend fun chunk(row: File_job, offset: Long): ByteArray {
        val count = minOf(FILE_CHUNK_BYTES.toLong(), row.size - offset).toInt()
        val chunk =
            connection(row.owner_id) { a, t ->
                if (db { shared.isDownload(row.owner_id, row.id).executeAsOneOrNull() } != null)
                    transport.downloadSharedFileChunk(
                        a.connection,
                        t,
                        row.id,
                        offset,
                        count,
                    )
                else transport.downloadFileChunk(a.connection, t, row.id, offset, count)
            }
        val bytes =
            try {
                Base64.getDecoder().decode(chunk.data)
            } catch (_: IllegalArgumentException) {
                throw SyncFailure("Invalid download chunk.")
            }
        if (chunk.offset != offset || bytes.size != count)
            throw SyncFailure("Server returned an invalid download range.")
        return bytes
    }

    // Preview has no destination, transfer progress or "saved" receipt. Verify before decoding.
    override suspend fun preview(id: String): ByteArray = withContext(Dispatchers.IO) {
        val row = job(account().accountId, id)
        if (row.direction != "INCOMING" || row.phase !in setOf("AVAILABLE", "DOWNLOADED", "FAILED", "CANCELLED") ||
            !previewableImage(row.name, row.size) || row.expires_at <= now())
            throw SyncFailure("Image unavailable or expired.")
        val result = ByteArray(row.size.toInt())
        var offset = 0
        while (offset < result.size) {
            ensureActive()
            val block = chunk(row, offset.toLong())
            block.copyInto(result, offset)
            offset += block.size
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(result).joinToString("") { "%02x".format(it) }
        if (digest != row.sha256) throw SyncFailure("Image verification failed.")
        result
    }

    private suspend fun download(row: File_job) {
        if (row.progress < row.size) {
            val bytes = chunk(row, row.progress)
            if (job(row.owner_id, row.id).phase != "DOWNLOADING") return
            withContext(Dispatchers.IO) {
                try {
                    files.write(row.nonce, row.progress, bytes)
                } catch (_: SyncFailure) {
                    throw ChecksumFailure()
                }
            }
            db {
                q.progress(
                    row.progress + bytes.size,
                    "DOWNLOADING",
                    row.expires_at,
                    row.owner_id,
                    row.id,
                )
            }
            return
        }
        val destination = row.destination ?: throw SyncFailure("Choose Save as first.")
        val staged =
            withContext(Dispatchers.IO) {
                if (row.size == 0L) files.write(row.nonce, 0, byteArrayOf())
                try {
                    if (files.hash(files.cache(row.nonce), row.size) != row.sha256)
                        throw ChecksumFailure()
                } catch (_: SyncFailure) {
                    throw ChecksumFailure()
                }
                files.stage(row.nonce, destination, row.size, row.sha256)
            }
        // Publication and cancellation serialize in SQLite; only a short rename/fsync is inside it.
        db {
            if (q.job(row.owner_id, row.id).executeAsOne().phase == "DOWNLOADING") {
                files.publish(staged, destination)
                q.progress(row.size, "DOWNLOADED", row.expires_at, row.owner_id, row.id)
                receipts.watch(row.owner_id, row.id)
                receipts.queue(row.owner_id, row.id)
            }
        }
    }

    private suspend fun cleanup(row: File_job) {
        withContext(Dispatchers.IO) { files.cleanup(row.nonce, row.destination) }
        db { q.releaseCache(row.owner_id, row.id) }
    }

    private suspend fun list(account: LinkedAccount) {
        val offered =
            connection(account.accountId) { a, t -> transport.inboxFiles(a.connection, t) }.files
        if (offered.size > 100)
            throw SyncFailure("Server file listing exceeds the supported limit.")
        db {
            offered.forEach { file ->
                UUID.fromString(file.id)
                if (
                    file.recipientDeviceId != account.deviceId ||
                        file.senderDeviceId == account.deviceId ||
                        !validName(file.fileName) ||
                        file.size !in 0..FILE_MAX_BYTES ||
                        !Regex("[0-9a-f]{64}").matches(file.sha256) ||
                        file.offset != file.size ||
                        file.state != FileDeliveryState.READY ||
                        file.expiresAt <= file.createdAt
                )
                    throw SyncFailure("Server returned invalid recipient file metadata.")
                q.insertJob(
                    account.accountId,
                    file.id,
                    UUID.randomUUID().toString(),
                    "INCOMING",
                    file.senderDeviceId,
                    file.recipientDeviceId,
                    file.senderName,
                    file.fileName,
                    file.size,
                    file.sha256,
                    "AVAILABLE",
                    0,
                    file.createdAt,
                    file.expiresAt,
                )
            }
            q.clearNotice()
        }
    }

    private suspend fun sharedOffers(account: LinkedAccount) {
        val offers = sharing.offers(account)
        db {
            for (g in offers) {
                val f = g.file
                if (
                    !validName(f.fileName) ||
                        f.size !in 0..FILE_MAX_BYTES ||
                        !Regex("[0-9a-f]{64}").matches(f.sha256) ||
                        f.offset != f.size
                )
                    throw SyncFailure("Invalid shared file metadata.")
                val existing = q.job(account.accountId, g.id).executeAsOneOrNull()
                if (
                    existing != null &&
                        (existing.direction != "INCOMING" ||
                            existing.sha256 != f.sha256 ||
                            existing.source_device != f.senderDeviceId ||
                            shared.isDownload(account.accountId, g.id).executeAsOneOrNull() == null)
                )
                    throw SyncFailure("Shared file identifier conflicts with local records.")
                q.insertJob(
                    account.accountId,
                    g.id,
                    UUID.randomUUID().toString(),
                    "INCOMING",
                    f.senderDeviceId,
                    account.deviceId,
                    g.ownerName,
                    f.fileName,
                    f.size,
                    f.sha256,
                    if (g.state == SharedGrantState.ACTIVE) "AVAILABLE" else "EXPIRED",
                    0,
                    f.createdAt,
                    f.expiresAt,
                )
                shared.markDownload(account.accountId, g.id)
                if (
                    g.state != SharedGrantState.ACTIVE &&
                        existing?.phase !in setOf("DOWNLOADED", "CANCELLED")
                )
                    q.phase("EXPIRED", account.accountId, g.id)
            }
        }
    }

    override suspend fun step(): Boolean = worker.withLock {
        val account = sync.transferAccount() ?: return@withLock false
        val timestamp = now()
        if (sharing.step(account, true)) return@withLock true
        if (lastList == 0L || timestamp < lastList || timestamp - lastList >= 15000) {
            lastList = timestamp
            try {
                list(account)
                sharedOffers(account)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                db {
                    q.setNotice(
                        if (failure is TransportFailure && failure.status in setOf(404, 501))
                            "Update the backend to enable file transfers. Queued files are retained."
                        else
                            "File list is offline. Connect in Server or wait for retry; cached files are retained."
                    )
                }
            }
        }
        val rows = db {
            q.allJobs(account.accountId).executeAsList()
        }
            .sortedBy {
                if (it.phase == "CANCEL_PENDING") 0
                else if (
                    it.cache_retained == 1L &&
                        it.phase in setOf("UPLOADED", "DOWNLOADED", "CANCELLED", "EXPIRED")
                )
                    1
                else 2
            }
        for (row in rows) {
            if (row.id in preparing || row.next_attempt > timestamp) continue
            if (
                row.expires_at in 1..timestamp &&
                    row.phase !in setOf("DOWNLOADED", "CANCELLED", "EXPIRED")
            ) {
                db { q.phase("EXPIRED", row.owner_id, row.id) }
                return@withLock true
            }
            try {
                if (
                    row.cache_retained == 1L &&
                        (row.phase in setOf("UPLOADED", "DOWNLOADED", "CANCELLED", "EXPIRED") ||
                            row.phase == "FAILED" && row.sha256.isBlank())
                ) {
                    cleanup(row)
                    return@withLock true
                }
                when (row.phase) {
                    "PREPARING" ->
                        db {
                            q.fail(
                                "FAILED",
                                "Preparation was interrupted; cancel and choose the source again.",
                                0,
                                0,
                                row.owner_id,
                                row.id,
                            )
                        }
                    "QUEUED",
                    "UPLOADING" -> upload(row)
                    "DOWNLOADING" -> download(row)
                    "CANCEL_PENDING" -> {
                        try {
                            connection(row.owner_id) { a, t ->
                                transport.cancelFileUpload(a.connection, t, row.id).also {
                                    if (!it.accepted)
                                        throw SyncFailure("Server did not confirm cancellation.")
                                }
                            }
                        } catch (failure: TransportFailure) {
                            if (failure.status !in setOf(404, 410)) throw failure
                        }
                        db { q.phase("CANCELLED", row.owner_id, row.id) }
                    }
                    else -> continue
                }
                return@withLock true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (job(row.owner_id, row.id).phase != row.phase) continue
                when {
                    failure is ChecksumFailure ->
                        db {
                            q.fail(
                                "FAILED",
                                "Downloaded checksum does not match. Retry to start over; no destination file was published.",
                                1,
                                0,
                                row.owner_id,
                                row.id,
                            )
                        }
                    failure is TransportFailure && failure.status == 410 ->
                        db { q.phase("EXPIRED", row.owner_id, row.id) }
                    failure is TransportFailure &&
                        failure.status in setOf(400, 403, 409, 413, 404, 501) ->
                        db {
                            q.fail(
                                "FAILED",
                                "File request rejected. Check recipient/backend or cancel and choose the file again.",
                                0,
                                0,
                                row.owner_id,
                                row.id,
                            )
                        }
                    failure is FileSystemException || failure is SyncFailure ->
                        db {
                            q.fail(
                                "FAILED",
                                if (failure is SyncFailure) failure.message
                                else
                                    "Local file/cache is unavailable. Retry or choose another destination.",
                                if (row.direction == "INCOMING" && failure is FileSystemException) 1
                                else 0,
                                0,
                                row.owner_id,
                                row.id,
                            )
                        }
                    else ->
                        db {
                            q.waitForRetry(
                                "Waiting for connection or server storage; progress is retained.",
                                timestamp + 5000,
                                row.owner_id,
                                row.id,
                            )
                        }
                }
            }
        }
        if (receiptWorker.step(account.accountId)) true else sharing.step(account)
    }
}
