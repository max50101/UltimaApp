package app.ultima.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import app.ultima.domain.*
import app.ultima.presentation.*
import java.io.File
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class ScreenRedesignTest {
    private val session =
        TrackedSession(
            "session",
            null,
            "Write the project proposal",
            0,
            TimerStatus.STOPPED,
            1,
            5_400_000,
            false,
            false,
        )
    private val reminders =
        listOf(
            Reminder(
                "review",
                "task",
                "Review the project proposal",
                0,
                "2026-11-20 10:00",
                "Europe/Moscow",
                "review",
                ReminderStatus.PENDING,
                1,
                0,
            ),
            Reminder(
                "planning",
                "task",
                "Plan next week's priorities",
                0,
                "2026-11-20 16:30",
                "Europe/Moscow",
                "planning",
                ReminderStatus.FAILED,
                1,
                0,
            ),
        )
    private val focus =
        FocusState(
            policy = FocusPolicy(revision = 1, tasksEnabled = false, zoneId = "Europe/Moscow"),
            day = FocusDay("2026-11-19", 0, "20:00 · Europe/Moscow"),
            capability =
                FocusCapability(
                    true,
                    listOf(
                        FocusApplication(
                            "steam",
                            "Steam launcher (native / Flatpak)",
                            true,
                            "Exact launcher only; games and Snap are not covered.",
                        )
                    ),
                    "Steam launcher available on this device.",
                ),
            loading = false,
        )

    @org.junit.Test(timeout = 30000)
    fun rendersAllUtilityDestinationsWithTheExistingChrome() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            var destination by mutableStateOf(WorkspaceDestination.TIME)
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(
                        destination = destination,
                        loading = false,
                        time = TimeOverview(listOf(session), session.elapsedMillis),
                        history = listOf(SessionRow(session, "Today, 09:30")),
                        reminders = reminders,
                        notifications =
                            NotificationAvailability(true, "Desktop notifications are available."),
                    ),
                    {},
                    {},
                    focus = focus,
                    workspaceActions = { WorkspaceMenu("Personal", true, false, {}, {}, {}) },
                )
            }
            for ((target, tag) in
                listOf(
                    WorkspaceDestination.TIME to "time-history",
                    WorkspaceDestination.REMINDERS to "reminders",
                    WorkspaceDestination.SERVER to "server-screen",
                    WorkspaceDestination.FOCUS to "focus-screen",
                )) {
                runOnIdle { destination = target }
                onNodeWithTag(tag).assertIsDisplayed()
                onNodeWithTag("persistent-timer").assertIsDisplayed()
                File("build/reports/screens-${target.name.lowercase()}.png").apply {
                    parentFile.mkdirs()
                    writeBytes(
                        Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                            .encodeToData()!!
                            .bytes
                    )
                }
            }
        }

    @org.junit.Test(timeout = 30000)
    fun narrowLargeTextFormsKeepPrimaryActionsReachable() =
        runDesktopComposeUiTest(width = 480, height = 1000) {
            var showFocus by mutableStateOf(false)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.4f)) {
                    if (showFocus) FocusScreen(focus, {}) else ServerScreen(ServerState(), {})
                }
            }
            onNodeWithText("Connection link").performScrollTo().performTextInput("fixture")
            onNodeWithText("Connect").performScrollTo().assertIsEnabled()
            runOnIdle { showFocus = true }
            onNodeWithText("Daily release (HH:mm)").performScrollTo().assertIsDisplayed()
            onNodeWithText("Save focus settings").performScrollTo().assertIsDisplayed()
            File("build/reports/screens-focus-narrow.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
        }
}
