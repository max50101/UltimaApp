package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontFamily
import app.ultima.domain.TerminalFolder
import app.ultima.domain.AppAccess
import app.ultima.domain.DesktopApp
import app.ultima.domain.RelayState
import app.ultima.domain.SCREEN_PANE_SHARE_MAX
import app.ultima.domain.SCREEN_PANE_SHARE_MIN
import app.ultima.domain.RemoteStarter
import app.ultima.domain.RemoteTerminal
import app.ultima.domain.TERMINAL_FONT_DEFAULT
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TERMINAL_FONT_MIN
import app.ultima.domain.TERMINAL_SESSION_LIMIT
import app.ultima.domain.TERMINAL_TITLE_LIMIT
import app.ultima.domain.TerminalSession
import app.ultima.presentation.PaneLayout
import app.ultima.presentation.TerminalsIntent
import app.ultima.presentation.TerminalsState
import app.ultima.presentation.WorkspaceDestination
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The device sidebar collapses before the terminal gets narrow. Tabs and the status bar stay
 * alongside the live terminal. The scrolling navigation is separate from the native widget
 * that other content cannot be drawn over. [surface] is supplied by the application, which keeps
 * this module free of the widget toolkit.
 *
 * The emulator pane (ADR-039) takes its own part of the space beside or below the terminal and
 * never overlaps it; in a narrow window the two take turns instead. [emulatorPicture] draws the
 * latest picture of an emulator and is supplied by the application as well.
 */
val LocalResults = staticCompositionLocalOf<(@Composable (String?, String, (() -> Unit)?) -> Unit)?> { null }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalsScreen(
    state: TerminalsState,
    onIntent: (TerminalsIntent) -> Unit,
    surface: @Composable (TerminalSession, Modifier) -> Unit,
    remoteSurface: @Composable (RemoteTerminal, Modifier) -> Unit = { _, _ -> },
    emulatorPicture: EmulatorPicture = { _, _, _ -> },
    showEmulatorWindow: (String) -> Unit = {},
    terminalFullscreen: Boolean = false,
    toggleTerminalFullscreen: () -> Unit = {},
    terminalClipboard: (paste: Boolean) -> Unit = {},
    allowHd: Boolean = false,
    onAllowHd: (Boolean) -> Unit = {},
    embedded: Boolean = false,
    toggleWindow: (() -> Unit)? = null,
    openInboxFiles: (() -> Unit)? = null,
    browseFiles: (() -> Unit)? = null,
    workspaceSidebarVisible: Boolean = false,
) {
    if (state.projectsOpen) {
        if (LocalProjectGallery.current == null) state.projectResults?.let { (device, scope) ->
            LocalResults.current?.invoke(device, scope) { onIntent(TerminalsIntent.CloseResults) }
        }
        // Remove the native terminal surface while browsing, but keep the shell itself alive.
        WorkspaceTheme {
            Surface(Modifier.fillMaxSize()) {
                Column {
                    if (!embedded && terminalFullscreen) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            if (toggleWindow != null) TextButton(toggleWindow) { Text("Dock in Ultima") }
                            TextButton(toggleTerminalFullscreen) { Text("Exit fullscreen") }
                        }
                    }
                    ProjectsWorkspace(state, onIntent)
                }
            }
        }
        return
    }
    TerminalTheme {
        var prompt by remember(state.sharing.starters) { mutableStateOf<RemoteStarter?>(null) }
        prompt?.let { target ->
            StartPasswordDialog(target, onDismiss = { prompt = null }) { password ->
                prompt = null
                onIntent(TerminalsIntent.StartRemote(target.deviceId, password))
            }
        }
        var settingsOpen by remember { mutableStateOf(false) }
        var appSettings by remember { mutableStateOf(false) }
        var fileSettings by remember { mutableStateOf(false) }
        if (fileSettings) {
            var path by remember { mutableStateOf(state.folder.path) }
            var write by remember { mutableStateOf(state.folder.writable) }
            AlertDialog(
                onDismissRequest = { fileSettings = false },
                title = { Text("Terminal file access") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Allow one folder on this computer for this workspace session. Share the terminal with one trusted device and allow typing. Shell access itself remains unrestricted.")
                        OutlinedTextField(path, { path = it }, singleLine = true, label = { Text("Absolute folder path") })
                        FilterChip(selected = write, onClick = { write = !write }, label = { Text("Allow uploads and file changes") })
                        Text("Run ultima files in a new terminal. Transfers use Inbox storage on your server.")
                    }
                },
                confirmButton = {
                    TextButton(enabled = path.startsWith("/") && path.trim('/').isNotBlank(), onClick = {
                        onIntent(TerminalsIntent.FileAccess(TerminalFolder(path, write)))
                        fileSettings = false
                    }) { Text("Allow for this session") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        onIntent(TerminalsIntent.FileAccess(TerminalFolder()))
                        fileSettings = false
                    }) { Text("Turn off") }
                },
            )
        }
        if (appSettings) AppAccessDialog(state, onIntent) { appSettings = false }
        val viewing = state.viewing
        val pasteImage = LocalPasteImage.current
        val closeTarget = viewing?.takeIf { it.input && it.canClose && state.sharing.relay == RelayState.ONLINE }
        val closeHost = state.sharing.starters.find { it.deviceId == closeTarget?.sourceDeviceId }
        var confirming by remember(closeTarget?.id, closeTarget?.sourceDeviceId, closeHost) { mutableStateOf(false) }
        if (confirming && closeTarget != null && closeHost != null) {
            var password by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text("Close remote terminal?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("This stops “${closeTarget.title.shortened()}” on ${closeHost.name.shortened()} and ends its running commands. Unsaved work may be lost.")
                        if (closeHost.needsPassword) OutlinedTextField(password, { if (it.length <= 256) password = it },
                            singleLine = true, label = { Text("Remote start password") },
                            visualTransformation = PasswordVisualTransformation())
                    }
                },
                confirmButton = {
                    TextButton({
                        confirming = false
                        onIntent(TerminalsIntent.CloseRemote(closeHost.deviceId, closeTarget.id, password))
                        password = ""
                    }, enabled = !state.busy && (!closeHost.needsPassword || password.isNotBlank())) {
                        Text("Close terminal", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } },
            )
        }
        val current = state.sessions.find { it.id == state.selected }.takeIf { viewing == null }
        // A second click on a tab soon after the first starts renaming it.
        var renaming by remember { mutableStateOf<String?>(null) }
        var lastClick by remember { mutableStateOf<Pair<String, TimeMark>?>(null) }
        var menu by remember { mutableStateOf<String?>(null) }
        val start: (RemoteStarter) -> Unit = { target ->
            if (target.needsPassword) prompt = target else onIntent(TerminalsIntent.StartRemote(target.deviceId))
        }
        BoxWithConstraints(Modifier.fillMaxSize().testTag("terminals-screen")) {
            val compact = maxWidth < 1040.dp
            val windowAction = if (embedded) "Detach" else "Dock"
            var expanded by remember(compact, terminalFullscreen, embedded) {
                mutableStateOf(!embedded && !compact && !terminalFullscreen)
            }
            val canExpand = maxWidth >= 760.dp
            val tiled = state.pane.open && state.pane.tiled
            var devicesExpanded by remember(terminalFullscreen) { mutableStateOf(!terminalFullscreen) }
            val sharedApps = state.pane.items.filter { it.application }
            val appKeys = sharedApps.map { it.key }.toSet()
            LaunchedEffect(appKeys, state.sharedWindow, tiled, canExpand, terminalFullscreen, workspaceSidebarVisible, compact) {
                if (canExpand && !terminalFullscreen && (appKeys.isNotEmpty() || state.sharedWindow != null)) {
                    if (tiled) devicesExpanded = true
                    else if (!workspaceSidebarVisible) expanded = true
                }
            }
            val sidebar = canExpand && if (tiled) devicesExpanded else expanded
            Row(Modifier.fillMaxSize()) {
                if (sidebar) TerminalSidebar(state, onIntent, start, showEmulatorWindow) {
                    if (tiled) devicesExpanded = false else expanded = false
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Row(
                        Modifier.fillMaxWidth().background(ShellBar).padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!sidebar) {
                            if (canExpand) TextButton(onClick = {
                                if (tiled) devicesExpanded = true else expanded = true
                            }) { Text("Sidebar") }
                        }
                        WorkspaceIcon(WorkspaceDestination.SERVER, ShellAccent)
                        val hosts = state.pane.tiles.map { it.owner ?: "This computer" }.distinct()
                        val host = when {
                            tiled && state.pane.catalog != null -> state.sharing.emulatorHosts[state.pane.catalog?.hostId] ?: "This computer"
                            tiled && hosts.size > 1 -> "Multiple devices"
                            tiled && hosts.isNotEmpty() -> hosts.first()
                            else -> viewing?.sourceName ?: "This computer"
                        }
                        Text(if (tiled && !compact) "$host   /   Emulators" else host, Modifier.weight(1f).padding(horizontal = 10.dp),
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val resultSession = viewing?.takeIf { it.input }?.id ?: current?.id
                        if (!tiled && resultSession != null) {
                            LocalResults.current?.invoke(viewing?.sourceDeviceId, "S:$resultSession", null)
                        }
                        TextButton(onClick = { onIntent(openProjects()) }, enabled = !state.busy) { Text("Projects") }
                        if ((!compact && state.canShareWindow) || sharedApps.isNotEmpty()) {
                            TextButton(onClick = { menu = "Apps" }) {
                                if (!compact) {
                                    WorkspaceIcon(WorkspaceDestination.TASKS, ShellMuted)
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text("Apps")
                                if (tiled && sharedApps.isNotEmpty()) {
                                    Text(sharedApps.size.toString(), Modifier.padding(start = 4.dp)
                                        .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(8.dp))
                                        .padding(horizontal = 5.dp), color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = 12.sp)
                                }
                            }
                        }
                        if (state.pane.offered) TextButton(
                            onClick = {
                                if (state.pane.open) onIntent(TerminalsIntent.Pane(false))
                                else onIntent(TerminalsIntent.TileScreens(true))
                            },
                            modifier = Modifier.testTag("emulator-toggle"),
                            shape = RoundedCornerShape(9.dp),
                            colors = ButtonDefaults.textButtonColors(
                                containerColor = if (tiled) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                contentColor = if (tiled) MaterialTheme.colorScheme.onPrimaryContainer else ShellAccent,
                            ),
                        ) {
                            if (!compact) DeviceGlyph()
                            Text(if (state.pane.open && !tiled) "Hide screens" else "Emulators")
                        }
                        if (!compact && state.filesAvailable) TextButton(onClick = { menu = "Files" }) {
                            WorkspaceIcon(WorkspaceDestination.INBOX, ShellMuted)
                            Spacer(Modifier.width(6.dp))
                            Text("Files")
                        }
                        if (tiled && state.pane.tiles.isNotEmpty() && state.pane.catalog == null) {
                            IconButton(onClick = {
                                onIntent(TerminalsIntent.ListAvds(viewing?.sourceDeviceId?.takeIf { it in state.sharing.emulatorHosts }))
                            }, modifier = Modifier.semantics { contentDescription = "Saved devices" }) {
                                Text("+", fontSize = 24.sp, color = ShellAccent)
                            }
                        }
                        if (state.pane.open)
                            TextButton(onClick = { onIntent(TerminalsIntent.TileScreens(!tiled)) }) {
                                Text(if (tiled) "Split" else "Device view")
                            }
                        if (!compact && toggleWindow != null)
                            TextButton(onClick = toggleWindow) { Text(windowAction) }
                        if (!compact) TextButton(onClick = toggleTerminalFullscreen) {
                            Text(if (terminalFullscreen) "Exit fullscreen" else "Fullscreen")
                        }
                        TerminalSettingsMenu(
                            settingsOpen, { settingsOpen = it }, state.preferences.fontSize, viewing != null,
                            fileAccess = if (state.filesAvailable) ({ settingsOpen = false; fileSettings = true }) else null,
                            accessSettings = if (state.canShareWindow) ({ settingsOpen = false; appSettings = true }) else null,
                            viewerSizing = current?.let { session ->
                                val share = state.sharing.shares[session.id]
                                share?.fitCandidate?.let { viewer ->
                                    val name = state.sharing.devices.find { it.id == viewer }?.name ?: "Connected device"
                                    val action: (Boolean) -> Unit = { enabled ->
                                        onIntent(TerminalsIntent.FitToViewer(session.id, viewer, enabled))
                                    }
                                    ViewerSizing(name, share.viewerControlsSize, action)
                                }
                            },
                            onZoom = { onIntent(TerminalsIntent.Zoom(it)) },
                            allowHd = allowHd, onAllowHd = onAllowHd, emulators = state.pane.offered,
                        )
                        Box {
                            IconButton(onClick = { menu = "More" }, modifier = Modifier.semantics { contentDescription = "More actions" }) {
                                Text("•••", color = ShellMuted)
                            }
                            DropdownMenu(expanded = menu != null, onDismissRequest = { menu = null }) {
                                when (menu) {
                                    "Apps" -> {
                                        Text("Apps on this computer", Modifier.padding(12.dp), color = ShellMuted)
                                        if (state.canShareWindow && !state.choosingWindow)
                                            DropdownMenuItem(text = { Text("Share app window…") },
                                                enabled = state.sharing.relay == RelayState.ONLINE,
                                                onClick = { menu = null; onIntent(TerminalsIntent.ShareWindow) })
                                        if (state.canShareWindow)
                                            DropdownMenuItem(text = { Text("Terminal app access") }, onClick = { menu = null; appSettings = true })
                                        HorizontalDivider()
                                        Text("Shared with you", Modifier.padding(12.dp), color = ShellMuted)
                                        sharedApps.forEach { app ->
                                            DropdownMenuItem(text = { Text("Open ${app.title} · ${app.owner}") }, onClick = {
                                                menu = null
                                                if (app.key in state.pane.windows) showEmulatorWindow(app.key)
                                                else onIntent(TerminalsIntent.DetachScreen(app.key))
                                            })
                                        }
                                        if (sharedApps.isEmpty())
                                            Text("No app windows shared. Run ultima apps in the remote shell to check access.",
                                                Modifier.width(275.dp).padding(12.dp))
                                    }
                                    "Files" -> {
                                        if (pasteImage != null) DropdownMenuItem(text = { Text("Paste image…") },
                                            onClick = { menu = null; pasteImage(viewing?.sourceDeviceId) })
                                        if (browseFiles != null) DropdownMenuItem(text = { Text("Browse files…") },
                                            onClick = { menu = null; browseFiles() })
                                        Text("Run ultima files in the remote shell to browse its approved folder. Downloads arrive in Inbox.",
                                            Modifier.width(280.dp).padding(16.dp))
                                        if (openInboxFiles != null)
                                            DropdownMenuItem(text = { Text("Open Inbox files") }, onClick = { menu = null; openInboxFiles() })
                                        DropdownMenuItem(text = { Text("File access on this computer") }, onClick = { menu = null; fileSettings = true })
                                    }
                                    else -> {
                                        if (compact) {
                                            DropdownMenuItem(text = { Text("Apps") }, onClick = { menu = "Apps" })
                                            if (state.filesAvailable) DropdownMenuItem(text = { Text("Files") }, onClick = { menu = "Files" })
                                            if (toggleWindow != null)
                                                DropdownMenuItem(text = { Text(windowAction) },
                                                    onClick = { menu = null; toggleWindow() })
                                            DropdownMenuItem(text = { Text(if (terminalFullscreen) "Exit fullscreen" else "Fullscreen") },
                                                onClick = { menu = null; toggleTerminalFullscreen() })
                                        }
                                        if (current != null || viewing != null) {
                                            DropdownMenuItem(text = { Text("Copy") }, onClick = { menu = null; terminalClipboard(false) })
                                            DropdownMenuItem(text = { Text("Paste") }, onClick = { menu = null; terminalClipboard(true) },
                                                enabled = current?.running == true || (viewing?.input == true && state.sharing.relay == RelayState.ONLINE))
                                        }
                                        if (!sidebar) {
                                            state.sharing.starters.forEach { target ->
                                                DropdownMenuItem(text = { Text("New terminal on ${target.name.shortened()}") },
                                                    enabled = !state.busy && state.sharing.relay == RelayState.ONLINE,
                                                    onClick = { menu = null; start(target) })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (state.choosingWindow)
                        TextButton(onClick = { onIntent(TerminalsIntent.StopWindow) }) {
                            Text(if (state.sharedWindow == null) "Cancel picker" else "Stop sharing ${state.sharedWindow}")
                        }
                    if (!tiled || !sidebar) Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically) {
                            state.sessions.forEach { session ->
                                if (session.id == renaming)
                                    TerminalNameField(session.title) { name ->
                                        renaming = null
                                        if (name != null) onIntent(TerminalsIntent.Rename(session.id, name))
                                    }
                                else
                                    SessionTab(
                                        selected = session == current,
                                        onClick = {
                                            val last = lastClick
                                            if (last?.first == session.id && last.second.elapsedNow() < 500.milliseconds)
                                                renaming = session.id
                                            else onIntent(TerminalsIntent.Select(session.id))
                                            lastClick = session.id to TimeSource.Monotonic.markNow()
                                        },
                                        label = {
                                            val title = session.title.shortened()
                                            val origin = state.sharing.startedFrom[session.id]
                                            val label = when {
                                                !session.running -> "$title (ended)"
                                                session.id in state.sharing.shares -> "$title · shared"
                                                else -> title
                                            }
                                            Text(if (origin == null) label else "$label · started from ${origin.shortened()}")
                                        },
                                        modifier =
                                            Modifier.semantics {
                                                role = Role.Tab
                                                stateDescription = "Click twice to rename"
                                            },
                                    )
                            }
                            state.sharing.remote.forEach { remote ->
                                SessionTab(
                                    selected = remote == viewing,
                                    onClick = {
                                        onIntent(TerminalsIntent.View(remote.sourceDeviceId, remote.id))
                                    },
                                    label = { Text("${remote.sourceName}: ${remote.title.shortened()}") },
                                    modifier = Modifier.semantics { role = Role.Tab },
                                )
                            }
                            // Keep the terminal viewport unchanged when a separate app window opens.
                            if (!sidebar) {
                                val screens = state.pane.items.associateBy { it.key }
                                state.pane.windows.mapNotNull { screens[it] }.forEachIndexed { index, screen ->
                                    val label = "${index + 1} · ${screen.title.shortened()}" +
                                        (screen.owner?.let { " · ${it.shortened()}" } ?: "")
                                    TextButton(
                                        onClick = { showEmulatorWindow(screen.key) },
                                        modifier = Modifier.testTag("show-window-${screen.key}"),
                                    ) { Text("Show $label") }
                                    TextButton(
                                        onClick = { onIntent(TerminalsIntent.AttachScreen(screen.key)) },
                                        modifier = Modifier.testTag("return-window-${screen.key}").semantics {
                                            contentDescription = "Return $label to the pane"
                                        },
                                    ) { Text("Back to pane") }
                                }
                            }
                        }
                        if (!sidebar) TextButton(onClick = { onIntent(TerminalsIntent.New) }, enabled = !state.busy && state.canStart) {
                            Text("New terminal")
                        }
                        val access = when {
                            viewing != null && state.sharing.relay != RelayState.ONLINE -> "Disconnected"
                            viewing?.input == true -> "You can type"
                            viewing != null -> "View only"
                            current == null -> null
                            !current.running -> "Ended"
                            state.sharing.shares[current.id]?.typing == true -> "Typing allowed"
                            current.id in state.sharing.shares -> "Shared"
                            else -> "Private"
                        }
                        if (access != null) {
                            val tint = when (access) {
                                "You can type", "Shared" -> WorkspaceStyle.green
                                "View only", "Typing allowed", "Disconnected" -> if (darkSurface) Color(0xFFFFCE8D) else Color(0xFF895009)
                                else -> ShellMuted
                            }
                            Text(access, Modifier.padding(horizontal = 6.dp)
                                .background(tint.copy(alpha = 0.1f), RoundedCornerShape(7.dp))
                                .padding(horizontal = 10.dp, vertical = 5.dp), color = tint,
                                style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                        if (closeHost != null) IconButton(
                            onClick = { confirming = true }, enabled = !state.busy,
                            modifier = Modifier.size(34.dp).semantics { contentDescription = "Close remote terminal" },
                        ) { TerminalControlIcon(ControlIcon.CLOSE, LocalContentColor.current) }
                        if (current != null) {
                            if (current.running) {
                                val shared = current.id in state.sharing.shares
                                // Always enabled: when sharing is not possible the reason is shown below.
                                FilledTonalIconToggleButton(
                                    checked = shared,
                                    onCheckedChange = { onIntent(TerminalsIntent.Share(current.id, it)) },
                                    enabled = !state.busy,
                                    modifier =
                                        Modifier.size(34.dp).semantics {
                                            contentDescription = "Show ${current.title} on my devices"
                                        },
                                ) {
                                    TerminalControlIcon(ControlIcon.SHARE, LocalContentColor.current)
                                }
                                // Shown only while shared: typing needs a share, and starts off.
                                state.sharing.shares[current.id]?.let { share ->
                                    FilledTonalIconToggleButton(
                                        checked = share.typing,
                                        onCheckedChange = { onIntent(TerminalsIntent.AllowTyping(current.id, it)) },
                                        enabled = !state.busy,
                                        modifier =
                                            Modifier.size(34.dp).testTag("terminal-allow-typing").semantics {
                                                contentDescription = "Allow typing into ${current.title} from my devices"
                                            },
                                    ) {
                                        TerminalControlIcon(ControlIcon.KEYBOARD, LocalContentColor.current)
                                    }
                                }
                            }
                            IconButton(
                                onClick = { onIntent(TerminalsIntent.Close(current.id)) },
                                enabled = !state.busy,
                                modifier =
                                    Modifier.size(34.dp).semantics {
                                        contentDescription = "Close ${current.title}"
                                    },
                            ) {
                                TerminalControlIcon(ControlIcon.CLOSE, LocalContentColor.current)
                            }
                        }
                    }
                    state.error?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }

                    // Shown whichever terminal is open and whether or not the pane is: somebody else
                    // looking at this computer's emulator is never something to find out later.
                    state.sharedWindow?.let { name ->
                        val viewers = state.pane.watched.filterKeys { it.startsWith("app-") }.values.flatten()
                        val access = if (state.windowControl) "Control allowed" else "View only"
                        val watching = if (viewers.isEmpty()) "No viewers" else "Watching · ${viewers.joinToString()}"
                        Text("Sharing $name · $access · $watching", color = MaterialTheme.colorScheme.primary)
                    }
                    val watchedEmulators = state.pane.watched.filterKeys { !it.startsWith("app-") }
                    if (watchedEmulators.isNotEmpty())
                        Text(
                            "An Android emulator of this computer is shown to " +
                                watchedEmulators.values.flatten().distinct().joinToString() +
                                (if (state.pane.control) ", which can control it." else ", view only.") +
                                " Switch it off in Settings, Privacy.",
                            Modifier.testTag("emulator-watched").semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    val terminal: @Composable (Modifier) -> Unit = { modifier ->
                        // Swing draws above Compose popups. The desktop keeps the widget and shell alive.
                        if (confirming || prompt != null || appSettings || fileSettings || menu != null) Box(modifier)
                        else if (settingsOpen && (viewing != null || current != null))
                            Box(
                                modifier.background(ShellSurface, RoundedCornerShape(14.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "Close settings to return to the terminal.",
                                    Modifier.padding(16.dp),
                                    color = MaterialTheme.colorScheme.onBackground,
                                )
                            }
                        else if (viewing != null)
                            TerminalFrame(modifier) {
                                androidx.compose.runtime.key(viewing.sourceDeviceId, viewing.id) {
                                    remoteSurface(viewing, Modifier.fillMaxSize().padding(1.dp))
                                }
                            }
                        else if (current == null)
                            Text(
                                "No terminal is open. Start one with New terminal.",
                                modifier,
                                color = ShellMuted,
                            )
                        else
                            TerminalFrame(modifier) {
                                androidx.compose.runtime.key(current.id) {
                                    surface(current, Modifier.fillMaxSize().padding(1.dp))
                                }
                            }
                    }
                    // Kept outside the branches below, so a change of layout does not reset them.
                    // Follows the remembered border; while it is dragged the pointer decides.
                    var share by remember(state.pane.share) { mutableStateOf(state.pane.share) }
                    val keepShare = { onIntent(TerminalsIntent.ResizePane(share)) }
                    var showEmulator by remember { mutableStateOf(true) }
                    LaunchedEffect(viewing?.sourceDeviceId, viewing?.id) {
                        if (viewing != null) showEmulator = false
                    }
                    // Keep the Swing terminal in the same composition slot. Reparenting it between
                    // different split layouts can leave the native view at its old size on macOS.
                    if (tiled) {
                        val pane = state.pane
                        val area = Modifier.fillMaxWidth().weight(1f)
                        if (pane.tiles.isNotEmpty() && pane.catalog == null) {
                            EmulatorTiles(pane, onIntent, emulatorPicture, area)
                        } else {
                            Box(area.padding(20.dp), contentAlignment = Alignment.TopCenter) {
                                val catalog = pane.catalog
                                if (catalog != null) {
                                    Surface(Modifier.widthIn(max = 620.dp), shape = RoundedCornerShape(18.dp), color = ShellBar) {
                                        Box(Modifier.padding(20.dp)) {
                                            SavedEmulators(catalog, state.sharing.emulatorHosts, pane.tiles.isNotEmpty(), onIntent)
                                        }
                                    }
                                } else if (pane.looking || pane.tools == null) {
                                    Text("Looking for Android emulators…", color = ShellMuted)
                                } else {
                                    val preferred = viewing?.sourceDeviceId?.takeIf { it in state.sharing.emulatorHosts }
                                    LaunchedEffect(preferred) { onIntent(TerminalsIntent.ListAvds(preferred)) }
                                    TextButton(onClick = { onIntent(TerminalsIntent.ListAvds(preferred)) }) {
                                        Text("Saved devices")
                                    }
                                }
                            }
                        }
                    }
                    else BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                        val narrow = state.pane.open && maxWidth < 620.dp
                        val split = state.pane.open && !narrow
                        val side = split && state.pane.layout == PaneLayout.SIDE
                        val stacked = split && !side
                        val width = constraints.maxWidth.coerceAtLeast(1)
                        val height = constraints.maxHeight.coerceAtLeast(1)
                        val emulator: @Composable (Modifier) -> Unit = { modifier ->
                            EmulatorPane(
                                state.pane, onIntent, emulatorPicture, modifier,
                                state.sharing.emulatorHosts, viewing?.sourceDeviceId,
                            )
                        }
                        Column(Modifier.fillMaxSize()) {
                            if (narrow) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf("Terminal" to false, "Emulator screen" to true).forEach { (name, value) ->
                                        FilterChip(
                                            selected = showEmulator == value,
                                            onClick = { showEmulator = value },
                                            label = { Text(name) },
                                            modifier = Modifier.semantics { role = Role.Tab },
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                            }
                            Row(Modifier.fillMaxWidth().weight(if (stacked) share else 1f)) {
                                if (narrow && showEmulator) emulator(Modifier.fillMaxSize())
                                else terminal(Modifier.fillMaxHeight().weight(if (side) share else 1f))
                                if (side) {
                                    SplitDivider(vertical = true, keepShare) {
                                        share = (share + it / width).coerceIn(SCREEN_PANE_SHARE_MIN, SCREEN_PANE_SHARE_MAX)
                                    }
                                    emulator(Modifier.fillMaxHeight().weight(1f - share))
                                }
                            }
                            if (stacked) {
                                SplitDivider(vertical = false, keepShare) {
                                    share = (share + it / height).coerceIn(SCREEN_PANE_SHARE_MIN, SCREEN_PANE_SHARE_MAX)
                                }
                                emulator(Modifier.fillMaxWidth().weight(1f - share))
                            }
                        }
                    }
                    if (!tiled) Row(Modifier.fillMaxWidth().background(ShellBar).padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { TerminalStatusLine(state, current, onIntent) }
                        val cols = viewing?.cols ?: current?.cols
                        val rows = viewing?.rows ?: current?.rows
                        if (cols != null && !compact) Text("$cols × $rows    ·    ${state.preferences.fontSize} pt", color = ShellMuted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun AppAccessDialog(state: TerminalsState, onIntent: (TerminalsIntent) -> Unit, close: () -> Unit) {
    var choices by remember { mutableStateOf(state.appAccess) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Terminal app access") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "This computer remembers your choices after restart. Any shell in this workspace can open the frontmost window of allowed apps. " +
                        "All confirmed devices on this account can see it, including other chats and tabs. Control also allows clicks and typing.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                DesktopApp.entries.forEach { app ->
                    Text(app.label, style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppAccess.entries.forEach { access ->
                            val label = access.name.lowercase().replaceFirstChar { it.uppercase() }
                            FilterChip(
                                selected = (choices[app] ?: AppAccess.OFF) == access,
                                onClick = { choices = choices + (app to access) },
                                label = { Text(label) },
                                modifier = Modifier.semantics { contentDescription = "${app.label} $label" },
                            )
                        }
                    }
                }
                Text("Run ultima apps, ultima open telegram or ultima stop in a host terminal.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                choices.forEach { (app, access) ->
                    if (state.appAccess[app] != access) onIntent(TerminalsIntent.TerminalAppAccess(app, access))
                }
                close()
            }) { Text("Save access") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

private class ViewerSizing(val device: String, val enabled: Boolean, val change: (Boolean) -> Unit)

@Composable
private fun TerminalSettingsMenu(
    expanded: Boolean,
    onExpanded: (Boolean) -> Unit,
    size: Int,
    remote: Boolean,
    viewerSizing: ViewerSizing?,
    onZoom: (Int) -> Unit,
    allowHd: Boolean,
    onAllowHd: (Boolean) -> Unit,
    emulators: Boolean,
    fileAccess: (() -> Unit)?,
    accessSettings: (() -> Unit)?,
) {
    Box {
        IconButton(
            onClick = { onExpanded(true) },
            modifier = Modifier.size(34.dp).semantics { contentDescription = "Terminal settings" },
        ) {
            WorkspaceIcon(WorkspaceDestination.SETTINGS, LocalContentColor.current)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpanded(false) }) {
            Column(
                Modifier.width(272.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Terminal settings", style = MaterialTheme.typography.titleMedium)
                Text("On this computer", color = ShellMuted, style = MaterialTheme.typography.bodySmall)
                Text("Font size", style = MaterialTheme.typography.titleSmall)
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    FilledTonalIconButton(
                        onClick = { onZoom(-1) },
                        enabled = size > TERMINAL_FONT_MIN,
                        modifier = Modifier.semantics { contentDescription = "Decrease font size" },
                    ) { Text("−", fontSize = 20.sp) }
                    Text("$size pt", style = MaterialTheme.typography.titleMedium)
                    FilledTonalIconButton(
                        onClick = { onZoom(1) },
                        enabled = size < TERMINAL_FONT_MAX,
                        modifier = Modifier.semantics { contentDescription = "Increase font size" },
                    ) { Text("+", fontSize = 20.sp) }
                }
                Box(
                    Modifier.fillMaxWidth().height(64.dp).background(ShellSurface, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Aa 0O 1l >_", fontFamily = FontFamily.Monospace, fontSize = size.sp, color = MaterialTheme.colorScheme.onBackground)
                }
                Text(
                    if (remote) "Remote text fits the window automatically. Adjust zoom on this device only."
                    else "Applies to all terminals on this device.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (remote) TextButton(onClick = { onZoom(0) }, enabled = size != TERMINAL_FONT_DEFAULT) {
                    Text("Fit to window")
                }
                if (viewerSizing != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Fit to viewer", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Switch(checked = viewerSizing.enabled, onCheckedChange = viewerSizing.change,
                            modifier = Modifier.semantics { contentDescription = "Fit to viewer" })
                    }
                    Text("Use the window size of ${viewerSizing.device} for this terminal until it disconnects or another viewer joins.",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (fileAccess != null) {
                    AppOutlinedButton(onClick = fileAccess, modifier = Modifier.fillMaxWidth()) { Text("Terminal file access") }
                }
                if (accessSettings != null) {
                    AppOutlinedButton(onClick = accessSettings, modifier = Modifier.fillMaxWidth()) { Text("Terminal app access") }
                    HorizontalDivider()
                }
                Text("Keyboard shortcuts", style = MaterialTheme.typography.titleSmall)
                Text("Ctrl / ⌘  +  or  −    Zoom\nCtrl / ⌘  0    Reset zoom\nF11    Fullscreen",
                    color = ShellMuted, style = MaterialTheme.typography.bodySmall)
                if (emulators) {
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Adaptive 1080p", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Switch(
                            checked = allowHd, onCheckedChange = onAllowHd,
                            modifier = Modifier.semantics { contentDescription = "Adaptive 1080p for emulators" },
                        )
                    }
                    Text(
                        "Request sharper video for large emulator windows this session. Uses more CPU and bandwidth.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { onZoom(0) }, enabled = size != TERMINAL_FONT_DEFAULT) {
                        Text("Reset to $TERMINAL_FONT_DEFAULT pt")
                    }
                    TextButton(onClick = { onExpanded(false) }) { Text("Done") }
                }
            }
        }
    }
}

/** The bar between the two parts of the split; dragging it moves the border. */
@Composable
private fun SplitDivider(vertical: Boolean, onDone: () -> Unit, onDrag: (Float) -> Unit) {
    val drag by rememberUpdatedState(onDrag)
    val done by rememberUpdatedState(onDone)
    Box(
        (if (vertical) Modifier.fillMaxHeight().width(12.dp) else Modifier.fillMaxWidth().height(12.dp))
            .testTag("split-divider")
            .semantics { contentDescription = "Border between the terminal and the emulator. Drag to move it." }
            .pointerInput(vertical) {
                detectDragGestures(onDragEnd = { done() }) { change, amount ->
                    change.consume()
                    drag(if (vertical) amount.x else amount.y)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            (if (vertical) Modifier.width(3.dp).height(36.dp) else Modifier.height(3.dp).width(36.dp))
                .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp))
        )
    }
}

/** Local composition state only. The value is discarded on dismissal or submission. */
@Composable
fun StartPasswordDialog(
    target: RemoteStarter?,
    onDismiss: () -> Unit,
    reconnectChat: Boolean = false,
    onSubmit: (String) -> Unit,
) {
    var password by remember(target) { mutableStateOf("") }
    val valid = password.isNotBlank() && password.length <= 256
    val submit = {
        if (valid) {
            onSubmit(password)
            password = ""
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(when {
            target == null -> "Set remote start password"
            reconnectChat -> "Reconnect to ${target.name.shortened()}"
            else -> "New terminal on ${target.name.shortened()}"
        }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (target == null) {
                    Text("Use a unique password. Other devices remember it until they quit Ultima. This computer stores a verifier in its system key store.")
                } else {
                    Text("Check the device ID. Ultima remembers this password in memory until you quit.")
                    Text(target.deviceId, style = MaterialTheme.typography.labelMedium)
                }
                val focus = remember { FocusRequester() }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    label = { Text("Remote start password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    isError = password.length > 256,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("start-password"),
                )
                if (password.length > 256) Text("Use at most 256 characters.")
                LaunchedEffect(focus) { focus.requestFocus() }
            }
        },
        confirmButton = {
            AppButton(onClick = submit, enabled = valid) {
                Text(when {
                    target == null -> "Set password"
                    reconnectChat -> "Reconnect to chat"
                    else -> "Start terminal"
                })
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun String.shortened() = if (length > 30) take(29) + "…" else this

/**
 * Edits a tab name in place. Enter keeps it, Escape or clicking elsewhere leaves it unchanged, and
 * an empty name returns to the title the shell sets. [done] receives null when nothing changes.
 */
@Composable
private fun TerminalNameField(title: String, done: (String?) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(title, TextRange(0, title.length))) }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
    ) {
        BasicTextField(
            value,
            { if (it.text.length <= TERMINAL_TITLE_LIMIT) value = it },
            Modifier.width(220.dp)
                .padding(horizontal = 10.dp, vertical = 7.dp)
                .focusRequester(focus)
                .onFocusChanged {
                    if (it.isFocused) focused = true else if (focused) done(null)
                }
                .onPreviewKeyEvent {
                    if (it.key == Key.Escape) {
                        done(null)
                        true
                    } else false
                }
                .semantics { contentDescription = "Terminal name" },
            singleLine = true,
            textStyle = MaterialTheme.typography.labelLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { done(value.text) }),
        )
    }
}

@Composable
private fun TerminalFrame(modifier: Modifier, content: @Composable () -> Unit) {
    Box(modifier.background(ShellSurface).padding(12.dp)) { content() }
}

@Composable
private fun SessionTab(selected: Boolean, onClick: () -> Unit, label: @Composable () -> Unit, modifier: Modifier) {
    Column(modifier.clickable(onClick = onClick).semantics { this.selected = selected }
        .width(IntrinsicSize.Max)) {
        Box(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
            androidx.compose.runtime.CompositionLocalProvider(LocalContentColor provides if (selected) MaterialTheme.colorScheme.onBackground else ShellMuted) {
                ProvideTextStyle(MaterialTheme.typography.labelLarge, label)
            }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(if (selected) ShellAccent else Color.Transparent))
    }
}

internal enum class ControlIcon { SHARE, KEYBOARD, CLOSE }

/**
 * Stroke icons: a screen sending out (share), a keyboard (allow typing) and a cross (close). Names
 * come from the button.
 */
@Composable
internal fun TerminalControlIcon(icon: ControlIcon, color: Color) {
    Canvas(Modifier.size(18.dp).clearAndSetSemantics {}) {
        val unit = size.width / 18f
        fun line(x: Float, y: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(x * unit, y * unit), Offset(x2 * unit, y2 * unit), 1.6f * unit, StrokeCap.Round)
        when (icon) {
            ControlIcon.SHARE -> {
                drawRect(color, Offset(2f * unit, 6f * unit), Size(10f * unit, 8f * unit), style = Stroke(1.6f * unit))
                line(9f, 9f, 16f, 2f)
                line(11.5f, 2f, 16f, 2f)
                line(16f, 2f, 16f, 6.5f)
            }
            ControlIcon.KEYBOARD -> {
                drawRect(color, Offset(1.5f * unit, 4.5f * unit), Size(15f * unit, 9f * unit), style = Stroke(1.6f * unit))
                listOf(4.5f, 7.5f, 10.5f, 13.5f).forEach { x -> line(x, 7.5f, x, 7.6f) }
                line(5.5f, 10.8f, 12.5f, 10.8f)
            }
            ControlIcon.CLOSE -> {
                line(4f, 4f, 14f, 14f)
                line(14f, 4f, 4f, 14f)
            }
        }
    }
}

/**
 * At most one line, in order of importance: the server connection, the watched remote terminal,
 * the share of the selected terminal, the limit, an ended shell. Nothing otherwise.
 */
@Composable
private fun TerminalStatusLine(
    state: TerminalsState,
    current: TerminalSession?,
    onIntent: (TerminalsIntent) -> Unit,
) {
    val sharing = state.sharing
    val viewing = state.viewing
    val share = current?.let { sharing.shares[it.id] }
    val involved = sharing.shares.isNotEmpty() || sharing.remote.isNotEmpty()
    val kept = if (viewing != null) " The terminal above shows the last content received." else ""
    val connection =
        when {
            !sharing.linked || !involved || sharing.relay == RelayState.ONLINE -> null
            sharing.relay == RelayState.UNSUPPORTED ->
                sharing.notice ?: "This server does not support terminal sharing. Update it."
            sharing.relay == RelayState.CONNECTING -> "Connecting to the server…$kept"
            else -> "Not connected to the server. Trying again by itself.$kept"
        }
    val text =
        connection
            ?: when {
                viewing != null -> "Encrypted   ·   Connected   ·   " +
                    (if (viewing.input) "Typing on ${viewing.sourceName}" else "Viewing ${viewing.sourceName}") +
                    (sharing.typingNotice?.let { "   ·   $it" } ?: "")
                share != null -> {
                    val names = sharing.devices.associate { it.id to it.name }
                    fun named(ids: Collection<String>) = ids.joinToString { names[it] ?: "a paired device" }
                    (if (share.typing) "Typing allowed for " else "View-only for ") + named(share.recipients) + " · " +
                        (if (share.typingNow.isNotEmpty()) "${named(share.typingNow)} typed just now · " else "") +
                        (if (share.viewers == 0) "nobody is watching" else "${share.viewers} watching") +
                        ". Encrypted between confirmed devices." +
                        (sharing.notice?.let { " $it" } ?: "")
                }
                !state.canStart -> "$TERMINAL_SESSION_LIMIT of $TERMINAL_SESSION_LIMIT terminals are open."
                current?.running == false -> "The shell has ended."
                else -> if (current == null) "Ready" else "Local session"
            }
    Row(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text,
            Modifier.weight(1f, fill = false),
            color = if (connection != null) MaterialTheme.colorScheme.error else ShellMuted,
            style = MaterialTheme.typography.bodySmall,
        )
        if (connection != null)
            AppOutlinedButton(
                onClick = { onIntent(TerminalsIntent.Reconnect) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
            ) {
                Text("Reconnect")
            }
    }
}
