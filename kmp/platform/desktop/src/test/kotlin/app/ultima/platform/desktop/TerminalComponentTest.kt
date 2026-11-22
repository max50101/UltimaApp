package app.ultima.platform.desktop

import app.ultima.domain.TerminalIo
import com.jediterm.terminal.ui.JediTermWidget
import java.awt.GraphicsEnvironment
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume

class TerminalComponentTest {
    @Test
    fun tabShortcutsAreTakenByTheWidgetAndNeverTypedIntoTheShell() = runBlocking {
        Assume.assumeFalse("Needs a display", GraphicsEnvironment.isHeadless())
        val typed = CopyOnWriteArrayList<String>()
        val io =
            object : TerminalIo {
                override val output: Flow<ByteArray> = emptyFlow()

                override fun screenThenOutput(maxBytes: Int) = output

                override fun input(bytes: ByteArray) {
                    typed += String(bytes)
                }

                override fun resize(cols: Int, rows: Int) = Unit
            }
        lateinit var terminal: TerminalComponent
        SwingUtilities.invokeAndWait { terminal = TerminalComponent(io) }
        try {
            val received =
                async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                    withTimeout(10_000) { terminal.commands.take(TerminalCommand.entries.size).toList() }
                }
            val panel = (terminal.component as JediTermWidget).terminalPanel
            fun press(key: Int, modifiers: Int, char: Char = KeyEvent.CHAR_UNDEFINED) =
                SwingUtilities.invokeAndWait {
                    // What Swing calls for the focused component; no window focus is needed here.
                    panel.processKeyEvent(
                        KeyEvent(panel, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, key, char)
                    )
                }
            val both = InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK
            listOf(KeyEvent.VK_T, KeyEvent.VK_W, KeyEvent.VK_RIGHT, KeyEvent.VK_LEFT).forEach { press(it, both) }
            // Text size: Ctrl with plus, minus and zero.
            listOf(KeyEvent.VK_EQUALS, KeyEvent.VK_MINUS, KeyEvent.VK_0).forEach {
                press(it, InputEvent.CTRL_DOWN_MASK)
            }
            assertEquals(TerminalCommand.entries.toList(), received.await())
            assertTrue(typed.isEmpty(), "shortcuts reached the shell: $typed")

            // An ordinary key still goes to the shell. The widget starts and sends on its own
            // threads, so the key is repeated until it arrives.
            withTimeout(10_000) {
                while (typed.isEmpty()) {
                    press(KeyEvent.VK_X, 0, 'x')
                    SwingUtilities.invokeAndWait {
                        panel.processKeyEvent(
                            KeyEvent(panel, KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0, KeyEvent.VK_UNDEFINED, 'x')
                        )
                    }
                    delay(100)
                }
            }
            assertTrue(typed.all { it == "x" }, "unexpected input: $typed")
        } finally {
            SwingUtilities.invokeAndWait { terminal.dispose() }
        }
    }

    @Test
    fun aWatchedTerminalIsHeldToTheGridOfItsSourceWhateverTheWindowSize() = runBlocking {
        Assume.assumeFalse("Needs a display", GraphicsEnvironment.isHeadless())
        val io =
            object : TerminalIo {
                override val output: Flow<ByteArray> = emptyFlow()

                override fun screenThenOutput(maxBytes: Int) = output

                override fun input(bytes: ByteArray) = Unit

                override fun resize(cols: Int, rows: Int) = Unit
            }
        val grid = MutableStateFlow(100 to 30)
        lateinit var terminal: TerminalComponent
        SwingUtilities.invokeAndWait { terminal = TerminalComponent(io, grid) }
        try {
            val pane = terminal.component as javax.swing.JScrollPane
            val widget = pane.viewport.view as JediTermWidget
            suspend fun shows(cols: Int, rows: Int) =
                withTimeout(10_000) {
                    while (widget.terminalTextBuffer.width != cols || widget.terminalTextBuffer.height != rows)
                        delay(50)
                }
            fun size(width: Int, height: Int) = SwingUtilities.invokeAndWait { pane.setSize(width, height) }
            fun wanted(): java.awt.Dimension {
                lateinit var result: java.awt.Dimension
                SwingUtilities.invokeAndWait { result = widget.preferredSize }
                return result
            }

            // A large area: the grid is the source's, not what would fit, at the normal font.
            size(1800, 1000)
            shows(100, 30)
            val roomy = wanted()
            assertTrue(roomy.width <= 1800 && roomy.height <= 1000, "does not fit: $roomy")

            // The source is resized: the viewer follows. A small area shrinks the font; when even
            // the smallest font does not fit, the area scrolls instead of changing the grid.
            grid.value = 160 to 50
            shows(160, 50)
            size(1000, 500)
            shows(160, 50)
            val shrunk = wanted()
            size(300, 200)
            shows(160, 50)
            val smallest = wanted()
            assertTrue(smallest.width > 300 && smallest.height > 200, "should need scrolling: $smallest")
            assertTrue(smallest.width <= shrunk.width)
            // Per column the font is now smaller than it was in the large area.
            assertTrue(smallest.width / 160.0 < roomy.width / 100.0)
        } finally {
            SwingUtilities.invokeAndWait { terminal.dispose() }
        }
    }
}
