package app.ultima.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.Density
import java.io.File
import org.jetbrains.skia.Image
import androidx.compose.ui.test.*
import app.ultima.domain.*
import app.ultima.presentation.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TerminalsScreenTest {
    @org.junit.Test(timeout = 30000)
    fun projectsReloadOnceWhenTheSelectedComputerReturnsWithoutReplayingActions() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            var state by mutableStateOf(TerminalsState(projectsOpen = true, projectSource = "pc"))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            waitForIdle()
            val pc = RemoteStarter("pc", "PC", true, remembered = true)
            state = state.copy(busy = true, sharing = TerminalSharingStatus(starters = listOf(pc)))
            waitForIdle()
            assertTrue(events.isEmpty())
            state = state.copy(busy = false)
            waitForIdle()
            val request = assertIs<TerminalsIntent.Project>(events.single())
            assertEquals("pc", request.device)
            assertEquals(ProjectRequest(ProjectOp.LIST), request.request)
            // The transport can reconnect during this request. Do not enqueue a second LIST.
            state = state.copy(busy = true, sharing = TerminalSharingStatus())
            waitForIdle()
            state = state.copy(sharing = TerminalSharingStatus(starters = listOf(pc)))
            waitForIdle()
            state = state.copy(busy = false, error = "Read failed")
            waitForIdle()
            assertEquals(1, events.size)
            state = state.copy(sharing = TerminalSharingStatus())
            waitForIdle()
            state = state.copy(sharing = TerminalSharingStatus(starters = listOf(pc.copy(remembered = false))))
            onNodeWithText("Remote start password").assertExists()
            assertEquals(1, events.size)
        }

    @org.junit.Test(timeout = 30000)
    fun computerSignInOnlyOpensAnExplicitNumericRustDeskLinkOnClick() = runDesktopComposeUiTest(width = 820, height = 750) {
        val links = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                links.add(uri)
                throw IllegalArgumentException("No handler")
            }
        }
        val events = mutableListOf<TerminalsIntent>()
        val host = RemoteStarter("host", "Office", password = true, remembered = true)
        var state by mutableStateOf(TerminalsState(sharing = TerminalSharingStatus(
            linked = true, relay = RelayState.ONLINE, starters = listOf(host))))
        setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                TerminalTheme { TerminalSidebar(state, events::add, {}, {}, {}) }
            }
        }
        onNodeWithText("Computer status · Office").performClick()
        val status = assertIs<TerminalsIntent.Computer>(events.single())
        val token = "12345678-0000-0000-0000-123456789abc"
        state = state.copy(computer = ComputerResult(status.request, ComputerReport.parse(
            "$token|3600|2|10|20|4000|ok|ok|ok|ok|ok|DESKTOP_GREETER,RUSTDESK_123456789")))
        onNodeWithText("Sign-in screen").assertExists()
        assertTrue(links.isEmpty())
        onNodeWithText("Open RustDesk · 123456789").performClick()
        assertEquals(listOf("rustdesk://connection/new/123456789"), links)
        onNodeWithText("Open RustDesk manually", substring = true).assertExists()
        assertEquals(1, events.size)
    }

    @org.junit.Test(timeout = 30000)
    fun computerLockRequiresConfirmationAndDoesNotAssumeSuccess() = runDesktopComposeUiTest(width = 820, height = 750) {
        val events = mutableListOf<TerminalsIntent>()
        val host = RemoteStarter("host", "Office", password = true, remembered = true)
        var state by mutableStateOf(TerminalsState(sharing = TerminalSharingStatus(
            linked = true, relay = RelayState.ONLINE, starters = listOf(host))))
        setContent { TerminalTheme { TerminalSidebar(state, events::add, {}, {}, {}) } }
        onNodeWithText("Computer status · Office").performClick()
        val status = assertIs<TerminalsIntent.Computer>(events.single())
        val token = "12345678-0000-0000-0000-123456789abc"
        state = state.copy(computer = ComputerResult(status.request, ComputerReport.parse(
            "$token|3600|2|10|20|4000|ok|ok|ok|ok|ok|DESKTOP_SIGNED_IN,LOCK_DESKTOP")))
        onNodeWithText("Lock desktop…").performClick()
        onNodeWithText("Lock desktop").assertIsNotEnabled()
        onNode(hasSetTextAction()).performTextInput("test phrase")
        onNodeWithText("Lock desktop").performClick()
        val lock = assertIs<TerminalsIntent.Computer>(events.last())
        assertEquals(ComputerCommand.LOCK_DESKTOP, lock.command)
        assertEquals(token, lock.token)
        state = state.copy(computer = ComputerResult(lock.request, null))
        onNodeWithText("Lock requested.", substring = true).assertExists()
        onNodeWithText("Locked").assertDoesNotExist()
        state = state.copy(sharing = TerminalSharingStatus(linked = true, relay = RelayState.OFFLINE))
        onNodeWithText("Offline").assertExists()
        onNodeWithText("Lock desktop…").assertDoesNotExist()
    }

    @org.junit.Test(timeout = 30000)
    fun computerControlNeedsNewPasswordAndExplicitConfirmation() = runDesktopComposeUiTest(width = 820, height = 750) {
        val events = mutableListOf<TerminalsIntent>()
        val source = RemoteStarter("host", "Office", password = true, remembered = true)
        var state by mutableStateOf(TerminalsState(sharing = TerminalSharingStatus(
            relay = RelayState.ONLINE, starters = listOf(source), routeLabel = "LAN · 7 ms")))
        setContent { TerminalTheme { TerminalSidebar(state, events::add, {}, {}, {}) } }
        onNodeWithText("LAN · 7 ms").assertExists()
        onNodeWithText("Computer status · Office").performClick()
        val request = assertIs<TerminalsIntent.Computer>(events.single())
        assertEquals(ComputerCommand.STATUS, request.command)
        val token = "12345678-0000-0000-0000-123456789abc"
        state = state.copy(computer = ComputerResult(request.request, ComputerReport.parse(
            "$token|3600|2|10|20|4000|ok|ok|ok|ok|ok|DESKTOP_SIGNED_IN,LOCK_DESKTOP,RESTART_APP")))
        onNodeWithText("Signed in").assertExists()
        onNodeWithText("Lock desktop…").assertExists()
        onNodeWithText("Shut down…").assertDoesNotExist()
        onNodeWithText("Restart Ultima…").performClick()
        onNodeWithText("Restart Ultima").assertIsNotEnabled()
        assertEquals(1, events.size)
        onNode(hasSetTextAction()).performTextInput("test phrase")
        onNodeWithText("Restart Ultima").performClick()
        val confirmed = assertIs<TerminalsIntent.Computer>(events.last())
        assertEquals(ComputerCommand.RESTART_APP, confirmed.command)
        assertEquals(token, confirmed.token)
    }

    private val app = ProjectRow("10000000-0000-0000-0000-000000000001", "UltimaApp", "main")
    private val music = ProjectRow("10000000-0000-0000-0000-000000000002", "AiMusic", "feature/player")
    private fun library(): TerminalsState {
        val chat = ProjectRow("20000000-0000-0000-0000-000000000001", "Improve terminal rendering", "100")
        val key = null to app.id
        return TerminalsState(sessions(1), "t1", projectsOpen = true,
            sharing = TerminalSharingStatus(starters = listOf(RemoteStarter("mac", "MacBook Air", true))),
            projects = mapOf(null to ProjectPage(listOf(app, music, ProjectRow(
                "10000000-0000-0000-0000-000000000003", "VolleyStatistics", "develop")))),
            projectSessions = mapOf(key to ProjectPage(listOf(ProjectRow("t1", "Terminal 1", chat.id)))),
            chats = mapOf(key to ProjectPage(listOf(chat,
                ProjectRow("20000000-0000-0000-0000-000000000002", "Add Git actions to the iPhone app", "99"),
                ProjectRow("20000000-0000-0000-0000-000000000003", "Review emulator controls", "98")))),
            gitReports = mapOf(key to ProjectGitReport("main", "Local snapshot · 3 local changes · origin/main · 2 ahead · 0 behind")))
    }

    private fun ComposeUiTest.saveProjects(name: String) {
        File("build/reports/projects-$name.png").apply {
            parentFile.mkdirs()
            writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
        }
    }

    @org.junit.Test(timeout = 30000)
    fun sidebarGroupsSessionsWithoutRenumberingAndRevealsSelectedTabs() =
        runDesktopComposeUiTest(width = 242, height = 670) {
            val events = mutableListOf<TerminalsIntent>()
            val titles = listOf("Publish requested results", "Player controls", "Список устройств", "Shell")
            val local = sessions(4).mapIndexed { index, tab -> tab.copy(title = titles[index]) }
            var state by mutableStateOf(TerminalsState(local, "t3",
                localSessionProjects = mapOf("t1" to app, "t2" to music, "t3" to app)))
            setContent { TerminalTheme { TerminalSidebar(state, events::add, {}, {}, {}) } }
            onNodeWithText("UltimaApp").assertIsDisplayed()
            onNodeWithText("No project").assertIsDisplayed()
            onNodeWithText("3   Список устройств").assertIsSelected()
            saveProjects("terminal-groups")
            onNodeWithTag("terminal-group-${app.id}").performClick()
            onNodeWithText("1   Publish requested results").assertDoesNotExist()
            onNodeWithText("2   Player controls").performClick()
            assertEquals("t2", assertIs<TerminalsIntent.Select>(events.last()).id)
            state = state.copy(selected = "t1")
            onNodeWithText("1   Publish requested results").assertIsSelected()
            state = state.copy(localSessionProjects = emptyMap())
            onNodeWithText("No project").assertDoesNotExist()
            onNodeWithText("4   Shell").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun remoteProjectGroupsStayWithinTheirDevice() = runDesktopComposeUiTest(width = 242, height = 750) {
        val events = mutableListOf<TerminalsIntent>()
        val remote = listOf(RemoteTerminal("mac", "MacBook", "one", "Build", 80, 24),
            RemoteTerminal("mac", "MacBook", "two", "Shell", 80, 24),
            RemoteTerminal("pc", "PC", "one", "Logs", 80, 24))
        val state = TerminalsState(sharing = TerminalSharingStatus(remote = remote),
            remoteSessionProjects = mapOf(("mac" to "one") to app))
        setContent { TerminalTheme { TerminalSidebar(state, events::add, {}, {}, {}) } }
        onNodeWithText("UltimaApp").performClick()
        onNodeWithText("Build").assertDoesNotExist()
        onNodeWithText("Other terminals").assertIsDisplayed()
        onNodeWithText("Logs").performClick()
        assertEquals(TerminalsIntent.View("pc", "one"), events.last())
    }

    @org.junit.Test(timeout = 30000)
    fun projectLibrarySearchesAndOpensTheSelectedFolder() =
        runDesktopComposeUiTest(width = 1360, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            val state = library()
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false),
                    ActivityState(destination = WorkspaceDestination.TERMINALS, loading = false), {}, {},
                    terminals = state, onTerminals = events::add)
            }
            onNodeWithTag("navigation-PROJECTS").assertIsSelected()
            onNodeWithText("Improve terminal rendering").assertIsDisplayed()
            saveProjects("desktop")
            onNodeWithContentDescription("Search projects").performTextInput("player")
            onNodeWithTag("project-" + app.id).assertDoesNotExist()
            onNodeWithTag("project-" + music.id).performClick()
            onNodeWithText("Start in Terminal").performClick()
            assertEquals(listOf(ProjectOp.OVERVIEW, ProjectOp.SHELL),
                events.filterIsInstance<TerminalsIntent.Project>().map { it.request.op })
            assertEquals(music.id, assertIs<TerminalsIntent.Project>(events.last()).request.id)
            onNodeWithTag("navigation-TERMINALS").performClick()
            assertEquals(TerminalsIntent.CloseProjects, events.last())
        }

    @org.junit.Test(timeout = 30000)
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun pinningDoesNotChooseTheFolderAndSearchIncludesBothGroups() =
        runDesktopComposeUiTest(width = 1160, height = 850) {
            var state by mutableStateOf(library())
            setContent {
                WorkspaceTheme {
                    ProjectsWorkspace(state) { action ->
                        if (action is TerminalsIntent.PinProject) {
                            val key = action.device to action.id
                            state = state.copy(projectPins = if (action.pinned) state.projectPins + key else state.projectPins - key)
                        }
                    }
                }
            }
            onNodeWithContentDescription("Pin AiMusic").performClick()
            onNodeWithText("Pinned").assertIsDisplayed()
            onNodeWithContentDescription("Unpin AiMusic").assertIsDisplayed()
            onNodeWithTag("project-${app.id}").assertIsSelected()
            onAllNodesWithTag("project-${music.id}").assertCountEquals(1)
            assertTrue(onNodeWithTag("project-${music.id}").fetchSemanticsNode().boundsInRoot.top <
                onNodeWithTag("project-${app.id}").fetchSemanticsNode().boundsInRoot.top)
            saveProjects("pinned")
            onRoot().performKeyPress(KeyEvent(Key.F, KeyEventType.KeyDown, isCtrlPressed = true))
            val field = onNodeWithContentDescription("Search projects")
            field.assertIsFocused().performTextInput(" PLAYER ")
            onNodeWithTag("project-${app.id}").assertDoesNotExist()
            onNodeWithContentDescription("Unpin AiMusic").assertIsDisplayed()
            field.performTextReplacement("ultima")
            onNodeWithText("Pinned").assertDoesNotExist()
            onNodeWithTag("project-${app.id}").assertIsDisplayed()
            onNodeWithContentDescription("Clear search").performClick()
            onNodeWithContentDescription("Unpin AiMusic").performClick()
            onNodeWithText("Pinned").assertDoesNotExist()
            onNodeWithContentDescription("Pin AiMusic").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun remotePinsLoadTheNextPageWithoutReusingLocalPinsOrSkippingNewImports() =
        runDesktopComposeUiTest(width = 1160, height = 850) {
            val events = mutableListOf<TerminalsIntent>()
            val local = library()
            var state by mutableStateOf(local.copy(
                sharing = TerminalSharingStatus(starters = listOf(RemoteStarter("mac", "MacBook Air", false))),
                projectPins = setOf("mac" to music.id),
                projectOffsets = mapOf("mac" to 1),
                projects = local.projects + ("mac" to ProjectPage(listOf(local.projects.getValue(null).rows.last(), app), true)),
            ))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            onNodeWithText("Pinned").assertDoesNotExist()
            onNodeWithContentDescription("Choose computer").performClick()
            onNodeWithText("MacBook Air").performClick()
            onNodeWithText("Loading more projects…").assertIsDisplayed()
            mainClock.advanceTimeBy(REMOTE_PROJECT_INTERVAL_MS + 100)
            val next = assertIs<TerminalsIntent.Project>(events.last())
            assertEquals("mac", next.device)
            assertEquals(ProjectRequest(ProjectOp.LIST, argument = "1"), next.request)
            state = state.copy(projects = local.projects + ("mac" to local.projects.getValue(null)))
            onNodeWithContentDescription("Unpin AiMusic").assertIsDisplayed()
            onNodeWithText("Pinned").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun compactProjectsKeepTheFolderListAndDetailsReachableWithLargeText() =
        runDesktopComposeUiTest(width = 480, height = 760) {
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.4f)) {
                    TerminalTheme { ProjectsWorkspace(library(), events::add) }
                }
            }
            onNodeWithTag("project-" + app.id).performClick()
            onNodeWithText("Start in Terminal").assertIsDisplayed()
            saveProjects("compact")
            onNodeWithText("Git").performClick()
            onNodeWithText("Branches").performScrollTo().performClick()
            assertEquals(ProjectOp.GIT_BRANCHES, assertIs<TerminalsIntent.Project>(events.last()).request.op)
            onNodeWithText("‹ Projects").performClick()
            onNodeWithTag("project-" + app.id).assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun darkProjectsOfferFolderRegistrationSeparately() =
        runDesktopComposeUiTest(width = 1120, height = 790) {
            val events = mutableListOf<TerminalsIntent>()
            var theme by mutableStateOf(Appearance())
            setContent {
                CompositionLocalProvider(LocalAppearance provides theme) {
                    TerminalsScreen(library(), events::add, { _, _ -> })
                }
            }
            fun paper() = onRoot().captureToImage().asSkiaBitmap().getColor(1100, 770) and 255
            assertTrue(paper() > 200)
            theme = Appearance(ThemeMode.DARK, ThemeMode.LIGHT)
            onNodeWithText("Create or import…").assertIsDisplayed()
            assertTrue(paper() < 100)
            saveProjects("dark")
            onNodeWithContentDescription("Add project").performClick()
            onNodeWithText("Path or folder name").performTextInput("NewApp")
            onNodeWithText("Import").performClick()
            assertEquals(ProjectRequest(ProjectOp.IMPORT, argument = "NewApp"),
                assertIs<TerminalsIntent.Project>(events.single()).request)
        }

    @org.junit.Test(timeout = 30000)
    fun projectsHideNativeSurfacesAndRestoreTheSameTerminalOnDismiss() =
        runDesktopComposeUiTest(width = 1200, height = 850) {
            val project = ProjectRow("10000000-0000-0000-0000-000000000000", "AiMusic", "main")
            var state by mutableStateOf(TerminalsState(sessions(1), "t1",
                projects = mapOf(null to ProjectPage(listOf(project)))))
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(
                        state, events::add,
                        surface = { session, _ -> Text("shell ${session.id}") },
                        remoteSurface = { session, _ -> Text("shell ${session.id}") },
                    )
                }
            }
            val remote = RemoteTerminal("pc", "PC", "r1", "Shell", 120, 40)
            for (viewing in listOf(null, remote)) {
                state = state.copy(viewing = viewing)
                val shell = onNodeWithText("shell ${viewing?.id ?: "t1"}")
                shell.assertIsDisplayed()
                onNodeWithText("Projects").performClick()
                val action = assertIs<TerminalsIntent.Project>(events.last())
                assertNull(action.device)
                assertEquals(ProjectRequest(ProjectOp.LIST), action.request)
                state = state.copy(projectsOpen = true)
                shell.assertDoesNotExist()
                onNodeWithTag("project-${project.id}").assertIsDisplayed()
                onNodeWithContentDescription("Back to terminals").performClick()
                assertEquals(TerminalsIntent.CloseProjects, events.last())
                state = state.copy(projectsOpen = false)
                shell.assertIsDisplayed()
            }
        }

    @org.junit.Test(timeout = 30000)
    fun remoteProjectSelectionUsesCachedHistoryAndLiveActivityUntilExplicitRefresh() =
        runDesktopComposeUiTest(width = 1200, height = 800) {
            val events = mutableListOf<TerminalsIntent>()
            val projects = listOf(ProjectRow("a", "Music", "main"), ProjectRow("b", "Photo", "main"))
            val state = TerminalsState(projectsOpen = true, projectSource = "pc",
                sharing = TerminalSharingStatus(starters = listOf(RemoteStarter("pc", "PC", false))),
                projects = mapOf("pc" to ProjectPage(projects)),
                chats = projects.associate { ("pc" to it.id) to ProjectPage(listOf(ProjectRow(it.id, "Chat " + it.id, ""))) },
                projectActivityStatus = ProjectActivityStatus.CURRENT,
                projectActivity = listOf(ProjectChatActivity("a", "a", ChatPhase.WORKING, null)))
            setContent {
                CompositionLocalProvider(LocalCodex provides { _, _, _ -> }) {
                    WorkspaceTheme { ProjectsWorkspace(state, events::add) }
                }
            }
            onNodeWithTag("project-a").performClick()
            onNodeWithText("Chat a").assertIsDisplayed()
            onNodeWithText("Active").assertIsDisplayed()
            onNodeWithTag("project-b").performClick()
            onNodeWithText("Chat b").assertIsDisplayed()
            onNodeWithText("Active").assertDoesNotExist()
            onNodeWithTag("project-a").performClick()
            onNodeWithText("Chat a").assertIsDisplayed()
            assertTrue(events.isEmpty())
            onNodeWithContentDescription("Refresh overview").performClick()
            assertEquals(ProjectOp.OVERVIEW, assertIs<TerminalsIntent.Project>(events.single()).request.op)
        }

    @org.junit.Test(timeout = 30000)
    fun tabSwitcherOpensTheExactChatAndClosingTabsLeavesSessionsRunning() =
        runDesktopComposeUiTest(width = 1120, height = 750) {
            val a = ProjectRow("a", "AiMusic", "main")
            val b = ProjectRow("b", "Ultima", "main")
            val chats = mapOf((null as String? to b.id) to ProjectPage(listOf(ProjectRow("two", "Queue delivery", ""))))
            var state by mutableStateOf(TerminalsState(projectsOpen = true, projects = mapOf(null to ProjectPage(listOf(a, b))),
                nativeChat = NativeChatTarget(null, a.id, "C:first", "one"), chats = chats,
                projectActivity = listOf(ProjectChatActivity(b.id, "two", ChatPhase.WORKING, null),
                    ProjectChatActivity(b.id, "three", ChatPhase.APPROVAL, null))))
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                CompositionLocalProvider(LocalCodex provides { _, target, _ -> Text("Chat " + target.thread) }) {
                    WorkspaceTheme {
                        ProjectsWorkspace(state) { event ->
                            events.add(event)
                            if (event == TerminalsIntent.CloseChat) state = state.copy(nativeChat = null)
                            if (event is TerminalsIntent.Project && event.request.op == ProjectOp.CODEX) {
                                state = state.copy(nativeChat = NativeChatTarget(null, event.request.id, "C:new", event.request.argument))
                            }
                        }
                    }
                }
            }
            onNodeWithText("Search").performClick()
            onNode(hasSetTextAction()).performTextInput("delivery")
            onNodeWithText("Queue delivery").performClick()
            onNodeWithText("Chat two").assertIsDisplayed()
            state = state.copy(busy = true, readingProject = true)
            onNodeWithText("AiMusic").performClick()
            onNodeWithText("Chat one").assertIsDisplayed()
            state = state.copy(busy = false, readingProject = false)
            onNodeWithContentDescription("Close tab AiMusic").performClick()
            onNodeWithText("Chat two").assertIsDisplayed()
            onNodeWithText("Overview").performClick()
            onNodeWithText("Needs attention").performClick()
            onNodeWithText("Review").assertIsDisplayed()
            onNodeWithText("Open chat").assertDoesNotExist()
            onNodeWithText("Review").performClick()
            onNodeWithText("Chat three").assertIsDisplayed()
            onNodeWithContentDescription("Close tab Ultima").performClick()
            onNodeWithText("All chats").assertIsDisplayed()
            assertEquals(listOf("two", "one", "two", "three"),
                events.filterIsInstance<TerminalsIntent.Project>().map { it.request.argument })
            assertEquals(2, events.count { it == TerminalsIntent.CloseChat })
        }

    @org.junit.Test(timeout = 30000)
    fun nativeProjectWorkspaceShowsLiveBadgesAndKeepsActionsAboveScrollingContent() =
        runDesktopComposeUiTest(width = 1360, height = 825) {
            val events = mutableListOf<TerminalsIntent>()
            val names = listOf("claudeFork", "AiMusic", "10017-AuraAI", "10015-OrionAI", "10014-IskraAI",
                "10013-SferaAI", "10012-NikaAI", "10011-VegaAI", "10010-MiraAI", "AiPhoto", "AiVideo")
            val projects = names.mapIndexed { i, name -> ProjectRow("project-$i", name, "main") }
            val key = null to projects.first().id
            val rows = listOf(
                ProjectRow("live", "Лимиты бесплатных сообщений", ""),
                ProjectRow("review", "RuStore release blockers review", "1", "Проверить сборку и требования к публикации"),
                ProjectRow("price", "Цены подписки и A/B-тесты", "2", "Управление тарифами через CRM"),
                ProjectRow("paywall", "Пейвол после шестого сообщения", "3", "Проверить переходы и аналитику конверсии"),
                ProjectRow("onboarding", "Онбординг и локализация", "4", "Обновить тексты для русской и английской версии"),
            ) + List(10) { ProjectRow("item-$it", "Saved chat $it", "5") }
            val signals = listOf(ProjectChatActivity("project-0", "live", ChatPhase.WORKING, null),
                ProjectChatActivity("project-1", "b", ChatPhase.APPROVAL, null),
                ProjectChatActivity("project-2", "c", ChatPhase.OPEN, "reply"))
            var state by mutableStateOf(library().copy(
                projects = mapOf(null to ProjectPage(projects)),
                projectPins = projects.take(3).map { null to it.id }.toSet(),
                chats = mapOf(key to ProjectPage(rows)), projectActivity = signals,
                gitReports = mapOf(key to ProjectGitReport("main", "Local snapshot · 1 local change · origin/main")),
                projectSessions = mapOf(key to ProjectPage(listOf(ProjectRow("t1", "Terminal 1", "shell"))))))
            setContent {
                CompositionLocalProvider(LocalCodex provides { _, _, _ -> },
                    LocalProjectGallery provides { _, _, _ -> Text("Embedded gallery") },
                    LocalProjectCount provides { 6 },
                    LocalProjectDate provides { when (it) {
                        "1" -> "Today" to "14:32"
                        "2" -> "Today" to "11:08"
                        "3", "4" -> "Yesterday" to "16:09"
                        else -> "Earlier" to "10:00"
                    } }) {
                    DesktopWorkspaceScreen(TaskBoardState(loading = false),
                        ActivityState(destination = WorkspaceDestination.TERMINALS, loading = false), {}, {},
                        terminals = state, onTerminals = events::add, fileBrowser = { _, _ -> })
                }
            }
            onNodeWithContentDescription("Approval needed").assertIsDisplayed()
            onNodeWithContentDescription("Working").assertIsDisplayed()
            onNodeWithContentDescription("New reply").assertIsDisplayed()
            saveProjects("native")
            onNodeWithText("Overview").performClick()
            onNodeWithText("Needs attention").assertIsDisplayed()
            onNodeWithText("Review").performClick()
            assertEquals(ProjectRequest(ProjectOp.CODEX, "project-1", "b"),
                assertIs<TerminalsIntent.Project>(events.last()).request)
            saveProjects("overview")
            onNodeWithText("Results").performScrollTo().performClick()
            assertEquals(ProjectRequest(ProjectOp.RESULTS, "project-2"),
                assertIs<TerminalsIntent.Project>(events.last()).request)
            state = state.copy(projectResultsFor = "project-2", projectResults = null to "P:second")
            onNodeWithText("Embedded gallery").assertIsDisplayed()
            onAllNodesWithText("claudeFork").onFirst().performClick()
            state = state.copy(seenReplies = mapOf((null to "c") to "reply"))
            onNodeWithContentDescription("New reply").assertDoesNotExist()
            onNodeWithText("Saved chat 9").performScrollTo()
            onNodeWithText("New chat").assertIsDisplayed()
            onNodeWithText("Terminals").performClick()
            onNodeWithText("Shell · Running").assertIsDisplayed()
            onNodeWithText("Results").performClick()
            assertEquals(ProjectOp.RESULTS, assertIs<TerminalsIntent.Project>(events.last()).request.op)
            state = state.copy(projectResultsFor = "project-1", projectResults = null to "P:other")
            onNodeWithText("Embedded gallery").assertDoesNotExist()
            state = state.copy(projectResultsFor = "project-0", projectResults = null to "P:first")
            onNodeWithText("Embedded gallery").assertIsDisplayed()
            onNodeWithText("Chats").performClick()
            onNodeWithContentDescription("Search chats").performClick()
            onNodeWithText("Search chats").performTextInput("RuStore")
            onNodeWithText("RuStore release blockers review").assertIsDisplayed()
            onNodeWithText("Онбординг и локализация").assertDoesNotExist()
        }

    @org.junit.Test(timeout = 30000)
    fun nativeProjectSessionAppearsOnceAndOpensItsExistingThread() =
        runDesktopComposeUiTest(width = 1200, height = 1000) {
            val events = mutableListOf<TerminalsIntent>()
            val chat = ProjectRow("20000000-0000-0000-0000-000000000001", "In progress", "")
            val state = library().copy(
                projectSessions = mapOf((null to app.id) to ProjectPage(emptyList())),
                chats = mapOf((null to app.id) to ProjectPage(listOf(chat))),
            )
            setContent {
                CompositionLocalProvider(LocalCodex provides { _, _, _ -> }) {
                    WorkspaceTheme { ProjectsWorkspace(state, events::add) }
                }
            }
            onNodeWithText("No active sessions in this project.").assertDoesNotExist()
            onNodeWithText("Codex · Open on This computer").assertIsDisplayed()
            onNodeWithText("In progress").performClick()
            assertEquals(ProjectRequest(ProjectOp.CODEX, app.id, chat.id),
                (events.single() as TerminalsIntent.Project).request)
        }

    @org.junit.Test(timeout = 30000)
    fun projectSessionOpensLiveTerminalWithoutResumingItTwice() =
        runDesktopComposeUiTest(width = 1200, height = 1000) {
            val events = mutableListOf<TerminalsIntent>()
            val project = ProjectRow("10000000-0000-0000-0000-000000000000", "Ultima", "main")
            val chat = ProjectRow("20000000-0000-0000-0000-000000000000", "My chat", "100")
            val session = ProjectRow("t1", "Terminal 1", chat.id)
            val state = TerminalsState(sessions(1), "t1", projectsOpen = true,
                projects = mapOf(null to ProjectPage(listOf(project))),
                projectSessions = mapOf((null to project.id) to ProjectPage(listOf(session))),
                chats = mapOf((null to project.id) to ProjectPage(listOf(chat))))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            onNodeWithTag("project-${project.id}").performClick()
            onNodeWithText("Resume").assertDoesNotExist()
            onNodeWithText("My chat").performClick()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.Select("t1"), TerminalsIntent.CloseProjects), events)
        }

    @org.junit.Test(timeout = 30000)
    fun projectCommitNeedsAnExplicitMessageAndConfirmation() =
        runDesktopComposeUiTest(width = 1200, height = 1000) {
            val events = mutableListOf<TerminalsIntent>()
            val project = ProjectRow("10000000-0000-0000-0000-000000000000", "Ultima", "main")
            val token = "20000000-0000-0000-0000-000000000000"
            val action = ProjectGitAction(ProjectOp.GIT_COMMIT, "Commit staged changes", token)
            val state = TerminalsState(projectsOpen = true, projects = mapOf(null to ProjectPage(listOf(project))),
                gitReports = mapOf((null to project.id) to ProjectGitReport("main", "1 staged", actions = listOf(action))))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            onNodeWithTag("project-${project.id}").performClick()
            onNodeWithText("Git").performClick()
            onNodeWithText("Commit staged changes").performClick()
            onNodeWithText("Confirm commit").assertIsNotEnabled()
            onNodeWithText("Commit message").performTextInput("Fix playback")
            assertTrue(events.isEmpty())
            onNodeWithText("Confirm commit").performClick()
            val commit = assertIs<TerminalsIntent.Project>(events.single())
            assertEquals(ProjectRequest(ProjectOp.GIT_COMMIT, project.id, "$token Fix playback"), commit.request)
        }

    @org.junit.Test(timeout = 30000)
    fun sharedComputerWithoutRemoteStartsRemainsVisibleAndShowsRecoverySteps() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            val state = TerminalsState(projectsOpen = true, sharing = TerminalSharingStatus(
                devices = listOf(PairedDevice("pc", "PC", false), PairedDevice("old", "Old", true)),
                remote = listOf(RemoteTerminal("pc", "PC", "id", "Shell", 80, 24)),
                emulatorHosts = mapOf("old" to "Old"),
            ))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            onNodeWithContentDescription("Choose computer").performClick()
            onNodeWithText("Old", substring = true).assertDoesNotExist()
            onNodeWithText("PC · Unavailable").performClick()
            onNodeWithText("Waiting for project access", substring = true).assertIsDisplayed()
            onNodeWithText("Settings → Privacy", substring = true).assertDoesNotExist()
            onNodeWithText("Remote start password").assertDoesNotExist()
            assertTrue(events.isEmpty())
            onNodeWithText("Check connection").performClick()
            val retry = assertIs<TerminalsIntent.Project>(events.single())
            assertEquals("pc", retry.device)
            assertEquals(ProjectRequest(ProjectOp.LIST), retry.request)
            assertTrue(retry.password.isEmpty())
        }

    @org.junit.Test(timeout = 30000)
    fun projectsUseTheRememberedPasswordOnlyForTheUnlockedHost() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            val state = TerminalsState(projectsOpen = true, sharing = TerminalSharingStatus(starters = listOf(
                RemoteStarter("pc", "PC", password = true, remembered = true),
                RemoteStarter("mac", "Mac", password = true),
            )))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            onNodeWithContentDescription("Choose computer").performClick()
            onNodeWithText("PC").performClick()
            onNodeWithText("Remote start password").assertDoesNotExist()
            val request = assertIs<TerminalsIntent.Project>(events.single())
            assertEquals("pc", request.device)
            assertEquals("", request.password)
            onNodeWithContentDescription("Choose computer").performClick()
            onNodeWithText("Mac").performClick()
            onNodeWithText("Remote start password").assertExists()
            assertEquals(1, events.size)
        }

    @org.junit.Test(timeout = 30000)
    fun projectGitPullRequiresConfirmationForTheSelectedHost() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            val project = ProjectRow("10000000-0000-0000-0000-000000000000", "Ultima", "main")
            val token = "20000000-0000-0000-0000-000000000000"
            var state by mutableStateOf(TerminalsState(projectsOpen = true,
                sharing = TerminalSharingStatus(starters = listOf(RemoteStarter("pc", "PC", password = true, remembered = true))),
                projects = mapOf("pc" to ProjectPage(listOf(project)))))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            onNodeWithContentDescription("Choose computer").performClick()
            onNodeWithText("PC").performClick()
            onNodeWithTag("project-${project.id}").performClick()
            onNodeWithText("Git").performClick()
            onNodeWithText("Pull").assertDoesNotExist()
            onNodeWithText("Fetch").performClick()
            assertEquals(ProjectRequest(ProjectOp.GIT_FETCH, project.id), assertIs<TerminalsIntent.Project>(events.last()).request)
            state = state.copy(gitReports = mapOf(("pc" to project.id) to ProjectGitReport("main", "1 behind", token)))
            onNodeWithText("Pull").performClick()
            onNodeWithText("Cancel").performClick()
            assertEquals(1, events.filterIsInstance<TerminalsIntent.Project>().count { it.request.op == ProjectOp.GIT_FETCH })
            assertTrue(events.filterIsInstance<TerminalsIntent.Project>().none { it.request.op == ProjectOp.GIT_PULL })
            onNodeWithText("Pull").performClick()
            onNodeWithText("Confirm pull").performClick()
            val pull = assertIs<TerminalsIntent.Project>(events.last())
            assertEquals("pc", pull.device)
            assertEquals(ProjectRequest(ProjectOp.GIT_PULL, project.id, token), pull.request)
        }

    @org.junit.Test(timeout = 30000)
    fun projectPickerStartsOnlyTheSelectedComputersChat() =
        runDesktopComposeUiTest(width = 1200, height = 850) {
            val events = mutableListOf<TerminalsIntent>()
            val project = ProjectRow("10000000-0000-0000-0000-000000000000", "Ultima", "main")
            val chat = ProjectRow("20000000-0000-0000-0000-000000000000", "Project chat", "100")
            val state = TerminalsState(projectsOpen = true,
                sharing = TerminalSharingStatus(starters = listOf(RemoteStarter("pc", "PC", false))),
                projects = mapOf("pc" to ProjectPage(listOf(project))),
                chats = mapOf(("pc" to project.id) to ProjectPage(listOf(chat))))
            setContent { WorkspaceTheme { ProjectsWorkspace(state, events::add) } }
            onNodeWithContentDescription("Choose computer").performClick()
            onNodeWithText("PC").performClick()
            onNodeWithTag("project-${project.id}").performClick()
            onNodeWithText("Chats").performClick()
            onNodeWithText("Project chat").performClick()
            val resume = assertIs<TerminalsIntent.Project>(events.last())
            assertEquals("pc", resume.device)
            assertEquals(ProjectRequest(ProjectOp.RESUME, project.id, chat.id), resume.request)
        }

    @org.junit.Test(timeout = 30000)
    fun detachedAppQualityIsSelectableEvenForViewOnlyWindows() =
        runDesktopComposeUiTest(width = 820, height = 560) {
            val screen = PaneScreen("remote:pc:app-1", "Telegram", 1024, 768, "Office", false)
            setContent {
                EmulatorWindowContent(screen,
                    picture = { shown, modifier, _ -> Text("Mode ${shown.appQuality}", modifier) },
                    top = false, onEvent = { fail("View only") }, onTop = {}, onAttach = {}, onStop = {})
            }
            onNodeWithText("Balanced ▾").performClick()
            onNodeWithText("Performance").performClick()
            onNodeWithText("Mode PERFORMANCE").assertExists()
            onNodeWithText("Performance ▾").performClick()
            onNodeWithText("Quality").performClick()
            onNodeWithText("Mode QUALITY").assertExists()
            onNodeWithText("View only").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun sharingAnApplicationIsSeparateFromEmulatorControls() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            val app = RemoteScreen("pc", "PC", "app-1", "Telegram", 1024, 768, false)
            var state by mutableStateOf(
                TerminalsState(
                    sharing = TerminalSharingStatus(true, RelayState.ONLINE),
                    pane = EmulatorPaneState(offered = true, remote = listOf(app)),
                    canShareWindow = true,
                )
            )
            setContent { WorkspaceTheme { TerminalsScreen(state, events::add, surface = { _, _ -> }) } }
            onNodeWithContentDescription("Terminal settings").performClick()
            onNodeWithText("Terminal app access").performClick()
            onNodeWithContentDescription("Telegram Control").performClick()
            assertTrue(events.isEmpty())
            onNodeWithText("Save access").performClick()
            assertEquals(TerminalsIntent.TerminalAppAccess(DesktopApp.TELEGRAM, AppAccess.CONTROL), events.last())
            onNodeWithText("Apps").performClick()
            onNodeWithText("Share app window…").performClick()
            assertEquals(TerminalsIntent.ShareWindow, events.last())
            onNodeWithText("Apps").performClick()
            onNodeWithText("Open Telegram · PC").performClick()
            assertEquals(TerminalsIntent.DetachScreen(remoteKey(app)), events.last())
            state = state.copy(
                choosingWindow = true, sharedWindow = "Chrome",
                pane = state.pane.copy(open = true, selected = remoteKey(app), watched = mapOf("app-2" to listOf("Mac"))),
            )
            onNodeWithText("Sharing Chrome · View only · Watching · Mac").assertExists()
            onNodeWithText("Balanced ▾").performClick()
            onNodeWithText("Quality").performClick()
            onNodeWithText("Quality ▾").assertExists()
            onNodeWithText("Recents").assertDoesNotExist()
            onNodeWithTag("emulator-watched").assertDoesNotExist()
            onNodeWithText("Stop sharing Chrome").performClick()
            assertEquals(TerminalsIntent.StopWindow, events.last())
        }

    @org.junit.Test(timeout = 30000)
    fun filesCanBeEnabledWithoutWindowSharing() =
        runDesktopComposeUiTest(width = 1200, height = 850) {
            val events = mutableListOf<TerminalsIntent>()
            val state = TerminalsState(filesAvailable = true)
            setContent { WorkspaceTheme { TerminalsScreen(state, events::add, surface = { _, _ -> }) } }
            onNodeWithContentDescription("Terminal settings").performClick()
            onNodeWithText("Terminal file access").performClick()
            onNodeWithText("Allow for this session").assertIsNotEnabled()
            onNode(hasSetTextAction()).performTextInput("/Users/test/Projects")
            onNodeWithText("Allow uploads and file changes").performClick()
            onNodeWithText("Allow for this session").performClick()
            assertEquals(TerminalsIntent.FileAccess(TerminalFolder("/Users/test/Projects", true)), events.single())
        }

    @org.junit.Test(timeout = 30000)
    fun compactShellKeepsItsHostAndProvidesActionsWithoutTheSidebar() =
        runDesktopComposeUiTest(width = 780, height = 680) {
            val remote = RemoteTerminal("mac", "MacBook Air", "one", "Build", 80, 24)
            val state = TerminalsState(viewing = remote, filesAvailable = true,
                sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(remote)))
            setContent { TerminalsScreen(state, {}, { _, _ -> }) }
            onNodeWithTag("terminal-sidebar").assertDoesNotExist()
            onNodeWithText("MacBook Air").assertIsDisplayed()
            onNodeWithText("View only").assertIsDisplayed()
            onNodeWithContentDescription("More actions").performClick()
            onNodeWithText("Files").performClick()
            onNodeWithText("File access on this computer").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun filesMenuNavigatesToIncomingFiles() =
        runDesktopComposeUiTest(width = 1280, height = 800) {
            var activity by mutableStateOf(ActivityState(loading = false, destination = WorkspaceDestination.TERMINALS))
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false), activity, {},
                    { if (it is ActivityIntent.Navigate) activity = activity.copy(destination = it.destination) },
                    terminals = TerminalsState(filesAvailable = true))
            }
            onNodeWithText("Files").performClick()
            onNodeWithText("Open Inbox files").performClick()
            onNodeWithText("Send a file").assertIsDisplayed()
            onNodeWithText("New message").assertDoesNotExist()
        }

    @org.junit.Test(timeout = 30000)
    fun hostCanFitOnlyTheCurrentWritableViewer() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            var share by mutableStateOf(TerminalShare(listOf("mac", "phone"), 1, typing = true))
            setContent {
                val status = TerminalSharingStatus(true, RelayState.ONLINE, mapOf("t1" to share),
                    listOf(PairedDevice("mac", "Mac", false)))
                TerminalsScreen(TerminalsState(sessions(1), "t1", sharing = status), events::add, { _, _ -> })
            }
            onNodeWithContentDescription("Terminal settings").performClick()
            onNodeWithContentDescription("Fit to viewer").assertDoesNotExist()
            share = share.copy(fitCandidate = "mac")
            onNodeWithContentDescription("Fit to viewer").assertIsOff().performClick()
            assertEquals(TerminalsIntent.FitToViewer("t1", "mac", true), events.last())
            share = share.copy(viewerControlsSize = true)
            onNodeWithContentDescription("Fit to viewer").assertIsOn().performClick()
            assertEquals(TerminalsIntent.FitToViewer("t1", "mac", false), events.last())
        }

    private fun sessions(count: Int) =
        List(count) { TerminalSession("t${it + 1}", "Terminal ${it + 1}", 80, 24, it != 1) }

    @org.junit.Test(timeout = 30000)
    fun toolbarTogglesFullscreenAndQualityButOnlyPastesWithWriteAccess() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            var full by mutableStateOf(false)
            var hd by mutableStateOf(false)
            val remote = RemoteTerminal("pc", "PC", "r1", "Shell", 120, 40)
            var state by mutableStateOf(TerminalsState(sessions(1), "t1", pane = EmulatorPaneState(offered = true)))
            val clipboard = mutableListOf<Boolean>()
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(
                        state, {}, surface = { _, _ -> },
                        terminalFullscreen = full, toggleTerminalFullscreen = { full = !full },
                        terminalClipboard = { clipboard += it }, allowHd = hd, onAllowHd = { hd = it },
                    )
                }
            }
            onNodeWithText("Fullscreen").performClick()
            onNodeWithText("Exit fullscreen").performClick()
            onNodeWithContentDescription("More actions").performClick()
            onNodeWithText("Copy").performClick()
            onNodeWithContentDescription("More actions").performClick()
            onNodeWithText("Paste").performClick()
            assertEquals(listOf(false, true), clipboard)
            state = state.copy(viewing = remote, sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(remote)))
            onNodeWithContentDescription("More actions").performClick()
            onNodeWithText("Paste").assertIsNotEnabled()
            onNodeWithText("Copy").assertIsEnabled()
            state = state.copy(viewing = remote.copy(input = true))
            onNodeWithText("Paste").assertIsEnabled()
            state = state.copy(sharing = state.sharing.copy(relay = RelayState.OFFLINE))
            onNodeWithText("Paste").assertIsNotEnabled()
            onNodeWithText("Copy").performClick()
            onNodeWithContentDescription("Terminal settings").performClick()
            onNodeWithContentDescription("Adaptive 1080p for emulators").assertIsOff().performClick().assertIsOn()
        }

    @org.junit.Test(timeout = 30000)
    fun settingsAdjustTextOnThisDeviceEvenForViewOnlyRemoteSessions() =
        runDesktopComposeUiTest(width = 1100, height = 750) {
            val remote = RemoteTerminal("pc", "PC", "r1", "Shell", 120, 40)
            var state by mutableStateOf(TerminalsState(sessions(1), "t1"))
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(
                        state, { events += it },
                        surface = { _, _ -> Text("local shell") },
                        remoteSurface = { _, _ -> Text("remote shell") },
                    )
                }
            }
            onNodeWithContentDescription("Terminal settings").performClick()
            onNodeWithText("14 pt").assertExists()
            onNodeWithText("Reset to 14 pt").assertIsNotEnabled()
            onNodeWithContentDescription("Increase font size").performClick()
            assertEquals(TerminalsIntent.Zoom(1), events.single())
            state = state.copy(preferences = state.preferences.copy(fontSize = TERMINAL_FONT_MAX))
            onNodeWithText("28 pt").assertExists()
            onNodeWithContentDescription("Increase font size").assertIsNotEnabled()
            onNodeWithText("Done").performClick()
            onNodeWithText("local shell").assertExists()
            state = state.copy(viewing = remote, preferences = state.preferences.copy(fontSize = TERMINAL_FONT_MIN))
            onNodeWithContentDescription("Terminal settings").performClick()
            onNodeWithContentDescription("Decrease font size").assertIsNotEnabled()
            state = state.copy(preferences = state.preferences.copy(fontSize = 12))
            onNodeWithContentDescription("Decrease font size").performClick()
            assertEquals(TerminalsIntent.Zoom(-1), events.last())
            onNodeWithText("Reset to 14 pt").performClick()
            assertEquals(TerminalsIntent.Zoom(0), events.last())
            onNodeWithText("Done").performClick()
            onNodeWithText("remote shell").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun narrowFullscreenCanReturnToProjectsFromSettings() =
        runDesktopComposeUiTest(width = 900, height = 800) {
            var activity by mutableStateOf(ActivityState(loading = false, destination = WorkspaceDestination.TERMINALS))
            val state = library()
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false), activity, {}, {
                    if (it is ActivityIntent.Navigate) activity = activity.copy(destination = it.destination)
                }, terminals = state, terminalFullscreen = true)
            }
            onNodeWithTag("navigation-SETTINGS").performClick()
            onNodeWithTag("settings-screen").assertIsDisplayed()
            onNodeWithTag("navigation-PROJECTS").performClick()
            onNodeWithTag("navigation-PROJECTS").assertIsSelected()
            onNodeWithTag("navigation-TERMINALS").assertIsNotSelected()
        }

    @org.junit.Test(timeout = 30000)
    fun fullscreenProjectsKeepWorkspaceNavigationAndReturnToTheOpenProject() =
        runDesktopComposeUiTest(width = 1396, height = 888) {
            var activity by mutableStateOf(ActivityState(loading = false, destination = WorkspaceDestination.TERMINALS))
            val events = mutableListOf<TerminalsIntent>()
            val state = library()
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false), activity, {}, {
                    if (it is ActivityIntent.Navigate) activity = activity.copy(destination = it.destination)
                }, terminals = state, onTerminals = events::add, terminalFullscreen = true)
            }
            onNodeWithText("Improve terminal rendering").assertIsDisplayed()
            onNodeWithTag("navigation-SETTINGS").assertIsDisplayed()
            onNodeWithContentDescription("Show workspace sidebar").performClick()
            onNodeWithTag("navigation-TASKS").assertIsDisplayed()
            onNodeWithTag("navigation-SETTINGS").performClick()
            onNodeWithTag("settings-screen").assertIsDisplayed()
            onNodeWithTag("navigation-PROJECTS").performClick()
            onNodeWithText("Improve terminal rendering").assertIsDisplayed()
            assertTrue(events.none { it is TerminalsIntent.CloseProjects })
        }

    @org.junit.Test(timeout = 30000)
    fun navigationOpensTerminalsAndOnlyTheSelectedSessionIsShown() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            var activity by mutableStateOf(ActivityState(loading = false))
            var state by mutableStateOf(TerminalsState(sessions(2), "t1"))
            val events = mutableListOf<TerminalsIntent>()
            var menu = false
            var detached by mutableStateOf(false)
            var fullscreen by mutableStateOf(false)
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
                    toggleTerminalWindow = { detached = !detached },
                    terminalWindow = if (detached) ({ content -> content() }) else null,
                    terminalFullscreen = fullscreen,
                    toggleTerminalFullscreen = { fullscreen = !fullscreen },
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
            onNodeWithTag("navigation-TASKS").assertExists()
            onNodeWithText("Fullscreen").performClick()
            onNodeWithTag("navigation-TASKS").assertDoesNotExist()
            onNodeWithText("Exit fullscreen").performClick()
            onNodeWithText("Detach").performClick()
            onNodeWithText("Dock here").assertExists()
            onNodeWithTag("navigation-TASKS").performClick()
            onNodeWithText("surface t2").assertExists()
            onNodeWithText("Dock").assertExists()
            onNodeWithTag("navigation-TERMINALS").performClick()
            onNodeWithText("Dock here").performClick()
            onNodeWithText("surface t2").assertExists()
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
    fun onlyCreatorCanConfirmRemoteCloseAndRevocationCancelsConfirmation() =
        runDesktopComposeUiTest(width = 1440, height = 900) {
            val remote = RemoteTerminal("pc", "PC", "r1", "Shell", 80, 24, input = true)
            fun state(item: RemoteTerminal) = TerminalsState(viewing = item,
                sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(item),
                    starters = listOf(RemoteStarter("pc", "PC", false))))
            var value by mutableStateOf(state(remote))
            val events = mutableListOf<TerminalsIntent>()
            setContent { TerminalsScreen(value, events::add, { _, _ -> }) }
            onNodeWithContentDescription("Close remote terminal").assertDoesNotExist()
            value = state(remote.copy(canClose = true))
            onNodeWithContentDescription("Close remote terminal").performClick()
            onNodeWithText("Close remote terminal?").assertExists()
            value = state(remote.copy(input = false))
            onNodeWithText("Close remote terminal?").assertDoesNotExist()
            assertTrue(events.isEmpty())
            value = state(remote.copy(canClose = true))
            onNodeWithContentDescription("Close remote terminal").performClick()
            onNodeWithText("Close terminal").performClick()
            val close = assertIs<TerminalsIntent.CloseRemote>(events.single())
            assertEquals("pc", close.device)
            assertEquals("r1", close.id)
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
            onNodeWithText("Encrypted   ·   Connected   ·   Viewing Laptop")
                .assertExists()
            onNodeWithContentDescription("Close Terminal 1").assertDoesNotExist()
            onNodeWithContentDescription("Show Terminal 1 on my devices").assertDoesNotExist()

            // A lost connection keeps the watched terminal on screen under the connection line.
            state =
                state.copy(sharing = TerminalSharingStatus(true, RelayState.OFFLINE, remote = listOf(remote)))
            onNodeWithText("remote r1").assertExists()
            onNodeWithText("The terminal above shows the last content received.", substring = true)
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
    fun remoteStartsAskForThePasswordUntilTheComputerAcceptsIt() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            var state by mutableStateOf(TerminalsState(
                sessions(1), "t1",
                sharing = TerminalSharingStatus(
                    linked = true,
                    relay = RelayState.ONLINE,
                    starters = listOf(RemoteStarter("pc", "PC", true), RemoteStarter("mac", "Mac", false)),
                    startedFrom = mapOf("t1" to "Mac"),
                ),
            ))
            val events = mutableListOf<TerminalsIntent>()
            setContent { TerminalsScreen(state, { events += it }, { _, _ -> Text("native widget") }) }
            onNodeWithText("Terminal 1 · started from Mac").assertExists()
            onNodeWithText("New terminal on Mac").performClick()
            assertEquals("mac", assertIs<TerminalsIntent.StartRemote>(events.single()).deviceId)
            onNodeWithText("New terminal on PC").performClick()
            onNodeWithText("native widget").assertDoesNotExist()
            onNodeWithText("pc").assertExists()
            onNodeWithText("Start terminal").assertIsNotEnabled()
            onNodeWithTag("start-password").performTextInput("example")
            onNodeWithText("Start terminal").performClick()
            val request = assertIs<TerminalsIntent.StartRemote>(events.last())
            assertEquals("pc", request.deviceId)
            assertEquals("example", request.password)
            assertFalse(request.toString().contains("example"))
            onNodeWithText("New terminal on PC").performClick()
            onNodeWithText("Start terminal").assertIsNotEnabled()
            onNodeWithText("Cancel").performClick()
            onNodeWithText("native widget").assertExists()
            assertEquals(2, events.size)
            state = state.copy(sharing = state.sharing.copy(
                starters = listOf(RemoteStarter("pc", "PC", password = true, remembered = true))))
            onNodeWithText("New terminal on PC").performClick()
            onNodeWithTag("start-password").assertDoesNotExist()
            assertEquals(3, events.size)
            assertEquals("", assertIs<TerminalsIntent.StartRemote>(events.last()).password)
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
            onNodeWithText("Encrypted between confirmed devices", substring = true).assertExists()
            state = shared(TerminalShare(listOf("laptop"), 1, typing = true, typingNow = setOf("laptop")))
            onNodeWithText("Typing allowed for Laptop · Laptop typed just now · 1 watching", substring = true).assertExists()
            allow.performClick()
            assertEquals(TerminalsIntent.AllowTyping("t1", false), events.last())

            // The viewer's side: the tab says whether typing goes through.
            val remote = RemoteTerminal("desktop", "Desktop", "r1", "build", 100, 30, input = true)
            state = TerminalsState(sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(remote)), viewing = remote)
            onNodeWithText("You can type").assertExists()
            onNodeWithText("Encrypted   ·   Connected   ·   Typing on Desktop").assertExists()
            state = state.copy(sharing = state.sharing.copy(typingNotice = "That paste is over 256 KB, so none of it was typed."))
            onNodeWithText("Typing on Desktop   ·   That paste is over 256 KB, so none of it was typed.", substring = true).assertExists()
            val viewOnly = remote.copy(input = false)
            state = TerminalsState(sharing = TerminalSharingStatus(true, RelayState.ONLINE, remote = listOf(viewOnly)), viewing = viewOnly)
            onNodeWithText("View only").assertExists()
            onNodeWithText("Viewing Desktop", substring = true).assertExists()
        }

    private val pixel = DeviceScreen("emulator-5554", "Pixel_10_Pro", 1000, 2000, true)

    private fun pane(vararg screens: DeviceScreen, layout: PaneLayout = PaneLayout.SIDE) =
        EmulatorPaneState(
            offered = true,
            open = true,
            layout = layout,
            screens = screens.toList(),
            selected = screens.firstOrNull()?.id,
            tools = ScreenToolStatus(true, "adb found"),
        )

    @org.junit.Test(timeout = 30000)
    fun closingEitherSplitReturnsAllSpaceWithoutRecreatingTheTerminal() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            var state by mutableStateOf(TerminalsState(sessions(1), "t1", pane = pane(pixel).copy(open = false)))
            var mounts = 0
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(state, {}, surface = { _, modifier ->
                        DisposableEffect(Unit) {
                            mounts++
                            onDispose {}
                        }
                        Text("live terminal", modifier)
                    })
                }
            }
            fun bounds() = onNodeWithText("live terminal").fetchSemanticsNode().boundsInRoot
            val full = bounds()
            for (layout in listOf(PaneLayout.SIDE, PaneLayout.STACKED)) {
                state = state.copy(pane = pane(pixel, layout = layout))
                waitForIdle()
                if (layout == PaneLayout.SIDE) assertTrue(bounds().width < full.width)
                else assertTrue(bounds().height < full.height)
                state = state.copy(pane = state.pane.copy(open = false))
                waitForIdle()
                assertEquals(full, bounds())
                assertEquals(1, mounts)
            }
        }

    @org.junit.Test(timeout = 30000)
    fun openingAnotherAppKeepsTheRemoteTerminalAtItsOriginalSize() =
        runDesktopComposeUiTest(width = 1320, height = 840) {
            val remote = RemoteTerminal("pc", "PC", "r1", "Shell", 120, 40)
            val app = RemoteScreen("pc", "PC", "app-1", "Telegram", 1024, 768, false)
            var pane by mutableStateOf(EmulatorPaneState(remote = listOf(app)))
            setContent {
                TerminalsScreen(
                    TerminalsState(viewing = remote, pane = pane), {}, { _, _ -> },
                    remoteSurface = { _, modifier -> Text("Remote shell", modifier) },
                    embedded = true,
                )
            }
            fun bounds() = onNodeWithText("Remote shell").fetchSemanticsNode().boundsInRoot
            val original = bounds()
            pane = pane.copy(windows = listOf(remoteKey(app)))
            onNodeWithTag("show-window-${remoteKey(app)}").assertExists()
            assertEquals(original, bounds())
            pane = pane.copy(windows = emptyList())
            assertEquals(original, bounds())
        }

    @org.junit.Test(timeout = 30000)
    fun savedDevicesUseTheSelectedComputerAndExplicitHeadlessOption() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val events = mutableListOf<TerminalsIntent>()
            val state = TerminalsState(
                sharing = TerminalSharingStatus(emulatorHosts = mapOf("pc" to "Workstation")),
                pane = pane().copy(tiled = true, catalog = AvdCatalog("pc", listOf("Pixel_9"))),
            )
            setContent { TerminalsScreen(state, { events += it }, { _, _ -> }) }
            onNodeWithText("Run on Workstation", substring = true).assertExists()
            onNodeWithText("Start").performClick()
            assertEquals(TerminalsIntent.StartAvd("pc", "Pixel_9", false), events.last())
            onNodeWithContentDescription("Start options for Pixel_9").performClick()
            onNodeWithText("Start headless").performClick()
            assertEquals(TerminalsIntent.StartAvd("pc", "Pixel_9", true), events.last())
        }

    @org.junit.Test(timeout = 30000)
    fun filesOpenWithoutATerminalAndKeepTheTransferInboxReachable() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            var state by mutableStateOf(ActivityState(loading = false))
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false), state, {}, {
                    if (it is ActivityIntent.Navigate) state = state.copy(destination = it.destination)
                }, fileBrowser = { transfers, _ ->
                    androidx.compose.material3.Button(transfers) { Text("Open transfers") }
                })
            }
            onNodeWithTag("navigation-FILES").assertIsDisplayed().performClick()
            onNodeWithText("Open transfers").assertIsDisplayed().performClick()
            onNodeWithText("Send a file").assertIsDisplayed()
            onNodeWithTag("navigation-FILES").performClick()
            onNodeWithText("Open transfers").assertIsDisplayed()
            onNodeWithTag("navigation-INBOX").performClick()
            onNodeWithText("New message").assertIsDisplayed()
            state = state.copy(hidden = setOf(WorkspaceDestination.INBOX), destination = WorkspaceDestination.TASKS)
            onNodeWithTag("navigation-FILES").assertDoesNotExist()
        }

    @org.junit.Test(timeout = 30000)
    fun workspaceListsNewSharesBeforeOpeningTerminalsAndRemovesWithdrawnApps() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val app = RemoteScreen("pc", "PC", "app-1", "Telegram", 1024, 768, false)
            val key = remoteKey(app)
            var pane by mutableStateOf(EmulatorPaneState())
            val events = mutableListOf<TerminalsIntent>()
            val raised = mutableListOf<String>()
            setContent {
                DesktopWorkspaceScreen(TaskBoardState(loading = false), ActivityState(loading = false), {}, {},
                    terminals = TerminalsState(pane = pane), onTerminals = events::add,
                    showEmulatorWindow = { raised += it })
            }
            onNodeWithText("SHARED APPS").assertDoesNotExist()
            pane = pane.copy(remote = listOf(app))
            onNodeWithTag("workspace-app-$key").assertIsDisplayed().performClick()
            assertEquals(TerminalsIntent.DetachScreen(key), events.single())
            pane = pane.copy(windows = listOf(key))
            onNodeWithTag("workspace-app-$key").performClick()
            assertEquals(key, raised.single())
            pane = EmulatorPaneState()
            onNodeWithText("SHARED APPS").assertDoesNotExist()
        }

    @org.junit.Test(timeout = 30000)
    fun sharedAppOpensAndRaisesWithoutReplacingEitherEmulator() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val app = RemoteScreen("pc", "PC", "app-1", "Telegram", 1024, 768, false)
            val key = remoteKey(app)
            var devices by mutableStateOf(pane(pixel, DeviceScreen("emulator-5556", "Tablet", 1080, 2400, true))
                .copy(tiled = true, remote = listOf(app)))
            val events = mutableListOf<TerminalsIntent>()
            val raised = mutableListOf<String>()
            setContent {
                TerminalsScreen(TerminalsState(pane = devices), events::add, { _, _ -> },
                    showEmulatorWindow = { raised += it })
            }
            onNodeWithText("Telegram").assertIsDisplayed()
            onNodeWithTag("show-window-$key").performClick()
            assertEquals(TerminalsIntent.DetachScreen(key), events.single())
            devices = devices.copy(windows = listOf(key))
            onNodeWithTag("show-window-$key").performClick()
            assertEquals(key, raised.single())
            onAllNodesWithTag("emulator-screen").assertCountEquals(2)
        }

    @org.junit.Test(timeout = 30000)
    fun tiledEmulatorsUseIndependentInputAndReturnToSplit() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            var state by mutableStateOf(TerminalsState(sessions(1), "t1",
                canShareWindow = true, filesAvailable = true,
                sharing = TerminalSharingStatus(relay = RelayState.ONLINE,
                    remote = listOf(RemoteTerminal("mac", "MacBook Air", "one", "Build", 80, 24))),
                pane = pane(pixel, DeviceScreen("emulator-5556", "Tablet", 1080, 2400, true))))
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                TerminalsScreen(state, {
                    events += it
                    if (it is TerminalsIntent.TileScreens) state = state.copy(pane = state.pane.copy(tiled = it.enabled))
                }, { _, _ -> Text("Live shell") }, emulatorPicture = { screen, modifier, _ -> Text(screen.key, modifier) })
            }
            onNodeWithText("Device view").performClick()
            onNodeWithText("Live shell").assertDoesNotExist()
            onNodeWithContentDescription("Detach Tablet").assertExists()
            onNodeWithContentDescription("Options for Tablet").performClick()
            onNodeWithText("Volume +").performClick()
            assertEquals(TerminalsIntent.ScreenEvent(ScreenInput.Key(ScreenKey.VOLUME_UP), "emulator-5556"), events.last())
            onNodeWithTag("emulator-tiles").assertIsDisplayed()
            java.io.File("build/reports/screens-terminals-tiles.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!.bytes
                )
            }
            val first = onNodeWithText("emulator-5554").fetchSemanticsNode().boundsInRoot
            val second = onNodeWithText("emulator-5556").fetchSemanticsNode().boundsInRoot
            assertTrue(first.right <= second.left)
            onAllNodesWithText("Home")[1].performClick()
            assertEquals(TerminalsIntent.ScreenEvent(ScreenInput.Key(ScreenKey.HOME), "emulator-5556"), events.last())
            onNodeWithContentDescription("Options for Tablet").performClick()
            onNodeWithText("Stop emulator").performClick()
            onNodeWithText("Cancel").performClick()
            assertTrue(events.none { it is TerminalsIntent.StopAvd })
            onNodeWithContentDescription("Options for Tablet").performClick()
            onNodeWithText("Stop emulator").performClick()
            onNodeWithTag("confirm-stop-emulator").performClick()
            assertEquals(TerminalsIntent.StopAvd("emulator-5556", "Tablet"), events.last())
            onNodeWithContentDescription("Saved devices").performClick()
            assertEquals(TerminalsIntent.ListAvds(null), events.last())
            onNodeWithText("Split").performClick()
            onNodeWithText("Live shell").assertIsDisplayed()
        }

    @org.junit.Test(timeout = 30000)
    fun theEmulatorPaneSitsBesideTheTerminalAndTurnsThePointerIntoInput() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            var state by mutableStateOf(TerminalsState(sessions(1), "t1", pane = EmulatorPaneState(offered = true)))
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(
                        state,
                        { events += it },
                        surface = { session, modifier -> Text("surface ${session.id}", modifier) },
                        emulatorPicture = { screen, modifier, onSize ->
                            // The second emulator reports a picture turned on its side.
                            if (screen.key == "emulator-5556") androidx.compose.runtime.SideEffect { onSize(1000, 2000) }
                            Text("picture ${screen.key}", modifier)
                        },
                    )
                }
            }
            // Closed: only the switch is there.
            onNodeWithTag("emulator-pane").assertDoesNotExist()
            onNodeWithTag("emulator-toggle").performClick()
            assertEquals(TerminalsIntent.TileScreens(true), events.single())

            state = state.copy(pane = pane(pixel, DeviceScreen("emulator-5556", "Tablet", 2000, 1000, true)))
            waitForIdle()
            // Both are shown, the terminal to the left of the emulator, and they do not overlap.
            val terminal = onNodeWithText("surface t1").fetchSemanticsNode().boundsInRoot
            val emulator = onNodeWithTag("emulator-pane").fetchSemanticsNode().boundsInRoot
            assertTrue(terminal.right <= emulator.left, "$terminal $emulator")
            onNodeWithText("This computer · Pixel_10_Pro").assertExists()
            onNodeWithText("picture emulator-5554").assertExists()
            // The picture keeps the emulator's shape.
            val screen = onNodeWithTag("emulator-screen").fetchSemanticsNode().boundsInRoot
            assertEquals(0.5f, screen.width / screen.height, 0.02f)
            java.io.File("build/reports/screens-terminals-emulator.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }

            events.clear()
            onNodeWithTag("emulator-screen").performMouseInput {
                moveTo(center)
                press()
                moveTo(androidx.compose.ui.geometry.Offset(center.x, height * 0.25f))
                release()
            }
            val touches = events.filterIsInstance<TerminalsIntent.ScreenEvent>().map { it.event as ScreenInput.Touch }
            assertEquals(TouchPhase.DOWN, touches.first().phase)
            assertEquals(0.5f, touches.first().x, 0.03f)
            assertEquals(0.5f, touches.first().y, 0.03f)
            assertEquals(TouchPhase.UP, touches.last().phase)
            assertEquals(0.25f, touches.last().y, 0.03f)
            // In between, only movements, and none before the touch began or after it ended.
            assertTrue(touches.drop(1).dropLast(1).all { it.phase == TouchPhase.MOVE })

            // The wheel is passed on as a wheel, with where the pointer is; turns are gathered
            // for a moment and sent together.
            events.clear()
            onNodeWithTag("emulator-screen").performMouseInput {
                moveTo(center)
                scroll(1f)
                scroll(2f)
            }
            mainClock.advanceTimeBy(400)
            waitForIdle()
            val wheel = events.filterIsInstance<TerminalsIntent.ScreenEvent>().map { it.event }
            assertTrue(wheel.all { it is ScreenInput.Scroll }, wheel.toString())
            assertEquals(3f, wheel.filterIsInstance<ScreenInput.Scroll>().map { it.down }.sum())
            val first = wheel.first() as ScreenInput.Scroll
            assertEquals(0.5f, first.x, 0.03f)
            assertEquals(0.5f, first.y, 0.03f)
            assertEquals(0f, first.right)

            events.clear()
            onNodeWithText("Home").performClick()
            onNodeWithText("Show Tablet").performClick()
            onNodeWithText("Stack").performClick()
            assertEquals(
                listOf(
                    TerminalsIntent.ScreenEvent(ScreenInput.Key(ScreenKey.HOME)),
                    TerminalsIntent.ChooseScreen("emulator-5556"),
                    TerminalsIntent.ArrangePane(PaneLayout.STACKED),
                ),
                events.toList(),
            )

            // A picture of another shape than the listed size decides the shape of the box.
            state = state.copy(pane = pane(DeviceScreen("emulator-5556", "Tablet", 2000, 1000, true)))
            waitForIdle()
            val turned = onNodeWithTag("emulator-screen").fetchSemanticsNode().boundsInRoot
            assertEquals(0.5f, turned.width / turned.height, 0.02f)
            onNodeWithText("picture emulator-5554").assertDoesNotExist()

            // Stacked: the terminal above the emulator.
            state = state.copy(pane = pane(pixel, layout = PaneLayout.STACKED))
            waitForIdle()
            assertTrue(
                onNodeWithText("surface t1").fetchSemanticsNode().boundsInRoot.bottom <=
                    onNodeWithTag("emulator-pane").fetchSemanticsNode().boundsInRoot.top
            )
            onNodeWithText("Side by side").assertExists()
        }

    @org.junit.Test(timeout = 30000)
    fun theEmulatorPaneSaysWhatIsMissingAndTakesTurnsInANarrowWindow() =
        runDesktopComposeUiTest(width = 520, height = 800) {
            var state by
                mutableStateOf(
                    TerminalsState(
                        sessions(1),
                        "t1",
                        pane = EmulatorPaneState(offered = true, open = true, tools = ScreenToolStatus(false, "Android tools were not found.")),
                    )
                )
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(state, {}, surface = { session, modifier -> Text("surface ${session.id}", modifier) })
                }
            }
            onNodeWithText("Android tools were not found.").assertExists()
            // Too narrow for both: one at a time.
            onNodeWithText("surface t1").assertDoesNotExist()
            onNodeWithText("Terminal").performClick()
            onNodeWithText("surface t1").assertExists()
            onNodeWithTag("emulator-pane").assertDoesNotExist()
            onNodeWithText("Emulator screen").performClick()

            state = state.copy(pane = state.pane.copy(tools = ScreenToolStatus(true, "adb found")))
            waitForIdle()
            onNodeWithText("No Android emulator is running", substring = true).assertExists()
            state = state.copy(pane = state.pane.copy(looking = true))
            waitForIdle()
            onNodeWithText("Looking for Android emulators…").assertExists()
            onNodeWithText("No Android emulator is running", substring = true).assertDoesNotExist()
            state = state.copy(pane = state.pane.copy(looking = false))
            waitForIdle()
            onNodeWithText("A phone attached to the computer is never shown", substring = true).assertExists()
        }

    @org.junit.Test
    fun keysForTheEmulatorAreNamedKeysOrPrintableCharacters() {
        fun key(key: androidx.compose.ui.input.key.Key, code: Int = 0, modified: Boolean = false) =
            keyInput(key, code, modified)
        assertEquals(ScreenInput.Key(ScreenKey.ENTER), key(androidx.compose.ui.input.key.Key.Enter, 10))
        assertEquals(ScreenInput.Key(ScreenKey.DELETE), key(androidx.compose.ui.input.key.Key.Backspace, 8))
        assertEquals(ScreenInput.Key(ScreenKey.BACK), key(androidx.compose.ui.input.key.Key.Escape, 27))
        assertEquals(ScreenInput.Key(ScreenKey.LEFT), key(androidx.compose.ui.input.key.Key.DirectionLeft))
        assertEquals(ScreenInput.Text("a"), key(androidx.compose.ui.input.key.Key.A, 'a'.code))
        assertEquals(ScreenInput.Text(" "), key(androidx.compose.ui.input.key.Key.Spacebar, ' '.code))
        // A shortcut stays with the application; what the emulator cannot type is not sent.
        assertNull(key(androidx.compose.ui.input.key.Key.C, 'c'.code, modified = true))
        assertNull(key(androidx.compose.ui.input.key.Key.ShiftLeft, 0))
        assertNull(key(androidx.compose.ui.input.key.Key.A, 'я'.code))
        assertNull(key(androidx.compose.ui.input.key.Key.Tab, 9))
    }

    @org.junit.Test(timeout = 30000)
    fun anEmulatorOfAnotherDeviceIsShownViewOnlyUntilThatDeviceAllowsControl() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val mac = RemoteScreen("mac-1", "Mac", "emulator-5554", "Pixel_10_Pro", 1000, 2000, control = false)
            var state by
                mutableStateOf(
                    TerminalsState(
                        sessions(1),
                        "t1",
                        pane = pane(pixel).copy(remote = listOf(mac), selected = remoteKey(mac), sharing = true),
                    )
                )
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(
                        state,
                        { events += it },
                        surface = { session, modifier -> Text("surface ${session.id}", modifier) },
                        emulatorPicture = { screen, modifier, _ -> Text("picture ${screen.key}", modifier) },
                    )
                }
            }
            // Named by the device it runs on, marked view-only, and told apart from this computer's own.
            onNodeWithText("Mac · Pixel_10_Pro").assertExists()
            onNodeWithText("View only").assertExists()
            onNodeWithText("picture remote:mac-1:emulator-5554").assertExists()
            onNodeWithText("Show This computer: Pixel_10_Pro").assertExists()
            onNodeWithText("View only: Mac does not let other devices control this emulator.").assertExists()
            // Nothing done here is sent: not a click on the picture, not a key button.
            onNodeWithTag("emulator-screen").performMouseInput { click(center) }
            onNodeWithText("Stop emulator").assertDoesNotExist()
            onNodeWithText("Home").assertIsNotEnabled()
            assertTrue(events.none { it is TerminalsIntent.ScreenEvent }, events.toString())

            // The other device allows control: the same pane takes the pointer and the buttons.
            state = state.copy(pane = state.pane.copy(remote = listOf(mac.copy(control = true))))
            waitForIdle()
            onNodeWithText("View only").assertDoesNotExist()
            onNodeWithTag("emulator-screen").performMouseInput { click(center) }
            onNodeWithText("Home").assertIsEnabled().performClick()
            val sent = events.filterIsInstance<TerminalsIntent.ScreenEvent>().map { it.event }
            assertEquals(ScreenInput.Key(ScreenKey.HOME), sent.last())
            assertEquals(listOf(TouchPhase.DOWN, TouchPhase.UP), sent.filterIsInstance<ScreenInput.Touch>().map { it.phase })

            // Choosing this computer's own emulator names it by its key.
            onNodeWithText("Show This computer: Pixel_10_Pro").performClick()
            assertEquals(TerminalsIntent.ChooseScreen("emulator-5554"), events.last())
        }

    @org.junit.Test(timeout = 30000)
    fun anEmulatorIsSentToAWindowAndThePaneOffersOnlyWhatItStillHas() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val tablet = DeviceScreen("emulator-5556", "Tablet", 2000, 1000, true)
            var state by mutableStateOf(TerminalsState(sessions(1), "t1", pane = pane(pixel, tablet)))
            val raised = mutableListOf<String>()
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(
                        state,
                        { events += it },
                        surface = { session, modifier -> Text("surface ${session.id}", modifier) },
                        showEmulatorWindow = { raised += it },
                        emulatorPicture = { screen, modifier, _ -> Text("picture ${screen.key}", modifier) },
                    )
                }
            }
            onNodeWithText("Show Tablet").assertExists()
            onNodeWithText("Open in a window").performClick()
            assertEquals(TerminalsIntent.DetachScreen("emulator-5554"), events.single())

            // In a window: the pane shows the other one and no longer offers the first.
            state = state.copy(pane = state.pane.copy(windows = listOf("emulator-5554"), selected = "emulator-5556"))
            waitForIdle()
            onNodeWithText("This computer · Tablet").assertExists()
            onNodeWithText("Show Pixel_10_Pro").assertDoesNotExist()
            onNodeWithText("picture emulator-5554").assertDoesNotExist()

            onNodeWithTag("show-window-emulator-5554").performClick()
            assertEquals(listOf("emulator-5554"), raised)
            onNodeWithText("Open in a window").performClick()
            assertEquals(TerminalsIntent.DetachScreen("emulator-5556"), events.last())

            // Detaching the second closes the pane. Both windows remain reachable by key.
            state = state.copy(pane = state.pane.copy(open = false, windows = listOf("emulator-5554", "emulator-5556")))
            waitForIdle()
            onNodeWithTag("emulator-pane").assertDoesNotExist()
            onNodeWithTag("show-window-emulator-5556").performClick()
            onNodeWithTag("show-window-emulator-5554").performClick()
            assertEquals(listOf("emulator-5554", "emulator-5556", "emulator-5554"), raised)
            onNodeWithTag("return-window-emulator-5554").performClick()
            assertEquals(TerminalsIntent.AttachScreen("emulator-5554"), events.last())

            // Both in windows: the pane says where they are instead of that none is running.
            state = state.copy(pane = state.pane.copy(open = true, windows = listOf("emulator-5554", "emulator-5556")))
            waitForIdle()
            onNodeWithText("Every emulator is in its own window.", substring = true).assertExists()
            onNodeWithText("Open in a window").assertDoesNotExist()
            onNodeWithText("No Android emulator is running", substring = true).assertDoesNotExist()
        }

    @org.junit.Test(timeout = 30000)
    fun sameNamedRemoteWindowsAreAddressedIndividuallyWhenThePaneIsClosed() =
        runDesktopComposeUiTest(width = 1150, height = 800) {
            val first = RemoteScreen("pc", "PC", "emulator-5554", "Pixel", 1080, 2400, control = true)
            val second = first.copy(id = "emulator-5556")
            val keys = listOf(remoteKey(first), remoteKey(second))
            var pane by mutableStateOf(
                EmulatorPaneState(offered = true, remote = listOf(first, second), windows = keys)
            )
            val raised = mutableListOf<String>()
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    TerminalsScreen(
                        TerminalsState(pane = pane), { events += it }, surface = { _, _ -> },
                        showEmulatorWindow = { raised += it },
                    )
                }
            }
            onNodeWithText("Show 2 · Pixel · PC").performClick()
            onNodeWithText("Show 1 · Pixel · PC").performClick()
            assertEquals(keys.reversed(), raised)
            onNodeWithTag("return-window-${keys.first()}").performClick()
            assertEquals(TerminalsIntent.AttachScreen(keys.first()), events.single())
            // The session keeps the keys through a disconnect but has no frames to focus.
            pane = pane.copy(remote = emptyList())
            waitForIdle()
            onNodeWithText("Open windows").assertDoesNotExist()
            pane = pane.copy(remote = listOf(second, first))
            waitForIdle()
            onNodeWithText("Show 1 · Pixel · PC").performClick()
            assertEquals(keys.first(), raised.last())
        }

    @org.junit.Test(timeout = 30000)
    fun theWindowOfAnEmulatorHasItsPictureItsKeysAndTheWayBack() =
        runDesktopComposeUiTest(width = 500, height = 900) {
            var screen by mutableStateOf(PaneScreen("emulator-5554", "Pixel_10_Pro", 1000, 2000))
            var top by mutableStateOf(false)
            val events = mutableListOf<ScreenInput>()
            var stopped = 0
            var attached = 0
            setContent {
                WorkspaceTheme {
                    EmulatorWindowContent(
                        screen,
                        picture = { shown, modifier, _ -> Text("picture ${shown.key}", modifier) },
                        top = top,
                        onEvent = { events += it },
                        onTop = { top = it },
                        onAttach = { attached++ },
                        onStop = { stopped++ },
                    )
                }
            }
            onNodeWithText("picture emulator-5554").assertExists()
            // The picture keeps the emulator's shape and takes most of the window's height.
            val picture = onNodeWithTag("emulator-screen").fetchSemanticsNode().boundsInRoot
            assertEquals(0.5f, picture.width / picture.height, 0.02f)
            assertTrue(picture.height > 600f, picture.toString())

            onNodeWithTag("emulator-screen").performMouseInput { click(center) }
            assertEquals(listOf(TouchPhase.DOWN, TouchPhase.UP), events.filterIsInstance<ScreenInput.Touch>().map { it.phase })
            events.clear()
            listOf("Back", "Home", "Recents", "Power", "Volume −", "Volume +").forEach { onNodeWithText(it).performClick() }
            assertEquals(
                listOf(ScreenKey.BACK, ScreenKey.HOME, ScreenKey.RECENTS, ScreenKey.POWER, ScreenKey.VOLUME_DOWN, ScreenKey.VOLUME_UP)
                    .map { ScreenInput.Key(it) },
                events.toList(),
            )

            onNodeWithText("Stop emulator").performClick()
            onNodeWithTag("confirm-stop-emulator").performClick()
            assertEquals(1, stopped)
            onNodeWithText("Keep on top").performClick()
            assertTrue(top)
            onNodeWithText("Kept on top: stop").performClick()
            assertFalse(top)
            onNodeWithText("Back to the pane").performClick()
            assertEquals(1, attached)

            // Another device's emulator that may only be watched: nothing is sent from the window.
            events.clear()
            screen = screen.copy(owner = "Mac", control = false)
            waitForIdle()
            onNodeWithText("View only").assertExists()
            onNodeWithText("Home").assertIsNotEnabled()
            onNodeWithTag("emulator-screen").performMouseInput { click(center) }
            assertTrue(events.isEmpty(), events.toString())
        }

    @org.junit.Test(timeout = 30000)
    fun whoWatchesThisComputersEmulatorIsShownWhateverElseIsOpen() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            var state by mutableStateOf(TerminalsState(sessions(1), "t1", pane = EmulatorPaneState(offered = true, sharing = true)))
            setContent {
                WorkspaceTheme { TerminalsScreen(state, {}, surface = { session, modifier -> Text("surface ${session.id}", modifier) }) }
            }
            onNodeWithTag("emulator-watched").assertDoesNotExist()
            // The pane is closed; the line is there all the same.
            state = state.copy(pane = state.pane.copy(offer = true, watched = mapOf("emulator-5554" to listOf("Mac"))))
            waitForIdle()
            onNodeWithText("An Android emulator of this computer is shown to Mac, view only. Switch it off in Settings, Privacy.").assertExists()
            state = state.copy(pane = pane(pixel).copy(offer = true, control = true, sharing = true, watched = mapOf("emulator-5554" to listOf("Mac", "Phone"))))
            waitForIdle()
            onNodeWithText("is shown to Mac, Phone, which can control it.", substring = true).assertExists()
            // In the pane too, at the emulator it is about.
            onNodeWithText("Shown to Mac, Phone now, which can control it.").assertExists()
        }
}
