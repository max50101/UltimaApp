package app.ultima.protocol

import kotlinx.serialization.Serializable

const val INBOX_TEXT_MAX_BYTES = 16384

@Serializable
data class SendInboxText(val id: String, val recipientDeviceId: String, val text: String)

@Serializable
data class InboxText(
    val id: String,
    val senderDeviceId: String,
    val senderName: String,
    val recipientDeviceId: String,
    val text: String,
    val createdAt: Long,
    val expiresAt: Long,
    val sequence: Long,
)

@Serializable
data class InboxTextPage(val messages: List<InboxText>, val cursor: Long, val more: Boolean)
