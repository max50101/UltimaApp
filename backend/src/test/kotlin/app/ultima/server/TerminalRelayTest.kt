package app.ultima.server

import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import java.util.Base64
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.runBlocking

/** Relay rules with an in-memory device list; needs no database. */
class TerminalRelayTest {
    private val devices = mutableMapOf<Principal, String>()
    private val relay =
        TerminalRelay { caller ->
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

    private fun TerminalConnection.frames(): List<TerminalFrame> =
        generateSequence { outbound.tryReceive().getOrNull() }.toList()

    private fun data(bytes: Int) = Base64.getEncoder().encodeToString(ByteArray(bytes) { 'x'.code.toByte() })

    @Test
    fun onlyOtherSecureDevicesOfTheAccountSeeAnOptedInHost() = runBlocking {
        val account = UUID.randomUUID()
        val host = relay.connect(device(account, "Desktop"), TERMINAL_PROTOCOL_SECURE)
        val viewer = relay.connect(device(account, "Laptop"), TERMINAL_PROTOCOL_SECURE)
        val stranger = relay.connect(device(UUID.randomUUID(), "Other"), TERMINAL_PROTOCOL_SECURE)
        val old = relay.connect(device(account, "Old"), TERMINAL_PROTOCOL_SCREENS)
        val offer = StartExchange(host.deviceId, viewer.deviceId, UUID.randomUUID().toString(), "offer", data(96))
        listOf(host, viewer, stranger, old).forEach { it.frames() }
        relay.handle(viewer, offer)
        assertEquals(Failure("start_unavailable"), viewer.frames().single())
        relay.handle(old, StartOffer(true))
        assertEquals(Failure("invalid_frame"), old.frames().single())
        relay.handle(host, StartOffer(true, password = true))
        val directory = Directory(emptyList(), starters = listOf(TerminalStarter(host.deviceId, "Desktop", true)))
        assertEquals(directory, viewer.frames().single())
        assertEquals(directory, decodeTerminalFrame(directory.encode()))
        assertEquals(Directory(emptyList()), host.frames().single())
        assertEquals(Directory(emptyList()), old.frames().single())
        assertTrue(stranger.frames().isEmpty())
        relay.handle(stranger, offer.copy(viewerDeviceId = stranger.deviceId))
        relay.handle(stranger, offer)
        assertEquals(List<TerminalFrame>(2) { Failure("start_unavailable") }, stranger.frames())
        relay.handle(host, offer.copy(viewerDeviceId = host.deviceId))
        assertEquals(Failure("start_unavailable"), host.frames().single())
        relay.handle(host, StartOffer(false))
        assertEquals(Directory(emptyList()), viewer.frames().single())
        relay.handle(viewer, offer)
        assertEquals(Failure("start_unavailable"), viewer.frames().single())
        relay.handle(host, StartOffer(true))
        viewer.frames()
        relay.disconnect(host)
        assertEquals(Directory(emptyList()), viewer.frames().single())
        val replacement = relay.connect(host.principal, TERMINAL_PROTOCOL_SECURE)
        relay.handle(viewer, offer)
        assertEquals(Failure("start_unavailable"), viewer.frames().single())
        assertFalse(replacement.frames().any { it is StartExchange })
    }

    @Test
    fun emulatorOffersDoNotGrantShellStarts() = runBlocking {
        val account = UUID.randomUUID()
        val host = relay.connect(device(account, "PC"), TERMINAL_PROTOCOL_SECURE)
        val viewer = relay.connect(device(account, "Mac"), TERMINAL_PROTOCOL_SECURE)
        host.frames()
        viewer.frames()
        relay.handle(host, StartOffer(true, emulator = true))
        val directory = viewer.frames().filterIsInstance<Directory>().last()
        assertTrue(directory.starters.isEmpty())
        assertEquals(host.deviceId, directory.emulatorHosts.single().deviceId)
        host.frames()
        val offer = StartExchange(host.deviceId, viewer.deviceId, UUID.randomUUID().toString(), "offer", data(96))
        relay.handle(viewer, offer)
        assertEquals(Failure("start_unavailable"), viewer.frames().single())
        relay.handle(viewer, offer.copy(emulator = true))
        assertEquals(offer.copy(emulator = true), host.frames().single())
    }

    @Test
    fun resultsAreBoundToOneLivePairAndCannotStartShells() = runBlocking {
        val account = UUID.randomUUID()
        val host = relay.connect(device(account, "PC"), TERMINAL_PROTOCOL_SECURE)
        val viewer = relay.connect(device(account, "Phone"), TERMINAL_PROTOCOL_SECURE)
        val stranger = relay.connect(device(UUID.randomUUID(), "Other"), TERMINAL_PROTOCOL_SECURE)
        listOf(host, viewer, stranger).forEach { it.frames() }
        val offer = StartExchange(host.deviceId, viewer.deviceId, UUID.randomUUID().toString(), "files_offer", data(96))
        relay.handle(stranger, offer.copy(viewerDeviceId = stranger.deviceId))
        assertEquals(Failure("files_unavailable"), stranger.frames().single())
        relay.handle(viewer, offer)
        assertEquals(offer, host.frames().single())
        relay.handle(host, offer.copy(kind = "answer"))
        assertEquals(Failure("start_unavailable"), host.frames().single())
        // A terminal start policy update is independent of an ongoing file request.
        relay.handle(host, StartOffer(true))
        relay.handle(host, StartOffer(false))
        assertTrue(host.frames().all { it is Directory })
        assertTrue(viewer.frames().all { it is Directory })
        relay.handle(host, offer.copy(kind = "files_answer"))
        assertEquals("files_answer", (viewer.frames().single() as StartExchange).kind)
        relay.handle(viewer, offer.copy(kind = "files_request"))
        assertEquals("files_request", (host.frames().single() as StartExchange).kind)
        relay.handle(host, offer.copy(kind = "files_result", data = data(270001)))
        assertEquals(Failure("invalid_frame"), host.frames().single())
        val response = offer.copy(kind = "files_result", data = data(262163))
        relay.handle(host, response)
        assertEquals(response, viewer.frames().single())
        relay.handle(host, response)
        assertEquals(Failure("files_unavailable"), host.frames().single())
    }

    @Test
    fun aStartIsRateLimitedAcrossReconnectsAndOnlyTheOrderedExchangeIsRouted() = runBlocking {
        var clock = 0L
        val server = TerminalRelay({ clock }) { principal ->
            devices.filterKeys { it.accountId == principal.accountId }.mapKeys { it.key.id }
        }
        val account = UUID.randomUUID()
        val host = server.connect(device(account, "PC"), TERMINAL_PROTOCOL_SECURE)
        server.handle(host, StartOffer(true))
        val viewer = server.connect(device(account, "Mac"), TERMINAL_PROTOCOL_SECURE)
        host.frames()
        viewer.frames()
        val offer = StartExchange(host.deviceId, viewer.deviceId, UUID.randomUUID().toString(), "offer", data(96))
        assertEquals(offer, decodeTerminalFrame(offer.encode()))
        for (invalid in listOf(offer.copy(data = data(2049)), offer.copy(kind = "command"),
            offer.copy(requestId = "bad"), offer.copy(data = "!!!!"))) {
            server.handle(viewer, invalid)
            assertEquals(Failure("invalid_frame"), viewer.frames().single())
        }
        assertTrue(host.frames().isEmpty())
        server.handle(viewer, offer.copy(kind = "request"))
        assertEquals(Failure("start_unavailable"), viewer.frames().single())
        server.handle(viewer, offer)
        assertEquals(offer, host.frames().single())
        val answer = offer.copy(kind = "answer")
        server.handle(viewer, answer)
        assertEquals(Failure("start_unavailable"), viewer.frames().single())
        server.handle(host, answer.copy(requestId = UUID.randomUUID().toString()))
        assertEquals(Failure("start_unavailable"), host.frames().single())
        val current = server.connect(viewer.principal, TERMINAL_PROTOCOL_SECURE)
        current.frames()
        server.handle(host, answer)
        assertEquals(Failure("start_unavailable"), host.frames().single())
        clock = 4_999L
        server.handle(current, offer)
        assertEquals(Failure("start_busy"), current.frames().single())
        clock = 5_000L
        for (kind in listOf("offer", "answer", "request", "result")) {
            val fromViewer = kind == "offer" || kind == "request"
            val message = offer.copy(kind = kind, data = data(2048))
            server.handle(if (fromViewer) current else host, message)
            assertEquals(message, (if (fromViewer) host else current).frames().single())
        }
        server.handle(current, offer.copy(kind = "request"))
        assertEquals(Failure("start_unavailable"), current.frames().single())
        clock = 10_000L
        server.handle(current, offer)
        assertEquals(offer, host.frames().single())
        clock += 30_000L
        server.handle(host, answer)
        assertEquals(Failure("start_unavailable"), host.frames().single())
    }

    @Test
    fun keyExchangeIsBoundToTheAttachedViewerDirectionAndCurrentConnection() = runBlocking {
        val account = UUID.randomUUID()
        val s = relay.connect(device(account, "Desktop"), TERMINAL_PROTOCOL_SECURE)
        val v = relay.connect(device(account, "Laptop"), TERMINAL_PROTOCOL_SECURE, "192.0.2.1")
        val other = relay.connect(device(account, "Other"), TERMINAL_PROTOCOL_SECURE)
        relay.handle(s, Publish("one", "Terminal", 80, 24, listOf(v.deviceId, other.deviceId)))
        listOf(s, v, other).forEach { it.frames() }
        val offer = Exchange(s.deviceId, v.deviceId, "one", false, "offer", data(96))
        relay.handle(v, offer)
        assertEquals(Failure("forbidden"), v.frames().single())
        relay.handle(v, Attach(s.deviceId, "one"))
        assertIs<ViewerAttached>(s.frames().single())
        relay.handle(other, offer)
        assertEquals(Failure("forbidden"), other.frames().single())
        relay.handle(v, offer.copy(kind = "answer"))
        relay.handle(v, offer.copy(screen = true))
        relay.handle(v, offer.copy(id = "two"))
        assertEquals(List<TerminalFrame>(3) { Failure("forbidden") }, v.frames())
        for (kind in listOf("offer", "answer", "ready", "key")) {
            val fromViewer = kind == "offer" || kind == "ready"
            val message = offer.copy(kind = kind, viewerAddress = "192.0.2.77")
            relay.handle(if (fromViewer) v else s, message)
            val expected = message.copy(viewerAddress = if (kind == "ready") "192.0.2.1" else null)
            assertEquals(expected, (if (fromViewer) s else v).frames().single())
        }
        relay.handle(s, Output("one", 0, data(32)))
        relay.handle(s, Snapshot("one", v.deviceId, 0, 80, 24, data(15), counter = 0))
        relay.handle(s, Resized("one", 80, 24))
        assertEquals(3, s.frames().filterIsInstance<Failure>().size)
        assertTrue(v.frames().isEmpty())
        val replacement = relay.connect(v.principal, TERMINAL_PROTOCOL_SECURE)
        relay.handle(replacement, Attach(s.deviceId, "one"))
        s.frames()
        relay.handle(v, offer)
        relay.handle(v, Detach(s.deviceId, "one"))
        assertTrue(s.frames().isEmpty())
        relay.handle(replacement, offer)
        assertEquals(offer, s.frames().single())
    }

    @Test
    fun onlyNamedRecipientsOfTheSameAccountSeeAndAttach() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val tablet = device(account, "Tablet")
        val stranger = device(UUID.randomUUID(), "Other")
        val s = relay.connect(source)
        val l = relay.connect(laptop)
        val t = relay.connect(tablet)
        val x = relay.connect(stranger)
        assertEquals(listOf(Hello(TERMINAL_PROTOCOL), Directory(emptyList())), l.frames())
        listOf(s, t, x).forEach { it.frames() }

        // Self, a device of another account and an unknown device are not valid recipients.
        for (bad in listOf(source.id, stranger.id, UUID.randomUUID().toString())) {
            relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id, bad)))
            assertEquals(listOf<TerminalFrame>(Failure("forbidden")), s.frames())
        }
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id)))
        val listed = TerminalSource(source.id, "Desktop", "one", "Terminal 1", 80, 24)
        assertEquals(listOf<TerminalFrame>(Directory(listOf(listed))), l.frames())
        assertEquals(listOf<TerminalFrame>(Directory(emptyList())), t.frames())
        assertTrue(x.frames().isEmpty())

        relay.handle(t, Attach(source.id, "one"))
        relay.handle(x, Attach(source.id, "one"))
        assertEquals(listOf<TerminalFrame>(Failure("forbidden")), t.frames())
        assertEquals(listOf<TerminalFrame>(Failure("forbidden")), x.frames())

        relay.handle(l, Attach(source.id, "one"))
        assertEquals(
            listOf(Directory(emptyList()), ViewerAttached("one", laptop.id)),
            s.frames(),
        )
        relay.handle(s, Snapshot("one", laptop.id, 0, 80, 24, data(10)))
        relay.handle(s, Snapshot("one", tablet.id, 0, 80, 24, data(10)))
        relay.handle(s, Output("one", 10, data(3)))
        relay.handle(s, Resized("one", 100, 30))
        assertEquals(
            listOf(
                Snapshot("one", laptop.id, 0, 80, 24, data(10), source.id),
                Output("one", 10, data(3), source.id),
                Resized("one", 100, 30, source.id),
            ),
            l.frames(),
        )
        assertTrue(t.frames().isEmpty() && x.frames().isEmpty())
        // A viewer can only attach and detach; anything else it sends is refused.
        relay.handle(l, Output("one", 0, data(1)))
        relay.handle(l, ViewerAttached("one", laptop.id))
        assertEquals(listOf<TerminalFrame>(Failure("invalid_frame")), l.frames())
        assertTrue(s.frames().isEmpty())
    }

    @Test
    fun typingReachesTheSourceOnlyFromAnAttachedRecipientWhileTheSourceAllowsIt() = runBlocking {
        var clock = 1_000L
        val relay = TerminalRelay({ clock }) { caller ->
            if (caller !in devices) throw ApiFailure(401, "device_revoked", "revoked")
            devices.filterKeys { it.accountId == caller.accountId }.entries.associate { it.key.deviceId.toString() to it.value }
        }
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val tablet = device(account, "Tablet")
        val stranger = device(UUID.randomUUID(), "Other")
        val s = relay.connect(source, TERMINAL_PROTOCOL_INPUT)
        val l = relay.connect(laptop, TERMINAL_PROTOCOL_INPUT)
        val t = relay.connect(tablet, TERMINAL_PROTOCOL_INPUT)
        val x = relay.connect(stranger, TERMINAL_PROTOCOL_INPUT)
        assertEquals(Hello(TERMINAL_PROTOCOL_INPUT), l.frames().first())
        listOf(s, t, x).forEach { it.frames() }
        val keys = data(5)
        fun typed() = s.frames().filterIsInstance<Input>()

        // Shared view-only: nobody may type, the directory says so.
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id, tablet.id)))
        assertEquals(listOf<TerminalFrame>(Directory(listOf(TerminalSource(source.id, "Desktop", "one", "Terminal 1", 80, 24)))), l.frames())
        relay.handle(l, Attach(source.id, "one"))
        relay.handle(l, Input(source.id, "one", keys))
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), l.frames())
        assertTrue(typed().isEmpty())

        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id, tablet.id), input = true))
        assertEquals(
            listOf<TerminalFrame>(Directory(listOf(TerminalSource(source.id, "Desktop", "one", "Terminal 1", 80, 24, input = true)))),
            l.frames(),
        )
        t.frames()
        relay.handle(l, Input(source.id, "one", keys))
        // The relay names the typing device; whatever a viewer puts there is replaced.
        relay.handle(l, Input(source.id, "one", keys, viewerDeviceId = tablet.id))
        assertEquals(listOf(Input(source.id, "one", keys, laptop.id), Input(source.id, "one", keys, laptop.id)), typed())
        assertTrue(l.frames().isEmpty())

        // A recipient that is not attached, another account, an unknown session, the source itself.
        relay.handle(t, Input(source.id, "one", keys))
        relay.handle(x, Input(source.id, "one", keys))
        relay.handle(l, Input(source.id, "two", keys))
        relay.handle(s, Input(source.id, "one", keys))
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), t.frames())
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), x.frames())
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), l.frames())
        assertEquals(listOf(Failure("input_refused")), s.frames().filterIsInstance<Failure>())

        // Size: empty, over 4 KiB and not base64 are malformed.
        for (bad in listOf("", data(TERMINAL_INPUT_MAX_BYTES + 1), "abc"))
            relay.handle(l, Input(source.id, "one", bad))
        assertEquals(List(3) { Failure("invalid_frame") }, l.frames())

        // Rate: 64 KiB per second; the rest of that second is refused, the next second passes.
        clock += 1_000
        repeat(TERMINAL_INPUT_BYTES_PER_SECOND / TERMINAL_INPUT_MAX_BYTES) {
            relay.handle(l, Input(source.id, "one", data(TERMINAL_INPUT_MAX_BYTES)))
        }
        relay.handle(l, Input(source.id, "one", keys))
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), l.frames())
        assertEquals(TERMINAL_INPUT_BYTES_PER_SECOND / TERMINAL_INPUT_MAX_BYTES, typed().size)
        clock += 1_000
        relay.handle(l, Input(source.id, "one", keys))
        assertEquals(1, typed().size)

        // Detaching ends typing, and so does the source turning it off.
        relay.handle(l, Detach(source.id, "one"))
        relay.handle(l, Input(source.id, "one", keys))
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), l.frames())
        relay.handle(l, Attach(source.id, "one"))
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id, tablet.id)))
        l.frames()
        relay.handle(l, Input(source.id, "one", keys))
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), l.frames())
        assertTrue(typed().isEmpty())

        // Revocation of the typing device removes it as a recipient.
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id, tablet.id), input = true))
        l.frames()
        relay.drop(laptop.id)
        assertTrue(l.outbound.isClosedForSend)
        relay.handle(l, Input(source.id, "one", keys))
        assertTrue(typed().isEmpty())

        // A source that has not noticed the revocation yet turns typing off, naming the revoked
        // device. The relay refuses that and withdraws the share instead of keeping typing on.
        devices.remove(laptop)
        relay.handle(t, Attach(source.id, "one"))
        t.frames()
        s.frames()
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id, tablet.id)))
        assertEquals(listOf(Failure("forbidden")), s.frames().filterIsInstance<Failure>())
        val told = t.frames()
        assertContains(told, Closed(source.id, "one", "unpublished"))
        assertEquals(Directory(emptyList()), told.last())
        relay.handle(t, Input(source.id, "one", keys))
        assertEquals(listOf<TerminalFrame>(Failure("input_refused")), t.frames())
        assertTrue(typed().isEmpty())
    }

    @Test
    fun aProtocolOneDeviceCanNeitherAllowNorTypeNorSeeTyping() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        val old = relay.connect(source)
        val viewer = relay.connect(laptop)
        listOf(old, viewer).forEach { it.frames() }
        relay.handle(old, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id), input = true))
        assertEquals(listOf<TerminalFrame>(Failure("invalid_frame")), old.frames())
        assertTrue(viewer.frames().isEmpty())

        val newer = relay.connect(source, TERMINAL_PROTOCOL_INPUT)
        newer.frames()
        relay.handle(newer, Publish("one", "Terminal 1", 80, 24, listOf(laptop.id), input = true))
        assertEquals(
            listOf<TerminalFrame>(Directory(listOf(TerminalSource(source.id, "Desktop", "one", "Terminal 1", 80, 24)))),
            viewer.frames(),
        )
        relay.handle(viewer, Attach(source.id, "one"))
        relay.handle(viewer, Input(source.id, "one", data(5)))
        assertEquals(listOf<TerminalFrame>(Failure("invalid_frame")), viewer.frames())
        assertTrue(newer.frames().none { it is Input })
    }

    @Test
    fun limitsRejectOneRequestWithoutDisturbingOtherSessions() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val viewers = List(TERMINAL_MAX_VIEWERS + 1) { device(account, "Viewer $it") }
        val s = relay.connect(source)
        val v = viewers.map { relay.connect(it) }
        repeat(TERMINAL_MAX_PUBLISHED) {
            relay.handle(s, Publish("s$it", "Terminal $it", 80, 24, viewers.map { d -> d.id }))
        }
        s.frames()
        relay.handle(s, Publish("extra", "Terminal 7", 80, 24, listOf(viewers[0].id)))
        relay.handle(s, Publish("s0", "", 80, 24, listOf(viewers[0].id)))
        relay.handle(s, Publish("s0", "Terminal 0", 0, 24, listOf(viewers[0].id)))
        relay.handle(s, Output("s0", 0, data(TERMINAL_OUTPUT_MAX_BYTES + 1)))
        relay.handle(s, Snapshot("s0", viewers[0].id, 0, 80, 24, data(TERMINAL_SNAPSHOT_MAX_BYTES + 3)))
        assertEquals(
            listOf("limit_exceeded", "invalid_frame", "invalid_frame", "limit_exceeded", "limit_exceeded"),
            s.frames().map { (it as Failure).code },
        )
        v.forEach { it.frames() }
        v.forEach { relay.handle(it, Attach(source.id, "s0")) }
        assertEquals(listOf<TerminalFrame>(Failure("limit_exceeded")), v.last().frames())
        assertEquals(TERMINAL_MAX_VIEWERS, s.frames().count { it is ViewerAttached })
        // The existing sessions and viewers still work.
        relay.handle(s, Output("s0", 0, data(TERMINAL_OUTPUT_MAX_BYTES)))
        assertEquals(1, v.first().frames().size)
        assertTrue(v.last().frames().isEmpty())
    }

    @Test
    fun aViewerThatStopsReadingIsCutOffWhileAnotherKeepsReceivingInOrder() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val slow = device(account, "Slow")
        val fast = device(account, "Fast")
        val s = relay.connect(source)
        val a = relay.connect(slow)
        val b = relay.connect(fast)
        relay.handle(s, Publish("one", "Terminal 1", 80, 24, listOf(slow.id, fast.id)))
        relay.handle(a, Attach(source.id, "one"))
        relay.handle(b, Attach(source.id, "one"))
        listOf(s, a, b).forEach { it.frames() }
        val received = mutableListOf<Long>()
        repeat(200) { index ->
            relay.handle(s, Output("one", index.toLong(), data(1)))
            received += b.frames().map { (it as Output).seq }
        }
        assertEquals(List(200) { it.toLong() }, received)
        assertEquals(listOf<TerminalFrame>(Resync(source.id, "one")), a.frames())
        assertEquals(listOf<TerminalFrame>(ViewerDetached("one", slow.id)), s.frames())
        // After attaching again the slow viewer is served again.
        relay.handle(a, Attach(source.id, "one"))
        relay.handle(s, Output("one", 200, data(1)))
        assertEquals(listOf<TerminalFrame>(Output("one", 200, data(1), source.id)), a.frames())
    }

    @Test
    fun revocationUnpublishAndDisconnectEndViewingAtOnce() = runBlocking {
        val account = UUID.randomUUID()
        val source = device(account, "Desktop")
        val laptop = device(account, "Laptop")
        var s = relay.connect(source)
        var l = relay.connect(laptop)
        suspend fun share(id: String) {
            relay.handle(s, Publish(id, "Terminal", 80, 24, listOf(laptop.id)))
            relay.handle(l, Attach(source.id, id))
            s.frames()
            l.frames()
        }
        share("one")
        relay.handle(s, Unpublish("one"))
        assertEquals(
            listOf(Closed(source.id, "one", "unpublished"), Directory(emptyList())),
            l.frames(),
        )

        // Narrowing the recipients removes a viewer that is no longer named.
        val tablet = device(account, "Tablet")
        share("two")
        relay.handle(s, Publish("two", "Terminal", 80, 24, listOf(tablet.id)))
        assertEquals(
            listOf(Closed(source.id, "two", "access_removed"), Directory(emptyList())),
            l.frames(),
        )
        relay.handle(l, Attach(source.id, "two"))
        assertEquals(listOf<TerminalFrame>(Failure("forbidden")), l.frames())

        // The revoked viewer's stream ends and the source is told.
        share("three")
        devices.remove(laptop)
        relay.drop(laptop.id)
        assertTrue(l.outbound.isClosedForSend)
        assertContains(s.frames(), ViewerDetached("three", laptop.id))
        relay.handle(s, Publish("three", "Terminal", 80, 24, listOf(laptop.id)))
        // Refused, and the share is withdrawn rather than kept in its old state.
        assertEquals(listOf(Failure("forbidden")), s.frames().filterIsInstance<Failure>())

        // The source going away, by disconnect or by the periodic revalidation, closes its sessions.
        val viewer = device(account, "Viewer")
        l = relay.connect(viewer)
        relay.handle(s, Publish("four", "Terminal", 80, 24, listOf(viewer.id)))
        relay.handle(l, Attach(source.id, "four"))
        l.frames()
        devices.remove(source)
        relay.revalidate()
        assertTrue(s.outbound.isClosedForSend)
        assertEquals(
            listOf(Closed(source.id, "four", "source_offline"), Directory(emptyList())),
            l.frames(),
        )
        assertEquals(401, assertFailsWith<ApiFailure> { relay.connect(source) }.status)

        // A second stream from one device replaces the first without disturbing the new one.
        val again = device(account, "Desktop again")
        s = relay.connect(again)
        val replacement = relay.connect(again)
        assertTrue(s.outbound.isClosedForSend)
        relay.disconnect(s)
        relay.handle(replacement, Publish("five", "Terminal", 80, 24, listOf(viewer.id)))
        assertEquals(1, l.frames().filterIsInstance<Directory>().last().sources.size)
    }
}
