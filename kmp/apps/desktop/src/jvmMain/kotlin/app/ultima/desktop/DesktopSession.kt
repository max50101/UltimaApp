package app.ultima.desktop

import app.ultima.data.*
import app.ultima.domain.*
import app.ultima.platform.desktop.*
import app.ultima.presentation.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

internal class DesktopSession(
    private val resources: DesktopResources,
    private val board: TaskBoardPresenter,
    private val activity: ActivityPresenter,
    private val server: ServerPresenter,
    private val sync: ServerSync,
    private val focus: FocusPresenter,
    private val inbox: InboxPresenter,
    private val files: FileTransferPresenter,
    private val terminals: TerminalsPresenter,
    private val terminalHost: TerminalHost,
    private val terminalSharing: TerminalSharing,
    /** The emulator host; its adb processes belong to this workspace session. */
    private val screens: AutoCloseable,
    override val initiallyLocked: Boolean,
    /** Announces the server on the local network while connected (ADR-032); runs until cancelled. */
    private val announce: suspend () -> Unit,
) : WorkspaceSession {
    override val directory
        get() = resources.directory

    override val boardState
        get() = board.state

    override val activityState
        get() = activity.state

    override val serverState
        get() = server.state

    override val fileState
        get() = files.state

    override val inboxState
        get() = inbox.state

    override val focusState
        get() = focus.state

    override val terminalState
        get() = terminals.state

    override suspend fun run(onUnlocked: () -> Unit) {
        try {
            // Recover previous process leases even when the account workspace is locked.
            focus.recover()
            coroutineScope {
                launch { LinuxHost.heartbeat(terminalHost) }
                launch { server.run() }
                launch {
                    if (initiallyLocked) {
                        server.state.first { it.status.connected }
                        onUnlocked()
                    }
                    coroutineScope {
                        launch {
                            board.start()
                            activity.run()
                        }
                        launch { focus.run() }
                        launch { inbox.run() }
                        launch { files.run() }
                        launch { terminals.run() }
                        launch {
                            combine(activity.state, terminals.state) { shown, terminal ->
                                WorkspaceDestination.TERMINALS in shown.hidden && terminal.preferences.startNew
                            }.distinctUntilChanged().collect { disable ->
                                if (disable) terminals.handle(TerminalsIntent.StartNew(false))
                            }
                        }
                        // Nothing of a screen the user has hidden may stay shown to other devices
                        // or keep looking for emulators: its switches are not even drawn then.
                        // Watched as state, so it also holds for a choice stored earlier and
                        // applied when the workspace opens.
                        launch {
                            combine(activity.state, terminals.state) { shown, terminal ->
                                    Triple(WorkspaceDestination.TERMINALS in shown.hidden, terminal.pane.offer, terminal.pane.open) to
                                        (terminal.pane.windows to terminal.choosingWindow)
                                }
                                .distinctUntilChanged()
                                .collect { (switches, windowState) ->
                                    val (windows, choosing) = windowState
                                    val (hidden, offer, open) = switches
                                    if (hidden) terminals.handle(TerminalsIntent.FileAccess(TerminalFolder()))
                                    if (hidden) terminals.state.value.appAccess.keys.forEach {
                                        terminals.handle(TerminalsIntent.TerminalAppAccess(it, AppAccess.OFF))
                                    }
                                    if (hidden && choosing) terminals.handle(TerminalsIntent.StopWindow)
                                    if (hidden && offer) terminals.handle(TerminalsIntent.OfferScreens(false))
                                    if (hidden && open) terminals.handle(TerminalsIntent.Pane(false))
                                    // An emulator's window (ADR-040) closes with the pane, which stays closed.
                                    if (hidden) windows.forEach { terminals.handle(TerminalsIntent.AttachScreen(it, show = false)) }
                                }
                        }
                        launch { announce() }
                    }
                }
                awaitCancellation()
            }
        } finally {
            // The nested scope has joined all workers before releasing owned process pauses.
            withContext(NonCancellable) {
                try {
                    focus.close()
                } finally {
                    // Shells belong to this workspace session; none may outlive it.
                    try {
                        terminalHost.closeAll()
                    } finally {
                        screens.close()
                    }
                }
            }
        }
    }

    override suspend fun handleBoard(intent: BoardIntent) {
        val timedTaskId = activity.state.value.time.running?.taskId
        val before = board.state.value.tasks.find { it.id == timedTaskId }
        board.handle(intent)
        val after = board.state.value.tasks.find { it.id == timedTaskId }
        activity.taskChanged(before, after)
    }

    override suspend fun handleActivity(intent: ActivityIntent) {
        activity.handle(intent)
        if (WorkspaceDestination.INBOX in activity.state.value.hidden) terminalSharing.stopFolder()
        // Nothing may stay shared from a screen the user has hidden.
        if (WorkspaceDestination.TERMINALS in activity.state.value.hidden)
        {
            if (terminals.state.value.preferences.startNew)
                terminals.handle(TerminalsIntent.StartNew(false))
            terminals.state.value.sharing.shares.keys.forEach {
                terminals.handle(TerminalsIntent.Share(it, false))
            }
        }
    }

    override suspend fun handleServer(intent: ServerIntent) = server.handle(intent)

    override suspend fun handleFocus(intent: FocusIntent) = focus.handle(intent)

    override suspend fun handleInbox(intent: InboxIntent) = inbox.handle(intent)

    override suspend fun previewInboxImage(id: String) = files.preview(id)

    override suspend fun handleFiles(intent: FileIntent) = files.handle(intent)

    override suspend fun handleTerminals(intent: TerminalsIntent) = terminals.handle(intent)

    override suspend fun shareFolder(folder: SharedFolder) {
        check(WorkspaceDestination.INBOX !in activity.state.value.hidden)
        terminalSharing.shareFolder(folder)
        if (WorkspaceDestination.INBOX in activity.state.value.hidden) terminalSharing.stopFolder(folder.id)
    }
    override suspend fun stopFolder(id: String) = terminalSharing.stopFolder(id)
    override suspend fun localFiles(folder: SharedFolder, query: String) = terminalHost.folderFiles(folder, query)
    override suspend fun prepareResults(device: String, session: String) = terminals.prepareResults(device, session)
    override suspend fun results(device: String?, scope: String, query: String): String =
        when {
            device != null -> terminalSharing.results(device, scope, query)
            scope.startsWith("D:") && query == "detect" ->
                if (terminalHost.android(scope.drop(2), "info") { _, _ -> true } == "[]") "no" else "yes"
            scope.startsWith("D:") -> terminalHost.android(scope.drop(2), query) { _, _ -> true }
            scope.startsWith("C:") -> terminalHost.codex(scope.drop(2), scope, query) { true }
            scope.startsWith("S:") && query == "activity" ->
                terminalHost.activity(scope.drop(2)).let { "${it.first} ${it.second}" }
            scope.startsWith("S:") -> terminalHost.localTerminalResults(scope.drop(2), query)
            else -> terminalHost.results(scope.startsWith("P:"), scope.drop(2), query)
        }

    override fun terminalIo(id: String) = terminalHost.io(id)

    override fun remoteTerminalIo(remote: RemoteTerminal) = terminalSharing.view(remote)

    override fun emulatorSource(id: String) =
        EmulatorSource(
            terminals.video(id),
            terminals.frames(id),
            // An emulator of another device comes as video only.
            hasStills = !id.startsWith("remote:"),
            hdVideo = terminals.video(id, hd = true),
            performanceVideo = terminals.video(id, appQuality = ScreenQuality.PERFORMANCE),
        ) {
            terminals.requestKeyFrame(id)
        }

    override suspend fun logout() = sync.logout()

    override fun close() = resources.close()
}
