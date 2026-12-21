package app.ultima.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.unit.dp
import app.ultima.platform.desktop.TerminalCommand
import app.ultima.platform.desktop.TerminalComponent

/**
 * The terminal widgets of one open workspace: one per local session and per watched remote
 * session, made when first shown and kept until that session is gone. Switching tabs or leaving
 * the Terminals screen therefore keeps scrollback and the screen of full-screen programs. Used
 * from the user-interface thread only.
 */
internal class TerminalWidgets {
    private val open = HashMap<String, TerminalComponent>()

    fun get(key: String, make: () -> TerminalComponent?): TerminalComponent? =
        open[key] ?: make()?.also { open[key] = it }

    /** Disposes the widgets of sessions that no longer exist. */
    fun retain(keys: Set<String>) {
        open.keys.filter { it !in keys }.forEach { open.remove(it)?.dispose() }
    }

    fun clipboard(key: String, paste: Boolean) {
        open[key]?.clipboard(paste)
    }

    fun disposeAll() = retain(emptySet())
}

/**
 * Places an existing terminal widget and gives it the keyboard. On Linux a Swing component is
 * always drawn above Compose content, so while a menu or dialog is open ([covered]) a placeholder
 * takes its place; the widget and the shell are untouched.
 */
@Composable
internal fun TerminalSurface(
    terminal: TerminalComponent?,
    covered: Boolean,
    modifier: Modifier,
    onCommand: (TerminalCommand) -> Unit,
) {
    if (terminal == null) return
    val currentCommand = rememberUpdatedState(onCommand)
    LaunchedEffect(terminal) { terminal.commands.collect { currentCommand.value(it) } }
    val preview = terminal.preview.collectAsState().value
    if (!covered && preview != null) TerminalImageWindow(preview, terminal::dismissPreview)
    if (covered)
        Box(
            modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "The terminal is hidden while a menu or dialog is open. It keeps running.",
                Modifier.padding(24.dp),
            )
        }
    else {
        SwingPanel(factory = { terminal.component }, modifier = modifier)
        // After a new terminal, a tab switch, opening the screen or closing a menu: type at once.
        LaunchedEffect(terminal) { terminal.focus() }
    }
}
