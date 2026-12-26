package app.ultima.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import app.ultima.domain.LoginStartupState
import app.ultima.presentation.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SettingsScreenTest {
    @org.junit.Test(timeout = 30000)
    fun privacyShowsConnectionsAndRequiresConfirmationForDisconnect() =
        runDesktopComposeUiTest(width = 1440, height = 1100) {
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false),
                    ActivityState(loading = false, destination = WorkspaceDestination.SETTINGS), {}, {},
                    terminals = TerminalsState(activeConnections = listOf("Mac · Terminal 1"),
                        connectionHistory = listOf("Mac · Connected")), onTerminals = { events += it })
            }
            onNodeWithTag("settings-PRIVACY").performClick()
            onNodeWithText("Mac · Terminal 1").assertIsDisplayed()
            onNodeWithText("Connection history").performClick()
            onNodeWithText("Mac · Connected").assertExists()
            onNodeWithText("Disconnect all").performClick()
            onNodeWithText("Cancel").performClick()
            assertTrue(events.isEmpty())
            onNodeWithText("Disconnect all").performClick()
            onNodeWithText("Disconnect and turn off sharing").performClick()
            assertEquals(TerminalsIntent.DisconnectAll, events.single())
        }

    @org.junit.Test(timeout = 30000)
    fun privacyUsesLivePermissionsAndRespectsHiddenTerminals() =
        runDesktopComposeUiTest(width = 1440, height = 1100) {
            var activity by mutableStateOf(ActivityState(loading = false, destination = WorkspaceDestination.SETTINGS))
            var terminals by mutableStateOf(
                TerminalsState(pane = EmulatorPaneState(offered = true, sharing = true))
            )
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false), activity, {}, {},
                    terminals = terminals, onTerminals = { events += it },
                )
            }
            onNodeWithTag("settings-PRIVACY").performClick()
            onNodeWithTag("terminals-type-new").assertIsNotEnabled()
            onNodeWithTag("terminals-start-new").assertIsNotEnabled()
            onNodeWithTag("terminals-share-new").performScrollTo().assertIsOff().performClick()
            assertEquals(TerminalsIntent.ShareNew(true), events.single())
            terminals = terminals.copy(preferences = terminals.preferences.copy(shareNew = true, typeNew = true))
            onNodeWithTag("terminals-type-new").assertIsOn()
            onNodeWithTag("terminals-start-new").performScrollTo().assertIsEnabled().performClick()
            assertEquals(TerminalsIntent.StartNew(true), events.last())
            onNodeWithTag("emulator-control").assertIsNotEnabled()
            onNodeWithTag("emulator-offer").performScrollTo().performClick()
            assertEquals(TerminalsIntent.OfferScreens(true), events.last())
            terminals = terminals.copy(pane = terminals.pane.copy(offer = true))
            onNodeWithTag("emulator-control").performScrollTo().performClick()
            assertEquals(TerminalsIntent.ControlScreens(true), events.last())
            onNodeWithTag("settings-FEATURES").performScrollTo().performClick()
            onNodeWithTag("terminals-share-new").assertIsOn()
            onNodeWithTag("emulator-offer").assertIsOn()
            activity = activity.copy(hidden = setOf(WorkspaceDestination.TERMINALS))
            onNodeWithTag("settings-PRIVACY").performScrollTo().performClick()
            onNodeWithTag("terminals-share-new").assertDoesNotExist()
            onNodeWithTag("emulator-offer").assertDoesNotExist()
            onNodeWithText("Show Terminals in Features", substring = true).assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun featureSwitchesRemoveDestinationsFromTheMenuAndShowAllRestoresThem() =
        runDesktopComposeUiTest(width = 1440, height = 1100) {
            var activity by
                mutableStateOf(ActivityState(loading = false, destination = WorkspaceDestination.SETTINGS))
            val events = mutableListOf<ActivityIntent>()
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    activity,
                    {},
                    {
                        events += it
                        activity =
                            when (it) {
                                is ActivityIntent.ShowFeature ->
                                    activity.copy(
                                        hidden =
                                            if (it.visible) activity.hidden - it.destination
                                            else activity.hidden + it.destination
                                    )
                                ActivityIntent.ShowAllFeatures -> activity.copy(hidden = emptySet())
                                else -> activity
                            }
                    },
                )
            }
            onNodeWithTag("settings-FEATURES").performClick()
            onNodeWithText("Always on").assertExists()
            onNodeWithText("Show all").assertIsNotEnabled()
            // Tasks and Settings have no switch at all.
            onNodeWithTag("feature-TASKS").assertDoesNotExist()
            onNodeWithTag("feature-SETTINGS").assertDoesNotExist()

            onNodeWithTag("navigation-FOCUS").assertExists()
            onNodeWithTag("feature-FOCUS").performScrollTo().assertIsOn().performClick()
            onNodeWithTag("feature-TERMINALS").performScrollTo().performClick()
            assertEquals(
                listOf<ActivityIntent>(
                    ActivityIntent.ShowFeature(WorkspaceDestination.FOCUS, false),
                    ActivityIntent.ShowFeature(WorkspaceDestination.TERMINALS, false),
                ),
                events,
            )
            onNodeWithTag("navigation-FOCUS").assertDoesNotExist()
            onNodeWithTag("navigation-TERMINALS").assertDoesNotExist()
            onNodeWithTag("navigation-TASKS").assertExists()
            onNodeWithTag("navigation-SETTINGS").assertExists()
            onNodeWithTag("feature-FOCUS").assertIsOff()

            onNodeWithText("Show all").performScrollTo().assertIsEnabled().performClick()
            onNodeWithTag("navigation-FOCUS").assertExists()
            onNodeWithTag("navigation-TERMINALS").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun sectionsAreSearchableAndOpenAtLoginReflectsTheRealCapability() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            var activity by
                mutableStateOf(
                    ActivityState(
                        loading = false,
                        destination = WorkspaceDestination.SETTINGS,
                        startup = LoginStartupState(true, false, "Starts Ultima when you log in."),
                    )
                )
            val events = mutableListOf<ActivityIntent>()
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false), activity, {}, { events += it })
            }
            onNodeWithContentDescription("Open Ultima at login").assertIsOff().performClick()
            assertEquals(listOf<ActivityIntent>(ActivityIntent.OpenAtLogin(true)), events)
            activity = activity.copy(startup = LoginStartupState(false, false, "Available in the installed app."))
            onNodeWithContentDescription("Open Ultima at login").assertIsNotEnabled()
            onNodeWithText("Available in the installed app.").assertExists()

            // Searching for a feature name finds the Features section.
            onNodeWithText("Search settings").performTextInput("termin")
            onNodeWithTag("settings-FEATURES").assertExists()
            onNodeWithTag("settings-PRIVACY").assertDoesNotExist()
            onNodeWithText("Search settings").performTextInput("zzz")
            onNodeWithText("No matching settings.").assertExists()
            onNodeWithText("Search settings").performTextClearance()
            onNodeWithTag("settings-PRIVACY").performClick()
            onNodeWithText("View only").assertDoesNotExist()
            onNodeWithTag("terminals-share-new").assertIsOff()
            onNodeWithTag("settings-APPEARANCE").performClick()
            onNodeWithTag("appearance-Workspace-Light").assertIsSelected()
            onNodeWithTag("appearance-Terminal-Dark").assertIsSelected()
        }

    @org.junit.Test(timeout = 30000)
    fun sharingOfNewTerminalsIsOffUntilChosenAndGoesAwayWithTheFeature() =
        runDesktopComposeUiTest(width = 1440, height = 1300) {
            var activity by
                mutableStateOf(ActivityState(loading = false, destination = WorkspaceDestination.SETTINGS))
            var terminals by mutableStateOf(TerminalsState())
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    activity,
                    {},
                    {},
                    terminals = terminals,
                    onTerminals = {
                        events += it
                        if (it is TerminalsIntent.ShareNew)
                            terminals = terminals.copy(preferences = terminals.preferences.copy(shareNew = it.enabled))
                    },
                )
            }
            onNodeWithTag("settings-FEATURES").performClick()
            val switch = onNodeWithTag("terminals-share-new")
            switch.performScrollTo().assertIsOff().performClick()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.ShareNew(true)), events)
            switch.assertIsOn()
            onNodeWithText("Output is encrypted between devices", substring = true).assertExists()

            // Typing into new terminals: off, and usable only while new terminals are shared.
            val typing = onNodeWithTag("terminals-type-new")
            typing.performScrollTo().assertIsOff().assertIsEnabled().performClick()
            assertEquals(TerminalsIntent.TypeNew(true), events.last())
            val start = onNodeWithTag("terminals-start-new")
            start.performScrollTo().assertIsOff().assertIsNotEnabled()
            terminals = terminals.copy(preferences = terminals.preferences.copy(typeNew = true))
            start.assertIsEnabled().performClick()
            assertEquals(TerminalsIntent.StartNew(true), events.last())
            onNodeWithTag("terminals-start-password").performScrollTo().performClick()
            onNodeWithText("Set password").assertIsNotEnabled()
            onNodeWithTag("start-password").performTextInput("example")
            onNodeWithText("Set password").performClick()
            assertEquals("example", assertIs<TerminalsIntent.StartPassword>(events.last()).password)
            terminals = terminals.copy(preferences = terminals.preferences.copy(shareNew = false))
            start.assertIsNotEnabled()
            typing.assertIsNotEnabled()

            // The log: a note while empty, then its lines, never typed text.
            onNodeWithText("Nothing yet.", substring = true).performScrollTo().assertExists()
            terminals = terminals.copy(audit = listOf("01 Dec 2026, 10:02 – 01 Dec 2026, 10:03 · Laptop typed 12 bytes in “build”"))
            onNodeWithText("Laptop typed 12 bytes", substring = true).performScrollTo().assertExists()
            onNodeWithText("The last 1 of 1 entries.", substring = true).assertExists()

            activity = activity.copy(hidden = setOf(WorkspaceDestination.TERMINALS))
            onNodeWithTag("terminals-share-new").assertDoesNotExist()
            onNodeWithTag("terminals-type-new").assertDoesNotExist()
        }

    @org.junit.Test(timeout = 30000)
    fun theAndroidToolsFolderIsSetInSettingsWhereEmulatorsAreOffered() =
        runDesktopComposeUiTest(width = 1440, height = 1300) {
            var terminals by
                mutableStateOf(
                    TerminalsState(
                        pane =
                            EmulatorPaneState(
                                offered = true,
                                tools = app.ultima.domain.ScreenToolStatus(true, "Android tools found: /sdk/platform-tools/adb"),
                            )
                    )
                )
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(loading = false, destination = WorkspaceDestination.SETTINGS),
                    {},
                    {},
                    terminals = terminals,
                    onTerminals = { events += it },
                )
            }
            onNodeWithTag("settings-FEATURES").performClick()
            onNodeWithText("Android tools found: /sdk/platform-tools/adb").performScrollTo().assertExists()
            // Nothing to apply until the folder differs from the one in use.
            onNodeWithText("Use").assertIsNotEnabled()
            onNodeWithTag("emulator-tools-path").performTextInput("/opt/android")
            onNodeWithText("Use").assertIsEnabled().performClick()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.ToolsPath("/opt/android")), events)

            terminals =
                terminals.copy(
                    pane =
                        terminals.pane.copy(
                            toolsPath = "/opt/android",
                            tools = app.ultima.domain.ScreenToolStatus(false, "No adb in that folder."),
                        )
                )
            onNodeWithText("No adb in that folder.").assertExists()
            onNodeWithText("Use").assertIsNotEnabled()

            // Without a way to other devices there is nothing to switch on.
            onNodeWithTag("emulator-offer").assertDoesNotExist()

            // Showing to other devices is off until chosen, and control is offered only with it.
            events.clear()
            terminals = terminals.copy(pane = terminals.pane.copy(sharing = true))
            val offer = onNodeWithTag("emulator-offer")
            val control = onNodeWithTag("emulator-control")
            offer.performScrollTo().assertIsOff()
            control.performScrollTo().assertIsOff().assertIsNotEnabled()
            onNodeWithText("including messages and signed-in accounts", substring = true).assertExists()
            offer.performClick()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.OfferScreens(true)), events)
            terminals = terminals.copy(pane = terminals.pane.copy(offer = true))
            offer.assertIsOn()
            control.assertIsEnabled().performClick()
            assertEquals(TerminalsIntent.ControlScreens(true), events.last())
            onNodeWithText("A phone attached to this computer is never shown.", substring = true).assertExists()

            // Where this application cannot show emulators, the setting is not there.
            terminals = TerminalsState()
            onNodeWithTag("emulator-tools-path").assertDoesNotExist()
            onNodeWithTag("emulator-offer").assertDoesNotExist()
        }
}
