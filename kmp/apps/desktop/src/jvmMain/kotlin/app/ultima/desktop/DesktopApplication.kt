package app.ultima.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.rememberWindowState
import app.ultima.domain.EmulatorWindowBounds
import app.ultima.domain.ReminderStatus
import app.ultima.domain.TransferPhase
import app.ultima.platform.desktop.TerminalCommand
import app.ultima.platform.desktop.TerminalComponent
import app.ultima.platform.desktop.chooseTransferFile
import app.ultima.platform.desktop.chooseWorkspaceDirectory
import app.ultima.presentation.ActivityIntent
import app.ultima.presentation.FileIntent
import app.ultima.presentation.InboxIntent
import app.ultima.presentation.PaneLayout
import app.ultima.presentation.TerminalsIntent
import app.ultima.presentation.WorkspaceDestination
import app.ultima.ui.DesktopWorkspaceScreen
import app.ultima.ui.WorkspaceMenu
import app.ultima.ui.WorkspaceTheme
import java.util.UUID
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import org.jetbrains.skia.Image

/** Window state and confirmations only; controller/factory own service and resource lifetimes. */
@Composable
internal fun DesktopApplication(controller: DesktopController, exit: () -> Unit) {
    val state by controller.state.collectAsState()
    var confirmClose by remember { mutableStateOf(false) }
    var transition by remember { mutableStateOf<WorkspaceAction?>(null) }
    var picking by remember { mutableStateOf(false) }
    var pickingFile by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(controller) { controller.run() }
    val session = state.session
    var allowHd by remember(session) { mutableStateOf(false) }
    val emulatorWindows = remember(session) { EmulatorWindows() }
    val activity = session?.activityState?.collectAsState()?.value
    val server = session?.serverState?.collectAsState()?.value
    val focus = session?.focusState?.collectAsState()?.value
    val files = session?.fileState?.collectAsState()?.value
    val terminals = key(session) { session?.terminalState?.collectAsState()?.value }
    val mainOverlay = menuOpen || transition != null || confirmClose || picking || pickingFile ||
        activity?.reminderEditor != null || activity?.completionPrompt != null

    fun finishClose() {
        scope.launch {
            controller.shutdown()
            exit()
        }
    }

    fun requestClose() {
        val hasWork =
            !state.locked &&
                (files?.status?.items?.any {
                    it.phase in
                        setOf(
                            TransferPhase.PREPARING,
                            TransferPhase.QUEUED,
                            TransferPhase.UPLOADING,
                            TransferPhase.DOWNLOADING,
                            TransferPhase.CANCEL_PENDING,
                        )
                } == true ||
                    focus?.policy?.enabled == true ||
                    terminals?.sessions?.any { it.running } == true ||
                    activity?.time?.running != null ||
                    activity?.reminders?.any {
                        it.status == ReminderStatus.PENDING && it.deliversHere
                    } == true)
        if (hasWork) confirmClose = true else finishClose()
    }

    fun pick(newGuest: Boolean) {
        scope.launch {
            picking = true
            try {
                val title =
                    if (newGuest) "Choose a parent folder for a new local workspace"
                    else "Open an Ultima workspace folder"
                val selected = chooseWorkspaceDirectory(title, state.directory)
                if (selected != null) {
                    transition =
                        WorkspaceAction.Open(
                            if (newGuest) selected.resolve("ultima-guest-${UUID.randomUUID()}")
                            else selected
                        )
                }
            } finally {
                picking = false
            }
        }
    }

    /** With [attach], the chosen file only joins the message draft; nothing is queued yet. */
    fun pickTransfer(
        recipient: String? = null,
        id: String? = null,
        name: String? = null,
        attach: Boolean = false,
    ) {
        if (pickingFile) return
        val directory = state.directory ?: return
        scope.launch {
            pickingFile = true
            try {
                val selected = chooseTransferFile(id != null, name)
                if (selected != null && attach) {
                    // The draft belongs to the workspace the picker was opened in.
                    if (state.directory == directory)
                        controller.sendInbox(InboxIntent.Attach(selected.toString()))
                } else if (selected != null)
                    controller.sendFiles(
                        directory,
                        if (id != null) FileIntent.Save(id, selected.toString())
                        else FileIntent.Queue(requireNotNull(recipient), selected.toString()),
                    )
            } finally {
                pickingFile = false
            }
        }
    }

    val icon = remember {
        object {}.javaClass.getResourceAsStream("/ultima.png")?.use {
            BitmapPainter(Image.makeFromEncoded(it.readBytes()).toComposeImageBitmap())
        }
    }
    val mainWindow = rememberWindowState(width = 1440.dp, height = 900.dp)
    val terminalWindowState = key(session) { rememberWindowState(width = 1160.dp, height = 780.dp) }
    var terminalFrame by remember(session) { mutableStateOf<java.awt.Frame?>(null) }
    val available = !state.locked && activity?.hidden?.contains(WorkspaceDestination.TERMINALS) == false
    val inTerminals = activity?.destination == WorkspaceDestination.TERMINALS
    var visited by remember(session, available) { mutableStateOf(false) }
    LaunchedEffect(session, available, inTerminals) {
        if (available && inTerminals) visited = true
    }
    val detached = available && (visited || inTerminals) && terminals?.preferences?.detached == true
    val host = if (detached) terminalWindowState else mainWindow
    var beforeFullscreen by remember(host) { mutableStateOf<WindowPlacement?>(null) }
    val fullscreen = host.placement == WindowPlacement.Fullscreen
    fun toggleFullscreen() {
        if (fullscreen) {
            host.placement = beforeFullscreen ?: WindowPlacement.Floating
            beforeFullscreen = null
        } else {
            beforeFullscreen = host.placement
            host.placement = WindowPlacement.Fullscreen
        }
    }
    fun toggleWindow() {
        if (session == null || controller.state.value.session !== session) return
        if (fullscreen) toggleFullscreen()
        if (detached) {
            controller.sendActivity(ActivityIntent.Navigate(WorkspaceDestination.TERMINALS))
            mainWindow.isMinimized = false
        }
        controller.sendTerminals(TerminalsIntent.DetachWorkspace(!detached))
    }
    LaunchedEffect(available, inTerminals, detached, fullscreen, terminals?.projectsOpen) {
        if (beforeFullscreen != null && fullscreen && (!available || (!detached && !inTerminals && terminals?.projectsOpen != true)))
            toggleFullscreen()
        if (!fullscreen) beforeFullscreen = null
    }
    Window(
        onCloseRequest = ::requestClose,
        title = "Ultima",
        icon = icon,
        state = mainWindow,
    ) {
        WorkspaceTheme {
            Column(Modifier.fillMaxSize()) {
                if (session == null || state.locked) {
                    WorkspaceToolbar(
                        state,
                        picking,
                        server?.status?.account != null,
                        { pick(false) },
                        { pick(true) },
                        { transition = WorkspaceAction.Logout },
                        { menuOpen = it },
                    )
                }
                state.notice?.let { Text(it, Modifier.padding(12.dp)) }
                Box(Modifier.weight(1f)) {
                    if (session == null) {
                        WorkspaceLoading(state.error) { controller.request(WorkspaceAction.Retry) }
                    } else {
                        val boardState by session.boardState.collectAsState()
                        val activityState by session.activityState.collectAsState()
                        val serverState by session.serverState.collectAsState()
                        val focusState by session.focusState.collectAsState()
                        val inboxState by session.inboxState.collectAsState()
                        val fileState by session.fileState.collectAsState()
                        val terminalState by session.terminalState.collectAsState()
                        // The native terminal widget cannot be drawn under a menu or dialog.
                        val terminalCovered = !detached && mainOverlay
                        val chatDraft = key(session) { rememberChatDraft(terminalState.nativeChat) }
                        val widgets = remember(session) { TerminalWidgets() }
                        DisposableEffect(widgets) { onDispose { widgets.disposeAll() } }
                        SideEffect {
                            widgets.retain(
                                terminalState.sessions.map { it.id }.toSet() +
                                    terminalState.sharing.remote.map { "${it.sourceDeviceId}/${it.id}" }
                            )
                        }
                        val terminalCommand: (TerminalCommand) -> Unit = command@{
                            controller.sendTerminals(
                                when (it) {
                                    TerminalCommand.FULLSCREEN -> {
                                        toggleFullscreen()
                                        return@command
                                    }
                                    TerminalCommand.NEW -> TerminalsIntent.New
                                    TerminalCommand.CLOSE -> TerminalsIntent.CloseSelected
                                    TerminalCommand.NEXT -> TerminalsIntent.Step(true)
                                    TerminalCommand.PREVIOUS -> TerminalsIntent.Step(false)
                                    TerminalCommand.ZOOM_IN -> TerminalsIntent.Zoom(1)
                                    TerminalCommand.ZOOM_OUT -> TerminalsIntent.Zoom(-1)
                                    TerminalCommand.ZOOM_RESET -> TerminalsIntent.Zoom(0)
                                }
                            )
                        }
                        val terminalFont =
                            remember(session) {
                                session.terminalState.map { it.preferences.fontSize }.distinctUntilChanged()
                            }
                        val owner = serverState.status.account?.deviceId
                        val locations = remember(session, owner) { FileLocations(FileFavorites(session.directory, owner)) }
                        LaunchedEffect(locations) { locations.restore() }
                        // Retain only the last badge, never a gallery or file names, across tab switches.
                        val resultCounts = remember(session, owner) { mutableStateMapOf<Pair<String?, String>, Int>() }
                        LaunchedEffect(terminalState.sessions, terminalState.sharing.remote, terminalState.sharing.relay) {
                            val live = buildSet<Pair<String?, String>> {
                                terminalState.sessions.forEach { add(null to "S:${it.id}") }
                                if (terminalState.sharing.relay == app.ultima.domain.RelayState.ONLINE) {
                                    terminalState.sharing.remote.filter { it.input }.forEach { add(it.sourceDeviceId to "S:${it.id}") }
                                }
                            }
                            resultCounts.keys.toList().filterNot(live::contains).forEach { resultCounts.remove(it) }
                        }
                        val watches = remember(session, owner) { mutableStateMapOf<Pair<String?, String>, String>() }
                        val notifier = remember { app.ultima.platform.desktop.desktopNotifications() }
                        for (target in watches.keys.toList()) key(target) {
                            val (host, source) = target
                            val id = source.drop(2)
                            val valid = if (host == null) terminalState.sessions.any { it.id == id && it.running }
                                else terminalState.sharing.remote.any { it.id == id && it.sourceDeviceId == host && it.input }
                            LaunchedEffect(valid) {
                                if (!valid) watches.remove(target)
                                else monitorActivity(notifier, { session.results(host, source, "activity") }) {
                                    watches[target] = it
                                }
                            }
                        }
                        val resultButton: @Composable (String?, String, (() -> Unit)?) -> Unit = { device, scope, close ->
                            key(session, device, scope) {
                                val target = device to scope
                                ResultsButton(close, watches[target], if (scope.startsWith("S:")) ({
                                    if (target in watches) watches.remove(target) else watches[target] = "Connecting…"
                                }) else null, sessionId = scope.takeIf { it.startsWith("S:") }?.drop(2),
                                    remote = device != null, lastCount = resultCounts[target],
                                    onCount = { count ->
                                        if (scope.startsWith("S:")) {
                                            if (count == null) resultCounts.remove(target) else resultCounts[target] = count
                                        }
                                    }, prepareHistory = { id ->
                                        if (device == null) "" else session.prepareResults(device, id)
                                    }) { query ->
                                    session.results(device, scope, query)
                                }
                            }
                        }
                        val pasteAvailable = !state.locked && WorkspaceDestination.INBOX !in activityState.hidden
                        var previewFile by remember(session, pasteAvailable) {
                            mutableStateOf<app.ultima.domain.FileTransferItem?>(null)
                        }
                        previewFile?.let { file ->
                            ImageViewer(file.name, { previewFile = null }) { session.previewInboxImage(file.id) }
                        }
                        key(state.directory) {
                            androidx.compose.runtime.CompositionLocalProvider(
                                app.ultima.ui.LocalInboxImage provides { previewFile = it },
                                app.ultima.ui.LocalResults provides resultButton,
                                app.ultima.ui.LocalProjectDate provides { value ->
                                    chatTime(value)?.let { time ->
                                        chatDay(time.toLocalDate()) to time.format(chatClock)
                                    }
                                },
                                app.ultima.ui.LocalProjectCount provides { project ->
                                    PublishedFile.parse(session.results(null, "P:$project", "list")).size
                                },
                                app.ultima.ui.LocalProjectGallery provides { device, scope, count ->
                                    key(session, device, scope) {
                                        ResultsButton({}, null, null, remote = device != null, embedded = true,
                                            onCount = count) { query -> session.results(device, scope, query) }
                                    }
                                },
                                LocalAndroidClient provides remember(session) {
                                    AndroidClient(session::results, session::emulatorSource)
                                },
                                app.ultima.ui.LocalAndroidProject provides { current, device, row, send ->
                                    rememberAndroidLauncher(current, device, row, send)
                                },
                                app.ultima.ui.LocalCodex provides { state, target, send ->
                                    key(session) {
                                        NativeChatScreen(state, target, send, chatDraft) { scope, query ->
                                            session.results(target.device, scope, query)
                                        }
                                    }
                                },
                                app.ultima.ui.LocalPasteImage provides if (pasteAvailable) key(owner) { rememberImagePaste(session, terminalState.sharing) } else null,
                            ) {
                            DesktopWorkspaceScreen(
                                boardState,
                                activityState,
                                controller::sendBoard,
                                controller::sendActivity,
                                serverState,
                                controller::sendServer,
                                state.locked,
                                focusState,
                                controller::sendFocus,
                                inbox = inboxState,
                                onInbox = controller::sendInbox,
                                files = fileState,
                                onFiles = { intent ->
                                    state.directory?.let { controller.sendFiles(it, intent) }
                                },
                                filePickerBusy = pickingFile,
                                chooseFile = { recipient -> pickTransfer(recipient = recipient) },
                                saveFile = { id, name -> pickTransfer(id = id, name = name) },
                                attachFile = { pickTransfer(attach = true) },
                                workspaceActions = {
                                    WorkspaceToolbar(
                                        state,
                                        picking,
                                        serverState.status.account != null,
                                        { pick(false) },
                                        { pick(true) },
                                        { transition = WorkspaceAction.Logout },
                                        { menuOpen = it },
                                    )
                                },
                                terminals = terminalState,
                                fileBrowser = { transfers, projects ->
                                    FilesWorkspace(session, locations, terminalState.sharing, serverState.status, transfers, projects)
                                },
                                onTerminals = controller::sendTerminals,
                                terminalSurface = { terminal, modifier ->
                                    val size = terminal.cols to terminal.rows
                                    val controlled = terminalState.sharing.shares[terminal.id]?.viewerControlsSize == true
                                    val fromRemote = terminal.id in terminalState.sharing.startedFrom
                                    TerminalSurface(
                                        widgets.get(terminal.id, size.takeIf { controlled }) { restoring ->
                                            session.terminalIo(terminal.id)?.let { io ->
                                                val local = if (fromRemote || controlled || restoring) LocalTerminalView(io, controlled) else io
                                                TerminalComponent(local, grid = if (controlled) kotlinx.coroutines.flow.emptyFlow() else null,
                                                    font = terminalFont, initialGrid = size,
                                                    pictureRequest = { query -> session.results(null, "S:${terminal.id}", query) })
                                            }
                                        },
                                        terminalCovered,
                                        modifier,
                                        terminalCommand,
                                    )
                                },
                                remoteTerminalSurface = { remote, modifier ->
                                    TerminalSurface(
                                        widgets.get("${remote.sourceDeviceId}/${remote.id}") {
                                            // Held to the grid of the sharing device, which
                                            // follows every resize there.
                                            TerminalComponent(
                                                session.remoteTerminalIo(remote),
                                                session.terminalState
                                                    .mapNotNull { state ->
                                                        state.sharing.remote.find {
                                                            it.sourceDeviceId == remote.sourceDeviceId &&
                                                                it.id == remote.id
                                                        }
                                                    }
                                                    .map { it.cols to it.rows }
                                                    .distinctUntilChanged(),
                                                terminalFont,
                                                initialGrid = remote.cols to remote.rows,
                                                pictureRequest = { query -> session.results(remote.sourceDeviceId, "S:${remote.id}", query) },
                                            )
                                        },
                                        terminalCovered,
                                        modifier,
                                        terminalCommand,
                                    )
                                },
                                showEmulatorWindow = emulatorWindows::show,
                                allowHd = allowHd,
                                onAllowHd = { allowHd = it },
                                toggleTerminalWindow = ::toggleWindow,
                                showTerminalWindow = {
                                    terminalWindowState.isMinimized = false
                                    terminalFrame?.toFront()
                                    terminalFrame?.requestFocus()
                                },
                                terminalWindow = if (!detached) null else { content ->
                                    Window(
                                        onCloseRequest = ::toggleWindow,
                                        title = "Ultima · Terminals",
                                        icon = icon,
                                        state = terminalWindowState,
                                    ) {
                                        DisposableEffect(window) {
                                            terminalFrame = window
                                            onDispose { terminalFrame = null }
                                        }
                                        androidx.compose.runtime.CompositionLocalProvider(
                                            app.ultima.ui.LocalPasteImage provides if (pasteAvailable) key(owner) { rememberImagePaste(session, terminalState.sharing) } else null,
                                        ) { content() }
                                    }
                                },
                                terminalFullscreen = fullscreen,
                                toggleTerminalFullscreen = ::toggleFullscreen,
                                terminalClipboard = { paste ->
                                    val remote = terminalState.viewing
                                    val id = remote?.let { "${it.sourceDeviceId}/${it.id}" } ?: terminalState.selected
                                    if (id != null && (!paste || remote?.input != false)) widgets.clipboard(id, paste)
                                },
                                emulatorPicture = { screen, modifier, onSize ->
                                    EmulatorPicture(
                                        remember(session, screen.key) { session.emulatorSource(screen.key) },
                                        modifier,
                                        onSize,
                                        allowHd,
                                        screen.appQuality.takeIf { screen.application },
                                    )
                                },
                            )
                            }
                        }
                    }
                }
            }
            transition?.let { action ->
                WorkspaceTransitionDialog(
                    action,
                    {
                        controller.request(action)
                        transition = null
                    },
                    { transition = null },
                )
            }
            if (confirmClose) CloseApplicationDialog(::finishClose) { confirmClose = false }
        }
    }
    // Emulators that left the pane for a window of their own (ADR-040). They belong to the open,
    // unlocked workspace, so they close when it is locked or left, and with the main window.
    val pane = terminals?.pane
    if (session != null && pane != null && !state.locked && activity?.hidden?.contains(WorkspaceDestination.TERMINALS) != true) {
        // A disposed window may still report a final event as the workspace changes.
        fun send(intent: TerminalsIntent) {
            val current = controller.state.value
            if (current.session === session && !current.locked) controller.sendTerminals(intent)
        }
        // Include windows created during this same composition, before their first bounds event.
        val occupied = mutableListOf<EmulatorWindowBounds>()
        pane.windows.forEach { screenKey ->
            val screen = pane.items.find { it.key == screenKey }
            if (screen != null) {
                val place = key(session, screenKey) {
                    remember {
                        emulatorWindowPlace(
                            screen, mainWindow, pane.windowBounds[screenKey], occupied,
                            keepRightClear = pane.open && pane.layout == PaneLayout.SIDE && pane.shown != null,
                        )
                    }
                }
                place.bounds(pane.windowBounds[screenKey])?.let { occupied.add(it) }
                key(session, screenKey) {
                    EmulatorWindow(
                        screen,
                        place,
                        icon,
                        windows = emulatorWindows,
                        mainOverlay = mainOverlay,
                        picture = { shown, modifier, onSize ->
                            EmulatorPicture(remember { session.emulatorSource(screenKey) }, modifier, onSize, allowHd,
                                shown.appQuality.takeIf { shown.application })
                        },
                        onBounds = { send(TerminalsIntent.WindowBounds(screenKey, it)) },
                        onEvent = { send(TerminalsIntent.ScreenEvent(it, screenKey)) },
                        stopError = pane.stopError?.takeIf { it.first == screenKey }?.second,
                        onStop = { send(TerminalsIntent.StopAvd(screenKey, screen.title)) },
                        onAttach = { send(TerminalsIntent.AttachScreen(screenKey)) },
                        onClose = { send(TerminalsIntent.AttachScreen(screenKey, show = false)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceToolbar(
    state: DesktopState,
    picking: Boolean,
    linked: Boolean,
    open: () -> Unit,
    create: () -> Unit,
    logout: () -> Unit,
    menuOpen: (Boolean) -> Unit,
) {
    WorkspaceMenu(
        name = state.directory?.fileName?.toString() ?: "Ultima workspace",
        enabled = !picking,
        canLogout = linked && !state.locked,
        open = open,
        create = create,
        logout = logout,
        onExpanded = menuOpen,
    )
}

@Composable
private fun WorkspaceLoading(error: String?, retry: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Ultima", style = MaterialTheme.typography.headlineLarge)
            if (error == null) CircularProgressIndicator()
            else {
                Text(error)
                Button(onClick = retry) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun WorkspaceTransitionDialog(
    action: WorkspaceAction,
    confirm: () -> Unit,
    dismiss: () -> Unit,
) {
    val logout = action == WorkspaceAction.Logout
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (logout) "Log out of this workspace?" else "Switch workspace?") },
        text = {
            Text(
                if (logout)
                    "Local records and pending changes are retained. Sync and reminder monitoring stop; re-pairing is required to unlock this account workspace. Open terminals are closed. Save unfinished forms first."
                else
                    "This workspace’s records and pending changes stay in their directory. Reminder monitoring stops here; running timers recover when reopened. Open terminals are closed. Unfinished forms close, so save them first."
            )
        },
        confirmButton = {
            Button(onClick = confirm) { Text(if (logout) "Log out" else "Switch workspace") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CloseApplicationDialog(confirm: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Close Ultima?") },
        text = {
            Text(
                "File transfers pause and resume when this workspace reopens and reconnects. Timers recover when reopened. Focus stops closing apps while Ultima is closed. Open terminals and the programs running in them are closed. Local reminders cannot alert while this workspace is closed; overdue reminders are checked on reopening."
            )
        },
        confirmButton = { Button(onClick = confirm) { Text("Close app") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Keep open") } },
    )
}
