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
)

data class InboxStatus(
    val linked: Boolean = false,
    val devices: List<PairedDevice> = emptyList(),
    val items: List<InboxItem> = emptyList(),
    val notice: String? = null,
)

interface InboxRepository {
    suspend fun inboxStatus(): InboxStatus

    suspend fun queueText(recipient: String, text: String)

    suspend fun refreshInbox()

    suspend fun retryInbox()

    suspend fun cancelInbox(id: String)
}
