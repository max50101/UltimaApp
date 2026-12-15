package app.ultima.ui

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
private fun SideEntry(label: String, active: Boolean, action: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().background(if (active) selection else Color.Transparent, RoundedCornerShape(9.dp))
            .clickable(onClick = action).semantics { selected = active }.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        WorkspaceIcon(WorkspaceDestination.TERMINALS, if (active) ShellAccent else ShellMuted)
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
    }
}

@Composable
private fun Section(label: String) {
    Text(label, Modifier.padding(start = 12.dp, top = 18.dp, bottom = 6.dp),
        color = ShellMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun TerminalSidebar(
    state: TerminalsState, onIntent: (TerminalsIntent) -> Unit, start: (RemoteStarter) -> Unit,
    raise: (String) -> Unit, collapse: () -> Unit,
) {
    Column(Modifier.width(242.dp).fillMaxHeight().background(Color(0xFF242C3D))
        .padding(12.dp).testTag("terminal-sidebar")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = collapse) { Text("Hide sidebar") }
        }
        Text("Terminals", Modifier.padding(12.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Section("This computer")
            state.sessions.forEachIndexed { index, session ->
                SideEntry("${index + 1}   ${session.title}", state.viewing == null && state.selected == session.id,
                    { onIntent(TerminalsIntent.Select(session.id)) })
            }
            TextButton(onClick = { onIntent(TerminalsIntent.New) }, enabled = !state.busy && state.canStart) {
                Text("New terminal")
            }
            if (state.sharing.remote.isNotEmpty() || state.sharing.starters.isNotEmpty()) Section("Remote devices")
            state.sharing.remote.groupBy { it.sourceDeviceId }.forEach { (id, sessions) ->
                Text(sessions.first().sourceName, Modifier.padding(10.dp), fontWeight = FontWeight.SemiBold)
                sessions.forEach { session ->
                    SideEntry(session.title, state.viewing?.let { it.sourceDeviceId == id && it.id == session.id } == true,
                        { onIntent(TerminalsIntent.View(id, session.id)) }, Modifier.padding(start = 8.dp))
                }
            }
            state.sharing.starters.forEach { target ->
                TextButton(onClick = { start(target) }, enabled = !state.busy && state.sharing.relay == RelayState.ONLINE) {
                    Text("New terminal on ${target.name.take(30)}")
                }
            }
            val pane = state.pane
            val detached = pane.windows.mapNotNull { key -> pane.items.find { it.key == key } }
            if (detached.isNotEmpty() || pane.tiles.size == 2) Section("Open windows")
            pane.tiles.forEach { screen ->
                SideEntry(screen.title, true, { onIntent(TerminalsIntent.ChooseScreen(screen.key)) })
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
        val width = maxOf(310.dp, maxWidth / 2)
        Row(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
            pane.tiles.forEach { screen ->
                key(screen.key) {
                    val input = { event: ScreenInput -> send(TerminalsIntent.ScreenEvent(event, screen.key)) }
                    Column(Modifier.width(width).fillMaxHeight().padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(screen.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(screen.owner ?: "This computer", color = ShellMuted, fontSize = 13.sp)
                            }
                            if (!screen.control) Text("View only", color = ShellMuted)
                            TextButton(onClick = { send(TerminalsIntent.DetachScreen(screen.key)) }) { Text("Detach") }
                        }
                        EmulatorScreen(screen, input, picture, Modifier.fillMaxWidth().weight(1f))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            listOf("Back" to ScreenKey.BACK, "Home" to ScreenKey.HOME, "Recents" to ScreenKey.RECENTS)
                                .forEach { (title, button) ->
                                    TextButton(enabled = screen.control, onClick = { input(ScreenInput.Key(button)) }) { Text(title) }
                                }
                        }
                    }
                }
            }
        }
    }
}
