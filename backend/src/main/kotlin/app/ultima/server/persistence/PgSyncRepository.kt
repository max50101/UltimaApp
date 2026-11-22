package app.ultima.server.persistence

import app.ultima.protocol.EntityRecord
import app.ultima.server.Principal
import app.ultima.server.execute
import app.ultima.server.rows
import app.ultima.server.syncJson
import app.ultima.server.uuid
import kotlinx.serialization.json.*
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

internal class PgSyncRepository(private val connection: Connection) : SyncRepository {
    override fun entity(accountId: UUID, kind: String, id: String): EntityRecord? = connection.rows(
        "SELECT * FROM sync_entity WHERE account_id = ? AND kind = ? AND id = ?", accountId, kind, uuid(id),
    ) { it.record() }.singleOrNull()

    override fun save(
        principal: Principal,
        kind: String,
        id: String,
        payload: JsonElement,
        deleted: Boolean,
        operationId: String,
    ): EntityRecord {
        val previous = entity(principal.accountId, kind, id)
        val revision = (previous?.revision ?: 0) + 1
        val cursor = connection.rows(
            "UPDATE account SET cursor = cursor + 1 WHERE id = ? RETURNING cursor", principal.accountId,
        ) { it.getLong(1) }.single()
        val normalized = JsonObject(payload.jsonObject + mapOf(
            "revision" to JsonPrimitive(revision),
            "ownerId" to JsonPrimitive(principal.accountId.toString()),
        ))
        val record = EntityRecord(kind, id, revision, normalized, deleted, principal.deviceId.toString(), operationId, cursor)
        connection.execute(
            """
            INSERT INTO sync_entity(account_id, kind, id, revision, payload, deleted, device_id, operation_id, cursor)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(account_id, kind, id) DO UPDATE SET revision = EXCLUDED.revision,
                payload = EXCLUDED.payload, deleted = EXCLUDED.deleted, device_id = EXCLUDED.device_id,
                operation_id = EXCLUDED.operation_id, cursor = EXCLUDED.cursor
            """.trimIndent(),
            principal.accountId, kind, uuid(id), revision, normalized.toString(), deleted,
            principal.deviceId, uuid(operationId), cursor,
        )
        connection.execute(
            """
            INSERT INTO sync_change(account_id, cursor, kind, id, revision, payload, deleted, device_id, operation_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            principal.accountId, cursor, kind, uuid(id), revision, normalized.toString(), deleted,
            principal.deviceId, uuid(operationId),
        )
        return record
    }

    override fun operation(accountId: UUID, operationId: String): StoredOperation? = connection.rows(
        "SELECT device_id, request_hash, result FROM operation_result WHERE account_id = ? AND operation_id = ?",
        accountId, uuid(operationId),
    ) { StoredOperation(it.getObject(1, UUID::class.java), it.getString(2), it.getString(3)) }.singleOrNull()

    override fun recordOperation(principal: Principal, operationId: String, requestHash: String, result: String) {
        connection.execute(
            "INSERT INTO operation_result(account_id, operation_id, device_id, request_hash, result) VALUES (?, ?, ?, ?, ?)",
            principal.accountId, uuid(operationId), principal.deviceId, requestHash, result,
        )
    }

    override fun tasks(accountId: UUID): List<EntityRecord> = connection.rows(
        "SELECT * FROM sync_entity WHERE account_id = ? AND kind = 'task' AND deleted = FALSE", accountId,
    ) { it.record() }

    override fun recipientExists(accountId: UUID, deviceId: String, includeRevoked: Boolean): Boolean = connection.rows(
        "SELECT id FROM device WHERE account_id = ? AND id = ? AND (revoked = FALSE OR ?)",
        accountId, uuid(deviceId), includeRevoked,
    ) { it.getString(1) }.isNotEmpty()

    override fun occurrenceExists(accountId: UUID, occurrenceId: String, exceptId: String): Boolean = connection.rows(
        "SELECT id FROM sync_entity WHERE account_id = ? AND kind = 'reminder' AND payload::jsonb->>'occurrenceId' = ? AND id <> ?",
        accountId, occurrenceId, uuid(exceptId),
    ) { it.getString(1) }.isNotEmpty()

    override fun cursor(accountId: UUID): Long = connection.rows(
        "SELECT cursor FROM account WHERE id = ?", accountId,
    ) { it.getLong(1) }.single()

    override fun changes(accountId: UUID, after: Long): List<EntityRecord> = connection.rows(
        "SELECT * FROM sync_change WHERE account_id = ? AND cursor > ? ORDER BY cursor LIMIT 100", accountId, after,
    ) { it.record() }

    override fun snapshot(accountId: UUID, watermark: Long, after: String): List<EntityRecord> = connection.rows(
        """
        SELECT * FROM (
            SELECT DISTINCT ON (kind, id) * FROM sync_change
            WHERE account_id = ? AND cursor <= ? ORDER BY kind, id, cursor DESC
        ) version
        WHERE kind || ':' || id::text > ? ORDER BY kind, id LIMIT 100
        """.trimIndent(), accountId, watermark, after,
    ) { it.record() }

    private fun ResultSet.record() = EntityRecord(
        getString("kind"), getString("id"), getLong("revision"),
        syncJson.parseToJsonElement(getString("payload")), getBoolean("deleted"),
        getString("device_id"), getString("operation_id"), getLong("cursor"),
    )
}
