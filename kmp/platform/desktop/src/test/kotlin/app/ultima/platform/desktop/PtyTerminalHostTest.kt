package app.ultima.platform.desktop

import app.ultima.domain.TERMINAL_SESSION_LIMIT
import app.ultima.domain.TerminalIo
import java.io.ByteArrayOutputStream
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class PtyTerminalHostTest {
    private val host = PtyTerminalHost(listOf("/bin/sh"))

    private fun waitFor(text: () -> String, expected: String) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (expected !in text() && System.nanoTime() < deadline) Thread.sleep(20)
        assertContains(text(), expected)
    }

    /** Collects one session's output the way a widget does, until closed. */
    private class Capture(scope: CoroutineScope, io: TerminalIo) : AutoCloseable {
        private val bytes = ByteArrayOutputStream()
        private val job =
            scope.launch(Dispatchers.IO) {
                io.output.collect { synchronized(bytes) { bytes.write(it) } }
            }

        fun text() = synchronized(bytes) { bytes.toString(Charsets.UTF_8) }

        override fun close() = job.cancel()
    }

    @Test
    fun ultimaCommandBelongsOnlyToTheCurrentWorkspace() = runBlocking {
        if (!System.getProperty("os.name").startsWith("Linux")) return@runBlocking
        val commands = TerminalAppCommands()
        val server = launch { commands.serve({ app.ultima.domain.TerminalFolder() }) { "Received $it" } }
        val shell = PtyTerminalHost(listOf("/bin/sh"), appCommands = { commands.directory })
        try {
            kotlinx.coroutines.withTimeout(5000) { while (commands.directory == null) kotlinx.coroutines.delay(20) }
            val io = assertNotNull(shell.io(shell.start()))
            Capture(this, io).use { output ->
                io.input("ultima open telegram\n".encodeToByteArray())
                waitFor(output::text, "Received open telegram")
                io.input("ultima open unknown\n".encodeToByteArray())
                waitFor(output::text, "Usage: ultima")
                assertFalse(output.text().contains("Received open unknown"))
            }
        } finally {
            shell.closeAll()
            server.cancel()
            server.join()
        }
        assertNull(commands.directory)
    }

    @Test
    fun interactiveShellAdvertisesTrueColorAndTheRemoteCopyRetainsRgb() = runBlocking {
        try {
            val io = assertNotNull(host.io(host.start()))
            Capture(this, io).use { local ->
                io.input(
                    ("printf 'caps:%s:%s:%s\\n' \"\$TERM\" \"\$COLORTERM\" \"\${NO_COLOR-unset}\"\n" +
                        "printf '\\033[38;2;80;170;235mcolored-output\\033[0m\\n'\n").toByteArray()
                )
                waitFor(local::text, "caps:xterm-256color:truecolor:unset")
                waitFor(local::text, "\u001b[38;2;80;170;235mcolored-output")
                val copy = io.screenThenOutput(100_000).first()
                assertContains(copy.decodeToString(), "38;2;80;170;235mcolored-output")
            }
        } finally {
            host.closeAll()
        }
    }

    @Test
    fun shellOutputIsReplayedToALateWidgetAndTypingAndResizeReachTheShell() = runBlocking {
        try {
            val id = host.start()
            val io = assertNotNull(host.io(id))
            Capture(this, io).use { first ->
                io.input("echo marker-$((40+2))\n".toByteArray())
                waitFor(first::text, "marker-42")
            }
            // A widget attached afterwards gets the kept output without anything being typed.
            Capture(this, io).use { late ->
                waitFor(late::text, "marker-42")
                io.resize(100, 30)
                io.input("stty size\n".toByteArray())
                waitFor(late::text, "30 100")
            }
            assertEquals(listOf(100 to 30), host.sessions.value.map { it.cols to it.rows })
        } finally {
            host.closeAll()
        }
    }

    @Test
    fun aLateViewerStartsFromACleanCopyOfTheScreenAndThenGetsLiveOutput() = runBlocking {
        try {
            val id = host.start()
            val io = assertNotNull(host.io(id))
            Capture(this, io).use { local ->
                io.input("printf '\\033[?1049h\\033[2J\\033[Hfull-screen-%s' marker\n".toByteArray())
                waitFor(local::text, "full-screen-marker")
            }
            val parts = java.util.concurrent.CopyOnWriteArrayList<String>()
            val watching =
                launch(Dispatchers.IO) { io.screenThenOutput(64 * 1024).collect { parts += String(it) } }
            waitFor({ parts.firstOrNull().orEmpty() }, "full-screen-marker")
            // The copy says which screen is shown and draws it; it is not the typed command line.
            val copy = parts.first()
            assertTrue(copy.indexOf("\u001b[?1049h") in 0 until copy.indexOf("full-screen-marker"))
            assertFalse("printf" in copy.substringAfter("\u001b[?1049h"))
            assertTrue(copy.toByteArray().size <= 64 * 1024)

            io.input("echo live-$((1+1))\n".toByteArray())
            waitFor({ parts.drop(1).joinToString("") }, "live-2")
            watching.cancel()
        } finally {
            host.closeAll()
        }
    }

    @Test
    fun theTabTitleFollowsTheShellUnlessTheUserNamedTheTerminal() = runBlocking {
        try {
            val id = host.start()
            val io = assertNotNull(host.io(id))
            fun title() = host.sessions.value.single().title
            assertEquals("Terminal 1", title())
            Capture(this, io).use {
                io.input("printf '\\033]0;%s\\007' 'me@box: ~/project'\n".toByteArray())
                waitFor(::title, "me@box: ~/project")
                assertEquals("me@box: ~/project", title())

                host.rename(id, "  build  ")
                assertEquals("build", title())
                io.input("printf '\\033]2;%s\\033\\\\' 'other title'\n".toByteArray())
                Thread.sleep(500)
                assertEquals("build", title())

                // Without a name of its own the terminal shows the shell's latest title again.
                host.rename(id, "")
                assertEquals("other title", title())
                io.input("printf '\\033]0;%s\\007' '${"x".repeat(200)}'\n".toByteArray())
                waitFor(::title, "xxxx")
                assertEquals(80, title().length)
            }
        } finally {
            host.closeAll()
        }
    }

    @Test
    fun concurrentLocalAndRemoteStartsCompeteForOneLastSlot() = runBlocking {
        try {
            repeat(TERMINAL_SESSION_LIMIT - 1) { host.start() }
            val results = List(2) {
                async(Dispatchers.IO) {
                    try {
                        host.start()
                        true
                    } catch (_: IllegalStateException) {
                        false
                    }
                }
            }.awaitAll()
            assertEquals(1, results.count { it })
            assertEquals(TERMINAL_SESSION_LIMIT, host.sessions.value.size)
        } finally {
            host.closeAll()
        }
    }

    @Test
    fun closingLeavesNoShellBehindAndTheLimitHolds() = runBlocking {
        try {
            val ids = List(TERMINAL_SESSION_LIMIT) { host.start() }
            assertFailsWith<IllegalStateException> { host.start() }
            val pids =
                ids.map { id ->
                    val io = assertNotNull(host.io(id))
                    Capture(this, io).use { capture ->
                        io.input("echo pid-$$-end\n".toByteArray())
                        waitFor(capture::text, "-end\r")
                        Regex("pid-(\\d+)-end\r").find(capture.text())!!.groupValues[1].toLong()
                    }
                }
            host.close(ids.first())
            assertNull(host.io(ids.first()))
            assertEquals(TERMINAL_SESSION_LIMIT - 1, host.sessions.value.size)
            host.closeAll()
            assertTrue(host.sessions.value.isEmpty())
            assertTrue(pids.none { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) })
        } finally {
            host.closeAll()
        }
    }

    @Test
    fun aShellThatExitsByItselfIsReportedAsNotRunning() = runBlocking {
        try {
            val id = host.start()
            host.io(id)!!.input("exit\n".toByteArray())
            val deadline = System.nanoTime() + 10_000_000_000L
            while (host.sessions.value.single().running && System.nanoTime() < deadline) Thread.sleep(20)
            assertFalse(host.sessions.value.single().running)
        } finally {
            host.closeAll()
        }
    }
}
