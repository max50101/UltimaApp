package app.ultima.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import app.ultima.domain.*
import app.ultima.presentation.*
import java.io.File
import kotlin.test.*
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class WorkspaceHeaderTest {
    @org.junit.Test(timeout = 30000)
    fun idleHeaderGroupsWorkspaceActionsAndOffersTimeNavigation() =
        runDesktopComposeUiTest(width = 1440, height = 900) {
            val events = mutableListOf<ActivityIntent>()
            var opened = 0
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(destination = WorkspaceDestination.SERVER, loading = false),
                    {},
                    events::add,
                    workspaceActions = {
                        WorkspaceMenu("ultima", true, false, { opened++ }, {}, {})
                    },
                )
            }
            onNodeWithText("No active timer").assertIsDisplayed()
            onNodeWithText("Start a task timer from Actions or track a standalone activity.")
                .assertDoesNotExist()
            File("build/reports/workspace-header.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
            onNodeWithText("Track time").performClick()
            assertEquals(listOf<ActivityIntent>(ActivityIntent.Navigate(WorkspaceDestination.TIME)), events)
            onNodeWithContentDescription("Workspace actions for ultima").performClick()
            onNodeWithText("Log out").assertDoesNotExist()
            onNodeWithText("Open workspace").performClick()
            assertEquals(1, opened)
            onNodeWithText("Open workspace").assertDoesNotExist()
        }

    @org.junit.Test(timeout = 30000)
    fun activeHeaderKeepsControlsAccessibleAtNarrowWidthAndLargeText() =
        runDesktopComposeUiTest(width = 480, height = 1000) {
            val running =
                TrackedSession(
                    "timer",
                    null,
                    "Writing the project proposal",
                    0,
                    TimerStatus.RUNNING,
                    1,
                    65000,
                    false,
                    false,
                )
            val events = mutableListOf<ActivityIntent>()
            var loggedOut = false
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.6f)) {
                    MaterialTheme {
                        Surface {
                            PersistentTimer(
                                ActivityState(
                                    time = TimeOverview(listOf(running)),
                                    loading = false,
                                ),
                                events::add,
                            ) {
                                WorkspaceMenu(
                                    "A workspace with a very long name",
                                    true,
                                    true,
                                    {},
                                    {},
                                    { loggedOut = true },
                                )
                            }
                        }
                    }
                }
            }
            onNodeWithText("Pause").assertIsDisplayed().performClick()
            onNodeWithText("Stop").assertIsDisplayed().performClick()
            assertEquals(
                listOf<ActivityIntent>(ActivityIntent.Pause("timer"), ActivityIntent.Stop("timer")),
                events,
            )
            onNodeWithContentDescription("Workspace actions for A workspace with a very long name")
                .assertIsDisplayed()
                .performClick()
            onNodeWithText("Log out")
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            onNodeWithText("Log out").performKeyInput { pressKey(Key.Enter) }
            assertTrue(loggedOut)
            File("build/reports/workspace-header-narrow.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
        }
}
