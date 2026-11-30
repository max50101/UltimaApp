package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import app.ultima.server.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.flywaydb.core.Flyway

/** Source side against the real relay; a second paired device plays the viewer on a raw stream. */
class TerminalSharingTest {
    private class Vault : CredentialStore {
        val values = mutableMapOf<String, String>()

        override suspend fun read(key: String) = values[key]

        override suspend fun write(key: String, credential: String): Boolean {
            values[key] = credential
            return true
        }

        override suspend fun remove(key: String) = values.remove(key) != null
    }

    private class Host : TerminalHost {
        private val listed = MutableStateFlow(listOf(TerminalSession("t1", "Terminal 1", 80, 24, true)))
        override val sessions = listed.asStateFlow()
        var session: TerminalSession
            get() = listed.value.single()
            set(value) {
                listed.value = listOf(value)
            }
        val collectors = AtomicInteger()
        val typed = AtomicInteger()
        /** While set, writing typed keys blocks, like a program that does not read its input. */
        @Volatile var hold: java.util.concurrent.CountDownLatch? = null
        private val keys = ByteArrayOutputStream()
        /** Everything typed into the session so far. */
        val received: String
            get() = synchronized(keys) { keys.toString(Charsets.ISO_8859_1) }
        private val kept = ByteArrayOutputStream()
        private val live = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4096)
        private val io =
            object : TerminalIo {
                override val output: Flow<ByteArray> = flow {
                    collectors.incrementAndGet()
                    try {
                        emitAll(live.onSubscription { emit(synchronized(kept) { kept.toByteArray() }) })
                    } finally {
                        collectors.decrementAndGet()
                    }
                }

                // Stands in for the screen copy: the most recent output that fits, then live output.
                override fun screenThenOutput(maxBytes: Int): Flow<ByteArray> = flow {
                    collectors.incrementAndGet()
                    try {
                        emitAll(
                            live.onSubscription {
                                emit(synchronized(kept) { kept.toByteArray() }.let { it.copyOfRange(maxOf(0, it.size - maxBytes), it.size) })
                            }
                        )
                    } finally {
                        collectors.decrementAndGet()
                    }
                }

                override fun input(bytes: ByteArray) {
                    typed.incrementAndGet()
                    hold?.await()
                    synchronized(keys) { keys.write(bytes) }
                }

                override fun resize(cols: Int, rows: Int) = Unit
            }

        suspend fun print(bytes: ByteArray) {
            synchronized(kept) { kept.write(bytes) }
            live.emit(bytes)
        }

        override suspend fun start() = error("unused")

        override suspend fun close(id: String) = Unit

        override suspend fun rename(id: String, title: String?) = Unit

        override fun io(id: String): TerminalIo? = io.takeIf { id == session.id }

        override suspend fun closeAll() = Unit
    }

    /**
     * Lets a test break the stream, pretend the server is older, or hand the client frames a
     * faulty relay would pass on.
     */
    private class Line(private val real: SyncTransport) : SyncTransport by real {
        @Volatile var unsupported = false
        @Volatile var down = false
        /** The newest terminal protocol the pretended server knows. */
        @Volatile var newest = TERMINAL_PROTOCOL_INPUT
        /** Delay per sent frame, to play a connection that cannot keep up. */
        @Volatile var slowMillis = 0L
        @Volatile private var current: Job? = null
        @Volatile private var received: kotlinx.coroutines.channels.Channel<TerminalFrame>? = null
        /** Protocols the client asked for, in order. */
        val asked = java.util.concurrent.CopyOnWriteArrayList<Int>()

        fun cut() = current?.cancel()

        fun inject(frame: TerminalFrame) = check(received?.trySend(frame)?.isSuccess == true)

        override suspend fun terminalStream(
            connection: ServerConnection,
            token: String,
            protocol: Int,
            session: suspend (TerminalStream) -> Unit,
        ) {
            if (unsupported) throw TransportFailure(404, "not_found")
            if (down) throw java.io.IOException("down")
            asked += protocol
            if (protocol > newest) {
                // What an older relay does: refuse the hello and close.
                val refused = kotlinx.coroutines.channels.Channel<TerminalFrame>(1)
                refused.send(Failure("unsupported_protocol"))
                refused.close()
                return session(
                    object : TerminalStream {
                        override val incoming = refused

                        override suspend fun send(frame: TerminalFrame) = Unit
                    }
                )
            }
            val cut = coroutineScope {
                val job = launch {
                    real.terminalStream(connection, token, protocol) { stream ->
                        val merged = kotlinx.coroutines.channels.Channel<TerminalFrame>(kotlinx.coroutines.channels.Channel.BUFFERED)
                        received = merged
                        coroutineScope {
                            val copy = launch {
                                try {
                                    for (frame in stream.incoming) merged.send(frame)
                                } finally {
                                    merged.close()
                                }
                            }
                            session(
                                object : TerminalStream {
                                    override val incoming = merged

                                    override suspend fun send(frame: TerminalFrame) {
                                        if (slowMillis > 0) delay(slowMillis)
                                        stream.send(frame)
                                    }

                                    override val binary = stream.binary

                                    override suspend fun sendBinary(bytes: ByteArray) = stream.sendBinary(bytes)
                                }
                            )
                            copy.cancel()
                        }
                    }
                }
                current = job
                job.join()
                job.isCancelled
            }
            if (cut) throw java.io.IOException("cut")
        }
    }

    private class Client(transport: SyncTransport) : AutoCloseable {
        val driver = openDesktopDatabase(Files.createTempDirectory("ultima-terminal-").resolve("ultima.db"))
        val sync =
            SqlServerSync(driver, Dispatchers.IO.limitedParallelism(1), transport, Vault(), System::currentTimeMillis)

        override fun close() = driver.close()
    }

    private suspend fun TerminalStream.next(): TerminalFrame = withTimeout(15_000) { incoming.receive() }

    private suspend inline fun <reified T : TerminalFrame> TerminalStream.await(): T {
        while (true) (next() as? T)?.let { return it }
    }

    private suspend fun until(what: String, condition: suspend () -> Boolean) {
        withTimeoutOrNull(15_000) { while (!condition()) delay(20) } ?: fail("Timed out: $what")
    }

    /**
     * Applies a snapshot and the output that follows until [size] bytes are known. Returns the
     * position after the last byte; fails when a frame does not continue exactly where the
     * previous one ended.
     */
    private suspend fun TerminalStream.read(size: Int): Pair<Long, ByteArray> {
        val snapshot = await<Snapshot>()
        assertTrue(snapshot.seq >= 0)
        val bytes = ByteArrayOutputStream()
        bytes.write(Base64.getDecoder().decode(snapshot.data))
        var end = snapshot.seq + bytes.size()
        while (bytes.size() < size) {
            val output = await<Output>()
            val data = Base64.getDecoder().decode(output.data)
            assertTrue(data.size <= TERMINAL_OUTPUT_MAX_BYTES)
            assertEquals(end, output.seq, "output does not continue where the last frame ended")
            bytes.write(data)
            end += data.size
        }
        return end to bytes.toByteArray()
    }

    @Test
    fun sharedOutputReachesAnAttachedViewerInOrderAndNothingLeavesBeforeThat() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "terminal_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        val older = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation() }.start()
        try {
            fun origin(of: EmbeddedServer<*, *>) = runBlocking {
                ServerConnection("http://127.0.0.1:${of.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            }
            val connection = origin(server)
            DesktopSyncTransport().use { transport ->
                // A server without the endpoint and a refused credential are told apart.
                assertEquals(404, assertFailsWith<TransportFailure> { transport.terminalStream(origin(older), "0".repeat(64)) {} }.status)
                assertEquals(401, assertFailsWith<TransportFailure> { transport.terminalStream(connection, "0".repeat(64)) {} }.status)

                val line = Line(transport)
                Client(line).use { first ->
                    Client(transport).use { second ->
                        val identities = IdentityService(store)
                        assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                        val ticket = first.sync.createPairing()
                        assertFalse(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.confirmPairing(first.sync.devices().second.single().id)
                        assertTrue(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.refreshInbox()
                        val (viewer, viewerToken) = requireNotNull(second.sync.terminalAccess.first())
                        val source = requireNotNull(first.sync.status().account)

                        val host = Host()
                        val sharing = DesktopTerminalSharing(host, first.sync, line) { 20 }
                        val running = launch { sharing.run() }
                        until("online") { sharing.status.value.relay == RelayState.ONLINE }
                        until("device known") { sharing.status.value.devices.isNotEmpty() }
                        val laptop = sharing.status.value.devices.single()
                        assertEquals(viewer.deviceId, laptop.id)
                        assertFailsWith<SyncFailure> { sharing.share("t1", emptyList()) }
                        assertFailsWith<SyncFailure> { sharing.share("missing", listOf(laptop.id)) }

                        host.print("before sharing ".toByteArray())
                        sharing.share("t1", listOf(laptop.id))
                        transport.terminalStream(connection, viewerToken) { stream ->
                            assertEquals(Hello(TERMINAL_PROTOCOL), stream.next())
                            until("listed") { stream.await<Directory>().sources.isNotEmpty() }
                            delay(300)
                            assertEquals(0, host.collectors.get(), "output must not be read before a viewer attaches")

                            stream.send(Attach(source.deviceId, "t1"))
                            until("pumping") { host.collectors.get() == 1 }
                            val large = ByteArray(20_000) { ('a' + it % 26).code.toByte() }
                            host.print(large)
                            val expected = "before sharing ".toByteArray() + large
                            val (end, received) = stream.read(expected.size)
                            assertContentEquals(expected, received)
                            assertEquals(1, sharing.status.value.shares.getValue("t1").viewers)

                            host.session = host.session.copy(cols = 120, rows = 40)
                            assertEquals(Resized("t1", 120, 40, source.deviceId), stream.await<Resized>())

                            // A fresh attach gets a new bounded screen copy that ends exactly where
                            // the output stream stands.
                            host.print(ByteArray(TERMINAL_SNAPSHOT_MAX_BYTES + 5000) { 'z'.code.toByte() })
                            val total = end + TERMINAL_SNAPSHOT_MAX_BYTES + 5000L
                            until("sent") { stream.await<Output>().let { it.seq + terminalPayloadBytes(it.data) == total } }
                            stream.send(Attach(source.deviceId, "t1"))
                            val again = stream.await<Snapshot>()
                            assertEquals(TERMINAL_SNAPSHOT_MAX_BYTES, terminalPayloadBytes(again.data))
                            assertEquals(total, again.seq + TERMINAL_SNAPSHOT_MAX_BYTES)
                            assertEquals(120 to 40, again.cols to again.rows)

                            // A broken connection is noticed by the viewer and repaired by the source.
                            line.cut()
                            assertEquals("source_offline", stream.await<Closed>().reason)
                            until("republished") { stream.await<Directory>().sources.singleOrNull()?.cols == 120 }
                            until("idle") { host.collectors.get() == 0 }

                            stream.send(Attach(source.deviceId, "t1"))
                            stream.await<Snapshot>()
                            stream.send(Detach(source.deviceId, "t1"))
                            until("stopped reading") { host.collectors.get() == 0 }

                            sharing.stopSharing("t1")
                            until("withdrawn") { stream.await<Directory>().sources.isEmpty() }

                            // Clearing the credential ends the stream at once.
                            sharing.share("t1", listOf(laptop.id))
                            until("listed again") { stream.await<Directory>().sources.isNotEmpty() }
                            first.sync.disconnect()
                            until("gone") { stream.await<Directory>().sources.isEmpty() }
                            until("offline") { sharing.status.value.let { !it.linked && it.relay == RelayState.OFFLINE } }
                        }

                        line.unsupported = true
                        assertTrue(first.sync.pair(connection, identities.recoveryPairing(source.accountId).code, "Desktop", true, false))
                        until("unsupported") { sharing.status.value.relay == RelayState.UNSUPPORTED }
                        assertContains(sharing.status.value.notice.orEmpty(), "does not support")
                        running.cancelAndJoin()
                        assertEquals(RelayState.OFFLINE, sharing.status.value.relay)
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
            older.stop(0, 1000)
        }
    }

    /** Offers one made-up session on every stream it is served on, and keeps what it is told. */
    private class Part(private val recipients: List<String>) : RelayPart {
        val served = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val ended = AtomicInteger()
        val seen = java.util.concurrent.CopyOnWriteArrayList<TerminalFrame>()

        override suspend fun serve(protocol: Int, line: RelayLine) {
            served += protocol
            line.control(Publish("part-1", "From another feature", 80, 24, recipients))
            try {
                awaitCancellation()
            } finally {
                ended.incrementAndGet()
            }
        }

        override suspend fun received(frame: TerminalFrame) {
            if (frame is Failure && frame.code == "break_the_part") error("a fault in this feature")
            seen += frame
        }
    }

    /** Offers a screen and sends video on it, as the emulator side will. */
    private class Showing(private val recipients: List<String>) : RelayPart {
        override val protocol = TERMINAL_PROTOCOL_SCREENS
        val served = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val asked = AtomicInteger()
        @Volatile var line: RelayLine? = null

        override suspend fun serve(protocol: Int, line: RelayLine) {
            served += protocol
            if (protocol < TERMINAL_PROTOCOL_SCREENS) awaitCancellation()
            line.control(ScreenPublish("emulator-5554", "Pixel", 1080, 2400, recipients))
            this.line = line
            try {
                awaitCancellation()
            } finally {
                this.line = null
            }
        }

        override suspend fun received(frame: TerminalFrame) {
            if (frame is ScreenKeyRequest) asked.incrementAndGet()
        }
    }

    /** Watches the first screen it is offered and keeps the video that arrives. */
    private class Watching : RelayPart {
        override val protocol = TERMINAL_PROTOCOL_SCREENS
        val video = java.util.concurrent.CopyOnWriteArrayList<ScreenVideoFrame>()
        @Volatile private var line: RelayLine? = null
        @Volatile private var attached = false

        override suspend fun serve(protocol: Int, line: RelayLine) {
            this.line = line
            attached = false
            awaitCancellation()
        }

        override suspend fun received(frame: TerminalFrame) {
            val screen = (frame as? Directory)?.screens?.firstOrNull() ?: return
            if (attached) return
            attached = true
            line?.control(ScreenAttach(screen.sourceDeviceId, screen.screenId))
        }

        override suspend fun receivedBinary(bytes: ByteArray) {
            decodeScreenVideoFrame(bytes)?.let { video += it }
        }
    }

    @Test
    fun videoTravelsFromOnePartToAnotherAndAnOlderServerLeavesScreensOff() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "terminal_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            val connection =
                ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                val line = Line(transport).apply { newest = TERMINAL_PROTOCOL_SCREENS }
                Client(line).use { first ->
                    Client(transport).use { second ->
                        val identities = IdentityService(store)
                        assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                        val ticket = first.sync.createPairing()
                        assertFalse(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.confirmPairing(first.sync.devices().second.single().id)
                        assertTrue(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.refreshInbox()
                        val (viewer, _) = requireNotNull(second.sync.terminalAccess.first())
                        val source = requireNotNull(first.sync.status().account)

                        val showing = Showing(listOf(viewer.deviceId))
                        val watching = Watching()
                        val sender = DesktopTerminalSharing(Host(), first.sync, line, null, listOf(showing)) { 20 }
                        val receiver = DesktopTerminalSharing(Host(), second.sync, transport, null, listOf(watching)) { 20 }
                        val running = listOf(launch { sender.run() }, launch { receiver.run() })
                        until("both online") { sender.status.value.relay == RelayState.ONLINE && receiver.status.value.relay == RelayState.ONLINE }
                        // The newest protocol was asked for and agreed.
                        assertEquals(listOf(TERMINAL_PROTOCOL_SCREENS), line.asked.toList())
                        until("served") { showing.served.toList() == listOf(TERMINAL_PROTOCOL_SCREENS) }

                        // Video goes out as binary frames; the watcher gets it once it has a key frame.
                        val data = ByteArray(20_000) { it.toByte() }
                        var sequence = 0L
                        until("video arrives") {
                            val out = requireNotNull(showing.line)
                            sequence++
                            assertTrue(out.offerBinary(ScreenVideoFrame("", "emulator-5554", sequence, sequence % 5 == 1L, data).encode()))
                            delay(30)
                            watching.video.size >= 6
                        }
                        val got = watching.video.toList()
                        assertTrue(got.first().keyFrame, "the first frame a watcher gets is a key frame")
                        assertTrue(got.all { it.sourceDeviceId == source.deviceId && it.screenId == "emulator-5554" && it.data.contentEquals(data) })
                        assertEquals(got.map { it.sequence }.sorted(), got.map { it.sequence })
                        // Terminal sharing on both sides is untouched by the video.
                        assertEquals(RelayState.ONLINE, sender.status.value.relay)

                        // A server that knows only typing: the stream steps down and screens stay off.
                        line.newest = TERMINAL_PROTOCOL_INPUT
                        line.cut()
                        until("served on the older protocol") { showing.served.lastOrNull() == TERMINAL_PROTOCOL_INPUT }
                        assertEquals(listOf(TERMINAL_PROTOCOL_SCREENS, TERMINAL_PROTOCOL_INPUT), line.asked.toList().takeLast(2))
                        until("online again") { sender.status.value.relay == RelayState.ONLINE }
                        assertNull(showing.line)
                        running.forEach { it.cancelAndJoin() }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun anotherFeatureTakesPartInTheOneStreamAndIsServedAgainAfterAReconnect() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "terminal_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            val connection =
                ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                val line = Line(transport)
                Client(line).use { first ->
                    Client(transport).use { second ->
                        val identities = IdentityService(store)
                        assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                        val ticket = first.sync.createPairing()
                        assertFalse(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.confirmPairing(first.sync.devices().second.single().id)
                        assertTrue(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.refreshInbox()
                        val (viewer, viewerToken) = requireNotNull(second.sync.terminalAccess.first())

                        val host = Host()
                        val part = Part(listOf(viewer.deviceId))
                        val sharing = DesktopTerminalSharing(host, first.sync, line, null, listOf(part)) { 20 }
                        val running = launch { sharing.run() }
                        until("online") { sharing.status.value.relay == RelayState.ONLINE }
                        // Served once, with the protocol agreed for this stream.
                        until("served") { part.served.size == 1 }
                        assertEquals(TERMINAL_PROTOCOL_INPUT, part.served.single())

                        transport.terminalStream(connection, viewerToken) { stream ->
                            assertEquals(Hello(TERMINAL_PROTOCOL), stream.next())
                            // What the part sent went out on the terminal stream and reached the server.
                            until("offered") { stream.await<Directory>().sources.any { it.sessionId == "part-1" } }

                            // Frames that arrive are handed to the part as well, in order.
                            line.inject(Failure("made_up_one"))
                            // A fault in the part does not end the stream or stop later frames.
                            line.inject(Failure("break_the_part"))
                            line.inject(Failure("made_up_two"))
                            until("told") { part.seen.filterIsInstance<Failure>().map { it.code } == listOf("made_up_one", "made_up_two") }
                            // Terminal sharing itself goes on as before.
                            assertEquals(RelayState.ONLINE, sharing.status.value.relay)

                            // The stream breaks: the part's turn ends, and on the next stream it is
                            // served again and offers its session again.
                            line.cut()
                            until("ended") { part.ended.get() == 1 }
                            // The server forgets what this device offered when its stream ends.
                            until("withdrawn") { stream.await<Directory>().sources.none { it.sessionId == "part-1" } }
                            until("served again") { part.served.size == 2 }
                            until("offered again") { stream.await<Directory>().sources.any { it.sessionId == "part-1" } }
                        }
                        running.cancelAndJoin()
                        assertEquals(2, part.ended.get())
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun aSecondDeviceWatchesReadOnlyAndRecoversAfterTheConnectionBreaks() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "terminal_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            val connection =
                ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                val line = Line(transport)
                Client(line).use { first ->
                    Client(transport).use { second ->
                        val identities = IdentityService(store)
                        assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                        val ticket = first.sync.createPairing()
                        assertFalse(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.confirmPairing(first.sync.devices().second.single().id)
                        assertTrue(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.refreshInbox()

                        val host = Host()
                        val nothing =
                            object : TerminalHost {
                                override suspend fun start() = error("unused")

                                override suspend fun close(id: String) = Unit

                                override suspend fun rename(id: String, title: String?) = Unit

                                override val sessions = MutableStateFlow(emptyList<TerminalSession>())

                                override fun io(id: String): TerminalIo? = null

                                override suspend fun closeAll() = Unit
                            }
                        val source = DesktopTerminalSharing(host, first.sync, line) { 20 }
                        val viewerLine = Line(transport)
                        var waitLong = false
                        val viewer =
                            DesktopTerminalSharing(
                                nothing,
                                second.sync,
                                viewerLine,
                                graceMillis = 400,
                            ) {
                                if (waitLong) 600_000 else 20
                            }
                        val running = listOf(launch { source.run() }, launch { viewer.run() })
                        until("both online") {
                            source.status.value.relay == RelayState.ONLINE && viewer.status.value.relay == RelayState.ONLINE
                        }
                        assertTrue(viewer.status.value.remote.isEmpty())

                        host.print("before sharing ".toByteArray())
                        source.shareWithAll("t1")
                        until("listed") { viewer.status.value.remote.size == 1 }
                        val remote = viewer.status.value.remote.single()
                        assertEquals(listOf("Desktop", "Terminal 1", "t1"), listOf(remote.sourceName, remote.title, remote.id))

                        val screen = ByteArrayOutputStream()
                        fun shown(): String {
                            val text = synchronized(screen) { screen.toString(Charsets.ISO_8859_1) }
                            // What a terminal shows after the last full reset.
                            return text.substringAfterLast("\u001bc")
                        }
                        val io = viewer.view(remote)
                        val watching = launch(Dispatchers.IO) {
                            io.output.collect { synchronized(screen) { screen.write(it) } }
                        }
                        val large = String(CharArray(20_000) { 'a' + it % 26 })
                        until("source reads") { host.collectors.get() == 1 }
                        host.print(large.toByteArray())
                        until("all output shown") { shown() == "before sharing $large" }
                        assertEquals(1, source.status.value.shares.getValue("t1").viewers)

                        // A viewer cannot type or resize.
                        io.input("rm -rf /\n".toByteArray())
                        io.resize(10, 10)
                        delay(300)
                        assertEquals(0, host.typed.get())
                        assertEquals(80, host.session.cols)

                        host.session = host.session.copy(cols = 120, rows = 40)
                        until("size follows") { viewer.status.value.remote.singleOrNull()?.cols == 120 }

                        // The source loses its connection: the viewer is told, then continues by itself.
                        line.cut()
                        until("ended notice") { "Sharing of this terminal has ended" in synchronized(screen) { screen.toString(Charsets.ISO_8859_1) } }
                        until("restored") { shown() == "before sharing $large" }
                        host.print(" and after".toByteArray())
                        until("continues") { shown() == "before sharing $large and after" }

                        // Output faster than the connection: the source stops sending, and when
                        // the line is clear the viewer skips ahead to the current screen once,
                        // instead of being reset again and again.
                        fun resets() =
                            synchronized(screen) { screen.toString(Charsets.ISO_8859_1) }.split("\u001bc").size - 1
                        val resetsBefore = resets()
                        line.slowMillis = 3
                        host.print(ByteArray(3_000_000) { 'q'.code.toByte() })
                        host.print("END".toByteArray())
                        until("skipped ahead") { shown().endsWith("qqqEND") }
                        line.slowMillis = 0
                        assertTrue(shown().length in TERMINAL_SNAPSHOT_MAX_BYTES..TERMINAL_SNAPSHOT_MAX_BYTES + 3)
                        assertTrue(resets() - resetsBefore in 1..3, "viewer was reset ${resets() - resetsBefore} times")
                        host.print(" and after".toByteArray())
                        until("continues after skipping") { shown().endsWith("qqqEND and after") }

                        // The viewer loses its own connection and would wait long before trying
                        // again. The terminal stays listed, and "reconnect now" brings it back
                        // with everything printed meanwhile, without attaching by hand.
                        waitLong = true
                        viewerLine.down = true
                        viewerLine.cut()
                        until("viewer offline") { viewer.status.value.relay == RelayState.OFFLINE }
                        host.print(" and more".toByteArray())
                        delay(300)
                        assertEquals(listOf(remote.id), viewer.status.value.remote.map { it.id })
                        viewerLine.down = false
                        viewer.reconnectNow()
                        until("viewer online") { viewer.status.value.relay == RelayState.ONLINE }
                        until("caught up") { shown().endsWith("END and after and more") }

                        // Sharing ends while the viewer is away: after reconnecting the terminal
                        // is kept for the short grace time only.
                        viewerLine.down = true
                        viewerLine.cut()
                        until("viewer offline again") { viewer.status.value.relay == RelayState.OFFLINE }
                        source.stopSharing("t1")
                        viewerLine.down = false
                        viewer.reconnectNow()
                        until("viewer back") { viewer.status.value.relay == RelayState.ONLINE }
                        until("withdrawn after grace") { viewer.status.value.remote.isEmpty() }
                        waitLong = false

                        // Shared again with all devices: a device paired afterwards is included
                        // without sharing again, and the title follows a rename.
                        source.shareWithAll("t1")
                        until("listed again") { viewer.status.value.remote.size == 1 }
                        Client(transport).use { third ->
                            val later = first.sync.createPairing()
                            assertFalse(third.sync.pair(connection, later, "Tablet", true, false))
                            first.sync.confirmPairing(first.sync.devices().second.single().id)
                            assertTrue(third.sync.pair(connection, later, "Tablet", true, false))
                            first.sync.refreshInbox()
                            until("later device included") {
                                source.status.value.shares["t1"]?.recipients?.size == 2
                            }
                        }
                        host.session = host.session.copy(title = "build")
                        until("title follows") { viewer.status.value.remote.singleOrNull()?.title == "build" }

                        // Withdrawn while connected: gone at once.
                        watching.cancelAndJoin()
                        until("source stops reading") { host.collectors.get() == 0 }
                        source.stopSharing("t1")
                        until("withdrawn") { viewer.status.value.remote.isEmpty() }
                        running.forEach { it.cancelAndJoin() }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun aViewerTypesOnlyWhileTheSourceAllowsItAndTheSourceChecksForItself() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "terminal_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            val connection =
                ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                val line = Line(transport)
                Client(line).use { first ->
                    Client(transport).use { second ->
                        val identities = IdentityService(store)
                        assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                        val ticket = first.sync.createPairing()
                        assertFalse(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.confirmPairing(first.sync.devices().second.single().id)
                        assertTrue(second.sync.pair(connection, ticket, "Laptop", true, false))
                        first.sync.refreshInbox()
                        val self = requireNotNull(first.sync.status().account).deviceId
                        val laptop = requireNotNull(second.sync.status().account).deviceId

                        val host = Host()
                        val nothing =
                            object : TerminalHost {
                                override suspend fun start() = error("unused")

                                override suspend fun close(id: String) = Unit

                                override suspend fun rename(id: String, title: String?) = Unit

                                override val sessions = MutableStateFlow(emptyList<TerminalSession>())

                                override fun io(id: String): TerminalIo? = null

                                override suspend fun closeAll() = Unit
                            }
                        val audit = SqlTerminalAudit(first.driver, Dispatchers.IO)
                        val source = DesktopTerminalSharing(host, first.sync, line, audit) { 20 }
                        val viewer = DesktopTerminalSharing(nothing, second.sync, transport) { 20 }
                        val running = listOf(launch { source.run() }, launch { viewer.run() })
                        until("both online") {
                            listOf(source, viewer).all { it.status.value.relay == RelayState.ONLINE && it.status.value.typingAvailable }
                        }
                        assertEquals(listOf(TERMINAL_PROTOCOL_INPUT), line.asked)
                        assertFailsWith<SyncFailure> { source.allowTyping("t1", true) }

                        // Shared view-only: typing goes nowhere.
                        source.shareWithAll("t1")
                        until("listed") { viewer.status.value.remote.size == 1 }
                        assertFalse(viewer.status.value.remote.single().input)
                        assertFalse(source.status.value.shares.getValue("t1").typing)
                        val io = viewer.view(viewer.status.value.remote.single())
                        val watching = launch(Dispatchers.IO) { io.output.collect {} }
                        until("watching") { source.status.value.shares.getValue("t1").viewers == 1 }
                        io.input("rm -rf /\n".toByteArray())
                        delay(300)
                        assertEquals("", host.received)

                        // Allowed: keys and a paste larger than one frame reach the session in order.
                        source.allowTyping("t1", true)
                        assertTrue(source.status.value.shares.getValue("t1").typing)
                        until("viewer may type") { viewer.status.value.remote.singleOrNull()?.input == true }
                        io.input("ls\n".toByteArray())
                        val paste = String(CharArray(10_000) { 'a' + it % 26 })
                        io.input(paste.toByteArray())
                        until("typed") { host.received == "ls\n$paste" }
                        until("typing just now") { source.status.value.shares.getValue("t1").typingNow == setOf(laptop) }
                        io.resize(10, 10)
                        assertEquals(80, host.session.cols)

                        // The source checks for itself what a faulty relay might pass on: another
                        // device, another source, a broken payload. A correct frame still works.
                        val before = host.received
                        line.inject(Input(self, "t1", "eA==", "stranger"))
                        line.inject(Input("other-source", "t1", "eA==", laptop))
                        line.inject(Input(self, "t1", "not base64", laptop))
                        line.inject(Input(self, "t1", "", laptop))
                        line.inject(Input(self, "t1", "eQ==", laptop))
                        until("only the valid frame") { host.received == before + "y" }

                        // Switched off: the viewer's tab returns to view-only and injected input
                        // is dropped as well.
                        source.allowTyping("t1", false)
                        until("view-only again") { viewer.status.value.remote.singleOrNull()?.input == false }
                        assertTrue(source.status.value.shares.getValue("t1").typingNow.isEmpty())
                        io.input("x".toByteArray())
                        line.inject(Input(self, "t1", "eA==", laptop))
                        delay(300)
                        assertEquals(before + "y", host.received)
                        // The log has the switch and the typing period with its size, never the keys.
                        val logged = audit.recent()
                        assertEquals(
                            listOf(TerminalAuditKind.STOPPED, TerminalAuditKind.TYPING, TerminalAuditKind.ALLOWED),
                            logged.map { it.kind },
                        )
                        assertEquals(
                            TerminalAuditEntry(TerminalAuditKind.TYPING, logged[1].startedAt, logged[1].endedAt, "Terminal 1", laptop, "Laptop", 3L + paste.length + 1),
                            logged[1],
                        )
                        assertTrue(logged[2].startedAt <= logged[1].startedAt && logged[1].endedAt <= logged[0].startedAt)
                        assertTrue(logged.none { "ls" in it.toString() || "abc" in it.toString() })

                        // Not watching: neither the viewer sends nor the source accepts. Detaching
                        // ends the period of the device that typed.
                        source.allowTyping("t1", true)
                        until("allowed again") { viewer.status.value.remote.singleOrNull()?.input == true }
                        io.input("z".toByteArray())
                        until("typed again") { host.received == before + "yz" }
                        // "Typed just now" fades after a few quiet seconds while the period goes on.
                        until("typing just now") { source.status.value.shares.getValue("t1").typingNow == setOf(laptop) }
                        until("quiet") { source.status.value.shares.getValue("t1").typingNow.isEmpty() }
                        watching.cancelAndJoin()
                        until("detached") { source.status.value.shares.getValue("t1").viewers == 0 }
                        io.input("x".toByteArray())
                        line.inject(Input(self, "t1", "eA==", laptop))
                        delay(300)
                        assertEquals(before + "yz", host.received)
                        assertEquals(TerminalAuditEntry(TerminalAuditKind.TYPING, audit.recent()[0].startedAt, audit.recent()[0].endedAt, "Terminal 1", laptop, "Laptop", 1), audit.recent()[0])

                        // The end of the stream ends typing; the next stream starts view-only.
                        line.cut()
                        until("reconnected view-only") {
                            source.status.value.relay == RelayState.ONLINE && source.status.value.shares["t1"]?.typing == false
                        }
                        until("viewer told") { viewer.status.value.remote.singleOrNull()?.input == false }

                        // Stopping the share and closing the session end typing too.
                        source.allowTyping("t1", true)
                        source.stopSharing("t1")
                        line.inject(Input(self, "t1", "eA==", laptop))
                        until("withdrawn") { viewer.status.value.remote.isEmpty() }
                        source.shareWithAll("t1")
                        assertFalse(source.status.value.shares.getValue("t1").typing)
                        source.allowTyping("t1", true)
                        host.session = host.session.copy(running = false)
                        until("closed") { source.status.value.shares.isEmpty() }
                        line.inject(Input(self, "t1", "eA==", laptop))
                        delay(300)
                        assertEquals(before + "yz", host.received)
                        // Each way typing ends is logged: the end of the stream, stopping the
                        // share, closing the session.
                        val A = TerminalAuditKind.ALLOWED
                        val S = TerminalAuditKind.STOPPED
                        val T = TerminalAuditKind.TYPING
                        assertEquals(listOf(A, T, S, A, T, S, A, S, A, S), audit.recent().map { it.kind }.reversed())

                        // An older server refuses protocol 2: the source connects again with 1,
                        // sharing still works and typing cannot be allowed.
                        host.session = host.session.copy(running = true)
                        line.newest = TERMINAL_PROTOCOL
                        line.asked.clear()
                        line.cut()
                        until("online on protocol 1") { source.status.value.relay == RelayState.ONLINE && line.asked.size >= 2 }
                        assertEquals(listOf(TERMINAL_PROTOCOL_INPUT, TERMINAL_PROTOCOL), line.asked.take(2))
                        assertFalse(source.status.value.typingAvailable)
                        source.shareWithAll("t1")
                        until("listed from protocol 1") { viewer.status.value.remote.size == 1 }
                        assertFailsWith<SyncFailure> { source.allowTyping("t1", true) }
                        assertFalse(viewer.status.value.remote.single().input)
                        running.forEach { it.cancelAndJoin() }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun revokedRecipientsLeaveTheShareAPasteGoesWholeAndAStuckShellNeverBlocksTheSwitch() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "terminal_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            val connection =
                ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                val line = Line(transport)
                Client(line).use { first ->
                    Client(transport).use { second ->
                        Client(transport).use { third ->
                            val identities = IdentityService(store)
                            assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                            for ((client, name) in listOf(second to "Laptop", third to "Tablet")) {
                                val ticket = first.sync.createPairing()
                                assertFalse(client.sync.pair(connection, ticket, name, true, false))
                                first.sync.confirmPairing(first.sync.devices().second.single().id)
                                assertTrue(client.sync.pair(connection, ticket, name, true, false))
                                first.sync.refreshInbox()
                            }
                            val self = requireNotNull(first.sync.status().account).deviceId
                            val laptop = requireNotNull(second.sync.status().account).deviceId
                            val tablet = requireNotNull(third.sync.status().account).deviceId

                            val host = Host()
                            // The shell put the running command line, with a password, into the title.
                            host.session = host.session.copy(title = "mysql -psecret", label = "Terminal 1")
                            val nothing =
                                object : TerminalHost {
                                    override suspend fun start() = error("unused")

                                    override suspend fun close(id: String) = Unit

                                    override suspend fun rename(id: String, title: String?) = Unit

                                    override val sessions = MutableStateFlow(emptyList<TerminalSession>())

                                    override fun io(id: String): TerminalIo? = null

                                    override suspend fun closeAll() = Unit
                                }
                            val audit = SqlTerminalAudit(first.driver, Dispatchers.IO)
                            val source = DesktopTerminalSharing(host, first.sync, line, audit) { 20 }
                            val viewer = DesktopTerminalSharing(nothing, second.sync, transport) { 20 }
                            val running = listOf(launch { source.run() }, launch { viewer.run() })
                            until("both online") {
                                listOf(source, viewer).all { it.status.value.relay == RelayState.ONLINE && it.status.value.typingAvailable }
                            }
                            until("devices known") { source.status.value.devices.size == 2 }

                            // Shared with chosen devices, typing on, the laptop watching.
                            source.share("t1", listOf(laptop, tablet))
                            source.allowTyping("t1", true)
                            until("listed") { viewer.status.value.remote.singleOrNull()?.input == true }
                            val io = viewer.view(viewer.status.value.remote.single())
                            val watching = launch(Dispatchers.IO) { io.output.collect {} }
                            until("watching") { source.status.value.shares.getValue("t1").viewers == 1 }

                            // A paste longer than the server passes in a second arrives whole.
                            val paste = String(CharArray(200_000) { 'a' + it % 26 })
                            io.input(paste.toByteArray())
                            until("whole paste") { host.received == paste }
                            // One over the limit is refused whole and the viewer says so; the next
                            // key arrives right after the first paste, so nothing of it was sent.
                            io.input(ByteArray(300_000) { 'q'.code.toByte() })
                            until("refusal shown") { viewer.status.value.typingNotice?.contains("256 KB") == true }
                            io.input("!".toByteArray())
                            until("next key") { host.received.endsWith("!") }
                            assertEquals("$paste!", host.received)
                            until("notice cleared") { viewer.status.value.typingNotice == null }

                            // A recipient that is not watching cannot type, even through a faulty relay.
                            line.inject(Input(self, "t1", "eA==", tablet))
                            line.inject(Input(self, "t1", "eQ==", laptop))
                            until("only the watching device") { host.received == "$paste!y" }

                            // The shell stops reading its input: switching typing off does not wait
                            // for it, and keys queued behind the stuck one are dropped.
                            val stuck = java.util.concurrent.CountDownLatch(1)
                            host.hold = stuck
                            val writes = host.typed.get()
                            io.input("a".toByteArray())
                            until("write stuck") { host.typed.get() == writes + 1 }
                            io.input("b".toByteArray())
                            delay(200)
                            withTimeout(2_000) { source.allowTyping("t1", false) }
                            until("view-only") { viewer.status.value.remote.singleOrNull()?.input == false }
                            host.hold = null
                            stuck.countDown()
                            source.allowTyping("t1", true)
                            until("allowed again") { viewer.status.value.remote.singleOrNull()?.input == true }
                            io.input("c".toByteArray())
                            until("after the stuck write") { host.received.endsWith("c") }
                            assertEquals("$paste!yac", host.received)

                            // A chosen recipient is revoked: it leaves the share, and turning typing
                            // off still reaches the server, so the laptop is told at once.
                            first.sync.revokeDevice(tablet)
                            first.sync.refreshInbox()
                            until("tablet left the share") { source.status.value.shares["t1"]?.recipients == listOf(laptop) }
                            source.allowTyping("t1", false)
                            until("relay followed") { viewer.status.value.remote.singleOrNull()?.input == false }
                            // The last recipient is revoked before this device knows: the server
                            // refuses the next change and withdraws the share instead of keeping it.
                            watching.cancelAndJoin()
                            first.sync.revokeDevice(laptop)
                            source.allowTyping("t1", true)
                            until("refused") { source.status.value.notice?.contains("no longer available") == true }

                            // The log names the session as the user knows it, never by the shell's title.
                            val logged = audit.recent()
                            assertTrue(logged.isNotEmpty())
                            assertTrue(logged.all { it.sessionTitle == "Terminal 1" })
                            assertTrue(logged.none { "secret" in it.toString() })
                            running.forEach { it.cancelAndJoin() }
                        }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }
}
