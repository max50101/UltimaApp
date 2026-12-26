package app.ultima.platform.desktop

import app.ultima.domain.TerminalIo
import com.jediterm.terminal.ui.JediTermWidget
import java.awt.GraphicsEnvironment
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseWheelEvent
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
    fun remoteResetKeepsThePromptAndLiveMessageBackgrounds() = runBlocking {
        Assume.assumeFalse("Needs a display", GraphicsEnvironment.isHeadless())
        val io = object : TerminalIo {
            override val output = kotlinx.coroutines.flow.flowOf(
                "\u001bc".toByteArray() + ScreenMirror(80, 24).apply {
                    // zsh marks a partial line in reverse video before redrawing its first prompt.
                    feed(("\u001b[1m\u001b[7m%\u001b[27m\u001b[0m" + " ".repeat(79) +
                        "\r \r\u001b[KMacBook % ").toByteArray())
                }.render(100_000),
                "\r\n\u001b[48;2;56;59;70m› запрос\u001b[K\u001b[0m\r\nОтвет".toByteArray()
            )
            override fun screenThenOutput(maxBytes: Int) = output
            override fun input(bytes: ByteArray) = Unit
            override fun resize(cols: Int, rows: Int) = Unit
        }
        lateinit var terminal: TerminalComponent
        SwingUtilities.invokeAndWait { terminal = TerminalComponent(io, emptyFlow()) }
        try {
            val widget = (terminal.component as javax.swing.JScrollPane).viewport.view as JediTermWidget
            val buffer = widget.terminalTextBuffer
            withTimeout(5000) {
                while (true) {
                    buffer.lock()
                    try {
                        val line = buffer.getLine(0)
                        if (line.text.startsWith("MacBook %") && buffer.getLine(2).text.startsWith("Ответ")) {
                            val style = checkNotNull(line.getStyleAt(0))
                            assertEquals(com.jediterm.core.Color(0x151A24), style.background?.toColor())
                            assertEquals(com.jediterm.core.Color(0xF4F6FC), style.foreground?.toColor())
                            val edge = buffer.getLine(1).getStyleAt(buffer.width - 1)
                            assertEquals(com.jediterm.terminal.TerminalColor.rgb(56, 59, 70), edge?.background)
                            break
                        }
                    } finally { buffer.unlock() }
                    delay(20)
                }
            }
            SwingUtilities.invokeAndWait {
                terminal.setDark(false)
                val style = checkNotNull(buffer.getLine(0).getStyleAt(0))
                assertEquals(com.jediterm.core.Color(0xFFFFFF), style.background?.toColor())
                assertEquals(com.jediterm.core.Color(0x20212A), style.foreground?.toColor())
                assertEquals(com.jediterm.core.Color(0x383B46), buffer.getLine(1).getStyleAt(0)?.background?.toColor())
                terminal.setDark(true)
                assertEquals(com.jediterm.core.Color(0x151A24), style.background?.toColor())
                assertTrue(buffer.getLine(0).text.startsWith("MacBook %"))
            }
        } finally {
            SwingUtilities.invokeAndWait { terminal.dispose() }
        }
    }

    @Test
    fun wheelAndTrackpadScrollAFullScreenAppAfterRemoteAttach() = runBlocking {
        Assume.assumeFalse("Needs a display", GraphicsEnvironment.isHeadless())
        val sent = CopyOnWriteArrayList<String>()
        val snapshot = ScreenMirror(80, 24).apply {
            feed("\u001b[?1049h\u001b[?1000h\u001b[?1002h\u001b[?1003h\u001b[?1006hReady".toByteArray())
        }.render(100_000)
        val io = object : TerminalIo {
            override val output = kotlinx.coroutines.flow.flowOf("\u001bc".toByteArray() + snapshot)
            override fun screenThenOutput(maxBytes: Int) = output
            override fun input(bytes: ByteArray) { sent += bytes.decodeToString() }
            override fun resize(cols: Int, rows: Int) = Unit
        }
        lateinit var terminal: TerminalComponent
        SwingUtilities.invokeAndWait { terminal = TerminalComponent(io, emptyFlow()) }
        try {
            val widget = (terminal.component as javax.swing.JScrollPane).viewport.view as JediTermWidget
            val buffer = widget.terminalTextBuffer
            fun ready(): Boolean {
                buffer.lock()
                return try { buffer.getLine(0).text.startsWith("Ready") } finally { buffer.unlock() }
            }
            withTimeout(5000) { while (!ready()) delay(20) }
            val panel = widget.terminalPanel
            fun wheel(rotation: Double) = SwingUtilities.invokeAndWait {
                panel.dispatchEvent(MouseWheelEvent(panel, MouseWheelEvent.MOUSE_WHEEL, System.currentTimeMillis(),
                    0, 12, 12, 12, 12, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, rotation.toInt(), rotation))
            }
            wheel(-1.0)
            withTimeout(3000) { while (sent.isEmpty()) delay(20) }
            assertTrue(sent.first().startsWith("\u001b[<64;"), "Expected SGR wheel up")
            repeat(4) { wheel(0.25) }
            withTimeout(3000) { while (sent.size < 2) delay(20) }
            assertTrue(sent[1].startsWith("\u001b[<65;"), "Expected SGR wheel down")
            assertEquals(2, sent.size)
        } finally {
            SwingUtilities.invokeAndWait { terminal.dispose() }
        }
    }

    @Test
    fun fullScreenOutputUsesSourceDimensionsBeforeTheFirstResizeEvent() = runBlocking {
        Assume.assumeFalse("Needs a display", GraphicsEnvironment.isHeadless())
        val io = object : TerminalIo {
            override val output = kotlinx.coroutines.flow.flowOf(
                "\u001b[?1049h\u001b[2J\u001b[1;110Htop\u001b[35;1Hprompt".toByteArray()
            )
            override fun screenThenOutput(maxBytes: Int) = output
            override fun input(bytes: ByteArray) = Unit
            override fun resize(cols: Int, rows: Int) = Unit
        }
        lateinit var terminal: TerminalComponent
        SwingUtilities.invokeAndWait { terminal = TerminalComponent(io, emptyFlow(), initialGrid = 120 to 40) }
        try {
            val widget = (terminal.component as javax.swing.JScrollPane).viewport.view as JediTermWidget
            val buffer = widget.terminalTextBuffer
            // The parser switches buffers on a worker thread. Read both rows under its lock.
            fun ready(): Boolean {
                buffer.lock()
                try {
                    if (buffer.height < 35 || !buffer.getLine(34).text.startsWith("prompt")) return false
                    assertEquals(120, buffer.width)
                    assertEquals(40, buffer.height)
                    assertEquals(109, buffer.getLine(0).text.indexOf("top"))
                    return true
                } finally {
                    buffer.unlock()
                }
            }
            withTimeout(5000) { while (!ready()) delay(20) }
        } finally {
            SwingUtilities.invokeAndWait { terminal.dispose() }
        }
    }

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
            press(KeyEvent.VK_F11, 0)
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
    fun remoteWindowRequestsItsUsableAreaAndWaitsForAcknowledgement() = runBlocking {
        Assume.assumeFalse("Needs a display", GraphicsEnvironment.isHeadless())
        val grid = MutableStateFlow(80 to 24)
        val font = MutableStateFlow(14)
        val requests = CopyOnWriteArrayList<Pair<Int, Int>>()
        val io = object : TerminalIo {
            override val output = emptyFlow<ByteArray>()
            override fun screenThenOutput(maxBytes: Int) = output
            override fun input(bytes: ByteArray) = Unit
            override fun resize(cols: Int, rows: Int) { requests += cols to rows }
        }
        lateinit var terminal: TerminalComponent
        lateinit var window: javax.swing.JFrame
        SwingUtilities.invokeAndWait {
            terminal = TerminalComponent(io, grid, font)
            window = javax.swing.JFrame()
            window.isUndecorated = true
            window.isAutoRequestFocus = false
            window.add(terminal.component)
            window.setBounds(-4000, -4000, 1200, 700)
            window.isVisible = true
        }
        try {
            val widget = (terminal.component as javax.swing.JScrollPane).viewport.view as JediTermWidget
            withTimeout(5000) { while (requests.isEmpty()) delay(30) }
            val large = requests.last()
            assertTrue(large.first > 80 && large.second > 24, "received $large")
            assertEquals(80, widget.terminalTextBuffer.width)
            grid.value = large
            withTimeout(5000) { while (widget.terminalTextBuffer.width != large.first) delay(30) }
            val before = requests.size
            delay(450)
            assertEquals(before, requests.size)
            // Reconnection restores an old grid but does not change window bounds.
            grid.value = 80 to 24
            withTimeout(5000) { while (requests.size == before) delay(30) }
            assertEquals(large, requests.last())
            grid.value = large
            font.value = 20
            withTimeout(5000) { while (requests.last() == large) delay(30) }
            assertTrue(requests.last().first < large.first)
        } finally {
            SwingUtilities.invokeAndWait { window.dispose(); terminal.dispose() }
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
        val font = MutableStateFlow(14)
        lateinit var terminal: TerminalComponent
        SwingUtilities.invokeAndWait { terminal = TerminalComponent(io, grid, font) }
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

            // A side pane takes space and releases it again, without a remote PTY resize.
            size(750, 1000)
            withTimeout(5000) { while (wanted().width >= roomy.width) delay(20) }
            size(1800, 1000)
            withTimeout(5000) { while (wanted() != roomy) delay(20) }
            shows(100, 30)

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

            // Zoom must still enlarge a remote session when the grid already overflows the pane.
            font.value = 18
            withTimeout(5000) { while (wanted().width <= smallest.width) delay(20) }
            shows(160, 50)
            font.value = 14
            withTimeout(5000) { while (wanted() != smallest) delay(20) }
        } finally {
            SwingUtilities.invokeAndWait { terminal.dispose() }
        }
    }
}
