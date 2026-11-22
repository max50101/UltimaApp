package app.ultima.server.persistence

import app.ultima.protocol.*
import app.ultima.server.*
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

internal class PgFileSharingRepository(private val connection: Connection) : FileSharingRepository {
    private val files = PgFileRepository(connection)

    override fun createCode(account: UUID, device: UUID, hash: String, expiresAt: Long) {
        connection.execute(
            "INSERT INTO file_receive_code VALUES(?,?,?,?,NULL)",
            hash,
            account,
            device,
            expiresAt,
        )
    }

    override fun liveCodes(account: UUID, now: Long) =
        connection
            .rows(
                "SELECT count(*) FROM file_receive_code WHERE account_id=? AND expires_at>? AND grant_id IS NULL",
                account,
                now,
            ) {
                it.getLong(1)
            }
            .single()

    override fun code(hash: String) =
        connection
            .rows(
                "SELECT c.*,d.revoked FROM file_receive_code c JOIN device d ON d.id=c.device_id WHERE code_hash=?",
                hash,
            ) {
                FileCodeRecord(
                    it.getObject("account_id", UUID::class.java),
                    !it.getBoolean("revoked"),
                    it.getLong("expires_at"),
                    it.getString("grant_id"),
                )
            }
            .singleOrNull()

    override fun bindCode(hash: String, grant: String) {
        connection.execute(
            "UPDATE file_receive_code SET grant_id=? WHERE code_hash=?",
            uuid(grant),
            hash,
        )
    }

    override fun owner(grant: String, recipient: UUID) =
        connection
            .rows(
                "SELECT owner_id FROM shared_file_grant WHERE id=? AND recipient_id=?",
                uuid(grant),
                recipient,
            ) {
                it.getObject(1, UUID::class.java)
            }
            .singleOrNull()

    override fun grant(id: String, now: Long) =
        connection
            .rows("SELECT * FROM shared_file_grant WHERE id=?", uuid(id)) { it.record(now) }
            .singleOrNull()

    override fun existing(owner: UUID, file: String, recipient: UUID, now: Long) =
        connection
            .rows(
                "SELECT * FROM shared_file_grant WHERE owner_id=? AND file_id=? AND recipient_id=?",
                owner,
                uuid(file),
                recipient,
            ) {
                it.record(now)
            }
            .singleOrNull()

    override fun activeCount(account: UUID, incoming: Boolean, now: Long): Long {
        val column = if (incoming) "recipient_id" else "owner_id"
        return connection
            .rows(
                "SELECT count(*) FROM shared_file_grant g JOIN inbox_file f ON f.account_id=g.owner_id AND f.id=g.file_id WHERE g.$column=? AND NOT g.revoked AND f.state='READY' AND f.expires_at>?",
                account,
                now,
            ) {
                it.getLong(1)
            }
            .single()
    }

    override fun create(owner: UUID, file: String, recipient: UUID, id: String, now: Long) {
        connection.execute(
            "INSERT INTO shared_file_grant(id,owner_id,file_id,recipient_id,created_at) VALUES(?,?,?,?,?)",
            uuid(id),
            owner,
            uuid(file),
            recipient,
            now,
        )
    }

    override fun outgoing(owner: UUID, now: Long) =
        connection.rows(
            "SELECT g.* FROM shared_file_grant g JOIN inbox_file f ON f.account_id=g.owner_id AND f.id=g.file_id WHERE g.owner_id=? ORDER BY (NOT g.revoked AND f.state='READY' AND f.expires_at>?) DESC,g.created_at DESC,g.id LIMIT 100",
            owner,
            now,
        ) {
            it.record(now)
        }

    override fun incoming(recipient: UUID, now: Long) =
        connection.rows(
            "SELECT g.* FROM shared_file_grant g JOIN inbox_file f ON f.account_id=g.owner_id AND f.id=g.file_id WHERE g.recipient_id=? ORDER BY (NOT g.revoked AND f.state='READY' AND f.expires_at>?) DESC,g.created_at DESC,g.id LIMIT 100",
            recipient,
            now,
        ) {
            it.record(now)
        }

    override fun revoke(owner: UUID, id: String) {
        connection.execute(
            "UPDATE shared_file_grant SET revoked=TRUE WHERE owner_id=? AND id=?",
            owner,
            uuid(id),
        )
    }

    override fun saved(id: String, device: UUID, now: Long): Long {
        val saved =
            connection
                .rows(
                    "INSERT INTO shared_file_receipt VALUES(?,?,?) ON CONFLICT(grant_id,device_id) DO UPDATE SET saved_at=shared_file_receipt.saved_at RETURNING saved_at",
                    uuid(id),
                    device,
                    now,
                ) {
                    it.getLong(1)
                }
                .single()
        connection.execute(
            "UPDATE shared_file_grant SET saved_at=COALESCE(saved_at,?) WHERE id=?",
            saved,
            uuid(id),
        )
        return saved
    }

    private fun ResultSet.record(now: Long): SharedFileGrant {
        val owner = getObject("owner_id", UUID::class.java)
        val recipient = getObject("recipient_id", UUID::class.java)
        val file = requireNotNull(files.find(owner, getString("file_id"))).file
        fun name(id: UUID) =
            connection.rows("SELECT name FROM account WHERE id=?", id) { it.getString(1) }.single()
        return SharedFileGrant(
            getString("id"),
            owner.toString(),
            name(owner),
            recipient.toString(),
            name(recipient),
            file,
            if (getBoolean("revoked")) SharedGrantState.REVOKED
            else if (file.state != FileDeliveryState.READY || file.expiresAt <= now)
                SharedGrantState.EXPIRED
            else SharedGrantState.ACTIVE,
            getObject("saved_at")?.let { (it as Number).toLong() },
            connection
                .rows(
                    "SELECT count(*) FROM shared_file_receipt WHERE grant_id=?",
                    getObject("id", UUID::class.java),
                ) {
                    it.getInt(1)
                }
                .single(),
        )
    }
}
