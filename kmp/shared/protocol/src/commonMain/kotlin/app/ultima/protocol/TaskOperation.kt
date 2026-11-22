package app.ultima.protocol

import kotlinx.serialization.Serializable

/** Durable local operation payload. Transport acceptance/negotiation is introduced in M4. */
@Serializable
data class TaskOperation(
    val taskId: String,
    val ownerId: String,
    val title: String,
    val notes: String,
    val status: String,
    val order: Long,
    val area: String,
    val plannedDate: String?,
    val estimateMinutes: Int?,
    val revision: Long,
    val deleted: Boolean,
    val placement: Boolean = false,
    val beforeId: String? = null,
)
