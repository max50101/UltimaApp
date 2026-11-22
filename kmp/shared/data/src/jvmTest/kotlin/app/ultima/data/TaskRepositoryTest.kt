package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class TaskRepositoryTest {
    private fun file() = Files.createTempDirectory("ultima-tasks").resolve("tasks.db")

    @Test fun taskDetailsAndIdentitySurviveRestart() = runBlocking {
        val file = file()
        val saved = openDesktopDatabase(file).use { driver ->
            SqlTaskRepository(driver, Dispatchers.IO).create(TaskDraft("Plan release", "Keep notes", TaskStatus.REVIEW, "Work", "2028-02-29", "45")).task
        }
        openDesktopDatabase(file).use { driver ->
            assertEquals(listOf(saved), SqlTaskRepository(driver, Dispatchers.IO).tasks())
        }
    }

    @Test fun moveAndReorderPersistAndUndoIsANewRevision() = runBlocking {
        val file = file()
        lateinit var expected: List<Task>
        openDesktopDatabase(file).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val first = repo.create(TaskDraft("First")).task
            val second = repo.create(TaskDraft("Second")).task
            val move = repo.move(second.id, second.revision, TaskStatus.TODO, first.id)
            assertEquals(listOf("Second", "First"), repo.tasks().map { it.draft.title })
            val undo = repo.undo(move.undo!!)
            assertTrue(undo.task.revision > move.task.revision)
            assertEquals(listOf("First", "Second"), repo.tasks().map { it.draft.title })
            val cross = repo.move(undo.task.id, undo.task.revision, TaskStatus.DONE, null)
            assertTrue(cross.task.completed)
            expected = repo.tasks()
        }
        openDesktopDatabase(file).use { assertEquals(expected, SqlTaskRepository(it, Dispatchers.IO).tasks()) }
    }

    @Test fun visibleAnchorRetainsHiddenTasksAndNullMeansFullColumnEnd() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val first = repo.create(TaskDraft("Visible first", area = "Work")).task
            val hidden = repo.create(TaskDraft("Hidden", area = "Home")).task
            val last = repo.create(TaskDraft("Visible last", area = "Work")).task
            val moving = repo.create(TaskDraft("Moving", status = TaskStatus.IN_PROGRESS)).task
            val placed = repo.move(moving.id, moving.revision, TaskStatus.TODO, last.id)
            assertEquals(listOf(first.id, hidden.id, moving.id, last.id), repo.tasks().filter { it.draft.status == TaskStatus.TODO }.map { it.id })
            repo.move(placed.task.id, placed.task.revision, TaskStatus.TODO, null)
            assertEquals(listOf(first.id, hidden.id, last.id, moving.id), repo.tasks().map { it.id })
        }
    }

    @Test fun staleRevisionAndMovedAnchorPreserveLocalDataAndOutbox() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val original = repo.create(TaskDraft("Original")).task
            val anchor = repo.create(TaskDraft("Anchor")).task
            repo.edit(original.id, original.revision, original.draft.copy(title = "New title"))
            val before = repo.tasks()
            val queries = UltimaDatabase(driver).tasksQueries
            val owner = queries.identity().executeAsOne()
            val pending = queries.pendingOperations(owner).executeAsList()
            assertFailsWith<TaskFailure.Conflict> { repo.move(original.id, original.revision, TaskStatus.DONE, null) }
            assertEquals(before, repo.tasks())
            assertEquals(pending, queries.pendingOperations(owner).executeAsList())
            repo.move(anchor.id, anchor.revision, TaskStatus.REVIEW, null)
            val current = repo.tasks().first { it.id == original.id }
            assertFailsWith<TaskFailure.Conflict> { repo.move(current.id, current.revision, TaskStatus.TODO, anchor.id) }
            assertEquals(TaskStatus.TODO, repo.tasks().first { it.id == original.id }.draft.status)
        }
    }

    @Test fun outboxFailureRollsBackEntireTaskMutation() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val saved = repo.create(TaskDraft("Before")).task
            driver.execute(null, "CREATE TRIGGER reject_operation BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT, 'test failure'); END", 0)
            assertFails { repo.edit(saved.id, saved.revision, saved.draft.copy(title = "After")) }
            assertEquals(listOf(saved), repo.tasks())
        }
    }

    @Test fun createUndoKeepsTombstoneAndQueuesCompensatingOperation() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val created = repo.create(TaskDraft("Temporary")).task
            val result = repo.undo(UndoTask(created.id, created.revision, null, null))
            assertTrue(result.task.deleted)
            assertEquals(2L, result.task.revision)
            assertTrue(repo.tasks().isEmpty())
            val queries = UltimaDatabase(driver).tasksQueries
            assertEquals(2, queries.pendingOperations(created.ownerId).executeAsList().size)
            assertEquals(1L, queries.findTask(created.ownerId, created.id).executeAsOne().deleted)
        }
    }

    @Test fun rebalancedRowsKeepLocalRevisionsButOnlyUserIntentIsQueued() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val first = repo.create(TaskDraft("First")).task
            val second = repo.create(TaskDraft("Second")).task
            repo.move(second.id, second.revision, TaskStatus.TODO, first.id)
            val tasks = repo.tasks()
            assertEquals(listOf(1L, 2L), tasks.map { it.order })
            assertTrue(tasks.all { it.revision == 2L })
            assertEquals(3, UltimaDatabase(driver).tasksQueries.pendingOperations(first.ownerId).executeAsList().size)
        }
    }

    @Test fun editingDetailsAndCompletionUseTheSameTaskRecord() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val original = repo.create(TaskDraft("Draft")).task
            val edited = repo.edit(original.id, original.revision, original.draft.copy(title = "Ready", notes = "Notes", status = TaskStatus.DONE)).task
            assertTrue(edited.completed)
            assertEquals(original.id, edited.id)
            assertEquals("Notes", edited.draft.notes)
            assertEquals(1, repo.tasks().size)
        }
    }

    @Test fun invalidInputWritesNothing() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            assertFailsWith<TaskFailure.Invalid> { repo.create(TaskDraft(" ")) }
            assertTrue(repo.tasks().isEmpty())
        }
    }

    @Test fun m1SchemaUpgradePreservesWorkspace() = runBlocking {
        val file = file()
        app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:$file").use { driver ->
            driver.execute(null, "CREATE TABLE workspace (id INTEGER NOT NULL PRIMARY KEY, name TEXT NOT NULL, created_locally INTEGER NOT NULL DEFAULT 1)", 0)
            driver.execute(null, "INSERT INTO workspace VALUES (1, 'Existing M1', 1)", 0)
            driver.execute(null, "PRAGMA user_version = 3", 0)
        }
        openDesktopDatabase(file).use { driver ->
            assertEquals("Existing M1", UltimaDatabase(driver).workspaceQueries.selectWorkspace().executeAsOne())
            assertTrue(SqlTaskRepository(driver, Dispatchers.IO).tasks().isEmpty())
        }
    }

    @Test fun representativeLargeBoardLoadsAndMovesWithoutLosingCards() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val queries = UltimaDatabase(driver).tasksQueries
            queries.insertIdentity("test-owner")
            UltimaDatabase(driver).transaction {
                repeat(1500) { i -> queries.insertTask("task-$i", "test-owner", "Task $i", "", "TODO", i.toLong() + 1, "Work", null, null, 1, 0) }
            }
            val repo = SqlTaskRepository(driver, Dispatchers.IO)
            val tasks = repo.tasks()
            assertEquals(1500, tasks.size)
            val last = tasks.last()
            repo.move(last.id, last.revision, TaskStatus.TODO, tasks.first().id)
            val moved = repo.tasks()
            assertEquals(1500, moved.map { it.id }.distinct().size)
            assertEquals(last.id, moved.first().id)
        }
    }
}
