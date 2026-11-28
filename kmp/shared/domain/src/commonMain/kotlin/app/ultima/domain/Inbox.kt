package app.ultima.domain

enum class InboxDelivery {
    QUEUED,
    SENT,
    RECEIVED,
    FAILED,
    CANCELLED,
}

data class InboxItem(
    val id: String,
    val peer: String,
    val text: String,
    val status: InboxDelivery,
    val createdAt: Long,
    val error: String? = null,
    val receivedAt: Long? = null,
    val receiptNotice: String? = null,
    /** The file transfer this message carries, if any; the file itself is listed with the files. */
    val fileId: String? = null,
)

data class InboxStatus(
    val linked: Boolean = false,
    val devices: List<PairedDevice> = emptyList(),
    val items: List<InboxItem> = emptyList(),
    val notice: String? = null,
)

interface InboxRepository {
    suspend fun inboxStatus(): InboxStatus

    /** [text] may be blank only when [fileId] names a file queued for the same recipient. */
    suspend fun queueText(recipient: String, text: String, fileId: String? = null)

    suspend fun refreshInbox()

    suspend fun retryInbox()

    suspend fun cancelInbox(id: String)
}
