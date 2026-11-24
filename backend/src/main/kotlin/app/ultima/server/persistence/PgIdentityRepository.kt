package app.ultima.server.persistence

import app.ultima.protocol.DeviceIdentity
import app.ultima.protocol.DeviceInfo
import app.ultima.protocol.PendingPairing
import app.ultima.server.Principal
import app.ultima.server.execute
import app.ultima.server.rows
import java.sql.Connection
import java.util.UUID

internal class PgIdentityRepository(private val connection: Connection) : IdentityRepository {
    override fun createAccount(id: UUID, name: String, number: String): Boolean = connection.execute(
        "INSERT INTO account(id, name, number) VALUES (?, ?, ?) ON CONFLICT (number) DO NOTHING", id, name, number,
    ) == 1

    override fun lockAccount(id: UUID): Boolean = connection.rows(
        "SELECT id FROM account WHERE id = ? FOR UPDATE", id,
    ) { it.getString(1) }.isNotEmpty()

    override fun accountName(id: UUID): String = connection.rows(
        "SELECT name FROM account WHERE id = ?", id,
    ) { it.getString(1) }.single()

    override fun accountNumber(id: UUID): String = connection.rows(
        "SELECT number FROM account WHERE id = ?", id,
    ) { it.getString(1) }.single()

    override fun accountByNumber(number: String): UUID? = connection.rows(
        "SELECT id FROM account WHERE number = ?", number,
    ) { it.getObject(1, UUID::class.java) }.singleOrNull()

    override fun identity(principal: Principal): DeviceIdentity = connection.rows(
        """
        SELECT a.name AS account_name, d.name AS device_name, a.number AS account_number
        FROM account a JOIN device d ON d.account_id = a.id
        WHERE a.id = ? AND d.id = ?
        """.trimIndent(),
        principal.accountId, principal.deviceId,
    ) {
        DeviceIdentity(principal.accountId.toString(), it.getString("account_name"),
            principal.deviceId.toString(), it.getString("device_name"), it.getString("account_number"))
    }.single()

    override fun devices(accountId: UUID): List<DeviceInfo> = connection.rows(
        "SELECT id, name, revoked FROM device WHERE account_id = ? ORDER BY name, id", accountId,
    ) { DeviceInfo(it.getString(1), it.getString(2), it.getBoolean(3)) }

    override fun revoke(accountId: UUID, deviceId: UUID): Boolean = connection.execute(
        "UPDATE device SET revoked = TRUE WHERE account_id = ? AND id = ?", accountId, deviceId,
    ) == 1

    override fun createPairing(id: UUID, accountId: UUID, codeHash: String, expiresAt: Long, approved: Boolean) {
        connection.execute(
            "INSERT INTO pairing(id, account_id, code_hash, expires_at, bootstrap, approved) VALUES (?, ?, ?, ?, ?, ?)",
            id, accountId, codeHash, expiresAt, approved, approved,
        )
    }

    override fun pending(accountId: UUID, now: Long): List<PendingPairing> = connection.rows(
        """
        SELECT id, requested_device, requested_name, expires_at FROM pairing
        WHERE account_id = ? AND consumed = FALSE AND approved = FALSE
          AND requested_device IS NOT NULL AND expires_at > ?
        ORDER BY expires_at
        """.trimIndent(), accountId, now,
    ) { PendingPairing(it.getString(1), it.getString(2), it.getString(3), it.getLong(4)) }

    override fun confirm(accountId: UUID, pairingId: UUID, now: Long): Boolean = connection.execute(
        """
        UPDATE pairing SET approved = TRUE
        WHERE account_id = ? AND id = ? AND requested_device IS NOT NULL
          AND consumed = FALSE AND expires_at > ?
        """.trimIndent(), accountId, pairingId, now,
    ) == 1

    override fun pairingAccount(codeHash: String): UUID? = connection.rows(
        "SELECT account_id FROM pairing WHERE code_hash = ?", codeHash,
    ) { it.getObject(1, UUID::class.java) }.singleOrNull()

    override fun lockPairing(codeHash: String): PairingRecord? = connection.rows(
        """
        SELECT id, account_id, approved, expires_at, consumed, requested_device, requested_name
        FROM pairing WHERE code_hash = ? FOR UPDATE
        """.trimIndent(), codeHash,
    ) {
        PairingRecord(it.getObject(1, UUID::class.java), it.getObject(2, UUID::class.java),
            it.getBoolean(3), it.getLong(4), it.getBoolean(5), it.getString(6), it.getString(7))
    }.singleOrNull()

    override fun requestPairing(id: UUID, deviceId: UUID, name: String) {
        connection.execute("UPDATE pairing SET requested_device = ?, requested_name = ? WHERE id = ?", deviceId, name, id)
    }

    override fun deviceAccount(deviceId: UUID): UUID? = connection.rows(
        "SELECT account_id FROM device WHERE id = ?", deviceId,
    ) { it.getObject(1, UUID::class.java) }.singleOrNull()

    override fun pairDevice(deviceId: UUID, accountId: UUID, name: String, credentialHash: String): Boolean = connection.execute(
        """
        INSERT INTO device(id, account_id, name, credential_hash) VALUES (?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET name = EXCLUDED.name,
            credential_hash = EXCLUDED.credential_hash, revoked = FALSE
        WHERE device.account_id = EXCLUDED.account_id
        """.trimIndent(), deviceId, accountId, name, credentialHash,
    ) == 1

    override fun consumePairing(id: UUID) {
        connection.execute("UPDATE pairing SET consumed = TRUE WHERE id = ?", id)
    }
}
