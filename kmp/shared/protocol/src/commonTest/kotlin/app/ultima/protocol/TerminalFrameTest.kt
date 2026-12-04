package app.ultima.protocol

import app.ultima.protocol.TerminalFrame.*
import kotlin.test.*

class TerminalFrameTest {
    @Test
    fun everyFrameSurvivesEncodingAndDecoding() {
        val frames =
            listOf(
                ClientHello(TERMINAL_PROTOCOL),
                Hello(TERMINAL_PROTOCOL),
                Directory(listOf(TerminalSource("d1", "Desktop", "s1", "Terminal 1", 80, 24, input = true))),
                Publish("s1", "Terminal 1", 80, 24, listOf("d2"), input = true),
                Unpublish("s1"),
                Output("s1", 42, "aGk=", "d1"),
                Snapshot("s1", "d2", 0, 80, 24, "aGk=", "d1"),
                Resized("s1", 100, 30, "d1"),
                Input("d1", "s1", "bHM=", "d2"),
                Attach("d1", "s1"),
                Detach("d1", "s1"),
                ViewerAttached("s1", "d2"),
                ViewerDetached("s1", "d2"),
                Resync("d1", "s1"),
                Closed("d1", "s1", "unpublished"),
                Failure("forbidden"),
                ScreenPublish("emulator-5554", "Pixel", 1080, 2400, listOf("d2"), control = true),
                ScreenUnpublish("emulator-5554"),
                ScreenAttach("d1", "emulator-5554"),
                ScreenDetach("d1", "emulator-5554"),
                ScreenViewerAttached("emulator-5554", "d2"),
                ScreenViewerDetached("emulator-5554", "d2"),
                ScreenKeyRequest("emulator-5554", "d1"),
                ScreenInput("d1", "emulator-5554", "touch", phase = "down", x = 0.5f, y = 0.25f, viewerDeviceId = "d2"),
                ScreenClosed("d1", "emulator-5554", "unpublished"),
            )
        assertEquals(frames, frames.map { decodeTerminalFrame(it.encode()) })
        assertEquals(frames.size, frames.map { it::class }.toSet().size)
    }

    @Test
    fun unknownOrMalformedFramesAreRejectedAndNewFieldsAreTolerated() {
        assertFails { decodeTerminalFrame("""{"type":"input","sessionId":"s1","data":"bHM="}""") }
        assertFails { decodeTerminalFrame("""{"sessionId":"s1"}""") }
        assertFails { decodeTerminalFrame("not json") }
        // A protocol 1 peer sends no typing flag: it means view-only.
        assertEquals(
            Publish("s1", "Terminal 1", 80, 24, listOf("d2")),
            decodeTerminalFrame("""{"type":"publish","sessionId":"s1","title":"Terminal 1","cols":80,"rows":24,"recipients":["d2"]}"""),
        )
        assertEquals(
            Unpublish("s1"),
            decodeTerminalFrame("""{"type":"unpublish","sessionId":"s1","later":true}"""),
        )
    }

    @Test
    fun payloadSizeIsKnownWithoutDecoding() {
        assertEquals(0, terminalPayloadBytes(""))
        assertEquals(2, terminalPayloadBytes("aGk="))
        assertEquals(1, terminalPayloadBytes("aA=="))
        assertEquals(3, terminalPayloadBytes("YWJj"))
        assertEquals(-1, terminalPayloadBytes("abc"))
    }

    @Test
    fun aDirectoryWithScreensIsReadByAnOlderPeerAndOneWithoutByANewer() {
        val screens = listOf(ScreenSource("d1", "Desktop", "emulator-5554", "Pixel", 1080, 2400, control = true))
        val text = Directory(emptyList(), screens).encode()
        assertEquals(Directory(emptyList(), screens), decodeTerminalFrame(text))
        // What a protocol 2 relay sends has no screens at all.
        assertEquals(Directory(emptyList()), decodeTerminalFrame("""{"type":"directory","sources":[]}"""))
    }

    @Test
    fun aVideoFrameSurvivesItsBinaryFormAndAnythingElseIsRefused() {
        val data = ByteArray(1000) { (it * 7).toByte() }
        for (source in listOf("", "0b5e8a52-55a5-4f0c-9b0e-3c1a7a6f2f11"))
            for (key in listOf(true, false)) {
                val frame = ScreenVideoFrame(source, "emulator-5554", 123_456_789_012L, key, data)
                val read = assertNotNull(decodeScreenVideoFrame(frame.encode()))
                assertEquals(listOf(source, "emulator-5554", 123_456_789_012L, key), listOf(read.sourceDeviceId, read.screenId, read.sequence, read.keyFrame))
                assertContentEquals(data, read.data)
            }
        val good = ScreenVideoFrame("", "emulator-5554", 1, true, data).encode()
        // Too short, another kind, unknown flags, no data, a length that points past the end.
        assertNull(decodeScreenVideoFrame(ByteArray(0)))
        assertNull(decodeScreenVideoFrame(good.copyOf(11)))
        assertNull(decodeScreenVideoFrame(good.copyOf().also { it[0] = 2 }))
        assertNull(decodeScreenVideoFrame(good.copyOf().also { it[1] = 4 }))
        assertNull(decodeScreenVideoFrame(good.copyOf(12 + "emulator-5554".length)))
        assertNull(decodeScreenVideoFrame(good.copyOf().also { it[10] = 200.toByte() }))
        assertNull(decodeScreenVideoFrame(good.copyOf().also { it[11] = 0 }))
        // A negative number, a name that is not text, data over the limit.
        assertNull(decodeScreenVideoFrame(good.copyOf().also { it[2] = 0x80.toByte() }))
        assertNull(decodeScreenVideoFrame(good.copyOf().also { it[12] = 0xff.toByte() }))
        assertNull(decodeScreenVideoFrame(ScreenVideoFrame("", "s", 1, true, ByteArray(SCREEN_VIDEO_MAX_BYTES + 1)).encode()))
        assertNotNull(decodeScreenVideoFrame(ScreenVideoFrame("", "s", 1, true, ByteArray(SCREEN_VIDEO_MAX_BYTES)).encode()))
    }

    @Test
    fun screenInputIsWellFormedOnlyForWhatAScreenCanCarryOut() {
        fun touch(phase: String, x: Float, y: Float) = ScreenInput("d1", "s", "touch", phase = phase, x = x, y = y)
        assertTrue(SCREEN_TOUCH_PHASES.all { touch(it, 0f, 1f).wellFormed() })
        assertTrue(SCREEN_KEYS.all { ScreenInput("d1", "s", "key", key = it).wellFormed() })
        assertTrue(ScreenInput("d1", "s", "text", text = "a").wellFormed())
        assertTrue(ScreenInput("d1", "s", "scroll", x = 0.5f, y = 0.5f, dy = 1f).wellFormed())
        assertFalse(ScreenInput("d1", "s", "scroll", x = 0.5f, y = 0.5f).wellFormed())
        assertFalse(ScreenInput("d1", "s", "scroll", x = 0.5f, y = 0.5f, dy = Float.NaN).wellFormed())
        assertFalse(ScreenInput("d1", "s", "scroll", x = 2f, y = 0.5f, dy = 1f).wellFormed())
        assertFalse(ScreenInput("d1", "s", "scroll", x = 0.5f, y = 0.5f, dx = SCREEN_SCROLL_MAX + 1).wellFormed())
        // A frame written before the wheel existed reads as before.
        assertEquals(
            ScreenInput("d1", "s", "key", key = "home"),
            decodeTerminalFrame("""{"type":"screen_input","sourceDeviceId":"d1","screenId":"s","kind":"key","key":"home"}"""),
        )
        for (bad in
            listOf(
                touch("hover", 0f, 0f), touch("down", -0.1f, 0f), touch("down", 0f, 1.1f),
                touch("down", Float.NaN, 0f), touch("down", 0f, Float.POSITIVE_INFINITY),
                ScreenInput("d1", "s", "key", key = "reboot"), ScreenInput("d1", "s", "key"),
                ScreenInput("d1", "s", "text"), ScreenInput("d1", "s", "text", text = "x".repeat(SCREEN_TEXT_MAX_CHARS + 1)),
                ScreenInput("d1", "s", "shell", text = "id"), ScreenInput("d1", "s", ""),
            ))
            assertFalse(bad.wellFormed(), bad.toString())
    }
}
