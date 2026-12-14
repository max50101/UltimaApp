package app.ultima.server.persistence

import app.ultima.domain.JoinRequestState
import app.ultima.server.execute
import app.ultima.server.rows
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

internal class PgAccountJoinRepository(private val connection: Connection) : AccountJoinRepository {
    private val columns =
        "id, account_number, device_id, device_name, commitment, approver_value, new_value, state, collected, expires_at, decline_reason, approver_device, confirm_only, form"

    private val live = "expires_at > ? AND state <> 'DECLINED' AND collected = FALSE"

    override fun deleteExpired(before: Long) {
        connection.execute("DELETE FROM account_join WHERE expires_at < ?", before)
    }

    override fun liveCount(now: Long): Int =
        connection.rows("SELECT count(*) FROM account_join WHERE $live", now) { it.getInt(1) }.single()

    override fun lockNumber(number: String) {
        connection.rows("SELECT pg_advisory_xact_lock(hashtext('account_join:' || ?))", number) { Unit }
    }

    override fun liveForNumber(number: String, now: Long): Int =
        connection.rows("SELECT count(*) FROM account_join WHERE account_number = ? AND $live", number, now) {
            it.getInt(1)
        }.single()

    override fun create(
        id: UUID,
        number: String,
        deviceId: UUID,
        deviceName: String,
        secretHash: String,
        commitment: String,
        now: Long,
        expiresAt: Long,
        confirmOnly: Boolean,
        form: String?,
    ) {
        connection.execute(
            """
            INSERT INTO account_join(id, account_number, device_id, device_name, secret_hash, commitment,
                state, created_at, expires_at, confirm_only, form)
            VALUES (?, ?, ?, ?, ?, ?, 'WAITING_FOR_APPROVER', ?, ?, ?, ?)
            """.trimIndent(),
            id, number, deviceId, deviceName, secretHash, commitment, now, expiresAt, confirmOnly, form,
        )
    }

    override fun find(id: UUID, secretHash: String): AccountJoinRecord? =
        connection.rows("SELECT $columns FROM account_join WHERE id = ? AND secret_hash = ?", id, secretHash, read = ::record)
            .singleOrNull()

    override fun lock(id: UUID): AccountJoinRecord? =
        connection.rows("SELECT $columns FROM account_join WHERE id = ? FOR UPDATE", id, read = ::record).singleOrNull()

    override fun live(number: String, now: Long): List<AccountJoinRecord> =
        connection.rows(
            "SELECT $columns FROM account_join WHERE account_number = ? AND $live ORDER BY created_at, id",
            number, now, read = ::record,
        )

    override fun challenge(id: UUID, value: String, approverDevice: UUID) {
        connection.execute(
            "UPDATE account_join SET approver_value = ?, approver_device = ?, state = 'WAITING_FOR_REVEAL' WHERE id = ?",
            value, approverDevice, id,
        )
    }

    override fun reveal(id: UUID, value: String) {
        connection.execute("UPDATE account_join SET new_value = ?, state = 'READY_TO_COMPARE' WHERE id = ?", value, id)
    }

    override fun state(id: UUID, state: JoinRequestState) {
        connection.execute("UPDATE account_join SET state = ? WHERE id = ?", state.name, id)
    }

    override fun refuse(id: UUID, reason: String) {
        connection.execute("UPDATE account_join SET state = 'DECLINED', decline_reason = ? WHERE id = ?", reason, id)
    }

    override fun collected(id: UUID) {
        connection.execute("UPDATE account_join SET collected = TRUE WHERE id = ?", id)
    }

    private fun record(row: ResultSet) =
        AccountJoinRecord(
            row.getObject("id", UUID::class.java),
            row.getString("account_number"),
            row.getObject("device_id", UUID::class.java),
            row.getString("device_name"),
            row.getString("commitment"),
            row.getString("approver_value"),
            row.getString("new_value"),
            JoinRequestState.valueOf(row.getString("state")),
            row.getBoolean("collected"),
            row.getLong("expires_at"),
            row.getString("decline_reason"),
            row.getObject("approver_device", UUID::class.java),
            row.getBoolean("confirm_only"),
            row.getString("form"),
        )
}
