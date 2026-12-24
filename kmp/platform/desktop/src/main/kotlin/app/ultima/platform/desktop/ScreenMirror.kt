package app.ultima.platform.desktop

import com.jediterm.core.util.TermSize
import com.jediterm.terminal.CursorShape
import com.jediterm.terminal.RequestOrigin
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TerminalDataStream
import com.jediterm.terminal.TerminalDisplay
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.emulator.JediEmulator
import com.jediterm.terminal.emulator.mouse.MouseFormat
import com.jediterm.terminal.emulator.mouse.MouseMode
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalSelection
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.util.CharUtils
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Keep live widgets and late viewers consistent when a TUI paints a row with EL. */
internal class DesktopJediTerminal(
    display: TerminalDisplay,
    private val buffer: TerminalTextBuffer,
    private val styles: StyleState,
) : JediTerminal(display, buffer, styles) {
    override fun eraseInLine(mode: Int) {
        if (styles.current.background == null || (mode != 0 && mode != 2)) {
            return super.eraseInLine(mode)
        }
        // JediTerm ends EL at the last written cell. Extend it to the margin here,
        // while we can still distinguish EL from an erase of a fixed number of cells.
        buffer.lock()
        try {
            super.eraseInLine(mode)
            val row = cursorPosition.y - 1
            val start = buffer.getLine(row).length()
            if (start < buffer.width) buffer.eraseCharacters(start, buffer.width, row)
        } finally {
            buffer.unlock()
        }
    }
}

/**
 * A terminal emulator without a window. It follows the raw output of one session so that the
 * current screen can be written out as a short, clean byte sequence: a device that starts watching
 * gets what is on screen now, instead of raw history that may begin inside an escape sequence.
 *
 * Carried over: text, colours and attributes, recent scrollback, the alternate screen, the cursor
 * position and visibility, and mouse tracking. Not carried over: scroll margins and character-set shifts,
 * which a full-screen program sets again when it next redraws.
 *
 * Not thread-safe; the owner calls it under its own lock.
 */
internal class ScreenMirror(cols: Int, rows: Int) {
    private val styles = StyleState()
    private val buffer = TerminalTextBuffer(cols, rows, styles, HISTORY_LINES)
    private val pictures = PictureLayout()
    private val display = Display(pictures::clear)
    private val terminal = DesktopJediTerminal(display, buffer, styles)
    init {
        terminal.addCustomCommandListener { args ->
            if (args.firstOrNull() == PictureRef.TAG) {
                val pos = terminal.cursorPosition
                pictures.command(args, pos.x, pos.y)
            }
        }
    }
    private val pending = Pending()
    private val emulator = JediEmulator(pending, terminal)
    private val decoder =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var undecoded = ByteArray(0)

    fun feed(bytes: ByteArray) {
        // A character split between two chunks is finished by the next one.
        val input = ByteBuffer.wrap(undecoded + bytes)
        val chars = CharBuffer.allocate(input.remaining() + 1)
        decoder.reset()
        decoder.decode(input, chars, false)
        undecoded = ByteArray(input.remaining()).also { input.get(it) }
        chars.flip()
        pending.append(chars)
        while (!pending.isEmpty) {
            pending.mark()
            try {
                emulator.next()
            } catch (_: Exception) {
                // An unsupported sequence must not stop the mirror; it is skipped.
            }
            if (pending.starved) {
                // The chunk ended inside a sequence: read it again when the rest has arrived.
                pending.rewind()
                emulator.resetEof()
                break
            }
        }
        pending.compact()
    }

    fun resize(cols: Int, rows: Int) {
        if (cols == buffer.width && rows == buffer.height) return
        try {
            terminal.resize(TermSize(cols, rows), RequestOrigin.User)
        } catch (_: Exception) {
            // Keeps the previous size; the next snapshot is then drawn for that size.
        }
    }

    /** The screen and as much recent scrollback as fits into [maxBytes], for a freshly reset terminal. */
    fun render(maxBytes: Int): ByteArray {
        buffer.lock()
        try {
            val history = minOf(buffer.historyLinesCount, SNAPSHOT_HISTORY_LINES)
            val alternate = buffer.isUsingAlternateBuffer
            val rows = buffer.height
            val tail = ByteArrayOutputStream()
            if (alternate) tail.write("\u001b[?1049h\u001b[H".toByteArray())
            tail.write(display.mouseTracking().toByteArray())
            for (row in 0 until rows) tail.write(line(row, true))
            pictures.refs.value.forEach {
                tail.write(("\u001b[${it.y};${it.x}H" + it.marker()).toByteArray())
            }
            val cursor = terminal.cursorPosition
            tail.write((sgr(styles.current) + "\u001b[${cursor.y};${cursor.x}H").toByteArray())
            if (!display.cursorShown) tail.write("\u001b[?25l".toByteArray())

            var scrollback = (-history until 0).map { line(it, true) }
            var size = tail.size() + scrollback.sumOf { it.size }
            while (size > maxBytes && scrollback.isNotEmpty()) {
                size -= scrollback.first().size
                scrollback = scrollback.drop(1)
            }
            if (size > maxBytes) {
                // Even the screen alone is too large with colours: send its plain text.
                val plain = ByteArrayOutputStream()
                for (row in 0 until rows) plain.write(line(row, false))
                return plain.toByteArray().let { it.copyOf(minOf(it.size, maxBytes)) }
            }
            val out = ByteArrayOutputStream(size)
            scrollback.forEach(out::write)
            out.write(tail.toByteArray())
            return out.toByteArray()
        } finally {
            buffer.unlock()
        }
    }

    private fun line(row: Int, styled: Boolean): ByteArray {
        val line = buffer.getLine(row)
        val text = StringBuilder()
        var width = 0
        // A cleared cell with a background is visible even at the end of the row.
        val entries = line.entries.dropLastWhile { it.isNul && (!styled || it.style.background == null) }
        var current = TextStyle.EMPTY
        for (entry in entries) {
            if (styled && entry.style != current) {
                current = entry.style
                text.append(sgr(current))
            }
            for (char in entry.text.toString()) {
                if (char == CharUtils.DWC) continue
                text.append(if (char == CharUtils.NUL_CHAR || char == CharUtils.EMPTY_CHAR) ' ' else char)
            }
            width += entry.length
        }
        if (styled && current != TextStyle.EMPTY) text.append("\u001b[0m")
        if (line.isWrapped) repeat((buffer.width - width).coerceAtLeast(0)) { text.append(' ') }
        // Autowrap is deferred until the next printable character. An erased continuation
        // has none, so its CR would otherwise cancel the wrap and shift later replies up.
        if (row < buffer.height - 1 && (!line.isWrapped || buffer.getLine(row + 1).text.isEmpty())) {
            text.append("\r\n")
        }
        return text.toString().toByteArray()
    }

    private fun sgr(style: TextStyle): String {
        val codes = StringBuilder("\u001b[0")
        fun option(option: TextStyle.Option, code: Int) {
            if (style.hasOption(option)) codes.append(';').append(code)
        }
        option(TextStyle.Option.BOLD, 1)
        option(TextStyle.Option.DIM, 2)
        option(TextStyle.Option.ITALIC, 3)
        option(TextStyle.Option.UNDERLINED, 4)
        option(TextStyle.Option.SLOW_BLINK, 5)
        option(TextStyle.Option.INVERSE, 7)
        option(TextStyle.Option.HIDDEN, 8)
        fun colour(colour: TerminalColor?, base: Int) {
            if (colour == null) return
            if (colour.isIndexed) codes.append(";${base + 8};5;${colour.colorIndex}")
            else colour.toColor().let { codes.append(";${base + 8};2;${it.red};${it.green};${it.blue}") }
        }
        colour(style.foreground, 30)
        colour(style.background, 40)
        return codes.append('m').toString()
    }

    /** Characters waiting for the emulator, with a way back when a sequence is not complete yet. */
    private class Pending : TerminalDataStream {
        private val chars = StringBuilder()
        private var position = 0
        private var marked = 0
        var starved = false
            private set

        fun append(more: CharSequence) {
            chars.append(more)
        }

        fun mark() {
            marked = position
            starved = false
        }

        fun rewind() {
            // A sequence that never ends must not grow without limit; it is given up instead.
            position = if (chars.length - marked > MAX_PENDING) chars.length else marked
        }

        fun compact() {
            chars.delete(0, position)
            position = 0
            marked = 0
        }

        override fun getChar(): Char {
            if (position >= chars.length) {
                starved = true
                throw TerminalDataStream.EOF()
            }
            return chars[position++]
        }

        override fun pushChar(char: Char) {
            if (position > 0) chars.setCharAt(--position, char) else chars.insert(0, char)
        }

        override fun readNonControlCharacters(maxChars: Int): String {
            // Copy at most one run, not the entire remaining PTY chunk for each style change.
            val count = minOf(maxChars.coerceAtLeast(0), chars.length - position)
            val run = CharArray(count).also { chars.getChars(position, position + count, it, 0) }
            val text = CharUtils.getNonControlCharacters(count, run, 0, count)
            position += text.length
            return text
        }

        override fun pushBackBuffer(bytes: CharArray, length: Int) {
            chars.insert(position, bytes, 0, length)
        }

        override fun isEmpty() = position >= chars.length
    }

    private class Display(private val clearPicture: () -> Unit) : TerminalDisplay {
        var cursorShown = true
            private set
        private var title = ""

        override fun setCursor(x: Int, y: Int) = Unit

        override fun setCursorShape(shape: CursorShape?) = Unit

        override fun beep() = Unit

        override fun scrollArea(top: Int, size: Int, dy: Int) = Unit

        override fun setCursorVisible(visible: Boolean) {
            cursorShown = visible
        }

        override fun useAlternateScreenBuffer(enabled: Boolean) {
            if (!enabled) clearPicture()
        }

        override fun getWindowTitle() = title

        override fun setWindowTitle(name: String) {
            title = name
        }

        override fun getSelection(): TerminalSelection? = null

        private var mouseMode = MouseMode.MOUSE_REPORTING_NONE
        private var mouseFormat = MouseFormat.MOUSE_FORMAT_XTERM

        override fun terminalMouseModeSet(mode: MouseMode) { mouseMode = mode }

        override fun setMouseFormat(format: MouseFormat) { mouseFormat = format }

        // A late viewer missed the application's startup sequences. Restore them after
        // the viewer reset so wheel events reach the application in the expected format.
        fun mouseTracking(): String {
            val mode = when (mouseMode) {
                MouseMode.MOUSE_REPORTING_NORMAL -> "\u001b[?1000h"
                MouseMode.MOUSE_REPORTING_HILITE -> "\u001b[?1001h"
                MouseMode.MOUSE_REPORTING_BUTTON_MOTION -> "\u001b[?1002h"
                MouseMode.MOUSE_REPORTING_ALL_MOTION -> "\u001b[?1003h"
                MouseMode.MOUSE_REPORTING_FOCUS -> "\u001b[?1004h"
                MouseMode.MOUSE_REPORTING_NONE -> ""
            }
            return mode + when (mouseFormat) {
                MouseFormat.MOUSE_FORMAT_XTERM_EXT -> "\u001b[?1005h"
                MouseFormat.MOUSE_FORMAT_SGR -> "\u001b[?1006h"
                MouseFormat.MOUSE_FORMAT_URXVT -> "\u001b[?1015h"
                MouseFormat.MOUSE_FORMAT_XTERM -> ""
            }
        }

        override fun ambiguousCharsAreDoubleWidth() = false
    }

    private companion object {
        const val HISTORY_LINES = 2000
        const val SNAPSHOT_HISTORY_LINES = 1000
        const val MAX_PENDING = 64 * 1024
    }
}
