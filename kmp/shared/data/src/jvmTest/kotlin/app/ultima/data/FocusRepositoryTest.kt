package app.ultima.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class FocusRepositoryTest {
    @Test
    fun m4MigrationPreservesTasksAndPersistsRevisionedFocusSettings() = runBlocking {
        val directory = Files.createTempDirectory("ultima-focus-storage-")
        val path = directory.resolve("data.db")
        try {
            val previous = JdbcSqliteDriver("jdbc:sqlite:$path")
            val taskId =
                try {
                    UltimaDatabase.Schema.migrate(previous, 0, 9)
                    previous.execute(null, "PRAGMA user_version=9", 0)
                    SqlTaskRepository(previous, Dispatchers.Unconfined)
                        .create(TaskDraft("Retained M4 task"))
                        .task
                        .id
                } finally {
                    previous.close()
                }
            val current = openDesktopDatabase(path)
            try {
                val tasks = SqlTaskRepository(current, Dispatchers.Unconfined).tasks()
                assertEquals(taskId, tasks.single().id)
                val repository = SqlFocusRepository(current, Dispatchers.Unconfined)
                assertNull(repository.load())
                val saved =
                    repository.save(
                        FocusPolicy(taskIds = setOf(taskId), zoneId = "Europe/Moscow"),
                        0,
                        "SETTINGS_SAVED",
                        1000,
                    )
                assertEquals(1, saved.revision)
                assertFailsWith<FocusFailure> { repository.save(saved, 0, "STALE", 1001) }
                assertEquals(saved, repository.load())
            } finally {
                current.close()
            }
            val reopened = openDesktopDatabase(path)
            try {
                val policy =
                    requireNotNull(SqlFocusRepository(reopened, Dispatchers.Unconfined).load())
                assertEquals(setOf(taskId), policy.taskIds)
                assertEquals("Europe/Moscow", policy.zoneId)
                assertFalse(policy.enabled)
            } finally {
                reopened.close()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun existingM5PolicySurvivesSharingMigrationWithoutPublishingOrEnablingAnything() =
        runBlocking {
            val directory = Files.createTempDirectory("ultima-focus-sharing-migration-")
            val path = directory.resolve("data.db")
            try {
                val old = JdbcSqliteDriver("jdbc:sqlite:$path")
                val policy =
                    try {
                        UltimaDatabase.Schema.migrate(old, 0, 10)
                        old.execute(null, "PRAGMA user_version=10", 0)
                        SqlFocusRepository(old, Dispatchers.Unconfined)
                            .save(
                                FocusPolicy(
                                    enabled = true,
                                    tasksEnabled = false,
                                    overrideDay = "2030-01-01",
                                ),
                                0,
                                "ACTIVATED",
                                0,
                            )
                    } finally {
                        old.close()
                    }
                val current = openDesktopDatabase(path)
                try {
                    assertEquals(policy, SqlFocusRepository(current, Dispatchers.Unconfined).load())
                    val shared = SqlFocusSharing(current, Dispatchers.Unconfined).status()
                    assertFalse(shared.linked)
                    assertFalse(shared.pending)
                    assertTrue(shared.rules.isEmpty())
                } finally {
                    current.close()
                }
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun auditMigrationRetainsExistingSharingPolicyAndLocalEvents() = runBlocking {
        val directory = Files.createTempDirectory("ultima-focus-audit-migration-")
        val path = directory.resolve("data.db")
        try {
            val old = JdbcSqliteDriver("jdbc:sqlite:$path")
            val policy =
                try {
                    UltimaDatabase.Schema.migrate(old, 0, 11)
                    old.execute(null, "PRAGMA user_version=11", 0)
                    SqlFocusRepository(old, Dispatchers.Unconfined)
                        .save(FocusPolicy(tasksEnabled = false, enabled = true), 0, "ACTIVATED", 5)
                } finally {
                    old.close()
                }
            val current = openDesktopDatabase(path)
            try {
                assertEquals(policy, SqlFocusRepository(current, Dispatchers.Unconfined).load())
                val events =
                    UltimaDatabase(current).focusAuditQueries.missing("owner").executeAsList()
                assertEquals("ACTIVATED", events.single().action)
                assertEquals(5L, events.single().happened_at)
            } finally {
                current.close()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
