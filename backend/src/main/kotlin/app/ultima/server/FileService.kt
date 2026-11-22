package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.files.*
import app.ultima.server.persistence.*
import java.io.IOException
import java.util.Base64
import java.util.UUID

/** Offset, quota, recipient and state transitions are serialized by the existing account lock. */
class FileService(
    private val database: ServerDatabase,
    private val blobs: BlobStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private fun <T> storage(block: () -> T): T =
        try {
            block()
        } catch (_: BlobIntegrityFailure) {
            throw ApiFailure(
                409,
                "file_integrity",
                "File integrity or persisted offset needs attention.",
            )
        } catch (_: IOException) {
            throw ApiFailure(
                503,
                "file_storage_unavailable",
                "File storage is unavailable; retry without discarding the upload.",
            )
        }

    private fun reap(session: RepositorySession, account: UUID) {
        session.files.expire(account, now())
        session.files.purgeable(account).forEach { record ->
            storage { blobs.delete(record.blobKey) }
            session.files.markPurged(account, record.file.id)
        }
    }

    private fun stored(
        session: RepositorySession,
        principal: Principal,
        id: String,
    ): StoredInboxFile {
        uuid(id)
        val record =
            session.files.find(principal.accountId, id)
                ?: throw ApiFailure(404, "file_not_found", "File is unavailable.")
        if (
            record.file.expiresAt <= now() ||
                record.file.state in setOf(FileDeliveryState.EXPIRED, FileDeliveryState.CANCELLED)
        )
            throw ApiFailure(410, "file_expired", "File delivery is no longer available.")
        return record
    }

    private fun source(record: StoredInboxFile, principal: Principal) {
        if (record.file.senderDeviceId != principal.deviceId.toString())
            throw ApiFailure(
                403,
                "file_forbidden",
                "Only the source device can change this upload.",
            )
    }

    private fun recipient(record: StoredInboxFile, principal: Principal) {
        if (
            record.file.recipientDeviceId != principal.deviceId.toString() ||
                record.file.state != FileDeliveryState.READY
        )
            throw ApiFailure(404, "file_not_found", "File is unavailable.")
    }

    fun begin(principal: Principal, request: StartFileUpload): InboxFile =
        begin(principal, request, false)

    fun beginShared(principal: Principal, request: StartFileUpload): InboxFile {
        if (request.recipientDeviceId != principal.deviceId.toString())
            throw ApiFailure(400, "invalid_shared_upload", "Shared uploads must be source-owned.")
        return begin(principal, request, true)
    }

    private fun begin(principal: Principal, request: StartFileUpload, sharing: Boolean): InboxFile =
        database.readWrite(principal) { session ->
            uuid(request.id)
            uuid(request.recipientDeviceId)
            if (
                request.fileName.isBlank() ||
                    request.fileName in setOf(".", "..") ||
                    request.fileName.toByteArray(Charsets.UTF_8).size > 255 ||
                    request.fileName.any { it == '/' || it == '\\' || it.isISOControl() } ||
                    request.size !in 0..FILE_MAX_BYTES ||
                    !Regex("[0-9a-f]{64}").matches(request.sha256)
            )
                throw ApiFailure(
                    400,
                    "invalid_file",
                    "Use a safe display name, SHA-256 and file size up to 64 MiB.",
                )
            reap(session, principal.accountId)
            val existing = session.files.find(principal.accountId, request.id)
            if (existing != null) {
                val file = existing.file
                if (
                    file.senderDeviceId != principal.deviceId.toString() ||
                        request.recipientDeviceId != file.recipientDeviceId ||
                        request.fileName != file.fileName ||
                        request.size != file.size ||
                        request.sha256 != file.sha256
                )
                    throw ApiFailure(
                        409,
                        "file_id_reused",
                        "Upload identifier was reused with different content.",
                    )
                return@readWrite stored(session, principal, request.id).file
            }
            if (
                (!sharing && request.recipientDeviceId == principal.deviceId.toString()) ||
                    !session.sync.recipientExists(
                        principal.accountId,
                        request.recipientDeviceId,
                        false,
                    )
            )
                throw ApiFailure(
                    403,
                    "file_recipient_unavailable",
                    "Choose another active paired device.",
                )
            if (
                session.files.reservedCount(principal.accountId) >= 100 ||
                    session.files.reservedBytes(principal.accountId) + request.size >
                        FILE_ACCOUNT_QUOTA
            )
                throw ApiFailure(
                    429,
                    "file_quota",
                    "Account file storage quota is reached; cancel uploads or wait for expiry.",
                )
            val timestamp = now()
            session.files
                .reserve(
                    principal,
                    request,
                    session.identities.identity(principal).deviceName,
                    UUID.randomUUID().toString(),
                    timestamp,
                    timestamp + 7 * 86400000L,
                )
                .file
        }

    fun status(principal: Principal, id: String): InboxFile =
        database.readWrite(principal) { session ->
            val record = stored(session, principal, id)
            if (record.file.senderDeviceId != principal.deviceId.toString())
                recipient(record, principal)
            record.file
        }

    fun upload(principal: Principal, id: String, chunk: FileChunk): InboxFile {
        if (chunk.offset < 0 || chunk.data.length > ((FILE_CHUNK_BYTES + 2) / 3) * 4)
            throw ApiFailure(400, "invalid_file_chunk", "Chunk exceeds the supported bound.")
        val data =
            try {
                Base64.getDecoder().decode(chunk.data)
            } catch (_: IllegalArgumentException) {
                throw ApiFailure(400, "invalid_file_chunk", "Invalid base64.")
            }
        if (data.isEmpty() || data.size > FILE_CHUNK_BYTES)
            throw ApiFailure(400, "invalid_file_chunk", "Use a nonempty chunk up to 256 KiB.")
        return database.readWrite(principal) { session ->
            val record = stored(session, principal, id)
            source(record, principal)
            val file = record.file
            if (file.state != FileDeliveryState.UPLOADING)
                throw ApiFailure(409, "upload_complete", "This upload is already finalized.")
            if (chunk.offset > file.size || data.size > file.size - chunk.offset)
                throw ApiFailure(400, "invalid_file_chunk", "Chunk exceeds declared file size.")
            if (chunk.offset < file.offset) {
                if (
                    chunk.offset + data.size > file.offset ||
                        !storage { blobs.matches(record.blobKey, chunk.offset, data) }
                )
                    throw ApiFailure(
                        409,
                        "file_offset_conflict",
                        "Retry data does not match the committed bytes.",
                    )
                return@readWrite file
            }
            if (chunk.offset != file.offset)
                throw ApiFailure(
                    409,
                    "file_offset_conflict",
                    "Refresh upload status before continuing.",
                )
            storage { blobs.append(record.blobKey, chunk.offset, data) }
            session.files.advance(principal.accountId, id, chunk.offset + data.size)
            file.copy(offset = chunk.offset + data.size)
        }
    }

    fun finish(principal: Principal, id: String): InboxFile =
        database.readWrite(principal) { session ->
            val record = stored(session, principal, id)
            source(record, principal)
            if (record.file.state == FileDeliveryState.READY) return@readWrite record.file
            if (record.file.offset != record.file.size)
                throw ApiFailure(409, "file_incomplete", "Upload all bytes before finalizing.")
            storage { blobs.finish(record.blobKey, record.file.size, record.file.sha256) }
            session.files.state(principal.accountId, id, FileDeliveryState.READY)
            record.file.copy(state = FileDeliveryState.READY)
        }

    fun list(principal: Principal): InboxFileList =
        database.readWrite(principal) { session ->
            reap(session, principal.accountId)
            InboxFileList(session.files.incoming(principal, now()))
        }

    fun download(principal: Principal, id: String, offset: Long, count: Int): FileChunk =
        database.readWrite(principal) { session ->
            val record = stored(session, principal, id)
            recipient(record, principal)
            if (offset !in 0..record.file.size || count !in 1..FILE_CHUNK_BYTES)
                throw ApiFailure(400, "invalid_file_chunk", "Invalid download range.")
            FileChunk(
                offset,
                Base64.getEncoder()
                    .encodeToString(
                        storage { blobs.read(record.blobKey, offset, count, record.file.size) }
                    ),
            )
        }

    fun saved(principal: Principal, id: String, request: FileSavedReceipt): FileReceipt =
        database.readWrite(principal) { session ->
            uuid(id)
            val record =
                session.files.find(principal.accountId, id)
                    ?: throw ApiFailure(404, "file_not_found", "File is unavailable.")
            if (record.file.recipientDeviceId != principal.deviceId.toString())
                throw ApiFailure(404, "file_not_found", "File is unavailable.")
            if (!record.verified || request.sha256 != record.file.sha256)
                throw ApiFailure(
                    409,
                    "invalid_file_receipt",
                    "Receipt must match a verified upload.",
                )
            // A previously saved copy may be reported after expiry/revocation or a lost reply.
            session.files.recordSaved(principal.accountId, id, now())
            FileReceipt(id, requireNotNull(session.files.find(principal.accountId, id)).savedAt)
        }

    fun receipts(principal: Principal, request: FileReceiptQuery): FileReceiptList {
        if (request.ids.size > 100 || request.ids.distinct().size != request.ids.size)
            throw ApiFailure(
                400,
                "invalid_file_receipt_query",
                "Query up to 100 unique upload IDs.",
            )
        request.ids.forEach(::uuid)
        return database.readWrite(principal) { session ->
            FileReceiptList(
                request.ids.map { id ->
                    val record = session.files.find(principal.accountId, id)
                    // Missing/unauthorized IDs reveal no receipt and do not poison the batch.
                    FileReceipt(
                        id,
                        record
                            ?.takeIf {
                                it.file.senderDeviceId == principal.deviceId.toString()
                            }
                            ?.savedAt,
                    )
                }
            )
        }
    }

    fun cancel(principal: Principal, id: String) {
        database.readWrite(principal) { session ->
            uuid(id)
            val record =
                session.files.find(principal.accountId, id)
                    ?: throw ApiFailure(404, "file_not_found", "File is unavailable.")
            source(record, principal)
            if (record.file.state != FileDeliveryState.EXPIRED)
                session.files.state(principal.accountId, id, FileDeliveryState.CANCELLED)
        }
        // Revocation commits before physical deletion; a failed purge retains its quota
        // reservation.
        database.readWrite(principal) { reap(it, principal.accountId) }
    }
}
