package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlin.uuid.Uuid
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Installed in one SQLite transaction after resumable, bounded snapshot download completes. */
internal class SqlSyncRecovery(private val database: UltimaDatabase) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val q = database.recoveryQueries

    private fun app.ultima.data.db.Task.payload() =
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
            true,
            null,
        )

    private fun queue(task: app.ultima.data.db.Task, anchor: String? = null) {
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            task.owner_id,
            task.id,
            "task",
            0,
            json.encodeToString(task.payload().copy(beforeId = anchor)),
        )
    }

    fun install(
        account: LinkedAccount,
        accept: (EntityRecord) -> Unit,
        reminders: SqlReminderSync,
        focus: FocusProfileSync,
    ) {
        val tasks = database.syncQueries.allStoredTasks(account.accountId).executeAsList()
        val pending =
            database.syncQueries
                .pending(account.accountId)
                .executeAsList()
                .map { it.task_id }
                .toSet()
        q.supersedePending(account.accountId)
        database.focusSharingQueries.clearProfiles(account.accountId)
        database.focusAuditQueries.clearCache(account.accountId)
        q.clearBases()
        q.clearConflicts()
        var after = ""
        while (true) {
            val rows = q.staged(after).executeAsList()
            if (rows.isEmpty()) break
            rows.forEach { row ->
                val record = json.decodeFromString<EntityRecord>(row.record)
                if (record.kind == "task") {
                    val local = tasks.firstOrNull { it.id == record.id }
                    if (local != null) {
                        val remote = json.decodeFromJsonElement<TaskOperation>(record.payload)
                        val equal =
                            local
                                .payload()
                                .copy(
                                    ownerId = remote.ownerId,
                                    order = remote.order,
                                    revision = remote.revision,
                                    placement = remote.placement,
                                    beforeId = remote.beforeId,
                                ) == remote
                        if (!equal || local.id in pending) queue(local)
                    }
                }
                accept(record)
            }
            after = rows.last().entity_key
        }
        // Missing local records survive a restored server. Import missing tasks in anchor-safe
        // order.
        tasks
            .groupBy { it.status }
            .values
            .forEach { column ->
                var anchor: String? = null
                column.asReversed().forEach { local ->
                    val snapshot = q.findStaged("task:${local.id}").executeAsOneOrNull()
                    if (snapshot == null) queue(local, anchor)
                    if (
                        local.deleted == 0L &&
                            (snapshot == null ||
                                !json.decodeFromString<EntityRecord>(snapshot).deleted)
                    )
                        anchor = local.id
                }
            }
        q.sessions(account.accountId).executeAsList().forEach { session ->
            val parts =
                database.timeQueries
                    .sessionSegments(account.accountId, session.id)
                    .executeAsList()
                    .map {
                        SegmentOperation(
                            it.id,
                            it.device_id,
                            it.started_at,
                            it.ended_at,
                            it.elapsed_ms,
                            it.estimated != 0L,
                            it.clock_changed != 0L,
                        )
                    }
            database.outboxQueries.queueOperation(
                Uuid.random().toString(),
                account.accountId,
                session.id,
                "timer",
                0,
                json.encodeToString(
                    TimerOperation(
                        session.id,
                        account.accountId,
                        session.task_id,
                        session.activity,
                        session.started_at,
                        session.status,
                        session.revision,
                        parts,
                    )
                ),
            )
        }
        reminders.requeueAll(account)
        focus.requeuePublication(account)
        database.syncQueries.advanceCursor(requireNotNull(q.state().executeAsOne().watermark))
        q.clearRecovery()
        q.clearStage()
    }
}
