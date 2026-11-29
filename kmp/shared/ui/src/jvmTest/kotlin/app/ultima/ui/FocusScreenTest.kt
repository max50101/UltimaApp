package app.ultima.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import app.ultima.domain.*
import app.ultima.presentation.*
import java.io.File
import kotlin.test.*
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class FocusScreenTest {
    @org.junit.Test(timeout = 30000)
    fun unsupportedConfigurationNeverOffersActivation() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy = FocusPolicy(revision = 1, tasksEnabled = false),
                                loading = false,
                            ),
                            {},
                        )
                    }
                }
            }
            onNodeWithText("Activate focus").performScrollTo().assertIsNotEnabled()
            onNodeWithText("Focus is off").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun activationRequiresExplicitCloseConsent() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val events = mutableListOf<FocusIntent>()
            val capability =
                FocusCapability(
                    true,
                    listOf(
                        FocusApplication("steam", "Steam (native launcher)", true, "Native only")
                    ),
                    "Closes Steam",
                )
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy = FocusPolicy(revision = 1, tasksEnabled = false),
                                capability = capability,
                                loading = false,
                            ),
                            events::add,
                        )
                    }
                }
            }
            onNodeWithText("Activate focus").performScrollTo().performClick()
            assertFalse(FocusIntent.Activate in events)
            onNodeWithText("Activate focus and close Steam?").assertIsDisplayed()
            onNodeWithText("Steam is never closed under a running game", substring = true)
                .assertIsDisplayed()
            onNodeWithText("Confirm focus change").performClick()
            assertTrue(FocusIntent.Activate in events)
            File("build/reports/m5-focus.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
        }

    @org.junit.Test(timeout = 30000)
    fun typedWebsiteIsNormalizedAddedToTheRuleAndInvalidInputIsRejected() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val events = mutableListOf<FocusIntent>()
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy = FocusPolicy(revision = 1, tasksEnabled = false),
                                capability = FocusCapability(true, emptyList(), "Ready", true),
                                loading = false,
                            ),
                            events::add,
                        )
                    }
                }
            }
            onNodeWithText("Website to block (example.com)").performScrollTo()
            onNodeWithText("Website to block (example.com)").performTextInput("not a domain")
            onNodeWithText("Add website").performClick()
            onNodeWithText("Enter a domain such as example.com.").assertIsDisplayed()
            onNodeWithText("Website to block (example.com)").performTextClearance()
            onNodeWithText("Website to block (example.com)")
                .performTextInput("https://www.Example.com/watch")
            onNodeWithText("Add website").performClick()
            onNodeWithText("Remove example.com").assertIsDisplayed()
            onNodeWithText("Save focus settings").performScrollTo().performClick()
            assertEquals(
                setOf("steam", "site:example.com"),
                (events.single() as FocusIntent.Save).policy.appIds,
            )
        }

    @org.junit.Test(timeout = 30000)
    fun taskSelectionHasAnAccessibleNameAndSavesTheFixedSet() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val events = mutableListOf<FocusIntent>()
            val task = Task("task", "owner", TaskDraft("Work"), 0, 1)
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(FocusState(tasks = listOf(task), loading = false), events::add)
                    }
                }
            }
            onNodeWithContentDescription("Select Work for focus").performScrollTo().performClick()
            onNodeWithText("Save focus settings").performScrollTo().performClick()
            assertEquals(
                setOf("task"),
                events.filterIsInstance<FocusIntent.Save>().single().policy.taskIds,
            )
        }

    @org.junit.Test(timeout = 30000)
    fun sharedImportRequiresConfirmationAndPreservesTheReviewedVersions() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val events = mutableListOf<FocusIntent>()
            val rule = SharedFocusRule("peer", 4, "Laptop", FocusPolicy(tasksEnabled = false))
            val current =
                mutableStateOf(
                    FocusState(
                        policy = FocusPolicy(revision = 3, tasksEnabled = false),
                        loading = false,
                        sharing = FocusSharingState(linked = true, rules = listOf(rule)),
                    )
                )
            setContent { MaterialTheme { Surface { FocusScreen(current.value, events::add) } } }
            onNodeWithText("Review shared rule").performScrollTo().performClick()
            assertTrue(events.isEmpty())
            runOnIdle {
                current.value = current.value.copy(policy = current.value.policy.copy(revision = 5))
            }
            onNodeWithText("Import disabled rule").performClick()
            assertEquals(FocusIntent.Import("peer", 4, 3), events.single())
        }

    @org.junit.Test(timeout = 30000)
    fun sharedImportIsDisabledWhileLocalFocusIsActive() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val rule = SharedFocusRule("peer", 4, "Laptop", FocusPolicy(tasksEnabled = false))
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy =
                                    FocusPolicy(revision = 3, enabled = true, tasksEnabled = false),
                                loading = false,
                                sharing = FocusSharingState(linked = true, rules = listOf(rule)),
                            ),
                            {},
                        )
                    }
                }
            }
            onNodeWithText("Review shared rule").performScrollTo().assertIsNotEnabled()
        }

    @org.junit.Test(timeout = 30000)
    fun syncedOverrideHistoryIsInformationalAndRetryDoesNotActivateFocus() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val events = mutableListOf<FocusIntent>()
            val history = listOf(FocusAuditEntry("event", "Laptop", 1, "OVERRIDE_TODAY"))
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy = FocusPolicy(tasksEnabled = false),
                                loading = false,
                                sharing = FocusSharingState(linked = true, history = history),
                            ),
                            events::add,
                        )
                    }
                }
            }
            onNodeWithText("Laptop · Focus overridden for the day")
                .performScrollTo()
                .assertIsDisplayed()
            assertTrue(events.isEmpty())
            onNodeWithText("Retry activity uploads").performScrollTo().performClick()
            assertEquals(1, events.size)
            assertTrue(events.single() == FocusIntent.RetryHistory)
            onNodeWithText("Focus is off").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun largeTaskSelectionIsSearchableAndKeepsHiddenAndMissingSelections() =
        runDesktopComposeUiTest(width = 900, height = 900) {
            val events = mutableListOf<FocusIntent>()
            val tasks = (1..2000).map { Task("task-$it", "owner", TaskDraft("Work $it"), 0, 1) }
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy = FocusPolicy(taskIds = setOf("task-1", "deleted-task")),
                                tasks = tasks,
                                loading = false,
                            ),
                            events::add,
                        )
                    }
                }
            }
            onNodeWithText("Search focus tasks").performScrollTo().performTextInput("Work 2000")
            onNodeWithContentDescription("Select Work 2000 for focus").performClick()
            onNodeWithText("Save focus settings").performScrollTo().performClick()
            assertEquals(
                setOf("task-1", "deleted-task", "task-2000"),
                events.filterIsInstance<FocusIntent.Save>().single().policy.taskIds,
            )
            onNodeWithText("Search focus tasks").performScrollTo().performTextClearance()
            onNodeWithText("Show selected tasks only").performClick()
            onNodeWithText("3 selected · 3 shown").assertExists()
            onNodeWithText("Missing/deleted task (deleted-task)").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun selectionSupportsKeyboardAndLargeTextInANarrowWindow() =
        runDesktopComposeUiTest(width = 480, height = 900) {
            val events = mutableListOf<FocusIntent>()
            setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides
                        androidx.compose.ui.unit.Density(1f, 1.8f)
                ) {
                    MaterialTheme {
                        Surface {
                            FocusScreen(
                                FocusState(
                                    tasks = listOf(Task("task", "owner", TaskDraft("Work"), 0, 1)),
                                    loading = false,
                                ),
                                events::add,
                            )
                        }
                    }
                }
            }
            onNodeWithTag("focus-task-list").performScrollTo()
            onNodeWithContentDescription("Select Work for focus")
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            onNodeWithContentDescription("Select Work for focus").performKeyInput {
                pressKey(androidx.compose.ui.input.key.Key.Spacebar)
            }
            onNodeWithContentDescription("Select Work for focus").assertIsOn()
            File("build/reports/m5-focus-large-text.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
            onNodeWithText("Save focus settings").performScrollTo().performClick()
            assertEquals(
                setOf("task"),
                events.filterIsInstance<FocusIntent.Save>().single().policy.taskIds,
            )
        }

    @org.junit.Test(timeout = 30000)
    fun activeSelectionShowsOnlyFixedMembersAndRemovalHasATaskSpecificName() =
        runDesktopComposeUiTest(width = 900, height = 900) {
            val events = mutableListOf<FocusIntent>()
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy =
                                    FocusPolicy(
                                        enabled = true,
                                        revision = 2,
                                        taskIds = setOf("task", "missing"),
                                    ),
                                tasks =
                                    listOf(
                                        Task("task", "owner", TaskDraft("Work"), 0, 1),
                                        Task("other", "owner", TaskDraft("Unrelated"), 0, 1),
                                    ),
                                loading = false,
                            ),
                            events::add,
                        )
                    }
                }
            }
            onNodeWithTag("focus-task-list").performScrollTo()
            onNodeWithContentDescription("Select Work for focus").assertIsNotEnabled()
            onNodeWithText("Unrelated").assertDoesNotExist()
            onNodeWithContentDescription("Remove Work from focus").performClick()
            assertTrue(events.isEmpty())
            onNodeWithText("Confirm focus change").performClick()
            assertEquals(FocusIntent.RemoveTask("task"), events.single())
        }

    @org.junit.Test(timeout = 30000)
    fun blockingFocusShowsKeptClosedAndTheLastCloseTime() =
        runDesktopComposeUiTest(width = 900, height = 900) {
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy = FocusPolicy(enabled = true, tasksEnabled = false),
                                decision = FocusDecision(true, false, false, "Unfinished"),
                                enforcement =
                                    FocusEnforcement(true, 1, "Steam is not running."),
                                lastClosed = "14:05",
                                loading = false,
                            ),
                            {},
                        )
                    }
                }
            }
            onNodeWithText("Selected distractions are blocked").assertIsDisplayed()
            onNodeWithText("Steam is not running.").assertIsDisplayed()
            onNodeWithText("Steam was last closed at 14:05.").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun aDeviceThatBlocksWebsitesOnlyNeverSpeaksOfClosingSteam() =
        runDesktopComposeUiTest(width = 900, height = 900) {
            setContent {
                MaterialTheme {
                    Surface {
                        FocusScreen(
                            FocusState(
                                policy =
                                    FocusPolicy(
                                        enabled = true,
                                        tasksEnabled = false,
                                        appIds = setOf("steam", "twitch"),
                                    ),
                                capability =
                                    FocusCapability(
                                        true,
                                        emptyList(),
                                        "Websites only",
                                        websites = true,
                                        closesApplications = false,
                                    ),
                                decision = FocusDecision(true, false, false, "Unfinished"),
                                enforcement = FocusEnforcement(true, 0, "Websites are blocked."),
                                loading = false,
                            ),
                            {},
                        )
                    }
                }
            }
            onNodeWithText("Selected distractions are blocked").assertIsDisplayed()
            onNodeWithText("This device does not close applications", substring = true)
                .assertExists()
            onAllNodesWithText("Steam", substring = true, ignoreCase = true).assertCountEquals(0)
            onAllNodesWithText("selected apps", substring = true, ignoreCase = true)
                .assertCountEquals(0)
            // Disabling describes what happens here: the website block is removed.
            onNodeWithText("Disable focus").performClick()
            onNodeWithText("Ultima removes the website block", substring = true).assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun summaryFollowsTheConditionsBeingEdited() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            setContent { FocusScreen(FocusState(loading = false), {}) }
            onNodeWithText("Setup required").assertExists()
            onNodeWithText("Unlock when any condition is met").assertExists()
            onNodeWithText("OR").assertExists()
            onNodeWithText("ALL conditions (AND)").performClick()
            onNodeWithText("Unlock when all conditions are met").assertExists()
            onNodeWithText("AND").assertExists()
            onNodeWithContentDescription("Selected tasks are all Done").performClick()
            onNodeWithText("Unlock when this condition is met").assertExists()
            onNodeWithText("Time reaches 20:00").assertExists()
        }
}
