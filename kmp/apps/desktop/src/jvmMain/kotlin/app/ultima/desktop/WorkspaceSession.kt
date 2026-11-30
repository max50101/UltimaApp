package app.ultima.desktop

import app.ultima.domain.RemoteTerminal
import app.ultima.domain.TerminalIo
import app.ultima.presentation.*
import java.nio.file.Path
import kotlinx.coroutines.flow.StateFlow

/** A single open directory and its services. The controller owns its coroutine lifetime. */
internal interface WorkspaceSession {
    val directory: Path
    val initiallyLocked: Boolean
    val boardState: StateFlow<TaskBoardState>
    val activityState: StateFlow<ActivityState>
    val serverState: StateFlow<ServerState>
    val fileState: StateFlow<FileTransferView>
    val inboxState: StateFlow<InboxState>
    val focusState: StateFlow<FocusState>
    val terminalState: StateFlow<TerminalsState>

    suspend fun run(onUnlocked: () -> Unit)

    suspend fun handleBoard(intent: BoardIntent)

    suspend fun handleActivity(intent: ActivityIntent)

    suspend fun handleServer(intent: ServerIntent)

    suspend fun handleFocus(intent: FocusIntent)

    suspend fun handleInbox(intent: InboxIntent)

    suspend fun handleFiles(intent: FileIntent)

    suspend fun handleTerminals(intent: TerminalsIntent)

    /** Byte stream for the terminal widget; null once that session is closed. */
    fun terminalIo(id: String): TerminalIo?

    /** Read-only stream of a session another device shares with this one. */
    fun remoteTerminalIo(remote: RemoteTerminal): TerminalIo

    /** Pictures of an emulator shown in the emulator pane; the screen is read while collected. */
    fun screenFrames(id: String): kotlinx.coroutines.flow.Flow<app.ultima.domain.ScreenPicture>

    suspend fun logout()

    fun close()
}

internal fun interface WorkspaceSessionFactory {
    suspend fun open(directory: Path): WorkspaceSession
}

internal sealed interface WorkspaceAction {
    data class Open(val directory: Path) : WorkspaceAction

    data object Logout : WorkspaceAction

    data object Retry : WorkspaceAction

    data object Close : WorkspaceAction
}
