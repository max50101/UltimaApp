package app.ultima.presentation

import app.ultima.domain.ComputerCommand
import app.ultima.domain.ComputerReport
import app.ultima.domain.ProjectChatActivity
import app.ultima.domain.ProjectRequest
import app.ultima.domain.ProjectRow
import app.ultima.domain.ProjectOp
import app.ultima.domain.ProjectPage
import app.ultima.domain.ProjectOverview
import app.ultima.domain.ProjectGitReport
import app.ultima.domain.ProjectLink
import app.ultima.domain.KeyTrust
import app.ultima.domain.TerminalFolder
import app.ultima.domain.TerminalCommands
import app.ultima.domain.ApplicationWindows
import app.ultima.domain.ScreenQuality
import app.ultima.domain.AppAccess
import app.ultima.domain.DesktopApp
import app.ultima.domain.DeviceScreen
import app.ultima.domain.EmulatorWindowBounds
import app.ultima.domain.DeviceScreenHost
import app.ultima.domain.DeviceScreenPreferences
import app.ultima.domain.DeviceScreenSettings
import app.ultima.domain.DeviceScreenIo
import app.ultima.domain.RemoteScreen
import app.ultima.domain.ScreenSharing
import app.ultima.domain.ScreenSharingStatus
import app.ultima.domain.SCREEN_PANE_SHARE_MAX
import app.ultima.domain.SCREEN_PANE_SHARE_MIN
import app.ultima.domain.ScreenInput
import app.ultima.domain.ScreenPicture
import app.ultima.domain.ScreenToolStatus
import app.ultima.domain.ScreenVideoUnit
import app.ultima.domain.TERMINAL_FONT_DEFAULT
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TERMINAL_FONT_MIN
import app.ultima.domain.TERMINAL_SESSION_LIMIT
import app.ultima.domain.ConnectionLog
import app.ultima.domain.RemoteConnection
import app.ultima.domain.TerminalAudit
import app.ultima.domain.TerminalAuditEntry
import app.ultima.domain.TerminalAuditKind
import app.ultima.domain.TerminalPreferences
import app.ultima.domain.TerminalSettings
import app.ultima.domain.TerminalHost
import app.ultima.domain.RelayState
import app.ultima.domain.RemoteTerminal
import app.ultima.domain.SyncFailure
import app.ultima.domain.TerminalSession
import app.ultima.domain.TerminalSharing
import app.ultima.domain.TerminalSharingStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class PaneLayout {
    /** The terminal on the left, the emulator on the right. */
    SIDE,
    /** The terminal above, the emulator below. */
    STACKED,
}

/**
 * One emulator the pane can show: of this computer ([owner] null) or of another device of the
 * account. [key] tells them apart; an emulator of this computer has its own id as the key.
 */
data class PaneScreen(
    val key: String,
    val title: String,
    val width: Int,
    val height: Int,
    /** The name of the device it runs on; null for this computer. */
    val owner: String? = null,
    /** Taps, swipes and keys are passed on. Always for this computer's own emulators. */
    val control: Boolean = true,
    val appQuality: ScreenQuality = ScreenQuality.BALANCED,
) {
    val application: Boolean get() = owner != null && key.substringAfterLast(':').startsWith("app-")
}

data class AvdCatalog(
    val hostId: String?,
    val ids: List<String> = emptyList(),
    val loading: Boolean = false,
    val starting: String? = null,
    val message: String? = null,
)

/** The emulator pane beside the terminal (ADR-039). */
data class EmulatorPaneState(
    /** False where this application cannot show emulators at all; the pane is then not offered. */
    val offered: Boolean = false,
    val open: Boolean = false,
    val layout: PaneLayout = PaneLayout.SIDE,
    /** The terminal's part of the split; the pane gets the rest. */
    val share: Float = 0.6f,
    /** The folder of the Android tools the user set by hand; empty when they are found by themselves. */
    val toolsPath: String = "",
    /** The running emulators of this computer; filled only while the pane is open. */
    val screens: List<DeviceScreen> = emptyList(),
    val selected: String? = null,
    /** Whether the Android tools were found; null while that is not known yet. */
    val tools: ScreenToolStatus? = null,
    /** True from opening the pane until the first look at the running emulators has answered. */
    val looking: Boolean = false,
    /** Emulators other devices of the account offer to this one. */
    val remote: List<RemoteScreen> = emptyList(),
    /** This computer's emulators that another device watches now: emulator id to the device names. */
    val watched: Map<String, List<String>> = emptyMap(),
    /** This device's choice: its running emulators are shown to the account's other devices. */
    val offer: Boolean = false,
    /** This device's choice: those devices may tap, swipe and type. Needs [offer]. */
    val control: Boolean = false,
    /** False where emulators cannot be shown to or from other devices at all. */
    val sharing: Boolean = false,
    /** The keys of the screens that are in a window of their own (ADR-040), in the order they were opened. */
    val windows: List<String> = emptyList(),
    val tiled: Boolean = false,
    val allowStarts: Boolean = false,
    val catalog: AvdCatalog? = null,
    val stopError: Pair<String, String>? = null,
    val windowBounds: Map<String, EmulatorWindowBounds> = emptyMap(),
) {
    /** Every emulator there is, in the pane or in a window, this computer's first. */
    val items: List<PaneScreen>
        get() =
            screens.map { PaneScreen(it.id, it.title, it.width, it.height) } +
                remote.map { PaneScreen(remoteKey(it), it.title, it.width, it.height, it.sourceName, it.control) }

    /** What the pane can show: every emulator that is not in a window. */
    val inPane: List<PaneScreen>
        get() = items.filterNot { it.key in windows }

    /** At most two live emulator streams. App windows stay separate. */
    val tiles: List<PaneScreen>
        get() {
            if (!open || !tiled) return emptyList()
            val devices = inPane.filterNot { it.application }
            val selectedDevice = devices.find { it.key == selected }
            return if (selectedDevice == null || selectedDevice in devices.take(2)) devices.take(2)
            else listOf(selectedDevice, devices.first())
        }

    /** [selected] holds the key of what the pane shows. */
    val shown: PaneScreen?
        get() = inPane.find { it.key == selected }
}

/** The pane's key of an emulator on another device; a local emulator id never begins like this. */
fun remoteKey(screen: RemoteScreen) = "remote:${screen.sourceDeviceId}:${screen.id}"

class ComputerResult(val request: Long, val report: ComputerReport?)

// A selected thread can display its local transcript before the host grants a scope.
data class NativeChatTarget(
    val device: String?, val project: String, val scope: String?, val thread: String,
    val openError: String? = null,
)

private const val HOST_UNAVAILABLE = "Project access is unavailable. The computer may be offline. Refresh Projects to try again."

enum class ProjectActivityStatus { LOADING, CURRENT, STALE, DENIED }

data class TerminalsState(
    val sessions: List<TerminalSession> = emptyList(),
    val selected: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val sharing: TerminalSharingStatus = TerminalSharingStatus(),
    /** The remote session being watched instead of a local one, while it stays shared. */
    val viewing: RemoteTerminal? = null,
    /** This device's choices: sharing of new terminals and the font size. */
    val preferences: TerminalPreferences = TerminalPreferences(),
    /** The local log of typing from other devices, newest first, ready to show. */
    val audit: List<String> = emptyList(),
    val pane: EmulatorPaneState = EmulatorPaneState(),
    val canShareWindow: Boolean = false,
    val filesAvailable: Boolean = false,
    val folder: TerminalFolder = TerminalFolder(),
    val appAccess: Map<DesktopApp, AppAccess> = emptyMap(),
    val choosingWindow: Boolean = false,
    val sharedWindow: String? = null,
    val windowControl: Boolean = false,
    val activeConnections: List<String> = emptyList(),
    val connectionHistory: List<String> = emptyList(),
    val connectionWarning: String? = null,
    val disconnectNotice: String? = null,
    val unavailableProjectHost: String? = null,
    val projectsOpen: Boolean = false,
    val readingProject: Boolean = false,
    val projectSource: String? = null,
    val projectActivity: List<ProjectChatActivity> = emptyList(),
    val projectActivityStatus: ProjectActivityStatus = ProjectActivityStatus.LOADING,
    val projectCatalogRevision: Long = 0,
    val seenReplies: Map<Pair<String?, String>, String> = emptyMap(),
    val nativeChat: NativeChatTarget? = null,
    val chatResultsScope: String? = null,
    val projectResults: Pair<String?, String>? = null,
    val projectResultsFor: String? = null,
    val androidScopes: Map<Pair<String?, String>, String> = emptyMap(),
    val androidPanel: Boolean = false,
    val androidScreen: String? = null,
    val projectSessions: Map<Pair<String?, String>, ProjectPage> = emptyMap(),
    val gitLinks: Map<Pair<String?, String>, ProjectLink> = emptyMap(),
    val gitReports: Map<Pair<String?, String>, ProjectGitReport> = emptyMap(),
    val projects: Map<String?, ProjectPage> = emptyMap(),
    val chatPins: Set<Pair<String?, String>> = emptySet(),
    val projectPins: Set<Pair<String?, String>> = emptySet(),
    // Imported folders can appear at the top before their catalog page has been read.
    val projectOffsets: Map<String?, Int> = emptyMap(),
    val chats: Map<Pair<String?, String>, ProjectPage> = emptyMap(),
    val localSessionProjects: Map<String, ProjectRow> = emptyMap(),
    val remoteSessionProjects: Map<Pair<String, String>, ProjectRow> = emptyMap(),
    val computer: ComputerResult? = null,
) {
    val canNavigateProjects get() = !busy || readingProject
    val canStart
        get() = sessions.size < TERMINAL_SESSION_LIMIT
}

sealed interface TerminalsIntent {
    data object DisconnectAll : TerminalsIntent
    data object CloseProjects : TerminalsIntent
    data class PinChat(val device: String?, val project: String, val thread: String, val pinned: Boolean) : TerminalsIntent
    data class PinProject(val device: String?, val id: String, val pinned: Boolean) : TerminalsIntent
    data class SawReply(val target: NativeChatTarget, val reply: String) : TerminalsIntent
    data object CloseChat : TerminalsIntent
    data object CloseResults : TerminalsIntent
    class Project(
        val device: String?, val request: ProjectRequest, val password: String = "",
        val forChat: NativeChatTarget? = null,
    ) : TerminalsIntent
    data class FileAccess(val folder: TerminalFolder) : TerminalsIntent
    data class TerminalAppAccess(val app: DesktopApp, val access: AppAccess) : TerminalsIntent
    data object ShareWindow : TerminalsIntent
    data object StopWindow : TerminalsIntent
    data object New : TerminalsIntent

    data class Select(val id: String) : TerminalsIntent

    /** Watch a session another device shares with this one. */
    data class View(val sourceDeviceId: String, val id: String) : TerminalsIntent

    data class Close(val id: String) : TerminalsIntent
    class CloseRemote(val device: String, val id: String, val password: String) : TerminalsIntent

    /** Shares with every other active device of the account, or stops sharing. */
    data class Share(val id: String, val shared: Boolean) : TerminalsIntent

    /** Names a terminal; a blank [title] returns to the title its shell sets. */
    data class Rename(val id: String, val title: String) : TerminalsIntent

    /** Whether a new terminal is shared with the account's other devices at once. */
    data class ShareNew(val enabled: Boolean) : TerminalsIntent

    /** Whether a new terminal shared at once also lets those devices type. */
    data class TypeNew(val enabled: Boolean) : TerminalsIntent

    data class StartNew(val enabled: Boolean) : TerminalsIntent

    // Regular classes so credentials do not enter a generated toString or UI state.
    class StartPassword(val password: String?) : TerminalsIntent

    class Computer(val request: Long, val deviceId: String, val password: String, val command: ComputerCommand,
                   val token: String = ProjectRequest.ROOT) : TerminalsIntent
    class StartRemote(val deviceId: String, val password: String = "") : TerminalsIntent

    /** Lets the devices a terminal is shared with type into it, or stops them at once. */
    data class AllowTyping(val id: String, val allowed: Boolean) : TerminalsIntent
    data class FitToViewer(val id: String, val viewer: String, val enabled: Boolean) : TerminalsIntent

    /** Font size one step up or down; zero returns to the default. */
    data class DetachWorkspace(val detached: Boolean) : TerminalsIntent
    data class Zoom(val step: Int) : TerminalsIntent

    /** Closes the selected local terminal; does nothing while a remote one is watched. */
    data object CloseSelected : TerminalsIntent

    /** Moves to the next or previous tab, local terminals first, wrapping around. */
    data class Step(val forward: Boolean) : TerminalsIntent

    /** Tries the server connection now instead of waiting for the next attempt. */
    data object Reconnect : TerminalsIntent

    /** Opens or closes the emulator pane. Emulators are looked for only while it is open. */
    data class Pane(val open: Boolean) : TerminalsIntent
    data class AllowEmulatorStarts(val enabled: Boolean) : TerminalsIntent
    data class ListAvds(val hostId: String?) : TerminalsIntent
    data class StopAvd(val key: String, val name: String) : TerminalsIntent
    data class StartAvd(val hostId: String?, val id: String, val headless: Boolean) : TerminalsIntent
    data object CloseAvds : TerminalsIntent

    data class ArrangePane(val layout: PaneLayout) : TerminalsIntent

    /** The border between terminal and pane was moved; [share] is the terminal's part. */
    data class ResizePane(val share: Float) : TerminalsIntent

    /** Where the Android tools are; blank to find them in the usual places. */
    data class ToolsPath(val path: String) : TerminalsIntent

    /** Whether this computer's running emulators are shown to the account's other devices. */
    data class OfferScreens(val enabled: Boolean) : TerminalsIntent

    /** Whether those devices may tap, swipe and type. Needs [OfferScreens]. */
    data class ControlScreens(val enabled: Boolean) : TerminalsIntent

    /** Show one or two emulators in place of the shell until the user returns to split view. */
    data class TileScreens(val enabled: Boolean) : TerminalsIntent

    /** Shows another running emulator in the pane. */
    data class ChooseScreen(val id: String) : TerminalsIntent

    /** Moves an emulator out of the pane into a window of its own (ADR-040). */
    data class DetachScreen(val key: String) : TerminalsIntent

    data class WindowBounds(val key: String, val bounds: EmulatorWindowBounds) : TerminalsIntent

    /**
     * Puts an emulator back into the pane; its window closes. With [show], as when the user asks
     * for it, the pane is opened and shows that emulator; without, the pane stays as it is.
     */
    data class AttachScreen(val key: String, val show: Boolean = true) : TerminalsIntent

    data class AndroidPanel(val open: Boolean, val screen: String? = null) : TerminalsIntent
    /**
     * A touch, key or text for an emulator: the one shown in the pane when [key] is null, else
     * the one with that key, which must be visible in a window, tile or project Android panel.
     */
    data class ScreenEvent(val event: ScreenInput, val key: String? = null) : TerminalsIntent
}

const val REMOTE_PROJECT_INTERVAL_MS = 5200L
private const val PIN_ERROR = "Couldn’t save pinned projects. Try again."

class TerminalsPresenter(
    private val host: TerminalHost,
    private val sharing: TerminalSharing? = null,
    private val settings: TerminalSettings? = null,
    private val audit: TerminalAudit? = null,
    /** Emulators of this computer for the pane beside the terminal; null where there are none. */
    private val screens: DeviceScreenHost? = null,
    /** Remembers the pane's layout and the tools folder on this device; null keeps them for the run only. */
    private val screenSettings: DeviceScreenSettings? = null,
    /** Shows this computer's emulators to other devices and theirs here; null where there is no server stream. */
    private val screenSharing: ScreenSharing? = null,
    private val applications: ApplicationWindows? = null,
    private val commands: TerminalCommands? = null,
    private val connections: ConnectionLog? = null,
    private val display: (Long) -> String = { it.toString() },
) {
    private val mutable =
        MutableStateFlow(
            TerminalsState(
                pane = EmulatorPaneState(offered = screens != null, sharing = screens != null && screenSharing != null),
                filesAvailable = commands != null,
                canShareWindow = applications != null && screenSharing != null,
            )
        )
    val state = mutable.asStateFlow()
    private val gate = Mutex()
    private val preferencesGate = Mutex()

    /** Follows the host and the sharing status as they change; never marks the screen busy. */
    suspend fun run() {
        try {
            runSession()
        } finally {
            // The relay has now finished detaching its viewers, including on workspace close.
            withContext(NonCancellable) { connections?.flush() }
        }
    }

    private suspend fun runSession() = coroutineScope {
        launch {
            // One bounded snapshot for the catalog. Never poll individual chats, which would
            // keep their processes alive and count this device as a viewer.
            state.map { snapshot ->
                val source = snapshot.projectSource
                val ready = source == null || snapshot.sharing.starters.any { it.deviceId == source && !it.needsPassword }
                Triple(snapshot.projectsOpen && ready && source in snapshot.projects, source, snapshot.projectCatalogRevision)
            }.distinctUntilChanged().collectLatest { (watch, source, revision) ->
                if (!watch) {
                    chatTargets.value = emptyMap()
                    mutable.update { it.copy(projectActivity = emptyList(), projectActivityStatus = ProjectActivityStatus.LOADING) }
                    return@collectLatest
                }
                while (isActive) {
                    val started = kotlin.time.TimeSource.Monotonic.markNow()
                    var denied = false
                    val rows = try {
                        if (source == null) host.projectActivity()
                        else {
                            val channel = checkNotNull(sharing)
                            val data = try { channel.results(source, ProjectChatActivity.SCOPE, "overview") }
                            catch (e: SyncFailure) {
                                if (e.accessDenied) throw e
                                channel.results(source, ProjectChatActivity.SCOPE, "activity")
                            }
                            ProjectChatActivity.decode(data)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        denied = e is SyncFailure && e.accessDenied
                        null
                    }
                    ensureActive()
                    if (denied) chatTargets.value = emptyMap()
                    else if (source != null && rows != null) {
                        // A read already in flight when a chat opens cannot report that chat closed.
                        // A timeout is not evidence that any of the tabs were closed either.
                        chatTargets.update { tabs ->
                            tabs.filterValues { tab ->
                                tab.attached >= started || rows.any {
                                    it.project == tab.target.project && it.thread == tab.target.thread
                                }
                            }
                        }
                    }
                    mutable.update {
                        when {
                            it.projectSource != source || !it.projectsOpen || it.projectCatalogRevision != revision -> it
                            denied -> it.copy(projectActivity = emptyList(), projectActivityStatus = ProjectActivityStatus.DENIED)
                            rows == null -> it.copy(projectActivityStatus = ProjectActivityStatus.STALE)
                            else -> it.copy(projectActivity = rows, projectActivityStatus = ProjectActivityStatus.CURRENT)
                        }
                    }
                    // A fresh catalog authorizes a new read. Never poll a denied grant.
                    if (denied) return@collectLatest
                    delay(if (source == null) 900L else 4000L)
                }
            }
        }
        settings?.let { stored ->
            preferencesGate.withLock {
                val loaded = stored.load().withStartPrerequisites()
                applyPreferences(loaded, restore = true)
                val pins = stored.loadProjectPins()
                val chats = stored.loadChatPins()
                mutable.update { it.copy(projectPins = pins, chatPins = chats) }
            }
        }
        connections?.let { log ->
            launch { log.run() }
            launch {
                log.active.collect { active ->
                    val lines = active.map { connectionLine(it, true) }
                    mutable.update { it.copy(activeConnections = lines, disconnectNotice = if (lines.isEmpty()) it.disconnectNotice else null) }
                }
            }
            launch {
                log.history.collect { history ->
                    val lines = history.map { connectionLine(it, false) }
                    mutable.update { it.copy(connectionHistory = lines) }
                }
            }
            launch { log.warning.collect { message -> mutable.update { it.copy(connectionWarning = message) } } }
        }
        launch {
            host.sessionProjects.distinctUntilChanged().collect { projects ->
                mutable.update { it.copy(localSessionProjects = projects) }
            }
        }
        if (sharing != null) launch { sharing.run() }
        commands?.let {
            val owner = this
            launch { it.serve({ mutable.value.folder }) { command ->
                if (command.startsWith("project\t")) {
                    try {
                        val request = ProjectRequest(ProjectOp.IMPORT, argument = command.substringAfter('\t'))
                        val row = host.projects(request, false).rows.single()
                        "Registered ${row.name}. Open Projects on a connected device."
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        "Could not register this directory."
                    }
                } else if (applications == null) "Window sharing requires macOS 14+ or Linux X11."
                else terminalCommand(owner, command)
            } }
        }
        applications?.let { windows ->
            launch {
                try {
                    windows.active.collect { app ->
                        mutable.update { it.copy(sharedWindow = app?.screen?.title, windowControl = app?.control == true) }
                    }
                } finally {
                    windows.stop()
                }
            }
        }
        // Restore before collecting either list. Both may already be available when we subscribe.
        launch {
            if (screens != null) restorePane(screens)
            if (screenSharing != null) launch { screenSharing.status.collect(::showShared) }
            if (screens != null) followScreens(screens)
        }
        // Lines are written when typing starts and ends; the shares change at the same moments.
        if (audit != null)
            launch {
                // Also when a device begins or stops watching an emulator: that is logged too.
                combine(
                        (sharing?.status ?: flowOf(TerminalSharingStatus())).map { it.shares to it.startedFrom },
                        (screenSharing?.status ?: flowOf(ScreenSharingStatus())).map { it.watched },
                    ) { shares, watched -> shares to watched }
                    .distinctUntilChanged()
                    .collect { loadAudit() }
            }
        combine(host.sessions, sharing?.status ?: flowOf(TerminalSharingStatus())) { sessions, shared ->
                sessions to shared
            }
            .collect { (sessions, shared) -> show(sessions, shared) }
    }

    /** The screen behind a pane key: an emulator of this computer, or one another device offers. */
    private fun io(key: String): DeviceScreenIo? {
        val remote = mutable.value.pane.remote.find { remoteKey(it) == key }
        return if (remote != null) screenSharing?.view(remote) else if (key.startsWith("remote:")) null else screens?.io(key)
    }

    /**
     * Still pictures of an emulator in the pane, for as long as they are collected. When the
     * emulator stops and one starts again under the same key, its pictures follow without a new
     * call. An emulator of another device has none.
     */
    fun frames(key: String): Flow<ScreenPicture> =
        flow {
            while (true) {
                // Ends when the emulator is forgotten; then wait for one to be listed again.
                io(key)?.frames?.let { emitAll(it) }
                delay(500)
            }
        }

    /** The video of an emulator in the pane, for as long as it is collected; follows it like [frames]. */
    fun video(key: String, hd: Boolean = false, appQuality: ScreenQuality? = null): Flow<ScreenVideoUnit> =
        flow {
            while (true) {
                io(key)?.let { emitAll(if (appQuality != null) it.videoAt(appQuality) else it.videoAt(hd)) }
                delay(500)
            }
        }

    /** For a picture that could not be decoded: asks the emulator's recording to start afresh. */
    fun requestKeyFrame(key: String) {
        io(key)?.requestKeyFrame()
    }

    /** What other devices offer and who watches this computer's emulators. */
    private fun showShared(shared: ScreenSharingStatus) {
        mutable.update { state ->
            val pane =
                state.pane.copy(remote = shared.remote, watched = shared.watched).let {
                    // Only a list that came on the open connection says what was withdrawn.
                    if (shared.listed) it.withoutLostWindows(remote = true) else it
                }
            // Something another device offers is shown by itself only in an open pane that shows
            // nothing. A closed pane keeps the user's choice, so reopening never lands on
            // another device's emulator in place of the one chosen before.
            state.copy(
                pane =
                    if (!pane.open || pane.shown != null || pane.looking) pane
                    else pane.copy(selected = pane.inPane.firstOrNull()?.key ?: pane.selected)
            )
        }
    }

    /**
     * A window closes for good when its emulator has stopped ([remote] false: this computer's)
     * or is no longer offered ([remote] true: other devices'). Only the side whose list is known
     * is looked at: a lost connection empties the list of other devices without anything being
     * withdrawn, and such a window comes back with its emulator.
     */
    private fun EmulatorPaneState.withoutLostWindows(remote: Boolean): EmulatorPaneState {
        val left = windows.filter { key -> key.startsWith("remote:") != remote || items.any { it.key == key } }
        return if (left.size == windows.size) this else copy(windows = left)
    }

    /** The remembered layout, sharing choices and tools folder. Starts no tool: the folder is only looked at. */
    private suspend fun CoroutineScope.restorePane(host: DeviceScreenHost) {
        val stored =
            paneGate.withLock {
                val stored =
                    try {
                        screenSettings?.load()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null // Not readable: the defaults apply for this run.
                    } ?: DeviceScreenPreferences()
                val starts = stored.offer && stored.allowStarts && sharing != null && screenSharing != null
                mutable.update {
                    it.copy(
                        appAccess = stored.appAccess,
                        pane =
                            it.pane.copy(
                                windows = stored.windows.filter { screenSharing != null || !it.startsWith("remote:") },
                                windowBounds = stored.windowBounds,
                                layout = if (stored.paneStacked) PaneLayout.STACKED else PaneLayout.SIDE,
                                share = stored.paneShare,
                                toolsPath = stored.toolsPath.orEmpty(),
                                offer = stored.offer,
                                allowStarts = starts,
                                control = stored.offer && stored.control,
                            )
                    )
                }
                allow(stored.offer, stored.control)
                sharing?.allowEmulatorStarts(starts)
                stored
            }
        if (screenSettings != null) launch(start = CoroutineStart.UNDISPATCHED) { rememberWindows(stored) }
        // Outside the gate: a folder that is slow to look at must not hold a switch back.
        val tools = locate(host, stored.toolsPath)
        mutable.update { state -> state.copy(pane = if (state.pane.toolsPath == stored.toolsPath.orEmpty()) state.pane.copy(tools = tools) else state.pane) }
    }

    /** Coalesce a drag, then flush the last change while the workspace database is still open. */
    private suspend fun rememberWindows(initial: DeviceScreenPreferences) {
        var saved = initial.windows to initial.windowBounds
        suspend fun flush() {
            paneGate.withLock {
                val pane = mutable.value.pane
                val latest = pane.windows to pane.windowBounds
                if (latest != saved && remember { it.copy(windows = latest.first, windowBounds = latest.second) })
                    saved = latest
            }
        }
        try {
            mutable.map { it.pane.windows to it.pane.windowBounds }.distinctUntilChanged().collect {
                if (it.first == saved.first) delay(250)
                withContext(NonCancellable) { flush() }
            }
        } finally {
            withContext(NonCancellable) { flush() }
        }
    }

    private suspend fun locate(host: DeviceScreenHost, path: String?): ScreenToolStatus =
        try {
            host.locate(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ScreenToolStatus(false, "The Android tools could not be looked for.")
        }

    private suspend fun allow(offer: Boolean, control: Boolean) {
        try {
            screenSharing?.allow(offer, offer && control)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Not applied; the switches show what was asked for and the next change tries again.
        }
    }

    /** One change of the pane's stored choices at a time, so none overtakes another. */
    private val paneGate = Mutex()

    /**
     * Changes what is stored for this device, starting from what is stored now and not from what
     * was read at start: the sharing choices in the same record are not this presenter's, and
     * must not be written back from an old copy. When the record cannot be read, nothing is
     * written, so a failure never replaces it with defaults.
     */
    private suspend fun rememberAccess(change: (DeviceScreenPreferences) -> DeviceScreenPreferences) {
        if (screenSettings != null && !remember(change)) {
            mutable.update { it.copy(error = "Access changed for this session only. Previous permissions may return after restart.") }
        }
    }

    private suspend fun remember(change: (DeviceScreenPreferences) -> DeviceScreenPreferences): Boolean {
        val store = screenSettings ?: return false
        return try {
            store.save(change(store.load()))
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false // The choice applies until the application closes.
        }
    }

    /**
     * Only the open pane and local windows need the local emulator list.
     */
    private suspend fun followScreens(host: DeviceScreenHost) = coroutineScope {
        mutable
            .map { it.androidPanel || it.pane.open || it.pane.windows.any { key -> !key.startsWith("remote:") } }
            .distinctUntilChanged()
            .collectLatest { needed ->
                if (!needed) {
                    mutable.update { it.copy(pane = it.pane.copy(screens = emptyList(), looking = false)) }
                    return@collectLatest
                }
                mutable.update { it.copy(pane = it.pane.copy(looking = true)) }
                // Looks at the folder again first: the tools may have been installed since.
                paneGate.withLock { locate(host, mutable.value.pane.toolsPath.ifEmpty { null }) }
                val tools =
                    try {
                        host.tools()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ScreenToolStatus(false, "The Android tools could not be checked.")
                    }
                mutable.update { it.copy(pane = it.pane.copy(tools = tools)) }
                // A host starts from an empty list and fills it with its first look, so an empty
                // list right after opening says nothing yet: the choice is kept and the pane keeps
                // looking for a moment before it says that no emulator runs.
                val settled = launch {
                    delay(LOOKING_MILLIS)
                    // No emulator of this computer turned up; one another device offers is shown.
                    mutable.update {
                        val pane = it.pane.copy(looking = false)
                        it.copy(pane = if (pane.shown != null) pane else pane.copy(selected = pane.inPane.firstOrNull()?.key ?: pane.selected))
                    }
                }
                host.listings.collect { listed ->
                    if (listed.isNotEmpty()) settled.cancel()
                    mutable.update { state ->
                        val looking = state.pane.looking && listed.isEmpty()
                        val pane = state.pane.copy(screens = listed, looking = looking).withoutLostWindows(remote = false)
                        state.copy(
                            pane =
                                // Keeps the choice while that emulator is there and in the pane, on
                                // this computer or another device, else the first the pane has.
                                if (looking || pane.shown != null) pane
                                else pane.copy(selected = pane.inPane.firstOrNull()?.key)
                        )
                    }
                }
            }
    }

    private companion object {
        /** How long an empty list after opening the pane still counts as "looking". */
        const val LOOKING_MILLIS = 4_000L
        const val TOOLS_PATH_LIMIT = 1_000
    }

    private val picker = Mutex()
    private val pickerJob = MutableStateFlow<Job?>(null)

    private val commandWindow = MutableStateFlow<DesktopApp?>(null)

    private suspend fun terminalCommand(owner: CoroutineScope, command: String): String {
        if (command == "apps") return DesktopApp.entries.joinToString("\n") {
            "${it.name.lowercase()} · ${mutable.value.appAccess[it] ?: AppAccess.OFF}"
        }
        if (command == "stop") {
            if (commandWindow.value == null) return "No terminal-launched share."
            val running = pickerJob.value
            handle(TerminalsIntent.StopWindow)
            running?.join()
            return "Sharing stopped. The application remains open."
        }
        val app = DesktopApp.entries.find { command == "open ${it.name.lowercase()}" } ?: return "Unknown app."
        val access = mutable.value.appAccess[app] ?: AppAccess.OFF
        if (access == AppAccess.OFF) return "Allow ${app.label} in Terminals → gear → Terminal app access on the host first."
        if (screenSharing?.status?.value?.available != true) return "The encrypted screen relay is offline."
        if (picker.isLocked) return "Another picker or share is open. Use ultima stop for a terminal-launched share."
        val ready = CompletableDeferred<Boolean>()
        val job = owner.launch(start = CoroutineStart.UNDISPATCHED) { shareWindow(app, access, ready) }
        job.invokeOnCompletion { ready.complete(false) }
        val opened = withTimeoutOrNull(45_000) { ready.await() }
        if (opened == null) job.cancelAndJoin()
        return if (opened == true) "Sharing ${app.label} ($access). Open it in Ultima → Terminals. Run ultima stop to end sharing."
        else "Could not open ${app.label}. Check the app and any messages on the host computer."
    }

    private suspend fun shareWindow(app: DesktopApp?, access: AppAccess, ready: CompletableDeferred<Boolean>? = null) {
        val windows = applications ?: return
        if (screenSharing?.status?.value?.available != true || !picker.tryLock()) return
        try {
            pickerJob.value = currentCoroutineContext().job
            commandWindow.value = app
            if (app != null && (access == AppAccess.OFF || mutable.value.appAccess[app] != access)) return
            mutable.update { it.copy(choosingWindow = true, error = null) }
            if (app == null) windows.choose()
            else coroutineScope {
                val started = launch(start = CoroutineStart.UNDISPATCHED) {
                    windows.active.first { it != null }
                    ready?.complete(true)
                }
                try { windows.open(app, access == AppAccess.CONTROL) } finally { started.cancel() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutable.update { it.copy(error = "Window sharing stopped. Check that the window is still visible and try again.") }
        } finally {
            commandWindow.value = null
            pickerJob.value = null
            mutable.update { it.copy(choosingWindow = false) }
            picker.unlock()
        }
    }

    private val stopGate = Mutex()

    private suspend fun stopEmulator(intent: TerminalsIntent.StopAvd) {
        if (!stopGate.tryLock()) return
        try {
            mutable.update { it.copy(pane = it.pane.copy(stopError = null)) }
            val pane = mutable.value.pane
            val target = pane.items.find { it.key == intent.key && it.title == intent.name && it.control && !it.application }
                ?: throw SyncFailure("This emulator is no longer available.")
            val remote = pane.remote.find { remoteKey(it) == target.key }
            if (remote == null) checkNotNull(screens).stopAvd(target.key, target.title)
            else {
                if (sharing == null || remote.sourceDeviceId !in sharing.status.value.emulatorHosts)
                    throw SyncFailure("Enable remote emulator starts and control in Privacy on the host.")
                sharing.stopAvd(remote.sourceDeviceId, remote.id, remote.title)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = (failure as? SyncFailure)?.message ?: "Unable to stop this emulator."
            mutable.update { it.copy(pane = it.pane.copy(stopError = intent.key to message)) }
        } finally {
            stopGate.unlock()
        }
    }

    private val catalogGate = Mutex()

    private suspend fun catalog(hostId: String?, start: TerminalsIntent.StartAvd? = null) {
        val host = screens ?: return
        if (!catalogGate.tryLock()) return
        try {
            val state = mutable.value
            if (!state.pane.open || (hostId != null && hostId !in state.sharing.emulatorHosts)) return
            val previous = state.pane.catalog
            if (start != null && (previous == null || previous.hostId != hostId || start.id !in previous.ids)) return
            val request = AvdCatalog(hostId, loading = start == null, starting = start?.id)
            mutable.update { it.copy(pane = it.pane.copy(catalog = request)) }
            fun finish(result: AvdCatalog?, key: String? = null) {
                mutable.update {
                    if (it.pane.catalog !== request) it
                    else it.copy(pane = it.pane.copy(catalog = result, selected = key ?: it.pane.selected))
                }
            }
            try {
                if (start == null) {
                    val ids = if (hostId == null) host.savedAvds() else checkNotNull(sharing).remoteAvds(hostId)
                    finish(AvdCatalog(hostId, ids))
                } else {
                    if (hostId == null) host.startAvd(start.id, start.headless)
                    else checkNotNull(sharing).startAvd(hostId, start.id, start.headless)
                    // The encrypted result and the screen listing can arrive in either order.
                    val key = withTimeoutOrNull(20_000) {
                        mutable.map { current ->
                            val pane = current.pane
                            if (hostId == null) pane.screens.find { it.title == start.id }?.id
                            else pane.remote.find { it.sourceDeviceId == hostId && it.title == start.id &&
                                !it.id.startsWith("app-") }?.let(::remoteKey)
                        }.filterNotNull().first()
                    } ?: throw SyncFailure("Started, but the display is not available yet. Check emulator sharing.")
                    finish(null, key)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                finish(AvdCatalog(hostId, message = (failure as? SyncFailure)?.message ?: "Android CLI did not respond."))
            }
        } finally {
            catalogGate.unlock()
        }
    }

    private var lastRemoteRequest: kotlin.time.TimeMark? = null

    // Starts, project commands and session edits share the relay's five-second cooldown.
    private suspend fun awaitRemoteRequest() {
        lastRemoteRequest?.let {
            val wait = REMOTE_PROJECT_INTERVAL_MS - it.elapsedNow().inWholeMilliseconds
            if (wait > 0) delay(wait)
        }
    }

    // Only an explicit open or refresh may renew history. Polling remains session-scoped.
    suspend fun prepareResults(device: String, session: String): String {
        val relay = sharing ?: return ""
        val project = mutable.value.remoteSessionProjects[device to session]?.id ?: return ""
        val fallback = "Showing session files only. Open Projects → Results to authorize project history."
        fun available() = relay.status.value.let { status ->
            status.starters.any { it.deviceId == device && !it.needsPassword } &&
                status.remote.any { it.sourceDeviceId == device && it.id == session && it.input }
        }
        try {
            if (relay.results(device, "S:$session", "history $project") != "renew") return ""
            if (!available()) return fallback
            awaitRemoteRequest()
            if (!available() || mutable.value.remoteSessionProjects[device to session]?.id != project) return fallback
            try {
                relay.projects(device, "", ProjectRequest(ProjectOp.RESULTS, project))
            } finally { lastRemoteRequest = kotlin.time.TimeSource.Monotonic.markNow() }
            return ""
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return fallback
        }
    }

    private suspend fun localOverview(id: String): ProjectOverview {
        val status = ProjectRequest(ProjectOp.GIT_STATUS, id)
        val git = ProjectGitReport.read(host.projects(status, false), status)
        val sessions = host.projects(ProjectRequest(ProjectOp.SESSIONS, id), false)
        val chats = try {
            host.projects(ProjectRequest(ProjectOp.CHATS, id), false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // A folder can still be opened when Codex isn't installed.
        }
        return ProjectOverview(git, sessions, chats)
    }

    // Only use project information already obtained from an authenticated Projects request.
    // These associations survive closing the picker, but never outlive a shared session.
    private fun TerminalsState.rememberRemoteProject(device: String?, project: String, sessions: List<String>): TerminalsState {
        if (device == null || sessions.isEmpty()) return this
        val row = projects[device]?.rows?.find { it.id == project } ?: return this
        return copy(remoteSessionProjects = remoteSessionProjects + sessions.associate { (device to it) to row })
    }

    // Only explicit host responses populate the cache. Overview polls can evict
    // closed chats without waiting on the management channel's cooldown.
    private class ChatTab(val target: NativeChatTarget) {
        val attached = kotlin.time.TimeSource.Monotonic.markNow()
    }

    private val chatTargets = MutableStateFlow<Map<Pair<String, String>, ChatTab>>(emptyMap())

    // Navigation must not queue behind a previous attach or its relay cooldown. Only
    // the host request takes the gate. Each selection owns its reply, including A → B → A.
    private suspend fun selectChat(intent: TerminalsIntent.Project) {
        val device = intent.device
        val request = intent.request
        val preview = NativeChatTarget(device, request.id, null, request.argument)
        mutable.update { state ->
            val saved = device?.let { chatTargets.value[it to request.argument] }
            val status = sharing?.status?.value
            val reuse = saved != null && saved.target.project == request.id &&
                saved.attached.elapsedNow().inWholeMinutes < 14 && state.projectsOpen &&
                state.projectSource == device && state.projectActivityStatus != ProjectActivityStatus.DENIED &&
                status?.relay == RelayState.ONLINE && status.starters.any { it.deviceId == device && !it.needsPassword }
            state.copy(projectsOpen = true, nativeChat = if (reuse) checkNotNull(saved).target else preview,
                chatResultsScope = null, projectResults = null, projectResultsFor = null,
                error = null, unavailableProjectHost = null)
        }
        if (mutable.value.nativeChat !== preview) return
        gate.withLock {
            if (mutable.value.nativeChat !== preview) return
            try {
                project(TerminalsIntent.Project(device, request, forChat = preview))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = (e as? SyncFailure)?.message ?: "Could not open this chat. Check Codex on the host."
                mutable.update {
                    if (it.nativeChat !== preview) it else it.copy(nativeChat = preview.copy(openError = message))
                }
            }
        }
    }

    private suspend fun project(intent: TerminalsIntent.Project) {
        val request = intent.request
        val device = intent.device
        if (!request.valid()) throw SyncFailure("Check the project name or folder.")
        val key = device to request.id
        val chat = intent.forChat
        if (chat != null) {
            require(device == chat.device && request.id == chat.project)
            require(request.op == ProjectOp.RESULTS ||
                (request.op == ProjectOp.CODEX && request.argument.isNotEmpty() && request.argument == chat.thread))
            if (!chat.isCurrent(mutable.value)) return
        }
        if (request.op == ProjectOp.LIST && (device != mutable.value.projectSource || intent.password.isNotEmpty()))
            chatTargets.value = emptyMap()
        if (request.op.git) mutable.update {
            val invalidate = request.op in setOf(ProjectOp.GIT_SYNC, ProjectOp.GIT_COMMIT, ProjectOp.GIT_SWITCH,
                ProjectOp.GIT_CREATE, ProjectOp.GIT_PULL)
            it.copy(gitReports = it.gitReports - key, gitLinks = if (invalidate) it.gitLinks - key else it.gitLinks)
        }
        val relay = if (device != null) {
            awaitRemoteRequest()
            if (chat != null && !chat.isCurrent(mutable.value)) return
            val connected = sharing ?: throw SyncFailure("Connect to the host computer.")
            val status = connected.status.value
            // A relay can be online before the first directory containing the remote starter.
            // Wait only for a catalog read, never defer a launch, mutation or password submission.
            if (request.op == ProjectOp.LIST && intent.password.isEmpty() && status.linked &&
                status.starters.none { it.deviceId == device } && status.devices.any { it.id == device && !it.revoked }) {
                if (status.relay != RelayState.ONLINE) connected.reconnectNow()
                withTimeoutOrNull(5000L) {
                    connected.status.first { next ->
                        !next.linked || next.devices.none { it.id == device && !it.revoked } ||
                            next.starters.any { it.deviceId == device }
                    }
                }
            }
            val target = connected.status.value.starters.find { it.deviceId == device }
                ?: throw SyncFailure(HOST_UNAVAILABLE)
            if (target.needsPassword != intent.password.isNotEmpty()) throw SyncFailure("Check the remote start password.")
            connected
        } else null
        try {
            if (request.launch) {
                if (device != null) {
                    val opened = checkNotNull(relay).startProject(device, intent.password, request)
                    mutable.update {
                        it.rememberRemoteProject(device, request.id, listOf(opened.id)).copy(
                            viewing = opened, pane = it.pane.copy(tiled = false), projectsOpen = false, nativeChat = null, chatResultsScope = null,
                            chats = emptyMap(), gitReports = emptyMap(), projectSessions = emptyMap())
                    }
                } else {
                    val opened = host.startProject(request)
                    mutable.update { it.copy(selected = opened.id, viewing = null, pane = it.pane.copy(tiled = false),
                        projectsOpen = false, nativeChat = null, chatResultsScope = null, chats = emptyMap(), gitReports = emptyMap(), projectSessions = emptyMap()) }
                    if (!opened.reused) shareNew(opened.id)
                }
                return
            }
            if (request.op == ProjectOp.CODEX) {
                val row = (if (device == null) host.projects(request, false)
                    else checkNotNull(relay).projects(device, intent.password, request)).rows.single()
                require(ProjectRequest.uuid.matches(row.id) && ProjectRequest.uuid.matches(row.name))
                require(request.argument.isEmpty() || row.name == request.argument)
                if (chat != null && !chat.isCurrent(mutable.value)) return
                val target = NativeChatTarget(device, request.id, "C:" + row.id, row.name)
                if (device != null) {
                    val tab = ChatTab(target)
                    chatTargets.update { tabs ->
                        val id = device to row.name
                        val updated = (tabs - id) + (id to tab)
                        if (updated.size > TERMINAL_SESSION_LIMIT) updated - updated.keys.first() else updated
                    }
                }
                mutable.update { state ->
                    if (chat != null && !chat.isCurrent(state)) return@update state
                    val saved = state.chats[key] ?: ProjectPage(emptyList())
                    val rows = if (saved.rows.any { it.id == row.name }) saved.rows else
                        listOf(app.ultima.domain.ProjectRow(row.name, "New chat", "")) + saved.rows
                    state.copy(nativeChat = target,
                        chatResultsScope = null, projectResults = null, projectResultsFor = null,
                        chats = state.chats + (key to saved.copy(rows = rows)))
                }
                return
            }
            if (request.op == ProjectOp.ANDROID) {
                val row = checkNotNull(relay).projects(checkNotNull(device), intent.password, request).rows.single()
                require(row.name == "Android" && ProjectRequest.uuid.matches(row.id))
                mutable.update { it.copy(androidScopes = it.androidScopes + (key to "D:" + row.id)) }
                return
            }
            if (request.op == ProjectOp.RESULTS) {
                val token = if (device == null) request.id
                    else checkNotNull(relay).projects(device, intent.password, request).rows.single().id
                require(ProjectRequest.uuid.matches(token))
                mutable.update {
                    when {
                        chat == null -> it.copy(projectResults = device to "P:$token", projectResultsFor = request.id)
                        it.nativeChat == chat -> it.copy(chatResultsScope = "P:$token")
                        else -> it
                    }
                }
                return
            }
            if (request.op == ProjectOp.OVERVIEW) {
                val overview = if (device == null) localOverview(request.id) else ProjectOverview.read(
                    checkNotNull(relay).projects(device, intent.password, request), request.id)
                mutable.update { state ->
                    state.rememberRemoteProject(device, request.id, overview.sessions.rows.map { it.id }).copy(
                        gitReports = state.gitReports + (key to overview.git),
                        projectSessions = state.projectSessions + (key to overview.sessions),
                        chats = overview.chats?.let { state.chats + (key to it) } ?: (state.chats - key),
                    )
                }
                return
            }
            val page = if (device == null) host.projects(request, false)
                else checkNotNull(relay).projects(device, intent.password, request)
            if (request.op == ProjectOp.LIST && page.more && page.rows.isEmpty())
                throw SyncFailure("Couldn’t load more projects. Refresh the list.")
            fun merged(old: ProjectPage?): ProjectPage {
                val registering = request.op in listOf(ProjectOp.IMPORT, ProjectOp.CREATE)
                val before = old?.rows.orEmpty()
                val rows = when {
                    registering -> page.rows + before
                    request.offset > 0 -> before + page.rows
                    else -> page.rows
                }
                return ProjectPage(rows.distinctBy { it.id }, if (registering) old?.more == true else page.more)
            }
            mutable.update { state ->
                if (request.op.git) {
                    val report = ProjectGitReport.read(page, request)
                    state.copy(gitReports = state.gitReports + (key to report),
                        gitLinks = report.link?.let { state.gitLinks + (key to it) } ?: state.gitLinks)
                } else if (request.op == ProjectOp.SESSIONS) {
                    state.rememberRemoteProject(device, request.id, page.rows.map { it.id }).copy(
                        projectSessions = state.projectSessions + (key to page))
                } else if (request.op == ProjectOp.CHATS) {
                    state.copy(chats = state.chats + (key to merged(state.chats[key])))
                } else state.copy(
                    projectSource = device,
                    projectCatalogRevision = state.projectCatalogRevision + 1,
                    projectActivityStatus = ProjectActivityStatus.LOADING,
                    projectActivity = if (state.projectSource == device) state.projectActivity else emptyList(),
                    projects = state.projects + (device to merged(state.projects[device])),
                    projectOffsets = when {
                        request.op != ProjectOp.LIST -> state.projectOffsets
                        page.more -> state.projectOffsets + (device to (request.offset + page.rows.size))
                        else -> state.projectOffsets - device
                    },
                )
            }
        } finally {
            if (device != null) lastRemoteRequest = kotlin.time.TimeSource.Monotonic.markNow()
        }
    }

    private suspend fun shareNew(id: String) {
        val chosen = mutable.value.preferences
        if (chosen.shareNew) try {
            sharing?.shareWithAll(id)
            if (chosen.typeNew) sharing?.allowTyping(id, true)
        } catch (_: SyncFailure) {
            // If sharing is unavailable the local terminal remains private or view-only.
        }
    }

    private fun NativeChatTarget.isCurrent(state: TerminalsState): Boolean =
        if (scope == null) state.nativeChat === this else state.nativeChat == this

    private fun staleChatRequest(intent: TerminalsIntent): Boolean {
        val chat = (intent as? TerminalsIntent.Project)?.forChat ?: return false
        return !chat.isCurrent(mutable.value)
    }

    suspend fun handle(intent: TerminalsIntent) {
        val projectOp = (intent as? TerminalsIntent.Project)?.request?.op
        if (intent is TerminalsIntent.Project && intent.request.op == ProjectOp.CODEX &&
            intent.request.argument.isNotEmpty() && intent.request.valid() &&
            intent.forChat == null && intent.password.isEmpty()) return selectChat(intent)
        when (intent) {
            is TerminalsIntent.PinChat -> {
                preferencesGate.withLock {
                    val state = mutable.value
                    val rows = state.chats[intent.device to intent.project]?.rows.orEmpty()
                    if (rows.none { it.id == intent.thread }) return
                    val key = intent.device to intent.thread
                    val pins = if (intent.pinned) state.chatPins + key else state.chatPins - key
                    val error = "Couldn’t save pinned chats. Try again."
                    try {
                        settings?.saveChatPins(pins)
                        mutable.update { it.copy(chatPins = pins, error = it.error?.takeUnless { e -> e == error }) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        mutable.update { it.copy(error = error) }
                    }
                }
                return
            }
            is TerminalsIntent.PinProject -> {
                preferencesGate.withLock {
                    val state = mutable.value
                    if (state.projects[intent.device]?.rows.orEmpty().none { it.id == intent.id }) return
                    val key = intent.device to intent.id
                    val pins = if (intent.pinned) state.projectPins + key else state.projectPins - key
                    try {
                        settings?.saveProjectPins(pins)
                        mutable.update { it.copy(projectPins = pins, error = it.error?.takeUnless { e -> e == PIN_ERROR }) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        mutable.update { it.copy(error = PIN_ERROR) }
                    }
                }
                return
            }
            is TerminalsIntent.SawReply -> return mutable.update { snapshot ->
                if (intent.target != snapshot.nativeChat || !ProjectRequest.uuid.matches(intent.reply)) snapshot
                else {
                    val key = intent.target.device to intent.target.thread
                    val seen = (snapshot.seenReplies - key) + (key to intent.reply)
                    snapshot.copy(seenReplies = if (seen.size > 256) seen - seen.keys.first() else seen)
                }
            }
            TerminalsIntent.CloseChat -> return mutable.update { it.copy(nativeChat = null, chatResultsScope = null) }
            TerminalsIntent.CloseResults -> return mutable.update { it.copy(projectResults = null, projectResultsFor = null) }
            is TerminalsIntent.AllowEmulatorStarts -> {
                paneGate.withLock {
                    val enabled = intent.enabled && mutable.value.pane.offer && sharing != null
                    sharing?.allowEmulatorStarts(enabled)
                    mutable.update { it.copy(pane = it.pane.copy(allowStarts = enabled)) }
                    rememberAccess { it.copy(allowStarts = enabled) }
                }
                return
            }
            is TerminalsIntent.ListAvds -> return catalog(intent.hostId)
            is TerminalsIntent.StopAvd -> return stopEmulator(intent)
            is TerminalsIntent.StartAvd -> return catalog(intent.hostId, intent)
            TerminalsIntent.CloseAvds -> return mutable.update { it.copy(pane = it.pane.copy(catalog = null)) }
            is TerminalsIntent.FileAccess -> return mutable.update { it.copy(folder = intent.folder) }
            is TerminalsIntent.TerminalAppAccess -> {
                paneGate.withLock {
                    val current = mutable.value.appAccess
                    val access = if (intent.access == AppAccess.OFF) current - intent.app else current + (intent.app to intent.access)
                    mutable.update { it.copy(appAccess = access) }
                    if (commandWindow.value == intent.app) handle(TerminalsIntent.StopWindow)
                    rememberAccess { it.copy(appAccess = access) }
                }
                return
            }
            TerminalsIntent.ShareWindow -> {
                shareWindow(null, AppAccess.OFF)
                return
            }
            TerminalsIntent.StopWindow -> {
                pickerJob.value?.cancel()
                applications?.stop()
                return
            }
            is TerminalsIntent.Pane -> {
                if (screens != null)
                    mutable.update {
                        val pane = it.pane.copy(open = intent.open, tiled = false, catalog = null)
                        // While a window keeps the emulators listed, opening the pane starts no
                        // new look that would settle its choice: one that is gone or in a window
                        // gives way here to the first emulator the pane has.
                        it.copy(
                            pane =
                                if (!intent.open || pane.windows.isEmpty() || pane.shown != null) pane
                                else pane.copy(selected = pane.inPane.firstOrNull()?.key ?: pane.selected)
                        )
                    }
                return
            }
            is TerminalsIntent.ArrangePane -> {
                paneGate.withLock {
                    mutable.update { it.copy(pane = it.pane.copy(layout = intent.layout)) }
                    remember { it.copy(paneStacked = intent.layout == PaneLayout.STACKED) }
                }
                return
            }
            is TerminalsIntent.ResizePane -> {
                if (!intent.share.isFinite()) return
                val share = intent.share.coerceIn(SCREEN_PANE_SHARE_MIN, SCREEN_PANE_SHARE_MAX)
                paneGate.withLock {
                    mutable.update { it.copy(pane = it.pane.copy(share = share)) }
                    remember { it.copy(paneShare = share) }
                }
                return
            }
            is TerminalsIntent.ToolsPath -> {
                val host = screens ?: return
                val path = intent.path.trim().take(TOOLS_PATH_LIMIT)
                // Under the gate, so the host, the screen and the store end on the same folder.
                paneGate.withLock {
                    val tools = locate(host, path.ifEmpty { null })
                    mutable.update { it.copy(pane = it.pane.copy(toolsPath = path, tools = tools)) }
                    remember { it.copy(toolsPath = path.ifEmpty { null }) }
                }
                return
            }
            is TerminalsIntent.TileScreens -> {
                mutable.update { state ->
                    val pane = state.pane
                    if (intent.enabled && screens == null) return@update state
                    state.copy(pane = pane.copy(open = pane.open || intent.enabled, tiled = intent.enabled))
                }
                return
            }
            is TerminalsIntent.ChooseScreen -> {
                mutable.update { state ->
                    if (state.pane.inPane.any { it.key == intent.id })
                        state.copy(pane = state.pane.copy(selected = intent.id, tiled = false))
                    else state
                }
                return
            }
            is TerminalsIntent.OfferScreens, is TerminalsIntent.ControlScreens -> {
                if (screenSharing == null) return
                paneGate.withLock {
                    val pane = mutable.value.pane
                    val offer = if (intent is TerminalsIntent.OfferScreens) intent.enabled else pane.offer
                    // Control never without the offer; switching the offer off switches it off too.
                    val control =
                        offer && if (intent is TerminalsIntent.ControlScreens) intent.enabled else pane.control
                    if (!offer) sharing?.allowEmulatorStarts(false)
                    mutable.update {
                        it.copy(pane = it.pane.copy(offer = offer, control = control, allowStarts = offer && pane.allowStarts))
                    }
                    // Applied before it is remembered: switching off must take effect at once.
                    allow(offer, control)
                    rememberAccess { it.copy(offer = offer, control = control, allowStarts = offer && pane.allowStarts) }
                }
                return
            }
            is TerminalsIntent.WindowBounds -> {
                mutable.update { state ->
                    val pane = state.pane
                    if (intent.key !in pane.windows) state
                    else state.copy(pane = pane.copy(windowBounds = pane.windowBounds + (intent.key to intent.bounds)))
                }
                return
            }
            is TerminalsIntent.DetachScreen -> {
                mutable.update { state ->
                    val pane = state.pane
                    val listed = pane.inPane
                    val at = listed.indexOfFirst { it.key == intent.key }
                    if (at < 0) return@update state
                    // The pane goes on with the next emulator it still has, when it showed this one.
                    val next = (listed.drop(at + 1) + listed.take(at)).firstOrNull()?.key
                    state.copy(
                        pane =
                            pane.copy(
                                open = pane.open && next != null,
                                windows = pane.windows + intent.key,
                                tiled = pane.tiled && listed.any { it.key != intent.key && !it.application },
                                selected = if (pane.selected == intent.key) next ?: pane.selected else pane.selected,
                            )
                    )
                }
                return
            }
            is TerminalsIntent.AttachScreen -> {
                mutable.update { state ->
                    if (intent.key !in state.pane.windows) return@update state
                    val pane = state.pane.copy(windows = state.pane.windows - intent.key)
                    state.copy(
                        pane =
                            // Asked for by the user, the emulator is shown in the pane, opened
                            // for it; otherwise only a pane that shows nothing takes it.
                            if (intent.show) pane.copy(open = true, selected = intent.key, tiled = false)
                            else if (pane.shown != null) pane
                            else pane.copy(selected = intent.key)
                    )
                }
                return
            }
            is TerminalsIntent.AndroidPanel -> {
                mutable.update {
                    it.copy(androidPanel = intent.open, androidScreen = intent.screen.takeIf { _ -> intent.open })
                }
                return
            }
            is TerminalsIntent.ScreenEvent -> {
                // Recheck the visible targets when handling queued input.
                val pane = mutable.value.pane
                val tiles = pane.tiles
                val shown = when {
                    intent.key != null && intent.key == mutable.value.androidScreen ->
                        pane.inPane.find { !it.application && it.key == intent.key }
                    intent.key in pane.windows -> pane.items.find { it.key == intent.key }
                    tiles.isNotEmpty() -> tiles.find { it.key == intent.key }
                    intent.key == null && pane.open -> pane.shown
                    else -> null
                }?.takeIf { it.control } ?: return
                try {
                    io(shown.key)?.input(intent.event)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The emulator went away; the list follows by itself.
                }
                return
            }
            else -> Unit
        }
        if (intent is TerminalsIntent.Select) {
            mutable.update {
                if (it.sessions.any { s -> s.id == intent.id })
                    it.copy(pane = it.pane.copy(tiled = false), selected = intent.id, viewing = null)
                else it
            }
            return
        }
        if (intent is TerminalsIntent.Reconnect) {
            sharing?.reconnectNow()
            return
        }
        if (intent is TerminalsIntent.ShareNew || intent is TerminalsIntent.TypeNew ||
            intent is TerminalsIntent.StartNew || intent is TerminalsIntent.StartPassword ||
            intent is TerminalsIntent.Zoom || intent is TerminalsIntent.DetachWorkspace
        ) {
            preferencesGate.withLock {
                val now = mutable.value.preferences
                val changed = when (intent) {
                    is TerminalsIntent.ShareNew -> now.copy(shareNew = intent.enabled)
                    is TerminalsIntent.TypeNew -> now.copy(typeNew = intent.enabled)
                    is TerminalsIntent.StartNew -> now.copy(startNew = intent.enabled)
                    is TerminalsIntent.StartPassword -> now.copy(startPassword = intent.password != null)
                    is TerminalsIntent.DetachWorkspace -> now.copy(detached = intent.detached)
                    is TerminalsIntent.Zoom -> now.copy(
                        fontSize =
                            if (intent.step == 0) TERMINAL_FONT_DEFAULT
                            else (now.fontSize + intent.step).coerceIn(TERMINAL_FONT_MIN, TERMINAL_FONT_MAX)
                    )
                }.withStartPrerequisites()
                applyPreferences(
                    changed,
                    password = (intent as? TerminalsIntent.StartPassword)?.password,
                    reenable = intent is TerminalsIntent.StartNew && changed.startNew,
                    appearanceOnly = intent is TerminalsIntent.Zoom || intent is TerminalsIntent.DetachWorkspace,
                )
            }
            return
        }
        if (intent is TerminalsIntent.Step) {
            mutable.update { state ->
                val tabs: List<Any> = state.sessions + state.sharing.remote
                val at = tabs.indexOf(state.viewing ?: state.sessions.find { it.id == state.selected })
                if (tabs.size < 2 || at < 0) return@update state
                when (val next = tabs[(at + (if (intent.forward) 1 else -1) + tabs.size) % tabs.size]) {
                    is RemoteTerminal -> state.copy(pane = state.pane.copy(tiled = false), viewing = next)
                    is TerminalSession -> state.copy(pane = state.pane.copy(tiled = false), selected = next.id, viewing = null)
                    else -> state
                }
            }
            return
        }
        if (intent is TerminalsIntent.CloseSelected) {
            val state = mutable.value
            val id = state.selected?.takeIf { state.viewing == null } ?: return
            return handle(TerminalsIntent.Close(id))
        }
        if (intent is TerminalsIntent.View) {
            mutable.update { state ->
                state.sharing.remote
                    .find { it.sourceDeviceId == intent.sourceDeviceId && it.id == intent.id }
                    ?.let { state.copy(pane = state.pane.copy(tiled = false), viewing = it) } ?: state
            }
            return
        }
        gate.withLock {
            if (staleChatRequest(intent)) return
            if (!mutable.value.projectsOpen) chatTargets.value = emptyMap()
            val previousChat = mutable.value.nativeChat
            mutable.update { it.copy(busy = true, error = null, unavailableProjectHost = null,
                readingProject = projectOp == ProjectOp.OVERVIEW || projectOp == ProjectOp.CHATS,
                projectsOpen = it.projectsOpen || intent is TerminalsIntent.Project) }
            try {
                when (intent) {
                    TerminalsIntent.CloseProjects -> mutable.update { it.copy(projectsOpen = false, androidScopes = emptyMap(), androidPanel = false, androidScreen = null, nativeChat = null, chatResultsScope = null, projectResults = null, projectResultsFor = null, chats = emptyMap(), gitReports = emptyMap(), projectSessions = emptyMap()) }
                    is TerminalsIntent.Project -> project(intent)
                    TerminalsIntent.DisconnectAll -> disconnectAll()
                    is TerminalsIntent.Computer -> {
                        mutable.update { it.copy(computer = null) }
                        awaitRemoteRequest()
                        val relay = sharing ?: throw SyncFailure("Connect to a server first.")
                        val reply = relay.computer(intent.deviceId, intent.password, intent.command, intent.token)
                        lastRemoteRequest = kotlin.time.TimeSource.Monotonic.markNow()
                        val report = if (intent.command == ComputerCommand.STATUS) {
                            ComputerReport.parse(reply) ?: throw SyncFailure("Invalid computer status.")
                        } else {
                            if (reply != "scheduled") throw SyncFailure("Command was not confirmed.")
                            null
                        }
                        mutable.update { it.copy(computer = ComputerResult(intent.request, report)) }
                    }
                    is TerminalsIntent.StartRemote -> {
                        awaitRemoteRequest()
                        val relay = sharing ?: throw SyncFailure("Connect to a server to start a remote terminal.")
                        val target = relay.status.value.starters.find { it.deviceId == intent.deviceId }
                            ?: throw SyncFailure("This computer is no longer offering remote terminals.")
                        if (target.needsPassword && intent.password.isBlank())
                            throw SyncFailure("Enter the password set on that computer.")
                        val opened = relay.startRemote(target.deviceId, intent.password)
                        lastRemoteRequest = kotlin.time.TimeSource.Monotonic.markNow()
                        mutable.update { it.copy(pane = it.pane.copy(tiled = false), viewing = opened) }
                    }
                    TerminalsIntent.New -> {
                        if (!mutable.value.canStart) error("limit")
                        val id = host.start()
                        mutable.update { it.copy(pane = it.pane.copy(tiled = false), selected = id, viewing = null) }
                        shareNew(id)
                    }
                    is TerminalsIntent.CloseRemote -> {
                        awaitRemoteRequest()
                        val target = mutable.value.viewing
                        if (target == null || !target.canClose || target.sourceDeviceId != intent.device || target.id != intent.id)
                            throw SyncFailure("The remote terminal changed. Select it again.")
                        checkNotNull(sharing).closeRemote(intent.device, intent.id, intent.password)
                        lastRemoteRequest = kotlin.time.TimeSource.Monotonic.markNow()
                    }
                    is TerminalsIntent.Close -> {
                        sharing?.stopSharing(intent.id)
                        host.close(intent.id)
                    }
                    is TerminalsIntent.Share ->
                        if (intent.shared)
                            sharing?.shareWithAll(intent.id)
                        else sharing?.stopSharing(intent.id)
                    is TerminalsIntent.AllowTyping -> sharing?.allowTyping(intent.id, intent.allowed)
                    is TerminalsIntent.FitToViewer -> sharing?.fitToViewer(intent.id, intent.viewer, intent.enabled)
                    is TerminalsIntent.Rename -> host.rename(intent.id, intent.title)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update {
                    // A background history failure does not belong to the newly selected chat.
                    if (it.readingProject && it.nativeChat != null && it.nativeChat != previousChat) return@update it
                    it.copy(
                        unavailableProjectHost = (intent as? TerminalsIntent.Project)?.device
                            ?.takeIf { failure is SyncFailure && failure.message == HOST_UNAVAILABLE },
                        error =
                            if (failure is SyncFailure) failure.message
                            else if (intent is TerminalsIntent.Project && intent.request.op.git) "Check Git and the project folder on the host."
                            else if (intent is TerminalsIntent.Project) "Check the folder, available terminals and Codex installation."
                            else if (!it.canStart)
                                "At most $TERMINAL_SESSION_LIMIT terminals can be open. Close one first."
                            else "The terminal could not be started or closed. Try again."
                    )
                }
            } finally {
                show(host.sessions.value, sharing?.status?.value ?: TerminalSharingStatus())
                mutable.update { it.copy(busy = false, readingProject = false) }
            }
        }
    }

    private fun connectionLine(event: RemoteConnection, active: Boolean): String {
        val action = when {
            active -> "Since"
            event.connected -> "Connected"
            else -> "Disconnected"
        }
        val address = event.address?.let { " · $it" }.orEmpty()
        return "${event.name} · ${event.resource}$address · $action ${display(event.at)}"
    }

    /** Serialize with local share changes. A failed save must not skip the remaining cutoffs. */
    private suspend fun disconnectAll() = preferencesGate.withLock {
        paneGate.withLock {
            var failed = false
            suspend fun attempt(block: suspend () -> Unit) {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                }
            }
            val off = mutable.value.preferences.copy(shareNew = false, typeNew = false, startNew = false)
            mutable.update {
                it.copy(preferences = off, folder = TerminalFolder(), appAccess = emptyMap(),
                    pane = it.pane.copy(offer = false, control = false, allowStarts = false),
                    disconnectNotice = null)
            }
            attempt { sharing?.stopFolder() }
            attempt { sharing?.allowEmulatorStarts(false) }
            attempt { handle(TerminalsIntent.StopWindow) }
            attempt { screenSharing?.disconnectAll() }
            // Disarm and wait out any in-flight start before taking the snapshot of shares.
            attempt { sharing?.configureStarts(off) }
            sharing?.status?.value?.shares?.keys?.forEach { id -> attempt { sharing.stopSharing(id) } }
            attempt { settings?.save(off) }
            if (screenSettings != null && !remember {
                    it.copy(offer = false, control = false, allowStarts = false, appAccess = emptyMap())
                }) failed = true
            mutable.update {
                it.copy(disconnectNotice = if (failed) "Some changes failed. Check access and saved permissions."
                    else "Remote sharing turned off. Devices remain paired.")
            }
        }
    }

    private fun TerminalPreferences.withStartPrerequisites() =
        if (shareNew && typeNew) this else copy(startNew = false)

    private suspend fun applyPreferences(
        changed: TerminalPreferences,
        password: String? = null,
        reenable: Boolean = false,
        restore: Boolean = false,
        appearanceOnly: Boolean = false,
    ) {
        try {
            if (!appearanceOnly) sharing?.configureStarts(changed, password, reenable)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutable.update {
                it.copy(
                    preferences = (if (restore) changed else it.preferences).copy(startNew = false),
                    error = (failure as? SyncFailure)?.message ?: "Remote start settings could not be applied.",
                )
            }
            return
        }
        mutable.update { state ->
            val locked = sharing?.status?.value?.startLocked == true
            state.copy(
                preferences = if (locked) changed.copy(startNew = false) else changed,
                error = if (appearanceOnly) state.error else null,
            )
        }
        if (restore) return
        try {
            settings?.save(mutable.value.preferences)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!appearanceOnly) mutable.update {
                it.copy(error = "Terminal settings could not be saved. Check them again after restarting.")
            }
        }
    }

    private suspend fun loadAudit() {
        val lines =
            try {
                audit?.recent() ?: return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return // The log could not be read; the last lines shown stay.
            }
        mutable.update { it.copy(audit = lines.map(::line)) }
    }

    private fun line(entry: TerminalAuditEntry): String {
        val title = "“${entry.sessionTitle}”"
        return when (entry.kind) {
            TerminalAuditKind.STARTED_REMOTELY ->
                "${display(entry.startedAt)} · ${entry.deviceName ?: "A paired device"} started $title"
            TerminalAuditKind.ALLOWED -> "${display(entry.startedAt)} · Typing allowed in $title"
            TerminalAuditKind.STOPPED -> "${display(entry.startedAt)} · Typing stopped in $title"
            TerminalAuditKind.TYPING ->
                "${display(entry.startedAt)} – ${display(entry.endedAt)} · ${entry.deviceName ?: "A paired device"} typed " +
                    "${entry.bytes} ${if (entry.bytes == 1L) "byte" else "bytes"} in $title"
            TerminalAuditKind.SCREEN_WATCHED ->
                "${display(entry.startedAt)} – ${display(entry.endedAt)} · ${entry.deviceName ?: "A paired device"} watched $title"
            TerminalAuditKind.SCREEN_CONTROLLED ->
                "${display(entry.startedAt)} – ${display(entry.endedAt)} · ${entry.deviceName ?: "A paired device"} controlled $title, " +
                    "${entry.bytes} ${if (entry.bytes == 1L) "touch or key" else "touches and keys"}"
        }
    }

    private fun show(sessions: List<TerminalSession>, shared: TerminalSharingStatus) {
        mutable.update { state ->
            val returned = state.unavailableProjectHost != null &&
                shared.starters.any { it.deviceId == state.unavailableProjectHost }
            state.copy(
                error = if (returned && state.error == HOST_UNAVAILABLE) null else state.error,
                unavailableProjectHost = if (returned) null else state.unavailableProjectHost,
                sessions = sessions,
                sharing = shared,
                remoteSessionProjects = state.remoteSessionProjects.filterKeys { (device, session) ->
                    shared.remote.any { it.sourceDeviceId == device && it.id == session }
                },
                gitLinks = state.gitLinks.filterKeys { (device, _) ->
                    device == null || shared.devices.any { it.id == device && !it.revoked &&
                        (it.trust == KeyTrust.CONFIRMED || it.trust == KeyTrust.VOUCHED) }
                },
                pane = if (state.pane.catalog?.hostId?.let { it !in shared.emulatorHosts } == true)
                    state.pane.copy(catalog = null) else state.pane,
                preferences = if (shared.startLocked || shared.startUnavailable) state.preferences.copy(startNew = false) else state.preferences,
                // Follows size changes; falls back to the local terminal when sharing stops. The
                // sharing side keeps the list through a lost connection, so this stays put then.
                viewing =
                    state.viewing?.let { current ->
                        shared.remote.find {
                            it.sourceDeviceId == current.sourceDeviceId && it.id == current.id
                        }
                    },
                selected =
                    state.selected?.takeIf { id -> sessions.any { it.id == id } }
                        ?: sessions.lastOrNull()?.id,
            )
        }
    }
}
