package app.ultima.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

const val INBOX_TEXT_MAX_BYTES = 16384

/**
 * [fileId] names a file transfer to the same recipient that this message carries (ADR-035); the
 * text may then be empty. It is left out when absent, so a message without a file reads and hashes
 * exactly as before the field existed, also on a server that refuses unknown fields.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SendInboxText(
    val id: String,
    val recipientDeviceId: String,
    val text: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val fileId: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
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
    @EncodeDefault(EncodeDefault.Mode.NEVER) val fileId: String? = null,
)

@Serializable
data class InboxTextPage(val messages: List<InboxText>, val cursor: Long, val more: Boolean)
