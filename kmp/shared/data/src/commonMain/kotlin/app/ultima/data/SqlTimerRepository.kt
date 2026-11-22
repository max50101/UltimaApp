package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.SegmentOperation
import app.ultima.protocol.TimerOperation
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class SqlTimerRepository(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    TimerRepository {
    private val database = UltimaDatabase(driver)
    private val queries = database.timeQueries
    private val mutex = Mutex()

    private suspend fun <T> transaction(block: () -> T): T =
        withContext(dispatcher) {
            mutex.withLock { database.transactionWithResult { block() } }
        }

    private fun app.ultima.data.db.Time_segment.domain() =
        TimeSegment(
            id,
            session_id,
            device_id,
            started_at,
            ended_at,
            elapsed_ms,
            boot_id,
            checkpoint_tick,
            checkpoint_wall,
            estimated != 0L,
            clock_changed != 0L,
        )

    private fun requireChanged() {
        if (database.outboxQueries.changedRows().executeAsOne() != 1L)
            throw TimeFailure("The timer changed. Reload before trying again.")
    }

    private fun updateSegment(owner: String, segment: TimeSegment) {
        queries.updateSegment(
            segment.endedAt,
            segment.elapsedMillis,
            segment.bootId,
            segment.checkpointTick,
            segment.checkpointWall,
            if (segment.estimated) 1 else 0,
            if (segment.clockChanged) 1 else 0,
            owner,
            segment.id,
        )
        requireChanged()
    }

    private fun queue(owner: String, id: String, expected: Long) {
        val session = queries.findSession(owner, id).executeAsOne()
        val segments =
            queries.sessionSegments(owner, id).executeAsList().map { row ->
                SegmentOperation(
                    row.id,
                    row.device_id,
                    row.started_at,
                    row.ended_at,
                    row.elapsed_ms,
                    row.estimated != 0L,
                    row.clock_changed != 0L,
                )
            }
        val payload =
            TimerOperation(
                id,
                owner,
                session.task_id,
                session.activity,
                session.started_at,
                session.status,
                session.revision,
                segments,
            )
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            owner,
            id,
            "timer",
            expected,
            Json.encodeToString(payload),
        )
    }

    private fun openSegment(owner: String, sessionId: String, now: ClockSnapshot) {
        queries.insertSegment(
            Uuid.random().toString(),
            owner,
            sessionId,
            database.localDevice(),
            now.wallMillis,
            now.bootId,
            now.elapsedMillis,
            now.wallMillis,
        )
    }

    private fun closeSegment(owner: String, sessionId: String, now: ClockSnapshot) {
        val segment =
            queries.openSegment(owner).executeAsOneOrNull()?.domain()
                ?: throw TimeFailure(
                    "The running segment is unavailable. Your stored history was preserved."
                )
        if (segment.sessionId != sessionId)
            throw TimeFailure("The running timer changed. Reload before trying again.")
        updateSegment(owner, advanceSegment(segment, now, finish = true))
    }

    override suspend fun overview(now: ClockSnapshot, limit: Long): TimeOverview = transaction {
        val owner = database.localOwner()
        val segments =
            queries.recentSegments(owner, owner, limit).executeAsList().map { it.domain() }
        val live = queries.openSegment(owner).executeAsOneOrNull()?.domain()
        val advanced = live?.let { advanceSegment(it, now) }
        val bySession =
            segments
                .map { if (advanced != null && it.id == advanced.id) advanced else it }
                .groupBy { it.sessionId }
        val sessions =
            queries.recentSessions(owner, limit).executeAsList().map { row ->
                val parts = bySession[row.id].orEmpty()
                TrackedSession(
                    row.id,
                    row.task_id,
                    row.activity,
                    row.started_at,
                    TimerStatus.valueOf(row.status),
                    row.revision,
                    parts.sumOf { it.elapsedMillis },
                    parts.any { it.estimated },
                    parts.any { it.clockChanged },
                )
            }
        val total =
            queries.storedTotal(owner).executeAsOne() + (advanced?.elapsedMillis ?: 0) -
                (live?.elapsedMillis ?: 0)
        TimeOverview(sessions, total)
    }

    override suspend fun start(taskId: String?, activity: String, now: ClockSnapshot) =
        transaction {
            if (activity.isBlank() || activity.length > 200)
                throw TimeFailure("Enter an activity name of 1–200 characters.")
            val owner = database.localOwner()
            if (queries.runningSession(owner).executeAsOneOrNull() != null)
                throw TimeFailure("Pause or stop the current timer before starting another.")
            if (taskId != null) {
                val task = database.tasksQueries.findTask(owner, taskId).executeAsOneOrNull()
                if (task == null || task.deleted != 0L)
                    throw TimeFailure("This task is no longer available.")
            }
            val id = Uuid.random().toString()
            queries.insertSession(id, owner, taskId, activity.trim(), now.wallMillis)
            openSegment(owner, id, now)
            queue(owner, id, 0)
        }

    private fun session(
        owner: String,
        id: String,
        expected: Long,
    ): app.ultima.data.db.Time_session {
        val current =
            queries.findSession(owner, id).executeAsOneOrNull()
                ?: throw TimeFailure("This timer is no longer available.")
        if (current.revision != expected)
            throw TimeFailure("The timer changed. Reload before trying again.")
        return current
    }

    override suspend fun pause(id: String, expectedRevision: Long, now: ClockSnapshot) =
        transaction {
            val owner = database.localOwner()
            val current = session(owner, id, expectedRevision)
            if (current.status != "RUNNING")
                throw TimeFailure("Only a running timer can be paused.")
            closeSegment(owner, id, now)
            queries.updateSession("PAUSED", current.revision + 1, owner, id, current.revision)
            requireChanged()
            queue(owner, id, current.revision)
        }

    override suspend fun resume(id: String, expectedRevision: Long, now: ClockSnapshot) =
        transaction {
            val owner = database.localOwner()
            val current = session(owner, id, expectedRevision)
            if (current.status != "PAUSED")
                throw TimeFailure(
                    "Only a paused session can be resumed. Start a new session for a finished activity."
                )
            if (queries.runningSession(owner).executeAsOneOrNull() != null)
                throw TimeFailure("Pause or stop the current timer first.")
            queries.updateSession("RUNNING", current.revision + 1, owner, id, current.revision)
            requireChanged()
            openSegment(owner, id, now)
            queue(owner, id, current.revision)
        }

    override suspend fun stop(id: String, expectedRevision: Long, now: ClockSnapshot) =
        transaction {
            val owner = database.localOwner()
            val current = session(owner, id, expectedRevision)
            if (current.status == "STOPPED") throw TimeFailure("This session has already stopped.")
            if (current.status == "RUNNING") closeSegment(owner, id, now)
            queries.updateSession("STOPPED", current.revision + 1, owner, id, current.revision)
            requireChanged()
            queue(owner, id, current.revision)
        }

    override suspend fun checkpoint(now: ClockSnapshot) = transaction {
        val owner = database.localOwner()
        val current = queries.runningSession(owner).executeAsOneOrNull() ?: return@transaction
        val segment =
            queries.openSegment(owner).executeAsOneOrNull()?.domain()
                ?: throw TimeFailure("The running segment is unavailable.")
        val advanced = advanceSegment(segment, now)
        if (
            advanced.elapsedMillis != segment.elapsedMillis ||
                advanced.estimated != segment.estimated ||
                advanced.clockChanged != segment.clockChanged
        ) {
            updateSegment(owner, advanced)
            queries.updateSession(
                "RUNNING",
                current.revision + 1,
                owner,
                current.id,
                current.revision,
            )
            requireChanged()
            queue(owner, current.id, current.revision)
        }
    }
}
