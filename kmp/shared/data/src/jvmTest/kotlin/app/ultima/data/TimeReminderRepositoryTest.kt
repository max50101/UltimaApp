package app.ultima.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class TimeReminderRepositoryTest {
    private fun file() = Files.createTempDirectory("ultima-time").resolve("ultima.db")
    private fun now(wall: Long = 100_000, tick: Long = 10_000, boot: String = "boot") = ClockSnapshot(wall, tick, boot)
    private fun timers(driver: JdbcSqliteDriver) = SqlTimerRepository(driver, Dispatchers.IO)
    private fun reminders(driver: JdbcSqliteDriver) = SqlReminderRepository(driver, Dispatchers.IO)
    private suspend fun task(driver: JdbcSqliteDriver) = SqlTaskRepository(driver, Dispatchers.IO).create(TaskDraft("Task"))
    private val due = ResolvedReminderTime(110_000, "2026-11-17 12:00", "UTC")

    @Test fun pauseResumeStopAccumulateOnlyRunningSegments() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = timers(driver)
            repo.start(null, "Activity", now())
            val first = repo.overview(now(105_000, 15_000)).running!!
            repo.pause(first.id, first.revision, now(105_000, 15_000))
            val paused = repo.overview(now(205_000, 115_000)).current!!
            assertEquals(5000L, paused.elapsedMillis)
            repo.resume(paused.id, paused.revision, now(205_000, 115_000))
            val resumed = repo.overview(now(208_000, 118_000)).running!!
            repo.stop(resumed.id, resumed.revision, now(208_000, 118_000))
            val final = repo.overview(now(999_000, 999_000))
            assertNull(final.running)
            assertEquals(8000L, final.totalMillis)
            assertEquals(TimerStatus.STOPPED, final.sessions.single().status)
            val db = UltimaDatabase(driver)
            val segments = db.timeQueries.sessionSegments(db.localOwner(), first.id).executeAsList()
            assertEquals(listOf(5000L, 3000L), segments.map { it.elapsed_ms })
            assertTrue(segments.all { it.ended_at != null })
        }
    }
    @Test fun sameBootRestartIsExactAndRebootRecoveryIsMarked() = runBlocking {
        val path = file()
        openDesktopDatabase(path).use { timers(it).start(null, "Persisted", now()) }
        openDesktopDatabase(path).use { driver ->
            val repo = timers(driver)
            val exact = repo.overview(now(120_000, 30_000)).running!!
            assertEquals(20_000L, exact.elapsedMillis)
            assertFalse(exact.estimated)
            repo.checkpoint(now(130_000, 200, "new-boot"))
            val recovered = repo.overview(now(132_000, 2200, "new-boot")).running!!
            assertEquals(32_000L, recovered.elapsedMillis)
            assertTrue(recovered.estimated)
            assertEquals(exact.id, recovered.id)
        }
    }
    @Test fun staleCommandsAndSecondRunningTimerAreRejected() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val repo = timers(driver)
            repo.start(null, "First", now())
            val initial = repo.overview(now()).running!!
            assertFailsWith<TimeFailure> { repo.start(null, "Second", now()) }
            repo.checkpoint(now(101_000, 11_000))
            assertFailsWith<TimeFailure> { repo.pause(initial.id, initial.revision, now(102_000, 12_000)) }
            assertEquals(1, repo.overview(now()).sessions.size)
        }
    }
    @Test fun statusChangeNeverStopsTimeImplicitly() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val created = task(driver).task
            val repo = timers(driver)
            repo.start(created.id, created.draft.title, now())
            SqlTaskRepository(driver, Dispatchers.IO).move(created.id, created.revision, TaskStatus.DONE, null)
            assertEquals(created.id, repo.overview(now()).running!!.taskId)
        }
    }
    @Test fun timerOutboxFailureRollsBackSessionAndSegment() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            task(driver)
            driver.execute(null, "CREATE TRIGGER reject_timer BEFORE INSERT ON outbox WHEN NEW.entity_type = 'timer' BEGIN SELECT RAISE(ABORT, 'test'); END", 0)
            assertFails { timers(driver).start(null, "Not committed", now()) }
            assertTrue(timers(driver).overview(now()).sessions.isEmpty())
        }
    }
    @Test fun m2UpgradePreservesTasksIdentityAndPendingPayloads() = runBlocking {
        val path = file()
        JdbcSqliteDriver("jdbc:sqlite:$path").use { driver ->
            val sql = javaClass.getResourceAsStream("/m2-schema.sql")!!.bufferedReader().readText()
            sql.split(';').map(String::trim).filter(String::isNotBlank).forEach { driver.execute(null, it, 0) }
            driver.execute(null, "INSERT INTO local_identity VALUES (1, 'existing-owner')", 0)
            driver.execute(null, "INSERT INTO task VALUES ('existing-task', 'existing-owner', 'Preserved', '', 'TODO', 1, '', NULL, NULL, 1, 0)", 0)
            driver.execute(null, "INSERT INTO task_outbox VALUES ('operation', 'existing-owner', 'existing-task', 0, 'preserved-payload', 'pending')", 0)
            driver.execute(null, "PRAGMA user_version = 4", 0)
        }
        openDesktopDatabase(path).use { driver ->
            val db = UltimaDatabase(driver)
            assertEquals("existing-owner", db.localOwner())
            assertEquals("Preserved", SqlTaskRepository(driver, Dispatchers.IO).tasks().single().draft.title)
            val operation = db.outboxQueries.operations("existing-owner").executeAsOne()
            assertEquals("existing-task", operation.entity_id)
            assertEquals("task", operation.entity_type)
            assertEquals("preserved-payload", operation.payload)
            timers(driver).start(null, "New timer", now())
            assertEquals(2, db.outboxQueries.operations("existing-owner").executeAsList().size)
        }
    }
    @Test fun reminderClaimsOnceAndCancellationPersists() = runBlocking {
        val path = file()
        openDesktopDatabase(path).use { driver ->
            val created = task(driver).task
            val repo = reminders(driver)
            repo.schedule(created.id, "Reminder", due, 100_000)
            assertTrue(repo.claimDue(109_999).isEmpty())
            val claimed = repo.claimDue(110_000).single()
            assertTrue(repo.claimDue(120_000).isEmpty())
            repo.complete(claimed.id, claimed.revision, NotificationSubmission(true, "accepted"))
            assertEquals(ReminderStatus.SUBMITTED, repo.reminders().single().status)
            repo.schedule(created.id, "Cancelled", due, 100_000)
            val pending = repo.reminders().first { it.status == ReminderStatus.PENDING }
            repo.cancel(pending.id, pending.revision)
        }
        openDesktopDatabase(path).use { driver ->
            assertTrue(reminders(driver).claimDue(999_000).isEmpty())
            assertTrue(reminders(driver).reminders().any { it.status == ReminderStatus.CANCELLED })
        }
    }
    @Test fun interruptedDeliveryBecomesUncertainAndNeedsExplicitRetry() = runBlocking {
        val path = file()
        openDesktopDatabase(path).use { driver ->
            val created = task(driver).task
            reminders(driver).schedule(created.id, "May have shown", due, 100_000)
            reminders(driver).claimDue(120_000)
        }
        openDesktopDatabase(path).use { driver ->
            val repo = reminders(driver)
            repo.recoverInterrupted()
            val uncertain = repo.reminders().single()
            assertEquals(ReminderStatus.UNCERTAIN, uncertain.status)
            assertTrue(repo.claimDue(120_000).isEmpty())
            repo.retry(uncertain.id, uncertain.revision)
            val retried = repo.claimDue(120_000).single()
            assertEquals(uncertain.occurrenceId, retried.occurrenceId)
            assertEquals(2L, retried.attempts)
        }
    }
    @Test fun failedDeliveryAndDeletedTaskAreHandledWithoutAutomaticDuplicates() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val created = task(driver)
            val repo = reminders(driver)
            repo.schedule(created.task.id, "Failed", due, 100_000)
            val claimed = repo.claimDue(120_000).single()
            assertFailsWith<ReminderFailure> { repo.cancel(claimed.id, claimed.revision) }
            repo.complete(claimed.id, claimed.revision, NotificationSubmission(false, "denied"))
            assertEquals(ReminderStatus.FAILED, repo.reminders().single().status)
            assertTrue(repo.claimDue(120_000).isEmpty())
            repo.schedule(created.task.id, "Orphan", due, 100_000)
            SqlTaskRepository(driver, Dispatchers.IO).undo(created.undo!!)
            assertTrue(repo.claimDue(120_000).isEmpty())
            assertTrue(repo.reminders().any { it.status == ReminderStatus.CANCELLED })
        }
    }
    @Test fun overdueReminderSurvivesAppShutdownAndIsClaimedOnReopen() = runBlocking {
        val path = file()
        openDesktopDatabase(path).use { driver ->
            reminders(driver).schedule(task(driver).task.id, "Overdue", due, 100_000)
        }
        openDesktopDatabase(path).use { driver ->
            assertEquals("Overdue", reminders(driver).claimDue(9_000_000).single().title)
            assertTrue(reminders(driver).claimDue(9_000_000).isEmpty())
        }
    }
    @Test fun olderHistoryCanBeLoadedWithoutChangingAccountTotal() = runBlocking {
        openDesktopDatabase(file()).use { driver ->
            val db = UltimaDatabase(driver)
            val owner = db.localOwner()
            db.transaction {
                repeat(105) { index ->
                    val id = "session-$index"
                    db.timeQueries.insertSession(id, owner, null, "Activity $index", index.toLong())
                    db.timeQueries.insertSegment("part-$index", owner, id, "device", 0, "boot", 0, 0)
                    db.timeQueries.updateSegment(1000, 1000, "boot", 1000, 1000, 0, 0, owner, "part-$index")
                    db.timeQueries.updateSession("STOPPED", 2, owner, id, 1)
                }
            }
            val first = timers(driver).overview(now(), 100)
            val more = timers(driver).overview(now(), 200)
            assertEquals(100, first.sessions.size)
            assertEquals(105, more.sessions.size)
            assertEquals(105_000L, first.totalMillis)
            assertEquals(first.totalMillis, more.totalMillis)
        }
    }

}
