package app.ultima.domain
/** Same-server account grants; none of these values authorize anonymous downloads. */
data class FileReceiveCode(val code: String, val expiresAt: Long)

data class FileGrantItem(
    val id: String,
    val fileId: String,
    val fileName: String,
    val peer: String,
    val incoming: Boolean,
    val state: String,
    val savedAt: Long?,
    val revokePending: Boolean = false,
)

data class FileSharingStatus(
    val code: FileReceiveCode? = null,
    val grants: List<FileGrantItem> = emptyList(),
    val notice: String? = null,
)
