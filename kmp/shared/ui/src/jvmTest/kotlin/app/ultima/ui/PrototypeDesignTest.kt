package app.ultima.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import app.ultima.domain.*
import app.ultima.presentation.*
import java.io.File
import kotlin.test.*
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class PrototypeDesignTest {
    private val tasks =
        listOf(
                "Outline the release scope",
                "Read a chapter",
                "Plan the weekly meals",
                "Design the task board",
                "Prepare the project roadmap",
                "Organize reference notes",
                "Review module boundaries",
                "Check the focus-rule flow",
                "Set the Linux-first direction",
                "Define the core features",
                "Clear the desk",
            )
            .mapIndexed { i, title ->
                Task(
                    "task-$i",
                    "owner",
                    TaskDraft(
                        title,
                        notes = "A little structure for the next step.",
                        area = listOf("Work", "Personal", "Home")[i % 3],
                        status = TaskStatus.entries[(i / 3).coerceAtMost(3)],
                        estimateMinutes = "25",
                    ),
                    i.toLong(),
                    1,
                )
            }

    private fun capture(scope: ComposeUiTest, name: String) {
        File("build/reports/prototype-$name.png").apply {
            parentFile.mkdirs()
            writeBytes(
                Image.makeFromBitmap(scope.onRoot().captureToImage().asSkiaBitmap())
                    .encodeToData()!!
                    .bytes
            )
        }
    }

    @org.junit.Test(timeout = 30000)
    fun prototypeShellUsesLiveTasksAndRoutesOverviewSettingsAndDevices() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            var destination by mutableStateOf(WorkspaceDestination.TASKS)
            val running =
                TrackedSession(
                    "timer",
                    "task-3",
                    "Design the task board",
                    0,
                    TimerStatus.RUNNING,
                    1,
                    2538000,
                    false,
                    false,
                )
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(tasks = tasks, loading = false),
                    ActivityState(
                        time = TimeOverview(listOf(running)),
                        loading = false,
                        destination = destination,
                    ),
                    {},
                    { if (it is ActivityIntent.Navigate) destination = it.destination },
                    workspaceActions = {
                        WorkspaceMenu("Personal workspace", true, false, {}, {}, {})
                    },
                )
            }
            onNodeWithText("My tasks").assertIsDisplayed()
            onNodeWithTag("column-DONE").assertIsDisplayed()
            assertTrue(
                onNodeWithTag("persistent-timer").fetchSemanticsNode().boundsInRoot.top > 700
            )
            onNodeWithText("Reset demo").assertDoesNotExist()
            capture(this, "tasks")
            onNodeWithTag("navigation-TODAY").performClick()
            onNodeWithTag("today-screen").assertIsDisplayed()
            capture(this, "today")
            onNodeWithText("Open board").performScrollTo().performClick()
            onNodeWithText("My tasks").assertIsDisplayed()
            onNodeWithTag("navigation-SETTINGS").performClick()
            onNodeWithTag("settings-screen").assertIsDisplayed()
            capture(this, "settings")
            onNodeWithText("Manage server and devices").performScrollTo().performClick()
            onNodeWithTag("server-screen").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun todayStartsCompletesAndCreatesTasks() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val board = mutableListOf<BoardIntent>()
            val activity = mutableListOf<ActivityIntent>()
            setContent {
                TodayScreen(
                    TaskBoardState(tasks = tasks, loading = false),
                    ActivityState(loading = false, destination = WorkspaceDestination.TODAY),
                    { board += it },
                    { activity += it },
                )
            }
            onNodeWithContentDescription("Track Read a chapter").performClick()
            onNodeWithContentDescription("Complete Read a chapter").performClick()
            onNodeWithText("+  New task").performClick()
            onNodeWithText("Review focus rule").performScrollTo().performClick()
            assertEquals(
                listOf(BoardIntent.Move("task-1", TaskStatus.DONE), BoardIntent.Create()),
                board,
            )
            assertEquals(
                listOf(
                    ActivityIntent.Start("task-1", "Read a chapter"),
                    ActivityIntent.Navigate(WorkspaceDestination.TASKS),
                    ActivityIntent.Navigate(WorkspaceDestination.FOCUS),
                ),
                activity,
            )
        }

    @org.junit.Test(timeout = 30000)
    fun timeShowsTheCurrentTimerWithItsControlsAndTheHistoryTable() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val events = mutableListOf<ActivityIntent>()
            val running =
                TrackedSession("timer", null, "Deep work", 0, TimerStatus.RUNNING, 1, 65_000, false, false)
            val done = running.copy(id = "done", status = TimerStatus.STOPPED, estimated = true)
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(
                        time = TimeOverview(listOf(running), 65_000),
                        history = listOf(SessionRow(done, "17 Nov, 12:00")),
                        loading = false,
                        destination = WorkspaceDestination.TIME,
                    ),
                    {},
                    events::add,
                )
            }
            onNodeWithText("Pause timer").performClick()
            onNodeWithText("Stop timer").performClick()
            assertEquals(
                listOf<ActivityIntent>(ActivityIntent.Pause("timer"), ActivityIntent.Stop("timer")),
                events,
            )
            onNodeWithText("Estimated").performScrollTo().assertIsDisplayed()
            onNodeWithText("17 Nov, 12:00").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun narrowLargeTextRetainsNavigationDockAndSettingsActions() =
        runDesktopComposeUiTest(width = 480, height = 1000) {
            var destination by mutableStateOf(WorkspaceDestination.SETTINGS)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.6f)) {
                    DesktopWorkspaceScreen(
                        TaskBoardState(loading = false),
                        ActivityState(loading = false, destination = destination),
                        {},
                        { if (it is ActivityIntent.Navigate) destination = it.destination },
                    )
                }
            }
            onNodeWithText("Track time").assertIsDisplayed()
            onNodeWithTag("settings-NOTIFICATIONS").performScrollTo().performClick()
            onNodeWithText("Manage reminders").performScrollTo().performClick()
            onNodeWithTag("reminders").assertIsDisplayed()
            onNodeWithTag("persistent-timer").assertIsDisplayed()
            capture(this, "narrow")
        }
}
