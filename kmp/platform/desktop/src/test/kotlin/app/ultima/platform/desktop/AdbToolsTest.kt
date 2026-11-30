package app.ultima.platform.desktop

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*

/**
 * The text a viewer types ends in a shell on the emulator (ADR-039). These tests hand the produced
 * words to a real POSIX shell on this machine and compare what the shell makes of them.
 */
class AdbToolsTest {
    private val directory = Files.createTempDirectory("ultima-adb-text")

    @AfterTest fun remove() {
        directory.toFile().deleteRecursively()
    }

    /**
     * What a shell makes of one word written into a command line, as on the emulator: the number
     * of arguments it becomes and the text of the first.
     */
    private fun shell(word: String): String {
        val line =
            ProcessBuilder("/bin/sh", "-c", "set -- $word; printf '%s:%s' \"\$#\" \"\$1\"")
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .start()
        line.outputStream.close()
        assertTrue(line.waitFor(10, TimeUnit.SECONDS))
        return line.inputStream.readAllBytes().toString(Charsets.UTF_8)
    }

    @Test
    fun everyPrintableCharacterReachesTheCommandAsItself() {
        val all = (' '..'~').joinToString("")
        val words = adbTextArguments(all)
        // "%s" does not occur in that order here, so the text stays in one piece.
        assertEquals(1, words.size)
        assertEquals("1:$all", shell(words.single()))
    }

    @Test
    fun shellSyntaxInTextRunsNothing() {
        val marker = directory.resolve("ran")
        val attacks =
            listOf(
                "'; touch $marker; '",
                "\"; touch $marker; \"",
                "\$(touch $marker)",
                "`touch $marker`",
                "a; touch $marker",
                "a && touch $marker || touch $marker",
                "a | touch $marker",
                "a > $marker",
                "\\'; touch $marker; \\'",
                "''''; touch $marker; ''''",
                "\${IFS}touch\${IFS}$marker",
                "-e 'x'; touch $marker",
            )
        for (attack in attacks) {
            val words = adbTextArguments(attack)
            assertEquals("1:$attack", shell(words.single()), attack)
            assertFalse(Files.exists(marker), attack)
        }
    }

    @Test
    fun wordsWrittenAsLinesOfAShellStayOneLineEach() {
        // As on the emulator: each word is one line on the standard input of a running shell.
        val texts =
            listOf(
                "ends with a backslash \\",
                "ends with a quote '",
                "a\\nb and \\\\",
                "# not a comment",
                "~ * ? [a] {b} !! \$HOME",
            )
        val lines =
            texts.joinToString("") { text ->
                "printf '%s\\n' ${adbTextArguments(text).single()}\necho END\n"
            }
        val process =
            ProcessBuilder("/bin/sh")
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .start()
        process.outputStream.use { it.write(lines.toByteArray()) }
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(
            texts.joinToString("") { "$it\nEND\n" },
            process.inputStream.readAllBytes().toString(Charsets.UTF_8),
        )
    }

    @Test
    fun whatCannotBeTypedIsDroppedIncludingLineBreaks() {
        assertEquals(listOf("'ab'"), adbTextArguments("a\nb"))
        assertEquals(listOf("'touch x'"), adbTextArguments("\r\ntouch x\u0000\u001b\u007f"))
        assertEquals(listOf("' privet '"), adbTextArguments("привет privet 😀"))
        assertEquals(emptyList(), adbTextArguments(""))
        assertEquals(emptyList(), adbTextArguments("\n\t\u0000привет"))
        // No word ever holds a line break or a character outside printable ASCII.
        val odd = (0..0x2FF).map { it.toChar() }.joinToString("")
        for (word in adbTextArguments(odd)) assertTrue(word.all { it in ' '..'~' })
    }

    @Test
    fun aPercentSignIsNeverFollowedByAnSInOnePiece() {
        // `input text` reads "%s" as a space; split, the two commands type "%" then "s".
        assertEquals(listOf("'100%'", "'sure'"), adbTextArguments("100%sure"))
        assertEquals(listOf("'%'", "'s%'", "'s'"), adbTextArguments("%s%s"))
        assertEquals(listOf("'%d %S s%%'"), adbTextArguments("%d %S s%%"))
        for (word in adbTextArguments("%s".repeat(50) + "%%s")) assertFalse("%s" in word)
    }

    @Test
    fun longTextIsSplitIntoBoundedPiecesThatJoinBackToTheText() {
        val text = "it's a 'long' line; ".repeat(60)
        val words = adbTextArguments(text)
        assertTrue(words.size > 1)
        val typed = words.joinToString("") { shell(it).removePrefix("1:") }
        assertEquals(text, typed)
        // 200 characters of text per piece; a quote takes four characters when written.
        assertTrue(words.all { it.length <= 200 * 4 + 2 })
        // Exactly at the boundary, and a percent sign that ends one piece before an "s".
        assertEquals(listOf("'" + "a".repeat(200) + "'"), adbTextArguments("a".repeat(200)))
        assertEquals(
            listOf("'" + "a".repeat(200) + "'", "'a'"),
            adbTextArguments("a".repeat(201)),
        )
        assertEquals(
            listOf("'" + "a".repeat(199) + "%'", "'s'"),
            adbTextArguments("a".repeat(199) + "%s"),
        )
    }
}
