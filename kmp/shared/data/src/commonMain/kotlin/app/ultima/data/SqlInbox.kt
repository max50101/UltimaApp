package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Durable immutable sends; network calls happen outside SQLite transactions under the connection
 * gate.
 */
internal class SqlInbox(
    private val database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
    private val now: () -> Long,
) {
    private val q = database.inboxQueries
    private val receipts = database.textReceiptsQueries
    private val receiptSync = SqlTextReceipts(database, dispatcher, transport, now)

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    /** Other active devices of the account as last fetched; empty while unlinked or locked. */
    suspend fun devices(account: LinkedAccount?): List<PairedDevice> = db {
        if (account == null) emptyList()
        else
            q.devices(account.accountId).executeAsList().map { PairedDevice(it.id, it.name, false) }
    }

    suspend fun status(account: LinkedAccount?): InboxStatus = db {
        if (account == null || database.recoveryQueries.locked().executeAsOne() != 0L)
            return@db InboxStatus()
        InboxStatus(
            true,
            q.devices(account.accountId).executeAsList().map {
                PairedDevice(it.id, it.name, false)
            },
            q.recent(account.accountId).executeAsList().map {
                val receipt = receipts.receipt(account.accountId, it.id).executeAsOneOrNull()
                InboxItem(
                    it.id,
                    it.peer,
                    it.body,
                    InboxDelivery.valueOf(it.status),
                    it.created_at,
                    it.error,
                    receipt?.received_at,
                    receipt?.notice,
                    it.file_id,
                )
            },
            q.notice().executeAsOneOrNull(),
        )
    }

    suspend fun queue(
        account: LinkedAccount,
        recipient: String,
        text: String,
        fileId: String? = null,
    ) = db {
        if (database.recoveryQueries.locked().executeAsOne() != 0L)
            throw SyncFailure("Unlock this workspace first.")
        if (
            (text.isBlank() && fileId == null) ||
                text.encodeToByteArray().size > INBOX_TEXT_MAX_BYTES
        )
            throw SyncFailure("Send nonempty text up to 16 KiB.")
        val device =
            q.devices(account.accountId).executeAsList().firstOrNull { it.id == recipient }
                ?: throw SyncFailure("Refresh and choose another paired device.")
        if (q.waitingCount(account.accountId).executeAsOne() >= 100)
            throw SyncFailure("At most 100 text sends can wait in the local queue.")
        q.cache(
            account.accountId,
            Uuid.random().toString(),
            recipient,
            device.name,
            text,
            now(),
            "QUEUED",
            fileId,
        )
    }

    suspend fun retry(account: LinkedAccount): Unit = db {
        receipts.refresh(account.accountId)
        q.retry(account.accountId)
        q.clearNotice()
    }

    suspend fun cancel(account: LinkedAccount, id: String): Unit = db {
        q.cancel(account.accountId, id)
    }

    suspend fun refreshDevices(account: LinkedAccount, token: String) {
        val devices =
            transport.devices(account.connection, token).filter {
                !it.revoked && it.id != account.deviceId
            }
        db {
            q.clearDevices(account.accountId)
            devices.forEach { q.device(account.accountId, it.id, it.name) }
        }
    }

    suspend fun synchronize(
        account: LinkedAccount,
        token: String,
        refreshReceipts: Boolean = false,
    ) {
        try {
            if (refreshReceipts) db { receipts.refresh(account.accountId) }
            receiptSync.synchronize(account, token)
            val initialCursor = db {
                q.cursor(account.accountId, account.deviceId).executeAsOneOrNull() ?: 0L
            }
            val initialPage = transport.pullInboxText(account.connection, token, initialCursor)
            refreshDevices(account, token)
            for (row in db { q.pending(account.accountId).executeAsList() }) {
                val request = SendInboxText(row.id, row.recipient_id, row.body, row.file_id)
                try {
                    val sent = transport.sendInboxText(account.connection, token, request)
                    if (
                        sent.id != row.id ||
                            sent.senderDeviceId != account.deviceId ||
                            sent.recipientDeviceId != row.recipient_id ||
                            sent.text != row.body ||
                            sent.fileId != row.file_id
                    )
                        throw SyncFailure("Server returned an invalid text acknowledgment.")
                    db {
                        q.state("SENT", null, account.accountId, row.id)
                        receipts.watch(account.accountId, row.id, 0)
                    }
                } catch (failure: TransportFailure) {
                    if (failure.status !in setOf(400, 403, 409, 410, 413)) throw failure
                    db {
                        q.state(
                            "FAILED",
                            "Send rejected (${failure.code}); text is retained.",
                            account.accountId,
                            row.id,
                        )
                    }
                }
            }
            repeat(10) {
                val cursor = db {
                    q.cursor(account.accountId, account.deviceId).executeAsOneOrNull() ?: 0L
                }
                val page =
                    if (it == 0) initialPage
                    else transport.pullInboxText(account.connection, token, cursor)
                if (
                    page.messages.size > 100 ||
                        page.cursor != (page.messages.lastOrNull()?.sequence ?: cursor) ||
                        (page.more && page.messages.isEmpty()) ||
                        page.messages.zipWithNext().any { it.first.sequence >= it.second.sequence }
                )
                    throw SyncFailure("Server returned an invalid inbox cursor.")
                db {
                    page.messages.forEach { item ->
                        if (
                            item.recipientDeviceId != account.deviceId ||
                                item.sequence <= cursor ||
                                item.text.encodeToByteArray().size > INBOX_TEXT_MAX_BYTES ||
                                (item.text.isBlank() && item.fileId == null) ||
                                item.expiresAt <= item.createdAt
                        )
                            throw SyncFailure("Server returned invalid inbox delivery.")
                        Uuid.parse(item.id)
                        item.fileId?.let(Uuid::parse)
                        q.cache(
                            account.accountId,
                            item.id,
                            account.deviceId,
                            item.senderName,
                            item.text,
                            item.createdAt,
                            "RECEIVED",
                            item.fileId,
                        )
                    }
                    page.messages.forEach { receipts.watch(account.accountId, it.id, 1) }
                    q.advance(account.accountId, account.deviceId, page.cursor)
                    q.clearNotice()
                }
                receiptSync.synchronize(account, token)
                if (!page.more) return
            }
            db { q.setNotice("More messages remain; refresh again to continue.") }
        } catch (failure: TransportFailure) {
            if (failure.status == 401) throw failure
            db {
                q.setNotice(
                    if (failure.status == 404 || failure.status == 501)
                        "This backend does not support the text inbox yet. Update it; queued text is retained."
                    else
                        "Inbox is offline or unavailable (${failure.code}); queued text is retained."
                )
            }
        }
    }
}
