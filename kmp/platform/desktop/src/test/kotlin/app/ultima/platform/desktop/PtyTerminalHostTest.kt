package app.ultima.platform.desktop

import app.ultima.domain.TERMINAL_SESSION_LIMIT
import app.ultima.domain.TerminalIo
import app.ultima.domain.ProjectRequest
import app.ultima.domain.ProjectOp
import app.ultima.domain.ProjectPage
import app.ultima.domain.ProjectGitReport
import app.ultima.domain.SyncFailure
import app.ultima.domain.isGalleryQuery
import java.nio.file.Files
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
    @Test
    fun codexResumeUsesSessionEnvironmentUnlessAnotherWriterOwnsTheChat() {
        val home = Files.createTempDirectory("ultima-codex")
        try {
            val cli = home.resolve("codex")
            val id = java.util.UUID.randomUUID().toString()
            val chats = CodexChats()
            fun command() = chats.resumeCommand(cli.toString(), id, home).drop(1)
            Files.writeString(cli, "#!/bin/sh\necho --no-daemon\n")
            cli.toFile().setExecutable(true)
            val standalone = listOf("--no-daemon", "resume", id)
            assertEquals(standalone, command())
            val lock = Files.createDirectory(home.resolve("thread-writer-locks")).resolve("$id.lock")
            val writer = ProcessBuilder("/usr/bin/python3", "-I", "-c", """
                import fcntl, sys
                f = open(sys.argv[1], 'w')
                fcntl.flock(f, fcntl.LOCK_EX)
                print("ready", flush=True)
                sys.stdin.read()
            """.trimIndent(), lock.toString()).start()
            try {
                assertEquals("ready", writer.inputStream.bufferedReader().readLine())
                assertEquals(listOf("resume", id), command())
            } finally { writer.outputStream.close(); writer.waitFor() }
            assertEquals(standalone, command())
            Files.writeString(cli, "#!/bin/sh\necho legacy\n")
            assertEquals(listOf("resume", id), command())
        } finally { home.toFile().deleteRecursively() }
    }

    @Test
    fun codexSignalSurvivesSplitReadsAndNeverBecomesATitle() {
        val scanner = PtyTerminalHost.TitleScanner()
        assertNull(scanner.scan("\u001b]9;private".encodeToByteArray()))
        assertEquals(0L, scanner.turns)
        assertEquals("title", scanner.scan("\u0007\u001b]2;title\u0007\u001b]9;done\u001b".encodeToByteArray()))
        assertNull(scanner.scan("\\\u0007".encodeToByteArray()))
        assertEquals(2L, scanner.turns)
    }

    @Test
    fun projectGitOnlyAppliesACleanConfirmedFastForward() = runBlocking {
        val work = Files.createTempDirectory("ultima-git-test")
        val source = Files.createDirectory(work.resolve("source"))
        val checkout = work.resolve("checkout")
        fun git(dir: java.nio.file.Path, vararg args: String) {
            val command = ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.com",
                "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null") + args).directory(dir.toFile())
                .redirectErrorStream(true).start()
            val output = command.inputStream.bufferedReader().readText()
            assertEquals(0, command.waitFor(), output)
        }
        fun commit(dir: java.nio.file.Path, value: String) {
            Files.writeString(dir.resolve("example"), value)
            git(dir, "add", "example")
            git(dir, "commit", "-m", value)
        }
        try {
            git(source, "init", "-b", "main")
            commit(source, "initial")
            git(work, "clone", source.toString(), checkout.toString())
            val projects = DesktopProjects(work, work)
            val id = projects.page(ProjectRequest(ProjectOp.IMPORT, argument = checkout.toString()), false).rows.single().id
            suspend fun action(op: ProjectOp, arg: String = "", allowed: Boolean = true): ProjectGitReport {
                val request = ProjectRequest(op, id, arg)
                val response = projects.page(request, true) { allowed }
                return ProjectGitReport.read(ProjectPage.decode(response.encode()), request)
            }
            assertEquals("main", action(ProjectOp.GIT_STATUS).title)
            assertFalse(ProjectRequest(ProjectOp.GIT_FETCH, id, "origin").valid())
            assertFalse(ProjectRequest(ProjectOp.GIT_PULL, id, "main").valid())
            assertFalse(ProjectRequest(ProjectOp.GIT_STATUS).valid())
            assertFailsWith<SyncFailure> { action(ProjectOp.GIT_FETCH, allowed = false) }
            commit(source, "updated")
            val preview = action(ProjectOp.GIT_FETCH)
            assertContains(preview.summary, "1 behind")
            val token = assertNotNull(preview.pull)
            val file = checkout.resolve("example")
            assertEquals("initial", Files.readString(file))
            Files.writeString(file, "local edits")
            assertContains(action(ProjectOp.GIT_PULL, token).summary, "Fetch again")
            assertEquals("local edits", Files.readString(file))
            assertNull(action(ProjectOp.GIT_FETCH).pull)
            Files.writeString(file, "initial")
            assertContains(action(ProjectOp.GIT_PULL, token).summary, "Fetch again")
            val oldBranch = assertNotNull(action(ProjectOp.GIT_FETCH).pull)
            git(checkout, "checkout", "-b", "other", "main")
            git(checkout, "branch", "--set-upstream-to=origin/main")
            assertContains(action(ProjectOp.GIT_PULL, oldBranch).summary, "Fetch again")
            assertEquals("initial", Files.readString(file))
            git(checkout, "checkout", "main")
            val revoked = assertNotNull(action(ProjectOp.GIT_FETCH).pull)
            var accessChecks = 0
            assertFailsWith<SyncFailure> {
                projects.page(ProjectRequest(ProjectOp.GIT_PULL, id, revoked), true) { ++accessChecks == 1 }
            }
            assertEquals("initial", Files.readString(file))
            val fresh = assertNotNull(action(ProjectOp.GIT_FETCH).pull)
            assertContains(action(ProjectOp.GIT_PULL, fresh).summary, "Fast-forward complete")
            assertEquals("updated", Files.readString(file))
            commit(checkout, "local")
            commit(source, "remote")
            val diverged = action(ProjectOp.GIT_FETCH)
            assertNull(diverged.pull)
            assertContains(diverged.summary, "diverged")
            assertEquals("local", Files.readString(file))
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    @Test
    fun catalogIncludesProjectsPastTheFirstSixteenAndKeepsRemoteFramesBounded() = runBlocking {
        val work = Files.createTempDirectory("ultima-project-pages")
        val projects = DesktopProjects(work, work)
        try {
            val names = List(35) { "app-$it" }
            for (name in names) projects.page(ProjectRequest(ProjectOp.CREATE, argument = name), true)
            val local = projects.page(ProjectRequest(ProjectOp.LIST), false)
            assertFalse(local.more)
            assertEquals(names, local.rows.map { it.name })
            val remote = mutableListOf<String>()
            do {
                val page = projects.page(ProjectRequest(ProjectOp.LIST, argument = remote.size.toString()), true)
                assertEquals(page, ProjectPage.decode(page.encode()))
                assertTrue(page.rows.isNotEmpty())
                remote.addAll(page.rows.map { it.name })
            } while (page.more && remote.size < 100)
            assertEquals(names, remote)
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    @Test
    fun projectFolderRegistrationAndPtyStart() = runBlocking {
        val work = Files.createTempDirectory("ultima-project-test")
        val projects = DesktopProjects(work, work)
        val shell = PtyTerminalHost(listOf("/bin/sh"), projects = projects)
        try {
            val name = "Test project; echo danger"
            val created = projects.page(ProjectRequest(ProjectOp.CREATE, argument = name), true)
            val path = work.resolve("Projects").resolve(name)
            assertTrue(Files.isDirectory(path))
            assertEquals(created, projects.page(ProjectRequest(ProjectOp.IMPORT, argument = path.toString()), false))
            assertEquals(created, DesktopProjects(work).page(ProjectRequest(ProjectOp.LIST), true))
            assertEquals(created, ProjectPage.decode(created.encode()))
            for (bad in listOf("../escape", "/tmp", ".hidden", "a/b")) {
                assertFailsWith<SyncFailure> { projects.page(ProjectRequest(ProjectOp.CREATE, argument = bad), true) }
            }
            val request = ProjectRequest(ProjectOp.SHELL, created.rows.single().id)
            assertFailsWith<SyncFailure> { shell.startProject(request) { false } }
            assertTrue(shell.sessions.value.isEmpty())
            val session = shell.startProject(request).id
            assertEquals(request.id, shell.sessionProjects.first()[session]?.id)
            val io = assertNotNull(shell.io(session))
            val outputDir = work.resolve("results").resolve(request.id).resolve(session)
            assertEquals(0L to 0L, shell.activity(session))
            Files.writeString(outputDir.resolve("plain.txt"), "not a screenshot")
            assertEquals(0L to 0L, shell.activity(session))
            Files.writeString(outputDir.resolve("capture.PNG"), "test")
            assertEquals(0L to 1L, shell.activity(session))
            assertEquals(0L to 1L, shell.activity(session))
            Capture(this, io).use { output ->
                io.input("pwd\n".encodeToByteArray())
                waitFor(output::text, path.toRealPath().toString())
            }
            shell.closeAll()
            Files.move(path, work.resolve("moved"))
            Files.createSymbolicLink(path, work.resolve("moved"))
            assertFailsWith<SyncFailure> { shell.startProject(request) }
            Unit
        } finally {
            shell.closeAll()
            work.toFile().deleteRecursively()
        }
    }

    @Test
    fun ordinaryShellFollowsRegisteredFoldersWithoutSharingOtherShells() = runBlocking {
        val work = Files.createTempDirectory("ultima-gallery").toRealPath()
        val projects = DesktopProjects(work, work)
        val shell = PtyTerminalHost(listOf("/bin/sh"), work.toString(), projects)
        try {
            val id = shell.start()
            val io = assertNotNull(shell.io(id))
            val own = java.nio.file.Path.of(assertNotNull(shell.resultDirectory(id)))
            Files.writeString(own.resolve("local.txt"), "a")
            val other = projects.results.create(ProjectRequest.ROOT, java.util.UUID.randomUUID().toString())
            Files.writeString(other.resolve("private.txt"), "b")
            val otherToken = projects.results.read(ProjectRequest.ROOT, other.fileName.toString(), "list").substringBefore('\t')
            val path = Files.createDirectories(work.resolve("Parent/My project/sub"))
            Capture(this, io).use { output ->
                io.input("cd 'Parent/My project/sub' && pwd\n".encodeToByteArray())
                waitFor(output::text, path.toString())
                val parent = projects.page(ProjectRequest(ProjectOp.IMPORT, argument = path.parent.parent.toString()), false).rows.single().id
                val child = projects.page(ProjectRequest(ProjectOp.IMPORT, argument = path.parent.toString()), false).rows.single().id
                val batch = projects.results.create(child, java.util.UUID.randomUUID().toString())
                val png = batch.resolve("external.png")
                javax.imageio.ImageIO.write(java.awt.image.BufferedImage(16, 16, 1), "png", png.toFile())
                fun names(list: String) = list.lines().map { it.substringAfterLast('\t') }.toSet()
                val group = assertNotNull(shell.sessionProjects.first()[id])
                assertEquals(child, group.id)
                assertEquals("My project", group.name)
                val local = shell.localTerminalResults(id, "list")
                assertEquals(setOf("external.png", "local.txt"), names(local))
                assertEquals(local, shell.terminalResults(id, "list") { it == child })
                assertEquals(setOf("local.txt"), names(shell.terminalResults(id, "list") { it == parent }))
                val external = local.lines().single { it.endsWith("external.png") }.substringBefore('\t')
                val direct = local.lines().single { it.endsWith("local.txt") }.substringBefore('\t')
                assertEquals("YQ==", shell.localTerminalResults(id, "read $direct 0"))
                assertTrue(shell.localTerminalResults(id, "thumb $external 0").isNotEmpty())
                assertEquals(java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(png)),
                    shell.localTerminalResults(id, "read $external 0"))
                assertFailsWith<IllegalArgumentException> { shell.localTerminalResults(id, "read $otherToken 0") }
                assertFailsWith<IllegalArgumentException> { shell.terminalResults(id, "read $external 0") { false } }
                io.input("cd ../../.. && echo OUTSIDE-\$PWD\n".encodeToByteArray())
                waitFor(output::text, "OUTSIDE-$work")
                assertNull(shell.sessionProjects.first()[id])
                assertEquals(setOf("local.txt"), names(shell.localTerminalResults(id, "list")))
                assertFailsWith<IllegalArgumentException> { shell.localTerminalResults(id, "read $external 0") }
            }
            Unit
        } finally {
            shell.closeAll()
            work.toFile().deleteRecursively()
        }
    }

    @Test
    fun codexChatsAreScopedToTheRegisteredFolderAndResumeById() = runBlocking {
        val work = Files.createTempDirectory("ultima-chat-test")
        val cli = work.resolve("codex")
        val id = java.util.UUID.randomUUID().toString()
        val foreign = java.util.UUID.randomUUID().toString()
        val projects = DesktopProjects(work, work, CodexChats(work.toString()))
        val shell = PtyTerminalHost(projects = projects)
        try {
            Files.writeString(cli, """
                #!/usr/bin/python3 -I
                import json, sys, os
                if sys.argv[1] == "app-server":
                    for line in sys.stdin:
                        msg = json.loads(line)
                        if 'id' not in msg: continue
                        params = msg['params']
                        data = [] if 'cwd' not in params else [
                            dict(id='$foreign', cwd='/other', name='Private'),
                            dict(id='$id', cwd=params['cwd'], name='My chat', updatedAt=150)]
                        print(json.dumps(dict(id=msg['id'],result=dict(data=data))),flush=True)
                else:
                    output = os.environ['ULTIMA_OUTPUT_DIR']
                    assert os.path.isdir(output)
                    print(' '.join(sys.argv[1:]),os.getcwd(),flush=True)
                    input()
            """.trimIndent())
            cli.toFile().setExecutable(true)
            val project = projects.page(ProjectRequest(ProjectOp.CREATE, argument = "App"), false).rows.single()
            val chats = projects.page(ProjectRequest(ProjectOp.CHATS, project.id), true)
            assertEquals("My chat", chats.rows.single().name)
            assertFailsWith<SyncFailure> { shell.startProject(ProjectRequest(ProjectOp.RESUME, project.id, foreign)) }
            val folder = work.resolve("Projects/App")
            fun git(vararg args: String) {
                val child = ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.com",
                    "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null") + args).directory(folder.toFile()).start()
                assertEquals(0, child.waitFor())
            }
            git("init", "-b", "main")
            Files.writeString(folder.resolve("existing"), "unchanged")
            Files.writeString(folder.resolve("changed"), "before")
            val opened = shell.startProject(ProjectRequest(ProjectOp.LATEST, project.id))
            Capture(this, assertNotNull(shell.io(opened.id))).use { output ->
                waitFor(output::text, "resume $id")
                assertFalse("--add-dir" in output.text())
                assertTrue(output.text().startsWith("resume $id "))
            }
            assertEquals(opened.copy(reused = true), shell.startProject(ProjectRequest(ProjectOp.RESUME, project.id, id)))
            val sessions = ProjectRequest(ProjectOp.SESSIONS, project.id)
            assertEquals(id, shell.projects(sessions, false).rows.single().detail)
            val changes = ProjectRequest(ProjectOp.GIT_SESSION, project.id, opened.id)
            suspend fun report() = ProjectGitReport.read(shell.projects(changes, false), changes)
            assertContains(report().summary, "No file changes")
            Files.writeString(folder.resolve("changed"), "a larger value")
            Files.writeString(folder.resolve("new file"), "new")
            val patch = assertNotNull(report().patch)
            assertContains(patch, "new file")
            assertContains(patch, "changed")
            assertFalse(patch.contains("existing"))
            git("add", "new file")
            git("commit", "-m", "New file")
            assertContains(assertNotNull(report().patch), "Committed  new file")
            assertFailsWith<SyncFailure> { shell.projects(changes, true) { false } }
            assertFailsWith<SyncFailure> { shell.projects(changes.copy(id = foreign), false) }
            val previous = java.nio.file.Path.of(assertNotNull(shell.resultDirectory(opened.id)))
            Files.writeString(previous.resolve("earlier.txt"), "old")
            shell.close(opened.id)
            assertTrue(shell.projects(sessions, false).rows.isEmpty())
            assertFailsWith<SyncFailure> { shell.projects(changes, false) }

            val resumed = shell.startProject(ProjectRequest(ProjectOp.RESUME, project.id, id))
            Capture(this, assertNotNull(shell.io(resumed.id))).use { output ->
                waitFor(output::text, "resume $id")
                assertTrue(output.text().startsWith("resume $id "))
                assertFalse("-c " in output.text())
            }
            val external = projects.results.create(project.id, java.util.UUID.randomUUID().toString())
            val image = external.resolve("external.png")
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(16, 16, 1), "png", image.toFile())
            assertEquals("", shell.results(false, resumed.id, "list"))
            val gallery = shell.localTerminalResults(resumed.id, "list")
            assertEquals(shell.results(true, project.id, "list"), gallery)
            assertContains(gallery, "earlier.txt")
            val token = gallery.lines().single { it.endsWith("external.png") }.substringBefore('\t')
            assertTrue(shell.localTerminalResults(resumed.id, "thumb $token 0").isNotEmpty())
            assertEquals(java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(image)),
                shell.localTerminalResults(resumed.id, "read $token 0"))
            assertFailsWith<IllegalArgumentException> { shell.results(false, resumed.id, "read $token 0") }
            assertFalse(isGalleryQuery("preview-read $token 0"))
            assertFalse(isGalleryQuery("publish-helper"))
            assertEquals(0L to 0L, shell.activity(resumed.id))
            val fresh = shell.startProject(ProjectRequest(ProjectOp.NEW, project.id))
            Capture(this, assertNotNull(shell.io(fresh.id))).use { output ->
                waitFor(output::text, "--add-dir ")
                assertContains(output.text(), fresh.id)
                assertContains(output.text(), """tui.notifications=["agent-turn-complete"]""")
                assertContains(output.text(), "tui.notification_method=\"osc9\"")
                assertContains(output.text(), "tui.notification_condition=\"always\"")
            }
            Unit
        } finally {
            shell.closeAll()
            work.toFile().deleteRecursively()
        }
    }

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
                io.input("ultima initialize project\n".encodeToByteArray())
                waitFor(output::text, "Received project\t")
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
    fun aLateViewerKeepsOutputPositionedBeforeTheFirstResize() = runBlocking {
        val shell = PtyTerminalHost(listOf("/bin/sh", "-c", "printf '\\033[99;1Hbottom-row'; read line"))
        try {
            val io = assertNotNull(shell.io(shell.start()))
            Capture(this, io).use { local ->
                waitFor(local::text, "bottom-row")
                io.resize(100, 40)
                val screen = io.screenThenOutput(100_000).first().decodeToString()
                // The cursor movement was clamped to the original 24 rows when it was printed.
                assertContains(screen, "bottom-row")
                assertEquals(40 - 24, screen.substringAfter("bottom-row").count { it == '\n' })
            }
        } finally {
            shell.closeAll()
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
