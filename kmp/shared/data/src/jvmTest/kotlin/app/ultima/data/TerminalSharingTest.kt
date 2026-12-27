package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import app.ultima.server.*
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.flywaydb.core.Flyway

/** Source side against the real relay; a second paired device plays the viewer on a raw stream. */
class TerminalSharingTest {
    @Test
    fun desktopLockRequiresAnUnambiguousSignedInReport() {
        val token = UUID.randomUUID().toString()
        fun report(flags: String) = assertNotNull(ComputerReport.parse("$token|1|0|1|2|3|ok|ok|ok|ok|ok|$flags"))
        assertEquals(DesktopStatus.UNKNOWN, report("REBOOT").desktop)
        assertEquals(DesktopStatus.GREETER, report("DESKTOP_GREETER").desktop)
        assertEquals(DesktopStatus.LOCKED, report("DESKTOP_LOCKED").desktop)
        assertEquals("123456789", report("DESKTOP_GREETER,RUSTDESK_123456789").rustDeskId)
        for (marker in listOf("none", "RUSTDESK_123456?password=x", "RUSTDESK_123456,RUSTDESK_654321",
            "RUSTDESK_１２３４５６", "RUSTDESK_10.0.0.1", "RUSTDESK_123456@host")) {
            assertNull(report(marker).rustDeskId)
        }
        for (marker in listOf("DESKTOP_LOCKED", "DESKTOP_GREETER", "DESKTOP_SIGNED_IN,DESKTOP_LOCKED", "none")) {
            assertEquals(listOf(ComputerCommand.REBOOT), report("$marker,LOCK_DESKTOP,REBOOT").actions)
        }
        val active = report("DESKTOP_SIGNED_IN,LOCK_DESKTOP")
        assertEquals(DesktopStatus.SIGNED_IN, active.desktop)
        assertEquals(listOf(ComputerCommand.LOCK_DESKTOP), active.actions)
        val wire = SessionEdit(token, null, computer = active.actions.single()).encode("test")
        assertEquals(ComputerCommand.LOCK_DESKTOP, SessionEdit.decode(wire)?.first?.computer)
    }

    @Test
    fun computerRequestsUseExplicitCommandsAndSingleUseTokenShape() {
        val token = UUID.randomUUID().toString()
        val password = "test\nphrase"
        val payload = SessionEdit(token, null, computer = ComputerCommand.REBOOT).encode(password)
        val decoded = assertNotNull(SessionEdit.decode(payload))
        assertEquals(ComputerCommand.REBOOT, decoded.first.computer)
        assertEquals(password, decoded.second)
        assertNull(SessionEdit.decode(payload.replace(token, ProjectRequest.ROOT)))
        assertNull(SessionEdit.decode(payload.replace("REBOOT", "STATUS")))
        assertNull(SessionEdit.decode(payload.replace("REBOOT", "reboot -f")))
        assertNull(ComputerReport.parse("$token|1|120|1|2|3|ok|ok|ok|ok|ok|REBOOT"))
        assertEquals(emptyList(), ComputerReport.parse("$token|1|0|1|2|3|ok|ok|ok|ok|stale|none")?.actions)
    }

    private class Alerts : DesktopNotifications {
        val names = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun availability() = NotificationAvailability(true, "")
        override suspend fun submit(reminder: Reminder) = error("not a reminder")
        override suspend fun connection(device: String): NotificationSubmission {
            names.add(device)
            return NotificationSubmission(true, "")
        }
    }

    @Test
    fun connectionHistoryIsLocalDeduplicatedAndSurvivesReopening() = runBlocking {
        val path = Files.createTempDirectory("ultima-connections").resolve("test.db")
        val alerts = Alerts()
        openDesktopDatabase(path).use { driver ->
            val log = SqlConnectionLog(driver, Dispatchers.Unconfined, alerts) { 42L }
            val job = launch(start = CoroutineStart.UNDISPATCHED) { log.run() }
            try {
                repeat(2) { log.connected("terminal:one", "mac", "Mac", "Terminal 1", "192.0.2.1") }
                log.connected("screen:two", "mac", "Mac", "App window", null)
                assertEquals(2, log.active.value.size)
                log.disconnected("terminal:one", "mac")
                assertEquals("App window", log.active.value.single().resource)
                log.disconnected("screen:two", "mac")
                assertTrue(log.active.value.isEmpty())
                until("history recorded") { log.history.value.size == 4 && alerts.names.size == 2 }
                assertEquals(0L, app.ultima.data.db.UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
            } finally { job.cancelAndJoin() }
        }
        openDesktopDatabase(path).use { driver ->
            val log = SqlConnectionLog(driver, Dispatchers.Unconfined, alerts)
            val job = launch(start = CoroutineStart.UNDISPATCHED) { log.run() }
            try {
                assertTrue(log.active.value.isEmpty())
                assertEquals(listOf(false, false, true, true), log.history.value.map { it.connected })
                assertEquals("192.0.2.1", log.history.value.last().address)
                assertEquals(2, alerts.names.size)
            } finally { job.cancelAndJoin() }
        }
    }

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
            get() = listed.value.first()
            set(value) {
                listed.value = listOf(value)
            }
        fun listShells(ids: Set<String>) {
            listed.value = ids.map { session.copy(id = it, running = true) }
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

                override fun resize(cols: Int, rows: Int) {
                    session = session.copy(cols = cols, rows = rows)
                }
            }

        suspend fun print(bytes: ByteArray) {
            synchronized(kept) { kept.write(bytes) }
            live.emit(bytes)
        }

        override suspend fun start() = error("unused")

        override suspend fun close(id: String) = Unit

        override suspend fun rename(id: String, title: String?) = Unit

        override fun io(id: String): TerminalIo? = io.takeIf { listed.value.any { it.id == id } }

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
        @Volatile var newest = TERMINAL_PROTOCOL_SECURE
        @Volatile var lastInput: Input? = null
        @Volatile var startRequest: StartExchange? = null
        @Volatile var cutOnAnswer = false
        val offers = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sentStarts = AtomicInteger()
        @Volatile var lastEvent: TerminalFrame.ScreenInput? = null
        @Volatile var lastVideo: ByteArray? = null
        @Volatile var lastSnapshot: Snapshot? = null
        /** Delay per sent frame, to play a connection that cannot keep up. */
        @Volatile var slowMillis = 0L
        @Volatile private var current: Job? = null
        @Volatile private var received: kotlinx.coroutines.channels.Channel<TerminalFrame>? = null
        /** Protocols the client asked for, in order. */
        val asked = java.util.concurrent.CopyOnWriteArrayList<Int>()

        @Volatile private var socketCancellation = false

        fun cut(asCancellation: Boolean = false) {
            socketCancellation = asCancellation
            current?.cancel()
        }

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
                                    for (frame in stream.incoming) {
                                        if (frame is StartExchange && frame.kind == "answer" && cutOnAnswer) {
                                            cutOnAnswer = false
                                            cut()
                                            break
                                        }
                                        if (frame is StartExchange && frame.kind == "request") startRequest = frame
                                        if (frame is Input) lastInput = frame
                                        if (frame is TerminalFrame.ScreenInput) lastEvent = frame
                                        merged.send(frame)
                                    }
                                } finally {
                                    merged.close()
                                }
                            }
                            session(
                                object : TerminalStream {
                                    override val incoming = merged

                                    override suspend fun send(frame: TerminalFrame) {
                                        if (slowMillis > 0) delay(slowMillis)
                                        if (frame is StartExchange && frame.kind == "offer") offers += frame.requestId
                                        if (frame is StartExchange && frame.kind == "request") sentStarts.incrementAndGet()
                                        if (frame is Snapshot) lastSnapshot = frame
                                        stream.send(frame)
                                    }

                                    override val binary = stream.binary

                                    override suspend fun sendBinary(bytes: ByteArray) {
                                        lastVideo = bytes
                                        stream.sendBinary(bytes)
                                    }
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
            if (cut && socketCancellation) throw CancellationException("Socket was cancelled")
            if (cut) throw java.io.IOException("cut")
        }
    }

    private class Client(transport: SyncTransport) : AutoCloseable {
        val driver = openDesktopDatabase(Files.createTempDirectory("ultima-terminal-").resolve("ultima.db"))
        private val vault = Vault()
        val sync = newSync(transport)

        fun newSync(transport: SyncTransport) =
            SqlServerSync(
                driver, Dispatchers.IO.limitedParallelism(1), transport, vault, System::currentTimeMillis,
                deviceCrypto = JdkDeviceCrypto(),
            )

        suspend fun link(connection: ServerConnection, joining: Client, name: String) {
            joining.sync.useLinkSecret(assertNotNull(sync.newLinkSecret()))
            val ticket = sync.createPairing()
            assertFalse(joining.sync.pair(connection, ticket, name, true, false))
            sync.confirmPairing(sync.devices().second.single().id)
            assertTrue(joining.sync.pair(connection, ticket, name, true, false))
            sync.devices()
            joining.sync.synchronize()
            sync.synchronize()
            sync.refreshInbox()
        }

        /** Exercise the real key exchange while keeping direct access to snapshots and offsets. */
        suspend fun watch(transport: SyncTransport, session: suspend (TerminalStream) -> Unit) {
            val (account, token) = requireNotNull(sync.terminalAccess.first())
            val secure = SecureRelay(account, assertNotNull(sync.streamIdentity(account, refresh = true)))
            transport.terminalStream(account.connection, token, TERMINAL_PROTOCOL_SECURE) { wire ->
                assertEquals(Hello(TERMINAL_PROTOCOL_SECURE, emulatorStarts = true, results = true), withTimeout(15_000) { wire.incoming.receive() })
                coroutineScope {
                    val frames = Channel<TerminalFrame>(Channel.BUFFERED)
                    val read = launch {
                        try {
                            for (frame in wire.incoming) {
                                val replies = mutableListOf<TerminalFrame>()
                                val clear = secure.incoming(frame, replies::add)
                                replies.forEach { wire.send(it) }
                                if (clear != null) frames.send(clear)
                            }
                        } finally {
                            frames.close()
                        }
                    }
                    try {
                        session(object : TerminalStream {
                            override val incoming = frames
                            override suspend fun send(frame: TerminalFrame) {
                                secure.outgoing(frame).forEach { wire.send(it) }
                            }
                        })
                    } finally {
                        read.cancelAndJoin()
                    }
                }
            }
        }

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
                        first.link(connection, second, "Laptop")
                        val (viewer, _) = requireNotNull(second.sync.terminalAccess.first())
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
                        second.watch(transport) { stream ->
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
                            val size = stream.await<Resized>()
                            assertEquals(Resized("t1", 120, 40, source.deviceId), size.copy(counter = -1, data = ""))

                            // Resize restarts the output collector. Wait for its snapshot before
                            // sending bytes that the test expects specifically as output frames.
                            val resized = withTimeout(15_000) { stream.await<Snapshot>() }
                            assertEquals(120 to 40, resized.cols to resized.rows)
                            assertEquals(end, resized.seq + terminalPayloadBytes(resized.data))

                            // A fresh attach gets a new bounded screen copy that ends exactly where
                            // the output stream stands.
                            host.print(ByteArray(TERMINAL_SNAPSHOT_MAX_BYTES + 5000) { 'z'.code.toByte() })
                            val total = end + TERMINAL_SNAPSHOT_MAX_BYTES + 5000L
                            until("sent") { stream.await<Output>().let { it.seq + terminalPayloadBytes(it.data) == total } }
                            stream.send(Attach(source.deviceId, "t1"))
                            val again = stream.await<Snapshot>()
                            assertEquals(TERMINAL_SNAPSHOT_MAX_BYTES, terminalPayloadBytes(again.data))
                            val wire = assertNotNull(line.lastSnapshot)
                            assertTrue(wire.counter >= 0)
                            assertEquals(TERMINAL_SNAPSHOT_MAX_BYTES + DeviceCrypto.TAG_BYTES, terminalPayloadBytes(wire.data))
                            assertFalse(wire.data.startsWith(again.data.take(64)))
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

    /** One emulator whose frames the test hands out; counts who records and what is typed. */
    private class Emulators : DeviceScreenHost {
        @Volatile var stopped: String? = null
        override suspend fun stopAvd(serial: String, name: String, allowed: suspend () -> Boolean) {
            check(allowed())
            stopped = serial
        }
        @Volatile var started: Pair<String, Boolean>? = null
        override suspend fun savedAvds() = listOf("Pixel_API_36", "Tablet")
        override suspend fun startAvd(id: String, headless: Boolean, allowed: () -> Boolean) {
            check(allowed())
            started = id to headless
        }
        val screen = DeviceScreen("emulator-5554", "Pixel_10_Pro", 1080, 2400, true)
        private val listed = MutableStateFlow(listOf(screen))
        override val screens = listed.asStateFlow()
        val lookers
            get() = listed.subscriptionCount.value
        val recording = AtomicInteger()
        @Volatile var hd = false
        val keyRequests = AtomicInteger()
        val inputs = java.util.concurrent.CopyOnWriteArrayList<app.ultima.domain.ScreenInput>()
        private val frames = MutableSharedFlow<ScreenVideoUnit>(extraBufferCapacity = 256)
        private val io =
            object : DeviceScreenIo {
                override val frames: Flow<ScreenPicture> = emptyFlow()
                override val video: Flow<ScreenVideoUnit> get() = videoAt(false)
                override fun videoAt(hd: Boolean): Flow<ScreenVideoUnit> = flow {
                    this@Emulators.hd = hd
                    recording.incrementAndGet()
                    try {
                        emitAll(this@Emulators.frames)
                    } finally {
                        recording.decrementAndGet()
                    }
                }

                override fun requestKeyFrame() {
                    keyRequests.incrementAndGet()
                }

                override suspend fun input(event: app.ultima.domain.ScreenInput) {
                    inputs += event
                }
            }

        suspend fun send(sequence: Long, key: Boolean = false) =
            frames.emit(ScreenVideoUnit(sequence, key, ByteArray(500) { sequence.toByte() }))

        override fun io(id: String): DeviceScreenIo? = io.takeIf { id == screen.id }

        override suspend fun tools() = ScreenToolStatus(true, "test")

        override suspend fun locate(toolsPath: String?) = ScreenToolStatus(true, "test")
    }

    private class Log : TerminalAudit {
        val lines = java.util.concurrent.CopyOnWriteArrayList<TerminalAuditEntry>()

        override suspend fun record(entry: TerminalAuditEntry) {
            lines += entry
        }

        override suspend fun recent() = lines.reversed()
    }

    private suspend fun checkProjectGallery(
        sender: DesktopTerminalSharing, viewer: DesktopTerminalSharing, base: Host,
        device: String, opened: RemoteTerminal, hiddenId: String, chunk: String, projectId: String,
    ) = coroutineScope {
        val sessionId = opened.id
        val projectIo = viewer.view(opened)
        projectIo.resize(142, 41) // Layout before the handshake completes.
        val watch = launch { projectIo.output.collect {} }
        try {
            until("attached") { base.collectors.get() > 0 }
            until("creator viewport acknowledged") {
                viewer.status.value.remote.any { it.id == sessionId && it.cols == 142 && it.rows == 41 }
            }
            assertEquals(0, base.typed.get())
            assertTrue(sender.status.value.shares.getValue(sessionId).viewerControlsSize)
            assertEquals("active", viewer.results(device, "S:$sessionId", "history $projectId"))
            assertEquals("renew", viewer.results(device, "S:$sessionId", "history $hiddenId"))
            assertEquals("private.png", viewer.results(device, "S:$sessionId", "list"))
            assertEquals(chunk, viewer.results(device, "S:$sessionId", "read test 0"))
            assertEquals(chunk, viewer.results(device, "S:$sessionId", "thumb test 0"))
            assertEquals("session helper", viewer.results(device, "S:$sessionId", "publish-helper"))
            assertFailsWith<SyncFailure> { viewer.results(device, "S:$hiddenId", "list") }
            assertEquals("3 7", viewer.results(device, "S:$sessionId", "activity"))
            watch.cancelAndJoin()
            until("detached") { sender.status.value.shares[sessionId]?.viewers == 0 }
            assertFalse(sender.status.value.shares.getValue(sessionId).viewerControlsSize)
            assertEquals("3 7", viewer.results(device, "S:$sessionId", "activity"))
            assertFailsWith<SyncFailure> { viewer.results(device, "S:$sessionId", "list") }
            sender.allowTyping(sessionId, false)
            assertFailsWith<SyncFailure> { viewer.results(device, "S:$sessionId", "activity") }
            assertFailsWith<SyncFailure> { viewer.results(device, "S:$sessionId", "list") }
            sender.allowTyping(sessionId, true)
            // Re-enabling typing alone must not restore the launch's project access.
            val restored = launch { viewer.view(opened).output.collect {} }
            try {
                until("attached after revocation") { sender.status.value.shares[sessionId]?.viewers == 1 }
                assertEquals("renew", viewer.results(device, "S:$sessionId", "history $projectId"))
                assertEquals("", viewer.results(device, "S:$sessionId", "list"))
                assertFailsWith<SyncFailure> { viewer.results(device, "S:$sessionId", "read test 0") }
            } finally { restored.cancelAndJoin() }
        } finally { watch.cancelAndJoin() }
    }

    private suspend fun checkComputerCommands(
        viewer: DesktopTerminalSharing, device: String, secret: String, requests: List<ComputerCommand>,
    ) {
        val status = viewer.computer(device, "", ComputerCommand.STATUS, ProjectRequest.ROOT)
        val report = assertNotNull(ComputerReport.parse(status))
        assertEquals(DesktopStatus.SIGNED_IN, report.desktop)
        assertEquals(listOf(ComputerCommand.LOCK_DESKTOP, ComputerCommand.RESTART_SERVER), report.actions)
        assertFailsWith<SyncFailure> { viewer.computer(device, "", ComputerCommand.RESTART_SERVER, report.token) }
        delay(5_200)
        assertEquals("scheduled", viewer.computer(device, secret, ComputerCommand.RESTART_SERVER, report.token))
        delay(5_200)
        assertFailsWith<SyncFailure> { viewer.computer(device, secret, ComputerCommand.LOCK_DESKTOP, report.token) }
        assertEquals(listOf(ComputerCommand.STATUS, ComputerCommand.RESTART_SERVER), requests)
        delay(5_200)
    }

    private suspend fun checkProjectOverview(
        viewer: DesktopTerminalSharing, device: String, project: ProjectRow, sessionId: String, hiddenId: String, viewerLine: Line,
    ) {
        delay(5_200)
        val sessions = viewer.projects(device, "", ProjectRequest(ProjectOp.SESSIONS, project.id))
        assertEquals(listOf(sessionId), sessions.rows.map { it.id })
        // No local pause here. The relay will refuse the first offer as busy.
        val previousOffers = viewerLine.offers.size
        val overview = viewer.projects(device, "", ProjectRequest(ProjectOp.OVERVIEW, project.id))
        assertEquals(previousOffers + 2, viewerLine.offers.size)
        assertEquals(ProjectRow(project.id, "main", "- Clean"), overview.rows.first())
        assertEquals(ProjectRow(sessionId, "Codex", "new"), overview.rows[1])
        assertEquals(ProjectRow(ProjectRequest.ROOT, "CHATS", "available"), overview.rows[2])
        assertTrue(overview.rows.none { it.id == hiddenId })
        assertTrue(overview.more && overview.rows.size == 6)
    }

    private suspend fun checkFolderAccess(
        sender: DesktopTerminalSharing, viewer: DesktopTerminalSharing, device: String, peer: String,
    ) {
        val folder = SharedFolder(UUID.randomUUID().toString(), "/private/Screenshots", "Screenshots", "1", peer)
        val roots = "F:${ProjectRequest.ROOT}"
        val target = "F:${folder.id}"
        until("verified peer") { peer in sender.status.value.filePeers }
        assertEquals("", viewer.results(device, roots, "list"))
        assertFailsWith<SyncFailure> { viewer.results(device, target, "list") }
        sender.shareFolder(folder)
        val granted = viewer.results(device, roots, "list")
        assertContains(granted, "Screenshots")
        assertFalse(granted.contains("/private"))
        assertEquals("private folder data", viewer.results(device, target, "list"))
        sender.stopFolder(folder.id)
        assertFailsWith<SyncFailure> { viewer.results(device, target, "list") }
        assertTrue(viewer.status.value.starters.isEmpty())
    }

    private suspend fun checkChatUpload(
        sender: DesktopTerminalSharing, viewer: DesktopTerminalSharing, source: String, laptop: String,
        sessionId: String, projectId: String, chunk: String,
    ) {
        assertEquals("yes", viewer.results(source, "D:$projectId", "detect"))
        assertFailsWith<SyncFailure> { viewer.results(source, "D:$projectId", "status") }
        val android = viewer.projects(source, "", ProjectRequest(ProjectOp.ANDROID, projectId)).rows.single()
        assertEquals("Android", android.name)
        assertEquals("ready", viewer.results(source, "D:" + android.id, "status"))
        assertFailsWith<SyncFailure> { viewer.results(source, "D:" + android.id, "attach :app Pixel_9 emulator-5554") }
        assertTrue(assertFailsWith<SyncFailure> { viewer.results(source, "C:" + android.id, "state") }.accessDenied)
        assertNull(viewer.status.value.chatPing)
        delay(5_200)
        val chat = viewer.projects(source, "", ProjectRequest(ProjectOp.CODEX, projectId)).rows.single()
        assertEquals("same", viewer.results(source, "C:" + chat.id, "state v1"))
        val ping = checkNotNull(viewer.status.value.chatPing)
        assertEquals(source, ping.device)
        assertTrue(ping.millis >= 1)
        val attachment = "part $projectId 0 " + chunk.take(240_000)
        assertFailsWith<SyncFailure> { viewer.results(source, "C:$sessionId", attachment) }
        assertEquals("next", viewer.results(source, "C:" + chat.id, attachment))
        assertFailsWith<SyncFailure> { sender.results(laptop, "chat-fragment", projectId) }
        delay(5_200)
        val renewed = viewer.projects(source, "", ProjectRequest(ProjectOp.CODEX, projectId, sessionId)).rows.single()
        assertTrue(assertFailsWith<SyncFailure> { viewer.results(source, "C:" + chat.id, "state v1") }.accessDenied)
        assertEquals("same", viewer.results(source, "C:" + renewed.id, "state v1"))
        delay(5_200)
    }

    private suspend fun checkSharedShellHistory(
        sender: DesktopTerminalSharing, viewer: DesktopTerminalSharing, base: Host,
        device: String, peer: String, tabs: Map<String, String>, policy: TerminalPreferences,
    ) = coroutineScope {
        // Four shared shells with independent projects. None has a creator launch grant.
        base.listShells(tabs.keys)
        for (session in tabs.keys) {
            sender.share(session, listOf(peer))
            sender.allowTyping(session, true)
        }
        until("four writable terminals") {
            viewer.status.value.remote.count { it.id in tabs && it.input } == tabs.size
        }
        val watches = viewer.status.value.remote.filter { it.id in tabs }.map { shell ->
            launch { viewer.view(shell).output.collect {} }
        }
        try {
            until("watching four shells") { tabs.keys.all { sender.status.value.shares[it]?.viewers == 1 } }
            val first = tabs.keys.first()
            assertEquals("private.png", viewer.results(device, "S:$first", "list"))
            val tokens = mutableMapOf<String, String>()
            for ((session, project) in tabs.entries.drop(1)) {
                assertEquals("", viewer.results(device, "S:$session", "list"))
                delay(5_200) // The host rate limits authenticated project requests.
                val grant = viewer.projects(device, "", ProjectRequest(ProjectOp.RESULTS, project)).rows.single()
                tokens[project] = grant.id
                assertEquals("$project.png", viewer.results(device, "S:$session", "list"))
            }
            for ((session, project) in tabs.entries.reversed()) {
                val expected = if (session == first) "private.png" else "$project.png"
                assertEquals(expected, viewer.results(device, "S:$session", "list"))
                tokens[project]?.let { assertEquals(expected, viewer.results(device, "P:$it", "list")) }
            }
            sender.configureStarts(policy.copy(startNew = false))
            for (session in tabs.keys) assertEquals("", viewer.results(device, "S:$session", "list"))
        } finally { watches.forEach { it.cancelAndJoin() } }
    }

    @Test
    fun aConfirmedComputerCanRequestOneEncryptedAuditedTerminal() = runBlocking<Unit> {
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
                        first.link(connection, second, "Laptop")
                        second.sync.refreshInbox()
                        val source = requireNotNull(first.sync.status().account)
                        val laptop = requireNotNull(second.sync.status().account)

                        val seen = first.sync.devices().first.single { it.id == laptop.deviceId }.seenSecondsAgo
                        assertTrue(assertNotNull(seen) >= 0)
                        val base = Host()
                        val launches = AtomicInteger()
                        val project = ProjectRow(UUID.randomUUID().toString(), "Private project", "main")
                        val sessionId = UUID.randomUUID().toString()
                        val hiddenId = UUID.randomUUID().toString()
                        val projectId = project.id
                        val activity = ProjectChatActivity(projectId, sessionId, ChatPhase.APPROVAL, null)
                        val tabs = linkedMapOf(hiddenId to projectId).apply {
                            repeat(3) { put(UUID.randomUUID().toString(), UUID.randomUUID().toString()) }
                        }
                        val chunk = "A".repeat(262144)
                        val queuedCheck = kotlinx.coroutines.CompletableDeferred<suspend () -> Boolean>()
                        val host = object : TerminalHost by base {
                            override suspend fun close(id: String) {
                                check(id == sessionId)
                                base.session = base.session.copy(running = false)
                            }
                            override suspend fun folderFiles(folder: SharedFolder, query: String): String {
                                check(folder.viewer == laptop.deviceId)
                                return "private folder data"
                            }
                            override suspend fun activity(id: String): Pair<Long, Long> {
                                check(id == sessionId)
                                return 3L to 7L
                            }
                            override suspend fun terminalResults(
                                session: String, query: String, canReadHistory: (String) -> Boolean,
                            ): String {
                                check(isGalleryQuery(query))
                                val owner = if (session == sessionId) projectId else tabs.getValue(session)
                                return if (canReadHistory(owner)) results(true, owner, query)
                                else results(false, session, query)
                            }
                            override suspend fun results(project: Boolean, id: String, query: String): String {
                                check(if (project) id in tabs.values else id == sessionId || id in tabs)
                                if (project && id != projectId) return "$id.png"
                                if (query == "publish-helper") {
                                    check(!project)
                                    return "session helper"
                                }
                                if (!project) {
                                    check(query == "list")
                                    return ""
                                }
                                return if (query == "list") "private.png" else chunk
                            }
                            override suspend fun android(id: String, query: String, allowed: suspend (String?, String?) -> Boolean): String {
                                check(id == project.id && allowed(null, null))
                                return when (query) {
                                    "info" -> """[":app"]"""
                                    "status" -> "ready"
                                    else -> {
                                        if (allowed("emulator-5554", "Pixel_9")) "wrong" else error("Denied")
                                    }
                                }
                            }
                            override fun projectActivity() = listOf(activity, activity.copy(project = hiddenId))
                            override suspend fun codex(thread: String, grant: String, query: String, viewer: String,
                                queuedAllowed: (suspend () -> Boolean)?, allowed: suspend () -> Boolean): String {
                                check(thread == sessionId && viewer == laptop.deviceId && allowed())
                                if (query == "state v1") {
                                    queuedCheck.complete(checkNotNull(queuedAllowed))
                                    return "same"
                                }
                                check(query == "part $projectId 0 " + chunk.take(240_000))
                                return "next"
                            }
                            override suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean): ProjectPage {
                                check(remote && allowed())
                                if (request.op == ProjectOp.CODEX) return ProjectPage(listOf(ProjectRow(sessionId, sessionId, "")))
                                if (request.op == ProjectOp.SESSIONS) {
                                    return ProjectPage(listOf(ProjectRow(sessionId, "Shared", "new"), ProjectRow(hiddenId, "Hidden", "new")))
                                }
                                if (request.op == ProjectOp.GIT_STATUS) return ProjectGitReport("main", "Clean").page(project.id)
                                if (request.op == ProjectOp.CHATS) return ProjectPage(List(5) {
                                    ProjectRow(UUID.randomUUID().toString(), "長".repeat(80), "100")
                                })
                                check(request == ProjectRequest(ProjectOp.LIST))
                                return ProjectPage(listOf(project))
                            }
                            override suspend fun startProject(request: ProjectRequest, allowed: () -> Boolean): ProjectSession {
                                check(allowed())
                                check(request == ProjectRequest(ProjectOp.SHELL, project.id))
                                return ProjectSession(start())
                            }
                            override suspend fun start(): String {
                                val id = if (launches.incrementAndGet() == 1) "remote-1" else sessionId
                                base.session = TerminalSession(id, "private shell title", 80, 24, true, "Terminal 2")
                                return id
                            }
                        }
                        val startVault = Vault()
                        val access = RemoteStartAccess(first.driver, Dispatchers.IO, startVault, "test")
                        val audit = Log()
                        // Simulate a fresh terminal-only process, before any inbox worker has run.
                        app.ultima.data.db.UltimaDatabase(first.driver).inboxQueries.clearDevices(source.accountId)
                        val boot = first.newSync(line)
                        assertTrue(boot.reconnectForTerminals())
                        assertEquals(laptop.deviceId, boot.pairedDevices().single().id)
                        val requests = mutableListOf<ComputerCommand>()
                        val sender = DesktopTerminalSharing(host, boot, line, audit, startAccess = access,
                            hostControl = { _, command ->
                                requests.add(command)
                                "1|5|100|1000|100|ok|ok|ok|ok|ok|DESKTOP_SIGNED_IN,LOCK_DESKTOP,RESTART_SERVER"
                            })
                        val viewerLine = Line(transport)
                        val viewer = DesktopTerminalSharing(Host(), second.sync, viewerLine)
                        val jobs = listOf(launch { sender.run() }, launch { viewer.run() })
                        try {
                            until("online") { listOf(sender, viewer).all { it.status.value.relay == RelayState.ONLINE } }
                            assertTrue(viewer.status.value.starters.isEmpty())
                            assertFailsWith<SyncFailure> { viewer.startRemote(source.deviceId, "") }
                            checkFolderAccess(sender, viewer, source.deviceId, laptop.deviceId)
                            val policy = TerminalPreferences(shareNew = true, typeNew = true, startNew = true, startPassword = true)
                            val secret = "local test phrase"
                            sender.configureStarts(policy, secret, reenable = true)
                            until("offered") { viewer.status.value.starters.singleOrNull()?.password == true }
                            assertTrue(viewer.status.value.starters.single().needsPassword)
                            val entry = remoteStartEntry("test")
                            val record = assertNotNull(startVault.values.remove(entry))
                            val unavailable = assertFailsWith<SyncFailure> { viewer.startRemote(source.deviceId, secret) }
                            assertContains(unavailable.message.orEmpty(), "password store")
                            assertFalse(access.enabled)
                            assertTrue(viewer.status.value.starters.single().needsPassword)
                            assertEquals(0, launches.get())
                            startVault.values[entry] = record
                            delay(5_200)
                            val remote = viewer.startRemote(source.deviceId, secret)
                            assertFalse(viewer.status.value.starters.single().needsPassword)
                            assertFalse(viewer.status.value.toString().contains(secret))
                            assertTrue(remote.input)
                            assertEquals("remote-1", remote.id)
                            assertEquals("Terminal 2", remote.title)
                            assertEquals(listOf(laptop.deviceId), sender.status.value.shares.getValue(remote.id).recipients)
                            assertEquals("Laptop", sender.status.value.startedFrom[remote.id])
                            assertEquals(laptop.deviceId, audit.lines.single { it.kind == TerminalAuditKind.STARTED_REMOTELY }.deviceId)
                            assertFalse(audit.lines.toString().contains(secret))
                            val request = assertNotNull(line.startRequest)
                            val wire = Base64.getDecoder().decode(request.data)
                            assertEquals(1042, wire.size)
                            assertFalse(wire.decodeToString().contains(secret))
                            line.inject(request)
                            assertFailsWith<SyncFailure> { viewer.startRemote(source.deviceId, secret) }
                            delay(5_200)
                            suspend fun statuses() = ProjectChatActivity.decode(
                                viewer.results(source.deviceId, ProjectChatActivity.SCOPE, "overview"))
                            assertFailsWith<SyncFailure> { statuses() }
                            // Lose the answer before the password or project operation has gone out.
                            val before = viewerLine.sentStarts.get()
                            viewerLine.offers.clear()
                            viewerLine.cutOnAnswer = true
                            val page = viewer.projects(source.deviceId, "", ProjectRequest(ProjectOp.LIST))
                            assertEquals(2, viewerLine.offers.size)
                            assertEquals(2, viewerLine.offers.distinct().size)
                            assertEquals(before + 1, viewerLine.sentStarts.get())
                            assertEquals(listOf(project), page.rows)
                            assertEquals(listOf(activity), statuses())
                            assertEquals(1, launches.get())
                            delay(5_200)
                            checkChatUpload(sender, viewer, source.deviceId, laptop.deviceId, sessionId, project.id, chunk)
                            assertTrue(queuedCheck.await().invoke())
                            checkComputerCommands(viewer, source.deviceId, secret, requests)
                            val opened = viewer.startProject(source.deviceId, "", ProjectRequest(ProjectOp.SHELL, project.id))
                            assertEquals(sessionId, opened.id)
                            assertEquals(listOf(laptop.deviceId), sender.status.value.shares.getValue(opened.id).recipients)
                            assertTrue(opened.input)
                            assertFailsWith<SyncFailure> { viewer.results(source.deviceId, "S:$sessionId", "list") }
                            assertFailsWith<SyncFailure> { viewer.results(source.deviceId, "S:$sessionId", "activity") }
                            checkProjectGallery(sender, viewer, base, source.deviceId, opened, hiddenId, chunk, projectId)
                            checkProjectOverview(viewer, source.deviceId, project, sessionId, hiddenId, viewerLine)
                            delay(5_200)
                            val grant = viewer.projects(source.deviceId, "", ProjectRequest(ProjectOp.RESULTS, project.id)).rows.single()
                            assertFailsWith<SyncFailure> { viewer.results(source.deviceId, "P:${project.id}", "list") }
                            assertEquals("private.png", viewer.results(source.deviceId, "P:${grant.id}", "list"))
                            delay(5_200)
                            val denied = assertFailsWith<SyncFailure> {
                                viewer.projects(source.deviceId, "", ProjectRequest(ProjectOp.GIT_SESSION, project.id, hiddenId))
                            }
                            assertContains(denied.message.orEmpty(), "refused")
                            assertTrue(viewer.status.value.starters.single().needsPassword)
                            assertFailsWith<SyncFailure> { viewer.startRemote(source.deviceId, "") }
                            delay(5_200)
                            viewer.projects(source.deviceId, secret, ProjectRequest(ProjectOp.LIST))
                            assertFalse(viewer.status.value.starters.single().needsPassword)
                            assertFailsWith<SyncFailure> { viewer.closeRemote(source.deviceId, hiddenId, "") }
                            val reattached = launch { viewer.view(opened).output.collect {} }
                            try {
                                until("creator can close after reattach") {
                                    viewer.status.value.remote.any { it.id == sessionId && it.canClose }
                                }
                                // Explicit Projects → Results renews the same project's access.
                                assertEquals("private.png", viewer.results(source.deviceId, "S:$sessionId", "list"))
                                delay(5200)
                                viewer.closeRemote(source.deviceId, sessionId, "")
                                until("remote closed") { !base.session.running && viewer.status.value.remote.none { it.id == sessionId } }
                            } finally { reattached.cancelAndJoin() }
                            checkSharedShellHistory(sender, viewer, base, source.deviceId, laptop.deviceId, tabs, policy)
                            until("password offer withdrawn") { viewer.status.value.starters.isEmpty() }
                            assertFalse(queuedCheck.await().invoke())
                            sender.configureStarts(policy, reenable = true)
                            until("password requested again") { viewer.status.value.starters.singleOrNull()?.needsPassword == true }
                            assertFailsWith<SyncFailure> { viewer.results(source.deviceId, "P:${grant.id}", "list") }
                            // Keep the cryptographic session alive but remove the local device record.
                            app.ultima.data.db.UltimaDatabase(first.driver).inboxQueries.clearDevices(source.accountId)
                            until("device removed") { sender.status.value.devices.isEmpty() }
                            kotlinx.coroutines.delay(5_100) // Let the per-device start throttle expire.
                            assertFailsWith<SyncFailure> { viewer.startRemote(source.deviceId, secret) }
                            sender.configureStarts(policy.copy(startNew = false))
                            until("withdrawn") { viewer.status.value.starters.isEmpty() }
                            assertFailsWith<SyncFailure> { statuses() }
                            assertFailsWith<SyncFailure> { viewer.projects(source.deviceId, secret, ProjectRequest(ProjectOp.LIST)) }
                            assertEquals(2, launches.get())
                        } finally {
                            jobs.forEach { it.cancelAndJoin() }
                        }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun anEmulatorIsOfferedWatchedAndControlledOnlyAsTheSourceAllows() = runBlocking<Unit> {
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
                        first.link(connection, second, "Laptop")
                        second.sync.refreshInbox()
                        val source = requireNotNull(first.sync.status().account)
                        val laptop = requireNotNull(second.sync.status().account)

                        val emulators = Emulators()
                        val log = Log()
                        val apps = object : ApplicationWindows {
                            override val active = MutableStateFlow<WindowOffer?>(null)
                            override suspend fun choose() = Unit
                            override fun stop() { active.value = null }
                        }
                        val connections = SqlConnectionLog(first.driver, Dispatchers.IO, Alerts())
                        val offering = DesktopScreenSharing(emulators, { first.sync.pairedDevices() }, log,
                            devicesMillis = 200, applications = apps, connections = connections)
                        val watching = DesktopScreenSharing(Emulators(), { second.sync.pairedDevices() }, devicesMillis = 200)
                        val sender = DesktopTerminalSharing(Host(), first.sync, line, null, listOf(offering), emulatorHost = emulators) { 20 }
                        val receiver = DesktopTerminalSharing(Host(), second.sync, transport, null, listOf(watching)) { 20 }
                        val running = listOf(launch { sender.run() }, launch { receiver.run() })
                        until("both ready") { offering.status.value.available && watching.status.value.available }

                        // Nothing is allowed: nothing is offered and the emulators are not even looked for.
                        delay(400)
                        assertTrue(watching.status.value.remote.isEmpty())
                        assertEquals(0, emulators.lookers)

                        // Offered without control: listed on the other device as view-only, not recorded yet.
                        offering.allow(offer = true, control = false)
                        until("listed") { watching.status.value.remote.isNotEmpty() }
                        assertTrue(receiver.status.value.emulatorHosts.isEmpty())
                        sender.allowEmulatorStarts(true)
                        until("emulator host") { source.deviceId in receiver.status.value.emulatorHosts }
                        assertTrue(receiver.status.value.starters.isEmpty())
                        assertEquals(listOf("Pixel_API_36", "Tablet"), receiver.remoteAvds(source.deviceId))
                        receiver.startAvd(source.deviceId, "Tablet", true)
                        assertEquals("Tablet" to true, emulators.started)
                        sender.allowEmulatorStarts(false)
                        until("emulator starts disabled") { receiver.status.value.emulatorHosts.isEmpty() }
                        assertFailsWith<SyncFailure> { receiver.remoteAvds(source.deviceId) }
                        val seen = watching.status.value.remote.single()
                        assertEquals(
                            RemoteScreen(source.deviceId, "Desktop", "emulator-5554", "Pixel_10_Pro", 1080, 2400, control = false),
                            seen,
                        )
                        assertEquals(0, emulators.recording.get())
                        // The offering device does not list its own screen.
                        assertTrue(offering.status.value.remote.isEmpty())

                        val io = watching.view(seen)
                        val got = java.util.concurrent.CopyOnWriteArrayList<ScreenVideoUnit>()
                        var viewing = launch { io.videoAt(true).collect { got += it } }
                        until("HD recording") { emulators.recording.get() == 1 && emulators.hd }
                        until("shown as watched") { offering.status.value.watched == mapOf("emulator-5554" to listOf("Laptop")) }
                        assertEquals(laptop.deviceId, connections.active.value.single().deviceId)
                        // A frame before the first key frame is of no use and is not shown.
                        until("key frame arrives") {
                            emulators.send(1, key = true)
                            delay(50)
                            got.isNotEmpty()
                        }
                        emulators.send(10, key = true)
                        emulators.send(11)
                        emulators.send(12)
                        // A late copy of the first key frame may still be on its way; the order after it is what counts.
                        until("frames") { got.map { it.sequence }.takeLast(3) == listOf(10L, 11L, 12L) }
                        assertTrue(got.first().keyFrame && got.all { it.bytes.size == 500 })
                        val wire = assertNotNull(decodeScreenVideoFrame(assertNotNull(line.lastVideo), encrypted = true))
                        assertEquals(500 + SCREEN_VIDEO_OVERHEAD, wire.data.size)
                        assertTrue(wire.data.drop(8).take(500).any { it != wire.sequence.toByte() })

                        // A frame lost on the way: what follows is dropped and a key frame is asked for.
                        val asked = emulators.keyRequests.get()
                        // The request may come a moment later: no more than one a second is passed on,
                        // and joining counted as one. It is made as long as frames keep coming.
                        var lost = 14L
                        until("asked for a key frame") {
                            emulators.send(lost++)
                            delay(50)
                            emulators.keyRequests.get() > asked
                        }
                        emulators.send(100, key = true)
                        emulators.send(101)
                        until("goes on from the key frame") { got.map { it.sequence }.takeLast(2) == listOf(100L, 101L) }
                        assertFalse(got.any { it.sequence in 14L until lost })

                        // View only: nothing typed here reaches the emulator.
                        io.input(app.ultima.domain.ScreenInput.Key(ScreenKey.HOME))
                        delay(300)
                        assertTrue(emulators.inputs.isEmpty())

                        // Control is allowed: the viewer is told, and its input arrives in order.
                        offering.allow(offer = true, control = true)
                        until("control shown") { watching.status.value.remote.singleOrNull()?.control == true }
                        sender.allowEmulatorStarts(true)
                        until("emulator management allowed") { source.deviceId in receiver.status.value.emulatorHosts }
                        assertFailsWith<SyncFailure> { receiver.stopAvd(source.deviceId, "emulator-5554", "Other") }
                        assertNull(emulators.stopped)
                        receiver.stopAvd(source.deviceId, "emulator-5554", "Pixel_10_Pro")
                        assertEquals("emulator-5554", emulators.stopped)
                        sender.allowEmulatorStarts(false)
                        // A lift without a touch of this device's own is nothing.
                        line.inject(TerminalFrame.ScreenInput(source.deviceId, "emulator-5554", "touch", phase = "up", x = 0.1f, y = 0.1f, viewerDeviceId = laptop.deviceId))
                        delay(200)
                        assertTrue(emulators.inputs.isEmpty())
                        io.input(app.ultima.domain.ScreenInput.Key(ScreenKey.HOME))
                        io.input(app.ultima.domain.ScreenInput.Text("hello; reboot"))
                        io.input(app.ultima.domain.ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.25f))
                        io.input(app.ultima.domain.ScreenInput.Touch(TouchPhase.DOWN, 2f, 0.25f))
                        until("input arrives") { emulators.inputs.size == 3 }
                        assertEquals(
                            listOf(
                                app.ultima.domain.ScreenInput.Key(ScreenKey.HOME),
                                app.ultima.domain.ScreenInput.Text("hello; reboot"),
                                app.ultima.domain.ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.25f),
                            ),
                            emulators.inputs.toList(),
                        )
                        val event = assertNotNull(line.lastEvent)
                        assertEquals("sealed", event.kind)
                        assertTrue(event.text.isEmpty() && event.data.isNotEmpty())
                        line.inject(event)
                        // The wheel arrives as a wheel; then the finger lifts, so the count below stays at three.
                        io.input(app.ultima.domain.ScreenInput.Scroll(0.5f, 0.5f, 0f, 1f))
                        until("wheel arrives") { emulators.inputs.lastOrNull() == app.ultima.domain.ScreenInput.Scroll(0.5f, 0.5f, 0f, 1f) }
                        emulators.inputs.removeAt(emulators.inputs.size - 1)
                        // What a faulty server might hand over in another device's name is not carried out.
                        line.inject(TerminalFrame.ScreenInput(source.deviceId, "emulator-5554", "key", key = "power", viewerDeviceId = "someone-else"))
                        line.inject(TerminalFrame.ScreenInput(source.deviceId, "emulator-9999", "key", key = "power", viewerDeviceId = laptop.deviceId))
                        delay(300)
                        assertEquals(3, emulators.inputs.size)

                        // The viewer leaves with a finger down: the touch is cancelled, recording stops,
                        // and the log has who watched and who controlled, with a count and no content.
                        viewing.cancelAndJoin()
                        until("recording stopped") { emulators.recording.get() == 0 }
                        until("touch cancelled") { emulators.inputs.lastOrNull() == app.ultima.domain.ScreenInput.Touch(TouchPhase.CANCEL, 0f, 0f) }
                        until("logged") { log.lines.size == 2 }
                        assertTrue(connections.active.value.isEmpty())
                        val controlled = log.lines.single { it.kind == TerminalAuditKind.SCREEN_CONTROLLED }
                        val watched = log.lines.single { it.kind == TerminalAuditKind.SCREEN_WATCHED }
                        // A key, a text, a touch and a turn of the wheel.
                        assertEquals(listOf("Laptop", "Pixel_10_Pro", 4L), listOf(controlled.deviceName, controlled.sessionTitle, controlled.bytes))
                        // The screen was still listed, so watching it again works; one that is not offered ends at once.
                        withTimeout(10_000) {
                            watching.view(seen.copy(id = "emulator-9999")).video.collect {}
                        }
                        assertEquals(laptop.deviceId to "Pixel_10_Pro", watched.deviceId to watched.sessionTitle)
                        assertTrue(log.lines.none { "hello" in it.toString() })
                        assertTrue(offering.status.value.watched.isEmpty())

                        // Control is switched off while somebody watches: at once nothing more is carried out.
                        got.clear()
                        viewing = launch { io.video.collect { got += it } }
                        until("recording again") { emulators.recording.get() == 1 }
                        offering.allow(offer = true, control = true)
                        until("control again") { watching.status.value.remote.singleOrNull()?.control == true }
                        io.input(app.ultima.domain.ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.5f))
                        until("finger down") { emulators.inputs.lastOrNull() == app.ultima.domain.ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.5f) }
                        offering.allow(offer = true, control = false)
                        until("view only again") { watching.status.value.remote.singleOrNull()?.control == false }
                        // The finger that was down is lifted off by the source itself.
                        until("touch cancelled by the switch") { emulators.inputs.lastOrNull() == app.ultima.domain.ScreenInput.Touch(TouchPhase.CANCEL, 0f, 0f) }
                        val before = emulators.inputs.size
                        io.input(app.ultima.domain.ScreenInput.Key(ScreenKey.BACK))
                        line.inject(TerminalFrame.ScreenInput(source.deviceId, "emulator-5554", "key", key = "back", viewerDeviceId = laptop.deviceId))
                        delay(300)
                        assertEquals(before, emulators.inputs.size)

                        // The offer is withdrawn: the screen leaves the other device and its video ends by itself.
                        offering.allow(offer = false, control = false)
                        until("withdrawn") { watching.status.value.remote.isEmpty() }
                        withTimeout(15_000) { viewing.join() }
                        until("not recorded") { emulators.recording.get() == 0 }
                        until("not looked for") { emulators.lookers == 0 }

                        // An explicit window share does not switch on emulator discovery or inherit control.
                        val window = DeviceScreen("app-test", "Telegram", 800, 600, true)
                        apps.active.value = WindowOffer(window, false, assertNotNull(emulators.io(emulators.screen.id)))
                        until("window only") { watching.status.value.remote.singleOrNull()?.id == window.id }
                        assertEquals(0, emulators.lookers)
                        val appView = watching.view(watching.status.value.remote.single())
                        val appJob = launch { appView.video.collect {} }
                        until("window recording") { emulators.recording.get() == 1 }
                        offering.allow(true, true)
                        until("independent permissions") {
                            val list = watching.status.value.remote
                            list.size == 2 && list.single { it.id == window.id }.control.not() && list.single { it.id != window.id }.control
                        }
                        apps.stop()
                        withTimeout(10_000) { appJob.join() }
                        until("window removed") { watching.status.value.remote.singleOrNull()?.id == emulators.screen.id }

                        // Reconnecting offers the screen again only if the server still supports encryption.
                        offering.allow(offer = true, control = true)
                        until("listed again") { watching.status.value.remote.isNotEmpty() }
                        // The stream breaks and comes back: the screen is offered again, and whoever
                        // watched is told it ended and can watch again.
                        val resumed = launch { io.video.collect {} }
                        until("recording before the break") { emulators.recording.get() == 1 }
                        line.cut()
                        withTimeout(15_000) { resumed.join() }
                        until("offered again after the break") { watching.status.value.remote.isNotEmpty() && offering.status.value.available }
                        val again = launch { io.video.collect {} }
                        until("recording after the break") { emulators.recording.get() == 1 }
                        again.cancelAndJoin()
                        until("recording stopped again") { emulators.recording.get() == 0 }

                        line.newest = TERMINAL_PROTOCOL_INPUT
                        line.cut()
                        until("screens off") { !offering.status.value.available }
                        until("gone from the viewer") { watching.status.value.remote.isEmpty() }
                        until("no downgrade") { sender.status.value.relay == RelayState.UNSUPPORTED }
                        running.forEach { it.cancelAndJoin() }
                    }
                }
            }
        } finally {
            server.stop(0, 1000)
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
                val line = Line(transport)
                Client(line).use { first ->
                    Client(transport).use { second ->
                        val identities = IdentityService(store)
                        assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                        first.link(connection, second, "Laptop")
                        val (viewer, _) = requireNotNull(second.sync.terminalAccess.first())
                        val source = requireNotNull(first.sync.status().account)

                        val showing = Showing(listOf(viewer.deviceId))
                        val watching = Watching()
                        val sender = DesktopTerminalSharing(Host(), first.sync, line, null, listOf(showing)) { 20 }
                        val receiver = DesktopTerminalSharing(Host(), second.sync, transport, null, listOf(watching)) { 20 }
                        val running = listOf(launch { sender.run() }, launch { receiver.run() })
                        until("both online") { sender.status.value.relay == RelayState.ONLINE && receiver.status.value.relay == RelayState.ONLINE }
                        // The newest protocol was asked for and agreed.
                        assertEquals(listOf(TERMINAL_PROTOCOL_SECURE), line.asked.toList())
                        until("served") { showing.served.toList() == listOf(TERMINAL_PROTOCOL_SECURE) }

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

                        // An older server must never receive cleartext on a fallback connection.
                        line.newest = TERMINAL_PROTOCOL_INPUT
                        line.cut()
                        until("no downgrade") { sender.status.value.relay == RelayState.UNSUPPORTED }
                        assertEquals(listOf(TERMINAL_PROTOCOL_SECURE), showing.served.toList())
                        assertEquals(listOf(TERMINAL_PROTOCOL_SECURE, TERMINAL_PROTOCOL_SECURE), line.asked.toList())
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
                        first.link(connection, second, "Laptop")
                        val (viewer, _) = requireNotNull(second.sync.terminalAccess.first())

                        val host = Host()
                        val part = Part(listOf(viewer.deviceId))
                        val sharing = DesktopTerminalSharing(host, first.sync, line, null, listOf(part)) { 20 }
                        val running = launch { sharing.run() }
                        until("online") { sharing.status.value.relay == RelayState.ONLINE }
                        // Served once, with the protocol agreed for this stream.
                        until("served") { part.served.size == 1 }
                        assertEquals(TERMINAL_PROTOCOL_SECURE, part.served.single())

                        second.watch(transport) { stream ->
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
                            // Transport cancellation must not end the still-active workspace job.
                            line.cut(asCancellation = true)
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
                        first.link(connection, second, "Laptop")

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
                            first.link(connection, third, "Tablet")
                            until("later device included") {
                                source.status.value.shares["t1"]?.recipients?.size == 2
                            }
                        }
                        host.session = host.session.copy(title = "build", label = "build")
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
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            // Simulate an earlier request resolving the name on the same connection.
            install(createApplicationPlugin("ResolveHostForTest") {
                onCall { call -> call.request.local.remoteHost }
            })
            foundation(store)
        }.start()
        try {
            val connection =
                ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                val line = Line(transport)
                Client(line).use { first ->
                    Client(transport).use { second ->
                        val identities = IdentityService(store)
                        assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                        first.link(connection, second, "Laptop")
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
                        val connections = SqlConnectionLog(first.driver, Dispatchers.IO, Alerts())
                        val source = DesktopTerminalSharing(host, first.sync, line, audit, connections = connections) { 20 }
                        val viewer = DesktopTerminalSharing(nothing, second.sync, transport) { 20 }
                        val running = listOf(launch { source.run() }, launch { viewer.run() })
                        until("both online") {
                            listOf(source, viewer).all { it.status.value.relay == RelayState.ONLINE && it.status.value.typingAvailable }
                        }
                        assertEquals(listOf(TERMINAL_PROTOCOL_SECURE), line.asked)
                        assertFailsWith<SyncFailure> { source.allowTyping("t1", true) }

                        // Shared view-only: typing goes nowhere.
                        source.shareWithAll("t1")
                        until("listed") { viewer.status.value.remote.size == 1 }
                        assertFalse(viewer.status.value.remote.single().input)
                        assertFalse(source.status.value.shares.getValue("t1").typing)
                        val io = viewer.view(viewer.status.value.remote.single())
                        val watching = launch(Dispatchers.IO) { io.output.collect {} }
                        until("watching") { source.status.value.shares.getValue("t1").viewers == 1 }
                        assertEquals(laptop, connections.active.value.single().deviceId)
                        assertEquals("127.0.0.1", connections.active.value.single().address)
                        io.input("rm -rf /\n".toByteArray())
                        delay(300)
                        assertEquals("", host.received)

                        // Allowed: keys and a paste larger than one frame reach the session in order.
                        source.allowTyping("t1", true)
                        assertTrue(source.status.value.shares.getValue("t1").typing)
                        assertEquals(null, source.fileRecipient("t1"))
                        until("viewer may type") { viewer.status.value.remote.singleOrNull()?.input == true }
                        io.input("ls\n".toByteArray())
                        val paste = String(CharArray(10_000) { 'a' + it % 26 })
                        io.input(paste.toByteArray())
                        until("typed") { host.received == "ls\n$paste" }
                        assertEquals(laptop, source.fileRecipient("t1"))
                        until("typing just now") { source.status.value.shares.getValue("t1").typingNow == setOf(laptop) }
                        io.resize(100, 30)
                        delay(300)
                        assertEquals(80, host.session.cols)

                        // This host-opened tab stays at its local size until the host opts in.
                        assertEquals(laptop, source.status.value.shares.getValue("t1").fitCandidate)
                        assertFailsWith<SyncFailure> { source.fitToViewer("t1", "another-device", true) }
                        source.fitToViewer("t1", laptop, true)
                        until("viewer resends its viewport") { host.session.cols == 100 && host.session.rows == 30 }
                        assertTrue(source.status.value.shares.getValue("t1").viewerControlsSize)
                        source.fitToViewer("t1", laptop, false)
                        until("host grid restored") { host.session.cols == 80 && host.session.rows == 24 }
                        assertFalse(source.status.value.shares.getValue("t1").viewerControlsSize)

                        // The source checks for itself what a faulty relay might pass on: another
                        // device, another source, a broken payload. A correct frame still works.
                        val before = host.received
                        line.inject(Input(self, "t1", "eA==", "stranger"))
                        line.inject(Input("other-source", "t1", "eA==", laptop))
                        line.inject(Input(self, "t1", "not base64", laptop))
                        line.inject(Input(self, "t1", "", laptop))
                        // Even a well-formed cleartext frame and a replay of real ciphertext are refused.
                        line.inject(Input(self, "t1", "eA==", laptop))
                        val replay = assertNotNull(line.lastInput)
                        assertTrue(replay.counter >= 0)
                        line.inject(replay)
                        io.input("y".toByteArray())
                        until("only the valid frame") { host.received == before + "y" }

                        // Switched off: the viewer's tab returns to view-only and injected input
                        // is dropped as well.
                        source.allowTyping("t1", false)
                        assertEquals(null, source.fileRecipient("t1"))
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
                        source.fitToViewer("t1", laptop, true)
                        io.resize(116, 35)
                        until("viewer controls size again") { host.session.cols == 116 }
                        watching.cancelAndJoin()
                        until("detached") { source.status.value.shares.getValue("t1").viewers == 0 }
                        assertEquals(80 to 24, host.session.cols to host.session.rows)
                        assertFalse(source.status.value.shares.getValue("t1").viewerControlsSize)
                        io.input("x".toByteArray())
                        line.inject(Input(self, "t1", "eA==", laptop))
                        delay(300)
                        assertEquals(before + "yz", host.received)
                        assertEquals(TerminalAuditEntry(TerminalAuditKind.TYPING, audit.recent()[0].startedAt, audit.recent()[0].endedAt, "Terminal 1", laptop, "Laptop", 1), audit.recent()[0])

                        assertTrue(connections.active.value.isEmpty())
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

                        // The older server refuses protocol 4. No session may be shared in cleartext.
                        host.session = host.session.copy(running = true)
                        line.newest = TERMINAL_PROTOCOL
                        line.asked.clear()
                        line.cut()
                        until("no downgrade") { source.status.value.relay == RelayState.UNSUPPORTED }
                        assertEquals(listOf(TERMINAL_PROTOCOL_SECURE), line.asked.toList())
                        assertFalse(source.status.value.typingAvailable)
                        assertTrue(viewer.status.value.remote.isEmpty())
                        assertFailsWith<SyncFailure> { source.allowTyping("t1", true) }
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
                                first.link(connection, client, name)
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
                            assertEquals("Terminal 1", viewer.status.value.remote.single().title)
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
                            io.input("y".toByteArray())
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
                            // Revocation retires the identity immediately, even before a directory
                            // refresh or a relay reply. Re-enabling typing must fail locally.
                            watching.cancelAndJoin()
                            first.sync.revokeDevice(laptop)
                            assertFailsWith<SyncFailure> { source.allowTyping("t1", true) }
                            assertFalse(source.status.value.shares["t1"]?.typing == true)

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
