package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.persistence.ServerDatabase
import kotlinx.serialization.encodeToString

/**
 * Immutable, explicitly addressed delivery. The authenticated account transaction serializes
 * quota/idempotence checks.
 */
class InboxService(
    private val database: ServerDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun send(principal: Principal, request: SendInboxText): InboxText =
        database.readWrite(principal) { session ->
            uuid(request.id)
            uuid(request.recipientDeviceId)
            // A file is only named here: the transfer has its own queue and may arrive later.
            request.fileId?.let(::uuid)
            if (
                (request.text.isBlank() && request.fileId == null) ||
                    request.text.toByteArray(Charsets.UTF_8).size > INBOX_TEXT_MAX_BYTES
            )
                throw ApiFailure(400, "invalid_inbox_text", "Send nonempty text up to 16 KiB.")
            if (request.recipientDeviceId == principal.deviceId.toString())
                throw ApiFailure(400, "invalid_inbox_recipient", "Choose another paired device.")
            val hash = sha256(syncJson.encodeToString(request))
            val existing = session.inbox.find(principal.accountId, request.id)
            if (existing != null) {
                if (
                    existing.message.senderDeviceId != principal.deviceId.toString() ||
                        existing.requestHash != hash
                )
                    throw ApiFailure(409, "inbox_id_reused", "Message identifier was reused.")
                if (existing.expired || existing.message.expiresAt <= now())
                    throw ApiFailure(
                        410,
                        "inbox_expired",
                        "Message expired; it was not sent again.",
                    )
                return@readWrite existing.message
            }
            if (
                !session.sync.recipientExists(principal.accountId, request.recipientDeviceId, false)
            )
                throw ApiFailure(403, "inbox_recipient_unavailable", "Recipient is unavailable.")
            val timestamp = now()
            session.inbox.expire(principal.accountId, timestamp)
            if (session.inbox.count(principal.accountId) >= 1000)
                throw ApiFailure(
                    429,
                    "inbox_quota",
                    "Account text inbox quota reached. Retry after older messages expire.",
                )
            session.inbox.insert(
                principal,
                request,
                session.identities.identity(principal).deviceName,
                hash,
                timestamp,
                timestamp + 7 * 86400000L,
            )
        }

    private fun receiptIds(request: TextReceiptQuery) {
        if (request.ids.size > 100 || request.ids.distinct().size != request.ids.size)
            throw ApiFailure(400, "invalid_text_receipts", "Use up to 100 unique IDs.")
        request.ids.forEach(::uuid)
    }

    fun received(principal: Principal, request: TextReceiptQuery): TextReceipts {
        receiptIds(request)
        return database.readWrite(principal) { s ->
            TextReceipts(
                request.ids.map { TextReceipt(it, s.inbox.received(principal, it, now())) }
            )
        }
    }

    fun receipts(principal: Principal, request: TextReceiptQuery): TextReceipts {
        receiptIds(request)
        return database.readWrite(principal) { s ->
            TextReceipts(request.ids.map { TextReceipt(it, s.inbox.receipt(principal, it)) })
        }
    }

    fun pull(principal: Principal, cursor: Long): InboxTextPage =
        database.readWrite(principal) { session ->
            if (cursor < 0) throw ApiFailure(400, "invalid_cursor", "Cursor must be nonnegative.")
            val timestamp = now()
            session.inbox.expire(principal.accountId, timestamp)
            val rows = session.inbox.page(principal, cursor, timestamp)
            val page = rows.take(100)
            InboxTextPage(page, page.lastOrNull()?.sequence ?: cursor, rows.size > 100)
        }
}
