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
}
