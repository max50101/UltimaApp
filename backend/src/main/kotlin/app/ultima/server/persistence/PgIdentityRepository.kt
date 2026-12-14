package app.ultima.server.persistence

import app.ultima.protocol.DeviceRemoval
import app.ultima.protocol.DeviceIdentity
import app.ultima.protocol.DeviceInfo
import app.ultima.protocol.DeviceKeyEntry
import app.ultima.protocol.DeviceKeySignature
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

    override fun recordRemoval(signer: UUID, removal: DeviceRemoval) {
        // revoke() holds the subject row lock. Bound storage to one statement per
        // signer/subject pair even if a caller keeps submitting different key bytes.
        val subject = UUID.fromString(removal.deviceId)
        val updated = connection.execute(
            "UPDATE device_removal SET signing_key = ?, signature = ? WHERE signer_id = ? AND device_id = ?",
            removal.signingKey, removal.signature, signer, subject,
        )
        if (updated == 0) connection.execute(
            "INSERT INTO device_removal(signer_id, device_id, signing_key, signature) VALUES (?, ?, ?, ?)",
            signer, subject, removal.signingKey, removal.signature,
        )
    }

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

    override fun storeDeviceKeys(deviceId: UUID, signingKey: String, agreementKey: String, proof: String?, now: Long) {
        connection.execute(
            """
            INSERT INTO device_key(device_id, signing_key, agreement_key, proof, updated_at) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(device_id) DO UPDATE SET signing_key = EXCLUDED.signing_key,
                agreement_key = EXCLUDED.agreement_key, proof = EXCLUDED.proof, updated_at = EXCLUDED.updated_at
            """.trimIndent(), deviceId, signingKey, agreementKey, proof, now,
        )
    }

    override fun deviceKeyOf(deviceId: UUID): Pair<String, String>? = connection.rows(
        "SELECT signing_key, agreement_key FROM device_key WHERE device_id = ?", deviceId,
    ) { it.getString(1) to it.getString(2) }.singleOrNull()

    override fun storeKeySignature(deviceId: UUID, signerId: UUID, signature: String, proof: String?, now: Long) {
        connection.execute(
            """
            INSERT INTO device_key_signature(device_id, signer_id, signature, proof, created_at) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(device_id, signer_id) DO UPDATE SET signature = EXCLUDED.signature,
                proof = EXCLUDED.proof, created_at = EXCLUDED.created_at
            """.trimIndent(), deviceId, signerId, signature, proof, now,
        )
    }

    override fun deviceKeys(accountId: UUID): List<DeviceKeyEntry> {
        val removals = connection.rows(
            """
            SELECT r.signer_id, r.device_id, r.signing_key, r.signature FROM device_removal r
            JOIN device signer ON signer.id = r.signer_id
            JOIN device subject ON subject.id = r.device_id
            WHERE signer.account_id = ? AND subject.account_id = signer.account_id AND signer.revoked = FALSE
            ORDER BY r.signer_id, r.device_id, r.signing_key
            """.trimIndent(), accountId,
        ) { it.getString(1) to DeviceRemoval(it.getString(2), it.getString(3), it.getString(4)) }
            .groupBy({ it.first }, { it.second })
        val signatures = connection.rows(
            """
            SELECT s.device_id, s.signer_id, s.signature, s.proof
            FROM device_key_signature s
            JOIN device d ON d.id = s.device_id
            JOIN device signer ON signer.id = s.signer_id
            WHERE d.account_id = ? AND signer.account_id = d.account_id
              AND d.revoked = FALSE AND signer.revoked = FALSE
            ORDER BY s.device_id, s.signer_id
            """.trimIndent(), accountId,
        ) { it.getString(1) to DeviceKeySignature(it.getString(2), it.getString(3), it.getString(4)) }
            .groupBy({ it.first }, { it.second })
        return connection.rows(
            """
            SELECT d.id, k.signing_key, k.agreement_key, k.proof FROM device d JOIN device_key k ON k.device_id = d.id
            WHERE d.account_id = ? AND d.revoked = FALSE ORDER BY d.id
            """.trimIndent(), accountId,
        ) {
            val id = it.getString(1)
            DeviceKeyEntry(id, it.getString(2), it.getString(3), it.getString(4), signatures[id].orEmpty(), removals[id].orEmpty())
        }
    }

    override fun clearDeviceKeys(deviceId: UUID) {
        connection.execute("DELETE FROM device_key_signature WHERE signer_id = ? OR device_id = ?", deviceId, deviceId)
        connection.execute("DELETE FROM device_key WHERE device_id = ?", deviceId)
    }
}
