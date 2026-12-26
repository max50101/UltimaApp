package app.ultima.desktop

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asSkiaBitmap
import app.ultima.domain.ProjectRow
import app.ultima.domain.ProjectPage
import app.ultima.domain.PairedDevice
import app.ultima.domain.SyncFailure
import app.ultima.domain.TerminalSharingStatus
import app.ultima.platform.desktop.WorkspaceSelection
import app.ultima.platform.desktop.pasteTransferImage
import app.ultima.ui.WorkspaceTheme
import java.awt.datatransfer.*
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import app.ultima.presentation.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

class DesktopControllerTest {
    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatShowsRealPermissionsActivityAndFormattedMessages() = runDesktopComposeUiTest(width = 1270, height = 800) {
        val target = NativeChatTarget(null, "app", "C:test", "1")
        val state = TerminalsState(
            projects = mapOf(null to ProjectPage(listOf(ProjectRow("app", "AiMusic", "main")))),
            chats = mapOf((null to "app") to ProjectPage(listOf(ProjectRow("1", "Home screen", ""),
                ProjectRow("2", "Build for Pixel 9", ""), ProjectRow("3", "Album covers", ""))))
        )
        val id = "00000000-0000-0000-0000-000000000001"
        val bytes = checkNotNull(DesktopControllerTest::class.java.getResourceAsStream("/ultima.png")).use { it.readBytes() }
        val picture = "$id\\t100\\t1\\t$id\\tHome.png"
        val response = """{"status":"RUNNING","active":"turn","revision":"rev","connected":true,
            "approvalPolicy":"on-request","sandbox":"workspaceWrite","activity":"Running a command",
            "approvals":[],"messages":[{"role":"USER","text":"Show me the latest Home screen."},
            {"role":"ASSISTANT","text":"**Home screen** captured on `Pixel 9`.\n\n![Home](sandbox:/tmp/Home.png)",
             "pictures":["$picture"]}]}"""
        setContent {
            WorkspaceTheme {
                NativeChatScreen(state, target, {}) { query ->
                    when (query) {
                        "models" -> "[]"
                        "state" -> response
                        "image-thumb $id 0" -> java.util.Base64.getEncoder().encodeToString(bytes)
                        else -> awaitCancellation()
                    }
                }
            }
        }
        onNodeWithText("Permissions · On request · Workspace write").assertIsDisplayed()
        onNodeWithText("Codex · Running a command").assertIsDisplayed()
        onNodeWithText("Home screen captured on Pixel 9.", substring = true).assertExists()
        onNodeWithText("Home.png").assertIsDisplayed()
        onNodeWithText("Dark theme").assertExists()
        java.io.File("build/reports/native-chat.png").apply {
            parentFile.mkdirs()
            writeBytes(org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
        }
        onNodeWithText("Dark theme").performClick()
        onNodeWithText("Light theme").assertExists()
    }

    @Test
    fun publishingPromptOnlyAcceptsTheLiveSessionAndAnUltimaHelper() {
        val id = java.util.UUID.randomUUID().toString()
        assertContains(publishInstructions("ultima-apps-123 $id", id), "/tmp/ultima-apps-123/ultima publish-session $id")
        assertFails { publishInstructions("ultima-apps-123 other", id) }
        assertFails { publishInstructions("ultima-apps-123/other $id", id) }
        assertFails { publishInstructions("ultima-apps-123\nrun $id", id) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun switchingFourTabsKeepsEachResultsCountUntilItsOwnRefreshCompletes() =
        runDesktopComposeUiTest(width = 360, height = 100) {
            val tab = mutableStateOf(1)
            val counts = androidx.compose.runtime.mutableStateMapOf<Int, Int>()
            val refresh = CompletableDeferred<String>()
            setContent {
                val id = tab.value
                WorkspaceTheme {
                    androidx.compose.runtime.key(id) {
                        ResultsButton(null, null, null, sessionId = "tab-$id", lastCount = counts[id],
                            onCount = { count -> if (count != null) counts[id] = count }) {
                            if (id == 1 && counts.containsKey(id)) refresh.await()
                            else (1..id).joinToString("\n") { index ->
                                val token = "00000000-0000-0000-0000-" + index.toString().padStart(12, '0')
                                "$token\t1\t1\t$token\tfile-$index.pdf"
                            }
                        }
                    }
                }
            }
            for (id in 1..4) {
                tab.value = id
                onNodeWithText("Results · $id").assertIsDisplayed()
            }
            tab.value = 1
            onNodeWithText("Results · 1").assertIsDisplayed()
            refresh.complete("")
            waitUntil(timeoutMillis = 3000) { counts[1] == 0 }
            onNodeWithText("Results").assertIsDisplayed()
            assertEquals(4, counts[4])
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun filesPasteConfirmsTheSnapshotAndRechecksTheRecipient() = runDesktopComposeUiTest(width = 1120, height = 800) {
        val clipboard = Clipboard("test")
        val image = BufferedImage(32, 12, BufferedImage.TYPE_INT_ARGB)
        val pixel = 0x7f3399aa
        image.setRGB(1, 1, pixel)
        clipboard.setContents(object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
            override fun getTransferData(flavor: DataFlavor) = image
        }, null)
        val peers = listOf(PairedDevice("mac", "Mac", false), PairedDevice("pc", "PC", false))
        val status = TerminalSharingStatus(devices = peers, filePeers = setOf("mac", "pc"))
        val sharing = mutableStateOf(status)
        val locations = FileLocations().apply { visit(FileLocation("mac", "Mac")) }
        val queued = CompletableDeferred<Pair<FileIntent.Queue, Int>>()
        val finished = CompletableDeferred<Unit>()
        val base = Session(Path.of("workspace"), mutableListOf())
        base.terminalState.value = TerminalsState(sharing = status)
        val session = object : WorkspaceSession by base {
            override suspend fun handleFiles(intent: FileIntent) {
                val job = assertIs<FileIntent.Queue>(intent)
                queued.complete(job to ImageIO.read(Path.of(job.source).toFile()).getRGB(1, 1))
            }
        }
        setContent {
            WorkspaceTheme {
                FilesWorkspace(session, locations, sharing.value, base.serverState.value.status,
                    { finished.complete(Unit) }, null) { pasteTransferImage(clipboard) }
            }
        }
        fun awaitImage() = waitUntil(timeoutMillis = 5000) { onAllNodesWithText("Send image").fetchSemanticsNodes().isNotEmpty() }
        onRoot().performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        awaitImage()
        onNodeWithText("Send image").assertIsEnabled()
        onNodeWithText("Cancel").performClick()
        assertFalse(queued.isCompleted)
        onRoot().performKeyInput {
            keyDown(Key.MetaLeft)
            pressKey(Key.V)
            keyUp(Key.MetaLeft)
        }
        awaitImage()
        onNodeWithText("Cancel").performClick()
        assertFalse(queued.isCompleted)
        onNodeWithText("Paste image", substring = true).performClick()
        awaitImage()
        sharing.value = status.copy(filePeers = setOf("pc"))
        onNodeWithText("Send image").assertIsNotEnabled()
        onNodeWithText("PC · pc").performClick()
        clipboard.setContents(StringSelection("no image"), null)
        image.setRGB(1, 1, 0)
        onNodeWithText("Send image").performClick()
        waitUntil(timeoutMillis = 5000) { finished.isCompleted }
        val (job, received) = runBlocking { queued.await() }
        assertEquals("pc", job.recipient)
        assertEquals(pixel, received)
        assertTrue(job.source.endsWith(".png"))
        assertFalse(Files.exists(Path.of(job.source).parent))
        runBlocking { assertFailsWith<SyncFailure> { pasteTransferImage(clipboard) } }
    }

    @Test
    fun failedTransferDoesNotLeaveAPastedFile() = runBlocking {
        lateinit var temp: Path
        assertFailsWith<SyncFailure> {
            withTransferSource("test.png", { Files.write(it.resolve("test.png"), byteArrayOf(1)) }) {
                temp = it
                throw SyncFailure("Disconnected")
            }
        }
        assertFalse(Files.exists(temp.parent))
    }

    @Test
    fun resultFiltersSeparateMarkdownFromTextAndKeepUnpreviewableImages() {
        val files = listOf("capture.PNG", "figure.webp", "log.txt", "trace.LOG", "report.Md", "notes.markdown",
            "report.PdF", "image.png.zip", "README").map { PublishedFile(it, 1, 0, "", it) }
        fun names(filter: ResultFilter) = files.filter(filter::matches).map { it.name }
        assertEquals(files.map { it.name }, names(ResultFilter.ALL))
        assertEquals(listOf("capture.PNG", "figure.webp"), names(ResultFilter.IMAGES))
        assertTrue(files.first().image)
        assertFalse(files[1].image)
        assertEquals(listOf("log.txt", "trace.LOG"), names(ResultFilter.TEXT))
        assertEquals(listOf("report.Md", "notes.markdown"), names(ResultFilter.MARKDOWN))
        assertEquals(listOf("report.PdF"), names(ResultFilter.PDF))
        assertEquals(listOf("image.png.zip", "README"), names(ResultFilter.OTHERS))
    }

    @Test
    fun localMirrorReadsTheCurrentScreenAndDoesNotCompeteWithTheViewer() = runBlocking {
        var resized = false
        var typed = ""
        val io = object : app.ultima.domain.TerminalIo {
            override val output = kotlinx.coroutines.flow.flowOf("old grid".encodeToByteArray())
            override fun screenThenOutput(maxBytes: Int) = kotlinx.coroutines.flow.flowOf("163 x 51".encodeToByteArray())
            override fun input(bytes: ByteArray) { typed = bytes.decodeToString() }
            override fun resize(cols: Int, rows: Int) { resized = true }
        }
        val mirror = LocalTerminalView(io, true)
        assertEquals("163 x 51", mirror.output.first().decodeToString())
        mirror.resize(120, 30)
        assertFalse(resized)
        mirror.input("echo".encodeToByteArray())
        assertEquals("echo", typed)
        LocalTerminalView(io, false).resize(120, 30)
        assertTrue(resized)
    }

    @Test
    fun pdfPreviewHandsTheViewerOnlyACompletedPrivateCopy() = runBlocking {
        val content = "%PDF-1.7\n".encodeToByteArray() + ByteArray(196608)
        val file = PublishedFile("test", content.size, 0, "", "Мой отчёт.PDF")
        val fetch: suspend (String) -> String = { query ->
            val start = query.substringAfterLast(' ').toInt()
            java.util.Base64.getEncoder().encodeToString(content.copyOfRange(start, minOf(start + 196608, content.size)))
        }
        var opened: Path? = null
        var message = ""
        val progress = mutableListOf<Float>()
        previewPdf(file, fetch, { message = it }, progress::add) { opened = it }
        val copy = assertNotNull(opened)
        try {
            assertEquals(file.name, copy.fileName.toString())
            assertTrue(copy.parent.fileName.toString().startsWith("ultima-preview-"))
            assertContentEquals(content, Files.readAllBytes(copy))
            assertEquals(2, progress.size)
            assertEquals(1f, progress.last())
            assertContains(message, "temporary copy")
        } finally {
            Files.deleteIfExists(copy)
            Files.deleteIfExists(copy.parent)
        }
        previewPdf(file, fetch, { message = it }, {}) { opened = it; error("No handler") }
        assertContains(message, "default PDF viewer")
        assertFalse(Files.exists(assertNotNull(opened).parent))
    }

    @Test
    fun pdfPreviewRejectsDisguisedFilesAndHonorsCancellation() = runBlocking {
        val file = PublishedFile("test", 5, 0, "", "notes.pdf")
        val valid = java.util.Base64.getEncoder().encodeToString("%PDF-".encodeToByteArray())
        var opened = false
        for (invalid in listOf(file.copy(name = "notes.pdf.sh"), file.copy(name = "../notes.pdf"), file.copy(size = -1))) {
            previewPdf(invalid, { valid }, {}, {}) { opened = true }
        }
        previewPdf(file, { "SGVsbG8=" }, {}, {}) { opened = true }
        previewPdf(file.copy(size = 6), { valid }, {}, {}) { opened = true }
        val cancelled = launch {
            previewPdf(file, { valid }, {}, { cancel() }) { opened = true }
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertFalse(opened)
    }

    @Test
    fun resultDownloadsValidateNamesChunksAndKeepBothCopies() = runBlocking {
        val folder = Files.createTempDirectory("results-test")
        try {
            val id = java.util.UUID.randomUUID().toString()
            val row = "$id\t4\t1234\t$id\t"
            for (bad in listOf("../private", ".secret", "/outside", "a\\b", "a\tb"))
                assertFails { PublishedFile.parse(row + bad) }
            val file = PublishedFile.parse(row + "test.png").single()
            assertFails { file.save(folder) { "AQ==" } }
            assertFalse(Files.exists(folder.resolve(file.name)))
            repeat(2) { file.save(folder) { "AQIDBA==" } }
            assertContentEquals(byteArrayOf(1, 2, 3, 4), Files.readAllBytes(folder.resolve("1-test.png")))
            val large = file.copy(name = "large.png", size = 196609)
            val chunks = mutableListOf<Int>()
            val fetch: suspend (String) -> String = { query ->
                java.util.Base64.getEncoder().encodeToString(ByteArray(if (query.endsWith(" 0")) 196608 else 1))
            }
            val download = launch {
                large.save(folder, fetch) { bytes ->
                    chunks.add(bytes)
                    cancel()
                }
            }
            download.join()
            assertTrue(download.isCancelled)
            assertEquals(listOf(196608), chunks)
            assertEquals(2L, Files.list(folder).use { it.count() })
            chunks.clear()
            large.save(folder, fetch) { chunks.add(it) }
            assertEquals(listOf(196608, 1), chunks)
            assertEquals(196609L, Files.size(folder.resolve("large.png")))
        } finally { folder.toFile().deleteRecursively() }
    }

    private class Selection(private val directory: Path) : WorkspaceSelection {
        val selected = mutableListOf<Path>()

        override fun initial() = directory

        override fun select(directory: Path): Boolean {
            selected.add(directory)
            return true
        }
    }

    private class Session(
        override val directory: Path,
        private val events: MutableList<String>,
        override val initiallyLocked: Boolean = false,
        private val fail: Boolean = false,
        private val failRelease: Boolean = false,
    ) : WorkspaceSession {
        override val boardState = MutableStateFlow(TaskBoardState())
        override val activityState = MutableStateFlow(ActivityState())
        override val serverState = MutableStateFlow(ServerState())
        override val fileState = MutableStateFlow(FileTransferView())
        override val inboxState = MutableStateFlow(InboxState())
        override val focusState = MutableStateFlow(FocusState())
        override val terminalState = MutableStateFlow(TerminalsState())
        val started = CompletableDeferred<Unit>()
        val intentStarted = CompletableDeferred<Unit>()
        val fileHandled = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        private val name
            get() = directory.fileName.toString()

        override suspend fun run(onUnlocked: () -> Unit) {
            events += "$name:start"
            started.complete(Unit)
            try {
                if (fail) error("simulated service failure")
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    yield()
                    events += "$name:worker-stop"
                    if (failRelease) error("simulated release failure")
                }
            }
        }

        override suspend fun handleBoard(intent: BoardIntent) {
            intentStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                events += "$name:intent-stop"
            }
        }

        override suspend fun handleActivity(intent: ActivityIntent) = Unit

        override suspend fun handleServer(intent: ServerIntent) = Unit

        override suspend fun handleFocus(intent: FocusIntent) = Unit

        override suspend fun handleTerminals(intent: TerminalsIntent) = Unit

        override fun terminalIo(id: String) = null

        override fun remoteTerminalIo(remote: app.ultima.domain.RemoteTerminal) =
            error("unused")

        override fun emulatorSource(id: String) =
            EmulatorSource(kotlinx.coroutines.flow.emptyFlow(), kotlinx.coroutines.flow.emptyFlow()) {}

        override suspend fun handleInbox(intent: InboxIntent) = Unit

        override suspend fun handleFiles(intent: FileIntent) {
            events += "$name:file"
            fileHandled.complete(Unit)
        }

        override suspend fun logout() {
            events += "$name:logout"
        }

        override fun close() {
            events += "$name:close"
            closed.complete(Unit)
        }
    }

    @Test
    fun remoteWorkContinuesWhenTheDesktopStopsDispatchingEvents() = runBlocking {
        val base = Session(Path.of("locked-desktop"), mutableListOf())
        val packet = CompletableDeferred<Unit>()
        val received = CountDownLatch(1)
        val session = object : WorkspaceSession by base {
            override suspend fun run(onUnlocked: () -> Unit) {
                base.started.complete(Unit)
                packet.await()
                received.countDown()
                awaitCancellation()
            }
        }
        val controller = DesktopController(Selection(base.directory), WorkspaceSessionFactory { session })
        val job = launch { controller.run() }
        try {
            withTimeout(5_000) { base.started.await() }
            packet.complete(Unit)
            // Block only the controller's event loop, as when a window server stops responding.
            assertTrue(received.await(2, TimeUnit.SECONDS), "Remote work waited for the UI thread")
        } finally {
            job.cancelAndJoin()
        }
        assertTrue(base.closed.isCompleted)
    }

    @Test
    fun switchJoinsWorkersAndInFlightIntentsBeforeOpeningNextDirectory() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val first = Session(Path.of("first"), events)
            val second = Session(Path.of("second"), events)
            val selection = Selection(first.directory)
            val controller =
                DesktopController(
                    selection,
                    WorkspaceSessionFactory {
                        events += "${it.fileName}:open"
                        if (it == first.directory) first else second
                    },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            try {
                first.started.await()
                controller.sendBoard(BoardIntent.Reload)
                first.intentStarted.await()
                controller.request(WorkspaceAction.Open(second.directory))
                second.started.await()
                assertTrue(events.indexOf("first:worker-stop") < events.indexOf("first:close"))
                assertTrue(events.indexOf("first:intent-stop") < events.indexOf("first:close"))
                assertTrue(events.indexOf("first:close") < events.indexOf("second:open"))
                assertEquals(listOf(second.directory), selection.selected)
                controller.sendFiles(first.directory, FileIntent.Refresh)
                controller.sendFiles(second.directory, FileIntent.Refresh)
                second.fileHandled.await()
            } finally {
                job.cancelAndJoin()
            }
            assertTrue(second.closed.isCompleted)
            assertEquals(1, events.count { it == "second:file" })
        }
    }

    @Test
    fun logoutWaitsForWorkersThenReopensLockedWorkspace() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val first = Session(Path.of("account"), events)
            val locked = Session(first.directory, events, initiallyLocked = true)
            var opens = 0
            val controller =
                DesktopController(
                    Selection(first.directory),
                    WorkspaceSessionFactory {
                        if (opens++ == 0) first else locked
                    },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            try {
                first.started.await()
                controller.request(WorkspaceAction.Logout)
                locked.started.await()
                val state = controller.state.first { it.session === locked }
                assertTrue(state.locked)
                assertTrue(events.indexOf("account:worker-stop") < events.indexOf("account:logout"))
                assertTrue(events.indexOf("account:logout") < events.indexOf("account:close"))
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun failedWorkerReleasesDirectoryBeforeWaitingForRetry() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val failed = Session(Path.of("failed"), events, fail = true)
            val recovered = Session(failed.directory, events)
            var opens = 0
            val controller =
                DesktopController(
                    Selection(failed.directory),
                    WorkspaceSessionFactory {
                        if (opens++ == 0) failed else recovered
                    },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            try {
                failed.closed.await()
                assertNull(controller.state.value.session)
                assertNotNull(controller.state.value.error)
                controller.request(WorkspaceAction.Retry)
                recovered.started.await()
                assertNull(controller.state.value.error)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun gracefulShutdownWaitsForWorkerAndResourceRelease() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val session = Session(Path.of("closing"), events)
            val controller =
                DesktopController(
                    Selection(session.directory),
                    WorkspaceSessionFactory { session },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            session.started.await()
            controller.shutdown()
            job.join()
            assertEquals(listOf("closing:start", "closing:worker-stop", "closing:close"), events)
            assertNull(controller.state.value.session)
        }
    }

    @Test
    fun cleanupFailureDoesNotLoseTheCloseAction() = runBlocking {
        withTimeout(5000) {
            val session = Session(Path.of("failed-close"), mutableListOf(), failRelease = true)
            val controller =
                DesktopController(
                    Selection(session.directory),
                    WorkspaceSessionFactory { session },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            session.started.await()
            controller.shutdown()
            job.join()
            assertTrue(session.closed.isCompleted)
            assertNotNull(controller.state.value.error)
            Unit
        }
    }

    @Test
    fun graphicalLoginWaitsForTheBootHostToReleaseItsLock() = runBlocking {
        val directory = Files.createTempDirectory("ultima-handoff-")
        try {
            val boot = DesktopResources.open(directory)
            val desktop = async(start = CoroutineStart.UNDISPATCHED) {
                openAfterBootTerminal(directory, marker = directory)
            }
            try {
                assertFalse(desktop.isCompleted)
                assertFailsWith<WorkspaceAlreadyOpen> { openAfterBootTerminal(directory, marker = null) }
            } finally {
                boot.close()
            }
            withTimeout(3_000) { desktop.await() }.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun realSessionFactoryRejectsDuplicateOpenAndReleasesTheDirectory() = runBlocking {
        val directory = Files.createTempDirectory("ultima-session-test-")
        val factory = DesktopSessionFactory()
        try {
            val first = factory.open(directory)
            try {
                assertFailsWith<WorkspaceAlreadyOpen> { factory.open(directory) }
            } finally {
                first.close()
            }
            factory.open(directory).close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
