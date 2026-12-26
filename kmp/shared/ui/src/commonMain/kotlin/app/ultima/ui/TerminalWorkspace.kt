package app.ultima.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ultima.domain.*
import app.ultima.presentation.*

internal val ShellSurface @Composable get() = MaterialTheme.colorScheme.background
internal val ShellBar @Composable get() = MaterialTheme.colorScheme.surface
internal val ShellMuted @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
internal val ShellAccent @Composable get() = MaterialTheme.colorScheme.primary
private val selection @Composable get() = MaterialTheme.colorScheme.primaryContainer

private val terminalDark = darkColorScheme(
    background = Color(0xFF151A24), surface = Color(0xFF212631), surfaceContainer = Color(0xFF303744),
    surfaceVariant = Color(0xFF242C3D), surfaceContainerLow = Color(0xFF1B202C),
    onSurface = Color(0xFFF4F6FC), onBackground = Color(0xFFF4F6FC),
    onSurfaceVariant = Color(0xFFB0BCD1), outlineVariant = Color(0xFF414C60),
    primary = Color(0xFF87BCFF), onPrimary = Color(0xFF151A24), primaryContainer = Color(0xFF354E72),
    secondaryContainer = Color(0xFF354E72), onSecondaryContainer = Color.White,
)
private val terminalLight = lightWorkspaceColors.copy(background = Color.White, surface = Color(0xFFF7F8FB),
    primaryContainer = Color(0xFFDCEAFF), surfaceContainerLow = Color(0xFFEEF2F8))

@Composable
internal fun TerminalTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (LocalAppearance.current.terminal.isDark()) terminalDark else terminalLight,
        typography = WorkspaceStyle.typography,
    ) { Surface(Modifier.fillMaxSize(), color = ShellSurface, content = content) }
}

@Composable
private fun SideEntry(label: String, active: Boolean, action: () -> Unit, modifier: Modifier = Modifier, device: Boolean = false) {
    Row(
        modifier.fillMaxWidth().background(if (active) selection else Color.Transparent, RoundedCornerShape(9.dp))
            .clickable(onClick = action).semantics { selected = active }.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (device) DeviceGlyph() else WorkspaceIcon(WorkspaceDestination.TERMINALS, if (active) ShellAccent else ShellMuted)
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
    }
}

@Composable
private fun Section(label: String) {
    Text(label, Modifier.padding(start = 12.dp, top = 18.dp, bottom = 6.dp),
        color = ShellMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun SharedAppsSection(
    state: TerminalsState,
    onIntent: (TerminalsIntent) -> Unit,
    raise: (String) -> Unit,
    workspace: Boolean = false,
) {
    val apps = state.pane.items.filter { it.application }
    if (apps.isEmpty() && state.sharedWindow == null) return
    val accent = if (workspace) MaterialTheme.colorScheme.primary else ShellAccent
    val muted = if (workspace) WorkspaceStyle.muted else ShellMuted
    if (workspace) NavigationSectionLabel("SHARED APPS") else Section("Shared apps")
    state.sharedWindow?.let { title ->
        SharedAppRow(title, "Sharing from this computer", "Stop", accent, muted, Modifier.testTag("stop-shared-app")) {
            onIntent(TerminalsIntent.StopWindow)
        }
    }
    apps.forEach { app ->
        val open = app.key in state.pane.windows
        val tag = if (workspace) "workspace-app" else "show-window"
        SharedAppRow(app.title, app.owner.orEmpty(), if (open) "Show" else "Open", accent, muted,
            Modifier.testTag("$tag-${app.key}")) {
            if (open) raise(app.key) else onIntent(TerminalsIntent.DetachScreen(app.key))
        }
        if (open && !workspace) TextButton(onClick = { onIntent(TerminalsIntent.AttachScreen(app.key)) },
            modifier = Modifier.testTag("return-window-${app.key}")) { Text("Back to pane") }
    }
}

@Composable
private fun SharedAppRow(
    title: String, owner: String, action: String, accent: Color, muted: Color,
    modifier: Modifier, click: () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().clickable(onClick = click).padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        WorkspaceIcon(WorkspaceDestination.TASKS, accent)
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
            Text(owner, color = muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(action, color = accent, fontSize = 13.sp)
    }
}

private data class SidebarTerminal(val id: String, val label: String, val project: ProjectRow?)

@Composable
private fun TerminalGroups(
    sessions: List<SidebarTerminal>, selected: String?, ungrouped: String, onSelect: (String) -> Unit,
) {
    if (sessions.none { it.project != null }) {
        sessions.forEach { SideEntry(it.label, selected == it.id, { onSelect(it.id) }) }
        return
    }
    val groups = sessions.groupBy { it.project?.id }
    val names = groups.values.mapNotNull { it.first().project?.name }
    for ((id, members) in groups.entries.sortedBy { it.key == null }) key(id) {
        val name = members.first().project?.name
        val title = when {
            name == null -> ungrouped
            names.count { it == name } > 1 -> "$name · ${id?.takeLast(6)}"
            else -> name
        }
        val active = members.any { it.id == selected }
        var expanded by remember { mutableStateOf(true) }
        LaunchedEffect(selected, active) { if (active) expanded = true }
        val color = if (active) ShellAccent else ShellMuted
        Row(
            Modifier.fillMaxWidth().testTag("terminal-group-${id ?: "other"}")
                .clickable(onClickLabel = if (expanded) "Collapse" else "Expand") { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Canvas(Modifier.size(10.dp)) {
                val a = if (expanded) size.width * 0.1f else size.width * 0.3f
                val b = if (expanded) size.height * 0.3f else size.height * 0.1f
                val start = androidx.compose.ui.geometry.Offset(a, b)
                val tip = if (expanded) center.copy(y = size.height - b) else center.copy(x = size.width - a)
                val end = if (expanded) start.copy(x = size.width - a) else start.copy(y = size.height - b)
                drawLine(color, start, tip, 1.5.dp.toPx())
                drawLine(color, tip, end, 1.5.dp.toPx())
            }
            if (id != null) FolderMark(Modifier.size(17.dp), small = true)
            Text(title, Modifier.weight(1f), color = if (active) ShellAccent else MaterialTheme.colorScheme.onSurface,
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(members.size.toString(), color = color, fontSize = 12.sp)
        }
        if (expanded) for (session in members) {
            SideEntry(session.label, selected == session.id, { onSelect(session.id) }, Modifier.padding(start = 10.dp))
        }
    }
}

@Composable
internal fun TerminalSidebar(
    state: TerminalsState, onIntent: (TerminalsIntent) -> Unit, start: (RemoteStarter) -> Unit,
    raise: (String) -> Unit, collapse: () -> Unit,
) {
    Column(Modifier.width(if (state.pane.tiled) 264.dp else 242.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceVariant)
        .padding(12.dp).testTag("terminal-sidebar")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            IconButton(onClick = collapse, modifier = Modifier.semantics { contentDescription = "Hide sidebar" }) {
                val ink = ShellMuted
                Canvas(Modifier.size(21.dp, 15.dp)) {
                    drawRoundRect(ink, cornerRadius = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
                    drawLine(ink, center.copy(x = size.width / 3, y = 0f),
                        center.copy(x = size.width / 3, y = size.height), 1.5.dp.toPx())
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Terminals", Modifier.weight(1f).padding(12.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (state.pane.tiled) IconButton(onClick = { onIntent(TerminalsIntent.New) },
                enabled = !state.busy && state.canStart, modifier = Modifier.semantics { contentDescription = "New terminal" }) {
                Text("+", fontSize = 26.sp, color = ShellAccent)
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            val pane = state.pane
            SharedAppsSection(state, onIntent, raise)
            Section("This computer")
            // Keep the tab numbers even when projects interleave in the original list.
            val local = state.sessions.mapIndexed { index, session ->
                SidebarTerminal(session.id, "${index + 1}   ${session.title}", state.localSessionProjects[session.id])
            }
            TerminalGroups(local, state.selected.takeIf { !pane.tiled && state.viewing == null }, "No project") {
                onIntent(TerminalsIntent.Select(it))
            }
            if (!state.pane.tiled) TextButton(onClick = { onIntent(TerminalsIntent.New) }, enabled = !state.busy && state.canStart) {
                Text("New terminal")
            }
            val offline = state.sharing.linked && state.sharing.relay == RelayState.OFFLINE
            if (state.sharing.remote.isNotEmpty() || state.sharing.starters.isNotEmpty() || offline) {
                Section("Remote devices")
                if (offline) Text("Offline", color = ShellMuted)
            }
            state.sharing.remote.groupBy { it.sourceDeviceId }.forEach { (id, sessions) ->
                val activeHost = state.pane.tiles.any { it.key.startsWith("remote:$id:") }
                Row(Modifier.fillMaxWidth().background(if (activeHost) selection else Color.Transparent, RoundedCornerShape(9.dp))
                    .padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    WorkspaceIcon(WorkspaceDestination.SERVER, ShellAccent)
                    Text(sessions.first().sourceName, Modifier.weight(1f).padding(horizontal = 10.dp),
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.sharing.relay == RelayState.ONLINE) Box(Modifier.size(8.dp).background(Color(0xFF18CA99), RoundedCornerShape(4.dp)))
                }
                key(id) {
                    val current = state.viewing?.takeIf { !pane.tiled && it.sourceDeviceId == id }
                    val remote = sessions.map { SidebarTerminal(it.id, it.title, state.remoteSessionProjects[id to it.id]) }
                    Column(Modifier.padding(start = 8.dp)) {
                        TerminalGroups(remote, current?.id, "Other terminals") { onIntent(TerminalsIntent.View(id, it)) }
                    }
                }
            }
            if (state.sharing.routeLabel.isNotEmpty()) Text(state.sharing.routeLabel, color = ShellMuted)
            state.sharing.starters.forEach { target ->
                if (target.password) key(target.deviceId) { ComputerStatus(target, state, onIntent) }
                TextButton(onClick = { start(target) }, enabled = !state.busy && state.sharing.relay == RelayState.ONLINE) {
                    Text("New terminal on ${target.name.take(30)}")
                }
            }
            val detached = pane.windows.mapNotNull { key -> pane.items.find { it.key == key } }
                .filterNot { it.application }
            if (detached.isNotEmpty() || pane.tiles.isNotEmpty()) Section("Open windows")
            pane.tiles.forEach { screen ->
                SideEntry(screen.title.replace('_', ' '), true, { onIntent(TerminalsIntent.ChooseScreen(screen.key)) },
                    Modifier.padding(vertical = 2.dp), device = true)
            }
            detached.forEachIndexed { index, screen ->
                val label = "${index + 1} · ${screen.title}" + (screen.owner?.let { " · $it" } ?: "")
                SideEntry("Show $label", false, { raise(screen.key) }, Modifier.testTag("show-window-${screen.key}"))
                TextButton(onClick = { onIntent(TerminalsIntent.AttachScreen(screen.key)) },
                    modifier = Modifier.testTag("return-window-${screen.key}")) { Text("Back to pane") }
            }
        }
    }
}

@Composable
private fun ComputerStatus(target: RemoteStarter, state: TerminalsState, send: (TerminalsIntent) -> Unit) {
    var request by remember { mutableStateOf<Long?>(null) }
    var password by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ComputerCommand?>(null) }
    var submitted by remember { mutableStateOf(ComputerCommand.STATUS) }
    val result = state.computer?.takeIf { it.request == request }
    val report = result?.report
    val enabled = !state.busy && state.sharing.relay == RelayState.ONLINE
    fun submit(command: ComputerCommand) {
        val id = kotlin.random.Random.nextLong()
        request = id
        submitted = command
        send(TerminalsIntent.Computer(id, target.deviceId, password, command, report?.token
            ?.takeUnless { command == ComputerCommand.STATUS } ?: ProjectRequest.ROOT))
        password = ""
        pending = null
    }
    fun close() { request = null; password = ""; pending = null }
    TextButton(onClick = {
        if (target.needsPassword) request = kotlin.random.Random.nextLong() else submit(ComputerCommand.STATUS)
    }, enabled = enabled) { Text("Computer status · ${target.name.take(28)}") }
    if (request == null) return
    val action = pending
    val prompt = action != null || target.needsPassword
    val launcher = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text(action?.let { "${it.label} on ${target.name}?" } ?: target.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.sharing.relay != RelayState.ONLINE) {
                    Text("Offline · Reconnect to check the desktop.")
                } else if (action == ComputerCommand.LOCK_DESKTOP) {
                    Text("Lock the physical screen and keep apps running. Enter the Remote Start password again to confirm.")
                } else if (action != null) {
                    Text("This may interrupt sessions and lose unsaved work. Enter the Remote Start password again to confirm.")
                } else if (report != null) {
                    val m = report.metrics
                    val minutes = m[0].toLong() / 60
                    Row {
                        Text("Desktop", Modifier.weight(1f))
                        Text(report.desktop.label, color = MaterialTheme.colorScheme.primary)
                    }
                    report.rustDeskId?.let { id ->
                        var failed by remember(report.token) { mutableStateOf(false) }
                        TextButton(onClick = {
                            password = ""
                            try {
                                launcher.openUri("rustdesk://connection/new/$id")
                                failed = false
                            } catch (_: Exception) {
                                failed = true
                            }
                        }, enabled = enabled) { Text("Open RustDesk · $id") }
                        Text(if (failed) "Open RustDesk manually and enter ID $id."
                             else "Verify the ID before signing in. The physical screen will be visible.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Up ${minutes / 60}h ${minutes % 60}m  ·  CPU ${m[1]}%")
                    Text("RAM ${m[2]} / ${m[3]} MiB  ·  ${m[4].toLong() / 1024} GiB free")
                    HorizontalDivider()
                    listOf("Server", "PostgreSQL", "Amnezia", "VPN bridge", "Watchdog", "Terminal host").forEachIndexed { index, name ->
                        Row {
                            Text(name, Modifier.weight(1f))
                            Text(m.getOrNull(index + 5) ?: "connected", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    if (report.actions.isNotEmpty()) HorizontalDivider()
                    report.actions.forEach { item ->
                        TextButton({ pending = item }, enabled = enabled) { Text(item.label + "…") }
                    }
                } else if (result != null) {
                    Text(if (submitted == ComputerCommand.LOCK_DESKTOP) "Lock requested. Refresh to check the desktop."
                         else "Command scheduled. The computer may disconnect.")
                }
                if (state.busy) LinearProgressIndicator()
                else state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (prompt) OutlinedTextField(password, { if (it.length <= 256) password = it },
                    label = { Text("Remote Start password") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
            }
        },
        confirmButton = {
            TextButton({ submit(action ?: ComputerCommand.STATUS) },
                enabled = enabled && (!prompt || password.isNotBlank()) && (action == null || report != null)) {
                Text(action?.label ?: if (report == null) "Check status" else "Refresh")
            }
        },
        dismissButton = { TextButton(::close) { Text(if (action == null) "Done" else "Cancel") } },
    )
}

@Composable
internal fun EmulatorTiles(pane: EmulatorPaneState, send: (TerminalsIntent) -> Unit, picture: EmulatorPicture, modifier: Modifier) {
    BoxWithConstraints(modifier.testTag("emulator-tiles")) {
        val tiles = pane.tiles
        val width = if (tiles.size == 1) maxWidth else maxOf(292.dp, (maxWidth - 1.dp) / 2)
        Row(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
            tiles.forEachIndexed { index, screen ->
                if (index > 0) VerticalDivider()
                key(screen.key) {
                    val input = { event: ScreenInput -> send(TerminalsIntent.ScreenEvent(event, screen.key)) }
                    Column(Modifier.width(width).fillMaxHeight().padding(horizontal = 18.dp, vertical = 20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DeviceGlyph()
                            Column(Modifier.weight(1f)) {
                                Text(screen.title.replace('_', ' '), fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${screen.owner ?: "This computer"} · ${screen.key.substringAfterLast(':')}",
                                    color = ShellMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }

                            IconButton(
                                onClick = { send(TerminalsIntent.DetachScreen(screen.key)) },
                                modifier = Modifier.semantics { contentDescription = "Detach ${screen.title}" },
                            ) { TerminalControlIcon(ControlIcon.SHARE, ShellMuted) }
                            Box {
                                var confirmStop by remember(screen.title) { mutableStateOf(false) }
                                if (confirmStop && screen.control) StopEmulatorDialog(screen, { confirmStop = false }) {
                                    send(TerminalsIntent.StopAvd(screen.key, screen.title))
                                }
                                var more by remember { mutableStateOf(false) }
                                IconButton(onClick = { more = true }, modifier = Modifier.semantics {
                                    contentDescription = "Options for ${screen.title}"
                                }) { Text("•••", color = ShellMuted) }
                                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                                    DropdownMenuItem(text = { Text("Show beside terminal") }, onClick = {
                                        more = false
                                        send(TerminalsIntent.ChooseScreen(screen.key))
                                    })
                                    if (screen.control) listOf("Power" to ScreenKey.POWER,
                                        "Volume −" to ScreenKey.VOLUME_DOWN, "Volume +" to ScreenKey.VOLUME_UP
                                    ).forEach { (label, button) ->
                                        DropdownMenuItem(text = { Text(label) }, onClick = {
                                            more = false
                                            input(ScreenInput.Key(button))
                                        })
                                    }
                                    if (screen.control) {
                                        HorizontalDivider()
                                        DropdownMenuItem(text = { Text("Stop emulator", color = MaterialTheme.colorScheme.error) },
                                            onClick = { more = false; confirmStop = true })
                                    }
                                }
                            }
                        }
                        pane.stopError?.takeIf { it.first == screen.key }?.let {
                            Text(it.second, color = MaterialTheme.colorScheme.error)
                        }
                        if (!screen.control) Text("View only", color = ShellMuted, fontSize = 13.sp)
                        EmulatorScreen(screen, input, picture, Modifier.fillMaxWidth().weight(1f).padding(vertical = 18.dp), framed = true)
                        DeviceNavigation(screen, input)
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}
