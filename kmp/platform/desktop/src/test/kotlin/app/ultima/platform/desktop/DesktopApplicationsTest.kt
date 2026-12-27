package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class DesktopApplicationsTest {
    @Test
    fun requestedQualityStillRespondsToCongestionAndPerformanceStaysCapped() {
        val commands = mutableListOf<String>()
        val quality = WindowVideoQuality(commands::add)
        quality.start(0, ScreenQuality.PERFORMANCE)
        quality.frame(90_000)
        quality.feedback(91_000, true)
        assertEquals(listOf("quality low", "keyframe"), commands)
        quality.start(100_000, ScreenQuality.QUALITY)
        quality.feedback(101_000, true)
        quality.frame(131_000)
        assertEquals(listOf("quality high", "quality normal", "quality high"), commands.takeLast(3))
    }

    @Test
    fun qualityRespondsToSustainedLossAndRestoresOneStepAtATime() {
        val commands = mutableListOf<String>()
        val quality = WindowVideoQuality(commands::add)
        quality.start(0)
        quality.frame(11_999)
        assertTrue(commands.isEmpty())
        quality.frame(12_000)
        quality.feedback(13_000, false)
        quality.feedback(13_050, false)
        quality.feedback(14_000, false)
        quality.feedback(15_000, true)
        quality.frame(44_999)
        assertEquals(listOf("quality high", "keyframe", "quality normal", "quality low"), commands)
        quality.frame(45_000)
        quality.frame(45_001)
        quality.frame(75_000)
        assertEquals(listOf("quality normal", "quality high"), commands.takeLast(2))
        quality.start(80_000)
        quality.feedback(80_100, true)
        assertEquals("quality low", commands.last())
    }

    @Test
    fun selectedProfileReachesTheWindowAndDetachingStopsCapture() = runBlocking {
        withTimeout(8000) {
            val windows = DesktopApplications {
                ProcessBuilder("/bin/sh", "-c", """
                    echo 'Chrome|800|600|0'
                    read -r watch && [ "${'$'}watch" = watch ] || exit 1
                    read -r mode && [ "${'$'}mode" = "quality low" ] || exit 1
                    printf '\000\000\000\001\001A'
                    read -r finish && [ "${'$'}finish" = idle ] || exit 1
                """.trimIndent()).start()
            }
            val job = async { windows.open(DesktopApp.CHROME, false) }
            try {
                val io = windows.active.filterNotNull().first().io
                val unit = io.videoAt(ScreenQuality.PERFORMANCE).first()
                assertEquals("A", unit.bytes.decodeToString())
                job.await()
                assertNull(windows.active.value)
            } finally {
                windows.stop()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun viewOnlyWindowRecoversWithoutAcceptingInput() = runBlocking {
        withTimeout(8000) {
            val windows = DesktopApplications {
                ProcessBuilder("/bin/sh", "-c", """
                    echo 'Chrome|800|600|0'
                    while read -r line; do
                        case "${'$'}line" in
                            watch) printf '\000\000\000\001\001A' ;;
                            keyframe) printf '\000\000\000\001\001B' ;;
                            key*) exit 1 ;;
                        esac
                    done
                """.trimIndent()).start()
            }
            val job = launch { windows.open(DesktopApp.CHROME, false) }
            try {
                val io = windows.active.filterNotNull().first().io
                val packets = io.video.onEach {
                    if (it.sequence == 1L) {
                        io.input(ScreenInput.Text("A"))
                        io.requestKeyFrame()
                    }
                }.take(2).toList()
                assertEquals(listOf("A", "B"), packets.map { it.bytes.decodeToString() })
                assertTrue(packets.all { it.keyFrame })
            } finally {
                windows.stop()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun unicodeTextCannotBecomeHelperCommandsOrSpecialKeys() {
        val text = "Привет, Ёж! ё🙂－"
        val expected = text.codePoints().toArray().map { if (it < 128) it else it + 0x01000000 }
        assertEquals(expected, windowTextKeys(text).lines().map { it.removePrefix("key ").toInt() })
        assertEquals("key 65\nkey 66", windowTextKeys("A\n\r\u0000\u001b\u007f\u0085\u2028\uD800B"))
        assertEquals("", windowTextKeys("\n\r"))
    }

    @Test
    fun macHelperIsPackagedAndCompilesOnMac() = runBlocking {
        assertNotNull(DesktopApplications::class.java.getResource("application_window.m"))
        if (System.getProperty("os.name").startsWith("Mac") && DesktopApplications.available() != null)
            assertTrue(Files.isExecutable(macWindowHelper()))
    }

    @Test
    fun helperCannotUpgradeViewPermission() = runBlocking {
        val windows = DesktopApplications {
            ProcessBuilder("/bin/sh", "-c", "echo 'Chrome|800|600|1'").start()
        }
        assertFailsWith<IllegalArgumentException> { windows.open(DesktopApp.CHROME, false) }
        assertNull(windows.active.value)
    }

    @Test
    fun watcherReceivesVideoAndControlGoesBackToTheSameHelper() = runBlocking {
        withTimeout(8000) {
            val windows = DesktopApplications { args ->
                assertEquals(listOf("telegram", "control"), args)
                ProcessBuilder("/bin/sh", "-c", """
                    echo 'Telegram|800|600|1'
                    while read -r line; do
                        case "${'$'}line" in
                            watch) printf '\000\000\000\001\001A' ;;
                            "key 65") printf '\000\000\000\001\000B' ;;
                        esac
                    done
                """.trimIndent()).start()
            }
            val job = launch { windows.open(DesktopApp.TELEGRAM, true) }
            try {
                val offer = windows.active.filterNotNull().first()
                assertTrue(offer.control)
                assertEquals("Telegram", offer.screen.title)
                val packets = offer.io.video.onEach {
                    if (it.keyFrame) offer.io.input(ScreenInput.Text("A"))
                }.take(2).toList()
                assertEquals(listOf(true, false), packets.map { it.keyFrame })
                assertEquals(listOf("A", "B"), packets.map { it.bytes.decodeToString() })
            } finally {
                windows.stop()
                job.cancelAndJoin()
            }
            assertNull(windows.active.value)
        }
    }
}
