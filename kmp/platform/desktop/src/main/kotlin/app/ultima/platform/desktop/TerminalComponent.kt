package app.ultima.platform.desktop

import app.ultima.domain.TERMINAL_FONT_DEFAULT
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TERMINAL_FONT_MIN
import app.ultima.domain.TerminalIo
import com.jediterm.core.Color
import com.jediterm.terminal.emulator.ColorPalette
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TerminalDisplay
import com.jediterm.terminal.TerminalStarter
import com.jediterm.terminal.TextStyle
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
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseWheelEvent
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Tab actions the widget takes from the keyboard itself, so they never reach the shell. */
enum class TerminalCommand(val title: String, shortcuts: List<KeyStroke>) {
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
    FULLSCREEN("Toggle fullscreen", listOf(KeyStroke.getKeyStroke(KeyEvent.VK_F11, 0)));

    internal val keys = if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) {
        shortcuts + shortcuts.mapNotNull { key ->
            when (key.keyCode) {
                KeyEvent.VK_EQUALS, KeyEvent.VK_MINUS, KeyEvent.VK_0 ->
                    KeyStroke.getKeyStroke(key.keyCode, (key.modifiers and InputEvent.SHIFT_DOWN_MASK) or InputEvent.META_DOWN_MASK)
                KeyEvent.VK_F11 -> KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK or InputEvent.META_DOWN_MASK)
                else -> null
            }
        }
    } else shortcuts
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
     * At normal zoom the font shrinks to [TERMINAL_FONT_MIN] before scrolling. Larger text takes priority over fitting.
     */
    grid: Flow<Pair<Int, Int>>? = null,
    /** Font size in points chosen on this device; shared by local and watched terminals. */
    font: Flow<Int>? = null,
    /** Output can arrive before Swing layout or the first size event. Parse it at the known PTY size. */
    initialGrid: Pair<Int, Int> = 80 to 24,
    private val pictureRequest: (suspend (String) -> String)? = null,
) {
    private val pictures = PictureLayout()
    private val expanded = MutableStateFlow<TerminalPreview?>(null)
    val preview = expanded.asStateFlow()
    fun dismissPreview() { expanded.value = null }
    // Owned by Swing. A null result represents a failed load for that marker only.
    private val loaded = mutableMapOf<String, TerminalPreview?>()
    private val loading = mutableMapOf<String, Job>()
    private var displayed = emptyList<PictureRef>()
    private val frameTimeout = javax.swing.Timer(90) { presentPictures(force = true) }.apply { isRepeats = false }
    private val issued = MutableSharedFlow<TerminalCommand>(extraBufferCapacity = 8)

    /**
     * Ctrl+Shift+T, W, Right and Left for tabs, Ctrl+Plus, Ctrl+Minus and Ctrl+0 for the text
     * size, pressed while this widget has the keyboard.
     */
    val commands: Flow<TerminalCommand> = issued

    // Lives exactly as long as this widget; dispose() cancels it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connector = Connector(io, grid != null)
    private var target: TermSize? = null
    private val sendViewport = javax.swing.Timer(300) {
        target?.let { size ->
            if (component.isShowing && fixed != size) io.resize(size.columns, size.rows)
        }
    }.apply { isRepeats = false }
    private val settings = TerminalSettings()
    private val initial = TermSize(initialGrid.first, initialGrid.second)
    @Volatile private var fixed: TermSize? = initial.takeIf { grid != null }
    @Volatile private var base = BASE_FONT
    private val widget = Widget()
    private val scroller =
        grid?.let {
            JScrollPane(widget).apply {
                border = BorderFactory.createEmptyBorder()
                viewport.background = java.awt.Color(0x15, 0x1A, 0x24)
                addComponentListener(
                    object : ComponentAdapter() {
                        override fun componentResized(event: ComponentEvent) = fit(requestSize = true)
                    }
                )
            }
        }

    /** Repaint the same buffer, without recreating a widget or resending its PTY grid. */
    fun setDark(dark: Boolean) {
        if (settings.dark == dark) return
        settings.dark = dark
        scroller?.viewport?.background = if (dark) java.awt.Color(0x151A24) else java.awt.Color.WHITE
        widget.terminalPanel.repaint()
        component.repaint()
    }

    val component: JComponent
        get() = scroller ?: widget

    /** The widget with a panel that can be held to a given grid instead of its pixel size. */
    private inner class Widget : JediTermWidget(initial.columns, initial.rows, settings) {
        override fun createTerminal(
            display: TerminalDisplay,
            textBuffer: TerminalTextBuffer,
            styleState: StyleState,
        ) = DesktopJediTerminal(display, textBuffer, styleState)

        override fun createTerminalPanel(
            settingsProvider: SettingsProvider,
            styleState: StyleState,
            textBuffer: TerminalTextBuffer,
        ): TerminalPanel =
            object : TerminalPanel(settingsProvider, textBuffer, styleState), Refit {
                private var wheelRemainder = 0.0
                private val imageBounds = linkedMapOf<String, Rectangle>()
                private var pressed: TerminalPreview? = null

                override fun useAlternateScreenBuffer(enabled: Boolean) {
                    super.useAlternateScreenBuffer(enabled)
                    if (!enabled) pictures.clear()
                }

                override fun paintComponent(g: Graphics) {
                    super.paintComponent(g)
                    imageBounds.clear()
                    for (ref in displayed) paintPicture(g, ref)
                }

                private fun paintPicture(g: Graphics, ref: PictureRef) {
                    val area = Rectangle(insetX + (ref.x - 1) * myCharSize.width,
                        (ref.y - 1 - myClientScrollOrigin) * myCharSize.height,
                        ref.cols * myCharSize.width, ref.rows * myCharSize.height)
                    if (!area.intersects(visibleRect)) return
                    val image = loaded[ref.id]?.image
                    if (image != null) {
                        val scale = minOf(area.width.toDouble() / image.width, area.height.toDouble() / image.height)
                        val w = (image.width * scale).toInt().coerceAtLeast(1)
                        val h = (image.height * scale).toInt().coerceAtLeast(1)
                        val bounds = Rectangle(area.x + (area.width - w) / 2, area.y + (area.height - h) / 2, w, h)
                        imageBounds[ref.id] = bounds
                        g.drawImage(image, bounds.x, bounds.y, w, h, null)
                    } else if (area.width > 110) {
                        val copy = g.create(area.x, area.y, area.width, area.height)
                        try {
                            copy.color = java.awt.Color.LIGHT_GRAY
                            copy.drawString(if (ref.id in loaded) "Preview unavailable" else "Loading image…", 3, 18)
                        } finally { copy.dispose() }
                    }
                }

                override fun processMouseEvent(event: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(event) && !event.isShiftDown) {
                        val hit = displayed.lastOrNull { it in pictures.refs.value && imageBounds[it.id]?.contains(event.point) == true }
                            ?.let { loaded[it.id] }
                        if (event.id == MouseEvent.MOUSE_PRESSED) pressed = hit
                        if (pressed != null || (hit != null && event.id == MouseEvent.MOUSE_CLICKED)) {
                            if (event.id == MouseEvent.MOUSE_RELEASED) {
                                if (pressed === hit) expanded.value = hit
                                pressed = null
                            }
                            event.consume()
                            return
                        }
                    }
                    super.processMouseEvent(event)
                }

                override fun processMouseWheelEvent(event: MouseWheelEvent) {
                    // Trackpads can send fractional deltas with wheelRotation == 0.
                    // JediTerm uses that integer for both scrollback and mouse reporting.
                    if (event.wheelRotation != 0 || event.isShiftDown) {
                        wheelRemainder = 0.0
                        return super.processMouseWheelEvent(event)
                    }
                    val delta = event.preciseWheelRotation
                    if (delta == 0.0) return
                    if (wheelRemainder * delta < 0) wheelRemainder = 0.0
                    wheelRemainder += delta
                    val steps = wheelRemainder.toInt()
                    event.consume()
                    if (steps == 0) return
                    wheelRemainder -= steps
                    super.processMouseWheelEvent(MouseWheelEvent(
                        this, event.id, event.`when`, event.modifiersEx, event.x, event.y,
                        event.xOnScreen, event.yOnScreen, event.clickCount, event.isPopupTrigger,
                        event.scrollType, event.scrollAmount, steps,
                    ))
                }

                override fun addNotify() {
                    super.addNotify()
                    // SwingPanel may mount after the first PTY output, or remount at the same
                    // bounds after a menu closes. Neither guarantees a componentResized event.
                    SwingUtilities.invokeLater {
                        if (isShowing) {
                            if (fixed != null) fit(requestSize = true) else refit()
                            revalidate()
                            repaint()
                        }
                    }
                }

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

    /** Keep parsing at the confirmed source grid until the host accepts our viewport. */
    private fun fit(requestSize: Boolean = false) {
        val size = fixed ?: return
        val pane = scroller ?: return
        if (pane.width <= 0 || pane.height <= 0) return
        val panel = widget.terminalPanel as Refit
        val bar = pane.verticalScrollBar.preferredSize.width
        fun measure(font: Int): Dimension {
            settings.fontSize = font.toFloat()
            val cell = panel.refit()
            return Dimension(size.columns * cell.width + bar + 2 * EDGE, size.rows * cell.height + 2 * EDGE)
        }

        // Use the chosen font, never the temporary fit font, to calculate the requested grid.
        // The host checks which single writable viewer may resize the terminal. Other viewers keep the fit fallback.
        val preferred = base.toInt()
        settings.fontSize = base
        val cell = panel.refit()
        val cols = (pane.width - bar - 2 * EDGE) / cell.width.coerceAtLeast(1)
        val rows = (pane.height - 2 * EDGE) / cell.height.coerceAtLeast(1)
        target = if (cols >= 20 && rows >= 5) TermSize(cols, rows) else null
        if (requestSize) sendViewport.restart()
        if (target == size) {
            widget.preferredSize = measure(preferred)
            pane.viewport.revalidate()
            pane.viewport.repaint()
            return
        }

        // Passive mirrors fit the existing source grid without changing line wrapping.
        var low = TERMINAL_FONT_MIN
        var high = MAX_FIT_FONT
        while (low < high) {
            val mid = (low + high + 1) / 2
            val wanted = measure(mid)
            if (wanted.width <= pane.width && wanted.height <= pane.height) low = mid
            else high = mid - 1
        }
        val zoom = base.toInt() - TERMINAL_FONT_DEFAULT
        widget.preferredSize = measure((low + zoom).coerceIn(TERMINAL_FONT_MIN, TERMINAL_FONT_MAX))
        pane.viewport.revalidate()
        pane.viewport.repaint()
    }

    // A clipped image can be retransmitted as a new PNG on each wheel event. Keep the
    // last painted frame briefly while decoding, without making obsolete images clickable.
    private fun presentPictures(force: Boolean = false) {
        if (!scope.isActive) return
        val refs = pictures.refs.value
        if (!force && displayed.isNotEmpty() && refs.any { it.id !in loaded }) {
            if (!frameTimeout.isRunning) frameTimeout.start()
            return
        }
        frameTimeout.stop()
        displayed = refs
        loaded.keys.retainAll(refs.map { it.id }.toSet())
        widget.terminalPanel.repaint()
    }

    private fun syncPictures(fetch: suspend (String) -> String) {
        if (!scope.isActive) return
        val refs = pictures.refs.value
        val ids = refs.map { it.id }.toSet()
        loaded.keys.retainAll(ids + displayed.map { it.id })
        for (id in loading.keys - ids) loading.remove(id)?.cancel()
        for (ref in refs) {
            if (ref.id in loaded || ref.id in loading) continue
            loading[ref.id] = scope.launch {
                val value = try {
                    val (bytes, image) = TerminalPictures.load(ref, fetch)
                    TerminalPreview(ref.id, bytes, image, fetch)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                val job = coroutineContext[Job]
                SwingUtilities.invokeLater {
                    if (loading[ref.id] === job) {
                        loading.remove(ref.id)
                        // Scrolling can move an unchanged PNG while its read is in flight.
                        val current = pictures.refs.value.find { it.id == ref.id }
                        if (current != null && value == null && current != ref) {
                            // A block requested between hide and place may have been refused.
                            syncPictures(fetch)
                        } else {
                            if (current != null) loaded[ref.id] = value
                            presentPictures()
                        }
                    }
                }
            }
        }
        presentPictures()
    }

    init {
        if (pictureRequest != null) {
            val terminal = widget.terminal
            terminal.addCustomCommandListener { args ->
                if (args.firstOrNull() == PictureRef.TAG) {
                    val pos = terminal.cursorPosition
                    pictures.command(args, pos.x, pos.y)
                }
            }
            scope.launch {
                pictures.refs.collect {
                    // Coalesce adjacent hide/place packets once per frame. Continuous
                    // scrolling must not restart a per-image delay and starve every load.
                    delay(16)
                    SwingUtilities.invokeLater { syncPictures(pictureRequest) }
                }
            }
        }
        scope.launch { io.output.collect(connector::feed) }
        if (font != null)
            scope.launch {
                font.collect { size ->
                    SwingUtilities.invokeLater {
                        base = size.toFloat()
                        if (fixed != null) fit(requestSize = true)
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
                        // A reconnect may replace the source grid without a Swing resize event.
                        fit(requestSize = true)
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

    /** Use JediTerm's selection and bracketed paste handling, including the OS clipboard. */
    fun clipboard(paste: Boolean) {
        val name = if (paste) settings.pasteActionPresentation.name else settings.copyActionPresentation.name
        val action = widget.terminalPanel.actions.firstOrNull { it.name == name } ?: return
        if (action.isEnabled(null)) action.actionPerformed(null)
        focus()
    }

    /** Gives the keyboard to the terminal; call once it is on screen. */
    fun focus() {
        SwingUtilities.invokeLater { widget.terminalPanel.requestFocusInWindow() }
    }

    fun dispose() {
        expanded.value = null
        sendViewport.stop()
        frameTimeout.stop()
        scope.cancel()
        connector.end()
        widget.close()
    }

    private class Connector(private val io: TerminalIo, private val mirror: Boolean) : TtyConnector {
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

        override fun resize(termSize: TermSize) {
            // Acknowledgements from the host must not feed back as new resize requests.
            if (!mirror) io.resize(termSize.columns, termSize.rows)
        }

        override fun waitFor(): Int {
            finished.await()
            return 0
        }

        override fun ready() = reader.ready()

        override fun getName() = "Ultima terminal"

        override fun close() = end()
    }

    private class TerminalSettings : DefaultSettingsProvider() {
        @Volatile var dark = true
        // Styles already in scrollback keep references to these colors. Use distinct types
        // because JediTerm equality otherwise treats all supplier-backed colors as identical.
        private val paper = object : TerminalColor({ Color(if (dark) 0x151A24 else 0xFFFFFF) }) {}
        private val ink = object : TerminalColor({ Color(if (dark) 0xF4F6FC else 0x20212A) }) {}

        @Volatile var fontSize = BASE_FONT

        override fun getTerminalFontSize() = fontSize

        override fun getTerminalColorPalette(): ColorPalette = if (dark) DarkPalette else LightPalette

        // JediTerm applies the composite style on RIS (including each remote snapshot).
        override fun getDefaultStyle() = TextStyle(defaultForeground, defaultBackground)

        override fun getDefaultBackground(): TerminalColor = paper

        override fun getDefaultForeground(): TerminalColor = ink
    }

    /** Theme-specific ANSI colors for status lines and diffs. RGB and 256-colour
     * escapes outside the basic sixteen are resolved directly by JediTerm. */
    private class AnsiPalette(vararg values: Int) : ColorPalette() {
        private val colors = values.map { Color(it) }
        override fun getForegroundByColorIndex(colorIndex: Int) = colors[colorIndex]
        override fun getBackgroundByColorIndex(colorIndex: Int) = colors[colorIndex]
    }

    private companion object {
        val LightPalette = AnsiPalette(
            0x14151D, 0xAD2133, 0x176636, 0x80550A, 0x164FAD, 0x7735A4, 0x086970, 0xCED2DA,
            0x616C80, 0xC63445, 0x187842, 0x905E00, 0x1561D2, 0x903CAD, 0x057880, 0xFFFFFF,
        )
        val DarkPalette = AnsiPalette(
            0x14151D, 0xFF828D, 0x80D5A1, 0xEAC779, 0x86B8FF, 0xD5A4FA, 0x77D4DA, 0xDFE2ED,
            0xA1A7BB, 0xFFA8AE, 0xA3E9B8, 0xFFE19C, 0xAECFFF, 0xE6C3FF, 0xA0EBEE, 0xFFFFFF,
        )
        val END = ByteArray(0)
        const val BASE_FONT = TERMINAL_FONT_DEFAULT * 1f
        const val MAX_FIT_FONT = 22
        const val EDGE = 6
    }
}
