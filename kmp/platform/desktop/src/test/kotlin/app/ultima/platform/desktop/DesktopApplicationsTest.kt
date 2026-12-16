package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class DesktopApplicationsTest {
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
