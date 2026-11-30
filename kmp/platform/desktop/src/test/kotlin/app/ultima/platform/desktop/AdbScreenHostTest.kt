package app.ultima.platform.desktop

import app.ultima.domain.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import javax.imageio.ImageIO
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * What the emulator host asks of adb and what it makes of the answers (ADR-039). A script stands
 * in for adb, so nothing here proves what a real emulator does.
 */
class AdbScreenHostTest {
    private val directory: Path = Files.createTempDirectory("ultima-adb-host")
    private val adb: Path = directory.resolve("adb")
    private val calls: Path = directory.resolve("calls")
    private val typed: Path = directory.resolve("typed")
    private var time = 0L
    private val phone = "adb-ef084851-7DGfFI._adb-tls-connect._tcp"

    @BeforeTest fun install() {
        adb.writeText(
            """
            #!/bin/sh
            dir=${'$'}(dirname "${'$'}0")
            printf '%s\n' "${'$'}*" >> "${'$'}dir/calls"
            case "${'$'}*" in
              version) echo "Android Debug Bridge version 1.0.41"; echo "Version 37.0.1-test" ;;
              devices) cat "${'$'}dir/devices" ;;
              "-s "*" shell wm size") echo "Physical size: 1080x2400" ;;
              "-s "*" emu avd name") echo "Pixel_Test"; echo "OK" ;;
              "-s "*" exec-out screencap -p") cat "${'$'}dir/screen.png" ;;
              "-s "*" shell -T") cat >> "${'$'}dir/typed" ;;
              *) exit 1 ;;
            esac
            """
                .trimIndent()
        )
        Files.setPosixFilePermissions(adb, PosixFilePermissions.fromString("rwx------"))
        directory.resolve("devices").writeText(
            "List of devices attached\n$phone\tdevice\nemulator-5556\toffline\n" +
                "emulator-5554\tdevice\nemulator-5558\tunauthorized\n192.168.0.7:5555\tdevice\n\n"
        )
        picture(Color.BLUE)
    }

    @AfterTest fun remove() {
        background.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        directory.toFile().deleteRecursively()
    }

    private fun picture(color: Color, width: Int = 1080, height: Int = 2400) {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            this.color = color
            fillRect(0, 0, width, height)
            this.color = Color.WHITE
            fillRect(width / 4, height / 4, width / 2, height / 2)
            dispose()
        }
        val file = directory.resolve("screen.png.new")
        ImageIO.write(image, "png", file.toFile())
        Files.move(file, directory.resolve("screen.png"), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    /** Watches the list as a screen does until the host closes; [AdbScreenHost.io] answers only then. */
    private suspend fun listed(host: AdbScreenHost): List<DeviceScreen> {
        // Outside the test's own scope: a list is never finished, and the test must be able to end.
        watchers += background.launch { host.screens.collect {} }
        return withTimeout(20_000) { host.screens.first { it.isNotEmpty() } }
    }

    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
    private val watchers = mutableListOf<kotlinx.coroutines.Job>()

    private suspend fun typedLines(count: Int): List<String> =
        withTimeout(10_000) {
            while (!typed.exists() || typed.readText().lines().count { it.isNotEmpty() } < count) delay(20)
            typed.readText().lines().filter { it.isNotEmpty() }
        }

    @Test fun onlyReadyEmulatorsAreListedAndAPhoneIsNeverAddressed() = runBlocking<Unit> {
        AdbScreenHost(adb).use { host ->
            val screens = listed(host)
            assertEquals(listOf(DeviceScreen("emulator-5554", "Pixel_Test", 1080, 2400, true)), screens)
            assertNotNull(host.io("emulator-5554"))
            // Ids the host did not list give nothing, however they look.
            for (id in listOf(phone, "emulator-5556", "192.168.0.7:5555", "emulator-5554 -s x", ""))
                assertNull(host.io(id), id)
            assertTrue(host.tools().available)
            assertTrue("37.0.1-test" in host.tools().message)
        }
        val asked = calls.readText()
        assertFalse(phone in asked || "192.168.0.7" in asked || "emulator-5556" in asked, asked)
    }

    @Test fun aScreenIsReadOnlyWhileWatchedAndSentScaledAsJpeg() = runBlocking<Unit> {
        AdbScreenHost(adb).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            assertFalse("screencap" in calls.readText())

            val pictures = mutableListOf<ScreenPicture>()
            val watching = launch { io.frames.take(2).toList(pictures) }
            withTimeout(10_000) { while (pictures.isEmpty()) delay(20) }
            // An unchanged screen is not sent again.
            delay(900)
            assertEquals(1, pictures.size)
            picture(Color.RED)
            withTimeout(10_000) { watching.join() }

            val first = pictures[0]
            assertEquals(ScreenPictureFormat.JPEG, first.format)
            assertEquals(576 to 1280, first.width to first.height)
            assertTrue(first.bytes.size <= 150 * 1024)
            val decoded = ImageIO.read(ByteArrayInputStream(first.bytes))
            assertEquals(576 to 1280, decoded.width to decoded.height)
            assertEquals(listOf(1L, 2L), pictures.map { it.sequence })

            // Nobody watches any more: reading stops.
            delay(600)
            val before = calls.readText().lines().count { "screencap" in it }
            delay(900)
            assertEquals(before, calls.readText().lines().count { "screencap" in it })
        }
    }

    @Test fun touchesBecomeTapsAndSwipesInsideTheScreen() = runBlocking<Unit> {
        AdbScreenHost(adb, now = { time }).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            suspend fun touch(phase: TouchPhase, x: Float, y: Float) = io.input(ScreenInput.Touch(phase, x, y))

            // A short touch in one place is a tap; the far corner is the last pixel.
            touch(TouchPhase.DOWN, 1f, 1f)
            time += 80
            touch(TouchPhase.UP, 1f, 1f)
            // A moved touch is a swipe that lasts as long as the touch did.
            touch(TouchPhase.DOWN, 0.5f, 0.75f)
            touch(TouchPhase.MOVE, 0.5f, 0.5f)
            time += 300
            touch(TouchPhase.UP, 0.5f, 0.25f)
            // A long touch in one place is a long press.
            touch(TouchPhase.DOWN, 0f, 0f)
            time += 900
            touch(TouchPhase.UP, 0f, 0f)
            // A cancelled touch and a lift without a touch do nothing.
            touch(TouchPhase.DOWN, 0.2f, 0.2f)
            touch(TouchPhase.CANCEL, 0.2f, 0.2f)
            touch(TouchPhase.UP, 0.2f, 0.2f)
            // Positions outside the screen never reach adb.
            touch(TouchPhase.DOWN, -1f, 0.5f)
            touch(TouchPhase.UP, Float.NaN, 0.5f)
            io.input(ScreenInput.Key(ScreenKey.BACK))

            assertEquals(
                listOf(
                    "input tap 1079 2399 </dev/null",
                    "input swipe 540 1800 540 600 300 </dev/null",
                    "input swipe 0 0 0 0 900 </dev/null",
                    "input keyevent 4 </dev/null",
                ),
                typedLines(4),
            )
        }
    }

    @Test fun keysComeFromTheFixedListAndTextIsQuoted() = runBlocking<Unit> {
        AdbScreenHost(adb).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            for (key in ScreenKey.entries) io.input(ScreenInput.Key(key))
            io.input(ScreenInput.Text("it's 100%sure; reboot \$(id)\nnext"))
            // Nothing typeable, empty and oversized texts write no line at all.
            io.input(ScreenInput.Text("привет"))
            io.input(ScreenInput.Text(""))
            io.input(ScreenInput.Text("x".repeat(SCREEN_TEXT_LIMIT + 1)))
            io.input(ScreenInput.Key(ScreenKey.HOME))

            val lines = typedLines(ScreenKey.entries.size + 3)
            assertEquals(
                listOf(4, 3, 187, 26, 24, 25, 66, 67, 19, 20, 21, 22).map { "input keyevent $it </dev/null" },
                lines.take(ScreenKey.entries.size),
            )
            assertEquals(
                listOf(
                    "input text 'it'\\''s 100%' </dev/null",
                    "input text 'sure; reboot \$(id)next' </dev/null",
                    "input keyevent 3 </dev/null",
                ),
                lines.drop(ScreenKey.entries.size),
            )
            // One shell for all input, started without a terminal.
            assertEquals(1, calls.readText().lines().count { it == "-s emulator-5554 shell -T" })
        }
    }

    @Test fun anEmulatorThatLeftIsForgotten() = runBlocking<Unit> {
        AdbScreenHost(adb).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            val watched = launch { io.frames.collect {} }
            // adb not answering once forgets nothing.
            Files.move(directory.resolve("devices"), directory.resolve("devices.away"))
            delay(4_000)
            assertSame(io, host.io("emulator-5554"))
            directory.resolve("devices").writeText("List of devices attached\n$phone\tdevice\n")
            withTimeout(15_000) { host.screens.first { it.isEmpty() } }
            assertNull(host.io("emulator-5554"))
            // Its pictures end instead of waiting for ever.
            withTimeout(10_000) { watched.join() }
        }
    }

    @Test fun nothingIsKnownOnceNobodyWatchesTheListAndPicturesKeepCounting() = runBlocking<Unit> {
        AdbScreenHost(adb).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            assertEquals(1L, withTimeout(10_000) { io.frames.first() }.sequence)
            // Watching again after a pause continues the count, and a late watcher gets a picture at once.
            picture(Color.GREEN)
            assertEquals(2L, withTimeout(10_000) { io.frames.first() }.sequence)
            // A picture that cannot be read is skipped; the next good one arrives.
            // A watcher that joins at once may still be handed picture 2; the next one is 3.
            val waiting = launch { withTimeout(15_000) { assertEquals(3L, io.frames.first { it.sequence > 2 }.sequence) } }
            directory.resolve("screen.png").writeText("not a picture")
            delay(1_500)
            picture(Color.YELLOW)
            waiting.join()

            watchers.forEach { it.cancel() }
            withTimeout(10_000) { while (host.io("emulator-5554") != null) delay(20) }
        }
    }

    @Test fun anotherToolsFolderIsUsedAtOnceAndWhatWasListedIsForgotten() = runBlocking<Unit> {
        AdbScreenHost(adb).use { host ->
            listed(host)
            assertNotNull(host.io("emulator-5554"))
            // A folder without adb: said so, and nothing stays listed from the tools used before.
            val missing = host.locate(directory.resolve("nowhere").toString())
            assertFalse(missing.available)
            assertNull(host.io("emulator-5554"))
            assertFalse(host.tools().available)
            // The list empties too, so no screen keeps showing an emulator that cannot be read.
            withTimeout(15_000) { host.screens.first { it.isEmpty() } }
            // The folder that holds the stand-in adb, given as a folder.
            val found = host.locate(directory.toString())
            assertTrue(found.available, found.message)
            assertTrue(adb.toString() in found.message)
            withTimeout(15_000) { while (host.io("emulator-5554") == null) delay(50) }
        }
    }

    @Test fun withoutAdbNothingIsOfferedAndTheStatusSaysWhy() = runBlocking<Unit> {
        AdbScreenHost(null).use { host ->
            assertFalse(host.tools().available)
            val watching = background.launch { host.screens.collect {} }
            delay(300)
            assertTrue(host.screens.value.isEmpty())
            watching.cancel()
        }
        AdbScreenHost(directory.resolve("absent")).use { assertFalse(it.tools().available) }
    }

    /** Explicit local check against a running emulator; skipped everywhere else. */
    @Test fun readsAndDrivesARealEmulator() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(System.getenv("ULTIMA_EMULATOR_TEST") == "true")
        AdbScreenHost().use { host ->
            assertTrue(host.tools().available, host.tools().message)
            val screens = listed(host)
            assertTrue(screens.all { Regex("emulator-[0-9]+").matches(it.id) }, screens.toString())
            val screen = screens.first()
            val io = assertNotNull(host.io(screen.id))
            val started = System.nanoTime()
            val pictures = withTimeout(30_000) { io.frames.take(1).toList() }
            val first = pictures.single()
            val decoded = ImageIO.read(ByteArrayInputStream(first.bytes))
            assertEquals(first.width to first.height, decoded.width to decoded.height)
            assertTrue(first.bytes.size <= 150 * 1024, "${first.bytes.size} bytes")
            println(
                "REAL EMULATOR ${screen.title} ${screen.width}x${screen.height}: first picture " +
                    "${first.width}x${first.height}, ${first.bytes.size / 1024} KB after " +
                    "${(System.nanoTime() - started) / 1_000_000} ms"
            )
            // Opens the notification shade and closes it again; pictures must follow.
            val seen = mutableListOf<ScreenPicture>()
            val watching = launch { io.frames.collect { seen += it } }
            val before = System.nanoTime()
            io.input(ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.01f))
            delay(250)
            io.input(ScreenInput.Touch(TouchPhase.UP, 0.5f, 0.7f))
            withTimeout(20_000) { while (seen.size < 3) delay(50) }
            println("REAL EMULATOR ${seen.size} pictures in ${(System.nanoTime() - before) / 1_000_000} ms after a swipe")
            io.input(ScreenInput.Key(ScreenKey.BACK))
            delay(1500)
            watching.cancel()

            // Video: the recording decoded by FFmpeg while the notification shade moves.
            val decoder = assertNotNull(H264Decoder.open(), "FFmpeg did not load")
            decoder.use {
                val asked = System.nanoTime()
                val arrivals = ArrayList<Long>()
                var decoded = 0
                var decodeNanos = 0L
                var keys = 0
                var size = 0 to 0
                var bytes = 0L
                val showing = launch {
                    io.video.collect { unit ->
                        val before = System.nanoTime()
                        val picture = decoder.decode(unit.bytes)
                        decodeNanos += System.nanoTime() - before
                        if (picture != null) {
                            decoded++
                            size = picture.width to picture.height
                        }
                        if (unit.keyFrame) keys++
                        bytes += unit.bytes.size
                        arrivals += System.nanoTime()
                    }
                }
                withTimeout(20_000) { while (arrivals.isEmpty()) delay(10) }
                val firstAfter = (arrivals.first() - asked) / 1_000_000
                delay(1_500)
                val still = arrivals.size
                val moved = System.nanoTime()
                repeat(4) {
                    io.input(ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.01f))
                    delay(250)
                    io.input(ScreenInput.Touch(TouchPhase.UP, 0.5f, 0.7f))
                    delay(900)
                    io.input(ScreenInput.Key(ScreenKey.BACK))
                    delay(900)
                }
                val moving = arrivals.drop(still)
                val reaction = moving.firstOrNull()?.let { (it - moved) / 1_000_000 }
                val seconds = (System.nanoTime() - moved) / 1e9
                showing.cancel()
                assertTrue(decoded > 10, "$decoded pictures decoded")
                assertEquals(arrivals.size, decoded, "every frame must decode")
                println(
                    "REAL EMULATOR VIDEO ${size.first}x${size.second}: first picture after $firstAfter ms; " +
                        "$still frames on the still screen, ${moving.size} in ${"%.1f".format(seconds)} s of movement " +
                        "(${"%.1f".format(moving.size / seconds)} a second on average); first frame $reaction ms after the touch began; " +
                        "decode ${"%.2f".format(decodeNanos / 1e6 / decoded.coerceAtLeast(1))} ms a frame; " +
                        "$keys key frames; ${bytes / 1024} KB in all"
                )
            }
        }
    }

    @Test fun adbOutputIsReadNarrowly() {
        assertEquals(
            listOf("emulator-5554", "emulator-5556"),
            emulatorSerials(
                "List of devices attached\nemulator-5556 device\nemulator-5554\tdevice\nemulator-5554\tdevice\n" +
                    "emulator-55\tdevice\nemulator-5560\toffline\nxemulator-5562\tdevice\n" +
                    "emulator-5564 device extra\n$phone\tdevice\n"
            ),
        )
        assertEquals(1080 to 2400, screenSize("Physical size: 1080x2400\n"))
        assertEquals(720 to 1600, screenSize("Physical size: 1080x2400\nOverride size: 720x1600\n"))
        assertNull(screenSize("error: closed"))
        assertEquals(0, pixel(0f, 1080))
        assertEquals(1079, pixel(1f, 1080))
        assertEquals(540, pixel(0.5f, 1080))
        assertEquals(0, pixel(0.5f, 0))
    }

    @Test fun adbIsFoundInTheSetFolderThenTheUsualPlaces() {
        fun sdk(name: String): Path {
            val tools = Files.createDirectories(directory.resolve(name).resolve("platform-tools"))
            check(Files.createFile(tools.resolve("adb")).toFile().setExecutable(true))
            return directory.resolve(name)
        }
        val home = sdk("home/Android/Sdk").parent.parent
        val fromEnvironment = sdk("env")
        val chosen = sdk("chosen")
        val none = emptyMap<String, String>()

        assertEquals(home.resolve("Android/Sdk/platform-tools/adb"), findAdb(null, none, home.toString()))
        assertEquals(
            fromEnvironment.resolve("platform-tools/adb"),
            findAdb(null, mapOf("ANDROID_HOME" to fromEnvironment.toString()), home.toString()),
        )
        // A folder set by hand is the only place looked at, as the SDK or as its tools folder.
        assertEquals(chosen.resolve("platform-tools/adb"), findAdb(chosen.toString(), none, home.toString()))
        assertEquals(
            chosen.resolve("platform-tools/adb"),
            findAdb(chosen.resolve("platform-tools").toString(), none, home.toString()),
        )
        assertNull(findAdb(directory.resolve("nowhere").toString(), none, home.toString()))
        assertEquals(
            chosen.resolve("platform-tools/adb"),
            findAdb(null, mapOf("PATH" to "/nonexistent:${chosen.resolve("platform-tools")}"), "/nonexistent"),
        )
        assertNull(findAdb(null, none, "/nonexistent"))
        // A relative entry would mean the folder the application happened to start in.
        assertNull(findAdb(null, mapOf("PATH" to ".:platform-tools", "ANDROID_HOME" to "."), "/nonexistent"))
    }
}
