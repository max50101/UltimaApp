package app.ultima.data

import app.ultima.domain.DeviceKeySet
import app.ultima.domain.LinkedAccount
import app.ultima.domain.ServerConnection
import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Drive the protocol with real keys, including messages a dishonest relay could send. */
class SecureRelayTest {
    @Test
    fun resizeAndRightClickAreScopedAndBounded() {
        source.outgoing(publish)
        attach(one)
        val size = SecureRelay.Size(40, 20)
        val frame = assertNotNull(viewer.resize(host.id, "shell", size)).copy(viewerDeviceId = one.id)
        assertNull(source.receive(frame))
        assertNull(source.incomingResize(frame.copy(viewerDeviceId = two.id)))
        assertEquals(size, source.incomingResize(frame))
        assertNull(source.incomingResize(frame))
        assertEquals("eA==", assertIs<Input>(source.receive(input())).data)
        assertFailsWith<IllegalArgumentException> { SecureRelay.Size(0, 20) }
        assertFailsWith<IllegalArgumentException> { SecureRelay.Size(40, 501) }
        val delayed = assertNotNull(viewer.resize(host.id, "shell", size)).copy(viewerDeviceId = one.id)
        source.outgoing(publish.copy(input = false))
        assertNull(source.incomingResize(delayed))
        val click = ScreenInput("device", "app-test", "right_click", x = .5f, y = .4f)
        assertTrue(click.wellFormed())
        assertEquals(click, click.toEvent()?.toFrame("device", "app-test"))
        assertFalse(click.copy(screenId = "emulator-5554").wellFormed())
        assertFalse(click.copy(x = Float.NaN).wellFormed())
    }

    private val crypto = JdkDeviceCrypto()
    private val accountId = UUID.randomUUID().toString()

    private inner class Device {
        val id = UUID.randomUUID().toString()
        private val signing = crypto.newPrivateKey()
        private val keys = DeviceKeySet(id, crypto.signingPublicKey(signing), crypto.agreementPublicKey(crypto.newPrivateKey()))
        var active = true

        val account = LinkedAccount(ServerConnection("https://example.test"), accountId, "Test", id, id)
        fun identity(vararg peers: Device) =
            StreamIdentity(crypto, keys, peers.associate { it.id to it.keys }, { crypto.sign(signing, it) }, { active })

        fun connect(vararg peers: Device) = SecureRelay(account, identity(*peers))
    }

    private val host = Device()
    private val one = Device()
    private val two = Device()
    private val source = host.connect(one, two)
    private val viewers = mapOf(one.id to one.connect(host), two.id to two.connect(host))
    private val publish = Publish("shell", "Terminal", 80, 24, viewers.keys.toList(), input = true)
    private val viewer = viewers.getValue(one.id)

    private fun SecureRelay.receive(frame: TerminalFrame) = incoming(frame) { fail("Unexpected reply") }

    private fun deliverKey(frame: TerminalFrame) {
        val key = assertIs<Exchange>(frame)
        assertEquals("key", key.kind)
        viewers.getValue(key.viewerDeviceId).incoming(key) { assertIs<ScreenKeyRequest>(it) }
    }

    private fun attach(device: Device, screen: Boolean = false) {
        val client = viewers.getValue(device.id)
        val attach = if (screen) ScreenAttach(host.id, "screen") else Attach(host.id, "shell")
        val offer = client.outgoing(attach).filterIsInstance<Exchange>().single()
        val replies = mutableListOf<TerminalFrame>()
        assertNull(source.incoming(offer, replies::add))
        val answer = replies.single()
        replies.clear()
        assertNull(client.incoming(answer, replies::add))
        val ready = replies.single()
        val attached = source.incoming(ready, ::deliverKey)
        if (screen) assertEquals(ScreenViewerAttached("screen", device.id), attached)
        else assertEquals(ViewerAttached("shell", device.id), attached)
        assertNull(source.receive(ready))
    }

    private fun output(seq: Long): Output =
        assertIs<Output>(source.outgoing(Output("shell", seq, "eA==")).single()).copy(sourceDeviceId = host.id)

    private fun input(): Input =
        assertIs<Input>(viewer.outgoing(Input(host.id, "shell", "eA==")).single()).copy(viewerDeviceId = one.id)

    @Test
    fun twoViewersShareOneCiphertextAndLeavingRotatesOnlyForRemainingViewers() {
        source.outgoing(publish)
        attach(one)
        val before = output(0)
        attach(two)
        val other = viewers.getValue(two.id)
        assertNull(other.receive(before))
        val shared = output(1)
        assertNotEquals("eA==", shared.data)
        assertNull(viewer.receive(shared.copy(seq = 2)))
        assertEquals("eA==", assertIs<Output>(viewer.receive(shared)).data)
        assertNull(viewer.receive(shared))
        assertEquals("eA==", assertIs<Output>(other.receive(shared)).data)
        assertNull(source.receive(input().copy(viewerDeviceId = two.id)))

        // Keep the departed viewer's old keys. Even later counters must fail with them.
        val keys = mutableListOf<TerminalFrame>()
        source.incoming(ViewerDetached("shell", two.id), keys::add)
        assertEquals(one.id, assertIs<Exchange>(keys.single()).viewerDeviceId)
        deliverKey(keys.single())
        repeat(2) {
            val current = output(2L + it)
            assertNull(other.receive(current))
            assertEquals("eA==", assertIs<Output>(viewer.receive(current)).data)
        }
    }

    @Test
    fun inputRequiresContiguousAuthenticatedRecordsAndRejectsReplays() {
        source.outgoing(publish)
        attach(one)
        val first = input()
        val second = input()
        assertNull(source.receive(second))
        assertNull(source.receive(first.copy(data = second.data)))
        assertEquals("eA==", assertIs<Input>(source.receive(first)).data)
        assertNull(source.receive(first))
        assertEquals("eA==", assertIs<Input>(source.receive(second)).data)
    }

    @Test
    fun delayedInputCannotCrossEitherPermissionTransition() {
        source.outgoing(publish)
        attach(one)
        val queued = viewer.queue(Input(host.id, "shell", "eA=="))
        val before = input()
        source.outgoing(publish.copy(input = false)).filterIsInstance<Exchange>().forEach(::deliverKey)
        assertNull(source.receive(before))
        val disabled = input()
        assertNull(source.receive(disabled))
        source.outgoing(publish).filterIsInstance<Exchange>().forEach(::deliverKey)
        assertNull(source.receive(before))
        assertNull(source.receive(disabled))
        assertTrue(viewer.outgoing(queued).isEmpty())
        assertEquals("eA==", assertIs<Input>(source.receive(input())).data)
    }

    @Test
    fun untrustedPeersCannotRequestOrObtainSessionKeys() {
        assertTrue(one.connect().outgoing(Attach(host.id, "shell")).isEmpty())
        val restricted = host.connect(two)
        restricted.outgoing(publish)
        val offer = viewer.outgoing(Attach(host.id, "shell")).filterIsInstance<Exchange>().single()
        assertNull(restricted.receive(offer))
        assertNull(restricted.receive(ViewerAttached("shell", one.id)))
        assertTrue(restricted.outgoing(Output("shell", 0, "eA==")).isEmpty())
    }

    @Test
    fun invalidatedIdentityCannotContinueAnEstablishedSession() {
        source.outgoing(publish)
        attach(one)
        val sent = input()
        host.active = false
        assertFailsWith<IllegalStateException> { source.receive(sent) }
        assertFailsWith<IllegalStateException> { output(0) }
    }

    @Test
    fun onlyTheCurrentViewerCanRequestHdAndMissingProofUsesStandardQuality() {
        source.outgoing(ScreenPublish("screen", "Pixel", 1080, 2400, listOf(one.id)))
        fun ready(hd: Boolean, id: String = "screen", performance: Boolean = false): Exchange {
            val attach = ScreenAttach(host.id, id, hd, performance)
            assertFalse(assertIs<ScreenAttach>(decodeTerminalFrame(attach.encode())).performance)
            assertFalse(assertIs<ScreenAttach>(decodeTerminalFrame(attach.encode())).hd)
            val offer = viewer.outgoing(attach).filterIsInstance<Exchange>().single()
            val replies = mutableListOf<TerminalFrame>()
            assertNull(source.incoming(offer, replies::add))
            val answer = replies.single()
            replies.clear()
            viewer.incoming(answer, replies::add)
            return assertIs<Exchange>(decodeTerminalFrame(replies.single().encode()))
        }
        val high = ready(true)
        assertTrue(assertIs<ScreenViewerAttached>(source.incoming(high, ::deliverKey)).hd)
        assertNull(source.receive(high))
        val stale = ready(false).copy(qualityProof = high.qualityProof)
        assertFalse(assertIs<ScreenViewerAttached>(source.incoming(stale, ::deliverKey)).hd)
        val legacy = ready(true).copy(qualityProof = "")
        assertFalse(assertIs<ScreenViewerAttached>(source.incoming(legacy, ::deliverKey)).hd)
        assertNull(source.receive(ScreenViewerAttached("screen", one.id, true)))
        assertNull(source.receive(ScreenAttach(host.id, "screen", true)))
        source.outgoing(ScreenPublish("app-1", "Window", 1024, 768, listOf(one.id)))
        val fast = ready(false, "app-1", performance = true)
        assertTrue(assertIs<ScreenViewerAttached>(source.incoming(fast, ::deliverKey)).performance)
        val balanced = ready(false, "app-1")
        assertFalse(assertIs<ScreenViewerAttached>(source.incoming(balanced, ::deliverKey)).performance)
    }

    @Test
    fun videoAuthenticatesSequenceAndKeyFrameFlagAndScreenInputIsOpaque() {
        source.outgoing(ScreenPublish("screen", "Pixel", 720, 1280, listOf(one.id), control = true))
        attach(one, screen = true)
        val plain = ByteArray(SCREEN_VIDEO_MAX_BYTES) { it.toByte() }
        val binary = assertNotNull(source.encryptVideo(ScreenVideoFrame("", "screen", 10, true, plain).encode()))
        val sealed = assertNotNull(decodeScreenVideoFrame(binary, encrypted = true))
        fun forwarded(seq: Long, key: Boolean) = ScreenVideoFrame(host.id, "screen", seq, key, sealed.data).encode()
        assertNull(viewer.decryptVideo(forwarded(11, true)))
        assertNull(viewer.decryptVideo(forwarded(10, false)))
        val opened = assertNotNull(viewer.decryptVideo(forwarded(10, true)))
        assertContentEquals(plain, assertNotNull(decodeScreenVideoFrame(opened)).data)
        assertNull(viewer.decryptVideo(forwarded(10, true)))

        val event = ScreenInput(host.id, "screen", "text", text = "private input")
        val wire = assertIs<ScreenInput>(viewer.outgoing(event).single()).copy(viewerDeviceId = one.id)
        assertEquals("sealed", wire.kind)
        assertEquals("", wire.text)
        assertEquals(event.copy(viewerDeviceId = one.id), source.receive(wire))
        assertNull(source.receive(wire))
    }

    @Test
    fun emulatorRequestIsEncryptedAndCannotBecomeAShellStart() = runBlocking {
        withTimeout(5000) {
            val requests = Channel<StartExchange>(Channel.UNLIMITED)
            val replies = Channel<StartExchange>(Channel.UNLIMITED)
            val client = SecureStarts(one.account, one.identity(host), true) { requests.trySend(it) }
            val server = SecureStarts(host.account, host.identity(one), true) { replies.trySend(it) }
            val shell = SecureStarts(host.account, host.identity(one)) { error("Wrong purpose") }
            val result = async { client.request(host.id, "headless/Pixel_9") }
            val offer = requests.receive()
            shell.receive(offer.copy(emulator = false)) { _, _, _ -> error("Wrong purpose") }
            val accept: suspend (String, String, Long) -> String = { _, command, _ ->
                assertEquals("headless/Pixel_9", command)
                "ok/ready"
            }
            server.receive(offer, accept)
            client.reply(replies.receive())
            val request = requests.receive()
            server.receive(request, accept)
            client.reply(replies.receive())
            assertEquals("ok/ready", result.await())
            server.receive(request) { _, _, _ -> error("Replay") }
            assertTrue(replies.tryReceive().isFailure)
        }
    }

    @Test
    fun aStartIsBoundToOneTrustedPairOneChallengeAndOneRequest() = runBlocking<Unit> {
        withTimeout(5_000) {
            val requests = Channel<StartExchange>(Channel.UNLIMITED)
            val replies = Channel<StartExchange>(Channel.UNLIMITED)
            val client = SecureStarts(one.account, one.identity(host)) { requests.trySend(it) }
            val server = SecureStarts(host.account, host.identity(one, two)) { replies.trySend(it) }
            val starts = mutableListOf<String>()
            val start: suspend (String, String, Long) -> String = { viewer, password, _ ->
                assertEquals(one.id, viewer)
                assertEquals("test phrase", password)
                starts.add(viewer)
                "ok/session"
            }
            val result = async { client.request(host.id, "test phrase") }
            val offer = requests.receive()
            server.receive(offer.copy(viewerDeviceId = two.id), start)
            server.receive(offer.copy(requestId = UUID.randomUUID().toString()), start)
            assertTrue(replies.tryReceive().isFailure)
            server.receive(offer, start)
            client.reply(replies.receive())
            val request = requests.receive()
            server.receive(request, start)
            client.reply(replies.receive())
            assertEquals("session", result.await())
            server.receive(request, start)
            // Even replaying the signed offer first results in a different challenge.
            server.receive(offer, start)
            replies.receive()
            server.receive(request, start)
            assertEquals(listOf(one.id), starts)
            assertTrue(replies.tryReceive().isFailure)
        }
    }

    @Test
    fun unavailableHostKeyStoreClearsRememberedPasswordAndExplainsHowToRestoreAccess() = runBlocking {
        withTimeout(5000) {
            val requests = Channel<StartExchange>(4)
            val replies = Channel<StartExchange>(4)
            val client = SecureStarts(one.account, one.identity(host)) { requests.trySend(it) }
            val server = SecureStarts(host.account, host.identity(one)) { replies.trySend(it) }
            var cleared = false
            val result = async {
                assertFailsWith<app.ultima.domain.SyncFailure> {
                    client.request(host.id, "test") { cleared = true }
                }
            }
            repeat(2) {
                server.receive(requests.receive()) { _, _, _ -> "start_unavailable" }
                client.reply(replies.receive())
            }
            assertContains(result.await().message.orEmpty(), "Settings → Privacy")
            assertTrue(cleared)
        }
    }

    @Test
    fun projectRecoveryRequiresTheSameActiveDevicePair() {
        val original = SecureStarts(one.account, one.identity(host)) {}
        val fresh = SecureStarts(one.account, one.identity(host)) {}
        assertTrue(fresh.samePair(original, host.id))
        val changed = SecureStarts(one.account, one.identity(two)) {}
        assertFalse(changed.samePair(original, host.id))
        val otherAccount = SecureStarts(one.account.copy(accountId = UUID.randomUUID().toString()), one.identity(host)) {}
        assertFalse(otherAccount.samePair(original, host.id))
        one.active = false
        assertFalse(fresh.samePair(original, host.id))
    }

    @Test
    fun onlyAnUnansweredProjectOfferCanRetry() = runBlocking {
        withTimeout(5_000) {
            val requests = Channel<StartExchange>(8)
            val replies = Channel<StartExchange>(8)
            val client = SecureStarts(one.account, one.identity(host)) { requests.trySend(it) }
            val server = SecureStarts(host.account, host.identity(one)) { replies.trySend(it) }
            val query = app.ultima.domain.ProjectRequest(app.ultima.domain.ProjectOp.LIST)
            val edit = SessionEdit(query.id, null, query)
            val busy = async {
                assertFailsWith<SecureStarts.UnansweredProjectOffer> { client.request(host.id, "test", edit) }
            }
            assertEquals("offer", requests.receive().kind)
            client.interrupted(busy = true)
            assertTrue(busy.await().busy)

            val invalid = async {
                assertFailsWith<app.ultima.domain.SyncFailure> { client.request(host.id, "test", edit) }
            }
            client.reply(requests.receive().copy(kind = "answer", data = "AA=="))
            assertContains(invalid.await().message.orEmpty(), "identity")
            assertTrue(requests.tryReceive().isFailure)

            val uncertain = async {
                assertFailsWith<app.ultima.domain.SyncFailure> { client.request(host.id, "test", edit) }
            }
            server.receive(requests.receive()) { _, _, _ -> fail("Unexpected start") }
            client.reply(replies.receive())
            assertEquals("request", requests.receive().kind)
            client.interrupted()
            assertContains(uncertain.await().message.orEmpty(), "request sent")
            assertTrue(requests.tryReceive().isFailure)
        }
    }

    @Test
    fun projectOperationsUseAuthenticatedManagementAndKeepTitlesPrivate() = runBlocking {
        withTimeout(5000) {
            val requests = Channel<StartExchange>(4)
            val replies = Channel<StartExchange>(4)
            val client = SecureStarts(one.account, one.identity(host)) { requests.trySend(it) }
            val server = SecureStarts(host.account, host.identity(one)) { replies.trySend(it) }
            val id = UUID.randomUUID().toString()
            val query = app.ultima.domain.ProjectRequest(app.ultima.domain.ProjectOp.CHATS, id)
            val result = async { client.request(host.id, "pass\nword", SessionEdit(id, null, query)) }
            server.receive(requests.receive()) { _, _, _ -> fail("Started shell") }
            client.reply(replies.receive())
            val request = requests.receive()
            server.receiveTerminal(request) { _, pass, _, op ->
                assertEquals("pass\nword", pass)
                assertEquals(query, op?.project)
                "page/done\n$id\tBuild\t123"
            }
            client.reply(replies.receive())
            assertEquals("done\n$id\tBuild\t123", result.await())
            server.receiveTerminal(request) { _, _, _, _ -> fail("Replay") }
            assertNull(SessionEdit.decode("project\n$id\nRESUME\t../bad\n"))
            assertNull(SessionEdit.decode("project\n$id\nSHELL\trm\n"))
            assertNull(SessionEdit.decode("project\n$id\nGIT_FETCH\torigin\n"))
            assertNull(SessionEdit.decode("project\n$id\nGIT_PULL\tmain\n"))
            val chat = app.ultima.domain.ProjectRequest(app.ultima.domain.ProjectOp.CODEX, id, UUID.randomUUID().toString())
            assertEquals(chat, SessionEdit.decode(SessionEdit(id, null, chat).encode("test"))?.first?.project)
            assertFalse(chat.copy(argument = "../other").valid())
            val pull = app.ultima.domain.ProjectRequest(app.ultima.domain.ProjectOp.GIT_PULL, id, UUID.randomUUID().toString())
            assertEquals(pull, SessionEdit.decode(SessionEdit(id, null, pull).encode("test"))?.first?.project)
        }
    }

    @Test
    fun terminalEditsAreSeparateFromStartsAndCannotReplay() = runBlocking {
        withTimeout(5_000) {
            val requests = Channel<StartExchange>(4)
            val replies = Channel<StartExchange>(4)
            val client = SecureStarts(one.account, one.identity(host)) { requests.trySend(it) }
            val server = SecureStarts(host.account, host.identity(one)) { replies.trySend(it) }
            val id = UUID.randomUUID().toString()
            for (name in listOf("Build / тест", null)) {
                val result = async { client.request(host.id, "phrase\n2", SessionEdit(id, name)) }
                val offer = requests.receive()
                val raw = java.util.Base64.getDecoder().decode(offer.data)
                assertEquals(97, raw.size)
                val stripped = java.util.Base64.getEncoder().encodeToString(raw.copyOfRange(1, raw.size))
                server.receive(offer.copy(data = stripped)) { _, _, _ -> fail("Started a shell") }
                assertTrue(replies.tryReceive().isFailure)
                server.receive(offer) { _, _, _ -> fail("Unexpected request") }
                client.reply(replies.receive())
                val request = requests.receive()
                server.receiveTerminal(request) { sender, password, _, operation ->
                    assertEquals(one.id, sender)
                    assertEquals("phrase\n2", password)
                    assertEquals(id, assertNotNull(operation).id)
                    assertEquals(name, operation.title)
                    "ok/$id"
                }
                client.reply(replies.receive())
                assertEquals(id, result.await())
                server.receiveTerminal(request) { _, _, _, _ -> fail("Replay") }
            }
            assertNull(SessionEdit.decode("rename\n$id\n  \n"))
            assertNull(SessionEdit.decode("close\n$id\ntitle\n"))
            assertNull(SessionEdit.decode("close\nother\n\n"))
        }
        Unit
    }
}
