package app.ultima.server

import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import java.util.Base64
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.runBlocking

/** Relay rules for emulator screens (ADR-039, protocol 3) with an in-memory device list. */
class ScreenRelayTest {
    private val devices = mutableMapOf<Principal, String>()
    private var clock = 1_000_000L
    private val relay =
        TerminalRelay({ clock }) { caller ->
            if (caller !in devices) throw ApiFailure(401, "device_revoked", "revoked")
            devices
                .filterKeys { it.accountId == caller.accountId }
                .entries
                .associate { it.key.deviceId.toString() to it.value }
        }

    private fun device(account: UUID, name: String) =
        Principal(account, UUID.randomUUID(), name).also { devices[it] = name }

    private val Principal.id
        get() = deviceId.toString()

    private suspend fun join(principal: Principal, protocol: Int = TERMINAL_PROTOCOL_SCREENS) =
        relay.connect(principal, protocol).also { it.frames() }

    private fun TerminalConnection.frames(): List<TerminalFrame> =
        generateSequence { outbound.tryReceive().getOrNull() }.toList()

    private fun TerminalConnection.videos(): List<ScreenVideoFrame> =
        generateSequence { video.tryReceive().getOrNull() }.map { assertNotNull(decodeScreenVideoFrame(it)) }.toList()

    private val screen = "emulator-5554"

    private fun frame(sequence: Long, key: Boolean = false, size: Int = 100, of: String = screen, from: String = "") =
        ScreenVideoFrame(from, of, sequence, key, ByteArray(size) { 7 }).encode()

    private fun offer(recipients: List<String>, control: Boolean = false) =
        ScreenPublish(screen, "Pixel_10_Pro", 1080, 2400, recipients, control)

    @Test
    fun aScreenIsShownOnlyToNamedRecipientsThatKnowScreens() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val tablet = device(account, "Tablet")
        val older = device(account, "Older")
        val stranger = device(UUID.randomUUID(), "Other")
        val s = join(source)
        val l = join(laptop)
        val t = join(tablet)
        val o = join(older, TERMINAL_PROTOCOL_INPUT)
        val x = join(stranger)

        // Self, a device of another account and an unknown device are not valid recipients.
        for (bad in listOf(source.id, stranger.id, UUID.randomUUID().toString())) {
            relay.handle(s, offer(listOf(laptop.id, bad)))
            assertEquals(listOf<TerminalFrame>(Failure("forbidden")), s.frames())
        }
        relay.handle(s, offer(listOf(laptop.id, older.id)))
        val listed = ScreenSource(source.id, "Desktop", screen, "Pixel_10_Pro", 1080, 2400)
        assertEquals(listOf<TerminalFrame>(Directory(emptyList(), listOf(listed))), l.frames())
        // Not named, and named but too old to know screens: neither is told of it.
        assertEquals(listOf<TerminalFrame>(Directory(emptyList())), t.frames())
        assertEquals(listOf<TerminalFrame>(Directory(emptyList())), o.frames())
        assertTrue(x.frames().isEmpty())

        for (other in listOf(t, o, x)) {
            relay.handle(other, ScreenAttach(source.id, screen))
            assertEquals(listOf<TerminalFrame>(Failure("forbidden")), other.frames())
        }
        relay.handle(l, ScreenAttach(source.id, screen))
        assertEquals(listOf(Directory(emptyList()), ScreenViewerAttached(screen, laptop.id)), s.frames())

        // A device of an older protocol can offer no screen, send no video and no screen input.
        relay.handle(o, ScreenPublish(screen, "Old", 100, 100, listOf(laptop.id)))
        relay.handleVideo(o, frame(1, key = true))
        relay.handle(o, ScreenInput(source.id, screen, "key", key = "home"))
        assertEquals(List(3) { Failure("invalid_frame") }, o.frames())
        assertTrue(l.videos().isEmpty())

        // Shapes that are not a screen are refused.
        for (bad in
            listOf(
                ScreenPublish("", "x", 100, 100, listOf(laptop.id)),
                ScreenPublish("s", "", 100, 100, listOf(laptop.id)),
                ScreenPublish("s", "x", 0, 100, listOf(laptop.id)),
                ScreenPublish("s", "x", 100, 100_000, listOf(laptop.id)),
                ScreenPublish("s", "x", 100, 100, emptyList()),
                ScreenPublish("s", "x", 100, 100, listOf(laptop.id, laptop.id)),
            )) {
            relay.handle(s, bad)
            assertEquals(listOf<TerminalFrame>(Failure("invalid_frame")), s.frames(), bad.toString())
        }
        // At most two screens from one device.
        relay.handle(s, ScreenPublish("emulator-5556", "Second", 100, 100, listOf(laptop.id)))
        relay.handle(s, ScreenPublish("emulator-5558", "Third", 100, 100, listOf(laptop.id)))
        assertEquals(Failure("limit_exceeded"), s.frames().last())
    }

    @Test
    fun videoGoesOnlyToViewersThatCanUseItAndASlowOneWaitsForAKeyFrame() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val fast = device(account, "Fast")
        val slow = device(account, "Slow")
        val s = join(source)
        val a = join(fast)
        val b = join(slow)
        relay.handle(s, offer(listOf(fast.id, slow.id)))
        // Nobody watches: video is taken and goes nowhere.
        relay.handleVideo(s, frame(1, key = true))
        relay.handle(a, ScreenAttach(source.id, screen))
        listOf(s, a, b).forEach { it.frames() }

        // A newcomer can use nothing before a key frame.
        relay.handleVideo(s, frame(2))
        assertTrue(a.videos().isEmpty())
        relay.handleVideo(s, frame(3, key = true))
        relay.handleVideo(s, frame(4))
        val got = a.videos()
        assertEquals(listOf(3L to true, 4L to false), got.map { it.sequence to it.keyFrame })
        // The relay names the source; a viewer cannot be told a false one by a source.
        assertTrue(got.all { it.sourceDeviceId == source.id && it.screenId == screen && it.data.size == 100 })
        relay.handleVideo(s, frame(5, from = fast.id))
        assertEquals(listOf<TerminalFrame>(Failure("invalid_frame")), s.frames())

        // A viewer that only watches cannot send video, and a frame for a screen nobody offers is dropped.
        relay.handleVideo(a, frame(6, key = true))
        relay.handleVideo(s, frame(7, key = true, of = "emulator-9999"))
        assertTrue(a.videos().isEmpty() && b.videos().isEmpty())

        // The second viewer joins and stops reading; the first keeps receiving every frame in order.
        relay.handle(b, ScreenAttach(source.id, screen))
        assertEquals(listOf<TerminalFrame>(ScreenViewerAttached(screen, slow.id)), s.frames())
        // Hearing of the newcomer counts as being asked; a second passes before the next request.
        clock += 1_000
        relay.handleVideo(s, frame(10, key = true))
        val received = mutableListOf<Long>()
        received += a.videos().map { it.sequence }
        for (index in 11L..80L) {
            relay.handleVideo(s, frame(index))
            received += a.videos().map { it.sequence }
        }
        assertEquals((10L..80L).toList(), received)
        // The slow one's queue overflowed: what waited was dropped, and the source was asked for a
        // key frame once, not for every frame that followed.
        assertEquals(listOf<TerminalFrame>(ScreenKeyRequest(screen)), s.frames())
        assertTrue(b.videos().size < 30)
        relay.handleVideo(s, frame(81))
        assertTrue(b.videos().isEmpty(), "nothing before the next key frame")
        relay.handleVideo(s, frame(82, key = true))
        relay.handleVideo(s, frame(83))
        assertEquals(listOf(82L, 83L), b.videos().map { it.sequence })
        // Its terminal frames were never touched by the video: the stream is still there.
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(slow.id)))
        assertTrue(b.frames().any { it is Directory })

        // A viewer that could not decode asks for a key frame; it is passed on at most once a second.
        a.videos()
        s.frames()
        clock += 2_000
        relay.handle(a, ScreenKeyRequest(screen, source.id))
        relay.handle(a, ScreenKeyRequest(screen, source.id))
        assertEquals(listOf<TerminalFrame>(ScreenKeyRequest(screen)), s.frames().filterIsInstance<ScreenKeyRequest>())
        relay.handleVideo(s, frame(84))
        assertTrue(a.videos().isEmpty(), "the viewer that asked waits for the key frame too")
        // A device that does not watch cannot make the source restart its recording.
        val idle = join(device(account, "Idle"))
        clock += 2_000
        relay.handle(idle, ScreenKeyRequest(screen, source.id))
        assertTrue(s.frames().none { it is ScreenKeyRequest })
    }

    @Test
    fun aSourceCannotFloodItsViewers() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val s = join(source)
        val l = join(laptop)
        relay.handle(s, offer(listOf(laptop.id)))
        relay.handle(l, ScreenAttach(source.id, screen))
        listOf(s, l).forEach { it.frames() }
        // Frames over the size limit are not frames at all.
        relay.handleVideo(s, frame(1, key = true, size = SCREEN_VIDEO_MAX_BYTES + 1))
        relay.handleVideo(s, ByteArray(5))
        assertEquals(List(2) { Failure("invalid_frame") }, s.frames())
        // More than the allowed bytes in one second: the rest is dropped and the viewer must start again.
        relay.handleVideo(s, frame(2, key = true, size = SCREEN_VIDEO_MAX_BYTES))
        repeat(SCREEN_VIDEO_BYTES_PER_SECOND / SCREEN_VIDEO_MAX_BYTES) { relay.handleVideo(s, frame(3L + it, size = SCREEN_VIDEO_MAX_BYTES)) }
        assertEquals(Failure("limit_exceeded"), s.frames().last())
        val before = l.videos().size
        relay.handleVideo(s, frame(50, size = 10))
        assertEquals(0, l.videos().size, "after a dropped frame only a key frame is of use")
        assertTrue(before >= 4)
        clock += 1_000
        relay.handleVideo(s, frame(51, key = true, size = 10))
        assertEquals(listOf(51L), l.videos().map { it.sequence })
    }

    @Test
    fun inputReachesTheSourceOnlyFromAWatchingRecipientWhileControlIsAllowed() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val tablet = device(account, "Tablet")
        val s = join(source)
        val l = join(laptop)
        val t = join(tablet)
        val tap = ScreenInput(source.id, screen, "touch", phase = "down", x = 0.5f, y = 0.25f)
        fun passed() = s.frames().filterIsInstance<ScreenInput>()

        relay.handle(s, offer(listOf(laptop.id)))
        relay.handle(l, ScreenAttach(source.id, screen))
        listOf(s, l, t).forEach { it.frames() }
        // Watching alone is not control.
        relay.handle(l, tap)
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), l.frames())
        assertTrue(passed().isEmpty())
        assertFalse((relay.connect(laptop, TERMINAL_PROTOCOL_SCREENS).frames().last() as Directory).screens.single().control)
        val again = relay.connect(laptop, TERMINAL_PROTOCOL_SCREENS).also { it.frames() }

        relay.handle(s, offer(listOf(laptop.id), control = true))
        assertTrue((again.frames().last() as Directory).screens.single().control)
        t.frames()
        // Allowed, but not watching: refused. Not a recipient: refused.
        relay.handle(again, tap)
        relay.handle(t, tap)
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), again.frames())
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), t.frames())
        s.frames()

        relay.handle(again, ScreenAttach(source.id, screen))
        relay.handle(again, tap)
        relay.handle(again, ScreenInput(source.id, screen, "key", key = "home"))
        relay.handle(again, ScreenInput(source.id, screen, "text", text = "hello; reboot"))
        // The relay names the device that sent it; the viewer's own word is not taken.
        relay.handle(again, tap.copy(viewerDeviceId = tablet.id))
        assertEquals(
            listOf(
                tap.copy(viewerDeviceId = laptop.id),
                ScreenInput(source.id, screen, "key", key = "home", viewerDeviceId = laptop.id),
                ScreenInput(source.id, screen, "text", text = "hello; reboot", viewerDeviceId = laptop.id),
                tap.copy(viewerDeviceId = laptop.id),
            ),
            passed(),
        )
        // The wheel passes like a touch, with only its own fields.
        relay.handle(again, ScreenInput(source.id, screen, "scroll", x = 0.5f, y = 0.5f, dy = 1f, text = "rides along", key = "home"))
        assertEquals(
            listOf(ScreenInput(source.id, screen, "scroll", x = 0.5f, y = 0.5f, dy = 1f, viewerDeviceId = laptop.id)),
            passed(),
        )
        // What no screen could carry out never reaches the source.
        for (bad in
            listOf(
                tap.copy(x = 1.5f),
                tap.copy(y = Float.NaN),
                tap.copy(phase = "hover"),
                ScreenInput(source.id, screen, "key", key = "format"),
                ScreenInput(source.id, screen, "text", text = ""),
                ScreenInput(source.id, screen, "text", text = "x".repeat(SCREEN_TEXT_MAX_CHARS + 1)),
                ScreenInput(source.id, screen, "shell", text = "reboot"),
            )) {
            relay.handle(again, bad)
            assertEquals(listOf<TerminalFrame>(Failure("invalid_frame")), again.frames(), bad.toString())
        }
        assertTrue(passed().isEmpty())

        // More events in a second than a hand can make are refused; the next second is served again.
        // Read as they arrive, as the source's socket does; unread they would fill its queue.
        var arrived = 0
        repeat(SCREEN_INPUT_EVENTS_PER_SECOND - 5) {
            relay.handle(again, tap)
            arrived += passed().size
        }
        assertEquals(SCREEN_INPUT_EVENTS_PER_SECOND - 5, arrived)
        relay.handle(again, tap)
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), again.frames())
        clock += 1_000
        relay.handle(again, tap)
        assertEquals(1, passed().size)

        // Control is switched off: at once nothing more passes, while watching goes on.
        relay.handle(s, offer(listOf(laptop.id)))
        s.frames()
        relay.handle(again, tap)
        assertTrue(passed().isEmpty())
        relay.handleVideo(s, frame(1, key = true))
        assertEquals(1, again.videos().size)
    }

    @Test
    fun revocationWithdrawalAndDisconnectEndWatchingAtOnce() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val tablet = device(account, "Tablet")
        val s = join(source)
        val l = join(laptop)
        val t = join(tablet)
        relay.handle(s, offer(listOf(laptop.id, tablet.id), control = true))
        relay.handle(l, ScreenAttach(source.id, screen))
        relay.handle(t, ScreenAttach(source.id, screen))
        listOf(s, l, t).forEach { it.frames() }

        // A revoked device: its stream ends, the source is told it left, and it is no recipient any more.
        devices.remove(tablet)
        relay.drop(tablet.id)
        assertTrue(t.outbound.isClosedForSend && t.video.isClosedForSend)
        assertEquals(listOf<TerminalFrame>(ScreenViewerDetached(screen, tablet.id)), s.frames().filterIsInstance<ScreenViewerDetached>())
        relay.handleVideo(s, frame(1, key = true))
        assertEquals(1, l.videos().size)

        // The source narrows the offer: a viewer that is no longer named is told and gets nothing more.
        val other = device(account, "Other")
        val o = join(other)
        relay.handle(s, offer(listOf(other.id), control = true))
        assertTrue(ScreenClosed(source.id, screen, "access_removed") in l.frames())
        assertTrue(ScreenViewerDetached(screen, laptop.id) in s.frames())
        relay.handleVideo(s, frame(2, key = true))
        assertTrue(l.videos().isEmpty())
        relay.handle(l, ScreenInput(source.id, screen, "key", key = "home"))
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), l.frames())

        // Leaving by itself, withdrawing the offer, and the source going away.
        relay.handle(o, ScreenAttach(source.id, screen))
        relay.handle(o, ScreenDetach(source.id, screen))
        assertEquals(
            listOf(ScreenViewerAttached(screen, other.id), ScreenViewerDetached(screen, other.id)),
            s.frames().filter { it is ScreenViewerAttached || it is ScreenViewerDetached },
        )
        relay.handle(o, ScreenAttach(source.id, screen))
        relay.handle(s, ScreenUnpublish(screen))
        val told = o.frames()
        assertTrue(ScreenClosed(source.id, screen, "unpublished") in told)
        assertEquals(Directory(emptyList()), told.last())

        relay.handle(s, offer(listOf(other.id)))
        relay.handle(o, ScreenAttach(source.id, screen))
        o.frames()
        relay.disconnect(s)
        val after = o.frames()
        assertTrue(ScreenClosed(source.id, screen, "source_offline") in after)
        assertEquals(Directory(emptyList()), after.last())
    }

    @Test
    fun aKeyFrameAskedForTooSoonIsAskedForLaterAndARepeatedAttachOnlyAsks() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val first = device(account, "First")
        val second = device(account, "Second")
        val s = join(source)
        val a = join(first)
        val b = join(second)
        relay.handle(s, offer(listOf(first.id, second.id)))
        relay.handle(a, ScreenAttach(source.id, screen))
        relay.handleVideo(s, frame(1, key = true))
        listOf(s, a, b).forEach { it.frames() }
        a.videos()

        // The first asks for a key frame; the request goes out.
        clock += 1_000
        relay.handle(a, ScreenKeyRequest(screen, source.id))
        assertEquals(listOf<TerminalFrame>(ScreenKeyRequest(screen)), s.frames())
        // Within the same second it is not passed on again, and the viewer keeps waiting ...
        relay.handleVideo(s, frame(2))
        relay.handleVideo(s, frame(3))
        assertTrue(s.frames().isEmpty() && a.videos().isEmpty())
        // ... but once the second is over, the next frame it cannot use asks again by itself.
        clock += 1_000
        relay.handleVideo(s, frame(4))
        assertEquals(listOf<TerminalFrame>(ScreenKeyRequest(screen)), s.frames())
        relay.handleVideo(s, frame(5, key = true))
        assertEquals(listOf(5L), a.videos().map { it.sequence })

        // Attaching again while watching is a way to ask, not a way around the limit.
        clock += 1_000
        repeat(5) { relay.handle(a, ScreenAttach(source.id, screen)) }
        assertEquals(listOf<TerminalFrame>(ScreenKeyRequest(screen)), s.frames())
    }

    @Test
    fun aViewerThatKeepsFallingBehindIsToldToLeaveAndASourceWithAFullQueueIsDropped() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val slow = device(account, "Slow")
        val fine = device(account, "Fine")
        val s = join(source)
        val a = join(slow)
        val b = join(fine)
        relay.handle(s, offer(listOf(slow.id, fine.id)))
        relay.handle(a, ScreenAttach(source.id, screen))
        relay.handle(b, ScreenAttach(source.id, screen))
        listOf(s, a, b).forEach { it.frames() }
        // The slow one never reads. Every key frame fills its queue again until it overflows.
        var sequence = 0L
        var closed = false
        while (!closed && sequence < 2_000) {
            sequence++
            relay.handleVideo(s, frame(sequence, key = sequence % 40 == 1L))
            b.videos()
            s.frames()
            clock += 30
            closed = a.frames().any { it == ScreenClosed(source.id, screen, "viewer_slow") }
        }
        assertTrue(closed, "the slow viewer was never told to leave")
        // The other one is served on, and the slow one may attach again.
        relay.handleVideo(s, frame(sequence + 1, key = true))
        assertEquals(1, b.videos().size)
        a.videos()
        relay.handle(a, ScreenAttach(source.id, screen))
        relay.handleVideo(s, frame(sequence + 2, key = true))
        assertEquals(1, a.videos().size)

        // A source that reads nothing is dropped once its queue is full; its viewers are told,
        // and nothing breaks for whoever was being served at that moment.
        var turns = 0
        while (!s.outbound.isClosedForSend && turns++ < 500) {
            relay.handle(b, ScreenDetach(source.id, screen))
            relay.handle(b, ScreenAttach(source.id, screen))
        }
        assertTrue(s.outbound.isClosedForSend)
        assertTrue(b.frames().any { it == ScreenClosed(source.id, screen, "source_offline") })
        relay.handle(b, ScreenAttach(source.id, screen))
        assertEquals(Failure("forbidden"), b.frames().last())
    }

    @Test
    fun inputCarriesOnlyTheFieldsOfItsKindAndATerminalOverflowEndsAStreamThatAlsoHasScreens() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val s = join(source)
        val l = join(laptop)
        relay.handle(s, offer(listOf(laptop.id), control = true))
        relay.handle(l, ScreenAttach(source.id, screen))
        listOf(s, l).forEach { it.frames() }
        // A key event with a text riding along: only the key is passed on.
        relay.handle(l, ScreenInput(source.id, screen, "key", key = "home", text = "x".repeat(400), x = 0.5f, phase = "down"))
        assertEquals(
            listOf<TerminalFrame>(ScreenInput(source.id, screen, "key", key = "home", viewerDeviceId = laptop.id)),
            s.frames(),
        )

        // The laptop also watches a terminal and stops reading. With only terminals it would be
        // cut off for a new snapshot; watching a screen too, its stream ends so nothing is lost
        // silently, and the source is told it left the screen.
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id)))
        relay.handle(l, Attach(source.id, "one"))
        repeat(200) {
            relay.handle(s, Output("one", it.toLong(), Base64.getEncoder().encodeToString(byteArrayOf(1))))
            s.frames().let { told -> if (told.any { it is ScreenViewerDetached }) return@repeat }
        }
        assertTrue(l.outbound.isClosedForSend)
    }
}
