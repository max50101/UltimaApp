package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Called under the account coordinator gate. Remote records never enter the native clock tables.
 */
internal class SqlTimeSync(
    private val driver: SqlDriver,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
    private val clock: TimerClock,
) {
    private val database = UltimaDatabase(driver)
    private val q = database.timeSyncQueries
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private var pausedPage: PausedTimersReply? = null
    private val native = SqlTimerRepository(driver, dispatcher)

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    fun cached(device: String): SyncedTime? =
        q.state().executeAsOneOrNull()?.let { text ->
            val state = json.decodeFromString<AccountTimeState>(text)
            val a = state.authority
            SyncedTime(
                a.sessionId?.let {
                    RemoteTimer(
                        it,
                        a.deviceId.orEmpty(),
                        a.deviceName.orEmpty(),
                        a.activity.orEmpty(),
                    )
                },
                a.sessionId != null && a.deviceId == device,
                state.confirmedMillis,
                state.provisionalMillis,
                state.reviews.map {
                    TimeReview(
                        it.segmentId,
                        it.activity,
                        it.deviceName,
                        it.startedAt,
                        it.elapsedMillis,
                        it.endedAt == null,
                        it.reason,
                    )
                },
                state.moreReviews,
                pausedPage?.sessions.orEmpty().map {
                    PausedSession(it.id, it.activity, it.startedAt, it.elapsedMillis)
                },
                pausedPage != null,
                pausedPage?.nextCursor != null,
            )
        }

    private suspend fun state(a: LinkedAccount, token: String): AccountTimeState =
        transport.timeState(a.connection, token).also {
            db { q.saveState(json.encodeToString(it)) }
        }

    private suspend fun upload(a: LinkedAccount, token: String) {
        for (attempt in 0 until 100) {
            val request =
                db {
                    val rows = q.timerQueue(a.accountId).executeAsList()
                    val row =
                        rows.firstOrNull { it.wire_request != null }
                            ?: rows.firstOrNull()?.let { first ->
                                rows.last { it.task_id == first.task_id }
                            }
                            ?: return@db null
                    val wire =
                        row.wire_request
                            ?: json.encodeToString(
                                TimeUpload(
                                    row.operation_id,
                                    json
                                        .decodeFromString<TimerOperation>(row.payload)
                                        .copy(ownerId = a.accountId),
                                )
                            )
                    q.supersedeEarlier(a.accountId, row.task_id, row.ordinal)
                    database.syncQueries.freeze(wire, row.operation_id)
                    json.decodeFromString<TimeUpload>(wire)
                } ?: break
            val reply = transport.uploadTime(a.connection, token, request)
            if (reply.operationId != request.operationId)
                throw SyncFailure("Server returned an unexpected time acknowledgment.")
            db { database.syncQueries.acknowledge(reply.operationId) }
        }
    }

    private suspend fun issue(a: LinkedAccount, token: String, command: TimerCommand) {
        db {
            if (q.command().executeAsOneOrNull() != null)
                throw SyncFailure(
                    "A timer command is still pending. Sync again before another handoff."
                )
            q.saveCommand(json.encodeToString(command))
        }
        replay(a, token)
    }

    private suspend fun replay(a: LinkedAccount, token: String) {
        val request =
            db { q.command().executeAsOneOrNull()?.let { json.decodeFromString<TimerCommand>(it) } }
                ?: return
        val reply =
            try {
                transport.timerCommand(a.connection, token, request)
            } catch (failure: TransportFailure) {
                if (failure.status == 409) {
                    db { q.clearCommand() }
                    state(a, token)
                    throw SyncFailure(
                        when (failure.code) {
                            "session_finished" ->
                                "This account session has finished. Start a new activity; existing intervals are preserved."
                            "session_not_paused" ->
                                "This session is no longer available as paused. Refresh the paused-session list."
                            else ->
                                "Timer ownership changed. Your local intervals are preserved; sync and review before trying again."
                        }
                    )
                }
                throw failure
            }
        if (request.action in setOf("claim", "take", "resume")) {
            // Remember that this segment was once authoritative even if a later handoff won.
            // This lets native reconciliation close an already-running segment after a lost reply.
            db {
                q.saveClaim(request.sessionId, requireNotNull(request.segmentId), reply.generation)
            }
            // A cached success may precede another device's handoff. Never start a stale replay.
            val latest = state(a, token).authority
            if (
                latest.generation != reply.generation ||
                    latest.deviceId != a.deviceId ||
                    latest.segmentId != request.segmentId
            ) {
                db { q.clearCommand() }
                return
            }
            if (request.action in setOf("take", "resume")) {
                val now = clock.now()
                db {
                    val open = database.timeQueries.openSegment(a.accountId).executeAsOneOrNull()
                    if (open != null && open.id != request.segmentId)
                        throw SyncFailure(
                            "Pause your local timer, then sync again to finish taking the remote timer."
                        )
                    if (open == null) {
                        val sessionId = requireNotNull(reply.sessionId)
                        q.insertTakenSession(
                            sessionId,
                            a.accountId,
                            reply.taskId,
                            reply.activity.orEmpty(),
                            reply.startedAt ?: now.wallMillis,
                        )
                        q.resumeTaken(a.accountId, sessionId)
                        database.timeQueries.insertSegment(
                            requireNotNull(request.segmentId),
                            a.accountId,
                            sessionId,
                            a.deviceId,
                            reply.startedAt ?: now.wallMillis,
                            now.bootId,
                            now.elapsedMillis,
                            now.wallMillis,
                        )
                    }
                }
            }
            db {
                q.saveClaim(request.sessionId, requireNotNull(request.segmentId), reply.generation)
            }
        }
        if (request.action == "finish") {
            val local = db {
                database.timeQueries
                    .findSession(a.accountId, request.sessionId)
                    .executeAsOneOrNull()
            }
            if (local?.status == "PAUSED") native.stop(local.id, local.revision, clock.now())
        }
        db { q.clearCommand() }
    }

    suspend fun synchronize(a: LinkedAccount, token: String) {
        replay(a, token)
        native.checkpoint(clock.now())
        upload(a, token)
        var current = state(a, token).authority
        val local = db { database.timeQueries.runningSession(a.accountId).executeAsOneOrNull() }
        if (local != null) {
            val segment =
                db { database.timeQueries.openSegment(a.accountId).executeAsOneOrNull() }
                    ?: throw SyncFailure("Local timer segment is missing.")
            val claim = db { q.claim(local.id).executeAsOneOrNull() }
            val owns = claim != null && claim.segment_id == segment.id
            if (
                owns &&
                    (current.generation != claim.generation ||
                        current.deviceId != a.deviceId ||
                        current.segmentId != segment.id)
            ) {
                // Close only this device's native interval. Raw excess time is uploaded for review.
                native.pause(local.id, local.revision, clock.now())
                upload(a, token)
            } else if (!owns && current.sessionId == null) {
                issue(
                    a,
                    token,
                    TimerCommand(
                        Uuid.random().toString(),
                        current.generation,
                        "claim",
                        local.id,
                        segment.id,
                    ),
                )
            }
        }
        current = state(a, token).authority
        if (current.deviceId == a.deviceId && current.sessionId != null) {
            val sessionId = requireNotNull(current.sessionId)
            val row = db {
                database.timeQueries.findSession(a.accountId, sessionId).executeAsOneOrNull()
            }
            val claim = db { q.claim(sessionId).executeAsOneOrNull() }
            val previousEnded = db {
                database.timeQueries
                    .sessionSegments(a.accountId, sessionId)
                    .executeAsList()
                    .firstOrNull { it.id == current.segmentId }
                    ?.ended_at != null
            }
            if (
                row != null &&
                    (row.status != "RUNNING" || previousEnded) &&
                    claim?.generation == current.generation
            ) {
                issue(
                    a,
                    token,
                    TimerCommand(
                        Uuid.random().toString(),
                        current.generation,
                        if (row.status == "STOPPED") "stop" else "pause",
                        sessionId,
                    ),
                )
            }
        }
        state(a, token)
    }

    suspend fun take(a: LinkedAccount, token: String) {
        replay(a, token)
        if (db { database.timeQueries.runningSession(a.accountId).executeAsOneOrNull() } != null)
            throw SyncFailure(
                "Pause or stop your local timer before taking the timer from another device."
            )
        val remote = state(a, token).authority
        val id = remote.sessionId ?: throw SyncFailure("No remote timer is active.")
        if (remote.deviceId == a.deviceId)
            throw SyncFailure(
                "This device already owns the timer. Sync to reconcile its local state."
            )
        issue(
            a,
            token,
            TimerCommand(
                Uuid.random().toString(),
                remote.generation,
                "take",
                id,
                Uuid.random().toString(),
            ),
        )
        // Checkpoint queues the newly created local segment before further network activity.
        native.checkpoint(clock.now())
        upload(a, token)
        state(a, token)
    }

    suspend fun loadPaused(a: LinkedAccount, token: String, more: Boolean) {
        val cursor = if (more) pausedPage?.nextCursor ?: return else null
        val reply = transport.pausedTimers(a.connection, token, cursor)
        pausedPage =
            if (more)
                reply.copy(
                    sessions =
                        (pausedPage?.sessions.orEmpty() + reply.sessions).distinctBy { it.id }
                )
            else reply
    }

    suspend fun resume(a: LinkedAccount, token: String, id: String) {
        replay(a, token)
        if (db { database.timeQueries.runningSession(a.accountId).executeAsOneOrNull() } != null)
            throw SyncFailure("Pause your local timer before resuming another session.")
        val current = state(a, token).authority
        if (current.sessionId != null)
            throw SyncFailure(
                "The account already has an active timer. Pause it on its owning device, or take that timer explicitly."
            )
        issue(
            a,
            token,
            TimerCommand(
                Uuid.random().toString(),
                current.generation,
                "resume",
                id,
                Uuid.random().toString(),
            ),
        )
        native.checkpoint(clock.now())
        upload(a, token)
        state(a, token)
        pausedPage = pausedPage?.let {
            it.copy(sessions = it.sessions.filterNot { row -> row.id == id })
        }
    }

    suspend fun finish(a: LinkedAccount, token: String, id: String) {
        replay(a, token)
        val local = db { database.timeQueries.findSession(a.accountId, id).executeAsOneOrNull() }
        if (local?.status == "RUNNING")
            throw SyncFailure("Pause this device’s timer before finishing the account session.")
        val current = state(a, token).authority
        if (current.sessionId != null)
            throw SyncFailure("Pause the active account timer before finishing another session.")
        issue(a, token, TimerCommand(Uuid.random().toString(), current.generation, "finish", id))
        upload(a, token)
        state(a, token)
        pausedPage = pausedPage?.let {
            it.copy(sessions = it.sessions.filterNot { row -> row.id == id })
        }
    }

    suspend fun review(a: LinkedAccount, token: String, id: String) {
        val snapshot =
            db {
                q.state().executeAsOneOrNull()?.let { json.decodeFromString<AccountTimeState>(it) }
            } ?: throw SyncFailure("Sync account time before reviewing it.")
        try {
            transport.resolveTime(a.connection, token, ResolveTime(id, snapshot.reviewToken))
        } catch (failure: TransportFailure) {
            if (failure.status == 409) {
                state(a, token)
                throw SyncFailure(
                    "Time records changed or an overlap is still running. Review the refreshed intervals before choosing again."
                )
            }
            throw failure
        }
        state(a, token)
    }
}
