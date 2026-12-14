package app.ultima.platform.desktop

import app.ultima.domain.ScreenVideoUnit
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The emulator's video from the recording to a picture (ADR-039). The recording is a real one of
 * a test emulator, 720 by 1600, cut after 18 frames; the decoder is the real FFmpeg.
 */
class EmulatorVideoTest {
    private val recording: ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/emulator-720x1600.h264")).use { it.readBytes() }

    private fun frames(chunk: Int): List<H264Unit> {
        val units = H264Units()
        val out = ArrayList<H264Unit>()
        var at = 0
        while (at < recording.size) {
            val count = minOf(chunk, recording.size - at)
            units.add(recording.copyOfRange(at, at + count), count)
            out += units.takeComplete()
            at += count
        }
        return out + units.takeAll()
    }

    @Test fun theStreamIsCutIntoTheSameFramesHoweverItArrives() {
        val whole = frames(recording.size)
        assertEquals(18, whole.size)
        // The first frame carries the stream's parameters and can be decoded by itself.
        assertTrue(whole.first().keyFrame)
        assertTrue(whole.drop(1).none { it.keyFrame })
        // Nothing is lost or repeated: the frames joined are the recording.
        assertContentEquals(recording, whole.fold(ByteArray(0)) { all, unit -> all + unit.bytes })
        for (chunk in listOf(1, 7, 1000, 4096, 65536)) {
            val pieces = frames(chunk)
            assertEquals(whole.size, pieces.size, "chunk $chunk")
            for (index in whole.indices) assertContentEquals(whole[index].bytes, pieces[index].bytes, "chunk $chunk frame $index")
        }
    }

    @Test fun theLastFrameIsHeldBackUntilTakenAndParametersWaitForTheirPicture() {
        val whole = frames(recording.size)
        val units = H264Units()
        val first = whole[0].bytes
        // Only the parameters so far: not a frame, also when everything is taken.
        val picture = (4 until first.size).first { first[it - 4].toInt() == 0 && first[it - 3].toInt() == 0 &&
            first[it - 2].toInt() == 0 && first[it - 1].toInt() == 1 && (first[it].toInt() and 0x1f) == 5 } - 4
        units.add(first, picture)
        assertTrue(units.takeAll().isEmpty())
        units.add(first.copyOfRange(picture, first.size), first.size - picture)
        // The frame may not be over yet, so it is held back until asked for.
        assertTrue(units.takeComplete().isEmpty())
        val taken = units.takeAll()
        assertContentEquals(first, taken.single().bytes)
        assertTrue(taken.single().keyFrame)
        // Bytes that are no stream at all give nothing and do not pile up.
        units.add(ByteArray(1000) { 7 }, 1000)
        assertTrue(units.takeAll().isEmpty())
        units.add(whole[1].bytes, whole[1].bytes.size)
        assertContentEquals(whole[1].bytes, units.takeAll().single().bytes)
    }

    @Test fun everyFrameDecodesToAPictureOfTheRecordedSize() {
        val decoder = assertNotNull(H264Decoder.open(), "FFmpeg did not load on this machine")
        decoder.use {
            val pictures = frames(4096).map { unit -> assertNotNull(decoder.decode(unit.bytes)) }
            assertEquals(18, pictures.size)
            assertTrue(pictures.all { it.width == 720 && it.height == 1600 && it.bgra.size == 720 * 1600 * 4 })
            // A real picture: more than one colour, and the frames differ as the screen moved.
            assertTrue(pictures.first().bgra.toSet().size > 16)
            assertFalse(pictures.first().bgra.contentEquals(pictures.last().bgra))
        }
    }

    @Test fun whatIsNotAFrameAnswersNothingAndTheDecoderGoesOnFromAKeyFrame() {
        val decoder = assertNotNull(H264Decoder.open())
        val units = frames(4096)
        decoder.use {
            assertNull(decoder.decode(ByteArray(0)))
            assertNull(decoder.decode(ByteArray(500) { it.toByte() }))
            // A later frame without its key frame is of no use.
            assertNull(decoder.decode(units[5].bytes))
            // From a key frame on it decodes again.
            assertNotNull(decoder.decode(units[0].bytes))
            assertNotNull(decoder.decode(units[1].bytes))
            // A frame cut short is refused, not painted over, so the caller asks for a key frame.
            assertNull(decoder.decode(units[2].bytes.copyOf(units[2].bytes.size / 2)))
            assertNotNull(decoder.decode(units[0].bytes))
            // A key frame cut short is refused as well.
            assertNull(decoder.decode(units[0].bytes.copyOf(units[0].bytes.size / 2)))
            assertNotNull(decoder.decode(units[0].bytes))
        }
        decoder.close()
        assertFailsWith<IllegalStateException> { decoder.decode(units[0].bytes) }
    }

    @Test fun theRecordedSizeKeepsTheShapeWithEvenSides() {
        assertEquals(720 to 1600, videoSize(1080, 2400))
        assertEquals(1080 to 2400, videoSize(1080, 2400, hd = true))
        assertEquals(2400 to 1080, videoSize(2400, 1080, hd = true))
        assertEquals(480 to 800, videoSize(480, 800, hd = true))
        assertTrue(videoSize(1080, 8000, hd = true).second <= 4096)
        assertEquals(1600 to 720, videoSize(2400, 1080))
        assertEquals(720 to 1280, videoSize(720, 1280))
        assertEquals(480 to 800, videoSize(480, 800))
        assertEquals(720 to 1558, videoSize(1344, 2910).let { it.first to it.second })
        assertTrue(videoSize(1, 1).let { it.first >= 2 && it.second >= 2 })
    }

    private val directory: Path = Files.createTempDirectory("ultima-adb-video")
    private val background = CoroutineScope(Dispatchers.Default)

    @AfterTest fun remove() {
        background.coroutineContext[Job]?.cancel()
        directory.toFile().deleteRecursively()
    }

    /** A stand-in adb whose recording sends the test recording and then stays quiet, as a still screen does. */
    private fun host(): AdbScreenHost {
        directory.resolve("recording.h264").toFile().writeBytes(recording)
        directory.resolve("devices").writeText("List of devices attached\nemulator-5554\tdevice\n")
        val adb = directory.resolve("adb")
        adb.writeText(
            """
            #!/bin/sh
            dir=${'$'}(dirname "${'$'}0")
            printf '%s\n' "${'$'}*" >> "${'$'}dir/calls"
            case "${'$'}*" in
              devices) cat "${'$'}dir/devices" ;;
              "-s "*" shell wm size") echo "Physical size: 1080x2400" ;;
              "-s "*" emu avd name") echo "Pixel_Test"; echo "OK" ;;
              "-s "*" exec-out screenrecord "*) cat "${'$'}dir/recording.h264"; exec sleep 60 ;;
              *) exit 1 ;;
            esac
            """
                .trimIndent()
        )
        Files.setPosixFilePermissions(adb, PosixFilePermissions.fromString("rwx------"))
        return AdbScreenHost(adb)
    }

    private fun recordings() =
        directory.resolve("calls").takeIf { it.exists() }?.readText()?.lines().orEmpty().filter { "screenrecord" in it }

    @Test fun aLargeViewerUpgradesTheSingleRecordingAndCongestionFallsBack() = runBlocking<Unit> {
        host().use { host ->
            background.launch { host.screens.collect {} }
            withTimeout(20_000) { host.screens.first { it.isNotEmpty() } }
            val io = assertNotNull(host.io("emulator-5554"))
            val keys = java.util.concurrent.atomic.AtomicInteger()
            val normal = background.launch { io.video.collect { if (it.keyFrame) keys.incrementAndGet() } }
            withTimeout(10_000) { while (keys.get() < 1) delay(20) }
            val large = background.launch { io.videoAt(true).collect {} }
            withTimeout(10_000) { while (keys.get() < 2) delay(20) }
            assertContains(recordings().last(), "--size 1080x2400")
            io.videoCongested()
            withTimeout(10_000) { while (keys.get() < 3) delay(20) }
            assertContains(recordings().last(), "--size 720x1600")
            large.cancel()
            normal.cancel()
        }
    }

    @Test fun aRecordingRunsOnlyWhileWatchedAndEveryWatcherStartsWithAKeyFrame() = runBlocking<Unit> {
        host().use { host ->
            background.launch { host.screens.collect {} }
            withTimeout(20_000) { host.screens.first { it.isNotEmpty() } }
            val io = assertNotNull(host.io("emulator-5554"))
            assertTrue(recordings().isEmpty())

            val first = ArrayList<ScreenVideoUnit>()
            val watching = background.launch { io.video.collect { synchronized(first) { first += it } } }
            // All 18 frames arrive although the recording goes quiet after the last one.
            withTimeout(20_000) { while (synchronized(first) { first.size } < 18) delay(20) }
            assertTrue(first[0].keyFrame)
            assertEquals((1L..18L).toList(), first.take(18).map { it.sequence })
            assertEquals(
                "-s emulator-5554 exec-out screenrecord --output-format=h264 --size 720x1600 --bit-rate 4000000 --time-limit 0 -",
                recordings().single(),
            )

            // A second watcher makes the recording start again, so both get a key frame.
            val late = withTimeout(20_000) { io.video.take(3).toList() }
            assertTrue(late.first().keyFrame)
            assertTrue(late.first().sequence > 18)
            assertEquals(2, recordings().size)
            withTimeout(20_000) { while (synchronized(first) { first.count { it.keyFrame } } < 2) delay(20) }

            // A watcher that could not use a frame asks for a key frame and gets one.
            io.requestKeyFrame()
            withTimeout(20_000) { while (synchronized(first) { first.count { it.keyFrame } } < 3) delay(20) }

            // Nobody watches: the recording ends and none is started.
            watching.cancel()
            delay(2_500)
            val ended = recordings().size
            delay(2_500)
            assertEquals(ended, recordings().size)
            assertEquals(0, ProcessHandle.current().descendants().filter { it.info().commandLine().orElse("").contains("sleep 60") }.count())
        }
    }

    @Test fun theFramesOfTheHostDecodeToPictures() = runBlocking<Unit> {
        val decoder = assertNotNull(H264Decoder.open())
        host().use { host ->
            background.launch { host.screens.collect {} }
            withTimeout(20_000) { host.screens.first { it.isNotEmpty() } }
            val units = withTimeout(20_000) { assertNotNull(host.io("emulator-5554")).video.take(18).toList() }
            decoder.use { assertTrue(units.all { unit -> decoder.decode(unit.bytes)?.width == 720 }) }
        }
    }
}
