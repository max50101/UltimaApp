package app.ultima.desktop

import app.ultima.domain.RemoteTerminal
import app.ultima.domain.SharedFolder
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

    suspend fun previewInboxImage(id: String): ByteArray = error("Preview unavailable")

    suspend fun handleFiles(intent: FileIntent)

    suspend fun handleTerminals(intent: TerminalsIntent)

    /** Byte stream for the terminal widget; null once that session is closed. */
    suspend fun shareFolder(folder: SharedFolder) { error("Unavailable") }
    suspend fun stopFolder(id: String) {}
    suspend fun localFiles(folder: SharedFolder, query: String): String = error("Unavailable")
    suspend fun prepareResults(device: String, session: String): String = ""
    suspend fun results(device: String?, scope: String, query: String): String = error("Results unavailable")
    fun terminalIo(id: String): TerminalIo?

    /** Read-only stream of a session another device shares with this one. */
    fun remoteTerminalIo(remote: RemoteTerminal): TerminalIo

    /** The screen of an emulator shown in the emulator pane; read only while collected. */
    fun emulatorSource(id: String): EmulatorSource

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
