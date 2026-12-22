package app.ultima.server

import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun interface TerminalAccess {
    /**
     * Active devices of the caller's account, id to name. Throws [ApiFailure] when the caller's own
     * credential is no longer valid, so every call is also a revalidation.
     */
    fun activeDevices(principal: Principal): Map<String, String>
}

/**
 * One device's stream. The route writes [outbound] to the socket and ends when it is closed.
 * [protocol] is the version agreed on the handshake; typing needs [TERMINAL_PROTOCOL_INPUT].
 */
internal class TerminalConnection(val principal: Principal, val protocol: Int = TERMINAL_PROTOCOL, val address: String? = null) {
    val deviceId = principal.deviceId.toString()
    val secure = protocol == TERMINAL_PROTOCOL_SECURE
    var resultWindow = Long.MIN_VALUE
    var resultOffers = 0
    var starter: TerminalStarter? = null
    var emulatorHost: TerminalStarter? = null

    /** Validate only the envelope. The endpoints authenticate and validate the content. */
    fun payloadBytes(data: String, counter: Long): Int {
        val size = terminalPayloadBytes(data)
        if (!secure) return size
        return if (counter < 0) -1 else size - TERMINAL_TAG_BYTES
    }
    val outbound = Channel<TerminalFrame>(OUTBOUND_FRAMES)

    /**
     * Video frames for this device as a viewer (protocol 3), already encoded. Kept apart from
     * [outbound] so that video can never push a terminal frame out, and the other way round.
     */
    val video = Channel<ByteArray>(VIDEO_FRAMES)

    private companion object {
        const val OUTBOUND_FRAMES = 64
        /** About a second of video; a viewer further behind than that waits for a key frame. */
        const val VIDEO_FRAMES = 30
    }
}

/**
 * Forwards terminal frames between devices of one account (ADR-026). Everything lives in memory:
 * nothing is stored, and no frame content is ever logged. A source is never suspended by a slow
 * viewer; a viewer that falls behind is cut off and told to attach again.
 */
internal class TerminalRelay(
    /** Clock for the typing rate limit. */
    private val now: () -> Long = System::currentTimeMillis,
    private val access: TerminalAccess,
) {
    private data class Key(val sourceDeviceId: String, val sessionId: String)

    private class Shared(
        val accountId: UUID,
        val sourceName: String,
        var title: String,
        var cols: Int,
        var rows: Int,
        var recipients: Set<String>,
        val viewers: MutableSet<String> = mutableSetOf(),
    ) {
        /** Protocol 2: recipients that are attached may type (ADR-033). */
        var input = false

        /** Per typing viewer: start of the current one-second window and bytes typed in it. */
        val typed = HashMap<String, LongArray>()

        fun withinRate(viewer: String, bytes: Int, at: Long): Boolean {
            val window = typed.getOrPut(viewer) { longArrayOf(at, 0) }
            if (at - window[0] >= 1000) {
                window[0] = at
                window[1] = 0
            }
            if (window[1] + bytes > TERMINAL_INPUT_BYTES_PER_SECOND) return false
            window[1] += bytes
            return true
        }
    }

    /** An emulator screen a source offers (ADR-039). */
    private class Screen(
        val accountId: UUID,
        val sourceName: String,
        var title: String,
        var width: Int,
        var height: Int,
        var recipients: Set<String>,
        var control: Boolean,
    ) {
        /** Viewer to "nothing is of use to it until the next key frame". A newcomer starts so. */
        val viewers = HashMap<String, Boolean>()
        /** When the source was last asked for a key frame; null before the first time. */
        var asked: Long? = null
        /** Start of the current one-second window and the video bytes sent in it. */
        val sent = longArrayOf(0, 0)
        /** Per viewer: start of the current one-second window and input events in it. */
        val events = HashMap<String, LongArray>()
        /** Per viewer: start of the current window and how often its queue overflowed in it. */
        val overflows = HashMap<String, LongArray>()

        fun leaves(viewer: String) {
            events.remove(viewer)
            overflows.remove(viewer)
        }
    }

    /** Only routing metadata. A viewer can have at most one start in flight. */
    private class Start(val source: String, val id: String, val emulator: Boolean, val results: Boolean,
                        var expected: String = "answer")

    private val starts = mutableMapOf<String, Start>()
    // Retain a brief cooldown even if a viewer reconnects during the exchange.
    private val startTimes = mutableMapOf<String, Long>()
    // Allow a list followed immediately by Start, then limit repeated CLI requests.
    private val previousAvdOffers = mutableMapOf<String, Long>()
    private val gate = Mutex()
    private val connections = HashMap<String, TerminalConnection>()
    private val sessions = LinkedHashMap<Key, Shared>()
    private val screens = LinkedHashMap<Key, Screen>()

    private suspend fun devices(principal: Principal) =
        withContext(Dispatchers.IO) { access.activeDevices(principal) }

    /** A second stream from the same device replaces the first. */
    suspend fun connect(principal: Principal, protocol: Int = TERMINAL_PROTOCOL, address: String? = null): TerminalConnection {
        require(protocol in TERMINAL_PROTOCOL..TERMINAL_PROTOCOL_SECURE)
        devices(principal)
        val connection = TerminalConnection(principal, protocol, address)
        gate.withLock {
            connections[connection.deviceId]?.let { remove(it, "source_offline") }
            connections[connection.deviceId] = connection
            send(connection, Hello(protocol, emulatorStarts = connection.secure, results = connection.secure))
            send(connection, directory(connection))
        }
        return connection
    }

    suspend fun disconnect(connection: TerminalConnection) =
        gate.withLock { remove(connection, "source_offline") }

    /** Called when a device is revoked: its stream ends and it can no longer be a recipient. */
    suspend fun drop(deviceId: String) =
        gate.withLock {
            connections[deviceId]?.let { remove(it, "source_offline") }
            val accounts = mutableSetOf<UUID>()
            sessions.values
                .filter { deviceId in it.recipients }
                .forEach {
                    it.recipients -= deviceId
                    accounts += it.accountId
                }
            screens.values
                .filter { deviceId in it.recipients }
                .forEach {
                    it.recipients -= deviceId
                    accounts += it.accountId
                }
            accounts.forEach(::pushDirectories)
        }

    /** Safety net for a revocation the hook did not see; ends streams of invalid credentials. */
    suspend fun revalidate() {
        val open = gate.withLock {
            val at = now()
            startTimes.entries.removeAll {
                val timeout = if (starts[it.key]?.emulator == true) EMULATOR_TIMEOUT_MILLIS else START_TIMEOUT_MILLIS
                at - it.value !in 0 until timeout
            }
            starts.keys.retainAll(startTimes.keys)
            previousAvdOffers.keys.retainAll(startTimes.keys)
            connections.values.toList()
        }
        for (connection in open) {
            try {
                devices(connection.principal)
            } catch (_: ApiFailure) {
                gate.withLock { remove(connection, "source_offline") }
            }
        }
    }

    suspend fun closeAll() =
        gate.withLock { connections.values.toList().forEach { remove(it, "source_offline") } }

    private suspend inline fun active(connection: TerminalConnection, block: () -> Unit) =
        gate.withLock {
            if (connections[connection.deviceId] === connection) block()
        }

    suspend fun handle(connection: TerminalConnection, frame: TerminalFrame) {
        when (frame) {
            is StartOffer -> startOffer(connection, frame)
            is StartExchange -> active(connection) { startExchange(connection, frame) }
            is Exchange -> active(connection) { exchange(connection, frame) }
            is Publish -> publish(connection, frame)
            is Unpublish ->
                active(connection) {
                    val key = Key(connection.deviceId, frame.sessionId)
                    sessions.remove(key)?.let {
                        closed(key, it, "unpublished")
                        pushDirectories(it.accountId)
                    }
                }
            is Output ->
                active(connection) {
                    val bytes = connection.payloadBytes(frame.data, frame.counter)
                    if (bytes !in 0..TERMINAL_OUTPUT_MAX_BYTES || frame.seq < 0)
                        return send(connection, Failure("limit_exceeded"))
                    val shared = sessions[Key(connection.deviceId, frame.sessionId)] ?: return
                    val forwarded = frame.copy(sourceDeviceId = connection.deviceId)
                    shared.viewers.toList().forEach { viewer ->
                        connections[viewer]?.let { send(it, forwarded) }
                    }
                }
            is Resized ->
                active(connection) {
                    if (!validSize(frame.cols, frame.rows) ||
                        (connection.secure && connection.payloadBytes(frame.data, frame.counter) != 0))
                        return send(connection, Failure("invalid_frame"))
                    val shared = sessions[Key(connection.deviceId, frame.sessionId)] ?: return
                    shared.cols = frame.cols
                    shared.rows = frame.rows
                    val forwarded = frame.copy(sourceDeviceId = connection.deviceId)
                    shared.viewers.toList().forEach { viewer ->
                        connections[viewer]?.let { send(it, forwarded) }
                    }
                }
            is Snapshot ->
                active(connection) {
                    val bytes = connection.payloadBytes(frame.data, frame.counter)
                    if (bytes !in 0..TERMINAL_SNAPSHOT_MAX_BYTES || frame.seq < 0)
                        return send(connection, Failure("limit_exceeded"))
                    val shared = sessions[Key(connection.deviceId, frame.sessionId)] ?: return
                    if (frame.viewerDeviceId !in shared.viewers) return
                    connections[frame.viewerDeviceId]?.let {
                        send(it, frame.copy(sourceDeviceId = connection.deviceId))
                    }
                }
            is Input -> active(connection) { input(connection, frame) }
            is Attach -> attach(connection, frame)
            is Detach ->
                active(connection) {
                    val key = Key(frame.sourceDeviceId, frame.sessionId)
                    sessions[key]?.typed?.remove(connection.deviceId)
                    if (sessions[key]?.viewers?.remove(connection.deviceId) == true)
                        connections[key.sourceDeviceId]?.let {
                            send(it, ViewerDetached(key.sessionId, connection.deviceId))
                        }
                }
            is ScreenPublish -> publishScreen(connection, frame)
            is ScreenUnpublish ->
                active(connection) {
                    val key = Key(connection.deviceId, frame.screenId)
                    screens.remove(key)?.let {
                        closedScreen(key, it, "unpublished")
                        pushDirectories(it.accountId)
                    }
                }
            is ScreenAttach -> attachScreen(connection, frame)
            is ScreenDetach ->
                active(connection) {
                    val key = Key(frame.sourceDeviceId, frame.screenId)
                    val screen = screens[key] ?: return@active
                    screen.leaves(connection.deviceId)
                    if (screen.viewers.remove(connection.deviceId) != null)
                        connections[key.sourceDeviceId]?.let {
                            send(it, ScreenViewerDetached(key.sessionId, connection.deviceId))
                        }
                }
            is ScreenKeyRequest ->
                active(connection) {
                    // Only a viewer that is watching may ask, and it then waits for that key frame.
                    val key = Key(frame.sourceDeviceId, frame.screenId)
                    val screen = screens[key] ?: return@active
                    if (connection.deviceId !in screen.viewers) return@active
                    screen.viewers[connection.deviceId] = true
                    askForKeyFrame(key, screen)
                }
            is ScreenInput -> active(connection) { screenInput(connection, frame) }
            else -> active(connection) { send(connection, Failure("invalid_frame")) }
        }
    }

    private suspend fun startOffer(connection: TerminalConnection, frame: StartOffer) {
        if (!connection.secure) return active(connection) { send(connection, Failure("invalid_frame")) }
        val listing = if (frame.enabled) {
            val name = devices(connection.principal)[connection.deviceId] ?: return
            TerminalStarter(connection.deviceId, name, frame.password)
        } else null
        active(connection) {
            if (frame.emulator) {
                if (listing == connection.emulatorHost) return@active
                connection.emulatorHost = listing
            } else {
                if (listing == connection.starter) return@active
                connection.starter = listing
            }
            // The host checks file access independently, including after a start policy change.
            starts.values.removeAll { !it.results && it.source == connection.deviceId && it.emulator == frame.emulator }
            pushDirectories(connection.principal.accountId)
        }
    }

    /** The source authorizes starts. The relay binds each step to the live pair and request. */
    private fun startExchange(connection: TerminalConnection, frame: StartExchange) {
        val results = frame.kind.startsWith("files_")
        val kind = frame.kind.removePrefix("files_")
        if (results && frame.emulator) return send(connection, Failure("invalid_frame"))
        val fromViewer = when (kind) {
            "offer", "request" -> true
            "answer", "result" -> false
            else -> return send(connection, Failure("invalid_frame"))
        }
        if (!connection.secure || frame.requestId.length != 36 ||
            runCatching { UUID.fromString(frame.requestId).toString() }.getOrNull() != frame.requestId ||
            terminalPayloadBytes(frame.data) !in 1..(if (results && kind == "result") 270000 else START_MAX_BYTES) ||
            runCatching { Base64.getDecoder().decode(frame.data) }.isFailure
        ) return send(connection, Failure("invalid_frame"))
        val source = connections[frame.sourceDeviceId]
        val viewer = connections[frame.viewerDeviceId]
        if (source == null || viewer == null || source === viewer || !viewer.secure ||
            (!results && (if (frame.emulator) source.emulatorHost else source.starter) == null) ||
            source.principal.accountId != viewer.principal.accountId ||
            connection !== (if (fromViewer) viewer else source)
        ) return send(connection, Failure(if (results) "files_unavailable" else if (frame.emulator) "avd_unavailable" else "start_unavailable"))

        val id = if (results) "files/${viewer.deviceId}" else if (frame.emulator) "avd/${viewer.deviceId}" else viewer.deviceId
        val timeout = if (frame.emulator) EMULATOR_TIMEOUT_MILLIS else START_TIMEOUT_MILLIS
        val at = now()
        val previous = startTimes[id]
        if (kind == "offer") {
            if (results) {
                if (at - viewer.resultWindow !in 0L..999L) {
                    viewer.resultWindow = at
                    viewer.resultOffers = 0
                }
                if (++viewer.resultOffers > 64) return send(viewer, Failure("files_unavailable"))
            }
            val cooldown = if (frame.emulator) previousAvdOffers[id] else previous
            if (!results && cooldown != null && at - cooldown in 0 until (if (frame.emulator) 1_000L else START_INTERVAL_MILLIS))
                return send(connection, Failure(if (frame.emulator) "avd_busy" else "start_busy"))
            if (frame.emulator && previous != null) previousAvdOffers[id] = previous
            startTimes[id] = at
            starts[id] = Start(source.deviceId, frame.requestId, frame.emulator, results)
        } else {
            val start = starts[id]
            if (start == null || start.source != source.deviceId || start.id != frame.requestId ||
                start.expected != kind || previous == null || at - previous !in 0 until timeout
            ) return send(connection, Failure(if (results) "files_unavailable" else if (frame.emulator) "avd_unavailable" else "start_unavailable"))
            when (kind) {
                "answer" -> start.expected = "request"
                "request" -> start.expected = "result"
                "result" -> starts.remove(id)
            }
        }
        send(if (fromViewer) source else viewer, frame)
    }

    /** The sender must be the named endpoint and the viewer must still be attached. */
    private fun exchange(connection: TerminalConnection, frame: Exchange) {
        if (!connection.secure || terminalPayloadBytes(frame.data) !in 1..1024 ||
            (frame.qualityProof.isNotEmpty() &&
                (!frame.screen || frame.kind != "ready" || terminalPayloadBytes(frame.qualityProof) != 16))
        )
            return send(connection, Failure("invalid_frame"))
        val fromViewer = when (frame.kind) {
            "offer", "ready" -> true
            "answer", "key" -> false
            else -> return send(connection, Failure("invalid_frame"))
        }
        val source = connections[frame.sourceDeviceId]
        val viewer = connections[frame.viewerDeviceId]
        val key = Key(frame.sourceDeviceId, frame.id)
        val attached =
            if (frame.screen) screens[key]?.viewers?.containsKey(frame.viewerDeviceId)
            else sessions[key]?.viewers?.contains(frame.viewerDeviceId)
        if (
            source == null || viewer == null || !source.secure || !viewer.secure ||
                source.principal.accountId != viewer.principal.accountId ||
                connection !== (if (fromViewer) viewer else source) || attached != true
        )
            return send(connection, Failure("forbidden"))
        val address = viewer.address.takeIf { frame.kind == "ready" }
        send(if (fromViewer) source else viewer, frame.copy(viewerAddress = address))
    }

    /**
     * A video frame from a source. It goes to every viewer that can use it: one that waits for a
     * key frame gets nothing else, and one whose queue is full is made to wait for the next key
     * frame, which the source is asked for. Nothing is stored or logged.
     */
    suspend fun handleVideo(connection: TerminalConnection, bytes: ByteArray) {
        val frame = decodeScreenVideoFrame(bytes, encrypted = connection.secure)
        active(connection) {
            if (connection.protocol < TERMINAL_PROTOCOL_SCREENS || frame == null || frame.sourceDeviceId.isNotEmpty())
                return send(connection, Failure("invalid_frame"))
            val key = Key(connection.deviceId, frame.screenId)
            val screen = screens[key] ?: return
            val at = now()
            if (at - screen.sent[0] !in 0 until 1000) {
                screen.sent[0] = at
                screen.sent[1] = 0
            }
            if (screen.sent[1] + frame.data.size > SCREEN_VIDEO_BYTES_PER_SECOND) {
                // What follows builds on the frame that is dropped here.
                screen.viewers.keys.toList().forEach { screen.viewers[it] = true }
                return send(connection, Failure("limit_exceeded"))
            }
            screen.sent[1] += frame.data.size
            if (screen.viewers.isEmpty()) return
            val forwarded =
                ScreenVideoFrame(connection.deviceId, frame.screenId, frame.sequence, frame.keyFrame, frame.data).encode()
            for ((viewer, waiting) in screen.viewers.toList()) {
                if (waiting && !frame.keyFrame) continue
                val to = connections[viewer] ?: continue
                if (to.video.trySend(forwarded).isSuccess) {
                    screen.viewers[viewer] = false
                    continue
                }
                if (to.video.isClosedForSend) continue
                // Too slow: what waits for it is of no use any more, on any screen it watches.
                while (to.video.tryReceive().isSuccess) Unit
                // A copy: telling a source may end its stream, which changes the map.
                for ((other, watched) in screens.entries.toList()) {
                    if (viewer !in watched.viewers) continue
                    watched.viewers[viewer] = true
                    if (other != key) askForKeyFrame(other, watched)
                }
                // A viewer that keeps falling behind would make the source start its recording
                // over and over for everybody; it is told to leave instead.
                val window = screen.overflows.getOrPut(viewer) { longArrayOf(at, 0) }
                if (at - window[0] !in 0 until SLOW_WINDOW_MILLIS) {
                    window[0] = at
                    window[1] = 0
                }
                if (++window[1] >= SLOW_OVERFLOWS) {
                    screen.viewers -= viewer
                    screen.leaves(viewer)
                    send(to, ScreenClosed(key.sourceDeviceId, key.sessionId, "viewer_slow"))
                    send(connection, ScreenViewerDetached(key.sessionId, viewer))
                } else if (frame.keyFrame && to.video.trySend(forwarded).isSuccess) {
                    // The queue is empty now, and a key frame is what it was waiting for.
                    screen.viewers[viewer] = false
                }
            }
            // Asked again with every frame somebody cannot use, so a request that came too soon
            // after the last one is made later instead of never.
            if (screen.viewers.values.any { it }) askForKeyFrame(key, screen)
        }
    }

    /** At most about once a second per screen; the source restarts its recording for it. */
    private fun askForKeyFrame(key: Key, screen: Screen) {
        val at = now()
        screen.asked?.let { if (at - it in 0 until KEY_REQUEST_MILLIS) return }
        screen.asked = at
        connections[key.sourceDeviceId]?.let { send(it, ScreenKeyRequest(key.sessionId)) }
    }

    /**
     * Input goes only to the source of the screen, only from a recipient of the same account that
     * is watching now, and only while the source allows control. Called with the gate held.
     */
    private fun screenInput(connection: TerminalConnection, frame: ScreenInput) {
        if (connection.secure) {
            val envelope = ScreenInput(frame.sourceDeviceId, frame.screenId, "sealed", counter = frame.counter, data = frame.data)
            if (frame != envelope || connection.payloadBytes(frame.data, frame.counter) !in 1..SCREEN_INPUT_ENCODED_MAX_BYTES)
                return send(connection, Failure("invalid_frame"))
        } else if (connection.protocol < TERMINAL_PROTOCOL_SCREENS || !frame.wellFormed())
            return send(connection, Failure("invalid_frame"))
        val screen = screens[Key(frame.sourceDeviceId, frame.screenId)]
        if (
            screen == null ||
                !screen.control ||
                screen.accountId != connection.principal.accountId ||
                connection.deviceId !in screen.recipients ||
                connection.deviceId !in screen.viewers
        )
            return send(connection, Failure("input_refused"))
        val at = now()
        val window = screen.events.getOrPut(connection.deviceId) { longArrayOf(at, 0) }
        if (at - window[0] !in 0 until 1000) {
            window[0] = at
            window[1] = 0
        }
        if (window[1] >= SCREEN_INPUT_EVENTS_PER_SECOND) return send(connection, Failure("input_refused"))
        window[1]++
        // Only the fields its kind has are passed on, so nothing rides along in an unused one.
        val passed =
            when (frame.kind) {
                "sealed" -> frame
                "touch" -> ScreenInput(frame.sourceDeviceId, frame.screenId, "touch", phase = frame.phase, x = frame.x, y = frame.y)
                "key" -> ScreenInput(frame.sourceDeviceId, frame.screenId, "key", key = frame.key)
                "scroll" -> ScreenInput(frame.sourceDeviceId, frame.screenId, "scroll", x = frame.x, y = frame.y, dx = frame.dx, dy = frame.dy)
                else -> ScreenInput(frame.sourceDeviceId, frame.screenId, "text", text = frame.text)
            }
        connections[frame.sourceDeviceId]?.let { send(it, passed.copy(viewerDeviceId = connection.deviceId)) }
    }

    private suspend fun publishScreen(connection: TerminalConnection, frame: ScreenPublish) {
        val recipients = frame.recipients.toSet()
        if (
            connection.protocol < TERMINAL_PROTOCOL_SCREENS ||
                // In bytes, as the video frames carry it.
                frame.screenId.encodeToByteArray().size !in 1..SCREEN_ID_MAX_CHARS ||
                frame.title.length !in 1..TERMINAL_TITLE_MAX_CHARS ||
                frame.width !in 1..SCREEN_MAX_SIDE ||
                frame.height !in 1..SCREEN_MAX_SIDE ||
                recipients.isEmpty() ||
                recipients.size != frame.recipients.size ||
                recipients.size > 32
        )
            return gate.withLock { send(connection, Failure("invalid_frame")) }
        val active = devices(connection.principal)
        gate.withLock {
            if (connections[connection.deviceId] !== connection) return
            val key = Key(connection.deviceId, frame.screenId)
            if (connection.deviceId in recipients || !active.keys.containsAll(recipients)) {
                // As for terminals: an offer the source can no longer change is withdrawn whole.
                screens.remove(key)?.let {
                    closedScreen(key, it, "unpublished")
                    pushDirectories(it.accountId)
                }
                return send(connection, Failure("forbidden"))
            }
            val existing = screens[key]
            if (
                existing == null &&
                    screens.keys.count { it.sourceDeviceId == connection.deviceId } >= SCREEN_MAX_PUBLISHED
            )
                return send(connection, Failure("limit_exceeded"))
            val screen =
                existing
                    ?: Screen(
                            connection.principal.accountId,
                            active[connection.deviceId].orEmpty(),
                            frame.title,
                            frame.width,
                            frame.height,
                            recipients,
                            frame.control,
                        )
                        .also { screens[key] = it }
            screen.title = frame.title
            screen.width = frame.width
            screen.height = frame.height
            screen.recipients = recipients
            screen.control = frame.control
            screen.events.keys.retainAll(recipients)
            screen.overflows.keys.retainAll(recipients)
            screen.viewers.keys
                .filter { it !in recipients }
                .forEach { viewer ->
                    screen.viewers -= viewer
                    connections[viewer]?.let {
                        send(it, ScreenClosed(key.sourceDeviceId, key.sessionId, "access_removed"))
                    }
                    send(connection, ScreenViewerDetached(key.sessionId, viewer))
                }
            pushDirectories(screen.accountId)
        }
    }

    private suspend fun attachScreen(connection: TerminalConnection, frame: ScreenAttach) {
        devices(connection.principal)
        gate.withLock {
            if (connections[connection.deviceId] !== connection) return
            val key = Key(frame.sourceDeviceId, frame.screenId)
            val screen = screens[key]
            if (
                connection.protocol < TERMINAL_PROTOCOL_SCREENS ||
                    screen == null ||
                    screen.accountId != connection.principal.accountId ||
                    connection.deviceId !in screen.recipients
            )
                return send(connection, Failure("forbidden"))
            if (connection.deviceId !in screen.viewers && screen.viewers.size >= SCREEN_MAX_VIEWERS)
                return send(connection, Failure("limit_exceeded"))
            // Waits for a key frame, which the source makes when it hears of the newcomer. One
            // that is watching already only asks again, no more often than anybody may.
            val watching = connection.deviceId in screen.viewers
            screen.viewers[connection.deviceId] = true
            if (watching) askForKeyFrame(key, screen)
            else {
                // Hearing of a newcomer is a request for a key frame already; the frames still
                // on their way from the old recording need not ask a second time.
                screen.asked = now()
                connections[key.sourceDeviceId]?.let {
                    send(it, ScreenViewerAttached(key.sessionId, connection.deviceId))
                }
            }
        }
    }

    private fun closedScreen(key: Key, screen: Screen, reason: String) {
        screen.viewers.keys.toList().forEach { viewer ->
            connections[viewer]?.let { send(it, ScreenClosed(key.sourceDeviceId, key.sessionId, reason)) }
        }
        screen.viewers.clear()
    }

    /**
     * Typed bytes go only to the source of the session, only from a recipient of the same account
     * that is attached now, and only while the source allows typing. Called with the gate held.
     */
    private fun input(connection: TerminalConnection, frame: Input) {
        if (connection.protocol < TERMINAL_PROTOCOL_INPUT) return send(connection, Failure("invalid_frame"))
        val bytes = connection.payloadBytes(frame.data, frame.counter)
        if (bytes !in 1..TERMINAL_INPUT_MAX_BYTES) return send(connection, Failure("invalid_frame"))
        val shared = sessions[Key(frame.sourceDeviceId, frame.sessionId)]
        if (
            shared == null ||
                !shared.input ||
                shared.accountId != connection.principal.accountId ||
                connection.deviceId !in shared.recipients ||
                connection.deviceId !in shared.viewers
        )
            return send(connection, Failure("input_refused"))
        if (!shared.withinRate(connection.deviceId, bytes, now())) return send(connection, Failure("input_refused"))
        connections[frame.sourceDeviceId]?.let { send(it, frame.copy(viewerDeviceId = connection.deviceId)) }
    }

    private suspend fun publish(connection: TerminalConnection, frame: Publish) {
        val recipients = frame.recipients.toSet()
        if (frame.input && connection.protocol < TERMINAL_PROTOCOL_INPUT)
            return gate.withLock { send(connection, Failure("invalid_frame")) }
        if (
            frame.sessionId.length !in 1..64 ||
                frame.title.length !in 1..TERMINAL_TITLE_MAX_CHARS ||
                !validSize(frame.cols, frame.rows) ||
                recipients.isEmpty() ||
                recipients.size != frame.recipients.size ||
                recipients.size > 32
        )
            return gate.withLock { send(connection, Failure("invalid_frame")) }
        val active = devices(connection.principal)
        gate.withLock {
            if (connections[connection.deviceId] !== connection) return
            val key = Key(connection.deviceId, frame.sessionId)
            if (connection.deviceId in recipients || !active.keys.containsAll(recipients)) {
                // A share the source can no longer change must not keep its old state, typing
                // included: it is withdrawn, and the source has to share it again.
                sessions.remove(key)?.let {
                    closed(key, it, "unpublished")
                    pushDirectories(it.accountId)
                }
                return send(connection, Failure("forbidden"))
            }
            val existing = sessions[key]
            if (
                existing == null &&
                    sessions.keys.count { it.sourceDeviceId == connection.deviceId } >=
                        TERMINAL_MAX_PUBLISHED
            )
                return send(connection, Failure("limit_exceeded"))
            val shared =
                existing
                    ?: Shared(
                            connection.principal.accountId,
                            active[connection.deviceId].orEmpty(),
                            frame.title,
                            frame.cols,
                            frame.rows,
                            recipients,
                        )
                        .also { sessions[key] = it }
            shared.title = frame.title
            shared.cols = frame.cols
            shared.rows = frame.rows
            shared.recipients = recipients
            shared.input = frame.input
            shared.typed.keys.retainAll(recipients)
            shared.viewers
                .filter { it !in recipients }
                .forEach { viewer ->
                    shared.viewers -= viewer
                    connections[viewer]?.let {
                        send(it, Closed(key.sourceDeviceId, key.sessionId, "access_removed"))
                    }
                    send(connection, ViewerDetached(key.sessionId, viewer))
                }
            pushDirectories(shared.accountId)
        }
    }

    private suspend fun attach(connection: TerminalConnection, frame: Attach) {
        devices(connection.principal)
        gate.withLock {
            if (connections[connection.deviceId] !== connection) return
            val key = Key(frame.sourceDeviceId, frame.sessionId)
            val shared = sessions[key]
            if (
                shared == null ||
                    shared.accountId != connection.principal.accountId ||
                    connection.deviceId !in shared.recipients
            )
                return send(connection, Failure("forbidden"))
            if (
                connection.deviceId !in shared.viewers &&
                    shared.viewers.size >= TERMINAL_MAX_VIEWERS
            )
                return send(connection, Failure("limit_exceeded"))
            shared.viewers += connection.deviceId
            // Sent on a repeated attach too: that is how a viewer asks for a fresh snapshot.
            connections[key.sourceDeviceId]?.let {
                send(it, ViewerAttached(key.sessionId, connection.deviceId))
            }
        }
    }

    private fun validSize(cols: Int, rows: Int) =
        cols in 1..TERMINAL_MAX_COLUMNS && rows in 1..TERMINAL_MAX_ROWS

    private fun directory(connection: TerminalConnection) =
        Directory(
            sessions
                .filter { (_, shared) ->
                    shared.accountId == connection.principal.accountId &&
                        connection.deviceId in shared.recipients
                }
                .map { (key, shared) ->
                    TerminalSource(
                        key.sourceDeviceId,
                        shared.sourceName,
                        key.sessionId,
                        shared.title,
                        shared.cols,
                        shared.rows,
                        input = shared.input && connection.protocol >= TERMINAL_PROTOCOL_INPUT,
                    )
                },
            // Only to a device that knows what a screen is.
            if (connection.protocol < TERMINAL_PROTOCOL_SCREENS) emptyList()
            else
                screens
                    .filter { (_, screen) ->
                        screen.accountId == connection.principal.accountId &&
                            connection.deviceId in screen.recipients
                    }
                    .map { (key, screen) ->
                        ScreenSource(
                            key.sourceDeviceId,
                            screen.sourceName,
                            key.sessionId,
                            screen.title,
                            screen.width,
                            screen.height,
                            screen.control,
                        )
                    },
            emulatorHosts = if (!connection.secure) emptyList() else connections.values
                .filter { it !== connection && it.principal.accountId == connection.principal.accountId }
                .mapNotNull { it.emulatorHost }
                .sortedBy { it.deviceId },
            starters = if (!connection.secure) emptyList() else connections.values
                .filter { it !== connection && it.principal.accountId == connection.principal.accountId }
                .mapNotNull { it.starter }
                .sortedBy { it.deviceId },
        )

    private fun pushDirectories(accountId: UUID) =
        connections.values
            .filter { it.principal.accountId == accountId }
            .forEach { send(it, directory(it)) }

    private fun closed(key: Key, shared: Shared, reason: String) {
        shared.viewers.toList().forEach { viewer ->
            connections[viewer]?.let { send(it, Closed(key.sourceDeviceId, key.sessionId, reason)) }
        }
        shared.viewers.clear()
    }

    /** Ends one stream and everything that depended on it. A replaced stream only closes. */
    private fun remove(connection: TerminalConnection, reason: String) {
        connection.outbound.close()
        connection.video.close()
        if (connections[connection.deviceId] !== connection) return
        connections.remove(connection.deviceId)
        starts.remove(connection.deviceId)
        starts.remove("avd/${connection.deviceId}")
        starts.remove("files/${connection.deviceId}")
        starts.values.removeAll { it.source == connection.deviceId }
        val published = sessions.filterKeys { it.sourceDeviceId == connection.deviceId }
        published.keys.forEach(sessions::remove)
        published.forEach { (key, shared) -> closed(key, shared, reason) }
        val offered = screens.filterKeys { it.sourceDeviceId == connection.deviceId }
        offered.keys.forEach(screens::remove)
        offered.forEach { (key, screen) -> closedScreen(key, screen, reason) }
        if (published.isNotEmpty() || offered.isNotEmpty() || connection.starter != null || connection.emulatorHost != null)
            pushDirectories(connection.principal.accountId)
        stopViewing(connection)
        // Screens it watched: the source stops recording when nobody is left. A copy, because
        // telling a source may end its stream, which changes the map.
        for ((key, screen) in screens.entries.toList()) {
            screen.leaves(connection.deviceId)
            if (screen.viewers.remove(connection.deviceId) != null)
                connections[key.sourceDeviceId]?.let {
                    send(it, ScreenViewerDetached(key.sessionId, connection.deviceId))
                }
        }
    }

    private fun stopViewing(connection: TerminalConnection): List<Key> {
        val watched = sessions.filter { connection.deviceId in it.value.viewers }.keys.toList()
        watched.forEach { key ->
            sessions[key]?.typed?.remove(connection.deviceId)
            sessions[key]?.viewers?.remove(connection.deviceId)
            connections[key.sourceDeviceId]?.let {
                send(it, ViewerDetached(key.sessionId, connection.deviceId))
            }
        }
        return watched
    }

    private companion object {
        const val START_INTERVAL_MILLIS = 5_000L
        const val EMULATOR_TIMEOUT_MILLIS = 340_000L
        const val START_TIMEOUT_MILLIS = 30_000L
        const val START_MAX_BYTES = 2_048
        const val KEY_REQUEST_MILLIS = 1_000L
        /** A viewer whose queue overflows this often within the window is told to leave. */
        const val SLOW_OVERFLOWS = 5
        const val SLOW_WINDOW_MILLIS = 20_000L
    }

    /** Never suspends. A full buffer cuts a viewer off for a resync, or ends any other stream. */
    private fun send(connection: TerminalConnection, frame: TerminalFrame) {
        if (connection.outbound.trySend(frame).isSuccess || connection.outbound.isClosedForSend)
            return
        // Never discard queued handshakes or detach notices. Reconnect with fresh keys.
        if (connection.secure) return remove(connection, "source_offline")
        val watched = stopViewing(connection)
        // Starting over from a new terminal snapshot is only safe when nothing else was waiting
        // in the queue: a device that offers or watches a screen would lose frames it cannot
        // ask for again, so its stream ends and it connects anew.
        val screened =
            screens.any { (key, screen) -> key.sourceDeviceId == connection.deviceId || connection.deviceId in screen.viewers }
        if (watched.isEmpty() || screened) return remove(connection, "source_offline")
        while (connection.outbound.tryReceive().isSuccess) Unit
        watched.forEach {
            connection.outbound.trySend(Resync(it.sourceDeviceId, it.sessionId))
        }
    }
}
