package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.files.*
import app.ultima.server.persistence.*
import java.io.IOException
import java.util.Base64
import java.util.UUID

class FileSharingService(
    private val database: ServerDatabase,
    private val blobs: BlobStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private fun missing(): Nothing =
        throw ApiFailure(404, "shared_file_unavailable", "Shared file is unavailable.")

    fun invite(principal: Principal): ReceiveFileCode =
        database.readWrite(principal) { session ->
            if (session.sharing.liveCodes(principal.accountId, now()) >= 20)
                throw ApiFailure(
                    429,
                    "receive_code_quota",
                    "Wait for existing receive codes to expire.",
                )
            val code = opaqueSecret()
            val expires = now() + 600000
            session.sharing.createCode(
                principal.accountId,
                principal.deviceId,
                sha256(code),
                expires,
            )
            ReceiveFileCode(code, expires)
        }

    fun grant(principal: Principal, request: GrantSharedFile): SharedFileGrant {
        uuid(request.fileId)
        if (!Regex("[0-9a-f]{64}").matches(request.code)) missing()
        val hash = sha256(request.code)
        val recipient =
            database.readWrite(principal) { it.sharing.code(hash)?.account } ?: missing()
        if (recipient == principal.accountId)
            throw ApiFailure(
                400,
                "same_account_share",
                "Use paired-device delivery for your own account.",
            )
        return database.readFileAccess(principal, recipient) { session ->
            val code = session.sharing.code(hash) ?: missing()
            code.grant?.let { id ->
                val old = session.sharing.grant(id, now()) ?: missing()
                if (
                    old.ownerAccountId != principal.accountId.toString() ||
                        old.file.id != request.fileId
                )
                    missing()
                return@readFileAccess old
            }
            if (code.account != recipient || !code.activeDevice || code.expiresAt <= now())
                missing()
            val file = session.files.find(principal.accountId, request.fileId) ?: missing()
            if (
                file.file.senderDeviceId != principal.deviceId.toString() ||
                    file.file.recipientDeviceId != principal.deviceId.toString()
            )
                missing()
            if (
                !file.verified ||
                    file.file.state != FileDeliveryState.READY ||
                    file.file.expiresAt <= now()
            )
                throw ApiFailure(409, "shared_upload_not_ready", "Finish the shared upload first.")
            val existing =
                session.sharing.existing(principal.accountId, request.fileId, recipient, now())
            if (existing?.state == SharedGrantState.REVOKED)
                throw ApiFailure(
                    410,
                    "grant_revoked",
                    "Upload a new delivery; revoked grants cannot be reactivated.",
                )
            if (
                existing == null &&
                    (session.sharing.activeCount(principal.accountId, false, now()) >= 100 ||
                        session.sharing.activeCount(recipient, true, now()) >= 100)
            )
                throw ApiFailure(
                    429,
                    "shared_grant_quota",
                    "At most 100 active account grants are supported.",
                )
            val id =
                existing?.id
                    ?: UUID.randomUUID().toString().also {
                        session.sharing.create(
                            principal.accountId,
                            request.fileId,
                            recipient,
                            it,
                            now(),
                        )
                    }
            session.sharing.bindCode(hash, id)
            requireNotNull(session.sharing.grant(id, now()))
        }
    }

    fun outgoing(principal: Principal) =
        database.readWrite(principal) {
            SharedFileGrants(it.sharing.outgoing(principal.accountId, now()))
        }

    fun incoming(principal: Principal) =
        database.readWrite(principal) {
            SharedFileGrants(it.sharing.incoming(principal.accountId, now()))
        }

    fun revoke(principal: Principal, id: String): SharedFileGrant =
        database.readWrite(principal) { session ->
            uuid(id)
            val grant = session.sharing.grant(id, now()) ?: missing()
            if (grant.ownerAccountId != principal.accountId.toString()) missing()
            session.sharing.revoke(principal.accountId, id)
            requireNotNull(session.sharing.grant(id, now()))
        }

    private fun <T> access(
        principal: Principal,
        id: String,
        block: (RepositorySession, SharedFileGrant) -> T,
    ): T {
        uuid(id)
        val owner =
            database.readWrite(principal) { it.sharing.owner(id, principal.accountId) } ?: missing()
        return database.readFileAccess(principal, owner) { session ->
            val grant = session.sharing.grant(id, now()) ?: missing()
            if (grant.recipientAccountId != principal.accountId.toString()) missing()
            block(session, grant)
        }
    }

    fun download(principal: Principal, id: String, offset: Long, count: Int): FileChunk =
        access(principal, id) { session, grant ->
            if (grant.state != SharedGrantState.ACTIVE)
                throw ApiFailure(
                    410,
                    "shared_grant_ended",
                    "This file grant is revoked or expired.",
                )
            if (offset !in 0..grant.file.size || count !in 1..FILE_CHUNK_BYTES)
                throw ApiFailure(400, "invalid_file_chunk", "Invalid download range.")
            val record =
                session.files.find(UUID.fromString(grant.ownerAccountId), grant.file.id)
                    ?: missing()
            try {
                FileChunk(
                    offset,
                    Base64.getEncoder()
                        .encodeToString(blobs.read(record.blobKey, offset, count, record.file.size)),
                )
            } catch (_: IOException) {
                throw ApiFailure(503, "file_storage_unavailable", "File storage is unavailable.")
            }
        }

    fun saved(principal: Principal, id: String, receipt: FileSavedReceipt): FileReceipt =
        access(principal, id) { session, grant ->
            val file =
                session.files.find(UUID.fromString(grant.ownerAccountId), grant.file.id)
                    ?: missing()
            if (!file.verified || receipt.sha256 != file.file.sha256)
                throw ApiFailure(
                    409,
                    "invalid_file_receipt",
                    "Receipt must match a verified upload.",
                )
            FileReceipt(id, session.sharing.saved(id, principal.deviceId, now()))
        }
}
