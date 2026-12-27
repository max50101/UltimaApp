package app.ultima.platform.desktop

import app.ultima.domain.*
import java.io.DataInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/** One local picker per workspace. The child owns the native window reference. */
class DesktopApplications internal constructor(private val launcher: suspend (List<String>) -> Process) : ApplicationWindows {
    private val child = AtomicReference<Process?>()
    private val selected = MutableStateFlow<WindowOffer?>(null)
    override val active = selected.asStateFlow()

    override fun stop() {
        selected.value = null
        child.get()?.destroyForcibly()
    }

    override suspend fun choose() = runPicker(emptyList())
    override suspend fun open(app: DesktopApp, control: Boolean) =
        runPicker(listOf(app.name.lowercase(), if (control) "control" else "view"))

    private suspend fun runPicker(arguments: List<String>) = withContext(Dispatchers.IO) {
        val process = launcher(arguments)
        if (!child.compareAndSet(null, process)) {
            process.destroyForcibly()
            return@withContext
        }
        // Cancellation must also interrupt a blocking read while the native picker is open.
        val cleanup = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { process.destroyForcibly() }
        }
        try {
            val stream = DataInputStream(process.inputStream.buffered())
            val header = StringBuilder()
            while (header.length < 100) {
                val byte = stream.read()
                if (byte < 0 || byte == 10) break
                header.append(byte.toChar())
            }
            if (header.isNotEmpty()) {
                val (name, width, height, input) = header.split('|')
                require(input == "0" || input == "1")
                require(arguments.isEmpty() || (input == "1") == (arguments.last() == "control"))
                require(width.toInt() > 0 && height.toInt() > 0)
                val scale = minOf(1.0, 1600.0 / width.toInt(), 1000.0 / height.toInt())
                val screen = DeviceScreen(
                    "app-" + UUID.randomUUID(), name,
                    (width.toInt() * scale).toInt().coerceAtLeast(2),
                    (height.toInt() * scale).toInt().coerceAtLeast(2), true,
                )
                val io = WindowIo(input == "1") { process.destroyForcibly() }
                selected.value = WindowOffer(screen, input == "1", io)
                io.read(process, stream)
            }
            val result = process.waitFor()
            if (result != 0 && currentCoroutineContext().isActive) {
                check(selected.value == null && result == 137)
            }
        } catch (failure: IOException) {
            if (selected.value != null) throw failure
        } finally {
            selected.value = null
            cleanup.cancel()
            process.destroyForcibly()
            child.compareAndSet(process, null)
        }
    }

    companion object {
        fun available(): DesktopApplications? = when {
            System.getProperty("os.name").startsWith("Mac") &&
                (System.getProperty("os.version").substringBefore('.').toIntOrNull() ?: 0) >= 14 -> DesktopApplications { args ->
                ProcessBuilder(listOf(macWindowHelper().toString()) + args)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            }
            System.getenv("XDG_SESSION_TYPE") == "x11" && Files.isExecutable(Path.of("/usr/bin/python3")) ->
                DesktopApplications { args ->
                    val script = checkNotNull(DesktopApplications::class.java.getResource("application_window.py")).readText()
                    ProcessBuilder(listOf("/usr/bin/python3", "-I", "-u", "-c", script) + args)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .apply { environment()["GDK_BACKEND"] = "x11" }.start()
                }
            else -> null
        }
    }
}

// Keep the helper pipe line-oriented. X11 Unicode keysyms keep text separate
// from function keys such as Return (0xff0d) even for full-width characters.
internal fun windowTextKeys(text: String): String = text.codePoints().toArray().asSequence()
    .filter { it in 32..126 || (it in 160..0x10ffff && it !in 0xd800..0xdfff && it !in 0x2028..0x2029) }
    .joinToString("\n") { "key ${if (it < 128) it else 0x01000000 or it}" }

/** One encoder serves all viewers. A single key request can just mean a new viewer. */
internal class WindowVideoQuality(private val offer: (String) -> Boolean) {
    private val levels = listOf("low", "normal", "high")
    private var level = 1
    private var ceiling = levels.lastIndex
    private var nextUpgrade = 0L
    private var lastRequest: Long? = null

    @Synchronized
    fun start(now: Long, mode: ScreenQuality = ScreenQuality.BALANCED) {
        ceiling = if (mode == ScreenQuality.PERFORMANCE) 0 else levels.lastIndex
        val initial = when (mode) {
            ScreenQuality.PERFORMANCE -> 0
            ScreenQuality.BALANCED -> 1
            ScreenQuality.QUALITY -> levels.lastIndex
        }
        level = if (initial == 1 || offer("quality " + levels[initial])) initial else 1
        nextUpgrade = now + 12_000
        lastRequest = null
    }

    @Synchronized
    fun feedback(now: Long, congested: Boolean) {
        val elapsed = lastRequest?.let { now - it }
        // Coalesce bursts. Repeated decoder resyncs also signal a struggling receiver.
        if (elapsed != null && elapsed < 900) return
        val lower = level > 0 && (congested || (elapsed != null && elapsed < 5_000))
        if (offer(if (lower) "quality " + levels[level - 1] else "keyframe")) {
            if (lower) level--
            lastRequest = now
            nextUpgrade = now + 30_000
        }
    }

    @Synchronized
    fun frame(now: Long) {
        if (level < ceiling && now >= nextUpgrade && offer("quality " + levels[level + 1])) {
            level++
            nextUpgrade = now + 30_000
        }
    }
}

private class WindowIo(private val control: Boolean, private val stopCapture: () -> Unit) : DeviceScreenIo {
    override val frames = emptyFlow<ScreenPicture>()
    private val packets = MutableSharedFlow<ScreenVideoUnit>(extraBufferCapacity = 8)
    override val video get() = videoAt(ScreenQuality.BALANCED)

    // DesktopScreenSharing runs one recording per window, combining all viewer preferences.
    override fun videoAt(quality: ScreenQuality): Flow<ScreenVideoUnit> = packets
        .onSubscription {
            commands.send("watch")
            this@WindowIo.quality.start(now(), quality)
        }
        .onCompletion {
            // Never leave capture running without a viewer if the helper stopped reading.
            if (packets.subscriptionCount.value == 0 && commands.trySend("idle").isFailure) stopCapture()
        }
    private val commands = Channel<String>(128)
    private val quality = WindowVideoQuality { commands.trySend(it).isSuccess }
    private fun now() = System.nanoTime() / 1_000_000

    override fun requestKeyFrame() = quality.feedback(now(), congested = false)
    override fun videoCongested() = quality.feedback(now(), congested = true)

    override suspend fun input(event: ScreenInput) {
        if (!control || !event.acceptable || packets.subscriptionCount.value == 0) return
        val command = when (event) {
            is ScreenInput.Touch -> "${event.phase.name.lowercase()} ${event.x} ${event.y}"
            is ScreenInput.RightClick -> "right ${event.x} ${event.y}"
            is ScreenInput.Scroll -> "scroll ${event.x} ${event.y} ${event.right} ${event.down}"
            is ScreenInput.Text -> windowTextKeys(event.text)
            is ScreenInput.Key -> "key " + when (event.key) {
                ScreenKey.ENTER -> 0xff0d
                ScreenKey.DELETE -> 0xff08
                ScreenKey.BACK -> 0xff1b
                ScreenKey.LEFT -> 0xff51
                ScreenKey.UP -> 0xff52
                ScreenKey.RIGHT -> 0xff53
                ScreenKey.DOWN -> 0xff54
                else -> return
            }
        }
        if (command.isNotEmpty()) commands.trySend(command)
    }

    suspend fun read(process: Process, stream: DataInputStream) = coroutineScope {
        val writer = launch {
            val out = process.outputStream.bufferedWriter()
            try {
                for (line in commands) {
                    out.write(line)
                    out.newLine()
                    out.flush()
                }
            } catch (_: IOException) {
                // The picker was closed.
            }
        }
        try {
            var sequence = 0L
            var waitingForKey = true
            while (isActive) {
                val length = try { stream.readInt() } catch (_: java.io.EOFException) { break }
                check(length in 1..4_194_304)
                val key = stream.readBoolean()
                val bytes = ByteArray(length)
                stream.readFully(bytes)
                sequence++
                if (packets.subscriptionCount.value == 0 || (waitingForKey && !key)) continue
                waitingForKey = !packets.tryEmit(ScreenVideoUnit(sequence, key, bytes))
                if (waitingForKey) videoCongested() else quality.frame(now())
            }
        } finally {
            writer.cancel()
        }
    }
}
