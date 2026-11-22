package app.ultima.protocol

import kotlinx.serialization.Serializable

const val FILE_CHUNK_BYTES = 262144
const val FILE_MAX_BYTES = 67108864L
const val FILE_ACCOUNT_QUOTA = 268435456L

@Serializable
enum class FileDeliveryState {
    UPLOADING,
    READY,
    CANCELLED,
    EXPIRED,
}

@Serializable
data class StartFileUpload(
    val id: String,
    val recipientDeviceId: String,
    val fileName: String,
    val size: Long,
    val sha256: String,
)

@Serializable
data class InboxFile(
    val id: String,
    val senderDeviceId: String,
    val senderName: String,
    val recipientDeviceId: String,
    val fileName: String,
    val size: Long,
    val sha256: String,
    val offset: Long,
    val state: FileDeliveryState,
    val createdAt: Long,
    val expiresAt: Long,
)

/** Data is bounded base64; offset always counts decoded bytes. */
@Serializable data class FileChunk(val offset: Long, val data: String)

@Serializable data class InboxFileList(val files: List<InboxFile>)

@Serializable data class AcceptedFileCommand(val accepted: Boolean = true)
