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
import app.ultima.domain.TerminalIo
import app.ultima.platform.desktop.TerminalCommand
import app.ultima.platform.desktop.TerminalComponent

/**
 * The terminal widgets of one open workspace: one per local session and per watched remote
 * session. Switching tabs keeps the widget. If a viewer takes over the local grid or changes
 * its size, the replacement widget starts from the PTY screen at the new dimensions. Used
 * from the user-interface thread only.
 */
internal class TerminalWidgets {
    private data class Entry(val widget: TerminalComponent, val sourceGrid: Pair<Int, Int>?)
    private val open = HashMap<String, Entry>()

    fun get(key: String, sourceGrid: Pair<Int, Int>? = null, make: (restoringLocalGrid: Boolean) -> TerminalComponent?): TerminalComponent? {
        val existing = open[key]
        if (existing != null && existing.sourceGrid == sourceGrid) return existing.widget
        // A cursor-addressed redraw cannot be replayed at a different column count.
        open.remove(key)?.widget?.dispose()
        return make(existing?.sourceGrid != null && sourceGrid == null)?.also { open[key] = Entry(it, sourceGrid) }
    }

    /** Disposes the widgets of sessions that no longer exist. */
    fun retain(keys: Set<String>) {
        open.keys.filter { it !in keys }.forEach { open.remove(it)?.widget?.dispose() }
    }

    fun clipboard(key: String, paste: Boolean) {
        open[key]?.widget?.clipboard(paste)
    }

    fun disposeAll() = retain(emptySet())
}

/** Replay the PTY screen at its current size, not historical bytes from earlier sizes. */
internal class LocalTerminalView(private val io: TerminalIo, private val controlled: Boolean) : TerminalIo by io {
    override val output = io.screenThenOutput(256 * 1024)
    override fun resize(cols: Int, rows: Int) {
        if (!controlled) io.resize(cols, rows)
    }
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
    val dark = app.ultima.ui.LocalAppearance.current.terminal.isDark()
    androidx.compose.runtime.SideEffect { terminal.setDark(dark) }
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
        androidx.compose.runtime.key(terminal) { SwingPanel(factory = { terminal.component }, modifier = modifier) }
        // After a new terminal, a tab switch, opening the screen or closing a menu: type at once.
        LaunchedEffect(terminal) { terminal.focus() }
    }
}
