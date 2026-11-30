package app.ultima.presentation

import app.ultima.domain.DeviceScreen
import app.ultima.domain.DeviceScreenHost
import app.ultima.domain.ScreenInput
import app.ultima.domain.ScreenPicture
import app.ultima.domain.ScreenToolStatus
import app.ultima.domain.TERMINAL_FONT_DEFAULT
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TERMINAL_FONT_MIN
import app.ultima.domain.TERMINAL_SESSION_LIMIT
import app.ultima.domain.TerminalAudit
import app.ultima.domain.TerminalAuditEntry
import app.ultima.domain.TerminalAuditKind
import app.ultima.domain.TerminalPreferences
import app.ultima.domain.TerminalSettings
import app.ultima.domain.TerminalHost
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

/** The emulator pane beside the terminal (ADR-039). */
data class EmulatorPaneState(
    /** False where this application cannot show emulators at all; the pane is then not offered. */
    val offered: Boolean = false,
    val open: Boolean = false,
    val layout: PaneLayout = PaneLayout.SIDE,
    /** The running emulators of this computer; filled only while the pane is open. */
    val screens: List<DeviceScreen> = emptyList(),
    val selected: String? = null,
    /** Whether the Android tools were found; null while that is not known yet. */
    val tools: ScreenToolStatus? = null,
    /** True from opening the pane until the first look at the running emulators has answered. */
    val looking: Boolean = false,
) {
    val shown
        get() = screens.find { it.id == selected }
}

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
) {
    val canStart
        get() = sessions.size < TERMINAL_SESSION_LIMIT
}

sealed interface TerminalsIntent {
    data object New : TerminalsIntent

    data class Select(val id: String) : TerminalsIntent

    /** Watch a session another device shares with this one. */
    data class View(val sourceDeviceId: String, val id: String) : TerminalsIntent

    data class Close(val id: String) : TerminalsIntent

    /** Shares with every other active device of the account, or stops sharing. */
    data class Share(val id: String, val shared: Boolean) : TerminalsIntent

    /** Names a terminal; a blank [title] returns to the title its shell sets. */
    data class Rename(val id: String, val title: String) : TerminalsIntent

    /** Whether a new terminal is shared with the account's other devices at once. */
    data class ShareNew(val enabled: Boolean) : TerminalsIntent

    /** Whether a new terminal shared at once also lets those devices type. */
    data class TypeNew(val enabled: Boolean) : TerminalsIntent

    /** Lets the devices a terminal is shared with type into it, or stops them at once. */
    data class AllowTyping(val id: String, val allowed: Boolean) : TerminalsIntent

    /** Font size one step up or down; zero returns to the default. */
    data class Zoom(val step: Int) : TerminalsIntent

    /** Closes the selected local terminal; does nothing while a remote one is watched. */
    data object CloseSelected : TerminalsIntent

    /** Moves to the next or previous tab, local terminals first, wrapping around. */
    data class Step(val forward: Boolean) : TerminalsIntent

    /** Tries the server connection now instead of waiting for the next attempt. */
    data object Reconnect : TerminalsIntent

    /** Opens or closes the emulator pane. Emulators are looked for only while it is open. */
    data class Pane(val open: Boolean) : TerminalsIntent

    data class ArrangePane(val layout: PaneLayout) : TerminalsIntent

    /** Shows another running emulator in the pane. */
    data class ChooseScreen(val id: String) : TerminalsIntent

    /** A touch, key or text for the emulator shown in the pane. */
    data class ScreenEvent(val event: ScreenInput) : TerminalsIntent
}

class TerminalsPresenter(
    private val host: TerminalHost,
    private val sharing: TerminalSharing? = null,
    private val settings: TerminalSettings? = null,
    private val audit: TerminalAudit? = null,
    /** Emulators of this computer for the pane beside the terminal; null where there are none. */
    private val screens: DeviceScreenHost? = null,
    private val display: (Long) -> String = { it.toString() },
) {
    private val mutable =
        MutableStateFlow(TerminalsState(pane = EmulatorPaneState(offered = screens != null)))
    val state = mutable.asStateFlow()
    private val gate = Mutex()

    /** Follows the host and the sharing status as they change; never marks the screen busy. */
    suspend fun run() = coroutineScope {
        if (sharing != null) launch { sharing.run() }
        settings?.let { stored ->
            val loaded = stored.load()
            mutable.update { it.copy(preferences = loaded) }
        }
        if (screens != null) launch { followScreens(screens) }
        // Lines are written when typing starts and ends; the shares change at the same moments.
        if (audit != null)
            launch {
                (sharing?.status ?: flowOf(TerminalSharingStatus()))
                    .map { it.shares }
                    .distinctUntilChanged()
                    .collect { loadAudit() }
            }
        combine(host.sessions, sharing?.status ?: flowOf(TerminalSharingStatus())) { sessions, shared ->
                sessions to shared
            }
            .collect { (sessions, shared) -> show(sessions, shared) }
    }

    /**
     * Pictures of an emulator in the pane, for as long as they are collected. When the emulator
     * stops and one starts again under the same id, its pictures follow without a new call.
     */
    fun frames(id: String): Flow<ScreenPicture> =
        if (screens == null) emptyFlow()
        else
            flow {
                while (true) {
                    // Ends when the emulator is forgotten; then wait for one to be listed again.
                    screens.io(id)?.frames?.let { emitAll(it) }
                    delay(500)
                }
            }

    /** Looks for emulators only while the pane is open, so a closed pane starts no tool. */
    private suspend fun followScreens(host: DeviceScreenHost) = coroutineScope {
        mutable
            .map { it.pane.open }
            .distinctUntilChanged()
            .collectLatest { open ->
                if (!open) {
                    mutable.update { it.copy(pane = it.pane.copy(screens = emptyList(), looking = false)) }
                    return@collectLatest
                }
                mutable.update { it.copy(pane = it.pane.copy(looking = true)) }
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
                    mutable.update { it.copy(pane = it.pane.copy(looking = false)) }
                }
                host.screens.collect { listed ->
                    if (listed.isNotEmpty()) settled.cancel()
                    mutable.update { state ->
                        val pane = state.pane
                        val looking = pane.looking && listed.isEmpty()
                        state.copy(
                            pane =
                                pane.copy(
                                    screens = listed,
                                    looking = looking,
                                    // Keeps the choice while that emulator runs, else the first.
                                    selected =
                                        if (looking) pane.selected
                                        else
                                            pane.selected?.takeIf { id -> listed.any { it.id == id } }
                                                ?: listed.firstOrNull()?.id,
                                )
                        )
                    }
                }
            }
    }

    private companion object {
        /** How long an empty list after opening the pane still counts as "looking". */
        const val LOOKING_MILLIS = 4_000L
    }

    suspend fun handle(intent: TerminalsIntent) {
        when (intent) {
            is TerminalsIntent.Pane -> {
                if (screens != null) mutable.update { it.copy(pane = it.pane.copy(open = intent.open)) }
                return
            }
            is TerminalsIntent.ArrangePane -> {
                mutable.update { it.copy(pane = it.pane.copy(layout = intent.layout)) }
                return
            }
            is TerminalsIntent.ChooseScreen -> {
                mutable.update { state ->
                    if (state.pane.screens.any { it.id == intent.id })
                        state.copy(pane = state.pane.copy(selected = intent.id))
                    else state
                }
                return
            }
            is TerminalsIntent.ScreenEvent -> {
                // Only the emulator the pane shows can be touched, and only while the pane is open.
                val pane = mutable.value.pane
                val shown = pane.shown?.takeIf { pane.open } ?: return
                try {
                    screens?.io(shown.id)?.input(intent.event)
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
                    it.copy(selected = intent.id, viewing = null)
                else it
            }
            return
        }
        if (intent is TerminalsIntent.Reconnect) {
            sharing?.reconnectNow()
            return
        }
        if (intent is TerminalsIntent.ShareNew || intent is TerminalsIntent.TypeNew || intent is TerminalsIntent.Zoom) {
            val changed =
                mutable.updateAndGet { state ->
                    val now = state.preferences
                    state.copy(
                        preferences =
                            when (intent) {
                                is TerminalsIntent.ShareNew -> now.copy(shareNew = intent.enabled)
                                is TerminalsIntent.TypeNew -> now.copy(typeNew = intent.enabled)
                                is TerminalsIntent.Zoom ->
                                    now.copy(
                                        fontSize =
                                            if (intent.step == 0) TERMINAL_FONT_DEFAULT
                                            else (now.fontSize + intent.step).coerceIn(TERMINAL_FONT_MIN, TERMINAL_FONT_MAX)
                                    )
                            }
                    )
                }
            try {
                settings?.save(changed.preferences)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The choice applies until the application closes; it could not be remembered.
            }
            return
        }
        if (intent is TerminalsIntent.Step) {
            mutable.update { state ->
                val tabs: List<Any> = state.sessions + state.sharing.remote
                val at = tabs.indexOf(state.viewing ?: state.sessions.find { it.id == state.selected })
                if (tabs.size < 2 || at < 0) return@update state
                when (val next = tabs[(at + (if (intent.forward) 1 else -1) + tabs.size) % tabs.size]) {
                    is RemoteTerminal -> state.copy(viewing = next)
                    is TerminalSession -> state.copy(selected = next.id, viewing = null)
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
                    ?.let { state.copy(viewing = it) } ?: state
            }
            return
        }
        gate.withLock {
            mutable.update { it.copy(busy = true, error = null) }
            try {
                when (intent) {
                    TerminalsIntent.New -> {
                        if (!mutable.value.canStart) error("limit")
                        val id = host.start()
                        mutable.update { it.copy(selected = id, viewing = null) }
                        val chosen = mutable.value.preferences
                        if (chosen.shareNew)
                            try {
                                sharing?.shareWithAll(id)
                                if (chosen.typeNew) sharing?.allowTyping(id, true)
                            } catch (_: SyncFailure) {
                                // No server, no other device yet or an older server: the terminal
                                // starts private or view-only.
                            }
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
                    is TerminalsIntent.Rename -> host.rename(intent.id, intent.title)
                    else -> Unit // Handled above without the gate.
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update {
                    it.copy(
                        error =
                            if (failure is SyncFailure) failure.message
                            else if (!it.canStart)
                                "At most $TERMINAL_SESSION_LIMIT terminals can be open. Close one first."
                            else "The terminal could not be started or closed. Try again."
                    )
                }
            } finally {
                show(host.sessions.value, sharing?.status?.value ?: TerminalSharingStatus())
                mutable.update { it.copy(busy = false) }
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
            TerminalAuditKind.ALLOWED -> "${display(entry.startedAt)} · Typing allowed in $title"
            TerminalAuditKind.STOPPED -> "${display(entry.startedAt)} · Typing stopped in $title"
            TerminalAuditKind.TYPING ->
                "${display(entry.startedAt)} – ${display(entry.endedAt)} · ${entry.deviceName ?: "A paired device"} typed " +
                    "${entry.bytes} ${if (entry.bytes == 1L) "byte" else "bytes"} in $title"
        }
    }

    private fun show(sessions: List<TerminalSession>, shared: TerminalSharingStatus) {
        mutable.update { state ->
            state.copy(
                sessions = sessions,
                sharing = shared,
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
