package app.ultima.platform.desktop

import app.ultima.domain.DEVICE_SCREEN_LIMIT
import app.ultima.domain.DeviceScreen
import app.ultima.domain.DeviceScreenHost
import app.ultima.domain.DeviceScreenIo
import app.ultima.domain.ScreenInput
import app.ultima.domain.ScreenKey
import app.ultima.domain.ScreenPicture
import app.ultima.domain.ScreenPictureFormat
import app.ultima.domain.ScreenToolStatus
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
    /** Milliseconds of a clock that never jumps; only differences are used. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : DeviceScreenHost, AutoCloseable {
    @Volatile private var adb: Path? = found
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val known = HashMap<String, Emulator>()

    override val screens: StateFlow<List<DeviceScreen>> =
        flow {
                try {
                    var listed = emptyList<DeviceScreen>()
                    while (true) {
                        // adb not answering once is not the emulators leaving; no adb at all is.
                        listed = if (adb == null) emptyList() else look() ?: listed
                        emit(listed)
                        delay(LOOK_MILLIS)
                    }
                } finally {
                    forget { true }
                }
            }
            .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), emptyList())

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
                    forget { it.screen.id == serial }
                    Emulator(DeviceScreen(serial, name, size.first, size.second, true))
                        .also { synchronized(lock) { known[serial] = it } }
                        .screen
                }
            }
        }
    }

    private suspend fun size(serial: String): Pair<Int, Int>? =
        screenSize(run("-s", serial, "shell", "wm", "size")?.toString(Charsets.UTF_8).orEmpty())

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

    private inner class Emulator(val screen: DeviceScreen) : DeviceScreenIo {
        private val serial = screen.id
        /** Ends with this emulator, so nothing of it outlives it. */
        private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        /** Keeps growing while the emulator is known, also across a pause in watching. */
        private val sequence = AtomicLong()
        private val commands = Channel<String>(COMMAND_QUEUE)
        private val gesture = Mutex()
        private var down: Triple<Float, Float, Long>? = null
        @Volatile private var size = screen.width to screen.height
        @Volatile private var writer: kotlinx.coroutines.Job? = null
        @Volatile private var shell: Process? = null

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
         * A touch becomes one command when the finger lifts: a tap, or a swipe that lasts as long
         * as the touch did, which also gives a long press. Each `input` call starts a program on
         * the emulator, so one per movement would lag far behind the finger.
         */
        override suspend fun input(event: ScreenInput) {
            if (!event.acceptable) return
            when (event) {
                is ScreenInput.Key -> queue(listOf("input keyevent ${keyCode(event.key)}"))
                is ScreenInput.Text -> queue(adbTextArguments(event.text).map { "input text $it" })
                is ScreenInput.Touch ->
                    gesture.withLock {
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

        /** All lines of one event go in together or not at all; a full queue drops the event. */
        private fun queue(lines: List<String>) {
            if (lines.isEmpty()) return
            // Each command gets an empty standard input, so it cannot read the lines after it.
            if (commands.trySend(lines.joinToString("") { "$it </dev/null\n" }).isFailure) return
            if (writer == null)
                synchronized(this) {
                    if (writer == null) writer = own.launch { write() }
                }
        }

        private suspend fun write() = try {
            for (lines in commands) {
                try {
                    val process = shell?.takeIf { it.isAlive } ?: open().also { shell = it }
                    withContext(Dispatchers.IO) {
                        process.outputStream.write(lines.toByteArray(Charsets.US_ASCII))
                        process.outputStream.flush()
                    }
                } catch (_: IOException) {
                    // The emulator or adb went away; the next event starts a new shell.
                    shell?.destroyForcibly()
                    shell = null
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
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()

        fun end() {
            commands.close()
            own.cancel()
            shell?.destroyForcibly()
        }
    }

    /**
     * Runs adb to its end and returns what it printed, or null when it is missing, fails, prints
     * more than [limit] or takes longer than [RUN_MILLIS]. Cancelling the caller ends adb.
     */
    private suspend fun run(vararg arguments: String, limit: Int = TEXT_BYTES): ByteArray? {
        val process =
            withContext(Dispatchers.IO) {
                val tool = adb?.takeIf { Files.isExecutable(it) } ?: return@withContext null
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
                    delay(RUN_MILLIS)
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
        parts.firstOrNull()?.takeIf { parts.size == 2 && parts[1] == "device" && EMULATOR.matches(it) }
    }.distinct().sorted().toList()

private val EMULATOR = Regex("emulator-[0-9]{4,5}")

/** Width and height from `wm size`; an override, when set, is what the screen shows. */
internal fun screenSize(output: String): Pair<Int, Int>? {
    fun find(label: String) =
        Regex("$label size: ([0-9]{2,5})x([0-9]{2,5})").find(output)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }
    return find("Override") ?: find("Physical")
}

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
