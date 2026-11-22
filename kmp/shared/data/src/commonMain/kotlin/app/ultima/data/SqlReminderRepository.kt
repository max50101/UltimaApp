package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.ReminderOperation
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class SqlReminderRepository(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    ReminderRepository {
    private val database = UltimaDatabase(driver)
    private val queries = database.remindersQueries
    private val mutex = Mutex()

    private suspend fun <T> transaction(block: () -> T): T =
        withContext(dispatcher) {
            mutex.withLock { database.transactionWithResult { block() } }
        }

    private fun app.ultima.data.db.Local_reminder.domain() =
        Reminder(
            id,
            task_id,
            title,
            due_at,
            local_date_time,
            zone_id,
            occurrence_id,
            ReminderStatus.valueOf(status),
            revision,
            attempts,
            target_device_id.ifBlank { database.localDevice() },
            target_device_id.isBlank() || target_device_id == database.localDevice(),
            sender_device_id.isBlank() ||
                sender_device_id == database.localDevice() ||
                target_device_id == database.localDevice(),
        )

    private fun current(owner: String, id: String, revision: Long): Reminder {
        val row =
            queries.findReminder(owner, id).executeAsOneOrNull()?.domain()
                ?: throw ReminderFailure("This reminder is no longer available.")
        if (row.revision != revision)
            throw ReminderFailure("The reminder changed. Reload before trying again.")
        return row
    }

    private fun queue(owner: String, reminder: Reminder, expected: Long) {
        val payload =
            ReminderOperation(
                reminder.id,
                owner,
                reminder.targetDeviceId ?: database.localDevice(),
                reminder.taskId,
                reminder.title,
                reminder.dueAt,
                reminder.localDateTime,
                reminder.zoneId,
                reminder.occurrenceId,
                reminder.status.name,
                reminder.revision,
                reminder.attempts,
                database.remindersQueries
                    .findReminder(owner, reminder.id)
                    .executeAsOne()
                    .sender_device_id
                    .ifBlank { database.localDevice() },
            )
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            owner,
            reminder.id,
            "reminder",
            expected,
            Json.encodeToString(payload),
        )
    }

    private fun change(
        owner: String,
        reminder: Reminder,
        status: ReminderStatus,
        attempts: Long = reminder.attempts,
    ): Reminder {
        val updated =
            reminder.copy(status = status, revision = reminder.revision + 1, attempts = attempts)
        queries.updateReminder(
            status.name,
            updated.revision,
            attempts,
            owner,
            reminder.id,
            reminder.revision,
        )
        if (database.outboxQueries.changedRows().executeAsOne() != 1L)
            throw ReminderFailure("The reminder changed. Reload before trying again.")
        queue(owner, updated, reminder.revision)
        return updated
    }

    override suspend fun reminders(limit: Long): List<Reminder> = transaction {
        queries.reminders(database.localOwner(), limit).executeAsList().map { it.domain() }
    }

    override suspend fun schedule(
        taskId: String,
        title: String,
        time: ResolvedReminderTime,
        nowMillis: Long,
        targetDeviceId: String?,
    ) = transaction {
        if (title.isBlank() || title.trim().length > 200)
            throw ReminderFailure("Enter a reminder title of 1–200 characters.")
        if (time.epochMillis <= nowMillis) throw ReminderFailure("Choose a time in the future.")
        val owner = database.localOwner()
        val task = database.tasksQueries.findTask(owner, taskId).executeAsOneOrNull()
        if (task == null || task.deleted != 0L)
            throw ReminderFailure("This task is no longer available.")
        val reminder =
            Reminder(
                Uuid.random().toString(),
                taskId,
                title.trim(),
                time.epochMillis,
                time.localDateTime,
                time.zoneId,
                Uuid.random().toString(),
                ReminderStatus.PENDING,
                1,
                0,
            )
        queries.insertReminder(
            reminder.id,
            owner,
            taskId,
            reminder.title,
            time.epochMillis,
            time.localDateTime,
            time.zoneId,
            reminder.occurrenceId,
        )
        database.reminderSyncQueries.setRecipient(
            targetDeviceId ?: database.localDevice(),
            database.localDevice(),
            reminder.id,
        )
        queue(owner, queries.findReminder(owner, reminder.id).executeAsOne().domain(), 0)
    }

    override suspend fun cancel(id: String, expectedRevision: Long) = transaction {
        val owner = database.localOwner()
        val reminder = current(owner, id, expectedRevision)
        if (!reminder.canCancel)
            throw ReminderFailure("Only the sender or recipient can cancel this reminder.")
        if (
            reminder.status !in
                setOf(ReminderStatus.PENDING, ReminderStatus.FAILED, ReminderStatus.UNCERTAIN)
        ) {
            throw ReminderFailure(
                "This reminder is already being submitted or has finished; it may already have been shown."
            )
        }
        change(owner, reminder, ReminderStatus.CANCELLED)
        Unit
    }

    override suspend fun retry(id: String, expectedRevision: Long) = transaction {
        val owner = database.localOwner()
        val reminder = current(owner, id, expectedRevision)
        if (!reminder.deliversHere)
            throw ReminderFailure("Retry this reminder on its recipient device.")
        if (reminder.status !in setOf(ReminderStatus.FAILED, ReminderStatus.UNCERTAIN))
            throw ReminderFailure("Only failed or uncertain reminders can be retried.")
        change(owner, reminder, ReminderStatus.PENDING)
        Unit
    }

    override suspend fun recoverInterrupted() = transaction {
        val owner = database.localOwner()
        queries
            .byStatus(owner, "DISPATCHING")
            .executeAsList()
            .filter { it.domain().deliversHere }
            .forEach { change(owner, it.domain(), ReminderStatus.UNCERTAIN) }
    }

    override suspend fun claimDue(nowMillis: Long): List<Reminder> = transaction {
        val owner = database.localOwner()
        queries
            .orphaned(owner, owner)
            .executeAsList()
            .filter { it.domain().canCancel }
            .forEach { change(owner, it.domain(), ReminderStatus.CANCELLED) }
        queries.due(owner, nowMillis).executeAsList().map {
            val reminder = it.domain()
            change(owner, reminder, ReminderStatus.DISPATCHING, reminder.attempts + 1)
        }
    }

    override suspend fun complete(
        id: String,
        expectedRevision: Long,
        submission: NotificationSubmission,
    ) = transaction {
        val owner = database.localOwner()
        val reminder = current(owner, id, expectedRevision)
        if (reminder.status != ReminderStatus.DISPATCHING)
            throw ReminderFailure("Reminder submission is no longer pending.")
        change(
            owner,
            reminder,
            if (submission.accepted) ReminderStatus.SUBMITTED else ReminderStatus.FAILED,
        )
        Unit
    }
}
