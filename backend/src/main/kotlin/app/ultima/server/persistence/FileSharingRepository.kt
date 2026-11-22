package app.ultima.server.persistence

import app.ultima.protocol.*
import java.util.UUID

data class FileCodeRecord(
    val account: UUID,
    val activeDevice: Boolean,
    val expiresAt: Long,
    val grant: String?,
)

interface FileSharingRepository {
    fun createCode(account: UUID, device: UUID, hash: String, expiresAt: Long)

    fun liveCodes(account: UUID, now: Long): Long

    fun code(hash: String): FileCodeRecord?

    fun bindCode(hash: String, grant: String)

    fun owner(grant: String, recipient: UUID): UUID?

    fun grant(id: String, now: Long): SharedFileGrant?

    fun existing(owner: UUID, file: String, recipient: UUID, now: Long): SharedFileGrant?

    fun activeCount(account: UUID, incoming: Boolean, now: Long): Long

    fun create(owner: UUID, file: String, recipient: UUID, id: String, now: Long)

    fun outgoing(owner: UUID, now: Long): List<SharedFileGrant>

    fun incoming(recipient: UUID, now: Long): List<SharedFileGrant>

    fun revoke(owner: UUID, id: String)

    fun saved(id: String, device: UUID, now: Long): Long
}
