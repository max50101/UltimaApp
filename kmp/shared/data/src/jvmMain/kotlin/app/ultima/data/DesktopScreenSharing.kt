package app.ultima.data

import app.ultima.domain.ApplicationWindows
import app.ultima.domain.DeviceScreen
import app.ultima.domain.DeviceScreenHost
import app.ultima.domain.DeviceScreenIo
import app.ultima.domain.PairedDevice
import app.ultima.domain.RemoteScreen
import app.ultima.domain.ScreenInput as ScreenEvent
import app.ultima.domain.ScreenKey
import app.ultima.domain.ScreenPicture
import app.ultima.domain.ScreenSharing
import app.ultima.domain.ScreenSharingStatus
import app.ultima.domain.ScreenQuality
import app.ultima.domain.ScreenVideoUnit
import app.ultima.domain.TerminalAudit
import app.ultima.domain.TerminalAuditEntry
import app.ultima.domain.TerminalAuditKind
import app.ultima.domain.TouchPhase
import app.ultima.protocol.SCREEN_MAX_PUBLISHED
import app.ultima.protocol.SCREEN_VIDEO_MAX_BYTES
import app.ultima.protocol.ScreenVideoFrame
import app.ultima.protocol.TERMINAL_PROTOCOL_SCREENS
import app.ultima.protocol.TERMINAL_TITLE_MAX_CHARS
import app.ultima.protocol.TerminalFrame
import app.ultima.protocol.TerminalFrame.*
import app.ultima.protocol.decodeScreenVideoFrame
import app.ultima.protocol.wellFormed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Both sides of showing an emulator to another device (ADR-039), on the stream terminal sharing
 * keeps.
 *
 * As a source it offers this computer's running emulators to the account's other devices while
 * the user allows it, records a screen only while one of them watches, and passes their input on
 * only while the user allows control and only from a device that is watching. The server checks
 * the same; this side checks again, so a faulty server cannot drive an emulator that does not
 * allow it. Who watched and who controlled, and when, goes to the local log; never a picture and
 * never what was typed.
 *
 * As a viewer it lists what others offer and gives each screen as video. A viewer that misses a
 * frame takes nothing more until the next key frame and asks for one.
 */
class DesktopScreenSharing(
    private val host: DeviceScreenHost,
    /** The account's other devices; revoked ones are left out here. */
    private val devices: suspend () -> List<PairedDevice>,
    private val audit: TerminalAudit? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val devicesMillis: Long = 10_000,
    private val applications: ApplicationWindows? = null,
    private val connections: SqlConnectionLog? = null,
) : ScreenSharing, RelayPart {
    /** With the devices the account has paired, as the server stream of [sync] sees them. */
    constructor(host: DeviceScreenHost, sync: SqlServerSync, audit: TerminalAudit? = null, applications: ApplicationWindows? = null,
        connections: SqlConnectionLog? = null) :
        this(host, { sync.pairedDevices() }, audit, applications = applications, connections = connections)

    override val protocol = TERMINAL_PROTOCOL_SCREENS

    private class Viewer(val name: String, val since: Long) {
        var quality = ScreenQuality.BALANCED
        var events = 0L
        var controlSince = 0L
        /** A touch this device began and has not ended. */
        var touching = false
    }

    private class Offered(var screen: DeviceScreen, var recipients: List<String>, var control: Boolean) {
        val viewers = LinkedHashMap<String, Viewer>()
        val quality = MutableStateFlow(ScreenQuality.BALANCED)
        var pump: Job? = null
    }

    private data class Key(val sourceDeviceId: String, val screenId: String)

    /** One collector of a remote screen. */
    private inner class Watch(val key: Key, val to: ProducerScope<ScreenVideoUnit>) {
        val ended = Job()
        private var next = -1L
        private var waiting = true

        fun offer(frame: ScreenVideoFrame) {
            // A frame missed on the way shows as a jump in the numbers; every frame after it
            // builds on the missing one.
            if (!frame.keyFrame && (waiting || frame.sequence != next)) {
                waiting = true
                return askForKeyFrame(key)
            }
            if (to.trySend(ScreenVideoUnit(frame.sequence, frame.keyFrame, frame.data)).isSuccess) {
                waiting = false
                next = frame.sequence + 1
            } else {
                waiting = true
                askForKeyFrame(key)
            }
        }
    }

    private val gate = Mutex()
    /** Log lines made while the gate was held; written once it is free, so the database never holds the stream up. */
    private val unwritten = java.util.concurrent.ConcurrentLinkedQueue<TerminalAuditEntry>()

    /**
     * Changes the state as one step that is never left half done: a cancelled caller finishes it
     * first. What it logs is written afterwards.
     */
    private suspend fun <T> change(block: suspend () -> T): T {
        val result = withContext(NonCancellable) { gate.withLock { block() } }
        while (true) log(unwritten.poll() ?: break)
        return result
    }

    private var offer = false
    private var control = false
    private val changed = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var line: RelayLine? = null
    /** Where recordings are sent from; ends with the stream, and they with it. */
    @Volatile private var serving: kotlinx.coroutines.CoroutineScope? = null
    private val offered = LinkedHashMap<String, Offered>()
    private val watches = HashMap<Key, MutableSet<Watch>>()
    private val asked = java.util.concurrent.ConcurrentHashMap<Key, Long>()
    private var remote = emptyList<RemoteScreen>()
    private var available = false
    /** Whether [remote] came on the stream that is open now. */
    private var listed = false
    private val state = MutableStateFlow(ScreenSharingStatus())
    override val status: StateFlow<ScreenSharingStatus> = state.asStateFlow()

    /** Called with the gate held, or where nothing else changes the fields. */
    private fun announce() {
        state.value =
            ScreenSharingStatus(
                remote,
                offered.filterValues { it.viewers.isNotEmpty() }.mapValues { (_, it) -> it.viewers.values.map(Viewer::name) },
                available,
                listed,
            )
    }

    override suspend fun allow(offer: Boolean, control: Boolean) {
        change {
            this.offer = offer
            // Control without the offer has no meaning.
            this.control = offer && control
        }
        changed.trySend(Unit)
    }

    internal suspend fun canStopEmulator(viewer: String, serial: String, name: String): Boolean = gate.withLock {
        val entry = offered[serial] ?: return@withLock false
        offer && control && entry.control && entry.screen.title == name && viewer in entry.viewers
    }

    override suspend fun disconnectAll() {
        change {
            offer = false
            control = false
            offered.keys.toList().forEach { id ->
                end(id)
                line?.control(ScreenUnpublish(id))
            }
            announce()
        }
        changed.trySend(Unit)
    }

    override suspend fun serve(protocol: Int, line: RelayLine) {
        // An older server knows no screens: nothing is offered and nothing is listed.
        if (protocol < TERMINAL_PROTOCOL_SCREENS) awaitCancellation()
        try {
            coroutineScope { serve(line, this) }
        } finally {
            change {
                this@DesktopScreenSharing.line = null
                serving = null
                available = false
                listed = false
                remote = emptyList()
                offered.keys.toList().forEach { end(it) }
                // Whoever was watching is told it is over; it may watch again when the screen
                // is offered on the next stream.
                watches.values.flatten().forEach { it.ended.complete() }
                announce()
            }
        }
    }

    private suspend fun serve(line: RelayLine, scope: kotlinx.coroutines.CoroutineScope) {
        change {
            serving = scope
            this.line = line
            available = true
            announce()
        }
        while (true) {
            val emulators = gate.withLock { offer }
            coroutineScope {
                val following = launch {
                    if (emulators) host.screens.collect { publish(line, it) }
                }
                val windows = launch {
                    applications?.active?.collect { publish(line, host.screens.value) }
                }
                if (!emulators && applications?.active?.value == null) withdraw(line)
                // The device list changes without telling: a device paired or revoked.
                val checking = launch {
                    while (true) {
                        delay(devicesMillis)
                        if (emulators || applications?.active?.value != null) publish(line, host.screens.value)
                    }
                }
                changed.receive()
                windows.cancel()
                following.cancel()
                checking.cancel()
            }
        }
    }

    /** Offers what runs now to the devices there are now, and takes back what no longer runs. */
    private suspend fun publish(line: RelayLine, screens: List<DeviceScreen>) {
        if (gate.withLock { !offer && applications?.active?.value == null }) {
            withdraw(line)
            return
        }
        val active =
            try {
                devices().filterNot { it.revoked }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return // The list could not be read; what is offered stays as it is.
            }
        change {
            val app = applications?.active?.value
            // Sorted, so the same devices in another order are not a change.
            val recipients = active.map { it.id }.sorted()
            val running = (listOfNotNull(app?.screen) + screens.filter { offer && it.running })
                .take(SCREEN_MAX_PUBLISHED).associateBy { it.id }
            offered.keys.filter { it !in running || recipients.isEmpty() }.forEach {
                end(it)
                line.control(ScreenUnpublish(it))
            }
            if (recipients.isEmpty()) return@change announce()
            for ((id, screen) in running) {
                val allowInput = if (app != null && id == app.screen.id) app.control else control
                val existing = offered[id]
                if (existing != null && existing.screen == screen && existing.recipients == recipients && existing.control == allowInput)
                    continue
                val entry = existing ?: Offered(screen, recipients, allowInput).also { offered[id] = it }
                if (entry.control && !allowInput) entry.viewers.forEach { (viewer, state) -> endControl(id, entry, viewer, state) }
                // The screen was turned or the emulator started anew: its old recording has
                // ended, and whoever watches is sent the new one without having to attach again.
                if (existing != null && existing.screen != screen) {
                    entry.pump?.cancel()
                    entry.pump = null
                }
                entry.screen = screen
                entry.recipients = recipients
                entry.control = allowInput
                // A device that is no longer named cannot go on watching.
                entry.viewers.keys.filter { it !in recipients }.forEach { left(id, entry, it) }
                line.control(
                    ScreenPublish(id, screen.title.take(TERMINAL_TITLE_MAX_CHARS).ifBlank { id }, screen.width, screen.height, recipients, allowInput)
                )
            }
            // Whoever watches gets video: also after a recording ended by itself, for which
            // nobody attaches again.
            for ((id, entry) in offered)
                if (entry.viewers.isNotEmpty() && entry.pump?.isActive != true)
                    entry.pump = screenIo(id)?.let { io -> serving?.launch { pump(id, io, line, entry.quality) } }
            announce()
        }
    }

    private suspend fun withdraw(line: RelayLine) =
        change {
            offered.keys.toList().forEach {
                end(it)
                line.control(ScreenUnpublish(it))
            }
            announce()
        }

    /** Ends an offer on this side: its viewers are logged and its recording stops. Gate held. */
    private suspend fun end(id: String) {
        val entry = offered.remove(id) ?: return
        entry.viewers.keys.toList().forEach { left(id, entry, it) }
        // Whatever happened to its viewers, an offer that is over records nothing.
        entry.pump?.cancel()
        entry.pump = null
    }

    /** One viewer stopped watching, for whatever reason. Gate held. */
    private suspend fun left(id: String, entry: Offered, viewer: String) {
        val state = entry.viewers.remove(viewer) ?: return
        connections?.disconnected("screen:$id", viewer)
        entry.viewers.values.maxOfOrNull { it.quality }?.let { entry.quality.value = it }
        endControl(id, entry, viewer, state)
        unwritten += TerminalAuditEntry(TerminalAuditKind.SCREEN_WATCHED, state.since, now(), entry.screen.title, viewer, state.name)
        if (entry.viewers.isEmpty()) {
            entry.pump?.cancel()
            entry.pump = null
        }
    }

    private suspend fun endControl(id: String, entry: Offered, viewer: String, state: Viewer) {
        if (state.touching) {
            // A finger left down by a device that is gone would hold the screen for ever.
            state.touching = false
            input(id, ScreenEvent.Touch(TouchPhase.CANCEL, 0f, 0f))
        }
        if (state.events > 0)
            unwritten +=
                TerminalAuditEntry(
                    TerminalAuditKind.SCREEN_CONTROLLED, state.controlSince, now(), entry.screen.title, viewer, state.name, state.events,
                )
        state.events = 0
    }

    private fun screenIo(id: String): DeviceScreenIo? =
        if (id.startsWith("app-")) applications?.active?.value?.takeIf { it.screen.id == id }?.io
        else host.io(id)

    private suspend fun input(id: String, event: ScreenEvent) {
        try {
            screenIo(id)?.input(event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The emulator went away.
        }
    }

    private suspend fun log(entry: TerminalAuditEntry) {
        try {
            audit?.record(entry)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The local database is unavailable; watching goes on.
        }
    }

    override suspend fun received(frame: TerminalFrame) {
        when (frame) {
            is Directory ->
                change {
                    remote =
                        frame.screens.map {
                            RemoteScreen(it.sourceDeviceId, it.sourceName, it.screenId, it.title, it.width, it.height, it.control)
                        }
                    listed = true
                    // A screen that is no longer offered to this device ends for whoever watched it.
                    val listed = remote.map { Key(it.sourceDeviceId, it.id) }.toSet()
                    watches.filterKeys { it !in listed }.values.flatten().forEach { it.ended.complete() }
                    announce()
                }
            // Also for a viewer the server found too slow: watching ends and may be begun again.
            is ScreenClosed ->
                change {
                    watches[Key(frame.sourceDeviceId, frame.screenId)]?.toList()?.forEach { it.ended.complete() }
                }
            is ScreenViewerAttached -> attached(frame)
            is ScreenViewerDetached ->
                change {
                    offered[frame.screenId]?.let { left(frame.screenId, it, frame.viewerDeviceId) }
                    announce()
                }
            // From the server: a viewer fell behind or could not decode.
            is ScreenKeyRequest -> if (gate.withLock { frame.screenId in offered }) screenIo(frame.screenId)?.requestKeyFrame()
            is ScreenInput -> controlled(frame)
            // The server took an offer back, for example because it named a device revoked since
            // the list was last read. Which offer is not said, so all are forgotten here and
            // made again with the next look at the devices.
            is Failure ->
                if (frame.code == "forbidden")
                    change {
                        offered.keys.toList().forEach { end(it) }
                        announce()
                    }
            else -> Unit
        }
    }

    private suspend fun attached(frame: ScreenViewerAttached) {
        val line = line ?: return
        val names =
            try {
                devices().associate { it.id to it.name }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }
        change {
            val entry = offered[frame.screenId] ?: return@change
            // The server names only recipients; this side holds it to that.
            if (frame.viewerDeviceId !in entry.recipients) return@change
            if (frame.viewerDeviceId !in entry.viewers) {
                val name = names[frame.viewerDeviceId] ?: "A paired device"
                entry.viewers[frame.viewerDeviceId] = Viewer(name, now())
                val resource = if (frame.screenId.startsWith("app-")) "App window" else "Emulator · ${entry.screen.title}"
                connections?.connected("screen:${frame.screenId}", frame.viewerDeviceId, name, resource, frame.address)
            }
            entry.viewers.getValue(frame.viewerDeviceId).quality = when {
                frame.hd -> ScreenQuality.QUALITY
                frame.performance && frame.screenId.startsWith("app-") -> ScreenQuality.PERFORMANCE
                else -> ScreenQuality.BALANCED
            }
            entry.quality.value = entry.viewers.values.maxOf { it.quality }
            announce()
            val io = screenIo(frame.screenId) ?: return@change
            if (entry.pump?.isActive == true) io.requestKeyFrame()
            else {
                val id = frame.screenId
                entry.pump = serving?.launch { pump(id, io, line, entry.quality) }
            }
        }
    }

    /** Sends the recording while somebody watches. A frame that cannot go out means a new key frame. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun pump(id: String, io: DeviceScreenIo, line: RelayLine, quality: StateFlow<ScreenQuality>) {
        // Normal EOF must finish the pump so publication can restart it.
        quality.mapLatest { mode -> sendRecording(id, io, line, mode) }.first()
    }

    private suspend fun sendRecording(id: String, io: DeviceScreenIo, line: RelayLine, mode: ScreenQuality) {
        var skipping = false
        try {
            io.videoAt(mode).collect { unit ->
                if (unit.keyFrame) skipping = false
                if (skipping) return@collect
                // Never send an oversized frame. App encoders can also reduce the
                // recording rate in standard mode, including on an oversized key frame.
                val fits = unit.bytes.size <= SCREEN_VIDEO_MAX_BYTES
                val sent = fits && line.offerBinary(ScreenVideoFrame("", id, unit.sequence, unit.keyFrame, unit.bytes).encode())
                if (!sent) {
                    // What follows builds on this frame, so it is of no use to anybody.
                    skipping = true
                    if (mode == ScreenQuality.QUALITY || id.startsWith("app-")) io.videoCongested()
                    else if (fits || !unit.keyFrame) io.requestKeyFrame()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The emulator went away; the next viewer to attach starts a new recording.
        }
    }

    /** Input reaches the emulator only while this device allows control, from a device watching now. */
    private suspend fun controlled(frame: ScreenInput) {
        if (!frame.wellFormed()) return
        val event = frame.toEvent() ?: return
        change {
            val entry = offered[frame.screenId] ?: return@change
            val viewer = entry.viewers[frame.viewerDeviceId] ?: return@change
            if (!entry.control || frame.viewerDeviceId !in entry.recipients) return@change
            if (frame.screenId.startsWith("app-")) {
                val app = applications?.active?.value ?: return@change
                if (app.screen.id != frame.screenId || !app.control) return@change
            } else if (!control || !offer) return@change
            if (event is ScreenEvent.Touch) {
                // A movement or a lift belongs to a touch this device began; alone it is nothing.
                if (event.phase != TouchPhase.DOWN && !viewer.touching) return@change
                viewer.touching = event.phase == TouchPhase.DOWN || event.phase == TouchPhase.MOVE
            }
            // Counted per touch, key or text: a swipe is one, however far the finger moved.
            if (event !is ScreenEvent.Touch || event.phase == TouchPhase.DOWN) {
                if (viewer.events == 0L) viewer.controlSince = now()
                viewer.events++
            }
            // Under the same step as the check, so nothing arrives after control was switched off.
            input(frame.screenId, event)
        }
    }

    override suspend fun receivedBinary(bytes: ByteArray) {
        val frame = decodeScreenVideoFrame(bytes) ?: return
        gate.withLock { watches[Key(frame.sourceDeviceId, frame.screenId)]?.toList()?.forEach { it.offer(frame) } }
    }

    /**
     * At most about once a second per screen; more often would only restart the recording again.
     * A request that comes too soon is made again by the next frame that cannot be used.
     */
    private fun askForKeyFrame(key: Key) {
        val at = now()
        asked[key]?.let { if (at - it in 0 until KEY_REQUEST_MILLIS) return }
        asked[key] = at
        line?.control(ScreenKeyRequest(key.screenId, key.sourceDeviceId))
    }

    override fun view(remote: RemoteScreen): DeviceScreenIo =
        object : DeviceScreenIo {
            private val key = Key(remote.sourceDeviceId, remote.id)

            override val frames: Flow<ScreenPicture> = emptyFlow()

            override val video: Flow<ScreenVideoUnit> get() = videoAt(false)

            override fun videoAt(hd: Boolean) = videoAt(if (hd) ScreenQuality.QUALITY else ScreenQuality.BALANCED)

            override fun videoAt(quality: ScreenQuality): Flow<ScreenVideoUnit> =
                channelFlow {
                        val watch = Watch(key, this)
                        val listed =
                            change {
                                // A screen that is not offered to this device now cannot be watched;
                                // the flow ends, and may be collected again when it is.
                                if (this@DesktopScreenSharing.remote.none { it.sourceDeviceId == key.sourceDeviceId && it.id == key.screenId })
                                    return@change false
                                watches.getOrPut(key) { mutableSetOf() } += watch
                                // Also when somebody watches it already: the newcomer needs a key frame.
                                line?.control(ScreenAttach(key.sourceDeviceId, key.screenId,
                                    hd = quality == ScreenQuality.QUALITY, performance = quality == ScreenQuality.PERFORMANCE))
                                true
                            }
                        if (!listed) return@channelFlow
                        try {
                            watch.ended.join()
                        } finally {
                            change {
                                val left = watches[key]
                                left?.remove(watch)
                                if (left.isNullOrEmpty()) {
                                    watches.remove(key)
                                    asked.remove(key)
                                    line?.control(ScreenDetach(key.sourceDeviceId, key.screenId))
                                }
                            }
                        }
                    }
                    .buffer(if (key.screenId.startsWith("app-")) 4 else VIEW_FRAMES)

            // Never waits: it is called from the decoding side.
            override fun requestKeyFrame() = askForKeyFrame(key)

            override suspend fun input(event: ScreenEvent) {
                if (!event.acceptable) return
                val allowed =
                    gate.withLock {
                        !watches[key].isNullOrEmpty() &&
                            this@DesktopScreenSharing.remote.any { it.sourceDeviceId == key.sourceDeviceId && it.id == key.screenId && it.control }
                    }
                if (!allowed) return
                val frame = event.toFrame(key.sourceDeviceId, key.screenId)
                // A movement is worth nothing late; where a touch begins and ends must arrive.
                val late = event is ScreenEvent.Touch && event.phase == TouchPhase.MOVE || event is ScreenEvent.Scroll
                if (late) line?.offer(frame) else line?.control(frame)
            }
        }

    private companion object {
        const val KEY_REQUEST_MILLIS = 1_000L
        /** About a second of video waiting to be decoded. */
        const val VIEW_FRAMES = 30
    }
}

private val KEY_NAMES =
    mapOf(
        ScreenKey.BACK to "back", ScreenKey.HOME to "home", ScreenKey.RECENTS to "recents", ScreenKey.POWER to "power",
        ScreenKey.VOLUME_UP to "volume_up", ScreenKey.VOLUME_DOWN to "volume_down", ScreenKey.ENTER to "enter",
        ScreenKey.DELETE to "delete", ScreenKey.UP to "up", ScreenKey.DOWN to "down", ScreenKey.LEFT to "left", ScreenKey.RIGHT to "right",
    )

internal fun ScreenEvent.toFrame(sourceDeviceId: String, screenId: String): ScreenInput =
    when (this) {
        is ScreenEvent.Touch -> ScreenInput(sourceDeviceId, screenId, "touch", phase = phase.name.lowercase(), x = x, y = y)
        is ScreenEvent.Key -> ScreenInput(sourceDeviceId, screenId, "key", key = KEY_NAMES.getValue(key))
        is ScreenEvent.Text -> ScreenInput(sourceDeviceId, screenId, "text", text = text)
        is ScreenEvent.RightClick -> ScreenInput(sourceDeviceId, screenId, "right_click", x = x, y = y)
        is ScreenEvent.Scroll -> ScreenInput(sourceDeviceId, screenId, "scroll", x = x, y = y, dx = right, dy = down)
    }

/** Null for anything that names no touch phase or key this application knows. */
internal fun ScreenInput.toEvent(): ScreenEvent? =
    when (kind) {
        "touch" -> TouchPhase.entries.find { it.name.lowercase() == phase }?.let { ScreenEvent.Touch(it, x, y) }
        "key" -> KEY_NAMES.entries.find { it.value == key }?.let { ScreenEvent.Key(it.key) }
        "text" -> ScreenEvent.Text(text)
        "right_click" -> ScreenEvent.RightClick(x, y)
        "scroll" -> ScreenEvent.Scroll(x, y, dx, dy)
        else -> null
    }?.takeIf { it.acceptable }
