package app.ultima.platform.desktop

import app.ultima.domain.TerminalIo
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TerminalStarter
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.settings.SettingsProvider
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.TerminalAction
import com.jediterm.terminal.ui.TerminalActionPresentation
import com.jediterm.terminal.ui.TerminalActionProvider
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/** Tab actions the widget takes from the keyboard itself, so they never reach the shell. */
enum class TerminalCommand(val title: String, internal val keys: List<KeyStroke>) {
    NEW("New terminal", listOf(stroke(KeyEvent.VK_T, true))),
    CLOSE("Close terminal", listOf(stroke(KeyEvent.VK_W, true))),
    NEXT("Next terminal", listOf(stroke(KeyEvent.VK_RIGHT, true))),
    PREVIOUS("Previous terminal", listOf(stroke(KeyEvent.VK_LEFT, true))),

    // The same keys other desktop terminals use for the text size.
    ZOOM_IN(
        "Larger text",
        listOf(stroke(KeyEvent.VK_EQUALS, false), stroke(KeyEvent.VK_EQUALS, true), stroke(KeyEvent.VK_ADD, false)),
    ),
    ZOOM_OUT("Smaller text", listOf(stroke(KeyEvent.VK_MINUS, false), stroke(KeyEvent.VK_SUBTRACT, false))),
    ZOOM_RESET("Normal text size", listOf(stroke(KeyEvent.VK_0, false))),
}

private fun stroke(key: Int, shift: Boolean): KeyStroke =
    KeyStroke.getKeyStroke(
        key,
        InputEvent.CTRL_DOWN_MASK or (if (shift) InputEvent.SHIFT_DOWN_MASK else 0),
    )

/**
 * A Swing terminal widget showing one [TerminalIo]. The caller owns it: keep one instance for as
 * long as the session exists, so scrollback and screen state survive leaving the screen, and call
 * [dispose] when the session is gone. Disposing detaches the widget only; the shell session keeps
 * running in its host.
 */
class TerminalComponent(
    io: TerminalIo,
    /**
     * For a terminal watched from another device: the columns and rows of its source. The widget
     * then shows exactly that grid, so lines wrap and full-screen programs look as they do there.
     * The font shrinks to fit the available area down to [MIN_FONT]; below that the area scrolls.
     */
    grid: Flow<Pair<Int, Int>>? = null,
    /** Font size in points chosen on this device; for a watched terminal the largest size used. */
    font: Flow<Int>? = null,
) {
    private val issued = MutableSharedFlow<TerminalCommand>(extraBufferCapacity = 8)

    /**
     * Ctrl+Shift+T, W, Right and Left for tabs, Ctrl+Plus, Ctrl+Minus and Ctrl+0 for the text
     * size, pressed while this widget has the keyboard.
     */
    val commands: Flow<TerminalCommand> = issued

    // Lives exactly as long as this widget; dispose() cancels it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connector = Connector(io)
    private val settings = DarkSettings()
    @Volatile private var fixed: TermSize? = null
    @Volatile private var base = BASE_FONT
    private val widget = Widget()
    private val scroller =
        grid?.let {
            JScrollPane(widget).apply {
                border = BorderFactory.createEmptyBorder()
                viewport.background = java.awt.Color(0x24, 0x25, 0x32)
                addComponentListener(
                    object : ComponentAdapter() {
                        override fun componentResized(event: ComponentEvent) = fit()
                    }
                )
            }
        }

    val component: JComponent
        get() = scroller ?: widget

    /** The widget with a panel that can be held to a given grid instead of its pixel size. */
    private inner class Widget : JediTermWidget(80, 24, settings) {
        override fun createTerminalPanel(
            settingsProvider: SettingsProvider,
            styleState: StyleState,
            textBuffer: TerminalTextBuffer,
        ): TerminalPanel =
            object : TerminalPanel(settingsProvider, textBuffer, styleState), Refit {
                override fun getTerminalSizeFromComponent(): TermSize? =
                    fixed ?: super.getTerminalSizeFromComponent()

                override fun setTerminalStarter(starter: TerminalStarter?) {
                    super.setTerminalStarter(starter)
                    // Only now can the terminal be resized to the grid.
                    SwingUtilities.invokeLater { fit() }
                }

                override fun refit(): Dimension {
                    reinitFontAndResize()
                    return Dimension(myCharSize)
                }
            }
    }

    private interface Refit {
        /** Applies the current font size and grid; returns the size of one character cell. */
        fun refit(): Dimension
    }

    /** Largest font, down to [MIN_FONT], at which the fixed grid fits the visible area. */
    private fun fit() {
        val size = fixed ?: return
        val pane = scroller ?: return
        val panel = widget.terminalPanel as Refit
        val bar = pane.verticalScrollBar.preferredSize.width
        var font = base
        while (true) {
            settings.fontSize = font
            val cell = panel.refit()
            val wanted =
                Dimension(size.columns * cell.width + bar + 2 * EDGE, size.rows * cell.height + 2 * EDGE)
            if (font <= MIN_FONT || (wanted.width <= pane.width && wanted.height <= pane.height)) {
                widget.preferredSize = wanted
                break
            }
            font -= 1f
        }
        pane.viewport.revalidate()
    }

    init {
        scope.launch { io.output.collect(connector::feed) }
        if (font != null)
            scope.launch {
                font.collect { size ->
                    SwingUtilities.invokeLater {
                        base = size.toFloat()
                        if (fixed != null) fit()
                        else {
                            settings.fontSize = base
                            (widget.terminalPanel as Refit).refit()
                        }
                    }
                }
            }
        if (grid != null)
            scope.launch {
                grid.collect { (cols, rows) ->
                    SwingUtilities.invokeLater {
                        fixed = TermSize(cols, rows)
                        fit()
                    }
                }
            }
        widget.ttyConnector = connector
        widget.nextProvider =
            object : TerminalActionProvider {
                private val actions =
                    TerminalCommand.entries.map { command ->
                        TerminalAction(TerminalActionPresentation(command.title, command.keys)) {
                            issued.tryEmit(command)
                            true
                        }
                    }

                override fun getActions() = actions

                override fun getNextProvider(): TerminalActionProvider? = null

                override fun setNextProvider(provider: TerminalActionProvider?) = Unit
            }
        widget.start()
    }

    /** Gives the keyboard to the terminal; call once it is on screen. */
    fun focus() {
        SwingUtilities.invokeLater { widget.terminalPanel.requestFocusInWindow() }
    }

    fun dispose() {
        scope.cancel()
        connector.end()
        widget.close()
    }

    private class Connector(private val io: TerminalIo) : TtyConnector {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        private val finished = CountDownLatch(1)
        private val reader =
            InputStreamReader(
                object : InputStream() {
                    private var current = ByteArray(0)
                    private var position = 0

                    private fun fill(): Boolean {
                        while (position >= current.size) {
                            val next = chunks.take()
                            if (next === END) {
                                chunks.put(END)
                                return false
                            }
                            current = next
                            position = 0
                        }
                        return true
                    }

                    override fun read(): Int =
                        if (fill()) current[position++].toInt() and 0xff else -1

                    override fun read(target: ByteArray, offset: Int, length: Int): Int {
                        if (length == 0) return 0
                        if (!fill()) return -1
                        val count = minOf(length, current.size - position)
                        current.copyInto(target, offset, position, position + count)
                        position += count
                        return count
                    }

                    override fun available(): Int =
                        (current.size - position) + if (chunks.peek().let { it != null && it !== END }) 1 else 0
                },
                Charsets.UTF_8,
            )

        fun feed(bytes: ByteArray) {
            if (finished.count > 0) chunks.put(bytes)
        }

        fun end() {
            if (finished.count == 0L) return
            finished.countDown()
            chunks.put(END)
        }

        override fun read(buffer: CharArray, offset: Int, length: Int): Int =
            reader.read(buffer, offset, length)

        override fun write(bytes: ByteArray) = io.input(bytes)

        override fun write(string: String) = io.input(string.toByteArray(Charsets.UTF_8))

        override fun isConnected() = finished.count > 0

        override fun resize(termSize: TermSize) = io.resize(termSize.columns, termSize.rows)

        override fun waitFor(): Int {
            finished.await()
            return 0
        }

        override fun ready() = reader.ready()

        override fun getName() = "Ultima terminal"

        override fun close() = end()
    }

    /** Dark surface from the approved design (prototype token `--nav`), light text. */
    private class DarkSettings : DefaultSettingsProvider() {
        @Volatile var fontSize = BASE_FONT

        override fun getTerminalFontSize() = fontSize

        override fun getDefaultBackground() = TerminalColor.rgb(0x24, 0x25, 0x32)

        override fun getDefaultForeground() = TerminalColor.rgb(0xE6, 0xE8, 0xF0)
    }

    private companion object {
        val END = ByteArray(0)
        const val BASE_FONT = 14f
        const val MIN_FONT = 8f
        const val EDGE = 6
    }
}
