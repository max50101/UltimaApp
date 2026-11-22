package app.ultima.domain

import kotlin.math.abs

data class ClockSnapshot(val wallMillis: Long, val elapsedMillis: Long, val bootId: String)
interface TimerClock { suspend fun now(): ClockSnapshot }
enum class TimerStatus { RUNNING, PAUSED, STOPPED }
data class TimeSegment(
    val id: String, val sessionId: String, val deviceId: String,
    val startedAt: Long, val endedAt: Long?, val elapsedMillis: Long,
    val bootId: String, val checkpointTick: Long, val checkpointWall: Long,
    val estimated: Boolean = false, val clockChanged: Boolean = false,
)

/** Finalized segments never change. Live duration uses sleep-aware monotonic ticks within a boot. */
fun advanceSegment(segment: TimeSegment, now: ClockSnapshot, finish: Boolean = false): TimeSegment {
    if (segment.endedAt != null) return segment
    val continuous = segment.bootId == now.bootId && now.elapsedMillis >= segment.checkpointTick
    val delta = if (continuous) now.elapsedMillis - segment.checkpointTick else (now.wallMillis - segment.checkpointWall).coerceAtLeast(0)
    val jumped = !continuous || abs((now.wallMillis - segment.checkpointWall) - delta) > 60_000
    return segment.copy(
        endedAt = now.wallMillis.takeIf { finish }, elapsedMillis = segment.elapsedMillis + delta,
        bootId = now.bootId, checkpointTick = now.elapsedMillis, checkpointWall = now.wallMillis,
        estimated = segment.estimated || !continuous, clockChanged = segment.clockChanged || jumped,
    )
}

data class TrackedSession(
    val id: String, val taskId: String?, val activity: String, val startedAt: Long,
    val status: TimerStatus, val revision: Long, val elapsedMillis: Long,
    val estimated: Boolean, val clockChanged: Boolean,
)
data class TimeOverview(val sessions: List<TrackedSession> = emptyList(), val totalMillis: Long = 0) {
    val running: TrackedSession? get() = sessions.firstOrNull { it.status == TimerStatus.RUNNING }
    val current: TrackedSession? get() = running ?: sessions.firstOrNull { it.status == TimerStatus.PAUSED }
}
class TimeFailure(message: String) : Exception(message)
interface TimerRepository {
    suspend fun overview(now: ClockSnapshot, limit: Long = 100): TimeOverview
    suspend fun start(taskId: String?, activity: String, now: ClockSnapshot)
    suspend fun pause(id: String, expectedRevision: Long, now: ClockSnapshot)
    suspend fun resume(id: String, expectedRevision: Long, now: ClockSnapshot)
    suspend fun stop(id: String, expectedRevision: Long, now: ClockSnapshot)
    suspend fun checkpoint(now: ClockSnapshot)
}
class TrackTime(private val repository: TimerRepository, private val clock: TimerClock) {
    suspend fun overview(limit: Long = 100) = repository.overview(clock.now(), limit)
    suspend fun start(taskId: String?, activity: String) {
        if (activity.isBlank() || activity.trim().length > 200) throw TimeFailure("Enter an activity name of 1–200 characters.")
        repository.start(taskId, activity.trim(), clock.now())
    }
    suspend fun pause(session: TrackedSession) = repository.pause(session.id, session.revision, clock.now())
    suspend fun resume(session: TrackedSession) = repository.resume(session.id, session.revision, clock.now())
    suspend fun stop(session: TrackedSession) = repository.stop(session.id, session.revision, clock.now())
    suspend fun checkpoint() = repository.checkpoint(clock.now())
}

/** Completing a task never stops time implicitly, including completion through Undo/edit/drag. */
fun completionNeedsTimerChoice(before: Task?, after: Task?, running: TrackedSession?): Boolean =
    before != null && after != null && !before.completed && after.completed &&
        before.id == after.id && running?.taskId == after.id && running.status == TimerStatus.RUNNING
