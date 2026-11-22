package app.ultima.presentation

import app.ultima.domain.*
import kotlinx.coroutines.*
import kotlin.test.*

class ActivityPresenterTest {
    private class Clock : TimerClock { override suspend fun now() = ClockSnapshot(1000, 1000, "boot") }
    private class Calendar : ReminderCalendar {
        override val defaultZone = "UTC"
        override fun inputAt(epochMillis: Long) = "2027-01-01 12:00"
        override fun display(epochMillis: Long) = "Started"
        override fun resolve(localDateTime: String, zoneId: String) = ResolvedReminderTime(10000, localDateTime, zoneId)
    }
    private class Timers : TimerRepository {
        var overview = TimeOverview()
        var stops = 0
        override suspend fun overview(now: ClockSnapshot, limit: Long) = overview
        override suspend fun start(taskId: String?, activity: String, now: ClockSnapshot) {
            if (overview.running != null) throw TimeFailure("Already running")
            overview = TimeOverview(listOf(TrackedSession("timer", taskId, activity, 1000, TimerStatus.RUNNING, 1, 0, false, false)))
        }
        override suspend fun pause(id: String, expectedRevision: Long, now: ClockSnapshot) { overview = overview.copy(sessions = overview.sessions.map { it.copy(status = TimerStatus.PAUSED) }) }
        override suspend fun resume(id: String, expectedRevision: Long, now: ClockSnapshot) { overview = overview.copy(sessions = overview.sessions.map { it.copy(status = TimerStatus.RUNNING) }) }
        override suspend fun stop(id: String, expectedRevision: Long, now: ClockSnapshot) { stops++; overview = overview.copy(sessions = overview.sessions.map { it.copy(status = TimerStatus.STOPPED) }) }
        override suspend fun checkpoint(now: ClockSnapshot) = Unit
    }
    private class Reminders : ReminderRepository {
        var values = listOf(Reminder("reminder", "task", "Alert", 1000, "2027-01-01 12:00", "UTC", "occurrence", ReminderStatus.PENDING, 1, 0))
        var claims = 0
        var rejectSave = false
        override suspend fun reminders(limit: Long) = values
        override suspend fun schedule(taskId: String, title: String, time: ResolvedReminderTime, nowMillis: Long, targetDeviceId: String?) {
            if (rejectSave) throw ReminderFailure("Could not save reminder")
        }
        override suspend fun cancel(id: String, expectedRevision: Long) = Unit
        override suspend fun retry(id: String, expectedRevision: Long) = Unit
        override suspend fun recoverInterrupted() = Unit
        override suspend fun claimDue(nowMillis: Long): List<Reminder> {
            claims++
            return values.filter { it.status == ReminderStatus.PENDING }
        }
        override suspend fun complete(id: String, expectedRevision: Long, submission: NotificationSubmission) {
            values = values.map { it.copy(status = if (submission.accepted) ReminderStatus.SUBMITTED else ReminderStatus.FAILED) }
        }
    }
    private class Notifications(var available: Boolean = false) : DesktopNotifications {
        var submissions = 0
        override suspend fun availability() = NotificationAvailability(available, if (available) "Ready" else "Enable desktop notifications")
        override suspend fun submit(reminder: Reminder): NotificationSubmission { submissions++; return NotificationSubmission(true, "Submitted") }
    }
    private fun presenter(timers: Timers = Timers(), reminders: Reminders = Reminders(), notifications: Notifications = Notifications()) =
        ActivityPresenter(TrackTime(timers, Clock()), reminders, Clock(), Calendar(), notifications)
    private suspend fun CoroutineScope.initialPoll(presenter: ActivityPresenter) {
        val job = launch(start = CoroutineStart.UNDISPATCHED) { presenter.run() }
        job.cancelAndJoin()
    }

    @Test fun unavailableNotificationsKeepRemindersPendingAndExplainRecovery() = runBlocking {
        val reminders = Reminders()
        val notifications = Notifications(false)
        val presenter = presenter(reminders = reminders, notifications = notifications)
        initialPoll(presenter)
        assertFalse(presenter.state.value.notifications.available)
        assertEquals(ReminderStatus.PENDING, presenter.state.value.reminders.single().status)
        assertEquals(0, reminders.claims)
        assertEquals(0, notifications.submissions)
    }
    @Test fun availableNotificationsSubmitOnlyThroughClaimedDelivery() = runBlocking {
        val reminders = Reminders()
        val notifications = Notifications(true)
        val presenter = presenter(reminders = reminders, notifications = notifications)
        initialPoll(presenter)
        assertEquals(1, notifications.submissions)
        assertEquals(ReminderStatus.SUBMITTED, presenter.state.value.reminders.single().status)
    }
    @Test fun reminderSaveFailurePreservesAllEditorInput() = runBlocking {
        val reminders = Reminders().apply { rejectSave = true }
        val presenter = presenter(reminders = reminders)
        initialPoll(presenter)
        val task = Task("task", "owner", TaskDraft("Task"), 1, 1)
        presenter.handle(ActivityIntent.NewReminder(task))
        val draft = presenter.state.value.reminderEditor!!.copy(title = "Retained title", localDateTime = "2027-01-02 14:00")
        presenter.handle(ActivityIntent.ReminderDraft(draft))
        presenter.handle(ActivityIntent.SaveReminder)
        assertEquals("Retained title", presenter.state.value.reminderEditor?.title)
        assertEquals("2027-01-02 14:00", presenter.state.value.reminderEditor?.localDateTime)
        assertEquals("Could not save reminder", presenter.state.value.error)
    }
    @Test fun completingTaskRequiresExplicitStopAndNavigationKeepsTimer() = runBlocking {
        val timers = Timers()
        val presenter = presenter(timers)
        initialPoll(presenter)
        val task = Task("task", "owner", TaskDraft("Task"), 1, 1)
        presenter.handle(ActivityIntent.Start(task.id, "Task"))
        presenter.taskChanged(task, task.copy(draft = task.draft.copy(status = TaskStatus.DONE)))
        assertNotNull(presenter.state.value.completionPrompt)
        assertEquals(0, timers.stops)
        presenter.handle(ActivityIntent.Navigate(WorkspaceDestination.REMINDERS))
        assertNotNull(presenter.state.value.time.running)
        presenter.handle(ActivityIntent.KeepTimer)
        assertNull(presenter.state.value.completionPrompt)
        assertEquals(0, timers.stops)
        presenter.taskChanged(task, task.copy(draft = task.draft.copy(status = TaskStatus.DONE)))
        presenter.handle(ActivityIntent.StopCompletedTimer)
        assertEquals(1, timers.stops)
        assertNull(presenter.state.value.time.running)
    }
    @Test fun elapsedFormattingDoesNotWrapAfterOneDay() {
        assertEquals("25:01:02", formatElapsed((25 * 3600L + 62) * 1000))
    }

    private class Features(start: Set<String> = emptySet()) : FeatureVisibility {
        val stored = start.toMutableSet()
        override suspend fun hidden() = stored.toSet()
        override suspend fun setHidden(name: String, hidden: Boolean) { if (hidden) stored += name else stored -= name }
        override suspend fun showAll() = stored.clear()
    }

    @Test fun hiddenFeaturesLeaveTheMenuLeadToSettingsAndCanBeRestored() = runBlocking {
        val features = Features(setOf("FOCUS", "TASKS", "UNKNOWN"))
        val presenter = ActivityPresenter(TrackTime(Timers(), Clock()), Reminders(), Clock(), Calendar(), Notifications(), features = features)
        initialPoll(presenter)
        // Only real, hideable destinations count; Tasks and Settings can never be hidden.
        assertEquals(setOf(WorkspaceDestination.FOCUS), presenter.state.value.hidden)
        presenter.handle(ActivityIntent.ShowFeature(WorkspaceDestination.TASKS, false))
        presenter.handle(ActivityIntent.ShowFeature(WorkspaceDestination.SETTINGS, false))
        assertEquals(setOf(WorkspaceDestination.FOCUS), presenter.state.value.hidden)

        presenter.handle(ActivityIntent.Navigate(WorkspaceDestination.FOCUS))
        assertEquals(WorkspaceDestination.SETTINGS, presenter.state.value.destination)

        // Hiding the screen that is open moves to Settings; the timer keeps running.
        presenter.handle(ActivityIntent.Start(null, "Work"))
        presenter.handle(ActivityIntent.Navigate(WorkspaceDestination.TIME))
        presenter.handle(ActivityIntent.ShowFeature(WorkspaceDestination.TIME, false))
        assertEquals(WorkspaceDestination.SETTINGS, presenter.state.value.destination)
        assertNotNull(presenter.state.value.time.running)
        assertEquals(setOf("FOCUS", "TASKS", "UNKNOWN", "TIME"), features.stored)

        presenter.handle(ActivityIntent.ShowFeature(WorkspaceDestination.FOCUS, true))
        presenter.handle(ActivityIntent.Navigate(WorkspaceDestination.FOCUS))
        assertEquals(WorkspaceDestination.FOCUS, presenter.state.value.destination)
        presenter.handle(ActivityIntent.ShowAllFeatures)
        assertTrue(presenter.state.value.hidden.isEmpty())
        assertTrue(features.stored.isEmpty())
    }
}
