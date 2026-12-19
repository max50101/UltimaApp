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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ultima.domain.*
import app.ultima.presentation.*

internal val ShellSurface = Color(0xFF151A24)
internal val ShellBar = Color(0xFF212631)
internal val ShellMuted = Color(0xFFB0BCD1)
internal val ShellAccent = Color(0xFF87BCFF)
private val selection = Color(0xFF354E72)

@Composable
internal fun TerminalTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = ShellSurface, surface = ShellBar, surfaceContainer = Color(0xFF303744),
            onSurface = Color(0xFFF4F6FC), onBackground = Color(0xFFF4F6FC),
            onSurfaceVariant = ShellMuted, outlineVariant = Color(0xFF414C60),
            primary = ShellAccent, onPrimary = ShellSurface, primaryContainer = selection,
            secondaryContainer = selection, onSecondaryContainer = Color.White,
        ),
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

@Composable
internal fun TerminalSidebar(
    state: TerminalsState, onIntent: (TerminalsIntent) -> Unit, start: (RemoteStarter) -> Unit,
    raise: (String) -> Unit, collapse: () -> Unit,
) {
    Column(Modifier.width(if (state.pane.tiled) 264.dp else 242.dp).fillMaxHeight().background(Color(0xFF242C3D))
        .padding(12.dp).testTag("terminal-sidebar")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            IconButton(onClick = collapse, modifier = Modifier.semantics { contentDescription = "Hide sidebar" }) {
                Canvas(Modifier.size(21.dp, 15.dp)) {
                    drawRoundRect(ShellMuted, cornerRadius = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
                    drawLine(ShellMuted, center.copy(x = size.width / 3, y = 0f),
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
            state.sessions.forEachIndexed { index, session ->
                SideEntry("${index + 1}   ${session.title}", !state.pane.tiled && state.viewing == null && state.selected == session.id,
                    { onIntent(TerminalsIntent.Select(session.id)) })
            }
            if (!state.pane.tiled) TextButton(onClick = { onIntent(TerminalsIntent.New) }, enabled = !state.busy && state.canStart) {
                Text("New terminal")
            }
            if (state.sharing.remote.isNotEmpty() || state.sharing.starters.isNotEmpty()) Section("Remote devices")
            state.sharing.remote.groupBy { it.sourceDeviceId }.forEach { (id, sessions) ->
                val activeHost = state.pane.tiles.any { it.key.startsWith("remote:$id:") }
                Row(Modifier.fillMaxWidth().background(if (activeHost) selection else Color.Transparent, RoundedCornerShape(9.dp))
                    .padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    WorkspaceIcon(WorkspaceDestination.SERVER, ShellAccent)
                    Text(sessions.first().sourceName, Modifier.weight(1f).padding(horizontal = 10.dp),
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.sharing.relay == RelayState.ONLINE) Box(Modifier.size(8.dp).background(Color(0xFF18CA99), RoundedCornerShape(4.dp)))
                }
                sessions.forEach { session ->
                    SideEntry(session.title, !state.pane.tiled && state.viewing?.let { it.sourceDeviceId == id && it.id == session.id } == true,
                        { onIntent(TerminalsIntent.View(id, session.id)) }, Modifier.padding(start = 8.dp))
                }
            }
            state.sharing.starters.forEach { target ->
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
