package app.ultima.platform.desktop

import app.ultima.domain.TerminalIo
import com.jediterm.terminal.ui.JediTermWidget
import java.awt.GraphicsEnvironment
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume

class TerminalPicturesTest {
    private val esc = "\u001b"
    private val png = ByteArrayOutputStream().apply {
        val image = BufferedImage(12, 12, BufferedImage.TYPE_INT_RGB)
        for (x in 0..11) for (y in 0..11) image.setRGB(x, y, 0x00ff00)
        ImageIO.write(image, "png", this)
    }.toByteArray()
    private val encoded = Base64.getEncoder().encodeToString(png)
    private val transfer = "${esc}_Ga=T,t=d,f=100,c=12,r=6,q=2,i=49408,m=1,C=1;${encoded.take(24)}$esc\\" +
        "${esc}_Gm=0,q=2;${encoded.drop(24)}$esc\\"
    private val remove = "${esc}_Ga=d,d=I,i=49408,q=2;$esc\\"

    @Test
    fun splitTransfersKeepOnlyAnOpaqueReferenceAndExplicitlyPublishOnce() = runBlocking {
        val host = TerminalPictures()
        val out = ByteArrayOutputStream()
        ("before" + transfer + "after").toByteArray().forEach { out.write(host.filter(byteArrayOf(it))) }
        val text = out.toString(Charsets.UTF_8)
        assertTrue(text.startsWith("before$esc]1341;"))
        assertTrue(text.endsWith("\u0007after"))
        assertFalse("iVBOR" in text)
        val ref = assertNotNull(PictureRef.parse(text.substringAfter("1341;").substringBefore('\u0007').split(';'), 1, 1))
        val root = Files.createTempDirectory("ultima-photos")
        try {
            val owner = UUID.randomUUID().toString()
            val id = UUID.randomUUID().toString()
            val results = DesktopResults(root)
            val path = results.create(owner, id)
            fun request(query: String) = host.request(query) { token, data -> results.savePreview(owner, id, token, data) }
            val (bytes, image) = TerminalPictures.load(ref, ::request)
            assertContentEquals(png, bytes)
            assertEquals(12, image.width)
            assertEquals("", results.read(owner, id, "list"))
            assertFails { request("preview-read $owner 0") }
            assertFails { request("preview-read ${ref.id} -1") }
            val name = request("preview-save ${ref.id}")
            assertEquals(name, request("preview-save ${ref.id}"))
            assertContentEquals(png, Files.readAllBytes(path.resolve(name)))
            assertContains(results.read(owner, id, "list"), name)
            assertEquals(PictureRef.CLEAR, host.filter(remove.toByteArray()).decodeToString())
            assertFails { request("preview-read ${ref.id} 0") }
        } finally { root.toFile().deleteRecursively() }
        Unit
    }

    @Test
    fun codexScrollRepositionsTheStoredPngWithoutRetransmittingIt() {
        val host = TerminalPictures()
        val mirror = ScreenMirror(80, 24)
        fun feed(text: String) {
            text.toByteArray().forEach { byte -> mirror.feed(host.filter(byteArrayOf(byte))) }
        }
        fun snapshot() = mirror.render(100_000).decodeToString()
        val hide = remove.replace("d=I", "d=i")
        val place = esc + "_Ga=p,i=49408,c=12,r=6,C=1,q=2;" + esc + "\\"
        feed("$esc[?1049h$esc[3;9H$transfer")
        val token = snapshot().substringAfter("ultima-preview;").substringBefore(';')
        fun read() = host.request("preview-read $token 0") { _, _ -> error("no save") }
        for (row in listOf(4, 5, 6, 5, 4, 3)) {
            feed("$esc[?2026h$esc[$row;9H$hide")
            assertFalse(token in snapshot())
            assertFails { read() }
            feed("$place$esc[?2026l")
            val screen = snapshot()
            assertContains(screen, "$esc[$row;9H$esc]1341;ultima-preview;$token;")
            assertEquals(1, screen.split(token).size - 1)
            assertEquals(encoded, read())
        }
        feed(hide + place.replace("r=6", "r=9999"))
        assertFalse(token in snapshot())
        feed(remove + place)
        assertFalse(token in snapshot())
        assertFails { read() }
    }

    @Test
    fun replacingAndEvictingAnImageRevokesOnlyItsOwnToken() {
        val host = TerminalPictures()
        val mirror = ScreenMirror(80, 24)
        fun put(n: Int): String {
            val text = "$esc[$n;2H" + transfer.replace("49408", n.toString())
            val output = host.filter(text.toByteArray())
            mirror.feed(output)
            return output.decodeToString().substringAfterLast("ultima-preview;").substringBefore(';')
        }
        fun read(token: String) = host.request("preview-read $token 0") { _, _ -> error("no save") }
        val first = put(1)
        val old = put(2)
        val current = put(2)
        assertFails { read(old) }
        assertEquals(encoded, read(first))
        for (i in 3..PictureRef.MAX_VISIBLE + 1) put(i)
        assertFails { read(first) }
        assertEquals(encoded, read(current))
        val screen = mirror.render(100_000).decodeToString()
        assertContains(screen, current)
        assertFalse(first in screen || old in screen)
        mirror.feed(host.filter(("${esc}_Ga=d,d=A;$esc\\").toByteArray()))
        assertFails { read(current) }
        assertFalse(PictureRef.TAG in mirror.render(100_000).decodeToString())
    }

    @Test
    fun rejectsIndirectAndOversizedPacketsAndRecoversText() {
        for (bad in listOf(transfer.replace("t=d", "t=f"), transfer.replace("t=d", "t=s"),
            transfer.replace("c=12", "c=20000"), transfer.replace(encoded.take(24), "!".repeat(5000)))) {
            assertEquals("ok", TerminalPictures().filter((bad + "ok").toByteArray()).decodeToString())
        }
    }

    @Test
    fun remoteSnapshotPaintsTheImageAtTheSavedCursorAndClickOpensIt() = runBlocking {
        Assume.assumeFalse(GraphicsEnvironment.isHeadless())
        val host = TerminalPictures()
        val mirror = ScreenMirror(80, 24)
        val second = transfer.replace("49408", "49409")
        mirror.feed(host.filter(("$esc[?1049h$esc[3;9H" + transfer + "$esc[12;9H" + second + "$esc[20;1Hprompt").toByteArray()))
        val screen = mirror.render(100_000)
        assertContains(screen.decodeToString(), "$esc[3;9H$esc]1341;")
        assertContains(screen.decodeToString(), "$esc[12;9H$esc]1341;")
        val ids = screen.decodeToString().split("ultima-preview;").drop(1).map { it.substringBefore(';') }
        assertEquals(2, ids.distinct().size)
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        frames.send(screen)
        val delayed = CompletableDeferred<Unit>()
        val io = object : TerminalIo {
            override val output = frames.receiveAsFlow()
            override fun screenThenOutput(maxBytes: Int) = output
            override fun input(bytes: ByteArray) = Unit
            override fun resize(cols: Int, rows: Int) = Unit
        }
        lateinit var terminal: TerminalComponent
        lateinit var window: javax.swing.JFrame
        SwingUtilities.invokeAndWait {
            terminal = TerminalComponent(io, emptyFlow(), pictureRequest = { query ->
                if (ids.last() in query) delayed.await()
                host.request(query) { _, _ -> error("Viewing must never publish") }
            })
            window = javax.swing.JFrame().apply {
                isUndecorated = true
                isAutoRequestFocus = false
                add(terminal.component)
                setBounds(-4000, -4000, 880, 550)
                isVisible = true
            }
        }
        try {
            val panel = ((terminal.component as JScrollPane).viewport.view as JediTermWidget).terminalPanel
            val frame = BufferedImage(880, 550, BufferedImage.TYPE_INT_RGB)
            suspend fun click(index: Int, rows: IntRange) = withTimeout(5000) {
                while (terminal.preview.value == null) {
                    delay(40)
                    SwingUtilities.invokeAndWait {
                        val g = frame.createGraphics()
                        try { panel.paint(g) } finally { g.dispose() }
                        for (y in rows step 4) {
                            val green = (40..270 step 3).firstOrNull { (frame.getRGB(it, y) and 0xffffff) == 0x00ff00 }
                                ?: continue
                            assertTrue(green > 60)
                            for (type in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED))
                                panel.dispatchEvent(MouseEvent(panel, type, 0, 0, green + 2, y, 1, false, MouseEvent.BUTTON1))
                            break
                        }
                    }
                }
                assertEquals(ids[index], terminal.preview.value?.id)
                assertContentEquals(png, terminal.preview.value?.bytes)
                terminal.dismissPreview()
            }
            click(0, 60..120)
            val hide = remove.replace("d=I", "d=i")
            fun move(row: Int, number: String) = "$esc[$row;9H" + hide.replace("49408", number) +
                esc + "_Ga=p,i=$number,c=12,r=6,C=1,q=2;" + esc + "\\"
            val update = host.filter((move(9, "49408") + move(18, "49409")).toByteArray())
            mirror.feed(update)
            frames.send(update)
            // Confirm the live display moved before allowing the second PNG read to finish.
            click(0, 190..240)
            delayed.complete(Unit)
            click(1, 350..490)
            mirror.feed(host.filter(remove.toByteArray()))
            val remaining = mirror.render(100_000).decodeToString()
            assertFalse(ids.first() in remaining)
            assertContains(remaining, ids.last())
            mirror.feed(host.filter(remove.replace("49408", "49409").toByteArray()))
            assertFalse(PictureRef.TAG in mirror.render(100_000).decodeToString())
            mirror.feed(host.filter(transfer.toByteArray()))
            mirror.feed("$esc[?1049l".toByteArray())
            assertFalse(PictureRef.TAG in mirror.render(100_000).decodeToString())
            terminal.dismissPreview()
            assertNull(terminal.preview.value)
        } finally {
            SwingUtilities.invokeAndWait { window.dispose(); terminal.dispose() }
        }
    }
}
