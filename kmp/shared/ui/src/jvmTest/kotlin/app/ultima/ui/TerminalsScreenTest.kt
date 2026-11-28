package app.ultima.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import app.ultima.domain.*
import app.ultima.presentation.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TerminalsScreenTest {
    private fun sessions(count: Int) =
        List(count) { TerminalSession("t${it + 1}", "Terminal ${it + 1}", 80, 24, it != 1) }

    @org.junit.Test(timeout = 30000)
    fun navigationOpensTerminalsAndOnlyTheSelectedSessionIsShown() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            var activity by mutableStateOf(ActivityState(loading = false))
            var state by mutableStateOf(TerminalsState(sessions(2), "t1"))
            val events = mutableListOf<TerminalsIntent>()
            var menu = false
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    activity,
                    {},
                    { if (it is ActivityIntent.Navigate) activity = activity.copy(destination = it.destination) },
                    terminals = state,
                    onTerminals = {
                        events += it
                        if (it is TerminalsIntent.Select) state = state.copy(selected = it.id)
                    },
                    terminalSurface = { session, _ -> Text("surface ${session.id}") },
                    workspaceActions = {
                        WorkspaceMenu("Personal", true, false, {}, {}, {}) { menu = it }
                    },
                )
            }
            onNodeWithTag("navigation-TERMINALS").performClick()
            onNodeWithTag("terminals-screen").assertExists()
            onNodeWithText("surface t1").assertExists()
            onNodeWithText("Private").assertExists()
            java.io.File("build/reports/screens-terminals.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    org.jetbrains.skia.Image.makeFromBitmap(
                            onRoot().captureToImage().asSkiaBitmap()
                        )
                        .encodeToData()!!
                        .bytes
                )
            }

            onNodeWithText("Terminal 2 (ended)").performClick()
            onNodeWithText("surface t2").assertExists()
            onNodeWithText("surface t1").assertDoesNotExist()
            onNodeWithText("The shell has ended.").assertExists()
            onNodeWithText("Ended").assertExists()
            onNodeWithContentDescription("Close Terminal 2").performClick()
            onNodeWithText("New terminal").performClick()
            assertEquals(
                listOf(TerminalsIntent.Select("t2"), TerminalsIntent.Close("t2"), TerminalsIntent.New),
                events,
            )

            // The application hides the native widget while the workspace menu is open.
            onNodeWithContentDescription("Workspace actions for Personal").performClick()
            waitForIdle()
            assertTrue(menu)
        }

    @org.junit.Test(timeout = 30000)
    fun fullAndEmptyStatesExplainThemselvesAtLargeText() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            var state by mutableStateOf(TerminalsState(sessions(TERMINAL_SESSION_LIMIT), "t1"))
            setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides
                        androidx.compose.ui.unit.Density(1f, 1.8f)
                ) {
                    TerminalsScreen(state, {}, { session, _ -> Text("surface ${session.id}") })
                }
            }
            onNodeWithText("New terminal").assertIsNotEnabled()
            onNodeWithText("$TERMINAL_SESSION_LIMIT of $TERMINAL_SESSION_LIMIT terminals are open.")
                .assertIsDisplayed()
            onNodeWithText("surface t1").assertIsDisplayed()
            onNodeWithContentDescription("Close Terminal 1").assertIsDisplayed()

            state = TerminalsState(error = "The terminal could not be started or closed. Try again.")
            onNodeWithText("No terminal is open. Start one with New terminal.").assertIsDisplayed()
            onNodeWithText("The terminal could not be started or closed. Try again.").assertIsDisplayed()
            onNodeWithText("New terminal").assertIsEnabled()
        }

    @org.junit.Test(timeout = 30000)
    fun shareControlSaysWhoCanWatchAndTheConnectionLineOffersReconnect() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val laptop = PairedDevice("laptop", "Laptop", false)
            var state by mutableStateOf(TerminalsState(sessions(1), "t1"))
            val events = mutableListOf<TerminalsIntent>()
            setContent { TerminalsScreen(state, { events += it }, { _, _ -> }) }
            val toggle = onNodeWithContentDescription("Show Terminal 1 on my devices")
            // Usable even without a server: the presenter then explains why sharing failed.
            // A private terminal has nothing to say, so no status line takes space.
            toggle.assertIsEnabled().assertIsOff()
            onNodeWithText("server", substring = true).assertDoesNotExist()
            onNodeWithText("Reconnect").assertDoesNotExist()
            toggle.performClick()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.Share("t1", true)), events)

            val shared = mapOf("t1" to TerminalShare(listOf("laptop"), 1))
            state = state.copy(sharing = TerminalSharingStatus(true, RelayState.ONLINE, shared, listOf(laptop)))
            toggle.assertIsOn()
            onNodeWithText("Terminal 1 · shared").assertExists()
            onNodeWithText("View-only for Laptop · 1 watching", substring = true).assertExists()
            onNodeWithText("Reconnect").assertDoesNotExist()

            // The connection state is shown, with a way to hurry it; the share can still be ended.
            state = state.copy(sharing = TerminalSharingStatus(true, RelayState.OFFLINE, shared, listOf(laptop)))
            onNodeWithText("Not connected to the server. Trying again by itself.").assertExists()
            onNodeWithText("Reconnect").performClick()
            assertEquals(TerminalsIntent.Reconnect, events.last())
            toggle.assertIsEnabled().performClick()
            assertEquals(TerminalsIntent.Share("t1", false), events.last())

            state = state.copy(sharing = TerminalSharingStatus(true, RelayState.CONNECTING, shared, listOf(laptop)))
            onNodeWithText("Connecting to the server…").assertExists()
            state =
                state.copy(
                    sharing =
                        TerminalSharingStatus(
                            true,
                            RelayState.UNSUPPORTED,
                            shared,
                            listOf(laptop),
                            "This server does not support terminal sharing. Update it.",
                        )
                )
            onNodeWithText("This server does not support terminal sharing. Update it.").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun aSharedRemoteTerminalIsListedAndShownViewOnlyWithoutLocalControls() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val remote = RemoteTerminal("laptop", "Laptop", "r1", "Terminal 3", 120, 40)
            var state by
                mutableStateOf(
                    TerminalsState(
                        sessions(1),
                        "t1",
                        sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(remote)),
                    )
                )
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                TerminalsScreen(
                    state,
                    { events += it },
                    { session, _ -> Text("local ${session.id}") },
                    { shown, _ -> Text("remote ${shown.id}") },
                )
            }
            onNodeWithText("local t1").assertExists()
            onNodeWithText("Laptop: Terminal 3").performClick()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.View("laptop", "r1")), events)

            state = state.copy(viewing = remote)
            onNodeWithText("remote r1").assertExists()
            onNodeWithText("local t1").assertDoesNotExist()
            onNodeWithText("View only · Terminal 3 on Laptop, 120×40 there. You cannot type here.")
                .assertExists()
            onNodeWithContentDescription("Close Terminal 1").assertDoesNotExist()
            onNodeWithContentDescription("Show Terminal 1 on my devices").assertDoesNotExist()

            // A lost connection keeps the watched terminal on screen under the connection line.
            state =
                state.copy(sharing = TerminalSharingStatus(true, RelayState.OFFLINE, remote = listOf(remote)))
            onNodeWithText("remote r1").assertExists()
            onNodeWithText("The terminal below shows the last content received.", substring = true)
                .assertExists()
            onNodeWithText("Reconnect").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun aTabIsRenamedByClickingItTwiceAndALongShellTitleIsShortened() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val long = "me@workstation: ~/projects/ultima/kmp/shared"
            val state =
                TerminalsState(
                    listOf(
                        TerminalSession("t1", "Terminal 1", 80, 24, true),
                        TerminalSession("t2", long, 80, 24, true),
                    ),
                    "t1",
                )
            val events = mutableListOf<TerminalsIntent>()
            setContent { TerminalsScreen(state, { events += it }, { _, _ -> }) }
            onNodeWithText(long.take(29) + "…").assertExists()
            onNodeWithText(long).assertDoesNotExist()

            onNodeWithText("Terminal 1").performClick()
            onNodeWithText("Terminal 1").performClick()
            val field = onNodeWithContentDescription("Terminal name")
            field.assertExists()
            field.performTextReplacement("build")
            field.performImeAction()
            assertEquals(TerminalsIntent.Rename("t1", "build"), events.last())
            onNodeWithContentDescription("Terminal name").assertDoesNotExist()
            onNodeWithText("Terminal 1").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun typingIsAllowedOnlyOnASharedTerminalAndBothSidesSaySo() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val laptop = PairedDevice("laptop", "Laptop", false)
            var state by mutableStateOf(TerminalsState(sessions(1), "t1"))
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                TerminalsScreen(state, { events += it }, { _, _ -> }, { shown, _ -> Text("remote ${shown.id}") })
            }
            // Private: no typing control at all.
            onNodeWithTag("terminal-allow-typing").assertDoesNotExist()

            fun shared(share: TerminalShare) =
                state.copy(sharing = TerminalSharingStatus(true, RelayState.ONLINE, mapOf("t1" to share), listOf(laptop), typingAvailable = true))
            state = shared(TerminalShare(listOf("laptop"), 1))
            val allow = onNodeWithContentDescription("Allow typing into Terminal 1 from my devices")
            allow.assertIsOff().performClick()
            assertEquals(TerminalsIntent.AllowTyping("t1", true), events.last())

            state = shared(TerminalShare(listOf("laptop"), 1, typing = true))
            allow.assertIsOn()
            onNodeWithText("Typing allowed").assertExists()
            onNodeWithText("Typing allowed for Laptop · 1 watching", substring = true).assertExists()
            onNodeWithText("could type too", substring = true).assertExists()
            state = shared(TerminalShare(listOf("laptop"), 1, typing = true, typingNow = setOf("laptop")))
            onNodeWithText("Typing allowed for Laptop · Laptop typed just now · 1 watching", substring = true).assertExists()
            allow.performClick()
            assertEquals(TerminalsIntent.AllowTyping("t1", false), events.last())

            // The viewer's side: the tab says whether typing goes through.
            val remote = RemoteTerminal("desktop", "Desktop", "r1", "build", 100, 30, input = true)
            state = TerminalsState(sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(remote)), viewing = remote)
            onNodeWithText("You can type").assertExists()
            onNodeWithText("You can type · build on Desktop, 100×30 there. What you type runs on Desktop.").assertExists()
            state = state.copy(sharing = state.sharing.copy(typingNotice = "That paste is over 256 KB, so none of it was typed."))
            onNodeWithText("What you type runs on Desktop. That paste is over 256 KB, so none of it was typed.", substring = true).assertExists()
            val viewOnly = remote.copy(input = false)
            state = TerminalsState(sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(viewOnly)), viewing = viewOnly)
            onNodeWithText("View only").assertExists()
            onNodeWithText("You cannot type here.", substring = true).assertExists()
        }
}
