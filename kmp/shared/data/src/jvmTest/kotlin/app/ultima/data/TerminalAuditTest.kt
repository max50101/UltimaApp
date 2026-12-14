package app.ultima.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.TERMINAL_AUDIT_ROWS
import app.ultima.domain.TerminalAuditEntry
import app.ultima.domain.TerminalAuditKind
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class TerminalAuditTest {
    @Test
    fun remoteStartMigrationKeepsExistingAuditEntries() = runBlocking {
        val path = Files.createTempDirectory("ultima-terminal-audit-").resolve("ultima.db")
        val old = TerminalAuditEntry(TerminalAuditKind.SCREEN_WATCHED, 1, 2, "Pixel", "d2", "Mac")
        val started = TerminalAuditEntry(TerminalAuditKind.STARTED_REMOTELY, 3, 3, "Terminal 1", "d2", "Mac")
        JdbcSqliteDriver("jdbc:sqlite:$path").use { driver ->
            UltimaDatabase.Schema.migrate(driver, 0, 24)
            driver.execute(null, "PRAGMA user_version=24", 0)
            SqlTerminalAudit(driver, Dispatchers.Unconfined).record(old)
        }
        openDesktopDatabase(path).use { driver ->
            val audit = SqlTerminalAudit(driver, Dispatchers.Unconfined)
            audit.record(started)
            assertEquals(listOf(started, old), audit.recent())
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
        }
    }

    @Test
    fun theLogKeepsTheNewestLinesSurvivesReopeningAndNeverEntersTheOutbox() = runBlocking {
        val path = Files.createTempDirectory("ultima-terminal-audit-").resolve("ultima.db")
        val typed = TerminalAuditEntry(TerminalAuditKind.TYPING, 10, 20, "Terminal 1", "d2", "Mac", 42)
        openDesktopDatabase(path).use { driver ->
            val audit = SqlTerminalAudit(driver, Dispatchers.Unconfined)
            assertTrue(audit.recent().isEmpty())
            audit.record(TerminalAuditEntry(TerminalAuditKind.ALLOWED, 5, 5, "Terminal 1"))
            audit.record(typed)
            audit.record(TerminalAuditEntry(TerminalAuditKind.STOPPED, 30, 30, "Terminal 1"))
            assertEquals(
                listOf(TerminalAuditKind.STOPPED, TerminalAuditKind.TYPING, TerminalAuditKind.ALLOWED),
                audit.recent().map { it.kind },
            )
            assertEquals(typed, audit.recent()[1])
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
            // Watching and controlling an emulator are kept in the same log (ADR-039).
            val controlled = TerminalAuditEntry(TerminalAuditKind.SCREEN_CONTROLLED, 40, 50, "Pixel_10_Pro", "d2", "Mac", 7)
            audit.record(TerminalAuditEntry(TerminalAuditKind.SCREEN_WATCHED, 35, 50, "Pixel_10_Pro", "d2", "Mac"))
            audit.record(controlled)
            assertEquals(controlled, audit.recent().first())
            assertEquals(TerminalAuditKind.SCREEN_WATCHED, audit.recent()[1].kind)
        }
        openDesktopDatabase(path).use { driver ->
            val audit = SqlTerminalAudit(driver, Dispatchers.Unconfined)
            assertEquals(typed, audit.recent()[3])
            // Bounded: older lines are deleted as new ones are added.
            repeat(TERMINAL_AUDIT_ROWS + 50) {
                audit.record(TerminalAuditEntry(TerminalAuditKind.ALLOWED, 100L + it, 100L + it, "build"))
            }
            val kept = audit.recent()
            assertEquals(TERMINAL_AUDIT_ROWS, kept.size)
            assertEquals(100L + TERMINAL_AUDIT_ROWS + 49, kept.first().startedAt)
            assertEquals(150L, kept.last().startedAt)
            val stored =
                driver.executeQuery(null, "SELECT COUNT(*) FROM terminal_audit", { c ->
                    app.cash.sqldelight.db.QueryResult.Value(c.next().value.let { c.getLong(0)!! })
                }, 0).value
            assertEquals(TERMINAL_AUDIT_ROWS.toLong(), stored)
        }
    }
}
