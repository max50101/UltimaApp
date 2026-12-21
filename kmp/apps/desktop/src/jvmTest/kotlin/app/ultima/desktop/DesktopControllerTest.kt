package app.ultima.desktop

import app.ultima.platform.desktop.WorkspaceSelection
import app.ultima.presentation.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

class DesktopControllerTest {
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
                yield()
                assertFalse("second:file" in events)
                controller.sendFiles(second.directory, FileIntent.Refresh)
                yield()
                assertTrue("second:file" in events)
            } finally {
                job.cancelAndJoin()
            }
            assertTrue(second.closed.isCompleted)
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
