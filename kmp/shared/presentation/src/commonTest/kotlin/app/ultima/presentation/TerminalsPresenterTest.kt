package app.ultima.presentation

import app.ultima.domain.*
import kotlin.test.*
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class TerminalsPresenterTest {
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
        var reconnects = 0
        val shared
            get() = state.value.shares
        var devices: List<PairedDevice>
            get() = state.value.devices
            set(value) = state.update { it.copy(devices = value) }
        var remote: List<RemoteTerminal>
            get() = state.value.remote
            set(value) = state.update { it.copy(remote = value) }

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

        override suspend fun save(preferences: TerminalPreferences) {
            if (failing) error("disk full")
            saved = preferences
        }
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
        repeat(3) { presenter.handle(TerminalsIntent.Zoom(1)) }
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
        log.record(TerminalAuditEntry(TerminalAuditKind.ALLOWED, 1, 1, "build"))
        log.record(TerminalAuditEntry(TerminalAuditKind.TYPING, 2, 3, "build", "laptop", "Laptop", 1))
        log.record(TerminalAuditEntry(TerminalAuditKind.TYPING, 4, 5, "build", "gone", null, 12))
        log.record(TerminalAuditEntry(TerminalAuditKind.STOPPED, 6, 6, "build"))
        presenter.handle(TerminalsIntent.Share("t1", false))
        withTimeout(5000) { presenter.state.first { it.audit.size == 4 } }
        assertEquals(
            listOf(
                "at 6 · Typing stopped in “build”",
                "at 4 – at 5 · A paired device typed 12 bytes in “build”",
                "at 2 – at 3 · Laptop typed 1 byte in “build”",
                "at 1 · Typing allowed in “build”",
            ),
            presenter.state.value.audit,
        )
        running.cancelAndJoin()
    }

    private class Screens : DeviceScreenHost {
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
    }

    private fun emulator(port: Int) = DeviceScreen("emulator-$port", "Pixel $port", 1080, 2400, true)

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

        presenter.handle(TerminalsIntent.Pane(true))
        val open = withTimeout(5_000) { presenter.state.first { it.pane.screens.size == 2 } }.pane
        assertEquals("emulator-5554", open.selected)
        assertEquals(true, open.tools?.available)
        assertEquals(1, screens.watchers)

        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5556"))
        presenter.handle(TerminalsIntent.ChooseScreen("emulator-9999"))
        assertEquals("Pixel 5556", presenter.state.value.pane.shown?.title)
        // The chosen emulator stops: the pane falls back to the one still running.
        screens.listed.value = listOf(emulator(5554))
        withTimeout(5_000) { presenter.state.first { it.pane.selected == "emulator-5554" } }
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
        presenter.handle(TerminalsIntent.ScreenEvent(tap))
        presenter.handle(TerminalsIntent.ChooseScreen("emulator-5556"))
        presenter.handle(TerminalsIntent.ScreenEvent(ScreenInput.Text("hi")))
        assertEquals(
            listOf("emulator-5554" to tap, "emulator-5556" to ScreenInput.Text("hi")),
            screens.inputs.toList(),
        )
        assertFalse(presenter.state.value.busy)
        // Pictures come from the emulator asked for, and none from one that is not listed.
        assertEquals('6'.code.toByte(), withTimeout(5_000) { presenter.frames("emulator-5556").first() }.bytes[0])
        assertNull(kotlinx.coroutines.withTimeoutOrNull(700) { presenter.frames("emulator-9999").first() })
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
        val pane = withTimeout(5_000) { presenter.state.first { it.pane.tools != null } }.pane
        assertEquals("Android tools were not found.", pane.tools?.message)
        assertNull(pane.shown)
        running.cancelAndJoin()
    }
}
