package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlin.uuid.Uuid
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Transaction-scoped task state. Callers serialize access on the database dispatcher. */
internal class SqlTaskSync(private val database: UltimaDatabase, private val changed: () -> Unit) {
    private val q = database.syncQueries
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun app.ultima.data.db.Task.payload(placement: Boolean = false, before: String? = null) =
        TaskOperation(
            id,
            owner_id,
            title,
            notes,
            status,
            sort_order,
            area,
            planned_date,
            estimate_minutes?.toInt(),
            revision,
            deleted != 0L,
            placement,
            before,
        )

    fun queue(id: String, owner: String, payload: TaskOperation) {
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            owner,
            id,
            "task",
            0,
            json.encodeToString(payload),
        )
    }

    fun apply(record: EntityRecord, account: LinkedAccount) {
        val payload = json.decodeFromJsonElement<TaskOperation>(record.payload)
        if (payload.taskId != record.id || payload.ownerId != account.accountId)
            throw SyncFailure("Server returned a task with invalid ownership.")
        TaskDraft(
                payload.title,
                payload.notes,
                TaskStatus.valueOf(payload.status),
                payload.area,
                payload.plannedDate.orEmpty(),
                payload.estimateMinutes?.toString().orEmpty(),
            )
            .validated()
        val local =
            database.tasksQueries.findTask(account.accountId, record.id).executeAsOneOrNull()
        changed()
        q.applyTask(
            record.id,
            account.accountId,
            payload.title,
            payload.notes,
            payload.status,
            payload.order,
            payload.area,
            payload.plannedDate,
            payload.estimateMinutes?.toLong(),
            (local?.revision ?: 0) + 1,
            if (record.deleted) 1 else 0,
        )
    }

    fun accept(record: EntityRecord, account: LinkedAccount, acknowledged: String? = null) {
        val base = q.base("task", record.id).executeAsOneOrNull()
        if (record.revision <= (base?.revision ?: 0)) return
        val pending = q.entityPending(account.accountId, record.id).executeAsList()
        val matching = pending.firstOrNull {
            it.operation_id == record.operationId && it.wire_request != null
        }
        val ours = acknowledged != null || matching != null
        if (matching != null) q.acknowledge(matching.operation_id)
        if (acknowledged != null) q.acknowledge(acknowledged)
        if (pending.isNotEmpty() && !ours) {
            q.setConflict(
                record.id,
                json.encodeToString(record),
                "Task changed on another device. Your local draft is preserved.",
            )
            return
        }
        q.setBase("task", record.id, record.revision, json.encodeToString(record))
        if (q.entityPending(account.accountId, record.id).executeAsList().isEmpty())
            apply(record, account)
    }

    fun resolve(account: LinkedAccount, taskId: String, keepLocal: Boolean) {
        val conflict =
            q.conflicts().executeAsList().firstOrNull { it.entity_id == taskId } ?: return
        val record = json.decodeFromString<EntityRecord>(conflict.remote_record)
        val local =
            database.tasksQueries.findTask(account.accountId, taskId).executeAsOneOrNull()
                ?: throw SyncFailure("Local task is missing.")
        q.supersede(taskId)
        q.setBase("task", taskId, record.revision, json.encodeToString(record))
        if (!keepLocal) {
            if (record.revision > 0) apply(record, account)
            else
                q.applyTask(
                    local.id,
                    local.owner_id,
                    local.title,
                    local.notes,
                    local.status,
                    local.sort_order,
                    local.area,
                    local.planned_date,
                    local.estimate_minutes,
                    local.revision + 1,
                    1,
                )
        } else if (record.deleted) {
            val copy = local.copy(id = Uuid.random().toString(), revision = 1, deleted = 0)
            q.applyTask(
                copy.id,
                copy.owner_id,
                copy.title,
                copy.notes,
                copy.status,
                copy.sort_order,
                copy.area,
                copy.planned_date,
                copy.estimate_minutes,
                1,
                0,
            )
            apply(record, account)
            queue(copy.id, account.accountId, copy.payload(placement = true))
        } else
            queue(
                taskId,
                account.accountId,
                local.payload(placement = true),
            ) // Explicit retry appends to its full destination column.
        changed()
        q.clearConflict(taskId)
    }

    fun conflicts(): List<TaskSyncConflict> =
        q.conflicts().executeAsList().map { conflict ->
            val record = json.decodeFromString<EntityRecord>(conflict.remote_record)
            val remote = json.decodeFromJsonElement<TaskOperation>(record.payload)
            val local =
                database.tasksQueries
                    .findTask(database.localOwner(), conflict.entity_id)
                    .executeAsOneOrNull()
            TaskSyncConflict(
                conflict.entity_id,
                local?.title ?: "Local task",
                remote.title,
                record.deleted,
                conflictMessage(conflict.reason),
                TaskDraft(
                    local?.title.orEmpty(),
                    local?.notes.orEmpty(),
                    TaskStatus.valueOf(local?.status ?: "TODO"),
                    local?.area.orEmpty(),
                    local?.planned_date.orEmpty(),
                    local?.estimate_minutes?.toString().orEmpty(),
                ),
                TaskDraft(
                    remote.title,
                    remote.notes,
                    TaskStatus.valueOf(remote.status),
                    remote.area,
                    remote.plannedDate.orEmpty(),
                    remote.estimateMinutes?.toString().orEmpty(),
                ),
                record.revision == 0L,
            )
        }

    private fun conflictMessage(reason: String): String =
        when (reason) {
            "revision_conflict" ->
                "This task changed on another device. Choose which version to keep."
            "anchor_conflict" ->
                "The destination task moved or was deleted. Choose a new position, or apply your draft at the column end."
            else -> "The server could not apply this change. Your local draft is preserved."
        }
}
