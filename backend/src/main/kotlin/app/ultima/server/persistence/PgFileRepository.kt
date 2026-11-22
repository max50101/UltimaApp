package app.ultima.server.persistence

import app.ultima.protocol.*
import app.ultima.server.*
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

internal class PgFileRepository(private val connection: Connection) : FileRepository {
    override fun recordSaved(account: UUID, id: String, now: Long) {
        connection.execute(
            "UPDATE inbox_file SET recipient_saved_at=COALESCE(recipient_saved_at,?) WHERE account_id=? AND id=?",
            now,
            account,
            uuid(id),
        )
    }

    override fun find(account: UUID, id: String) =
        connection
            .rows("SELECT * FROM inbox_file WHERE account_id=? AND id=?", account, uuid(id)) {
                it.stored()
            }
            .singleOrNull()

    override fun reserve(
        principal: Principal,
        request: StartFileUpload,
        sender: String,
        blobKey: String,
        now: Long,
        expires: Long,
    ) =
        connection
            .rows(
                "INSERT INTO inbox_file(account_id,id,sender_id,sender_name,recipient_id,file_name,size,sha256,blob_key,state,created_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?,'UPLOADING',?,?) RETURNING *",
                principal.accountId,
                uuid(request.id),
                principal.deviceId,
                sender,
                uuid(request.recipientDeviceId),
                request.fileName,
                request.size,
                request.sha256,
                uuid(blobKey),
                now,
                expires,
            ) {
                it.stored()
            }
            .single()

    override fun reservedBytes(account: UUID) =
        connection
            .rows(
                "SELECT COALESCE(sum(size),0)::bigint FROM inbox_file WHERE account_id=? AND purged=FALSE",
                account,
            ) {
                it.getLong(1)
            }
            .single()

    override fun reservedCount(account: UUID) =
        connection
            .rows("SELECT count(*) FROM inbox_file WHERE account_id=? AND purged=FALSE", account) {
                it.getLong(1)
            }
            .single()

    override fun advance(account: UUID, id: String, offset: Long) {
        connection.execute(
            "UPDATE inbox_file SET upload_offset=? WHERE account_id=? AND id=?",
            offset,
            account,
            uuid(id),
        )
    }

    override fun state(account: UUID, id: String, state: FileDeliveryState) {
        connection.execute(
            "UPDATE inbox_file SET state=?,verified=verified OR ? WHERE account_id=? AND id=?",
            state.name,
            state == FileDeliveryState.READY,
            account,
            uuid(id),
        )
    }

    override fun expire(account: UUID, now: Long) {
        connection.execute(
            "UPDATE inbox_file SET state='EXPIRED' WHERE account_id=? AND expires_at<=? AND state IN ('UPLOADING','READY')",
            account,
            now,
        )
    }

    override fun purgeable(account: UUID) =
        connection.rows(
            "SELECT * FROM inbox_file WHERE account_id=? AND state IN ('CANCELLED','EXPIRED') AND purged=FALSE",
            account,
        ) {
            it.stored()
        }

    override fun markPurged(account: UUID, id: String) {
        connection.execute(
            "UPDATE inbox_file SET purged=TRUE WHERE account_id=? AND id=?",
            account,
            uuid(id),
        )
    }

    override fun incoming(principal: Principal, now: Long) =
        connection.rows(
            "SELECT * FROM inbox_file WHERE account_id=? AND recipient_id=? AND sender_id<>recipient_id AND state='READY' AND expires_at>? ORDER BY created_at DESC,id LIMIT 100",
            principal.accountId,
            principal.deviceId,
            now,
        ) {
            it.stored().file
        }

    private fun ResultSet.stored() =
        StoredInboxFile(
            InboxFile(
                getString("id"),
                getString("sender_id"),
                getString("sender_name"),
                getString("recipient_id"),
                getString("file_name"),
                getLong("size"),
                getString("sha256"),
                getLong("upload_offset"),
                FileDeliveryState.valueOf(getString("state")),
                getLong("created_at"),
                getLong("expires_at"),
            ),
            getString("blob_key"),
            getBoolean("purged"),
            getBoolean("verified"),
            getObject("recipient_saved_at")?.let { (it as Number).toLong() },
        )
}
