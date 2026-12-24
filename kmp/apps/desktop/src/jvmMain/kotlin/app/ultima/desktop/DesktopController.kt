package app.ultima.desktop

import app.ultima.platform.desktop.WorkspaceSelection
import app.ultima.presentation.*
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class DesktopState(
    val session: WorkspaceSession? = null,
    val directory: Path? = null,
    val locked: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

/** Serializes directory changes; workers always finish before logout or resource closure. */
internal class DesktopController(
    private val selection: WorkspaceSelection,
    private val sessions: WorkspaceSessionFactory,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutableState = MutableStateFlow(DesktopState())
    val state = mutableState.asStateFlow()
    private val actions = Channel<WorkspaceAction>(Channel.UNLIMITED)
    private var active: ActiveWorkspace? = null
    private val stopped = CompletableDeferred<Unit>()
    private var receivedAction: WorkspaceAction? = null

    private data class ActiveWorkspace(val session: WorkspaceSession, val scope: CoroutineScope)

    fun request(action: WorkspaceAction) {
        actions.trySend(action)
    }

    fun sendBoard(intent: BoardIntent) = dispatch { handleBoard(intent) }

    fun sendActivity(intent: ActivityIntent) = dispatch { handleActivity(intent) }

    fun sendServer(intent: ServerIntent) = dispatch { handleServer(intent) }

    fun sendFiles(directory: Path, intent: FileIntent) {
        if (active?.session?.directory != directory) {
            mutableState.update { it.copy(notice = "Workspace changed; choose the file again.") }
            return
        }
        dispatch { handleFiles(intent) }
    }

    fun sendInbox(intent: InboxIntent) = dispatch { handleInbox(intent) }

    fun sendFocus(intent: FocusIntent) = dispatch { handleFocus(intent) }

    fun sendTerminals(intent: TerminalsIntent) = dispatch { handleTerminals(intent) }

    private fun dispatch(block: suspend WorkspaceSession.() -> Unit) {
        val workspace = active ?: return
        workspace.scope.launch { workspace.session.block() }
    }

    suspend fun shutdown() {
        actions.send(WorkspaceAction.Close)
        stopped.await()
    }

    suspend fun run() {
        try {
            runWorkspaces()
        } finally {
            stopped.complete(Unit)
        }
    }

    private suspend fun runWorkspaces() {
        var directory = withContext(io) { selection.initial() }
        while (currentCoroutineContext().isActive) {
            var session: WorkspaceSession? = null
            var next: WorkspaceAction? = null
            receivedAction = null
            mutableState.update { it.copy(session = null, error = null) }
            try {
                val opened = sessions.open(directory)
                session = opened
                directory = opened.directory
                mutableState.update {
                    it.copy(
                        session = opened,
                        directory = directory,
                        locked = opened.initiallyLocked,
                    )
                }
                next = serve(opened)
                if (next == WorkspaceAction.Logout) withContext(NonCancellable) { opened.logout() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update { it.copy(session = null, error = failureMessage(failure)) }
            } finally {
                active = null
                mutableState.update { it.copy(session = null) }
                withContext(NonCancellable + io) { session?.close() }
            }
            // Failed services release the directory before waiting for Retry/Open.
            val action = next ?: receivedAction ?: actions.receive()
            if (action == WorkspaceAction.Close) break
            if (action is WorkspaceAction.Open) {
                directory = action.directory
                if (!withContext(io) { selection.select(directory) }) {
                    mutableState.update {
                        it.copy(
                            notice =
                                "Workspace opened, but its location could not be saved for next launch."
                        )
                    }
                }
            }
        }
    }

    private suspend fun serve(session: WorkspaceSession): WorkspaceAction = coroutineScope {
        // A locked X11 desktop can stall Compose's event loop. Keep the relay and the
        // session's intent handlers serialized off that loop, under the same parent job.
        val workers = this + Dispatchers.Default.limitedParallelism(1)
        active = ActiveWorkspace(session, workers)
        workers.launch { session.run { mutableState.update { it.copy(locked = false) } } }
        try {
            actions.receive().also { receivedAction = it }
        } finally {
            active = null
            mutableState.update { it.copy(session = null) }
            coroutineContext.cancelChildren()
            // coroutineScope joins its children before returning to logout/close.
        }
    }

    private fun failureMessage(failure: Exception): String =
        if (failure is WorkspaceAlreadyOpen) {
            "Ultima is already open for this workspace. Choose another workspace or use its existing window."
        } else {
            "Could not open this workspace. Existing data was preserved. Check storage access, choose another workspace, or retry."
        }
}
