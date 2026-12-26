package app.ultima.domain

enum class TransferDirection {
    OUTGOING,
    INCOMING,
}

enum class TransferPhase {
    PREPARING,
    QUEUED,
    UPLOADING,
    UPLOADED,
    AVAILABLE,
    DOWNLOADING,
    DOWNLOADED,
    CANCEL_PENDING,
    CANCELLED,
    FAILED,
    EXPIRED,
}

data class FileTransferItem(
    val id: String,
    val name: String,
    val peer: String,
    val size: Long,
    val progress: Long,
    val direction: TransferDirection,
    val phase: TransferPhase,
    val destination: String? = null,
    val error: String? = null,
    val shareable: Boolean = false,
    val recipientSavedAt: Long? = null,
    val receiptPending: Boolean = false,
    val receiptNotice: String? = null,
    /** A message on this device carries this file. */
    val attached: Boolean = false,
    val sourceDeviceId: String? = null,
)

data class FileTransferStatus(
    val linked: Boolean = false,
    val items: List<FileTransferItem> = emptyList(),
    val notice: String? = null,
    val sharing: FileSharingStatus = FileSharingStatus(),
)

fun previewableImage(name: String, size: Long) =
    size in 1..16_777_216L && name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif")

interface FileTransfers {
    suspend fun preview(id: String): ByteArray = throw SyncFailure("Image preview unavailable.")

    suspend fun receiveCode(): Unit = throw SyncFailure("Sharing is unavailable.")

    suspend fun grant(fileId: String, code: String): Unit =
        throw SyncFailure("Sharing is unavailable.")

    suspend fun revokeGrant(id: String): Unit = throw SyncFailure("Sharing is unavailable.")

    suspend fun status(): FileTransferStatus

    /** Returns the ID of the new transfer, so that a message can name it. */
    suspend fun queueUpload(recipient: String, source: String): String

    suspend fun save(id: String, destination: String)

    suspend fun retry(id: String)

    suspend fun cancel(id: String)

    suspend fun refresh()

    suspend fun step(): Boolean
}
