package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Delivery facts stay on the recipient; cancelled requests never erase a submission receipt. */
internal class SqlReminderSync(
    driver: SqlDriver,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
) {
    private val database = UltimaDatabase(driver)
    private val q = database.reminderSyncQueries
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    private fun payload(row: app.ultima.data.db.Local_reminder, device: String) =
        ReminderOperation(
            row.id,
            row.owner_id,
            row.target_device_id.ifBlank { device },
            row.task_id,
            row.title,
            row.due_at,
            row.local_date_time,
            row.zone_id,
            row.occurrence_id,
            row.status,
            row.revision,
            row.attempts,
            row.sender_device_id.ifBlank { device },
        )

    private fun evidenceRank(status: String) =
        when (status) {
            "SUBMITTED" -> 5
            "UNCERTAIN" -> 4
            "DISPATCHING" -> 3
            "FAILED" -> 2
            "CANCELLED" -> 1
            else -> 0
        }

    private fun queue(row: app.ultima.data.db.Local_reminder, device: String) {
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            row.owner_id,
            row.id,
            "reminder",
            0,
            json.encodeToString(payload(row, device)),
        )
    }

    fun requeueAll(account: LinkedAccount) {
        q.allReminders(account.accountId).executeAsList().forEach { row ->
            val p = payload(row, account.deviceId)
            if (
                (p.targetDeviceId == account.deviceId ||
                    p.senderDeviceId == account.deviceId &&
                        p.status in setOf("PENDING", "CANCELLED")) &&
                    q.pending(account.accountId).executeAsList().none { it.task_id == row.id }
            )
                queue(row, account.deviceId)
        }
    }

    fun accept(record: EntityRecord, account: LinkedAccount, ack: String? = null) {
        val incoming = json.decodeFromJsonElement<ReminderOperation>(record.payload)
        if (incoming.id != record.id || incoming.ownerId != account.accountId)
            throw SyncFailure("Server returned invalid reminder ownership.")
        val occurrence = q.occurrence(account.accountId, incoming.occurrenceId).executeAsOneOrNull()
        if (occurrence != null && occurrence != incoming.id)
            throw SyncFailure(
                "Server returned a duplicate reminder occurrence. Local delivery history is preserved."
            )
        val base =
            database.syncQueries.base("reminder", record.id).executeAsOneOrNull()?.revision ?: 0
        if (record.revision <= base) {
            if (ack != null) database.syncQueries.acknowledge(ack)
            return
        }
        val pending =
            q.pending(account.accountId).executeAsList().filter { it.task_id == record.id }
        val ours = pending.firstOrNull {
            it.operation_id == record.operationId && it.wire_request != null
        }
        if (ours != null) database.syncQueries.acknowledge(ours.operation_id)
        if (ack != null) database.syncQueries.acknowledge(ack)
        val local =
            database.remindersQueries
                .findReminder(account.accountId, record.id)
                .executeAsOneOrNull()
        val remaining = q.pending(account.accountId).executeAsList().any { it.task_id == record.id }
        if (remaining && ours == null && ack == null)
            return // Push against the saved base to reconcile explicit intent below.
        database.syncQueries.setBase(
            "reminder",
            record.id,
            record.revision,
            json.encodeToString(record),
        )
        if (remaining) return
        if (
            local != null &&
                evidenceRank(local.status) >= 3 &&
                local.attempts >= incoming.attempts &&
                (evidenceRank(local.status) > evidenceRank(incoming.status) ||
                    local.attempts > incoming.attempts)
        ) {
            if (incoming.targetDeviceId == account.deviceId) queue(local, account.deviceId)
            q.notice(
                record.id,
                "A retained delivery record is being reconciled; this occurrence will not alert again automatically.",
            )
            return
        }
        val previous = local?.let { payload(it, account.deviceId) }
        val same =
            previous?.copy(
                ownerId = incoming.ownerId,
                revision = incoming.revision,
                senderDeviceId = incoming.senderDeviceId,
            ) == incoming
        q.applyReminder(
            incoming.id,
            account.accountId,
            incoming.taskId,
            incoming.title,
            incoming.dueAt,
            incoming.localDateTime,
            incoming.zoneId,
            incoming.occurrenceId,
            incoming.status,
            (local?.revision ?: 0) + if (same) 0 else 1,
            incoming.attempts,
            incoming.targetDeviceId,
            incoming.senderDeviceId ?: record.deviceId,
        )
        if (
            local?.status == "CANCELLED" &&
                incoming.status in setOf("DISPATCHING", "SUBMITTED", "UNCERTAIN")
        )
            q.notice(
                record.id,
                "Cancellation could not prevent delivery of ${incoming.title}; the recipient’s delivery record is retained.",
            )
    }

    suspend fun synchronize(account: LinkedAccount, token: String) {
        for (attempt in 0 until 100) {
            val operation =
                db {
                    val row =
                        q.pending(account.accountId).executeAsList().firstOrNull() ?: return@db null
                    val wire =
                        row.wire_request
                            ?: json.encodeToString(
                                SyncOperation(
                                    row.operation_id,
                                    "reminder",
                                    row.task_id,
                                    database.syncQueries
                                        .base("reminder", row.task_id)
                                        .executeAsOneOrNull()
                                        ?.revision ?: 0,
                                    json.encodeToJsonElement(
                                        json
                                            .decodeFromString<ReminderOperation>(row.payload)
                                            .copy(ownerId = account.accountId)
                                    ),
                                )
                            )
                    database.syncQueries.freeze(wire, row.operation_id)
                    json.decodeFromString<SyncOperation>(wire)
                } ?: break
            val reply =
                try {
                    transport.push(
                        account.connection,
                        token,
                        PushRequest(operations = listOf(operation)),
                    )
                } catch (failure: TransportFailure) {
                    if (
                        failure.code !in
                            setOf(
                                "invalid_recipient",
                                "reminder_forbidden",
                                "receipt_forbidden",
                                "retry_forbidden",
                                "immutable_reminder",
                            )
                    )
                        throw failure
                    db {
                        val local =
                            database.remindersQueries
                                .findReminder(account.accountId, operation.entityId)
                                .executeAsOneOrNull()
                        q.supersede(account.accountId, operation.entityId)
                        q.notice(
                            operation.entityId,
                            "Reminder could not be synchronized because its recipient or delivery permission changed. Its original request is retained. Choose an available recipient for a new reminder; cached/offline delivery may already have begun.",
                        )
                        if (local?.status == "PENDING")
                            q.applyReminder(
                                local.id,
                                local.owner_id,
                                local.task_id,
                                local.title,
                                local.due_at,
                                local.local_date_time,
                                local.zone_id,
                                local.occurrence_id,
                                "FAILED",
                                local.revision + 1,
                                local.attempts,
                                local.target_device_id,
                                local.sender_device_id,
                            )
                    }
                    continue
                }
            val result =
                reply.results.singleOrNull()
                    ?: throw SyncFailure("Server omitted the reminder result.")
            if (result.operationId != operation.operationId)
                throw SyncFailure("Server returned the wrong reminder acknowledgment.")
            db {
                if (result.accepted) {
                    val record =
                        result.record ?: throw SyncFailure("Server omitted the accepted reminder.")
                    if (record.kind != "reminder" || record.id != operation.entityId)
                        throw SyncFailure("Server returned the wrong reminder.")
                    accept(record, account, operation.operationId)
                } else {
                    val local =
                        database.remindersQueries
                            .findReminder(account.accountId, operation.entityId)
                            .executeAsOneOrNull() ?: throw SyncFailure("Local reminder is missing.")
                    val record = result.record
                    if (record == null) {
                        q.supersede(account.accountId, operation.entityId)
                        // Missing/deleted task cannot schedule a new occurrence; preserve the
                        // request as cancelled.
                        q.applyReminder(
                            local.id,
                            local.owner_id,
                            local.task_id,
                            local.title,
                            local.due_at,
                            local.local_date_time,
                            local.zone_id,
                            local.occurrence_id,
                            "CANCELLED",
                            local.revision + 1,
                            local.attempts,
                            local.target_device_id,
                            local.sender_device_id,
                        )
                        q.notice(
                            local.id,
                            if (result.code == "duplicate_occurrence")
                                "A duplicate reminder occurrence was rejected. Delivery history and the original request are retained."
                            else
                                "Reminder ${local.title} was not scheduled because its task is unavailable. The original request is retained.",
                        )
                    } else {
                        val remote = json.decodeFromJsonElement<ReminderOperation>(record.payload)
                        q.supersede(account.accountId, operation.entityId)
                        database.syncQueries.setBase(
                            "reminder",
                            record.id,
                            record.revision,
                            json.encodeToString(record),
                        )
                        val retain =
                            (local.status == "CANCELLED" && remote.status == "PENDING") ||
                                (remote.targetDeviceId == account.deviceId &&
                                    (local.status in
                                        setOf("DISPATCHING", "SUBMITTED", "UNCERTAIN", "FAILED") ||
                                        local.status == "PENDING" &&
                                            remote.status in setOf("FAILED", "UNCERTAIN")) &&
                                    local.attempts >= remote.attempts)
                        if (retain) queue(local, account.deviceId)
                        else {
                            // Import against a lower base; cancelled senders may not overwrite
                            // recipient receipts.
                            database.syncQueries.setBase("reminder", record.id, 0, "{}")
                            accept(record, account)
                        }
                    }
                }
            }
        }
    }
}
