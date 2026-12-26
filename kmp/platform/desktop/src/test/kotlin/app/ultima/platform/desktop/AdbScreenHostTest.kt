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
    @Test fun cliListingsUseAvdIdsAndExcludeUnrecognizedOrUnsafeRows() {
        val listing = """
            AVD ID     AVD Name       API Level     Status     Serial
            Pixel_9    Pixel 9        android-36    Offline
            Test.a     Test a         android-37.0  Online     emulator-5554
            --cold     Cold           android-36    Offline
            bad/path   Bad            android-36    Offline
            Unknown    Unknown        android-36    Starting
        """.trimIndent()
        assertEquals(mapOf("Pixel_9" to false, "Test.a" to true), parseAvds(listing))
    }

    @Test fun cliLaunchValidatesTheCurrentListAndNeverForwardsOtherArguments() = runBlocking {
        val cli = directory.resolve("android")
        val arguments = directory.resolve("launch")
        cli.writeText(
            """
            #!/bin/sh
            case "$*" in
              "emulator list --long") echo "Pixel_9 Pixel 9 android-36 Offline";;
              *) echo "$*" > "$arguments";;
            esac
            """.trimIndent()
        )
        Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"))
        AdbScreenHost(adb, cli = cli).use { host ->
            assertEquals(listOf("Pixel_9"), host.savedAvds())
            assertFailsWith<SyncFailure> { host.startAvd("--cold", true) }
            assertFailsWith<SyncFailure> { host.startAvd("Pixel_9", false) { false } }
            assertFailsWith<SyncFailure> { host.stopAvd(phone, "Pixel_Test") }
            assertFailsWith<SyncFailure> { host.stopAvd("emulator-5554", "Other") }
            assertFailsWith<SyncFailure> { host.stopAvd("emulator-5554", "Pixel_Test") { false } }
            assertFalse(arguments.exists())
            host.stopAvd("emulator-5554", "Pixel_Test")
            assertEquals("emulator stop emulator-5554", arguments.readText().trim())
            host.startAvd("Pixel_9", false)
            assertEquals("emulator start Pixel_9", arguments.readText().trim())
            host.startAvd("Pixel_9", true)
            assertEquals("emulator start --headless Pixel_9", arguments.readText().trim())
        }
    }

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
              devices) if [ -f "${'$'}dir/fail-once" ]; then
                         mv "${'$'}dir/fail-once" "${'$'}dir/failed"
                         exit 1
                       fi
                       cat "${'$'}dir/devices" ;;
              "-s emulator-5554 shell getprop sys.boot_completed") echo "1" ;;
              "-s emulator-5554 install -r "*) echo "Success" ;;
              "-s emulator-5554 shell monkey -p org.example.debug -c android.intent.category.LAUNCHER 1") echo "Events injected: 1" ;;
              "-s "*" shell wm size") echo "Physical size: 1080x2400" ;;
              "-s "*" shell getprop ro.build.version.sdk") cat "${'$'}dir/sdk" 2>/dev/null || exit 1 ;;
              "-s "*" shell dumpsys window displays") cat "${'$'}dir/displays" 2>/dev/null || exit 1 ;;
              "-s "*" emu avd name") echo "Pixel_Test"; echo "OK" ;;
              "-s "*" exec-out screencap -p") cat "${'$'}dir/screen.png" ;;
              "-s "*" shell -T")
                # A shell: keeps what it is told and answers what it is asked to say.
                while IFS= read -r line; do
                  case "${'$'}line" in
                    "echo "*) [ -f "${'$'}dir/slow" ] && sleep 0.3; echo "${'$'}{line#echo }" ;;
                    *) printf '%s\n' "${'$'}line" >> "${'$'}dir/typed" ;;
                  esac
                done ;;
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

    @Test fun androidProjectActionsUseOnlyTheSelectedEmulatorAndPublishToItsProject() = runBlocking<Unit> {
        val root = Files.createDirectory(directory.resolve("Demo project")).toRealPath()
        val module = Files.createDirectories(root.resolve("app"))
        Files.createDirectories(module.resolve("src/main")).resolve("AndroidManifest.xml").writeText("<manifest/>")
        module.resolve("build.gradle.kts").writeText("""plugins { id("com.android.application") }""")
        val dir = Files.createDirectories(module.resolve("build/outputs/apk/debug"))
        dir.resolve("debug.apk").writeText("fixture")
        val metadata = dir.resolve("output-metadata.json")
        metadata.writeText("""{"applicationId":"org.example.debug","elements":[{"outputFile":"debug.apk"}]}""")
        root.resolve("gradlew").writeText("""echo "$*" >> tasks
sleep 0.2
echo "> Task :app:compileDebugKotlin"
""")
        val cli = directory.resolve("android")
        cli.writeText("""#!/bin/sh
case "$*" in
  "emulator list --long") echo "Pixel_Test Pixel Test android-36 Offline";;
  "emulator start Pixel_Test") echo "$*" > "$directory/launch";;
  *) exit 1;;
esac
""")
        Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"))
        AdbScreenHost(adb, cli).use { host ->
            val projects = DesktopProjects(directory, androidHost = host)
            val id = projects.page(ProjectRequest(ProjectOp.IMPORT, argument = root.toString()), false).rows.single().id
            suspend fun request(query: String) = projects.android.request(id, query) { _, _ -> true }
            suspend fun done() = withTimeout(7000) {
                var state = request("status")
                while ("\"busy\":true" in state) { delay(25); state = request("status") }
                state
            }
            try {
                assertEquals("""[":app"]""", request("info"))
                assertEquals("Pixel_Test", request("profiles"))
                val args = ":app Pixel_Test emulator-5554"
                assertFails { request("run :app Pixel_Test $phone") }
                assertFails { request("run :app:other Pixel_Test emulator-5554") }
                assertFails { request("shell $args") }
                assertFails { request("attach :app Other emulator-5554") }
                assertFails { projects.android.request(id, "run $args") { serial, _ -> serial == null } }
                assertFalse(root.resolve("tasks").exists())
                var checks = 0
                assertEquals("ok", projects.android.request(id, "start :app Pixel_Test -") { _, name ->
                    name == null || ++checks < 3
                })
                assertContains(done(), "access changed")
                assertFalse(directory.resolve("launch").exists())
                assertEquals("ok", request("run :app Pixel_Test -"))
                assertEquals("busy", request("run $args"))
                assertContains(done(), "App launched on Pixel_Test")
                assertContains(directory.resolve("launch").readText(), "emulator start Pixel_Test")
                assertContains(calls.readText(), "-s emulator-5554 install -r $dir/debug.apk")
                assertFalse(calls.readText().contains(phone))
                assertEquals("ok", request("test $args"))
                assertContains(done(), "Debug tests passed")
                assertEquals("ok", request("release $args"))
                assertContains(done(), "Release build complete")
                assertEquals(listOf("assembleDebug", "testDebugUnitTest", "assembleRelease"),
                    Files.readAllLines(root.resolve("tasks")).map { it.substringAfter("--project-dir $module ") })
                assertEquals("", projects.results.read(id, null, "list"))
                val encoded = request("attach $args")
                assertTrue(encoded.length <= 245760)
                assertTrue(ChatImages.dataUrl(encoded).startsWith("data:image/"))
                assertEquals("", projects.results.read(id, null, "list"))
                assertEquals("ok", request("save $args"))
                assertContains(projects.results.read(id, null, "list"), "Pixel_Test-")
                assertContains(DesktopProjects(directory).android.request(id, "status") { _, _ -> true }, "Pixel_Test")
                metadata.writeText(metadata.readText().replace("debug.apk", "../other.apk"))
                assertFails { projects.android.apk(module) }
                root.resolve("gradlew").writeText("echo 'private build log'; exit 1")
                request("build $args")
                val failed = done()
                assertContains(failed, "\"failed\":true")
                assertFalse("private build log" in failed)
            } finally { projects.close() }
        }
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

    @Test fun aFingerIsFollowedOnAnEmulatorThatTakesSingleTouchEvents() = runBlocking<Unit> {
        directory.resolve("sdk").writeText("37\n")
        // An emulator that needs a moment for each event, as a real one does.
        directory.resolve("slow").writeText("")
        AdbScreenHost(adb).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            suspend fun touch(phase: TouchPhase, x: Float, y: Float) = io.input(ScreenInput.Touch(phase, x, y))

            // A movement or a lift without a touch is nothing.
            touch(TouchPhase.MOVE, 0.5f, 0.5f)
            touch(TouchPhase.UP, 0.5f, 0.5f)
            touch(TouchPhase.DOWN, 0.5f, 0.75f)
            // Positions come faster than the emulator takes them: older ones are replaced.
            for (step in 1..40) {
                delay(25)
                touch(TouchPhase.MOVE, 0.5f, 0.75f - step * 0.01f)
            }
            touch(TouchPhase.UP, 1f, 0.25f)
            // A touch that never ended is ended before the next begins; a cancelled one ends as cancelled.
            touch(TouchPhase.DOWN, 0f, 0f)
            touch(TouchPhase.DOWN, 0.25f, 0.5f)
            touch(TouchPhase.CANCEL, 0.25f, 0.5f)
            io.input(ScreenInput.Key(ScreenKey.HOME))

            withTimeout(30_000) {
                while (!typed.exists() || "keyevent 3" !in typed.readText()) delay(50)
            }
            val lines = typed.readText().lines().filter { it.isNotEmpty() }.map { it.removeSuffix(" </dev/null") }
            assertEquals("input motionevent DOWN 540 1800", lines.first())
            val up = lines.indexOf("input motionevent UP 1079 600")
            // The finger lifts where it is: the way there comes right before the lift.
            assertEquals("input motionevent MOVE 1079 600", lines[up - 1])
            val moves = lines.take(up - 1).drop(1)
            assertTrue(up > 1 && moves.all { it.startsWith("input motionevent MOVE 540 ") }, lines.toString())
            // Fewer than were sent, never out of order, and none after the finger lifted.
            assertTrue(moves.size in 1..20, "${moves.size} positions reached the emulator")
            val heights = moves.map { it.substringAfterLast(' ').toInt() }
            assertEquals(heights.sortedDescending(), heights)
            assertEquals(
                listOf(
                    "input motionevent DOWN 0 0",
                    "input motionevent CANCEL 270 1200",
                    "input motionevent DOWN 270 1200",
                    "input motionevent CANCEL 270 1200",
                    "input keyevent 3",
                ),
                lines.drop(up + 1),
            )
        }
    }

    @Test fun theWheelIsPassedOnAsAWheelWhereTheEmulatorHasOneAndAsASlowDragWhereNot() = runBlocking<Unit> {
        directory.resolve("sdk").writeText("37\n")
        AdbScreenHost(adb).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            // A mouse counts down and right as positive, Android up and left.
            io.input(ScreenInput.Scroll(0.5f, 0.5f, 0f, 1f))
            io.input(ScreenInput.Scroll(1f, 0f, -2f, 0.25f))
            io.input(ScreenInput.Scroll(0.5f, 0.5f, 0f, 0f))
            io.input(ScreenInput.Scroll(0.5f, 0.5f, Float.NaN, 1f))
            assertEquals(
                listOf(
                    "input mouse scroll 540 1200 --axis VSCROLL,-1 --axis HSCROLL,0 </dev/null",
                    "input mouse scroll 1079 0 --axis VSCROLL,-0.25 --axis HSCROLL,-2 </dev/null",
                ),
                typedLines(2),
            )
        }
        assertEquals(listOf("0", "-1", "2", "0.25", "-0.13", "10"), listOf(0f, -1f, 2f, 0.25f, -0.13f, 10f).map(::notches))
        // An emulator too old for the wheel command, or one that does not say what it is.
        typed.toFile().delete()
        directory.resolve("sdk").writeText("31\n")
        AdbScreenHost(adb).use { host ->
            listed(host)
            assertNotNull(host.io("emulator-5554")).input(ScreenInput.Scroll(0.5f, 0.5f, 0f, 1f))
            assertEquals(listOf("input swipe 540 1200 540 960 350 </dev/null"), typedLines(1))
        }
    }

    @Test fun aFlickAndAFloodKeepWhereATouchBeginsAndEnds() = runBlocking<Unit> {
        directory.resolve("sdk").writeText("37\n")
        directory.resolve("slow").writeText("")
        AdbScreenHost(adb).use { host ->
            listed(host)
            val io = assertNotNull(host.io("emulator-5554"))
            // One notch of the wheel, or a flick: down, one position, up, with no time in between.
            // The position is replaced before the emulator takes it, yet the drag still happens.
            io.input(ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.5f))
            io.input(ScreenInput.Touch(TouchPhase.MOVE, 0.5f, 0.38f))
            io.input(ScreenInput.Touch(TouchPhase.UP, 0.5f, 0.38f))
            // Far more keys than the emulator can take at once: the rest are dropped, but a touch
            // begun before the flood still ends.
            io.input(ScreenInput.Touch(TouchPhase.DOWN, 0.25f, 0.25f))
            repeat(200) { io.input(ScreenInput.Key(ScreenKey.VOLUME_UP)) }
            io.input(ScreenInput.Touch(TouchPhase.UP, 0.25f, 0.25f))

            withTimeout(60_000) {
                while (!typed.exists() || "motionevent UP 270 600" !in typed.readText()) delay(50)
            }
            val lines = typed.readText().lines().filter { it.isNotEmpty() }.map { it.removeSuffix(" </dev/null") }
            assertEquals(
                listOf("input motionevent DOWN 540 1200", "input motionevent MOVE 540 912", "input motionevent UP 540 912", "input motionevent DOWN 270 600"),
                lines.take(4),
            )
            val keys = lines.count { it == "input keyevent 24" }
            assertTrue(keys in 1..40, "$keys of 200 keys were taken")
            assertEquals(listOf("input motionevent MOVE 270 600", "input motionevent UP 270 600"), lines.takeLast(2))
        }
    }

    @Test fun aTurnedScreenIsListedWithItsNewSizeAndItsOldPicturesEnd() = runBlocking<Unit> {
        // The window manager's own state follows a rotation; `wm size` in the stand-in never does.
        directory.resolve("displays").writeText("  Display: mDisplayId=0\n    init=1080x2400 420dpi cur=1080x2400 app=1080x2337\n")
        AdbScreenHost(adb).use { host ->
            assertEquals(1080 to 2400, listed(host).single().let { it.width to it.height })
            val io = assertNotNull(host.io("emulator-5554"))
            val watched = launch { io.frames.collect {} }
            directory.resolve("displays").writeText("    init=1080x2400 420dpi cur=2400x1080 app=2337x1080\n")
            val turned = withTimeout(20_000) { host.screens.first { it.singleOrNull()?.width == 2400 } }.single()
            assertEquals(1080, turned.height)
            // The emulator as it was is over; whoever watched it is told and takes the new one.
            withTimeout(10_000) { watched.join() }
            assertNotSame(io, host.io("emulator-5554"))
        }
        assertEquals(2400 to 1080, currentSize("init=1080x2400 420dpi cur=2400x1080 app=2337x1080"))
        assertNull(currentSize("Physical size: 1080x2400"))
        assertNull(currentSize("recur=1080x2400"))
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

    @Test fun theFirstListingSkipsStartupAndAFailedAdbCall() = runBlocking<Unit> {
        directory.resolve("fail-once").writeText("")
        AdbScreenHost(adb).use { host ->
            val first = withTimeout(20_000) { host.listings.first() }
            assertTrue(directory.resolve("failed").exists())
            assertEquals(listOf("emulator-5554"), first.map { it.id })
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

    /** A finger drawn down from the top edge, as a hand would: down, positions on the way, up. */
    private suspend fun drag(io: DeviceScreenIo) {
        io.input(ScreenInput.Touch(TouchPhase.DOWN, 0.5f, 0.01f))
        for (step in 1..8) {
            delay(30)
            io.input(ScreenInput.Touch(TouchPhase.MOVE, 0.5f, 0.01f + step * 0.085f))
        }
        io.input(ScreenInput.Touch(TouchPhase.UP, 0.5f, 0.7f))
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
            drag(io)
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
                        } else io.requestKeyFrame() // As the pane does: go on from a new key frame.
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
                    drag(io)
                    delay(900)
                    io.input(ScreenInput.Key(ScreenKey.BACK))
                    delay(900)
                }
                val moving = arrivals.drop(still)
                val reaction = moving.firstOrNull()?.let { (it - moved) / 1_000_000 }
                val seconds = (System.nanoTime() - moved) / 1e9
                showing.cancel()
                assertTrue(decoded > 10, "$decoded pictures decoded")
                // A frame cut by a pause in the stream is refused and a key frame asked for; that
                // may happen, rarely.
                assertTrue(arrivals.size - decoded <= arrivals.size / 50 + 1, "${arrivals.size - decoded} of ${arrivals.size} frames were refused")
                println(
                    "REAL EMULATOR VIDEO ${size.first}x${size.second}: first picture after $firstAfter ms; " +
                        "$still frames on the still screen, ${moving.size} in ${"%.1f".format(seconds)} s of movement " +
                        "(${"%.1f".format(moving.size / seconds)} a second on average); first frame $reaction ms after the touch began; " +
                        "decode ${"%.2f".format(decodeNanos / 1e6 / decoded.coerceAtLeast(1))} ms a frame; " +
                        "$keys key frames; ${arrivals.size - decoded} frames refused; ${bytes / 1024} KB in all"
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
