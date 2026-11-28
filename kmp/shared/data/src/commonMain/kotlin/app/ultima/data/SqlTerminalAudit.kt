package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.TERMINAL_AUDIT_ROWS
import app.ultima.domain.TerminalAudit
import app.ultima.domain.TerminalAuditEntry
import app.ultima.domain.TerminalAuditKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Stored in the workspace's local database only; nothing here reaches the server. */
class SqlTerminalAudit(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) : TerminalAudit {
    private val q = UltimaDatabase(driver).terminalAuditQueries

    override suspend fun record(entry: TerminalAuditEntry) =
        withContext(dispatcher) {
            q.transaction {
                q.add(
                    entry.kind.name.lowercase(),
                    entry.startedAt,
                    entry.endedAt,
                    entry.sessionTitle,
                    entry.deviceId,
                    entry.deviceName,
                    entry.bytes,
                )
                q.trim(TERMINAL_AUDIT_ROWS.toLong())
            }
        }

    override suspend fun recent(): List<TerminalAuditEntry> =
        withContext(dispatcher) {
            q.recent(TERMINAL_AUDIT_ROWS.toLong()).executeAsList().mapNotNull { row ->
                val kind = TerminalAuditKind.entries.find { it.name.lowercase() == row.kind } ?: return@mapNotNull null
                TerminalAuditEntry(
                    kind,
                    row.started_at,
                    row.ended_at,
                    row.session_title,
                    row.device_id,
                    row.device_name,
                    row.bytes,
                )
            }
        }
}
