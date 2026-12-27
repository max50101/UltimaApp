package app.ultima.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Most shell sessions one workspace may have open at once. */
const val TERMINAL_SESSION_LIMIT = 6

/** Longest tab title; the same limit the server applies to a shared title. */
const val TERMINAL_TITLE_LIMIT = 80

const val TERMINAL_FONT_DEFAULT = 14
const val TERMINAL_FONT_MIN = 8
const val TERMINAL_FONT_MAX = 28

/** Terminal choices of this device. */
data class TerminalPreferences(
    /** A new terminal is shared with the account's other devices at once. Off unless chosen. */
    val shareNew: Boolean = false,
    val fontSize: Int = TERMINAL_FONT_DEFAULT,
    /** A new terminal shared at once also lets those devices type. Off unless chosen; needs [shareNew]. */
    val typeNew: Boolean = false,
    /** Remote starts require both sharing and typing. Only this device can enable them. */
    val startNew: Boolean = false,
    /** The verifier itself stays in this computer's key store. */
    val startPassword: Boolean = false,
    val detached: Boolean = false,
)

/** Kept in the workspace's local database only: never synchronized, never in the outbox. */
interface TerminalSettings {
    suspend fun load(): TerminalPreferences

    suspend fun save(preferences: TerminalPreferences)

    /** Local sidebar order, keyed by source computer (null for this computer) and project. */
    suspend fun loadProjectPins(): Set<Pair<String?, String>>
    suspend fun saveProjectPins(pins: Set<Pair<String?, String>>)

    suspend fun loadChatPins(): Set<Pair<String?, String>>
    suspend fun saveChatPins(pins: Set<Pair<String?, String>>)
}

/** One authenticated inbound stream. No shell output, commands or window titles. */
data class RemoteConnection(
    val deviceId: String, val name: String, val resource: String, val address: String?, val at: Long,
    val connected: Boolean = true,
)

interface ConnectionLog {
    val active: StateFlow<List<RemoteConnection>>
    val history: StateFlow<List<RemoteConnection>>
    val warning: StateFlow<String?>
    suspend fun run()
    suspend fun flush()
}

enum class TerminalAuditKind {
    /** Typing from other devices was turned on for a session. */
    ALLOWED,
    /** It ended: switched off, the share stopped, the session closed or the connection ended. */
    STOPPED,
    /** One device's typing period, from its first keystroke to its detach or the stop. */
    TYPING,
    /** One device watched an emulator of this computer (ADR-039), from attaching to leaving. */
    SCREEN_WATCHED,
    /** One device controlled an emulator while watching; `bytes` counts its input events. */
    SCREEN_CONTROLLED,
    /** A confirmed device asked this computer to open a terminal. */
    STARTED_REMOTELY,
}

/** One line of the local typing log (ADR-033). Never holds what was typed. */
data class TerminalAuditEntry(
    val kind: TerminalAuditKind,
    val startedAt: Long,
    val endedAt: Long,
    val sessionTitle: String,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val bytes: Long = 0,
)

/** How many log lines are kept; older ones are deleted when a line is added. */
const val TERMINAL_AUDIT_ROWS = 200

/** Kept in the workspace's local database only: never synchronized, never in the outbox. */
interface TerminalAudit {
    suspend fun record(entry: TerminalAuditEntry)

    /** Newest first, at most [TERMINAL_AUDIT_ROWS]. */
    suspend fun recent(): List<TerminalAuditEntry>
}

data class TerminalSession(
    val id: String,
    val title: String,
    val cols: Int,
    val rows: Int,
    val running: Boolean,
    /**
     * The name the user gave it, or its number. Unlike [title], never set by the shell, which may
     * put the running command line there; used where nothing typed may be kept, such as the log.
     */
    val label: String = title,
)

/** Byte-level access to one session for a terminal widget. */
interface TerminalIo {
    /**
     * Each collection first receives the recent output the session kept, then everything new, so a
     * widget attached late still shows the current screen. A slow collector never slows the shell.
     */
    val output: Flow<ByteArray>

    /**
     * Like [output], but the first element is a clean redraw of the current screen with recent
     * scrollback, at most [maxBytes] long and meant for a freshly reset terminal, instead of the
     * raw history. Everything printed after that moment follows, with nothing lost in between.
     */
    fun screenThenOutput(maxBytes: Int): Flow<ByteArray>

    fun input(bytes: ByteArray)

    fun resize(cols: Int, rows: Int)
}

/** Live controls and publishing always target the PTY, even in a project gallery. */
fun isGalleryQuery(query: String) = query == "list" || query.startsWith("thumb ") || query.startsWith("read ")

/** Shell sessions started and owned by this application; nothing here uses the network. */
interface TerminalHost {
    fun projectActivity(): List<ProjectChatActivity> = emptyList()
    /** The authenticated viewer identifies receipts across grant renewal. Uploads stay grant-bound. */
    suspend fun codex(thread: String, grant: String, query: String, viewer: String = grant,
        queuedAllowed: (suspend () -> Boolean)? = null, allowed: suspend () -> Boolean): String =
        throw SyncFailure("Native Codex is unavailable on this computer.")

    /** Only the local owner may bypass the per-project authorization check. */
    suspend fun localTerminalResults(session: String, query: String): String = terminalResults(session, query) { true }

    suspend fun terminalResults(session: String, query: String, canReadHistory: (String) -> Boolean): String =
        results(false, session, query)

    /** Completed Codex turns and screenshot revisions only, never terminal output or filenames. */
    suspend fun activity(id: String): Pair<Long, Long> = error("Activity unavailable")
    suspend fun folderFiles(folder: SharedFolder, query: String): String = error("Files unavailable")
    /** Null/null checks project access, null/name checks startup, serial/name checks this emulator. */
    suspend fun android(id: String, query: String, allowed: suspend (String?, String?) -> Boolean): String =
        throw SyncFailure("Android project actions unavailable.")

    /** Read explicitly published outputs. Never interprets a viewer-supplied path. */
    suspend fun results(project: Boolean, id: String, query: String): String = error("Results unavailable")
    suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean = { true }): ProjectPage =
        throw SyncFailure("Projects unavailable.")
    suspend fun startProject(request: ProjectRequest, allowed: () -> Boolean = { true }): ProjectSession =
        throw SyncFailure("Projects unavailable.")

    suspend fun start(): String

    suspend fun close(id: String)

    /**
     * Names a session. Without a name of its own a session shows the title its shell sets, or
     * "Terminal N" when the shell sets none; a null or blank [title] returns to that.
     */
    suspend fun rename(id: String, title: String?)

    /** A new value whenever a session starts, closes, ends by itself or changes size. */
    val sessions: StateFlow<List<TerminalSession>>

    /** Local sidebar metadata only. Never include a path or change the shared terminal label. */
    val sessionProjects: Flow<Map<String, ProjectRow>> get() = kotlinx.coroutines.flow.emptyFlow()

    /** Null once the session has been closed. */
    fun io(id: String): TerminalIo?

    suspend fun closeAll()
}

enum class RelayState {
    OFFLINE,
    CONNECTING,
    ONLINE,
    UNSUPPORTED,
}

/**
 * A session another device of the account shares with this one. It can be watched; it accepts
 * typing from this device only while [input] is true (ADR-033).
 */
data class RemoteTerminal(
    val sourceDeviceId: String,
    val sourceName: String,
    val id: String,
    val title: String,
    val cols: Int,
    val rows: Int,
    val input: Boolean = false,
    /** Confirmed by the host for the current attachment. */
    val canClose: Boolean = false,
)

/**
 * One shared session: the devices it was shared with, how many of them are watching now, whether
 * they may type into it, and which of them typed in the last few seconds.
 */
data class TerminalShare(
    val recipients: List<String>,
    val viewers: Int,
    val typing: Boolean = false,
    val typingNow: Set<String> = emptySet(),
    /** A single authorized viewer controls this PTY's grid. */
    val viewerControlsSize: Boolean = false,
    /** Host-opened session with one writable viewer eligible for temporary sizing. */
    val fitCandidate: String? = null,
)

/** A confirmed computer that offers remote starts on the current encrypted connection. */
data class RemoteStarter(
    val deviceId: String, val name: String, val password: Boolean, val remembered: Boolean = false,
) {
    val needsPassword get() = password && !remembered
}

/** Local to this workspace. Only the id and last path component go to the recipient. */
data class SharedFolder(val id: String, val path: String, val name: String, val key: String, val viewer: String)

/** Round trip to a verified computer over the current relay connection. */
data class ChatPing(val device: String, val millis: Long)

data class TerminalSharingStatus(
    val linked: Boolean = false,
    val relay: RelayState = RelayState.OFFLINE,
    /** By session id. A share survives a lost connection and is published again on reconnect. */
    val shares: Map<String, TerminalShare> = emptyMap(),
    /** Other active devices of the linked account; the possible recipients. */
    val devices: List<PairedDevice> = emptyList(),
    val notice: String? = null,
    /**
     * Sessions other devices share with this one. The last known list is kept while the connection
     * is lost and for a short time after it returns, so a watched terminal does not disappear.
     */
    val remote: List<RemoteTerminal> = emptyList(),
    /** The current server stream carries typing; false while offline or on an older server. */
    val typingAvailable: Boolean = false,
    /** Why the last thing typed here into a remote terminal was not sent, until the next one is. */
    val typingNotice: String? = null,
    val starters: List<RemoteStarter> = emptyList(),
    val emulatorHosts: Map<String, String> = emptyMap(),
    val emulatorRelay: Boolean = false,
    /** Local session ID to the name of the device which requested it. */
    val startedFrom: Map<String, String> = emptyMap(),
    val startLocked: Boolean = false,
    val startUnavailable: Boolean = false,
    val filePeers: Set<String> = emptySet(),
    val folders: List<SharedFolder> = emptyList(),
    val routeLabel: String = "",
    val streamRoute: String = "",
    val chatPing: ChatPing? = null,
)

enum class ComputerCommand(val label: String) {
    STATUS("Refresh"), LOCK_DESKTOP("Lock desktop"), RESTART_APP("Restart Ultima"), RESTART_SERVER("Restart server"),
    REBOOT("Restart computer"), POWER_OFF("Shut down")
}

enum class DesktopStatus(val label: String) {
    SIGNED_IN("Signed in"), LOCKED("Locked"), GREETER("Sign-in screen"), UNKNOWN("Unknown")
}

class ComputerReport private constructor(
    val token: String,
    val metrics: List<String>,
    val actions: List<ComputerCommand>,
    val desktop: DesktopStatus,
    val rustDeskId: String?,
) {
    companion object {
        fun parse(wire: String): ComputerReport? {
            val fields = wire.split('|')
            if (fields.size != 12 || fields.first() == ProjectRequest.ROOT ||
                !Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}").matches(fields.first())) return null
            val metrics = fields.subList(1, 11)
            if (metrics.take(5).any { (it.toLongOrNull() ?: -1) < 0 } || metrics[1].toLong() > 100 ||
                metrics.drop(5).any { !Regex("[a-z-]{1,30}").matches(it) }) return null
            val actions = fields.last().split(',')
            val marker = actions.filter { it.startsWith("DESKTOP_") }.singleOrNull()
            val desktop = DesktopStatus.entries.find { "DESKTOP_${it.name}" == marker } ?: DesktopStatus.UNKNOWN
            val console = actions.filter { it.startsWith("RUSTDESK_") }.singleOrNull()
                ?.removePrefix("RUSTDESK_")?.takeIf { Regex("[0-9]{6,12}").matches(it) }
            return ComputerReport(fields.first(), metrics, ComputerCommand.entries.filter {
                it != ComputerCommand.STATUS && it.name in actions &&
                    (it != ComputerCommand.LOCK_DESKTOP || desktop == DesktopStatus.SIGNED_IN)
            }, desktop, console)
        }
    }
}

/**
 * View-only sharing of local sessions with chosen paired devices through the server (ADR-026).
 * Output leaves this device only while at least one viewer is watching.
 */
interface TerminalSharing {
    suspend fun computer(deviceId: String, password: String, command: ComputerCommand, token: String): String =
        throw SyncFailure("Computer status unavailable.")

    suspend fun shareFolder(folder: SharedFolder) { throw SyncFailure("Files unavailable.") }
    suspend fun stopFolder(id: String? = null) {}
    suspend fun results(source: String, scope: String, query: String): String = error("Results unavailable")
    /** Owns the server stream; returns only on cancellation. */
    suspend fun run()

    val status: StateFlow<TerminalSharingStatus>

    /** Ends a wait between connection attempts, so the next attempt starts at once. */
    fun reconnectNow()

    /** [reenable] must only be requested by a local user switching starts on. */
    suspend fun configureStarts(
        preferences: TerminalPreferences,
        password: String? = null,
        reenable: Boolean = false,
    ) {}

    suspend fun allowEmulatorStarts(enabled: Boolean) {}
    suspend fun remoteAvds(deviceId: String): List<String> = throw SyncFailure("Emulator discovery unavailable.")
    suspend fun stopAvd(deviceId: String, serial: String, name: String): Unit =
        throw SyncFailure("Remote emulator stop unavailable.")
    suspend fun startAvd(deviceId: String, id: String, headless: Boolean): Unit =
        throw SyncFailure("Remote emulator start unavailable.")

    suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage =
        throw SyncFailure("Remote projects unavailable.")
    suspend fun startProject(deviceId: String, password: String, request: ProjectRequest): RemoteTerminal =
        throw SyncFailure("Remote projects unavailable.")

    /** Opens the target's default shell. The caller must not store the password. */
    suspend fun startRemote(deviceId: String, password: String): RemoteTerminal =
        throw SyncFailure("This device cannot start a remote terminal.")

    suspend fun closeRemote(deviceId: String, sessionId: String, password: String): Unit =
        throw SyncFailure("Remote close unavailable.")

    suspend fun share(id: String, recipientDeviceIds: List<String>)

    /**
     * Shares with every other active device of the account, including devices paired later and
     * without devices revoked later, until sharing is stopped.
     */
    suspend fun shareWithAll(id: String)

    suspend fun stopSharing(id: String)

    /**
     * Lets the recipients of a shared session type into it, or stops them at once. Off for every
     * new share; also ends with the share, the session and the server stream. Throws
     * [SyncFailure] when the session is not shared or the server does not carry typing.
     */
    suspend fun allowTyping(id: String, allowed: Boolean)

    /** Local consent for this attachment only. Does not confer typing or session ownership. */
    suspend fun fitToViewer(id: String, viewer: String, enabled: Boolean) {
        throw SyncFailure("This host does not support fitting the viewer.")
    }

    /**
     * Access to a remote session. Collecting [TerminalIo.output] starts watching and cancelling it
     * stops. [TerminalIo.input] reaches the source only while watching and while the session
     * accepts typing. The host decides whether to honor viewport requests. Nothing is stored.
     */
    fun view(remote: RemoteTerminal): TerminalIo
}
