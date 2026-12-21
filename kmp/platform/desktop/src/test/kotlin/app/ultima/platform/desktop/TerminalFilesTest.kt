package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*

class TerminalFilesTest {
    private class Transfers : FileTransfers {
        var sent = ""
        var saved = ""
        override suspend fun queueUpload(recipient: String, source: String): String {
            sent = "$recipient $source"
            return "id"
        }
        override suspend fun status() = FileTransferStatus(items = listOf("viewer", "other").map {
            FileTransferItem(it, "$it.zip", it, 1, 0, TransferDirection.INCOMING, TransferPhase.AVAILABLE, sourceDeviceId = it)
        })
        override suspend fun save(id: String, destination: String) { saved = destination }
        override suspend fun refresh() = Unit
        override suspend fun retry(id: String) = Unit
        override suspend fun cancel(id: String) = Unit
        override suspend fun step() = false
    }

    @Test
    fun fileCommandsRespectTheFolderPeerAndWriteGrant() = runBlocking {
        val temp = Files.createTempDirectory("ultima-files-test").toRealPath()
        val root = Files.createDirectory(temp.resolve("root"))
        val transfers = Transfers()
        val files = TerminalFiles(transfers) { if (it == "shell") "viewer" else null }
        var grant = TerminalFolder(root.toString())
        suspend fun action(vararg args: String) = files.execute(grant, "file\tshell\t" + args.joinToString("\t"))
        try {
            val source = Files.writeString(root.resolve("file name.txt"), "hello\u001b[0m")
            val outside = Files.writeString(temp.resolve("outside"), "private")
            Files.createSymbolicLink(root.resolve("link"), outside)
            assertFalse(action("list", "").contains("link"))
            assertFalse(action("preview", "../outside").contains("private"))
            assertFalse(action("preview", "link").contains("private"))
            assertEquals("OK\nhello[0m", action("preview", source.toString()))
            assertFalse(files.execute(grant, "file\tother\tsend\t$source").startsWith("Queued"))
            assertTrue(transfers.sent.isEmpty())
            assertTrue(action("send", source.toString()).startsWith("Queued"))
            assertEquals("viewer $source", transfers.sent)
            assertNotEquals("Done.", action("delete", source.toString(), "confirm"))
            grant = grant.copy(writable = true)
            assertEquals("Done.", action("mkdir", "", "sub"))
            assertNotEquals("Done.", action("move", source.toString(), "../new", "confirm"))
            assertNotEquals("Done.", action("move", source.toString(), "sub", "confirm"))
            assertEquals("Done.", action("move", source.toString(), "sub/new", "confirm"))
            assertNotEquals("Done.", action("delete", "sub", "confirm"))
            assertNotEquals("Done.", action("delete", "sub/new", "no"))
            assertEquals("Done.", action("delete", "sub/new", "confirm"))
            assertFalse(action("inbox", "").contains("other"))
            action("receive", "", "other")
            assertEquals("", transfers.saved)
            action("receive", "", "viewer")
            assertEquals(root.resolve("viewer.zip").toString(), transfers.saved)
            val image = java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB)
            javax.imageio.ImageIO.write(image, "png", root.resolve("image.png").toFile())
            assertContains(action("preview", "image.png"), "▀")
            grant = TerminalFolder()
            assertFalse(action("list", "").startsWith("OK"))
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun approvedFoldersUseScopedIdentifiersAndRejectLinksMovesAndTraversal() {
        val temp = Files.createTempDirectory("ultima-browse").toRealPath()
        try {
            val store = DesktopResults(temp)
            val root = Files.createDirectory(temp.resolve("Screenshots"))
            val grant = selectedFolder(root)
            val nested = Files.createDirectory(root.resolve("Login"))
            val image = Files.writeString(nested.resolve("sample.txt"), "hello")
            Files.writeString(root.resolve(".secret"), "secret")
            val outside = Files.writeString(temp.resolve("outside"), "private")
            Files.createSymbolicLink(root.resolve("escape"), outside)
            Files.createSymbolicLink(root.resolve("loop"), temp)
            Files.createLink(root.resolve("hardlink"), outside)
            val list = store.browse(grant, "list ${grant.id} 0")
            assertEquals("Login", list.lines().single().substringAfterLast('\t'))
            val folder = list.substringBefore('\t')
            val file = store.browse(grant, "list $folder 0").substringBefore('\t')
            val query = "read $file 0"
            assertEquals("aGVsbG8=", store.browse(grant, query))
            assertFails { store.browse(selectedFolder(root), query) }
            assertFails { store.browse(grant, "list ../ 0") }
            assertFails { store.browse(grant, "read $folder 0") }
            Files.move(image, temp.resolve("moved"))
            Files.createSymbolicLink(image, outside)
            assertFails { store.browse(grant, query) }
            repeat(202) { Files.writeString(root.resolve("item-$it.txt"), "ok") }
            assertEquals(201, store.browse(grant, "list ${grant.id} 0").lines().size)
            assertEquals(3, store.browse(grant, "list ${grant.id} 200").lines().size)
            Files.move(root, temp.resolve("renamed"))
            Files.createDirectory(root)
            assertFails { store.browse(grant, "list ${grant.id} 0") }
        } finally { temp.toFile().deleteRecursively() }
    }

    @Test
    fun explicitPublishWorksWithoutTheDaemonEnvironmentAndCannotFallBackToAnotherTerminal() = runBlocking {
        val temp = Files.createTempDirectory("ultima-explicit").toRealPath()
        val commands = TerminalAppCommands()
        val host = PtyTerminalHost(listOf("/bin/sh"), projects = DesktopProjects(temp), appCommands = { commands.directory })
        commands.resultDirectory = host::resultDirectory
        val server = launch { commands.serve({ TerminalFolder() }) { error("Unexpected command") } }
        try {
            withTimeout(5000) { while (commands.directory == null) delay(10) }
            val session = host.start()
            val other = host.start()
            val image = Files.writeString(temp.resolve("output.txt"), "test")
            assertEquals("${java.nio.file.Path.of(commands.directory).fileName} $session", host.results(false, session, "publish-helper"))
            suspend fun publish(stale: Boolean) = withContext(Dispatchers.IO) {
                val process = ProcessBuilder("${commands.directory}/ultima", "publish-session", session, image.toString())
                process.environment().remove("ULTIMA_OUTPUT_DIR")
                if (stale) process.environment()["ULTIMA_OUTPUT_DIR"] = checkNotNull(host.resultDirectory(other))
                process.start().waitFor()
            }
            assertEquals(0, publish(false))
            assertEquals(0, publish(true))
            assertContains(host.results(false, session, "list"), "output-1.txt")
            host.close(session)
            assertNotEquals(0, publish(true))
            assertEquals("", host.results(false, other, "list"))
        } finally {
            host.closeAll()
            server.cancelAndJoin()
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun standaloneCliPublishesToNearestRegisteredProjectAfterTheHostStops() = runBlocking {
        val temp = Files.createTempDirectory("ultima-offline").toRealPath()
        val commands = TerminalAppCommands()
        val server = launch { commands.serve({ TerminalFolder() }) { error("Unexpected command") } }
        try {
            val bin = temp.resolve(".local/bin/ultima")
            val skill = temp.resolve(".agents/skills/ultima-results/SKILL.md")
            val base = temp.resolve("data/ultima")
            val workspace = Files.createDirectory(temp.resolve("chosen workspace"))
            val project = Files.createDirectory(temp.resolve("App"))
            val nested = Files.createDirectory(project.resolve("Nested"))
            val cwd = Files.createDirectory(nested.resolve("screens"))
            val outside = Files.createDirectory(temp.resolve("App-other"))
            val stale = Files.createDirectory(temp.resolve("stale"))
            val image = Files.writeString(cwd.resolve("ui screen.txt"), "hello")
            val settings = DesktopWorkspaces(base.resolve("selected-workspace"), base)
            assertTrue(settings.select(workspace))
            val registry = DesktopProjects(workspace)
            suspend fun register(path: java.nio.file.Path) =
                registry.page(ProjectRequest(ProjectOp.IMPORT, argument = path.toString()), false).rows.single().id
            val parent = register(project)
            val child = register(nested)
            suspend fun run(vararg args: String, from: java.nio.file.Path = cwd,
                            override: java.nio.file.Path? = null, success: Boolean = true): String =
                withContext(Dispatchers.IO) {
                    val cli = if (args.first() == "install-cli") "${commands.directory}/ultima" else bin.toString()
                    val proc = ProcessBuilder(cli, *args).directory(from.toFile()).redirectErrorStream(true).apply {
                        environment()["HOME"] = temp.toString()
                        environment()["XDG_DATA_HOME"] = temp.resolve("data").toString()
                        environment()["ULTIMA_OUTPUT_DIR"] = stale.toString()
                        environment().remove("ULTIMA_DATA_DIR")
                        if (override != null) environment()["ULTIMA_DATA_DIR"] = override.toString()
                    }.start()
                    val log = proc.inputStream.bufferedReader().readText()
                    assertEquals(success, proc.waitFor() == 0, log)
                    log
                }
            withTimeout(5000) { while (commands.directory == null) delay(10) }
            run("install-cli")
            assertTrue(Files.isExecutable(bin))
            assertContains(Files.readString(skill), "ultima status")
            run("install-cli")
            Files.writeString(skill, "custom skill")
            run("install-cli", success = false)
            assertEquals("custom skill", Files.readString(skill))
            val backup = Files.move(bin, bin.resolveSibling("original"))
            Files.writeString(bin, "my CLI")
            run("install-cli", success = false)
            assertEquals("my CLI", Files.readString(bin))
            Files.move(backup, bin, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            server.cancelAndJoin()

            assertContains(run("status"), nested.toString())
            assertFalse(Files.exists(workspace.resolve("results")))
            run("publish", image.toString(), from = outside, success = false)
            run("publish", image.toString(), override = temp, success = false)
            val link = Files.createSymbolicLink(cwd.resolve("alias"), image)
            run("publish", image.toString(), link.toString(), success = false)
            val store = DesktopResults(workspace)
            assertEquals("", store.read(child, null, "list"))
            run("publish", "ui screen.txt", "ui screen.txt")
            run("publish", "ui screen.txt")
            val rows = DesktopResults(workspace).read(child, null, "list").lines()
            assertEquals(3, rows.size)
            assertEquals(2, rows.map { it.split('\t')[3] }.distinct().size)
            assertTrue(rows.any { it.endsWith("ui screen-1.txt") })
            assertEquals("aGVsbG8=", store.read(child, null, "read ${rows.first().substringBefore('\t')} 0"))
            assertEquals("", store.read(parent, null, "list"))
            Files.createSymbolicLink(workspace.resolve("results").resolve(parent), stale)
            run("publish", image.toString(), from = project, success = false)
            assertEquals(0L, Files.list(stale).use { it.count() })
            assertFalse(Files.exists(outside.resolve("results")))
        } finally {
            server.cancelAndJoin()
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun publishedResultsStayInsideTheChosenSession() = runBlocking {
        val temp = Files.createTempDirectory("ultima-results-test").toRealPath()
        val commands = TerminalAppCommands()
        val server = launch { commands.serve({ TerminalFolder() }) { error("Unexpected command") } }
        try {
            val store = DesktopResults(temp)
            val project = java.util.UUID.randomUUID().toString()
            val session = java.util.UUID.randomUUID().toString()
            val folder = store.create(project, session)
            val other = java.util.UUID.randomUUID().toString()
            store.create(project, other)
            withTimeout(5000) { while (commands.directory == null) delay(10) }
            fun cli(vararg args: String): Int {
                val process = ProcessBuilder("${commands.directory}/ultima", *args).apply {
                    environment()["ULTIMA_OUTPUT_DIR"] = folder.toString()
                    environment()["HOME"] = temp.toString()
                }.start()
                return process.waitFor()
            }
            val image = temp.resolve("login screen.png")
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(900, 600, 1), "png", image.toFile())
            val file = Files.write(temp.resolve("build.zip"), ByteArray(210000) { it.toByte() })
            assertEquals(0, cli("publish", image.toString(), file.toString()))
            assertEquals(0, cli("publish", image.toString()))
            assertEquals(0, withContext(Dispatchers.IO) { cli("install-skill") })
            assertContains(Files.readString(temp.resolve(".agents/skills/ultima-results/SKILL.md")), "ultima publish")
            Files.createSymbolicLink(folder.resolve("link"), image)
            Files.createLink(folder.resolve("hardlink"), image)
            Files.writeString(folder.resolve(".hidden"), "private")
            assertNotEquals(0, cli("publish", folder.resolve("link").toString()))
            val rows = store.read(project, session, "list").lines()
            assertEquals(3, rows.size)
            assertTrue(rows.any { it.endsWith("login screen-1.png") })
            assertEquals("", store.read(project, other, "list"))
            assertEquals(rows, DesktopResults(temp).read(project, null, "list").lines())
            val id = rows.single { it.endsWith("login screen.png") }.substringBefore('\t')
            val decoder = java.util.Base64.getDecoder()
            val thumb = decoder.decode(store.read(project, session, "thumb $id 0"))
            assertTrue(javax.imageio.ImageIO.read(thumb.inputStream()).width <= 400)
            val zip = rows.single { it.endsWith("build.zip") }.substringBefore('\t')
            val blocks = decoder.decode(store.read(project, session, "read $zip 0")) +
                decoder.decode(store.read(project, session, "read $zip 196608"))
            assertContentEquals(Files.readAllBytes(file), blocks)
            assertFails { store.read(project, other, "read $zip 0") }
            assertFails { store.read(project, session, "read ../build.zip 0") }
            Files.writeString(folder.resolve("build.zip"), "changed")
            assertFails { store.read(project, session, "read $zip 0") }
            Unit
        } finally {
            server.cancelAndJoin()
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun pythonBrowserAndDownloadUseTheWorkspaceSocket() = runBlocking {
        val temp = Files.createTempDirectory("ultima-browser-test").toRealPath()
        val transfers = Transfers()
        val commands = TerminalAppCommands().apply { files = TerminalFiles(transfers) { "viewer" } }
        val server = launch { commands.serve({ TerminalFolder(temp.toString()) }) { error("Unexpected app command") } }
        try {
            val file = Files.writeString(temp.resolve("hello world.txt"), "test preview")
            withTimeout(5000) { while (commands.directory == null) delay(10) }
            val process = ProcessBuilder("${commands.directory}/ultima", "files").redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { it.write("1\n\nd 1\nq\n") }
            val result = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), result)
            assertContains(result, "test preview")
            assertContains(result, "Queued.")
            assertEquals("viewer $file", transfers.sent)
        } finally {
            server.cancelAndJoin()
            temp.toFile().deleteRecursively()
        }
    }
}
