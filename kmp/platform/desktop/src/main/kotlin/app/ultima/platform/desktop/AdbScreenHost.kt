package app.ultima.platform.desktop

import app.ultima.domain.AVD_ID
import app.ultima.domain.EMULATOR_SERIAL
import app.ultima.domain.DEVICE_SCREEN_LIMIT
import app.ultima.domain.DeviceScreen
import app.ultima.domain.SyncFailure
import app.ultima.domain.DeviceScreenHost
import app.ultima.domain.DeviceScreenIo
import app.ultima.domain.ScreenInput
import app.ultima.domain.ScreenKey
import app.ultima.domain.ScreenPicture
import app.ultima.domain.ScreenPictureFormat
import app.ultima.domain.ScreenToolStatus
import app.ultima.domain.ScreenVideoUnit
import app.ultima.domain.TouchPhase
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The running Android emulators of this computer, read and driven through `adb` only (ADR-039).
 * Only serials of the form `emulator-<port>` are ever listed or addressed: a phone attached to
 * the computer does not exist for this class.
 *
 * Nothing runs until somebody asks: emulators are looked for while [screens] is collected, a
 * screen is read while its [DeviceScreenIo.frames] are collected, and the input shell of an
 * emulator is started by the first input. When nobody collects [screens] any more, every emulator
 * is forgotten: [io] answers only for what the current list shows, so an id can never reach an
 * emulator that took over the same port unnoticed. adb is always called with an argument list,
 * never through a shell of this computer.
 */
class AdbScreenHost(
    // Not named like the field below: inside this class's initializers the parameter would be
    // read instead of the field, and a later change of the tools folder would go unnoticed.
    found: Path? = findAdb(),
    private val cli: Path? = null,
    /** Milliseconds of a clock that never jumps; only differences are used. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : DeviceScreenHost, AutoCloseable {
    @Volatile private var adb: Path? = found
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val known = HashMap<String, Emulator>()

    override val listings: Flow<List<DeviceScreen>> =
        flow {
                try {
                    while (true) {
                        // adb not answering once is not the emulators leaving; no adb at all is.
                        val listed = if (adb == null) emptyList() else look()
                        // A failed lookup gives no evidence that a restored window is gone.
                        if (listed != null) emit(listed)
                        delay(LOOK_MILLIS)
                    }
                } finally {
                    forget { true }
                }
            }
            .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    override val screens: StateFlow<List<DeviceScreen>> =
        listings.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), emptyList())

    /** Null for anything this host did not list itself, whatever the id looks like. */
    override fun io(id: String): DeviceScreenIo? = synchronized(lock) { known[id] }

    override suspend fun tools(): ScreenToolStatus {
        val tool =
            adb
                ?: return ScreenToolStatus(
                    false,
                    "Android tools were not found. Install the Android SDK platform tools or set their folder.",
                )
        val version =
            run("version")?.toString(Charsets.UTF_8)?.lineSequence()?.firstOrNull { it.startsWith("Version ") }
        return if (version != null) ScreenToolStatus(true, "adb ${version.removePrefix("Version ")} at $tool")
        else ScreenToolStatus(false, "adb at $tool did not answer.")
    }

    override suspend fun locate(toolsPath: String?): ScreenToolStatus =
        withContext(Dispatchers.IO) {
            val found = findAdb(toolsPath)
            if (found != adb) {
                adb = found
                // What was listed belongs to the tools used before.
                forget { true }
            }
            when {
                found != null -> ScreenToolStatus(true, "Android tools found: $found")
                toolsPath.isNullOrBlank() ->
                    ScreenToolStatus(
                        false,
                        "Android tools were not found. Install the Android SDK platform tools or set their folder.",
                    )
                else -> ScreenToolStatus(false, "No adb in that folder. Give the SDK folder or its platform-tools folder.")
            }
        }

    override fun close() {
        scope.cancel()
        forget { true }
    }

    private fun forget(which: (Emulator) -> Boolean) {
        synchronized(lock) {
                known.values.filter(which).onEach { known.remove(it.screen.id) }
            }
            .forEach { it.end() }
    }

    /**
     * One look at adb's device list, or null when adb did not answer. An emulator that left, or
     * whose port now belongs to another emulator, is forgotten with its pictures and input shell.
     */
    private suspend fun look(): List<DeviceScreen>? {
        val devices = run("devices")?.toString(Charsets.UTF_8) ?: return null
        val serials = emulatorSerials(devices).take(DEVICE_SCREEN_LIMIT)
        forget { it.screen.id !in serials }
        return serials.mapNotNull { serial ->
            val name = name(serial)
            val size = size(serial)
            val current = synchronized(lock) { known[serial] }
            when {
                // Not answering once keeps what is known; the device list decides who left.
                name == null || size == null -> current?.screen
                current != null && current.screen.title == name &&
                    current.screen.width == size.first && current.screen.height == size.second ->
                    current.screen
                else -> {
                    // Asked before the old one is forgotten, so the id is never without a screen for long.
                    val sdk = sdk(serial)
                    forget { it.screen.id == serial }
                    Emulator(DeviceScreen(serial, name, size.first, size.second, true), sdk)
                        .also { synchronized(lock) { known[serial] = it } }
                        .screen
                }
            }
        }
    }

    /**
     * The size of the screen as it is turned now. The window manager's display state follows a
     * rotation; `wm size` does not, and stands in where that state cannot be read.
     */
    private suspend fun size(serial: String): Pair<Int, Int>? {
        // No answer says nothing: what is known is kept. Falling back to `wm size` then would
        // read a turned screen as unturned and replace the emulator twice for nothing.
        val displays =
            run("-s", serial, "shell", "dumpsys", "window", "displays", limit = DUMP_BYTES)?.toString(Charsets.UTF_8)
                ?: return if (dumped.contains(serial)) null else unturned(serial)
        return currentSize(displays)?.also { dumped += serial } ?: unturned(serial)
    }

    /** Emulators whose display state has answered once; for them a missing answer is a hiccup. */
    private val dumped = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun unturned(serial: String): Pair<Int, Int>? =
        screenSize(run("-s", serial, "shell", "wm", "size")?.toString(Charsets.UTF_8).orEmpty())

    /**
     * The Android version of the emulator, which decides what its `input` tool can do: single
     * touch events (`input motionevent`), so a finger can be followed as it moves, and a mouse
     * wheel. Older systems, and one that does not say (0), get a tap or a swipe when the finger
     * lifts and a slow drag for the wheel.
     */
    private suspend fun sdk(serial: String): Int =
        run("-s", serial, "shell", "getprop", "ro.build.version.sdk")?.toString(Charsets.UTF_8)?.trim()?.toIntOrNull() ?: 0

    /** The emulator's own name, used as a title only; the serial stands in when it has none. */
    private suspend fun name(serial: String): String? =
        run("-s", serial, "emu", "avd", "name")?.toString(Charsets.UTF_8)?.let { output ->
            output
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && it != "OK" }
                ?.filter { it in ' '..'~' }
                ?.take(60)
                ?.ifBlank { null } ?: serial
        }

    private inner class Emulator(val screen: DeviceScreen, private val sdk: Int = 0) : DeviceScreenIo {
        /** Single touch events are sent, so a finger can be followed as it moves. */
        private val live = sdk >= LIVE_TOUCH_SDK
        private val serial = screen.id
        /** Ends with this emulator, so nothing of it outlives it. */
        private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        /** Keeps growing while the emulator is known, also across a pause in watching. */
        private val sequence = AtomicLong()
        /** Never refuses by itself: [queue] counts what waits, so the end of a touch always finds room. */
        private val commands = Channel<String>(Channel.UNLIMITED)
        private val waiting = java.util.concurrent.atomic.AtomicInteger()
        /** The input shell ended with a batch on its way; a touch that was open may never have ended. */
        @Volatile private var interrupted = false
        /** Where the finger is now; only the newest position matters, so an older one is replaced. */
        private val moves = Channel<String>(Channel.CONFLATED)
        private val gesture = Mutex()
        private var down: Triple<Float, Float, Long>? = null
        /** A touch has begun and not ended (live touch). */
        private var touching = false
        @Volatile private var size = screen.width to screen.height
        @Volatile private var writer: kotlinx.coroutines.Job? = null
        @Volatile private var shell: Process? = null

        // Video: one recording for everyone who watches, started again whenever somebody needs a
        // key frame, because the emulator sends one only at the start of a recording.
        private val videoSequence = AtomicLong()
        private val watchers = ArrayList<Watcher>()
        private val renew = Channel<Unit>(Channel.CONFLATED)
        private var recorder: kotlinx.coroutines.Job? = null
        @Volatile private var recording: Process? = null
        /** Set when the emulator refused a recording without a time limit. */
        @Volatile private var limited = false

        @Volatile private var retryHdAt = Long.MIN_VALUE

        private inner class Watcher(val to: ProducerScope<ScreenVideoUnit>, val hd: Boolean) {
            /** Until the next key frame nothing is of use to this watcher. */
            var waiting = true
        }

        override val video: Flow<ScreenVideoUnit> get() = videoAt(false)

        override fun videoAt(hd: Boolean): Flow<ScreenVideoUnit> =
            channelFlow {
                    val watcher = Watcher(this, hd)
                    synchronized(watchers) {
                        watchers += watcher
                        // The newcomer needs a key frame, which only a new recording gives.
                        renew.trySend(Unit)
                        if (recorder?.isActive != true) recorder = own.launch { record() }
                    }
                    try {
                        own.coroutineContext.job.join()
                    } finally {
                        synchronized(watchers) {
                            watchers -= watcher
                            if (hd && watchers.isNotEmpty() && watchers.none { it.hd }) renew.trySend(Unit)
                        }
                    }
                }
                .buffer(VIDEO_QUEUE)

        private fun wantsHd() = synchronized(watchers) {
            now() >= retryHdAt && watchers.any { it.hd } && minOf(size.first, size.second) > 720
        }

        override fun videoCongested() {
            retryHdAt = now() + HD_BACKOFF_MILLIS
            requestKeyFrame()
        }

        override fun requestKeyFrame() {
            renew.trySend(Unit)
        }

        private fun deliver(unit: H264Unit) {
            val frame = ScreenVideoUnit(videoSequence.incrementAndGet(), unit.keyFrame, unit.bytes)
            synchronized(watchers) {
                for (watcher in watchers) {
                    if (watcher.waiting && !frame.keyFrame) continue
                    val sent = watcher.to.trySend(frame)
                    if (sent.isSuccess) watcher.waiting = false
                    else if (!sent.isClosed) {
                        // Too slow: everything up to the next key frame would be useless to it.
                        watcher.waiting = true
                        videoCongested()
                    }
                }
            }
        }

        /** Records while somebody watches; one recording after another, each starting with a key frame. */
        private suspend fun record() {
            while (true) {
                synchronized(watchers) {
                    if (watchers.isEmpty()) {
                        recorder = null
                        return
                    }
                }
                // Whoever asked before this start is served by it.
                renew.tryReceive()
                val started = now()
                val frames = AtomicInteger()
                val hd = wantsHd()
                val process = startRecording(hd)
                if (process != null) {
                    recording = process
                    try {
                        coroutineScope {
                            val renewing = launch {
                                renew.receive()
                                // Not more often than about once a second.
                                delay((RENEW_MILLIS - (now() - started)).coerceAtLeast(0))
                                process.destroyForcibly()
                            }
                            val leaving = launch {
                                while (true) {
                                    delay(LEAVE_MILLIS)
                                    if (synchronized(watchers) { watchers.isEmpty() }) process.destroyForcibly()
                                    else if (hd != wantsHd()) renew.trySend(Unit)
                                    else if (hd && frames.get() == 0 && now() - started >= HD_START_MILLIS) videoCongested()
                                }
                            }
                            try {
                                // Ends when the recording does; ending the recording is how this is stopped.
                                withContext(Dispatchers.IO) { pump(process, frames) }
                            } finally {
                                renewing.cancel()
                                leaving.cancel()
                            }
                        }
                    } finally {
                        process.destroyForcibly()
                        recording = null
                    }
                }
                val lasted = now() - started
                // An emulator that refuses a recording without a time limit gets one with the usual limit.
                if (frames.get() == 0 && hd) retryHdAt = now() + HD_BACKOFF_MILLIS
                else if (process != null && frames.get() == 0 && lasted < RENEW_MILLIS && !limited) limited = true
                if (lasted < RENEW_MILLIS) delay(RENEW_MILLIS - lasted)
            }
        }

        private fun startRecording(hd: Boolean): Process? {
            val tool = adb?.takeIf { Files.isExecutable(it) } ?: return null
            val (width, height) = videoSize(size.first, size.second, hd)
            val arguments =
                listOf(tool.toString(), "-s", serial, "exec-out", "screenrecord", "--output-format=h264",
                    "--size", "${width}x$height", "--bit-rate", VIDEO_BIT_RATE.toString()) +
                    (if (limited) emptyList() else listOf("--time-limit", "0")) + "-"
            return try {
                ProcessBuilder(arguments).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (_: IOException) {
                null
            }
        }

        /** Reads the recording to its end and counts frames for the startup watchdog. */
        private fun pump(process: Process, frames: AtomicInteger) {
            val units = H264Units()
            val chunk = ByteArray(64 * 1024)
            try {
                process.outputStream.close()
                val stream = process.inputStream
                while (true) {
                    val count = stream.read(chunk)
                    if (count < 0) break
                    units.add(chunk, count)
                    var ready = units.takeComplete()
                    // The last frame is whole once the emulator has nothing more to say for a
                    // moment; on a still screen nothing else would ever show it.
                    if (stream.available() == 0) {
                        Thread.sleep(QUIET_MILLIS)
                        if (stream.available() == 0) ready = ready + units.takeAll()
                    }
                    for (unit in ready) deliver(unit)
                    frames.addAndGet(ready.size)
                }
            } catch (_: IOException) {
                // The recording was ended.
            } catch (_: InterruptedException) {
                // Asked to stop; the caller ends the recording.
            }
        }

        private val pictures =
            flow {
                    var last: ByteArray? = null
                    while (true) {
                        val png = run("-s", serial, "exec-out", "screencap", "-p", limit = CAPTURE_BYTES)
                        if (png == null || png.contentEquals(last)) {
                            delay(if (png == null) FAILED_MILLIS else STILL_MILLIS)
                            continue
                        }
                        val picture = withContext(Dispatchers.Default) { encode(png) }
                        if (picture == null) {
                            delay(FAILED_MILLIS)
                            continue
                        }
                        last = png
                        emit(picture)
                    }
                }
                .conflate()
                .shareIn(own, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

        /** Ends when the emulator is forgotten; until then a slow collector only misses pictures. */
        override val frames: Flow<ScreenPicture> =
            channelFlow {
                    val copying = launch { pictures.collect { send(it) } }
                    own.coroutineContext.job.join()
                    copying.cancel()
                }
                .conflate()

        /** Null for anything that cannot be read or written as a picture; the next capture tries again. */
        private fun encode(png: ByteArray): ScreenPicture? =
            try {
                convert(png)
            } catch (_: Exception) {
                null
            }

        private fun convert(png: ByteArray): ScreenPicture? {
            // ImageIO closes the stream itself once it has read a picture from it.
            val image = ImageIO.read(MemoryCacheImageInputStream(ByteArrayInputStream(png))) ?: return null
            // Touch positions are fractions of the picture the viewer sees, so they are turned
            // into pixels of that picture, which also follows a rotated screen.
            size = image.width to image.height
            // Smaller and coarser until the picture fits; one that never fits is not sent.
            for (side in SIDES) {
                val scale = minOf(1.0, side.toDouble() / maxOf(image.width, image.height))
                val width = (image.width * scale).roundToInt().coerceAtLeast(1)
                val height = (image.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
                scaled.createGraphics().apply {
                    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    drawImage(image, 0, 0, width, height, null)
                    dispose()
                }
                for (quality in QUALITIES) {
                    val bytes = jpeg(scaled, quality)
                    if (bytes.size <= PICTURE_BYTES)
                        return ScreenPicture(
                            sequence.incrementAndGet(), ScreenPictureFormat.JPEG, width, height, bytes,
                        )
                }
            }
            return null
        }

        /**
         * On an emulator that takes single touch events the finger is followed: down, each new
         * position, up. The emulator needs up to a third of a second for one event, so positions
         * that arrive faster replace each other and only the newest is sent; where the touch
         * begins and ends is never dropped.
         *
         * On an older emulator a touch becomes one command when the finger lifts: a tap, or a
         * swipe that lasts as long as the touch did, which also gives a long press.
         */
        override suspend fun input(event: ScreenInput) {
            if (!event.acceptable) return
            when (event) {
                is ScreenInput.Key -> queue(listOf("input keyevent ${keyCode(event.key)}"))
                is ScreenInput.Text -> queue(adbTextArguments(event.text).map { "input text $it" })
                is ScreenInput.RightClick -> return
                is ScreenInput.Scroll -> {
                    val (width, height) = size
                    val x = pixel(event.x, width)
                    val y = pixel(event.y, height)
                    queue(
                        listOf(
                            // The emulator's own wheel: exact, and without the run-on of a flick.
                            // Android counts up and left as positive, a mouse down and right.
                            if (sdk >= WHEEL_SDK)
                                "input mouse scroll $x $y --axis VSCROLL,${notches(-event.down)} --axis HSCROLL,${notches(event.right)}"
                            // Older systems: a slow drag against the wheel, slow enough to stop where it ends.
                            else {
                                val toX = pixel(event.x - event.right * WHEEL_DRAG, width)
                                val toY = pixel(event.y - event.down * WHEEL_DRAG, height)
                                "input swipe $x $y $toX $toY $WHEEL_DRAG_MILLIS"
                            }
                        )
                    )
                }
                is ScreenInput.Touch ->
                    gesture.withLock {
                        if (live) return@withLock followFinger(event)
                        when (event.phase) {
                            TouchPhase.DOWN -> down = Triple(event.x, event.y, now())
                            TouchPhase.MOVE -> Unit
                            TouchPhase.CANCEL -> down = null
                            TouchPhase.UP -> {
                                val start = down ?: return
                                down = null
                                val (width, height) = size
                                val x1 = pixel(start.first, width)
                                val y1 = pixel(start.second, height)
                                val x2 = pixel(event.x, width)
                                val y2 = pixel(event.y, height)
                                val held = (now() - start.third).coerceIn(0, SWIPE_MILLIS)
                                // A finger never rests exactly: a fiftieth of the screen still counts as one place.
                                val reach = maxOf(width, height) / TAP_FRACTION
                                val still = kotlin.math.abs(x2 - x1) <= reach && kotlin.math.abs(y2 - y1) <= reach
                                queue(
                                    listOf(
                                        if (still && held < LONG_PRESS_MILLIS) "input tap $x1 $y1"
                                        else "input swipe $x1 $y1 $x2 $y2 ${held.coerceAtLeast(SWIPE_MIN_MILLIS)}"
                                    )
                                )
                            }
                        }
                    }
            }
        }

        /** Called with [gesture] held. */
        private fun followFinger(event: ScreenInput.Touch) {
            val (width, height) = size
            val at = "${pixel(event.x, width)} ${pixel(event.y, height)}"
            // A shell that died may have taken the end of a touch with it: the new shell is told
            // first that no finger is down, and what is left of that touch is ignored.
            if (interrupted) {
                interrupted = false
                if (touching) {
                    touching = false
                    moves.tryReceive()
                    queue(listOf("input motionevent CANCEL $at"), must = true)
                }
            }
            when (event.phase) {
                TouchPhase.DOWN -> {
                    // A touch that never ended is ended first, or the emulator sees two fingers' worth of one.
                    if (touching) queue(listOf("input motionevent CANCEL $at"), must = true)
                    moves.tryReceive()
                    touching = queue(listOf("input motionevent DOWN $at"))
                }
                TouchPhase.MOVE ->
                    if (touching) {
                        moves.trySend(line("input motionevent MOVE $at"))
                        wake()
                    }
                TouchPhase.UP, TouchPhase.CANCEL -> {
                    if (!touching) return
                    touching = false
                    // A position still waiting is older than the end of the touch.
                    moves.tryReceive()
                    // The finger lifts where it is now: the way there is part of the touch, also
                    // when every position in between was replaced or lost, as with a flick or one
                    // notch of the wheel. A cancelled touch goes nowhere.
                    queue(
                        if (event.phase == TouchPhase.UP) listOf("input motionevent MOVE $at", "input motionevent UP $at")
                        else listOf("input motionevent CANCEL $at"),
                        must = true,
                    )
                }
            }
        }

        // Each command gets an empty standard input, so it cannot read the lines after it.
        private fun line(command: String) = "$command </dev/null\n"

        /**
         * All lines of one event go in together or not at all; false when too much waits already
         * and the event is dropped. What [must] arrive, the end of a touch, is never dropped and
         * nothing else is thrown out to make room for it.
         */
        private fun queue(lines: List<String>, must: Boolean = false): Boolean {
            if (lines.isEmpty()) return true
            if (!must && waiting.get() >= COMMAND_QUEUE) return false
            if (commands.trySend(lines.joinToString("") { line(it) }).isFailure) return false
            waiting.incrementAndGet()
            wake()
            return true
        }

        private fun wake() {
            if (writer == null)
                synchronized(this) {
                    if (writer == null) writer = own.launch { write() }
                }
        }

        /**
         * Writes one batch at a time and waits until the emulator has carried it out, so nothing
         * piles up inside the shell: what waits, waits here, where a newer position can replace
         * an older one.
         */
        private suspend fun write() = try {
            while (true) {
                // Keys, text and the ends of a touch first; a position only when none of them waits.
                var counted = true
                val lines =
                    commands.tryReceive().getOrNull()
                        ?: kotlinx.coroutines.selects.select<String?> {
                            commands.onReceiveCatching { it.getOrNull() }
                            moves.onReceiveCatching {
                                counted = false
                                it.getOrNull()
                            }
                        }
                        ?: break
                if (counted) waiting.decrementAndGet()
                try {
                    val process = shell?.takeIf { it.isAlive } ?: open().also { shell = it }
                    // A command that never returns must not hold every later one back.
                    // Longer for a batch of several commands, such as a long text.
                    val stuck = own.launch {
                        delay(DONE_MILLIS * lines.count { it == '\n' }.coerceAtLeast(1))
                        process.destroyForcibly()
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            process.outputStream.write((lines + "echo $DONE\n").toByteArray(Charsets.US_ASCII))
                            process.outputStream.flush()
                            val answers = process.inputStream
                            val seen = StringBuilder()
                            while (!seen.endsWith(DONE + "\n")) {
                                val byte = answers.read()
                                if (byte < 0) throw IOException("The input shell ended")
                                seen.append(byte.toChar())
                                if (seen.length > DONE_KEPT) seen.delete(0, seen.length - DONE.length - 1)
                            }
                        }
                    } finally {
                        stuck.cancel()
                    }
                } catch (_: IOException) {
                    // The emulator or adb went away; the next event starts a new shell.
                    shell?.destroyForcibly()
                    shell = null
                    interrupted = true
                }
            }
        } finally {
            // Also a shell that was opened while the emulator was being forgotten.
            shell?.destroyForcibly()
        }

        /** One shell on the emulator for all input, without a terminal in between. */
        private fun open(): Process =
            ProcessBuilder((adb ?: throw IOException("adb is gone")).toString(), "-s", serial, "shell", "-T")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()

        fun end() {
            commands.close()
            moves.close()
            own.cancel()
            shell?.destroyForcibly()
            // The reader of a recording waits in a read that only the end of the recording ends.
            recording?.destroyForcibly()
        }
    }

    internal suspend fun projectTarget(avd: String): String? {
        require(AVD_ID.matches(avd))
        val devices = run("devices") ?: return null
        return emulatorSerials(devices.decodeToString()).filter { name(it) == avd }.singleOrNull()
    }

    internal suspend fun projectDevice(
        serial: String, avd: String, command: String, argument: String = "", checkAccess: suspend () -> Unit,
    ): ByteArray {
        require(EMULATOR_SERIAL.matches(serial) && AVD_ID.matches(avd))
        if (name(serial) != avd) throw SyncFailure("The selected emulator changed. Select it again.")
        checkAccess()
        val result = when (command) {
            "boot" -> run("-s", serial, "shell", "getprop", "sys.boot_completed")
            "capture" -> run("-s", serial, "exec-out", "screencap", "-p", limit = CAPTURE_BYTES)
            "install" -> run("-s", serial, "install", "-r", argument, timeout = 120_000)
            "launch" -> {
                require(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(argument))
                run("-s", serial, "shell", "monkey", "-p", argument, "-c", "android.intent.category.LAUNCHER", "1")
            }
            else -> error("Unknown Android operation")
        } ?: throw SyncFailure("Could not $command on $avd. Check adb and the emulator.")
        if (command == "capture" && name(serial) != avd) throw SyncFailure("The emulator changed during capture.")
        return result
    }

    private val launchGate = Mutex()

    private fun androidCli(): Path {
        cli?.let { return it }
        val folders = listOf(System.getProperty("user.home") + "/.local/bin", "/opt/homebrew/bin", "/usr/local/bin") +
            System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator)
        return folders.map { Path.of(it).resolve("android") }
            .firstOrNull { it.isAbsolute && Files.isRegularFile(it) && Files.isExecutable(it) }
            ?: throw SyncFailure("Install Android CLI on this computer to list saved devices.")
    }

    private suspend fun profiles(): Map<String, Boolean> {
        val output = run("emulator", "list", "--long", toolPath = androidCli(), timeout = 10_000)
            ?: throw SyncFailure("Android CLI could not list virtual devices.")
        return parseAvds(output.decodeToString())
    }

    override suspend fun savedAvds() = profiles().filterValues { !it }.keys.toList()

    override suspend fun stopAvd(serial: String, name: String, allowed: suspend () -> Boolean) {
        if (!EMULATOR_SERIAL.matches(serial) || !AVD_ID.matches(name)) throw SyncFailure("Invalid emulator.")
        if (!launchGate.tryLock()) throw SyncFailure("Another emulator operation is in progress.")
        try {
            val cli = androidCli()
            // Ports can be reused between the confirmation dialog and the command.
            if (this.name(serial) != name) throw SyncFailure("This emulator is no longer available.")
            if (!allowed()) throw SyncFailure("Emulator access was turned off.")
            run("emulator", "stop", serial, toolPath = cli, timeout = 30_000)
                ?: throw SyncFailure("Android CLI could not confirm the stop. Check the emulator list.")
        } finally {
            launchGate.unlock()
        }
    }

    override suspend fun startAvd(id: String, headless: Boolean, allowed: () -> Boolean) =
        startProjectAvd(id, headless) { allowed() }

    internal suspend fun startProjectAvd(id: String, headless: Boolean, allowed: suspend () -> Boolean) {
        if (!launchGate.tryLock()) throw SyncFailure("An emulator is already starting.")
        try {
            val current = profiles()
            if (current[id] != false) throw SyncFailure("Refresh the list. This emulator is no longer available to start.")
            if (current.values.count { it } >= DEVICE_SCREEN_LIMIT)
                throw SyncFailure("Two emulators are already running on this computer.")
            if (!allowed()) throw SyncFailure("Emulator access was turned off.")
            val args = if (headless) arrayOf("--headless", id) else arrayOf(id)
            run("emulator", "start", *args, toolPath = androidCli(), timeout = 310_000, limit = 512 * 1024)
                ?: throw SyncFailure("Android CLI could not confirm startup. Refresh before trying again.")
        } finally {
            launchGate.unlock()
        }
    }

    /** Bound time and output for both adb and Android CLI. */
    private suspend fun run(
        vararg arguments: String, limit: Int = TEXT_BYTES, toolPath: Path? = adb, timeout: Long = RUN_MILLIS,
    ): ByteArray? {
        val process =
            withContext(Dispatchers.IO) {
                val tool = toolPath?.takeIf { Files.isExecutable(it) } ?: return@withContext null
                try {
                    ProcessBuilder(listOf(tool.toString()) + arguments)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                } catch (_: IOException) {
                    null
                }
            } ?: return null
        return try {
            coroutineScope {
                val killer = launch {
                    delay(timeout)
                    process.destroyForcibly()
                }
                val reading =
                    async(Dispatchers.IO) {
                        try {
                            process.outputStream.close()
                            val bytes = process.inputStream.use { it.readNBytes(limit + 1) }
                            if (bytes.size > limit) return@async null
                            process.waitFor()
                            bytes.takeIf { process.exitValue() == 0 }
                        } catch (_: IOException) {
                            null
                        }
                    }
                try {
                    reading.await()
                } finally {
                    killer.cancel()
                    // Ends a read that is still waiting, also when the caller was cancelled.
                    if (process.isAlive) process.destroyForcibly()
                }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private companion object {
        const val LOOK_MILLIS = 3_000L
        const val RUN_MILLIS = 8_000L
        const val STILL_MILLIS = 300L
        const val FAILED_MILLIS = 1_000L
        const val TEXT_BYTES = 64 * 1024
        const val CAPTURE_BYTES = 32 * 1024 * 1024
        val SIDES = listOf(1280, 960, 640)
        const val PICTURE_BYTES = 150 * 1024
        val QUALITIES = listOf(0.75f, 0.55f, 0.4f)
        const val COMMAND_QUEUE = 32
        /** Android 11: the first system this application sends single touch events to. */
        const val LIVE_TOUCH_SDK = 30
        /** Android 14: the first system this application sends wheel events to. */
        const val WHEEL_SDK = 34
        /** For older systems: how far one notch drags, as a fraction of the screen, and how long the drag takes. */
        const val WHEEL_DRAG = 0.1f
        const val WHEEL_DRAG_MILLIS = 350
        const val DONE = "ULTIMA-DONE"
        const val DONE_KEPT = 4096
        const val DONE_MILLIS = 8_000L
        const val DUMP_BYTES = 2 * 1024 * 1024
        /** About a second of frames; a watcher further behind than that waits for a key frame. */
        const val VIDEO_QUEUE = 30
        const val HD_START_MILLIS = 4_000L
        const val HD_BACKOFF_MILLIS = 30_000L
        const val VIDEO_BIT_RATE = 4_000_000
        const val RENEW_MILLIS = 1_000L
        const val LEAVE_MILLIS = 500L
        /** Long enough that a pause inside one frame is rare; it is how long a still screen's last frame waits. */
        const val QUIET_MILLIS = 40L
        const val TAP_FRACTION = 50
        const val LONG_PRESS_MILLIS = 450L
        const val SWIPE_MIN_MILLIS = 60L
        const val SWIPE_MILLIS = 5_000L
    }
}

/** The emulator serials in the output of `adb devices` that are ready; anything else is left out. */
internal fun emulatorSerials(devices: String): List<String> =
    devices.lineSequence().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        parts.firstOrNull()?.takeIf { parts.size == 2 && parts[1] == "device" && EMULATOR_SERIAL.matches(it) }
    }.distinct().sorted().toList()



/** Width and height of the first display as it is turned now, from `dumpsys window displays`. */
internal fun currentSize(output: String): Pair<Int, Int>? =
    Regex("\\bcur=([0-9]{2,5})x([0-9]{2,5})\\b").find(output)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

/** Width and height from `wm size`; an override, when set, is what the screen shows. */
internal fun screenSize(output: String): Pair<Int, Int>? {
    fun find(label: String) =
        Regex("$label size: ([0-9]{2,5})x([0-9]{2,5})").find(output)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }
    return find("Override") ?: find("Physical")
}

/**
 * The size a screen is recorded at: the shorter side at most 720 or 1080, the shape kept, both sides
 * even as video encoders want them.
 */
internal fun videoSize(width: Int, height: Int, hd: Boolean = false): Pair<Int, Int> {
    val shortSide = if (hd) 1080.0 else 720.0
    val scale = minOf(1.0, shortSide / minOf(width, height).coerceAtLeast(1), 4096.0 / maxOf(width, height).coerceAtLeast(1))
    fun even(value: Int) = ((value * scale).roundToInt() / 2 * 2).coerceAtLeast(2)
    return even(width) to even(height)
}

/** A number of wheel notches as the emulator's tool reads it: a plain decimal, never an exponent. */
internal fun notches(value: Float): String =
    ((value * 100).roundToInt() / 100.0).let { if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString() }

/** A fraction of the screen as a pixel inside it: 1 is the last pixel, not one past it. */
internal fun pixel(fraction: Float, size: Int): Int =
    (fraction * size).toInt().coerceIn(0, (size - 1).coerceAtLeast(0))

/** Android key codes of the keys a viewer can name. */
internal fun keyCode(key: ScreenKey): Int =
    when (key) {
        ScreenKey.BACK -> 4
        ScreenKey.HOME -> 3
        ScreenKey.RECENTS -> 187
        ScreenKey.POWER -> 26
        ScreenKey.VOLUME_UP -> 24
        ScreenKey.VOLUME_DOWN -> 25
        ScreenKey.ENTER -> 66
        ScreenKey.DELETE -> 67
        ScreenKey.UP -> 19
        ScreenKey.DOWN -> 20
        ScreenKey.LEFT -> 21
        ScreenKey.RIGHT -> 22
    }

private fun jpeg(image: BufferedImage, quality: Float): ByteArray {
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val out = ByteArrayOutputStream()
    try {
        MemoryCacheImageOutputStream(out).use { stream ->
            writer.output = stream
            val settings =
                writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = quality
                }
            writer.write(null, IIOImage(image, null, null), settings)
        }
    } finally {
        writer.dispose()
    }
    return out.toByteArray()
}

/**
 * Where adb is: the folder the user set, then `ANDROID_HOME`, `ANDROID_SDK_ROOT`, the default SDK
 * folders on Linux and macOS, then `PATH`. A folder may be the SDK or its `platform-tools`.
 */
internal fun findAdb(
    toolsPath: String? = null,
    environment: Map<String, String> = System.getenv(),
    home: String = System.getProperty("user.home"),
): Path? {
    fun inFolder(folder: String?): Path? {
        if (folder.isNullOrBlank()) return null
        val base = try { Path.of(folder) } catch (_: java.nio.file.InvalidPathException) { return null }
        // A relative entry would mean whatever folder the application was started in.
        if (!base.isAbsolute) return null
        return listOf(base.resolve("platform-tools").resolve("adb"), base.resolve("adb")).firstOrNull {
            Files.isRegularFile(it) && Files.isExecutable(it)
        }
    }
    if (!toolsPath.isNullOrBlank()) return inFolder(toolsPath)
    return inFolder(environment["ANDROID_HOME"])
        ?: inFolder(environment["ANDROID_SDK_ROOT"])
        ?: inFolder("$home/Android/Sdk")
        ?: inFolder("$home/Library/Android/sdk")
        ?: environment["PATH"].orEmpty().split(java.io.File.pathSeparator).firstNotNullOfOrNull(::inFolder)
}

/** The display name column may contain spaces. Only an explicitly Offline AVD can start. */
internal fun parseAvds(output: String): Map<String, Boolean> {
    return buildMap {
        for (row in output.lineSequence()) {
            val fields = row.trim().split(Regex("\\s+"))
            val id = fields.first()
            if (!AVD_ID.matches(id) || fields.size < 4) continue
            if (fields.last() == "Offline" && fields[fields.lastIndex - 1].startsWith("android-")) put(id, false)
            else if (fields.last().matches(EMULATOR_SERIAL) && fields[fields.lastIndex - 1] == "Online") put(id, true)
        }
    }
}
