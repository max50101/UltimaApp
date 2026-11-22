package app.ultima.server.persistence

import app.ultima.protocol.*
import app.ultima.server.Principal
import java.util.UUID

data class StoredInboxText(val message: InboxText, val requestHash: String, val expired: Boolean)

interface InboxRepository {
    fun received(principal: Principal, id: String, now: Long): Long?

    fun receipt(principal: Principal, id: String): Long?

    fun find(account: UUID, id: String): StoredInboxText?

    fun expire(account: UUID, now: Long)

    fun count(account: UUID): Long

    fun insert(
        principal: Principal,
        request: SendInboxText,
        sender: String,
        hash: String,
        now: Long,
        expires: Long,
    ): InboxText

    fun page(principal: Principal, cursor: Long, now: Long): List<InboxText>
}
