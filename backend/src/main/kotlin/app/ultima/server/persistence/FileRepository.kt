package app.ultima.server.persistence

import app.ultima.protocol.*
import app.ultima.server.Principal
import java.util.UUID

data class StoredInboxFile(
    val file: InboxFile,
    val blobKey: String,
    val purged: Boolean,
    val verified: Boolean = false,
    val savedAt: Long? = null,
)

interface FileRepository {
    fun recordSaved(account: UUID, id: String, now: Long)

    fun find(account: UUID, id: String): StoredInboxFile?

    fun reserve(
        principal: Principal,
        request: StartFileUpload,
        sender: String,
        blobKey: String,
        now: Long,
        expires: Long,
    ): StoredInboxFile

    fun reservedBytes(account: UUID): Long

    fun reservedCount(account: UUID): Long

    fun advance(account: UUID, id: String, offset: Long)

    fun state(account: UUID, id: String, state: FileDeliveryState)

    fun expire(account: UUID, now: Long)

    fun purgeable(account: UUID): List<StoredInboxFile>

    fun markPurged(account: UUID, id: String)

    fun incoming(principal: Principal, now: Long): List<InboxFile>
}
