package app.ultima.presentation

import app.ultima.domain.*
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class TerminalsPresenterTest {
    @Test
    fun projectListWaitsForTheRequestedComputerDuringDirectoryRecovery() = runBlocking {
        val base = Sharing(listOf(PairedDevice("pc", "PC", false)))
        var requests = 0
        val relay = object : TerminalSharing by base {
            override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
                assertEquals("pc", deviceId)
                assertEquals(ProjectOp.LIST, request.op)
                requests++
                return ProjectPage(emptyList())
            }
        }
        val presenter = TerminalsPresenter(Host(), relay)
        val listing = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            presenter.handle(TerminalsIntent.Project("pc", ProjectRequest(ProjectOp.LIST)))
        }
        base.starters = listOf(RemoteStarter("other", "Other", false))
        assertEquals(0, requests)
        base.starters = listOf(RemoteStarter("pc", "PC", false))
        withTimeout(2000) { listing.join() }
        assertEquals(1, requests)
        assertNull(presenter.state.value.error)
    }

    @Test
    fun overviewSurvivesATimeoutButAcceptsAnAuthoritativeEmptyResponse() = runBlocking {
        val project = ProjectRow("10000000-0000-0000-0000-000000000001", "App", "main")
        val chat = ProjectChatActivity(project.id, "10000000-0000-0000-0000-000000000002", ChatPhase.OPEN, null)
        var calls = 0
        val host = object : TerminalHost by Host() {
            override suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean) =
                ProjectPage(listOf(project))
            override fun projectActivity(): List<ProjectChatActivity> = when (++calls) {
                1 -> listOf(chat)
                2 -> throw SyncFailure("Temporary failure")
                else -> emptyList()
            }
        }
        val presenter = TerminalsPresenter(host, null)
        val running = launch { presenter.run() }
        try {
            presenter.handle(TerminalsIntent.Project(null, ProjectRequest(ProjectOp.LIST)))
            withTimeout(3500) {
                presenter.state.first { it.projectActivity == listOf(chat) }
                val stale = presenter.state.first { it.projectActivityStatus == ProjectActivityStatus.STALE }
                assertEquals(listOf(chat), stale.projectActivity)
                presenter.state.first { it.projectActivityStatus == ProjectActivityStatus.CURRENT && it.projectActivity.isEmpty() }
                assertEquals(3, calls)
            }
        } finally { running.cancelAndJoin() }
    }

    @Test
    fun deniedOverviewClearsCachedChatsAndRefreshRestartsPolling() = runBlocking {
        val project = ProjectRow("10000000-0000-0000-0000-000000000001", "App", "main")
        val chat = ProjectChatActivity(project.id, "10000000-0000-0000-0000-000000000002", ChatPhase.OPEN, null)
        var calls = 0
        val host = object : TerminalHost by Host() {
            override suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean) =
                ProjectPage(listOf(project))
            override fun projectActivity(): List<ProjectChatActivity> {
                if (++calls == 2) throw SyncFailure("Denied", accessDenied = true)
                return listOf(chat)
            }
        }
        val presenter = TerminalsPresenter(host, null)
        val running = launch { presenter.run() }
        val list = TerminalsIntent.Project(null, ProjectRequest(ProjectOp.LIST))
        try {
            withTimeout(3500) {
                presenter.handle(list)
                presenter.state.first { it.projectActivity == listOf(chat) }
                val denied = presenter.state.first { it.projectActivityStatus == ProjectActivityStatus.DENIED }
                assertTrue(denied.projectActivity.isEmpty())
                presenter.handle(list)
                presenter.state.first { it.projectActivity == listOf(chat) }
                assertEquals(3, calls)
            }
        } finally { running.cancelAndJoin() }
    }

    @Test
    fun returningHostClearsOnlyItsOwnOfflineError() = runBlocking {
        val sharing = Sharing(emptyList())
        val presenter = TerminalsPresenter(Host(), sharing)
        val job = launch { presenter.run() }
        try {
            presenter.handle(TerminalsIntent.Project("pc", ProjectRequest(ProjectOp.LIST)))
            assertContains(presenter.state.value.error.orEmpty(), "offline")
            sharing.starters = listOf(RemoteStarter("other", "Other", false))
            withTimeout(3000) { presenter.state.first { it.sharing.starters == sharing.starters } }
            assertNotNull(presenter.state.value.error)
            sharing.starters = listOf(RemoteStarter("pc", "PC", true))
            withTimeout(3000) { presenter.state.first { it.sharing.starters == sharing.starters } }
            assertNull(presenter.state.value.error)
        } finally { job.cancelAndJoin() }
    }

    private class Host : TerminalHost {
        private val listed = MutableStateFlow(emptyList<TerminalSession>())
        override val sessions = listed.asStateFlow()
        val open
            get() = listed.value
        var failStart = false

        override suspend fun start(): String {
            if (failStart) error("no pty")
            val id = "t${open.size + 1}"
            listed.update { it + TerminalSession(id, "Terminal ${open.size + 1}", 80, 24, true) }
            return id
        }

        override suspend fun close(id: String) {
            listed.update { all -> all.filterNot { it.id == id } }
        }

        override suspend fun rename(id: String, title: String?) {
            listed.update { all ->
                all.map { if (it.id == id) it.copy(title = title?.ifBlank { null } ?: "shell title") else it }
            }
        }

        override fun io(id: String): TerminalIo? = null

        override suspend fun closeAll() {
            listed.value = emptyList()
        }
    }

    @Test
    fun localProjectOverviewKeepsSessionsAndGitWhenCodexIsMissing() = runBlocking {
        val project = "10000000-0000-0000-0000-000000000001"
        val shell = ProjectRow("t1", "Terminal 1", "shell")
        val host = object : TerminalHost by Host() {
            override suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean): ProjectPage {
                assertFalse(remote)
                assertEquals(project, request.id)
                return when (request.op) {
                    ProjectOp.GIT_STATUS -> ProjectGitReport("main", "Clean").page(project)
                    ProjectOp.SESSIONS -> ProjectPage(listOf(shell))
                    ProjectOp.CHATS -> throw SyncFailure("Codex is not installed")
                    else -> error("Overview must be read only")
                }
            }
        }
        val presenter = TerminalsPresenter(host)
        presenter.handle(TerminalsIntent.Project(null, ProjectRequest(ProjectOp.OVERVIEW, project)))
        val state = presenter.state.value
        assertNull(state.error)
        assertEquals("Clean", state.gitReports[null to project]?.summary)
        assertEquals(listOf(shell), state.projectSessions[null to project]?.rows)
        assertNull(state.chats[null to project])
    }

    @Test
    fun remoteProjectOverviewSeparatesSharedSessionsFromSavedChats() {
        val project = "10000000-0000-0000-0000-000000000001"
        val chat = ProjectRow("20000000-0000-0000-0000-000000000002", "Project chat", "100")
        val session = ProjectRow("30000000-0000-0000-0000-000000000003", "Codex", chat.id)
        val marker = ProjectRow(ProjectRequest.ROOT, "CHATS", "available")
        val status = ProjectRow(project, "main", "- Clean")
        val page = ProjectPage(listOf(status, session, marker, chat), more = true)
        val result = ProjectOverview.read(ProjectPage.decode(page.encode()), project)
        assertEquals("main", result.git.title)
        assertEquals(ProjectPage(listOf(session)), result.sessions)
        assertEquals(ProjectPage(listOf(chat), more = true), result.chats)
        assertFailsWith<IllegalArgumentException> { ProjectOverview.read(page, chat.id) }
        assertFailsWith<IllegalArgumentException> { ProjectOverview.read(ProjectPage(listOf(status, marker, session)), project) }
        assertFailsWith<IllegalArgumentException> { ProjectOverview.read(ProjectPage(listOf(status, session)), project) }
    }

    @Test
    fun newTerminalIsSelectedAndClosingFallsBackToTheRemainingOne() = runBlocking {
        val host = Host()
        val presenter = TerminalsPresenter(host)
        presenter.handle(TerminalsIntent.New)
        presenter.handle(TerminalsIntent.New)
        assertEquals("t2", presenter.state.value.selected)
        presenter.handle(TerminalsIntent.Select("t1"))
        presenter.handle(TerminalsIntent.Select("missing"))
        assertEquals("t1", presenter.state.value.selected)
        presenter.handle(TerminalsIntent.Close("t1"))
        assertEquals(listOf("t2"), presenter.state.value.sessions.map { it.id })
        assertEquals("t2", presenter.state.value.selected)
        assertFalse(presenter.state.value.busy)
    }

    @Test
    fun limitAndStartFailureAreReportedWithoutStartingAnything() = runBlocking {
        val host = Host()
        val presenter = TerminalsPresenter(host)
        repeat(TERMINAL_SESSION_LIMIT) { presenter.handle(TerminalsIntent.New) }
        assertFalse(presenter.state.value.canStart)
        presenter.handle(TerminalsIntent.New)
        assertEquals(TERMINAL_SESSION_LIMIT, host.open.size)
        assertContains(presenter.state.value.error.orEmpty(), "Close one first")

        presenter.handle(TerminalsIntent.Close("t1"))
        assertNull(presenter.state.value.error)
        host.failStart = true
        presenter.handle(TerminalsIntent.New)
        assertContains(presenter.state.value.error.orEmpty(), "could not be started")
        assertEquals(TERMINAL_SESSION_LIMIT - 1, presenter.state.value.sessions.size)
    }

    private class Sharing(devices: List<PairedDevice>) : TerminalSharing {
        private val state =
            MutableStateFlow(TerminalSharingStatus(true, RelayState.ONLINE, devices = devices))
        override val status = state.asStateFlow()
        var emulatorStarts = false
        override suspend fun allowEmulatorStarts(enabled: Boolean) { emulatorStarts = enabled }
        var reconnects = 0
        val shared
            get() = state.value.shares
        var devices: List<PairedDevice>
            get() = state.value.devices
            set(value) = state.update { it.copy(devices = value) }
        var remote: List<RemoteTerminal>
            get() = state.value.remote
            set(value) = state.update { it.copy(remote = value) }

        var startsEnabled = false
        var locked: Boolean
            get() = state.value.startLocked
            set(value) = state.update { it.copy(startLocked = value) }
        var starters: List<RemoteStarter>
            get() = state.value.starters
            set(value) = state.update { it.copy(starters = value) }
        var keyringAvailable = true
        override suspend fun configureStarts(preferences: TerminalPreferences, password: String?, reenable: Boolean) {
            startsEnabled = false
            if (preferences.startPassword && !keyringAvailable) throw SyncFailure("Unlock the key store.")
            if (reenable) locked = false
            startsEnabled = preferences.startNew && !locked
        }

        override suspend fun startRemote(deviceId: String, password: String): RemoteTerminal {
            if (password != "example") throw SyncFailure("Wrong password.")
            return RemoteTerminal(deviceId, "Laptop", "remote", "Terminal 1", 80, 24, input = true)
                .also { remote = listOf(it) }
        }

        override suspend fun run() = Unit

        override fun reconnectNow() {
            reconnects++
        }

        override suspend fun share(id: String, recipientDeviceIds: List<String>) {
            if (recipientDeviceIds.isEmpty()) throw SyncFailure("Pair another device first.")
            state.update { it.copy(shares = it.shares + (id to TerminalShare(recipientDeviceIds, 0))) }
        }

        override suspend fun shareWithAll(id: String) =
            share(id, devices.filterNot { it.revoked }.map { it.id })

        override suspend fun stopSharing(id: String) {
            state.update { it.copy(shares = it.shares - id) }
        }

        /** Plays a server without typing. */
        var typingAvailable = true

        override suspend fun allowTyping(id: String, allowed: Boolean) {
            val share = state.value.shares[id] ?: throw SyncFailure("This terminal is not shared.")
            if (allowed && !typingAvailable) throw SyncFailure("This server does not support typing from other devices. Update it.")
            state.update { it.copy(shares = it.shares + (id to share.copy(typing = allowed))) }
        }

        override fun view(remote: RemoteTerminal) = error("unused")
    }

    @Test
    fun newTerminalsArePrivateAndSharingUsesTheActiveDevicesAndEndsOnClose() = runBlocking {
        val sharing = Sharing(listOf(PairedDevice("laptop", "Laptop", false), PairedDevice("old", "Old", true)))
        val presenter = TerminalsPresenter(Host(), sharing)
        presenter.handle(TerminalsIntent.New)
        assertTrue(presenter.state.value.sharing.shares.isEmpty())
        presenter.handle(TerminalsIntent.Share("t1", true))
        assertEquals(listOf("laptop"), presenter.state.value.sharing.shares.getValue("t1").recipients)
        presenter.handle(TerminalsIntent.Share("t1", false))
        assertTrue(presenter.state.value.sharing.shares.isEmpty())

        presenter.handle(TerminalsIntent.Share("t1", true))
        presenter.handle(TerminalsIntent.Close("t1"))
        assertTrue(sharing.shared.isEmpty())

        presenter.handle(TerminalsIntent.New)
        sharing.devices = emptyList()
        presenter.handle(TerminalsIntent.Share(presenter.state.value.selected!!, true))
        assertEquals("Pair another device first.", presenter.state.value.error)
    }

    @Test
    fun aRemoteTerminalCanBeWatchedUntilItsOwnerStopsSharing() = runBlocking {
        val sharing = Sharing(emptyList())
        val presenter = TerminalsPresenter(Host(), sharing)
        presenter.handle(TerminalsIntent.New)
        presenter.handle(TerminalsIntent.View("laptop", "r1"))
        assertNull(presenter.state.value.viewing)

        sharing.remote = listOf(RemoteTerminal("laptop", "Laptop", "r1", "Terminal 1", 80, 24))
        presenter.handle(TerminalsIntent.Share("none", false))
        presenter.handle(TerminalsIntent.View("laptop", "r1"))
        assertEquals("r1", presenter.state.value.viewing?.id)

        // The size follows the source, and selecting a local terminal leaves the remote one.
        sharing.remote = listOf(sharing.remote.single().copy(cols = 120))
        presenter.handle(TerminalsIntent.Share("none", false))
        assertEquals(120, presenter.state.value.viewing?.cols)
        presenter.handle(TerminalsIntent.Select("t1"))
        assertNull(presenter.state.value.viewing)

        presenter.handle(TerminalsIntent.View("laptop", "r1"))
        sharing.remote = emptyList()
        presenter.handle(TerminalsIntent.Share("none", false))
        assertNull(presenter.state.value.viewing)
        assertEquals("t1", presenter.state.value.selected)
    }

    @Test
    fun shortcutsStepThroughLocalThenRemoteTabsAndCloseOnlyALocalTerminal() = runBlocking {
        val host = Host()
        val sharing = Sharing(emptyList())
        val presenter = TerminalsPresenter(host, sharing)
        presenter.handle(TerminalsIntent.Step(true))
        presenter.handle(TerminalsIntent.CloseSelected)
        assertNull(presenter.state.value.selected)

        presenter.handle(TerminalsIntent.New)
        sharing.remote = listOf(RemoteTerminal("laptop", "Laptop", "r1", "Terminal 1", 80, 24))
        presenter.handle(TerminalsIntent.New)
        assertEquals("t2", presenter.state.value.selected)

        presenter.handle(TerminalsIntent.Step(true))
        assertEquals("r1", presenter.state.value.viewing?.id)
        presenter.handle(TerminalsIntent.CloseSelected)
        assertEquals(2, host.open.size)
        presenter.handle(TerminalsIntent.Step(true))
        assertNull(presenter.state.value.viewing)
        assertEquals("t1", presenter.state.value.selected)
        presenter.handle(TerminalsIntent.Step(false))
        assertEquals("r1", presenter.state.value.viewing?.id)
        presenter.handle(TerminalsIntent.Step(false))
        assertEquals("t2", presenter.state.value.selected)

        presenter.handle(TerminalsIntent.CloseSelected)
        assertEquals(listOf("t1"), host.open.map { it.id })
        presenter.handle(TerminalsIntent.Reconnect)
        assertEquals(1, sharing.reconnects)
    }

    @Test
    fun changesArriveByThemselvesAndAWatchedTerminalStaysWhileItIsStillListed() = runBlocking {
        val host = Host()
        val sharing = Sharing(emptyList())
        val presenter = TerminalsPresenter(host, sharing)
        val running = launch { presenter.run() }
        suspend fun await(condition: (TerminalsState) -> Boolean) =
            withTimeout(5000) { presenter.state.first(condition) }

        // Nothing is asked of the presenter: the host and the sharing side push their changes.
        host.start()
        await { it.selected == "t1" }
        val remote = RemoteTerminal("laptop", "Laptop", "r1", "Terminal 1", 80, 24)
        sharing.remote = listOf(remote)
        await { it.sharing.remote.size == 1 }
        presenter.handle(TerminalsIntent.View("laptop", "r1"))
        sharing.remote = listOf(remote.copy(cols = 132))
        await { it.viewing?.cols == 132 }
        sharing.remote = emptyList()
        await { it.viewing == null }
        host.close("t1")
        await { it.sessions.isEmpty() && it.selected == null }
        running.cancelAndJoin()
    }

    private class Stored(var saved: TerminalPreferences = TerminalPreferences()) : TerminalSettings {
        var failing = false

        override suspend fun load() = saved
        var pins = emptySet<Pair<String?, String>>()
        private var chats = emptySet<Pair<String?, String>>()
        override suspend fun loadChatPins() = chats
        override suspend fun saveChatPins(pins: Set<Pair<String?, String>>) { chats = pins }
        override suspend fun loadProjectPins() = pins
        override suspend fun saveProjectPins(pins: Set<Pair<String?, String>>) {
            if (failing) error("disk full")
            this.pins = pins
        }

        override suspend fun save(preferences: TerminalPreferences) {
            if (failing) error("disk full")
            saved = preferences
        }
    }

    @Test
    fun projectPinsSurviveRestartAndFailedChangesWithoutChangingTheRemotePolicy() = runBlocking {
        val project = ProjectRow("10000000-0000-0000-0000-000000000001", "App", "main")
        val host = object : TerminalHost by Host() {
            override suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean) =
                ProjectPage(listOf(project))
        }
        val store = Stored(TerminalPreferences(shareNew = true, typeNew = true, startNew = true))
        val presenter = TerminalsPresenter(host, settings = store)
        presenter.handle(TerminalsIntent.Project(null, ProjectRequest(ProjectOp.LIST)))
        presenter.handle(TerminalsIntent.PinProject("other", project.id, true))
        assertTrue(store.pins.isEmpty())
        presenter.handle(TerminalsIntent.PinProject(null, project.id, true))
        assertEquals(setOf<Pair<String?, String>>(null to project.id), store.pins)
        assertTrue(store.saved.startNew)
        presenter.handle(TerminalsIntent.Project(null, ProjectRequest(ProjectOp.CHATS, project.id)))
        presenter.handle(TerminalsIntent.PinChat(null, project.id, "absent", true))
        assertTrue(store.loadChatPins().isEmpty())
        presenter.handle(TerminalsIntent.PinChat(null, project.id, project.id, true))
        val pinnedChats = store.loadChatPins()
        assertEquals(setOf<Pair<String?, String>>(null to project.id), pinnedChats)
        val reopened = TerminalsPresenter(host, settings = store)
        val job = launch { reopened.run() }
        withTimeout(3000) { reopened.state.first { it.projectPins == store.pins && it.chatPins == pinnedChats } }
        reopened.handle(TerminalsIntent.Project(null, ProjectRequest(ProjectOp.LIST)))
        store.failing = true
        reopened.handle(TerminalsIntent.PinProject(null, project.id, false))
        assertNotNull(reopened.state.value.error)
        assertEquals(1, reopened.state.value.projectPins.size)
        store.failing = false
        reopened.handle(TerminalsIntent.PinProject(null, project.id, false))
        assertNull(reopened.state.value.error)
        assertTrue(store.pins.isEmpty())
        job.cancelAndJoin()
    }

    @Test
    fun disconnectAllStopsIncomingSharesAndDisarmsDefaultsWithoutClosingLocalShells() = runBlocking {
        val sharing = Sharing(listOf(PairedDevice("mac", "Mac", false)))
        val host = Host()
        val store = Stored()
        val screens = ScreenStore()
        val shared = Shared()
        val presenter = TerminalsPresenter(host, sharing, store, screens = Screens(), screenSharing = shared,
            screenSettings = screens)
        presenter.handle(TerminalsIntent.ShareNew(true))
        presenter.handle(TerminalsIntent.TypeNew(true))
        presenter.handle(TerminalsIntent.StartPassword("example"))
        presenter.handle(TerminalsIntent.StartNew(true))
        repeat(2) { presenter.handle(TerminalsIntent.New) }
        presenter.handle(TerminalsIntent.OfferScreens(true))
        presenter.handle(TerminalsIntent.AllowEmulatorStarts(true))
        presenter.handle(TerminalsIntent.TerminalAppAccess(DesktopApp.TELEGRAM, AppAccess.CONTROL))
        assertEquals(2, sharing.shared.size)
        assertTrue(sharing.emulatorStarts && sharing.startsEnabled)
        presenter.handle(TerminalsIntent.DisconnectAll)
        assertTrue(sharing.shared.isEmpty())
        assertFalse(sharing.startsEnabled || sharing.emulatorStarts)
        assertFalse(store.saved.shareNew || store.saved.typeNew || store.saved.startNew)
        assertTrue(store.saved.startPassword)
        assertFalse(screens.stored.offer || screens.stored.allowStarts)
        assertTrue(screens.stored.appAccess.isEmpty())
        assertEquals(false to false, shared.allowed.last())
        assertEquals(2, host.open.size)
        presenter.handle(TerminalsIntent.New)
        assertTrue(sharing.shared.isEmpty())
    }

    @Test
    fun startsNeedBothSwitchesAndLockoutNeedsAnExplicitLocalAction() = runBlocking {
        val sharing = Sharing(emptyList())
        val stored = Stored()
        val presenter = TerminalsPresenter(Host(), sharing, stored)
        presenter.handle(TerminalsIntent.StartNew(true))
        assertFalse(stored.saved.startNew)
        presenter.handle(TerminalsIntent.ShareNew(true))
        presenter.handle(TerminalsIntent.TypeNew(true))
        presenter.handle(TerminalsIntent.StartPassword("example"))
        presenter.handle(TerminalsIntent.StartNew(true))
        assertTrue(stored.saved.startPassword)
        assertTrue(sharing.startsEnabled)
        presenter.handle(TerminalsIntent.TypeNew(false))
        assertFalse(sharing.startsEnabled)
        presenter.handle(TerminalsIntent.TypeNew(true))
        assertFalse(stored.saved.startNew)
        presenter.handle(TerminalsIntent.StartNew(true))
        presenter.handle(TerminalsIntent.ShareNew(false))
        assertFalse(sharing.startsEnabled)
        presenter.handle(TerminalsIntent.ShareNew(true))
        presenter.handle(TerminalsIntent.StartNew(true))

        sharing.locked = true
        val reopened = TerminalsPresenter(Host(), sharing, stored)
        val running = launch { reopened.run() }
        withTimeout(5000) { reopened.state.first { it.sharing.startLocked } }
        assertFalse(reopened.state.value.preferences.startNew)
        reopened.handle(TerminalsIntent.Zoom(1))
        assertTrue(sharing.locked)
        reopened.handle(TerminalsIntent.StartNew(true))
        assertTrue(sharing.startsEnabled)
        assertFalse(sharing.locked)
        running.cancelAndJoin()

        sharing.keyringAvailable = false
        val missing = TerminalsPresenter(Host(), sharing, stored)
        val retry = launch { missing.run() }
        withTimeout(5000) { missing.state.first { it.error != null } }
        assertFalse(missing.state.value.preferences.startNew)
        assertTrue(missing.state.value.preferences.startPassword)
        assertFalse(sharing.startsEnabled)
        retry.cancelAndJoin()
    }

    @Test
    fun returningToALiveRemoteTabReusesItsGrantButReconnectRenewsIt() = runBlocking {
        val project = ProjectRow("10000000-0000-0000-0000-000000000001", "App", "main")
        val chat = ProjectChatActivity(project.id, "10000000-0000-0000-0000-000000000002", ChatPhase.WORKING, null)
        val base = Sharing(emptyList()).apply { starters = listOf(RemoteStarter("pc", "PC", password = false)) }
        var opens = 0
        val relay = object : TerminalSharing by base {
            override suspend fun results(source: String, scope: String, query: String) = chat.encode()
            override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
                if (request.op == ProjectOp.LIST) return ProjectPage(listOf(project))
                assertEquals(ProjectRequest(ProjectOp.CODEX, project.id, chat.thread), request)
                opens++
                return ProjectPage(listOf(ProjectRow(project.id, chat.thread, "")))
            }
        }
        val presenter = TerminalsPresenter(Host(), relay)
        val running = launch { presenter.run() }
        try {
            presenter.handle(TerminalsIntent.Project("pc", ProjectRequest(ProjectOp.LIST)))
            withTimeout(5000) { presenter.state.first { it.projectActivity == listOf(chat) } }
            val open = TerminalsIntent.Project("pc", ProjectRequest(ProjectOp.CODEX, project.id, chat.thread))
            presenter.handle(open)
            val first = assertNotNull(presenter.state.value.nativeChat)
            presenter.handle(TerminalsIntent.CloseChat)
            presenter.handle(open)
            assertEquals(first, presenter.state.value.nativeChat)
            assertEquals(1, opens)
            presenter.handle(TerminalsIntent.Project("pc", open.request, forChat = first))
            assertEquals(2, opens)
        } finally { running.cancelAndJoin() }
    }

    @Test
    fun selectingAnotherChatTakesEffectBeforeThePreviousHostReply() = runBlocking {
        val project = "10000000-0000-0000-0000-000000000001"
        val first = "20000000-0000-0000-0000-000000000001"
        val second = "20000000-0000-0000-0000-000000000002"
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val base = Sharing(emptyList()).apply { starters = listOf(RemoteStarter("pc", "PC", password = false)) }
        val relay = object : TerminalSharing by base {
            override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
                assertEquals(first, request.argument)
                started.complete(Unit)
                release.await()
                return ProjectPage(listOf(ProjectRow(project, first, "")))
            }
        }
        val presenter = TerminalsPresenter(Host(), relay)
        fun select(thread: String) = launch {
            presenter.handle(TerminalsIntent.Project("pc", ProjectRequest(ProjectOp.CODEX, project, thread)))
        }
        val opening = select(first)
        withTimeout(2000) { started.await() }
        val preview = assertNotNull(presenter.state.value.nativeChat)
        assertEquals(first, preview.thread)
        assertNull(preview.scope)
        assertFalse(presenter.state.value.busy)
        val next = select(second)
        withTimeout(2000) { presenter.state.first { it.nativeChat?.thread == second } }
        presenter.handle(TerminalsIntent.CloseChat)
        release.complete(Unit)
        withTimeout(2000) { opening.join(); next.join() }
        assertNull(presenter.state.value.nativeChat)
        assertNull(presenter.state.value.error)
    }

    @Test
    fun chatSelectionSurvivesSlowHistoryAndCanRetryAnUnconfirmedOpen() = runBlocking {
        val project = "10000000-0000-0000-0000-000000000001"
        val thread = "20000000-0000-0000-0000-000000000002"
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        val host = object : TerminalHost by Host() {
            override suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean): ProjectPage {
                if (request.op == ProjectOp.CHATS) {
                    started.complete(Unit)
                    release.await()
                    throw SyncFailure("Old history unavailable")
                }
                if (++attempts == 1) throw SyncFailure("Chat unavailable")
                return ProjectPage(listOf(ProjectRow(project, thread, "")))
            }
        }
        val presenter = TerminalsPresenter(host)
        val history = launch { presenter.handle(TerminalsIntent.Project(null, ProjectRequest(ProjectOp.CHATS, project))) }
        withTimeout(2000) { started.await() }
        assertTrue(presenter.state.value.canNavigateProjects)
        val request = ProjectRequest(ProjectOp.CODEX, project, thread)
        val open = launch { presenter.handle(TerminalsIntent.Project(null, request)) }
        withTimeout(2000) { presenter.state.first { it.nativeChat?.thread == thread } }
        release.complete(Unit)
        history.join()
        open.join()
        assertNull(presenter.state.value.error)
        val failed = assertNotNull(presenter.state.value.nativeChat)
        assertEquals("Chat unavailable", failed.openError)
        assertNull(failed.scope)
        presenter.handle(TerminalsIntent.Project(null, request, forChat = failed))
        assertEquals(NativeChatTarget(null, project, "C:$project", thread), presenter.state.value.nativeChat)
    }

    @Test
    fun remoteTabsSwitchWithoutAnOfferWhileOverviewIsSlow() = runBlocking {
        val projects = (1..2).map { ProjectRow("10000000-0000-0000-0000-00000000000$it", "Project $it", "main") }
        val opens = projects.mapIndexed { i, project ->
            TerminalsIntent.Project("pc", ProjectRequest(ProjectOp.CODEX, project.id, "20000000-0000-0000-0000-00000000000$i"))
        }
        val base = Sharing(emptyList()).apply { starters = listOf(RemoteStarter("pc", "PC", password = false)) }
        val calls = mutableListOf<String>()
        val relay = object : TerminalSharing by base {
            override suspend fun results(source: String, scope: String, query: String): String = kotlinx.coroutines.awaitCancellation()
            override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
                if (request.op == ProjectOp.LIST) return ProjectPage(projects)
                calls += request.id
                return ProjectPage(listOf(ProjectRow(request.id, request.argument, "")))
            }
        }
        val presenter = TerminalsPresenter(Host(), relay)
        val running = launch { presenter.run() }
        try {
            presenter.handle(TerminalsIntent.Project("pc", ProjectRequest(ProjectOp.LIST)))
            opens.forEach { presenter.handle(it) }
            // The management channel is still in its 5.2-second cooldown.
            withTimeout(1000) {
                repeat(6) { i ->
                    val open = opens[i % 2]
                    presenter.handle(open)
                    assertEquals(open.request.argument, presenter.state.value.nativeChat?.thread)
                }
            }
            assertEquals(projects.map { it.id }, calls)
        } finally { running.cancelAndJoin() }
    }

    @Test
    fun reconnectRotatesOnlyTheOpenChatGrantAndIgnoresLateReplies() = runBlocking {
        val project = "10000000-0000-0000-0000-000000000001"
        val thread = "10000000-0000-0000-0000-000000000002"
        val fresh = "10000000-0000-0000-0000-000000000003"
        val base = Sharing(emptyList()).apply {
            starters = listOf(RemoteStarter("pc", "PC", password = true, remembered = true))
        }
        lateinit var presenter: TerminalsPresenter
        var calls = 0
        val relay = object : TerminalSharing by base {
            override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
                assertEquals("pc", deviceId)
                assertEquals("", password)
                assertEquals(ProjectRequest(ProjectOp.CODEX, project, thread), request)
                calls++
                if (calls == 3) presenter.handle(TerminalsIntent.CloseChat)
                return ProjectPage(listOf(ProjectRow(if (calls == 2) fresh else thread, thread, "")))
            }
        }
        presenter = TerminalsPresenter(Host(), relay)
        val request = ProjectRequest(ProjectOp.CODEX, project, thread)
        presenter.handle(TerminalsIntent.Project("pc", request))
        val old = assertNotNull(presenter.state.value.nativeChat)
        val retry = TerminalsIntent.Project("pc", request, forChat = old)
        presenter.handle(retry)
        val renewed = old.copy(scope = "C:$fresh")
        assertEquals(renewed, presenter.state.value.nativeChat)
        presenter.handle(retry)
        assertEquals(2, calls)
        presenter.handle(TerminalsIntent.Project("pc", request.copy(argument = ""), forChat = renewed))
        assertEquals(2, calls)
        presenter.handle(TerminalsIntent.Project("pc", request, forChat = renewed))
        assertEquals(3, calls)
        assertNull(presenter.state.value.nativeChat)
    }

    @Test
    fun chatResultsUseASeparateGrantAndClearItOnClose() = runBlocking {
        val project = "10000000-0000-0000-0000-000000000001"
        val thread = "10000000-0000-0000-0000-000000000002"
        val token = "10000000-0000-0000-0000-000000000003"
        val base = Sharing(emptyList()).apply {
            starters = listOf(RemoteStarter("mac", "Mac", password = false))
        }
        val requests = mutableListOf<ProjectOp>()
        val relay = object : TerminalSharing by base {
            override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
                assertEquals("mac", deviceId)
                assertEquals(project, request.id)
                requests.add(request.op)
                return ProjectPage(listOf(when (request.op) {
                    ProjectOp.CODEX -> ProjectRow(thread, thread, "")
                    ProjectOp.RESULTS -> ProjectRow(token, "Results", "")
                    else -> error("Unexpected request")
                }))
            }
        }
        val presenter = TerminalsPresenter(Host(), relay)
        presenter.handle(TerminalsIntent.Project("mac", ProjectRequest(ProjectOp.CODEX, project)))
        val target = assertNotNull(presenter.state.value.nativeChat)
        assertNull(presenter.state.value.chatResultsScope)
        val results = TerminalsIntent.Project("mac", ProjectRequest(ProjectOp.RESULTS, project), forChat = target)
        presenter.handle(results)
        assertEquals("P:$token", presenter.state.value.chatResultsScope)
        assertNull(presenter.state.value.projectResults)
        presenter.handle(TerminalsIntent.SawReply(target.copy(project = thread), token))
        assertTrue(presenter.state.value.seenReplies.isEmpty())
        presenter.handle(TerminalsIntent.SawReply(target, token))
        assertEquals(token, presenter.state.value.seenReplies["mac" to thread])
        presenter.handle(TerminalsIntent.CloseChat)
        assertNull(presenter.state.value.chatResultsScope)
        presenter.handle(results)
        assertNull(presenter.state.value.chatResultsScope)
        assertEquals(listOf(ProjectOp.CODEX, ProjectOp.RESULTS), requests)
    }

    @Test
    fun openingRemoteResultsRenewsOnlyKnownProjectsWithCurrentAccess() = runBlocking {
        val project = ProjectRow("10000000-0000-0000-0000-000000000001", "App", "main")
        val item = RemoteTerminal("mac", "Mac", "one", "Codex", 80, 24, input = true)
        val base = Sharing(emptyList()).apply {
            remote = listOf(item)
            starters = listOf(RemoteStarter("mac", "Mac", password = false))
        }
        var active = true
        var renewals = 0
        val relay = object : TerminalSharing by base {
            override suspend fun results(source: String, scope: String, query: String): String {
                assertEquals("mac", source)
                assertEquals("S:one", scope)
                assertEquals("history ${project.id}", query)
                return if (active) "active" else "renew"
            }
            override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
                assertEquals("mac", deviceId)
                assertEquals("", password)
                return when (request.op) {
                    ProjectOp.LIST -> ProjectPage(listOf(project))
                    ProjectOp.SESSIONS -> ProjectPage(listOf(ProjectRow(item.id, "Codex", "new")))
                    ProjectOp.RESULTS -> {
                        assertEquals(project.id, request.id)
                        renewals++
                        ProjectPage(listOf(ProjectRow("token", "Results", "")))
                    }
                    else -> error("Unexpected request")
                }
            }
        }
        val presenter = TerminalsPresenter(Host(), relay)
        presenter.handle(TerminalsIntent.Project("mac", ProjectRequest(ProjectOp.LIST)))
        presenter.handle(TerminalsIntent.Project("mac", ProjectRequest(ProjectOp.SESSIONS, project.id)))
        presenter.handle(TerminalsIntent.CloseProjects)
        assertEquals("", presenter.prepareResults("mac", item.id))
        assertEquals(0, renewals)
        active = false
        assertEquals("", presenter.prepareResults("other", item.id))
        base.starters = listOf(RemoteStarter("mac", "Mac", password = true))
        assertContains(presenter.prepareResults("mac", item.id), "Projects")
        assertEquals(0, renewals)
        base.starters = listOf(RemoteStarter("mac", "Mac", password = true, remembered = true))
        assertEquals("", presenter.prepareResults("mac", item.id))
        assertEquals(1, renewals)
    }

    @Test
    fun startingElsewhereSelectsTheReturnedSessionAndNeverOpensALocalOne() = runBlocking {
        val host = Host()
        val sharing = Sharing(emptyList())
        val presenter = TerminalsPresenter(host, sharing)
        presenter.handle(TerminalsIntent.StartRemote("laptop", "example"))
        assertContains(presenter.state.value.error.orEmpty(), "no longer offering")
        sharing.starters = listOf(RemoteStarter("laptop", "Laptop", password = true))
        presenter.handle(TerminalsIntent.StartRemote("laptop"))
        assertContains(presenter.state.value.error.orEmpty(), "Enter the password")
        presenter.handle(TerminalsIntent.StartRemote("laptop", "wrong"))
        assertEquals("Wrong password.", presenter.state.value.error)
        assertNull(presenter.state.value.viewing)
        presenter.handle(TerminalsIntent.StartRemote("laptop", "example"))
        assertEquals(sharing.remote.single(), presenter.state.value.viewing)
        assertNull(presenter.state.value.error)
        assertTrue(host.open.isEmpty())
    }

    @Test
    fun aNewTerminalIsSharedOnlyWhenThisDeviceChoseSoAndStartsPrivateWhenSharingIsImpossible() = runBlocking {
        val laptop = PairedDevice("laptop", "Laptop", false)
        val sharing = Sharing(listOf(laptop))
        val stored = Stored()
        val presenter = TerminalsPresenter(Host(), sharing, stored)
        presenter.handle(TerminalsIntent.New)
        assertTrue(sharing.shared.isEmpty(), "private by default")

        presenter.handle(TerminalsIntent.ShareNew(true))
        assertTrue(stored.saved.shareNew)
        assertTrue(sharing.shared.isEmpty(), "terminals already open keep their sharing")
        presenter.handle(TerminalsIntent.New)
        assertEquals(listOf("laptop"), sharing.shared.getValue("t2").recipients)

        // No other device: the terminal still starts, private and without an error.
        sharing.devices = emptyList()
        presenter.handle(TerminalsIntent.New)
        assertEquals(3, presenter.state.value.sessions.size)
        assertNull(presenter.state.value.error)
        assertFalse("t3" in sharing.shared)

        presenter.handle(TerminalsIntent.ShareNew(false))
        sharing.devices = listOf(laptop)
        presenter.handle(TerminalsIntent.New)
        assertFalse("t4" in sharing.shared)
    }

    @Test
    fun fontSizeIsLoadedSteppedWithinItsLimitsAndRememberedAndATabCanBeRenamed() = runBlocking {
        val stored = Stored(TerminalPreferences(fontSize = TERMINAL_FONT_MAX - 1))
        val host = Host()
        val presenter = TerminalsPresenter(host, null, stored)
        val running = launch { presenter.run() }
        withTimeout(5000) { presenter.state.first { it.preferences.fontSize == TERMINAL_FONT_MAX - 1 } }
        presenter.handle(TerminalsIntent.DetachWorkspace(true))
        repeat(3) { presenter.handle(TerminalsIntent.Zoom(1)) }
        assertTrue(stored.saved.detached)
        presenter.handle(TerminalsIntent.DetachWorkspace(false))
        assertFalse(stored.saved.detached)
        assertEquals(TERMINAL_FONT_MAX, presenter.state.value.preferences.fontSize)
        assertEquals(TERMINAL_FONT_MAX, stored.saved.fontSize)
        repeat(40) { presenter.handle(TerminalsIntent.Zoom(-1)) }
        assertEquals(TERMINAL_FONT_MIN, stored.saved.fontSize)
        presenter.handle(TerminalsIntent.Zoom(0))
        assertEquals(TERMINAL_FONT_DEFAULT, stored.saved.fontSize)

        // A size that cannot be stored still applies until the application closes.
        stored.failing = true
        presenter.handle(TerminalsIntent.Zoom(1))
        assertEquals(TERMINAL_FONT_DEFAULT + 1, presenter.state.value.preferences.fontSize)

        presenter.handle(TerminalsIntent.New)
        presenter.handle(TerminalsIntent.Rename("t1", "build"))
        assertEquals("build", presenter.state.value.sessions.single().title)
        presenter.handle(TerminalsIntent.Rename("t1", " "))
        assertEquals("shell title", presenter.state.value.sessions.single().title)
        running.cancelAndJoin()
    }

    private class Log : TerminalAudit {
        val entries = MutableStateFlow(emptyList<TerminalAuditEntry>())

        override suspend fun record(entry: TerminalAuditEntry) = entries.update { listOf(entry) + it }

        override suspend fun recent() = entries.value
    }

    @Test
    fun typingIsAllowedPerSharedTerminalOrForNewOnesAndTheLogIsShownWithoutContent() = runBlocking {
        val sharing = Sharing(listOf(PairedDevice("laptop", "Laptop", false)))
        val stored = Stored()
        val log = Log()
        val presenter = TerminalsPresenter(Host(), sharing, stored, log) { "at $it" }
        val running = launch { presenter.run() }

        // A private terminal cannot allow typing; a shared one starts view-only.
        presenter.handle(TerminalsIntent.New)
        presenter.handle(TerminalsIntent.AllowTyping("t1", true))
        assertEquals("This terminal is not shared.", presenter.state.value.error)
        presenter.handle(TerminalsIntent.Share("t1", true))
        assertFalse(sharing.shared.getValue("t1").typing)
        presenter.handle(TerminalsIntent.AllowTyping("t1", true))
        assertNull(presenter.state.value.error)
        assertTrue(presenter.state.value.sharing.shares.getValue("t1").typing)
        presenter.handle(TerminalsIntent.AllowTyping("t1", false))
        assertFalse(sharing.shared.getValue("t1").typing)

        // The setting for new terminals counts only together with sharing them.
        presenter.handle(TerminalsIntent.TypeNew(true))
        assertTrue(stored.saved.typeNew)
        presenter.handle(TerminalsIntent.New)
        assertFalse("t2" in sharing.shared)
        presenter.handle(TerminalsIntent.ShareNew(true))
        presenter.handle(TerminalsIntent.New)
        assertTrue(sharing.shared.getValue("t3").typing)
        // An older server: the new terminal is still shared, view-only, without an error.
        sharing.typingAvailable = false
        presenter.handle(TerminalsIntent.New)
        assertFalse(sharing.shared.getValue("t4").typing)
        assertNull(presenter.state.value.error)
        presenter.handle(TerminalsIntent.AllowTyping("t4", true))
        assertContains(presenter.state.value.error.orEmpty(), "does not support typing")

        // The log is read again when the shares change, and says who, when and how much.
        log.record(TerminalAuditEntry(TerminalAuditKind.STARTED_REMOTELY, 0, 0, "build", "laptop", "Laptop"))
        log.record(TerminalAuditEntry(TerminalAuditKind.ALLOWED, 1, 1, "build"))
        log.record(TerminalAuditEntry(TerminalAuditKind.TYPING, 2, 3, "build", "laptop", "Laptop", 1))
        log.record(TerminalAuditEntry(TerminalAuditKind.TYPING, 4, 5, "build", "gone", null, 12))
        log.record(TerminalAuditEntry(TerminalAuditKind.STOPPED, 6, 6, "build"))
        presenter.handle(TerminalsIntent.Share("t1", false))
        withTimeout(5000) { presenter.state.first { it.audit.size == 5 } }
        assertEquals(
            listOf(
                "at 6 · Typing stopped in “build”",
                "at 4 – at 5 · A paired device typed 12 bytes in “build”",
                "at 2 – at 3 · Laptop typed 1 byte in “build”",
                "at 1 · Typing allowed in “build”",
                "at 0 · Laptop started “build”",
            ),
            presenter.state.value.audit,
        )
        running.cancelAndJoin()
    }

    private class Screens : DeviceScreenHost {
        var launched: Pair<String, Boolean>? = null
        override suspend fun savedAvds() = listOf("Pixel_9")
        override suspend fun startAvd(id: String, headless: Boolean, allowed: () -> Boolean) {
            launched = id to headless
            listed.value = listOf(DeviceScreen("emulator-5554", id, 1080, 2400, true))
        }
        val listed = MutableStateFlow(emptyList<DeviceScreen>())
        override val screens = listed.asStateFlow()
        val watchers
            get() = listed.subscriptionCount.value
        val inputs = mutableListOf<Pair<String, ScreenInput>>()
        var toolChecks = 0
        var tools = ScreenToolStatus(true, "adb 37 found")

        override fun io(id: String): DeviceScreenIo? =
            listed.value.find { it.id == id }?.let { screen ->
                object : DeviceScreenIo {
                    override val frames = kotlinx.coroutines.flow.flowOf(
                        ScreenPicture(1, ScreenPictureFormat.JPEG, 1, 1, byteArrayOf(screen.id.last().code.toByte()))
                    )

                    override suspend fun input(event: ScreenInput) {
                        inputs += screen.id to event
                    }
                }
            }

        override suspend fun tools(): ScreenToolStatus {
            toolChecks++
            return tools
        }

        val located = mutableListOf<String?>()

        override suspend fun locate(toolsPath: String?): ScreenToolStatus {
            located += toolsPath
            return if (toolsPath == "/wrong") ScreenToolStatus(false, "No adb in that folder.")
            else ScreenToolStatus(true, "Android tools found: ${toolsPath ?: "/sdk"}")
        }
    }

    private class ScreenStore(var stored: DeviceScreenPreferences = DeviceScreenPreferences()) : DeviceScreenSettings {
        var fail = false
        var unreadable = false

        override suspend fun load(): DeviceScreenPreferences {
            if (unreadable) error("locked")
            return stored
        }

        override suspend fun save(preferences: DeviceScreenPreferences) {
            if (fail) error("disk full")
            stored = preferences
        }
    }

    @Test
    fun terminalAppCommandsRequireSpecificConsentAndStopOnRevocation() = runBlocking {
        val handler = kotlinx.coroutines.CompletableDeferred<suspend (String) -> String>()
        val shared = Shared()
        val windows = object : ApplicationWindows {
            override val active = MutableStateFlow<WindowOffer?>(null)

            override suspend fun choose() = error("No picker for a terminal launch")
            override suspend fun open(app: DesktopApp, control: Boolean) {
                val remote = RemoteScreen("pc", "PC", "app-test", app.label, 720, 480, control)
                active.value = WindowOffer(DeviceScreen(remote.id, app.label, 720, 480, true), control, shared.view(remote))
                try { kotlinx.coroutines.awaitCancellation() } finally { stop() }
            }
            override fun stop() { active.value = null }
        }
        val presenter = TerminalsPresenter(Host(), screens = Screens(), screenSharing = shared, applications = windows,
            commands = object : TerminalCommands {
                override suspend fun serve(folder: () -> TerminalFolder, handle: suspend (String) -> String) { handler.complete(handle) }
            })
        val running = launch { presenter.run() }
        try {
            withTimeout(5000) {
                val send = handler.await()
                assertContains(send("open telegram"), "Allow Telegram")
                presenter.handle(TerminalsIntent.TerminalAppAccess(DesktopApp.TELEGRAM, AppAccess.CONTROL))
                assertContains(send("open chrome"), "Allow Chrome")
                assertContains(send("open telegram; echo bad"), "Unknown")
                assertContains(send("open telegram"), "Sharing Telegram")
                assertTrue(assertNotNull(windows.active.value).control)
                assertContains(send("stop"), "stopped")
                assertNull(windows.active.value)
                presenter.handle(TerminalsIntent.TerminalAppAccess(DesktopApp.TELEGRAM, AppAccess.VIEW))
                assertContains(send("open telegram"), "Sharing Telegram")
                assertFalse(assertNotNull(windows.active.value).control)
                presenter.handle(TerminalsIntent.TerminalAppAccess(DesktopApp.TELEGRAM, AppAccess.OFF))
                presenter.state.first { !it.choosingWindow }
                assertNull(windows.active.value)
            }
        } finally { running.cancelAndJoin() }
    }

    private class Shared : ScreenSharing {
        val state = MutableStateFlow(ScreenSharingStatus(available = true))
        override val status = state.asStateFlow()
        val allowed = mutableListOf<Pair<Boolean, Boolean>>()
        val inputs = mutableListOf<Pair<String, ScreenInput>>()
        val keyRequests = mutableListOf<String>()
        var fail = false

        override suspend fun allow(offer: Boolean, control: Boolean) {
            if (fail) error("no stream")
            allowed += offer to control
        }

        override fun view(remote: RemoteScreen): DeviceScreenIo =
            object : DeviceScreenIo {
                override val frames = kotlinx.coroutines.flow.emptyFlow<ScreenPicture>()
                override val video = kotlinx.coroutines.flow.flowOf(ScreenVideoUnit(7, true, remote.id.encodeToByteArray()))

                override fun requestKeyFrame() {
                    keyRequests += remote.id
                }

                override suspend fun input(event: ScreenInput) {
                    inputs += remote.id to event
                }
            }
    }

    @Test
    fun emulatorsOfOtherDevicesAreListedShownAndControlledOnlyAsTheyAllow() = runBlocking {
        val screens = Screens()
        val shared = Shared()
        val presenter = TerminalsPresenter(Host(), screens = screens, screenSharing = shared)
        val running = launch { presenter.run() }
        assertTrue(presenter.state.value.pane.sharing)
        val mac = RemoteScreen("mac-1", "Mac", "emulator-5554", "Pixel on the Mac", 720, 1600, control = false)
        shared.state.value = ScreenSharingStatus(listOf(mac), mapOf("emulator-5554" to listOf("Mac")), true)
        val listed = withTimeout(5_000) { presenter.state.first { it.pane.remote.isNotEmpty() } }.pane
        assertEquals(mapOf("emulator-5554" to listOf("Mac")), listed.watched)
        // Listed without the pane being open; no local emulator is looked for because of it.
        assertEquals(0, screens.watchers)
        assertEquals(PaneScreen(remoteKey(mac), "Pixel on the Mac", 720, 1600, "Mac", control = false), listed.items.single())
        // A closed pane chooses nothing by itself.
        assertNull(listed.selected)

        // An emulator of this computer under the same id is another screen with another key,
        // and it is the one an opened pane shows first.
        screens.listed.value = listOf(emulator(5554))
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(5_000) { presenter.state.first { it.pane.items.size == 2 && it.pane.shown != null } }
        assertEquals("emulator-5554", presenter.state.value.pane.selected)
        presenter.handle(TerminalsIntent.ChooseScreen(remoteKey(mac)))
        // Closing and opening again keeps the user's choice, also while the lists change meanwhile.
        presenter.handle(TerminalsIntent.Pane(false))
        withTimeout(5_000) { presenter.state.first { it.pane.screens.isEmpty() } }
        shared.state.value = ScreenSharingStatus(listOf(mac), available = true)
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(5_000) { presenter.state.first { it.pane.items.size == 2 && !it.pane.looking } }
        assertEquals(remoteKey(mac), presenter.state.value.pane.selected, "the choice is kept")
        presenter.handle(TerminalsIntent.TileScreens(false))
        val tap = ScreenInput.Key(ScreenKey.HOME)
        // View-only: nothing is sent, neither there nor to this computer's emulator of the same id.
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        assertTrue(shared.inputs.isEmpty() && screens.inputs.isEmpty())
        shared.state.value = ScreenSharingStatus(listOf(mac.copy(control = true)), available = true)
        withTimeout(5_000) { presenter.state.first { it.pane.shown?.control == true } }
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        assertEquals(listOf("emulator-5554" to tap), shared.inputs.toList())
        assertTrue(screens.inputs.isEmpty())
        // Pictures and key-frame requests follow the key as well.
        assertEquals(7L, withTimeout(5_000) { presenter.video(remoteKey(mac)).first() }.sequence)
        presenter.requestKeyFrame(remoteKey(mac))
        assertEquals(listOf("emulator-5554"), shared.keyRequests.toList())
        assertNull(kotlinx.coroutines.withTimeoutOrNull(700) { presenter.video("remote:nobody:emulator-1").first() })

        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5554"))
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        assertEquals(listOf("emulator-5554" to tap), screens.inputs.toList())
        // The other device withdraws its emulator: the pane falls back to what is left.
        presenter.handle(TerminalsIntent.ChooseScreen(remoteKey(mac)))
        shared.state.value = ScreenSharingStatus(available = true)
        withTimeout(5_000) { presenter.state.first { it.pane.remote.isEmpty() } }
        screens.listed.value = listOf(emulator(5554), emulator(5556))
        withTimeout(5_000) { presenter.state.first { it.pane.selected == "emulator-5554" } }

        // No emulator on this computer: after the first look an open pane shows the one offered.
        presenter.handle(TerminalsIntent.Pane(false))
        screens.listed.value = emptyList()
        shared.state.value = ScreenSharingStatus(listOf(mac), available = true)
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(10_000) { presenter.state.first { it.pane.open && it.pane.selected == remoteKey(mac) } }
        running.cancelAndJoin()
    }

    @Test
    fun appAndEmulatorPermissionsSurviveRestartUntilRevoked() = runBlocking {
        val store = ScreenStore()
        repeat(3) { run ->
            val relay = Sharing(emptyList())
            val presenter = TerminalsPresenter(Host(), sharing = relay, screens = Screens(),
                screenSettings = store, screenSharing = Shared())
            val job = launch { presenter.run() }
            try {
                val state = withTimeout(5000) { presenter.state.first { it.pane.tools != null } }
                assertEquals(run == 1, relay.emulatorStarts)
                assertEquals(run == 1, state.pane.allowStarts)
                assertEquals(if (run == 1) AppAccess.CONTROL else null, state.appAccess[DesktopApp.TELEGRAM])
                if (run == 0) {
                    presenter.handle(TerminalsIntent.OfferScreens(true))
                    presenter.handle(TerminalsIntent.AllowEmulatorStarts(true))
                    presenter.handle(TerminalsIntent.TerminalAppAccess(DesktopApp.TELEGRAM, AppAccess.CONTROL))
                } else if (run == 1) {
                    presenter.handle(TerminalsIntent.OfferScreens(false))
                    presenter.handle(TerminalsIntent.OfferScreens(true))
                    presenter.handle(TerminalsIntent.TerminalAppAccess(DesktopApp.TELEGRAM, AppAccess.OFF))
                    assertFalse(relay.emulatorStarts)
                }
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun showingEmulatorsToOtherDevicesIsOffUntilChosenAndControlNeverWithoutIt() = runBlocking {
        val shared = Shared()
        val store = ScreenStore()
        val presenter = TerminalsPresenter(Host(), screens = Screens(), screenSettings = store, screenSharing = shared)
        val running = launch { presenter.run() }
        withTimeout(5_000) { presenter.state.first { it.pane.tools != null } }
        // What is stored is applied at start: nothing.
        assertEquals(listOf(false to false), shared.allowed.toList())
        assertFalse(presenter.state.value.pane.offer || presenter.state.value.pane.control)

        // Control alone does nothing.
        presenter.handle(TerminalsIntent.ControlScreens(true))
        assertEquals(false to false, shared.allowed.last())
        presenter.handle(TerminalsIntent.OfferScreens(true))
        presenter.handle(TerminalsIntent.ControlScreens(true))
        assertEquals(listOf(true to false, true to true), shared.allowed.takeLast(2))
        assertEquals(true to true, store.stored.offer to store.stored.control)
        assertTrue(presenter.state.value.pane.offer && presenter.state.value.pane.control)
        // Switching the offer off takes control with it, and is applied even when it cannot be stored.
        store.fail = true
        presenter.handle(TerminalsIntent.OfferScreens(false))
        assertEquals(false to false, shared.allowed.last())
        assertFalse(presenter.state.value.pane.offer || presenter.state.value.pane.control)
        running.cancelAndJoin()

        // A stored choice is applied when the workspace opens.
        val again = Shared()
        val reopened = TerminalsPresenter(Host(), screens = Screens(), screenSettings = ScreenStore(DeviceScreenPreferences(offer = true, control = true)), screenSharing = again)
        val second = launch { reopened.run() }
        withTimeout(5_000) { reopened.state.first { it.pane.offer && it.pane.control } }
        assertEquals(listOf(true to true), again.allowed.toList())
        second.cancelAndJoin()
        // Without a server stream the switches do nothing and are not offered.
        val alone = TerminalsPresenter(Host(), screens = Screens())
        alone.handle(TerminalsIntent.OfferScreens(true))
        assertFalse(alone.state.value.pane.sharing || alone.state.value.pane.offer)
    }

    @Test
    fun thePaneLayoutAndTheToolsFolderAreRememberedOnThisDevice() = runBlocking {
        val screens = Screens()
        val store = ScreenStore(DeviceScreenPreferences(offer = true, control = true, toolsPath = "/opt/sdk", paneStacked = true, paneShare = 0.4f))
        val presenter = TerminalsPresenter(Host(), screens = screens, screenSettings = store)
        val running = launch { presenter.run() }
        val pane = withTimeout(5_000) { presenter.state.first { it.pane.tools != null } }.pane
        assertEquals(PaneLayout.STACKED, pane.layout)
        assertEquals(0.4f, pane.share)
        assertEquals("/opt/sdk", pane.toolsPath)
        assertEquals(listOf<String?>("/opt/sdk"), screens.located)
        // Restoring looks at the folder only: the pane stays closed and no tool is started.
        assertFalse(pane.open)
        assertEquals(0, screens.toolChecks)

        presenter.handle(TerminalsIntent.ArrangePane(PaneLayout.SIDE))
        presenter.handle(TerminalsIntent.ResizePane(5f))
        presenter.handle(TerminalsIntent.ResizePane(Float.NaN))
        assertEquals(SCREEN_PANE_SHARE_MAX, presenter.state.value.pane.share)
        presenter.handle(TerminalsIntent.ToolsPath("  /wrong  "))
        assertEquals("/wrong", presenter.state.value.pane.toolsPath)
        assertEquals("No adb in that folder.", presenter.state.value.pane.tools?.message)
        // The sharing choices stored for this device are kept as they were.
        assertEquals(
            DeviceScreenPreferences(offer = true, control = true, toolsPath = "/wrong", paneStacked = false, paneShare = SCREEN_PANE_SHARE_MAX),
            store.stored,
        )
        // The sharing choices are changed elsewhere meanwhile: a drag never writes an old copy back.
        store.stored = store.stored.copy(offer = false, control = false)
        presenter.handle(TerminalsIntent.ResizePane(0.5f))
        assertEquals(false to 0.5f, store.stored.offer to store.stored.paneShare)
        // A record that cannot be read is left alone, not replaced by defaults.
        store.unreadable = true
        presenter.handle(TerminalsIntent.ArrangePane(PaneLayout.STACKED))
        assertEquals(PaneLayout.STACKED, presenter.state.value.pane.layout)
        store.unreadable = false
        assertEquals(false, store.stored.paneStacked)
        assertEquals("/wrong", store.stored.toolsPath)
        // An empty field means "find them"; a store that fails still applies the choice.
        store.fail = true
        presenter.handle(TerminalsIntent.ToolsPath(""))
        assertEquals("", presenter.state.value.pane.toolsPath)
        assertNull(screens.located.last())
        assertEquals(true, presenter.state.value.pane.tools?.available)
        running.cancelAndJoin()
    }

    private fun emulator(port: Int) = DeviceScreen("emulator-$port", "Pixel $port", 1080, 2400, true)

    @Test
    fun onlyAListedAvdCanStartAndTheNewScreenIsSelected() = runBlocking {
        val screens = Screens()
        val presenter = TerminalsPresenter(Host(), screens = screens)
        val running = launch { presenter.run() }
        presenter.handle(TerminalsIntent.Pane(true))
        presenter.handle(TerminalsIntent.ListAvds(null))
        presenter.handle(TerminalsIntent.StartAvd(null, "--cold", false))
        assertNull(screens.launched)
        withTimeout(5000) { presenter.handle(TerminalsIntent.StartAvd(null, "Pixel_9", true)) }
        assertEquals("Pixel_9" to true, screens.launched)
        assertEquals("emulator-5554", presenter.state.value.pane.selected)
        assertNull(presenter.state.value.pane.catalog)
        running.cancelAndJoin()
    }

    @Test
    fun emulatorsAreLookedForOnlyWhileThePaneIsOpen() = runBlocking {
        val screens = Screens()
        screens.listed.value = listOf(emulator(5554), emulator(5556))
        val presenter = TerminalsPresenter(Host(), screens = screens)
        val running = launch { presenter.run() }
        assertTrue(presenter.state.value.pane.offered)
        kotlinx.coroutines.delay(200)
        // Closed: no tool is asked and the list is not followed.
        assertEquals(0, screens.watchers)
        assertEquals(0, screens.toolChecks)
        assertTrue(presenter.state.value.pane.screens.isEmpty())

        presenter.handle(TerminalsIntent.TileScreens(true))
        val open = withTimeout(5_000) { presenter.state.first { it.pane.screens.size == 2 } }.pane
        assertTrue(open.open && open.tiled)
        assertEquals(listOf("emulator-5554", "emulator-5556"), presenter.state.value.pane.tiles.map { it.key })
        assertEquals("emulator-5554", open.selected)
        assertEquals(true, open.tools?.available)
        assertEquals(1, screens.watchers)

        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5556"))
        presenter.handle(TerminalsIntent.ChooseScreen("emulator-9999"))
        assertEquals("Pixel 5556", presenter.state.value.pane.shown?.title)
        // The chosen emulator stops: the pane falls back to the one still running.
        screens.listed.value = listOf(emulator(5554))
        withTimeout(5_000) { presenter.state.first { it.pane.selected == "emulator-5554" } }
        presenter.handle(TerminalsIntent.TileScreens(true))
        assertEquals("emulator-5554", presenter.state.value.pane.tiles.single().key)
        presenter.handle(TerminalsIntent.TileScreens(false))
        presenter.handle(TerminalsIntent.ArrangePane(PaneLayout.STACKED))
        assertEquals(PaneLayout.STACKED, presenter.state.value.pane.layout)

        presenter.handle(TerminalsIntent.Pane(false))
        withTimeout(5_000) { presenter.state.first { it.pane.screens.isEmpty() } }
        withTimeout(5_000) { while (screens.watchers != 0) kotlinx.coroutines.delay(10) }
        running.cancelAndJoin()
    }

    @Test
    fun reopeningThePaneKeepsTheChoiceWhileTheHostLooksAgain() = runBlocking {
        // Like the real host: the list is empty until its first look has answered.
        val screens = Screens()
        val presenter = TerminalsPresenter(Host(), screens = screens)
        val running = launch { presenter.run() }
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(5_000) { presenter.state.first { it.pane.looking } }
        assertTrue(presenter.state.value.pane.screens.isEmpty())
        screens.listed.value = listOf(emulator(5554), emulator(5556))
        withTimeout(5_000) { presenter.state.first { it.pane.shown != null && !it.pane.looking } }
        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5556"))

        presenter.handle(TerminalsIntent.Pane(false))
        withTimeout(5_000) { presenter.state.first { it.pane.screens.isEmpty() } }
        screens.listed.value = emptyList()
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(5_000) { presenter.state.first { it.pane.looking } }
        assertEquals("emulator-5556", presenter.state.value.pane.selected)
        screens.listed.value = listOf(emulator(5554), emulator(5556))
        assertEquals("Pixel 5556", withTimeout(5_000) { presenter.state.first { it.pane.shown != null } }.pane.shown?.title)

        // Nothing appears: after a moment the pane stops saying that it is looking.
        presenter.handle(TerminalsIntent.Pane(false))
        screens.listed.value = emptyList()
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(10_000) { presenter.state.first { it.pane.open && !it.pane.looking && it.pane.screens.isEmpty() && it.pane.tools != null } }
        running.cancelAndJoin()
    }

    @Test
    fun inputReachesOnlyTheEmulatorShownInAnOpenPane() = runBlocking {
        val screens = Screens()
        screens.listed.value = listOf(emulator(5554), emulator(5556))
        val presenter = TerminalsPresenter(Host(), screens = screens)
        val running = launch { presenter.run() }
        val tap = ScreenInput.Key(ScreenKey.HOME)
        // The pane is closed: nothing is listed, so nothing can be touched.
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        assertTrue(screens.inputs.isEmpty())

        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(5_000) { presenter.state.first { it.pane.shown != null } }
        assertTrue(presenter.state.value.pane.tiles.isEmpty())
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5556"))
        presenter.handle(TerminalsIntent.ScreenEvent(ScreenInput.Text("hi")))
        assertEquals(
            listOf("emulator-5554" to tap, "emulator-5556" to ScreenInput.Text("hi")),
            screens.inputs.toList(),
        )
        presenter.handle(TerminalsIntent.TileScreens(true))
        presenter.handle(TerminalsIntent.ScreenEvent(tap, "emulator-5554"))
        presenter.handle(TerminalsIntent.ScreenEvent(tap, "emulator-5556"))
        presenter.handle(TerminalsIntent.ScreenEvent(tap, "emulator-9999"))
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        assertEquals(listOf("emulator-5554" to tap, "emulator-5556" to tap), screens.inputs.drop(2))
        presenter.handle(TerminalsIntent.TileScreens(false))
        presenter.handle(TerminalsIntent.ScreenEvent(tap, "emulator-5554"))
        assertEquals(4, screens.inputs.size)
        assertFalse(presenter.state.value.busy)
        // Pictures come from the emulator asked for, and none from one that is not listed.
        assertEquals('6'.code.toByte(), withTimeout(5_000) { presenter.frames("emulator-5556").first() }.bytes[0])
        assertNull(kotlinx.coroutines.withTimeoutOrNull(700) { presenter.frames("emulator-9999").first() })
        running.cancelAndJoin()
    }

    @Test
    fun restartWaitsForRealListingsAndFlushesTheLastResizeOnShutdown() = runBlocking {
        val local = emulator(5554)
        val remote = RemoteScreen("mac-1", "Mac", local.id, "Pixel", 720, 1600, control = false)
        val shared = Shared()
        val screens = Screens()
        val complete = kotlinx.coroutines.CompletableDeferred<Unit>()
        val starting = object : DeviceScreenHost by screens {
            override val listings = kotlinx.coroutines.flow.flow {
                complete.await()
                screens.screens.collect { emit(it) }
            }
        }
        val both = listOf(remoteKey(remote), local.id)
        val store = ScreenStore(DeviceScreenPreferences(windows = both))
        fun presenter() = TerminalsPresenter(Host(), screens = starting, screenSettings = store, screenSharing = shared)
        val first = presenter()
        val running = launch { first.run() }
        withTimeout(5000) { first.state.first { it.pane.looking } }
        assertEquals(both, first.state.value.pane.windows)
        screens.listed.value = listOf(local)
        complete.complete(Unit)
        shared.state.value = ScreenSharingStatus(listOf(remote), available = true, listed = true)
        val restored = withTimeout(5000) { first.state.first { it.pane.items.size == 2 } }.pane
        assertEquals(both, restored.windows)
        assertFalse(restored.open)
        assertTrue(restored.inPane.isEmpty())
        val bounds = EmulatorWindowBounds(-800, 22, 400, 800, true)
        first.handle(TerminalsIntent.WindowBounds(local.id, bounds))
        first.handle(TerminalsIntent.WindowBounds("unknown", bounds))
        first.handle(TerminalsIntent.AttachScreen(remoteKey(remote)))
        running.cancelAndJoin()
        assertEquals(listOf(local.id), store.stored.windows)
        assertEquals(mapOf(local.id to bounds), store.stored.windowBounds)
        val again = presenter()
        val reopened = launch { again.run() }
        val pane = withTimeout(5000) { again.state.first { it.pane.screens.isNotEmpty() } }.pane
        assertEquals(bounds, pane.windowBounds[local.id])
        assertEquals(listOf(local.id), pane.windows)
        screens.listed.value = emptyList()
        withTimeout(5000) { again.state.first { it.pane.windows.isEmpty() } }
        reopened.cancelAndJoin()
        assertTrue(store.stored.windows.isEmpty())
        assertEquals(bounds, store.stored.windowBounds[local.id])
    }

    @Test
    fun anEmulatorInAWindowLeavesThePaneTakesInputByItsKeyAndComesBack() = runBlocking {
        val screens = Screens()
        val shared = Shared()
        screens.listed.value = listOf(emulator(5554), emulator(5556))
        val presenter = TerminalsPresenter(Host(), screens = screens, screenSharing = shared)
        val running = launch { presenter.run() }
        val mac = RemoteScreen("mac-1", "Mac", "emulator-7000", "Pixel on the Mac", 720, 1600, control = false)
        shared.state.value = ScreenSharingStatus(listOf(mac), available = true)
        val tap = ScreenInput.Key(ScreenKey.HOME)
        fun pane() = presenter.state.value.pane

        // Nothing leaves a pane that lists nothing, and no key reaches a screen that is in the pane.
        presenter.handle(TerminalsIntent.DetachScreen("emulator-5554"))
        assertTrue(pane().windows.isEmpty())
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(5_000) { presenter.state.first { it.pane.items.size == 3 && it.pane.shown != null } }
        presenter.handle(TerminalsIntent.TileScreens(false))
        presenter.handle(TerminalsIntent.ScreenEvent(tap, "emulator-5554"))
        assertTrue(screens.inputs.isEmpty())

        // The shown emulator leaves: the pane goes on with the next one and no longer offers it.
        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5554"))
        presenter.handle(TerminalsIntent.DetachScreen("emulator-5554"))
        presenter.handle(TerminalsIntent.DetachScreen("emulator-5554"))
        presenter.handle(TerminalsIntent.DetachScreen("emulator-9999"))
        assertEquals(listOf("emulator-5554"), pane().windows)
        assertEquals(3, pane().items.size)
        assertEquals(listOf("emulator-5556", remoteKey(mac)), pane().inPane.map { it.key })
        assertEquals("emulator-5556", pane().selected)
        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5554"))
        assertEquals("emulator-5556", pane().selected)

        // Input with the key goes to the window's emulator, input without it to the pane's.
        presenter.handle(TerminalsIntent.ScreenEvent(tap, "emulator-5554"))
        presenter.handle(TerminalsIntent.ScreenEvent(ScreenInput.Text("hi")))
        assertEquals(listOf("emulator-5554" to tap, "emulator-5556" to ScreenInput.Text("hi")), screens.inputs.toList())

        // Another device's emulator in a window is touched only while that device allows it.
        presenter.handle(TerminalsIntent.DetachScreen(remoteKey(mac)))
        presenter.handle(TerminalsIntent.ScreenEvent(tap, remoteKey(mac)))
        assertTrue(shared.inputs.isEmpty())
        shared.state.value = ScreenSharingStatus(listOf(mac.copy(control = true)), available = true)
        withTimeout(5_000) { presenter.state.first { it.pane.items.last().control } }
        presenter.handle(TerminalsIntent.ScreenEvent(tap, remoteKey(mac)))
        assertEquals(listOf("emulator-7000" to tap), shared.inputs.toList())

        // The windows do not need the pane: the emulators stay listed and take input while it is closed.
        presenter.handle(TerminalsIntent.Pane(false))
        kotlinx.coroutines.delay(200)
        assertEquals(1, screens.watchers)
        assertEquals(2, pane().screens.size)
        presenter.handle(TerminalsIntent.ScreenEvent(tap, "emulator-5554"))
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        assertEquals(2, screens.inputs.count { it.first == "emulator-5554" })
        assertEquals(1, screens.inputs.count { it.first == "emulator-5556" })

        // The connection is lost and comes back: nothing was withdrawn, so the window is kept. It
        // has no screen meanwhile and takes no input, and its screen returns with the list.
        val windows = listOf("emulator-5554", remoteKey(mac))
        shared.state.value = ScreenSharingStatus()
        withTimeout(5_000) { presenter.state.first { it.pane.remote.isEmpty() } }
        shared.state.value = ScreenSharingStatus(available = true)
        kotlinx.coroutines.delay(200)
        assertEquals(windows, pane().windows)
        presenter.handle(TerminalsIntent.ScreenEvent(tap, remoteKey(mac)))
        assertEquals(1, shared.inputs.size)
        shared.state.value = ScreenSharingStatus(listOf(mac.copy(control = true)), available = true, listed = true)
        withTimeout(5_000) { presenter.state.first { it.pane.items.size == 3 } }
        assertEquals(windows, pane().windows)
        assertTrue(pane().inPane.none { it.key == remoteKey(mac) })
        presenter.handle(TerminalsIntent.ScreenEvent(tap, remoteKey(mac)))
        assertEquals(2, shared.inputs.size)

        // A window closes for good when its emulator is withdrawn or stops.
        shared.state.value = ScreenSharingStatus(available = true, listed = true)
        withTimeout(5_000) { presenter.state.first { it.pane.windows == listOf("emulator-5554") } }
        presenter.handle(TerminalsIntent.DetachScreen("emulator-5556"))
        screens.listed.value = listOf(emulator(5556))
        withTimeout(5_000) { presenter.state.first { it.pane.windows == listOf("emulator-5556") } }
        assertTrue(pane().inPane.isEmpty())
        assertNull(pane().shown)

        // Put back without being asked for, as when the Terminals screen is hidden: the pane
        // stays closed, and with the last window gone emulators are no longer looked for.
        presenter.handle(TerminalsIntent.AttachScreen("emulator-5556", show = false))
        presenter.handle(TerminalsIntent.AttachScreen("emulator-5556", show = false))
        assertTrue(pane().windows.isEmpty())
        assertFalse(pane().open)
        assertEquals("emulator-5556", pane().selected)
        withTimeout(5_000) { presenter.state.first { it.pane.screens.isEmpty() } }
        withTimeout(5_000) { while (screens.watchers != 0) kotlinx.coroutines.delay(10) }
        running.cancelAndJoin()
    }

    @Test
    fun aClosedPaneOpensForAnEmulatorTheUserPutsBackAndShowsWhatItHasWhenReopened() = runBlocking {
        val screens = Screens()
        val shared = Shared()
        screens.listed.value = listOf(emulator(5554), emulator(5556))
        val presenter = TerminalsPresenter(Host(), screens = screens, screenSharing = shared)
        val running = launch { presenter.run() }
        fun pane() = presenter.state.value.pane
        presenter.handle(TerminalsIntent.Pane(true))
        withTimeout(5_000) { presenter.state.first { it.pane.shown?.key == "emulator-5554" } }

        // The user selects Back to the pane while it is closed: the pane opens and shows that
        // emulator, whatever it showed before, so it never just vanishes.
        presenter.handle(TerminalsIntent.DetachScreen("emulator-5554"))
        assertEquals("emulator-5556", pane().selected)
        assertTrue(pane().open)
        presenter.handle(TerminalsIntent.DetachScreen("emulator-5556"))
        assertFalse(pane().open)
        assertEquals(listOf("emulator-5554", "emulator-5556"), pane().windows)
        presenter.handle(TerminalsIntent.AttachScreen("emulator-5556", show = false))
        assertFalse(pane().open)
        presenter.handle(TerminalsIntent.AttachScreen("emulator-5554"))
        assertTrue(pane().open && pane().windows.isEmpty())
        assertEquals("Pixel 5554", pane().shown?.title)
        assertEquals(1, screens.watchers)

        // The only emulator of this computer is in a window and the pane is closed, when another
        // device offers one: the reopened pane shows it and does not say that nothing runs.
        screens.listed.value = listOf(emulator(5554))
        withTimeout(5_000) { presenter.state.first { it.pane.screens.size == 1 } }
        presenter.handle(TerminalsIntent.DetachScreen("emulator-5554"))
        presenter.handle(TerminalsIntent.Pane(false))
        val mac = RemoteScreen("mac-1", "Mac", "emulator-7000", "Pixel on the Mac", 720, 1600, control = false)
        shared.state.value = ScreenSharingStatus(listOf(mac), available = true, listed = true)
        withTimeout(5_000) { presenter.state.first { it.pane.remote.isNotEmpty() } }
        assertNull(pane().shown)
        presenter.handle(TerminalsIntent.Pane(true))
        assertEquals(remoteKey(mac), pane().shown?.key)
        assertEquals(listOf("emulator-5554"), pane().windows)
        running.cancelAndJoin()
    }

    @Test
    fun withoutAnEmulatorHostThePaneIsNotOfferedAndMissingToolsAreShown() = runBlocking {
        val plain = TerminalsPresenter(Host())
        plain.handle(TerminalsIntent.Pane(true))
        assertFalse(plain.state.value.pane.offered)
        assertFalse(plain.state.value.pane.open)

        val screens = Screens().apply { tools = ScreenToolStatus(false, "Android tools were not found.") }
        val presenter = TerminalsPresenter(Host(), screens = screens)
        val running = launch { presenter.run() }
        presenter.handle(TerminalsIntent.Pane(true))
        // Opening the pane starts the tools once; what they answer replaces what was seen on disk.
        val pane = withTimeout(5_000) { presenter.state.first { it.pane.tools?.available == false } }.pane
        assertEquals("Android tools were not found.", pane.tools?.message)
        assertNull(pane.shown)
        running.cancelAndJoin()
    }
}
