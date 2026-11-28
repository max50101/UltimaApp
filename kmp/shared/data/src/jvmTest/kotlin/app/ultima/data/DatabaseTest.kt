package app.ultima.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class DatabaseTest {
    @Test
    fun restartPreservesWorkspace() {
        val file = Files.createTempDirectory("ultima-restart").resolve("workspace.db")
        openDesktopDatabase(file).use {
            it.execute(null, "UPDATE workspace SET name = 'Personal' WHERE id = 1", 0)
        }
        openDesktopDatabase(file).use {
            assertEquals(
                "Personal",
                UltimaDatabase(it).workspaceQueries.selectWorkspace().executeAsOne(),
            )
        }
    }

    @Test
    fun migrationPreservesExistingWorkspace() {
        val file = Files.createTempDirectory("ultima-migration").resolve("workspace.db")
        JdbcSqliteDriver("jdbc:sqlite:$file").use {
            it.execute(
                null,
                "CREATE TABLE workspace (id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1), name TEXT NOT NULL)",
                0,
            )
            it.execute(null, "INSERT INTO workspace VALUES (1, 'Existing workspace')", 0)
            it.execute(null, "PRAGMA user_version = 2", 0)
        }
        openDesktopDatabase(file).use {
            assertEquals(
                "Existing workspace",
                UltimaDatabase(it).workspaceQueries.selectWorkspace().executeAsOne(),
            )
        }
    }

    /** One synthetic row per table: 1 for numbers, 'x' for text. Tables that reject it are skipped. */
    private fun fillEveryTable(connection: java.sql.Connection): Map<String, Long> {
        val tables = buildList {
            connection.createStatement().use { statement ->
                statement
                    .executeQuery(
                        "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
                    )
                    .use { while (it.next()) add(it.getString(1)) }
            }
        }
        return tables.associateWith { table ->
            val values = buildList {
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info($table)").use {
                        while (it.next()) {
                            val type = it.getString("type").uppercase()
                            add(
                                when {
                                    "INT" in type -> "1"
                                    "REAL" in type -> "1.0"
                                    "BLOB" in type -> "X'00'"
                                    else -> "'x'"
                                }
                            )
                        }
                    }
                }
            }
            try {
                connection.createStatement().use {
                    it.execute("INSERT INTO $table VALUES (${values.joinToString(",")})")
                }
            } catch (_: java.sql.SQLException) {
                // A singleton row already exists or a CHECK rejects synthetic values.
            }
            count(connection, table)
        }
    }

    private fun count(connection: java.sql.Connection, table: String): Long =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM $table").use {
                it.next()
                it.getLong(1)
            }
        }

    @Test
    fun everyHistoricalVersionUpgradesWithoutLosingRows() {
        // Version 1 is the empty database; the first table appears in version 2.
        for (version in 2L until UltimaDatabase.Schema.version) {
            val file = Files.createTempDirectory("ultima-step-$version").resolve("workspace.db")
            JdbcSqliteDriver("jdbc:sqlite:$file").use {
                UltimaDatabase.Schema.migrate(it, 0, version)
                it.execute(null, "PRAGMA user_version = $version", 0)
            }
            val before =
                java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use(::fillEveryTable)
            assertTrue(before.values.sum() > 0, "version $version has no rows to preserve")
            openDesktopDatabase(file).close()
            java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { current ->
                for ((table, rows) in before) {
                    val kept =
                        try {
                            count(current, table)
                        } catch (_: java.sql.SQLException) {
                            continue // The table was replaced by a later design.
                        }
                    assertTrue(kept >= rows, "version $version lost rows in $table")
                }
            }
        }
    }

    @Test
    fun newerDatabaseIsPreserved() {
        val file = Files.createTempDirectory("ultima-newer").resolve("workspace.db")
        openDesktopDatabase(file).use { it.execute(null, "PRAGMA user_version = 999", 0) }
        assertFailsWith<IllegalStateException> { openDesktopDatabase(file) }
        JdbcSqliteDriver("jdbc:sqlite:$file").use {
            assertEquals(
                "My workspace",
                UltimaDatabase(it).workspaceQueries.selectWorkspace().executeAsOne(),
            )
        }
    }

    @Test
    fun m5MigrationRetainsTasksAndAddsAnEmptyInbox() = runBlocking {
        val directory = Files.createTempDirectory("ultima-inbox-migration-")
        val path = directory.resolve("data.db")
        try {
            val old = JdbcSqliteDriver("jdbc:sqlite:$path")
            val task =
                try {
                    UltimaDatabase.Schema.migrate(old, 0, 12)
                    old.execute(null, "PRAGMA user_version=12", 0)
                    SqlTaskRepository(old, Dispatchers.Unconfined)
                        .create(TaskDraft("Preserve M5 task"))
                        .task
                } finally {
                    old.close()
                }
            val current = openDesktopDatabase(path)
            try {
                assertEquals(
                    task.id,
                    SqlTaskRepository(current, Dispatchers.Unconfined).tasks().single().id,
                )
                assertTrue(
                    UltimaDatabase(current)
                        .inboxQueries
                        .recent(task.ownerId)
                        .executeAsList()
                        .isEmpty()
                )
            } finally {
                current.close()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun fileQueueMigrationPreservesTextAndTasks() = runBlocking {
        val directory = Files.createTempDirectory("ultima-files-migration-")
        val path = directory.resolve("data.db")
        try {
            JdbcSqliteDriver("jdbc:sqlite:$path").use { old ->
                UltimaDatabase.Schema.migrate(old, 0, 13)
                old.execute(null, "PRAGMA user_version=13", 0)
                SqlTaskRepository(old, Dispatchers.Unconfined).create(TaskDraft("Keep task"))
                old.execute(
                    null,
                    "INSERT INTO inbox_local VALUES ('owner','text','recipient','peer','Keep text',1,'RECEIVED',NULL)",
                    0,
                )
            }
            openDesktopDatabase(path).use { current ->
                assertEquals(
                    "Keep task",
                    SqlTaskRepository(current, Dispatchers.Unconfined).tasks().single().draft.title,
                )
                assertEquals(
                    "Keep text",
                    UltimaDatabase(current).inboxQueries.recent("owner").executeAsOne().body,
                )
                assertTrue(
                    UltimaDatabase(current)
                        .fileJobsQueries
                        .allJobs("owner")
                        .executeAsList()
                        .isEmpty()
                )
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun receiptMigrationQueuesOnlyPreviouslySavedFiles() {
        val directory = Files.createTempDirectory("ultima-receipt-migration-")
        val path = directory.resolve("data.db")
        try {
            JdbcSqliteDriver("jdbc:sqlite:$path").use { old ->
                UltimaDatabase.Schema.migrate(old, 0, 14)
                old.execute(null, "PRAGMA user_version=14", 0)
                val q = UltimaDatabase(old).fileJobsQueries
                q.insertJob(
                    "owner",
                    "saved",
                    "nonce1",
                    "INCOMING",
                    "source",
                    "target",
                    "Peer",
                    "saved.bin",
                    3,
                    "hash",
                    "DOWNLOADED",
                    0,
                    1,
                    100,
                )
                q.insertJob(
                    "owner",
                    "partial",
                    "nonce2",
                    "INCOMING",
                    "source",
                    "target",
                    "Peer",
                    "partial.bin",
                    3,
                    "hash",
                    "DOWNLOADING",
                    1,
                    1,
                    100,
                )
                q.insertJob(
                    "owner",
                    "out",
                    "nonce3",
                    "OUTGOING",
                    "source",
                    "target",
                    "Peer",
                    "out.bin",
                    3,
                    "hash",
                    "UPLOADED",
                    0,
                    1,
                    100,
                )
            }
            openDesktopDatabase(path).use { current ->
                val database = UltimaDatabase(current)
                assertEquals(3, database.fileJobsQueries.allJobs("owner").executeAsList().size)
                assertEquals(
                    1L,
                    database.fileReceiptsQueries.receipt("owner", "saved").executeAsOne().pending,
                )
                assertNull(
                    database.fileReceiptsQueries.receipt("owner", "partial").executeAsOneOrNull()
                )
                assertEquals(
                    0L,
                    database.fileReceiptsQueries.receipt("owner", "out").executeAsOne().pending,
                )
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun sharingMigrationPreservesSavedReceiptsAndQueuesPersistedText() {
        val directory = Files.createTempDirectory("ultima-sharing-migration-")
        val path = directory.resolve("data.db")
        try {
            JdbcSqliteDriver("jdbc:sqlite:$path").use { old ->
                UltimaDatabase.Schema.migrate(old, 0, 15)
                old.execute(null, "PRAGMA user_version=15", 0)
                val db = UltimaDatabase(old)
                // Written as version 15 stored them: the table had no file column yet.
                old.execute(
                    null,
                    "INSERT INTO inbox_local VALUES('owner','received','device','Peer','Kept incoming',1,'RECEIVED',NULL)",
                    0,
                )
                old.execute(
                    null,
                    "INSERT INTO inbox_local VALUES('owner','sent','other','Peer','Kept outgoing',2,'SENT',NULL)",
                    0,
                )
                db.fileReceiptsQueries.watch("owner", "saved-file")
                db.fileReceiptsQueries.confirmed(123, "owner", "saved-file")
            }
            openDesktopDatabase(path).use { current ->
                val db = UltimaDatabase(current)
                assertEquals(2, db.inboxQueries.recent("owner").executeAsList().size)
                assertEquals(
                    1L,
                    db.textReceiptsQueries.receipt("owner", "received").executeAsOne().pending,
                )
                assertEquals(
                    0L,
                    db.textReceiptsQueries.receipt("owner", "sent").executeAsOne().pending,
                )
                assertEquals(
                    123L,
                    db.fileReceiptsQueries.receipt("owner", "saved-file").executeAsOne().saved_at,
                )
                assertTrue(db.sharingQueries.cached("owner").executeAsList().isEmpty())
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
