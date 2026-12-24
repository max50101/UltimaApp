package app.ultima.platform.desktop

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The screen copy is checked by its purpose: a second emulator that receives only the copy must
 * end up in the same state, which shows as the same copy when it is asked in turn.
 */
class ScreenMirrorTest {
    private val esc = "\u001b"

    private fun mirror(text: String, cols: Int = 40, rows: Int = 6) =
        ScreenMirror(cols, rows).apply { feed(text.toByteArray()) }

    private fun ScreenMirror.text(max: Int = 100_000) = String(render(max))

    private fun assertReproduces(source: ScreenMirror, cols: Int = 40, rows: Int = 6) {
        val copy = source.render(100_000)
        val viewer = ScreenMirror(cols, rows).apply { feed(copy) }
        assertContentEquals(copy, viewer.render(100_000))
    }

    @Test
    fun coloursWrappedLinesScrollbackAndCursorAreReproduced() {
        val lines = (1..20).joinToString("") { "line $it\r\n" }
        val source =
            mirror(
                lines +
                    "$esc[1;31mred bold$esc[0m plain $esc[48;5;22mon green$esc[0m\r\n" +
                    "x".repeat(95) + "\r\n" +
                    "$esc[38;2;10;20;30mtrue colour$esc[0m ünïcödé 日本\r\nprompt$ $esc[4D"
            )
        val text = source.text()
        // Scrollback first, then the screen; the 95 characters stay one wrapped line.
        assertTrue(text.indexOf("line 1\r\n") < text.indexOf("line 20"))
        assertContains(text, "x".repeat(95))
        assertContains(text, "$esc[0;1;38;5;1mred bold")
        assertContains(text, "$esc[0;38;2;10;20;30mtrue colour")
        assertContains(text, "ünïcödé 日本")
        assertTrue(text.endsWith("$esc[6;5H"), "cursor not restored: ${text.takeLast(20)}")
        assertReproduces(source)
    }

    @Test
    fun clearedWrapContinuationDoesNotPullTheReplyUpOneRow() {
        val prompt = "я".repeat(24)
        val source = mirror(prompt + "аб$esc[2;1H$esc[2K$esc[3;1HОтвет", 24, 5)
        assertContains(source.text(), "$prompt\r\n\r\nОтвет")
        assertReproduces(source, 24, 5)
    }

    @Test
    fun erasedMessageBackgroundIncludesEmptyRowsAndTheRightMargin() {
        val colour = "$esc[48;2;56;59;70m"
        val source = mirror(
            "$colour$esc[2K\r\n› запрос$esc[K\r\n$esc[2K$esc[0m\r\n  Ответ\r\n" +
                "старый текст\r$colour› новый$esc[K$esc[0m",
            24, 5
        )
        fun shaded(text: String) = "$esc[0;48;2;56;59;70m" + text.padEnd(24) + "$esc[0m"
        val rows = listOf(shaded(""), shaded("› запрос"), shaded(""), "  Ответ", shaded("› новый"))
        assertContains(source.text(), rows.joinToString("\r\n"))
        assertReproduces(source, 24, 5)

        val partial = mirror("$colour› запрос$esc[0m\r\n  Ответ")
        assertContains(partial.text(), "› запрос$esc[0m\r\n  Ответ")
        val cells = mirror("› запрос$colour$esc[3X$esc[0m\r\n  Ответ")
        assertContains(cells.text(), "› запрос$esc[0;48;2;56;59;70m   $esc[0m\r\n  Ответ")
    }

    @Test
    fun aSequenceOrCharacterSplitBetweenChunksGivesTheSameScreen() {
        val bytes = "ab$esc[1;32mgreen ü 日$esc[0m$esc[2;3Hmoved$esc]0;title${7.toChar()}end".toByteArray()
        val whole = ScreenMirror(40, 6).apply { feed(bytes) }
        val pieces = ScreenMirror(40, 6).apply { bytes.forEach { feed(byteArrayOf(it)) } }
        assertContentEquals(whole.render(100_000), pieces.render(100_000))
        assertContains(whole.text(), "moved")
        assertFalse("title" in whole.text())
    }

    @Test
    fun theAlternateScreenAHiddenCursorAndAResizeAreCarriedOver() {
        val source = mirror("shell line\r\n$esc[?1049h$esc[2J$esc[Hfull screen program$esc[?25l")
        val text = source.text()
        assertTrue(text.indexOf("shell line") < text.indexOf("$esc[?1049h"))
        assertTrue(text.indexOf("$esc[?1049h") < text.indexOf("full screen program"))
        assertTrue(text.endsWith("$esc[?25l"))
        assertReproduces(source)

        // Leaving the program afterwards, as live output would, returns to the shell screen.
        val viewer = ScreenMirror(40, 6).apply { feed(source.render(100_000)) }
        viewer.feed("$esc[?1049l$esc[?25h".toByteArray())
        assertFalse("full screen program" in viewer.text())

        source.resize(20, 4)
        assertReproduces(source, 20, 4)
    }

    @Test
    fun mouseTrackingIsRestoredOnlyWhileEnabled() {
        val modes = "$esc[?1003h$esc[?1006h"
        val source = mirror("$esc[?1049h$modes")
        assertContains(source.text(), modes)
        assertReproduces(source)
        source.feed("$esc[?1006l$esc[?1003l$esc[?1049l".toByteArray())
        assertFalse("$esc[?1003h" in source.text())
        assertFalse("$esc[?1006h" in source.text())
    }

    @Test
    fun theCopyNeverExceedsTheLimitAndKeepsTheScreenBeforeScrollback() {
        val source = mirror((1..900).joinToString("") { "$esc[3${it % 8}mhistory line number $it$esc[0m\r\n" } + "last")
        val all = source.render(1_000_000)
        val small = source.render(2000)
        assertTrue(small.size <= 2000)
        assertTrue(small.size < all.size)
        assertContains(String(small), "history line number 900")
        assertFalse("history line number 100\r" in String(small))
        assertTrue(String(small).contains("last"))
        assertEquals(true, source.render(40).size <= 40)
    }
}
