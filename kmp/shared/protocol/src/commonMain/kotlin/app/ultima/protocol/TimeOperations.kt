package app.ultima.protocol

import kotlinx.serialization.Serializable

@Serializable data class SegmentOperation(
    val id: String, val deviceId: String, val startedAt: Long, val endedAt: Long?,
    val elapsedMillis: Long, val estimated: Boolean, val clockChanged: Boolean,
)
@Serializable data class TimerOperation(
    val id: String, val ownerId: String, val taskId: String?, val activity: String,
    val startedAt: Long, val status: String, val revision: Long, val segments: List<SegmentOperation>,
)
@Serializable data class ReminderOperation(
    val id: String, val ownerId: String, val targetDeviceId: String, val taskId: String,
    val title: String, val dueAt: Long, val localDateTime: String, val zoneId: String,
    val occurrenceId: String, val status: String, val revision: Long, val attempts: Long, val senderDeviceId: String? = null,
)
