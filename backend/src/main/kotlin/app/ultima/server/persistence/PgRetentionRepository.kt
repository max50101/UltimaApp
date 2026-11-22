package app.ultima.server.persistence

import app.ultima.server.rows
import java.sql.Connection
import java.util.UUID

internal class PgRetentionRepository(private val connection: Connection) : RetentionRepository {
    override fun dueAccounts(
        now: Long,
        after: UUID?,
        limit: Int,
        includeFiles: Boolean,
    ): List<UUID> {
        require(limit in 1..100)
        return connection.rows(
            """
            SELECT account_id FROM (
                SELECT account_id FROM inbox_text WHERE body IS NOT NULL AND expires_at<=?
                UNION
                SELECT account_id FROM inbox_file WHERE ? AND purged=FALSE
                    AND (state IN ('CANCELLED','EXPIRED') OR expires_at<=?)
            ) due WHERE (?::uuid IS NULL OR account_id>?::uuid)
            ORDER BY account_id LIMIT ?
            """
                .trimIndent(),
            now,
            includeFiles,
            now,
            after,
            after,
            limit,
        ) {
            it.getObject(1, UUID::class.java)
        }
    }
}
