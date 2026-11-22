package app.ultima.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asSkiaBitmap
import app.ultima.domain.*
import app.ultima.presentation.*
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DesktopWorkspaceUiTest {
    private val running = TrackedSession("session", "task", "Focused task", 0, TimerStatus.RUNNING, 1, 65_000, false, false)
    private val task = Task("task", "owner", TaskDraft("Focused task"), 1, 1)

    @org.junit.Test(timeout = 30000) fun timerStaysVisibleAcrossTasksTimeAndReminders() = runDesktopComposeUiTest(width = 1440, height = 900) {
        var state by mutableStateOf(ActivityState(time = TimeOverview(listOf(running), 65_000), history = listOf(SessionRow(running, "17 Nov, 12:00")), loading = false))
        setContent { DesktopWorkspaceScreen(TaskBoardState(tasks = listOf(task), loading = false), state, {}, { event ->
            if (event is ActivityIntent.Navigate) state = state.copy(destination = event.destination)
        }) }
        onNodeWithTag("persistent-timer").assertExists()
        onNode(hasText("0:01:05") and hasAnyAncestor(hasTestTag("persistent-timer"))).assertIsDisplayed()
        onNodeWithTag("navigation-TIME").performClick()
        onNodeWithTag("time-history").assertExists()
        onNode(hasText("0:01:05") and hasAnyAncestor(hasTestTag("persistent-timer"))).assertIsDisplayed()
        File("build/reports/m3-time.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
        onNodeWithTag("navigation-REMINDERS").performClick()
        onNodeWithTag("reminders").assertExists()
        onNode(hasText("0:01:05") and hasAnyAncestor(hasTestTag("persistent-timer"))).assertIsDisplayed()
        onNodeWithTag("navigation-TASKS").performClick()
        onNodeWithTag("task-task").assertExists()
    }
    @org.junit.Test(timeout = 30000) fun taskActionsStartTimersAndOpenReminderEditor() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val events = mutableListOf<ActivityIntent>()
        setContent { DesktopWorkspaceScreen(TaskBoardState(tasks = listOf(task), loading = false), ActivityState(loading = false), {}, events::add) }
        onNodeWithContentDescription("Actions for Focused task").performClick()
        onNodeWithText("Start timer").performClick()
        assertTrue(events.contains(ActivityIntent.Start(task.id, task.draft.title)))
        onNodeWithContentDescription("Actions for Focused task").performClick()
        onNodeWithText("Set reminder").performClick()
        assertTrue(events.contains(ActivityIntent.NewReminder(task)))
    }
    @org.junit.Test(timeout = 30000) fun unavailableRemindersAndEstimatedTimeAreExplicit() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val reminder = Reminder("r", task.id, "Task alert", 0, "2027-01-01 12:00", "UTC", "occurrence", ReminderStatus.PENDING, 1, 0)
        val state = ActivityState(time = TimeOverview(listOf(running.copy(estimated = true, clockChanged = true))), reminders = listOf(reminder),
            destination = WorkspaceDestination.REMINDERS, loading = false, notifications = NotificationAvailability(false, "Enable desktop notifications"))
        setContent { DesktopWorkspaceScreen(TaskBoardState(loading = false), state, {}, {}) }
        onNodeWithText("Saved locally — desktop delivery unavailable").assertIsDisplayed()
        onNodeWithText("Includes estimated time after restart/reboot.").assertIsDisplayed()
        onNodeWithText("Clock continuity changed; review the session.").assertIsDisplayed()
        File("build/reports/m3-reminders.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
    }
    @org.junit.Test(timeout = 30000) fun completionPromptOnlyStopsOnExplicitChoice() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val events = mutableListOf<ActivityIntent>()
        setContent { DesktopWorkspaceScreen(TaskBoardState(loading = false), ActivityState(completionPrompt = running), {}, events::add) }
        assertTrue(events.isEmpty())
        onNodeWithText("Keep tracking").performClick()
        assertTrue(events.contains(ActivityIntent.KeepTimer))
        assertFalse(events.contains(ActivityIntent.StopCompletedTimer))
        onNodeWithText("Stop timer").performClick()
        assertTrue(events.contains(ActivityIntent.StopCompletedTimer))
    }
}