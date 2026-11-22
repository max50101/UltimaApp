package app.ultima.protocol

import kotlinx.serialization.Serializable

@Serializable data class ReceiveFileCode(val code: String, val expiresAt: Long)

@Serializable data class GrantSharedFile(val fileId: String, val code: String)

@Serializable
enum class SharedGrantState {
    ACTIVE,
    REVOKED,
    EXPIRED,
}

@Serializable
data class SharedFileGrant(
    val id: String,
    val ownerAccountId: String,
    val ownerName: String,
    val recipientAccountId: String,
    val recipientName: String,
    val file: InboxFile,
    val state: SharedGrantState,
    val savedAt: Long? = null,
    val savedDeviceCount: Int = 0,
)

@Serializable data class SharedFileGrants(val grants: List<SharedFileGrant>)
