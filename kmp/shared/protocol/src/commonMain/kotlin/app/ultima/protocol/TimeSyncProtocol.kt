package app.ultima.protocol

import kotlinx.serialization.Serializable

@Serializable data class TimeUpload(val operationId: String, val session: TimerOperation)
@Serializable data class TimeUploadReply(val operationId: String)
@Serializable data class TimerAuthority(val generation: Long = 0, val sessionId: String? = null, val deviceId: String? = null,
    val deviceName: String? = null, val segmentId: String? = null, val activity: String? = null, val taskId: String? = null, val startedAt: Long? = null)
@Serializable data class TimerCommand(val commandId: String, val expectedGeneration: Long, val action: String,
    val sessionId: String, val segmentId: String? = null, val activity: String? = null, val taskId: String? = null)
@Serializable data class TimeEvidence(val segmentId: String, val sessionId: String, val deviceName: String,
    val activity: String, val startedAt: Long, val endedAt: Long?, val elapsedMillis: Long, val reason: String)
@Serializable data class AccountTimeState(val authority: TimerAuthority = TimerAuthority(), val confirmedMillis: Long = 0,
    val provisionalMillis: Long = 0, val reviews: List<TimeEvidence> = emptyList(), val moreReviews: Boolean = false, val reviewToken: String = "")
@Serializable data class ResolveTime(val segmentId: String, val expectedToken: String = "")

@Serializable data class PausedTimer(val id: String, val activity: String, val startedAt: Long, val elapsedMillis: Long)
@Serializable data class PausedTimersReply(val sessions: List<PausedTimer>, val nextCursor: String? = null)
