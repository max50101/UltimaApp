package app.ultima.server.persistence

import app.ultima.protocol.*
import app.ultima.server.*
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

internal class PgInboxRepository(private val connection: Connection) : InboxRepository {
    override fun received(principal: Principal, id: String, now: Long): Long? =
        connection
            .rows(
                "UPDATE inbox_text SET received_at=COALESCE(received_at,?) WHERE account_id=? AND id=? AND recipient_id=? RETURNING received_at",
                now,
                principal.accountId,
                uuid(id),
                principal.deviceId,
            ) {
                it.getLong(1)
            }
            .singleOrNull()

    override fun receipt(principal: Principal, id: String): Long? =
        connection
            .rows(
                "SELECT received_at FROM inbox_text WHERE account_id=? AND id=? AND sender_id=?",
                principal.accountId,
                uuid(id),
                principal.deviceId,
            ) {
                it.getObject(1)?.let { value -> (value as Number).toLong() }
            }
            .singleOrNull()

    override fun find(account: UUID, id: String) =
        connection
            .rows("SELECT * FROM inbox_text WHERE account_id=? AND id=?", account, uuid(id)) {
                StoredInboxText(
                    it.message(),
                    it.getString("request_hash"),
                    it.getString("body") == null,
                )
            }
            .singleOrNull()

    override fun expire(account: UUID, now: Long) {
        connection.execute(
            "UPDATE inbox_text SET body=NULL WHERE account_id=? AND expires_at<=? AND body IS NOT NULL",
            account,
            now,
        )
    }

    override fun count(account: UUID) =
        connection
            .rows(
                "SELECT count(*) FROM inbox_text WHERE account_id=? AND body IS NOT NULL",
                account,
            ) {
                it.getLong(1)
            }
            .single()

    override fun insert(
        principal: Principal,
        request: SendInboxText,
        sender: String,
        hash: String,
        now: Long,
        expires: Long,
    ): InboxText =
        connection
            .rows(
                "INSERT INTO inbox_text(account_id,id,sender_id,sender_name,recipient_id,body,request_hash,created_at,expires_at,file_id) VALUES(?,?,?,?,?,?,?,?,?,?) RETURNING *",
                principal.accountId,
                uuid(request.id),
                principal.deviceId,
                sender,
                uuid(request.recipientDeviceId),
                request.text,
                hash,
                now,
                expires,
                request.fileId?.let(::uuid),
            ) {
                it.message()
            }
            .single()

    override fun page(principal: Principal, cursor: Long, now: Long) =
        connection.rows(
            "SELECT * FROM inbox_text WHERE account_id=? AND recipient_id=? AND sequence>? AND expires_at>? AND body IS NOT NULL ORDER BY sequence LIMIT 101",
            principal.accountId,
            principal.deviceId,
            cursor,
            now,
        ) {
            it.message()
        }

    private fun ResultSet.message() =
        InboxText(
            getString("id"),
            getString("sender_id"),
            getString("sender_name"),
            getString("recipient_id"),
            getString("body").orEmpty(),
            getLong("created_at"),
            getLong("expires_at"),
            getLong("sequence"),
            getString("file_id"),
        )
}
