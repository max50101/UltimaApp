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
