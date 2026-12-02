package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.DeviceScreenPreferences
import app.ultima.domain.SCREEN_PANE_SHARE_MAX
import app.ultima.domain.SCREEN_PANE_SHARE_MIN
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class DeviceScreenSettingsTest {
    @Test
    fun everythingIsOffByDefaultSurvivesReopeningAndNeverEntersTheOutbox() = runBlocking {
        val path = Files.createTempDirectory("ultima-screen-settings-").resolve("ultima.db")
        val chosen =
            DeviceScreenPreferences(
                offer = true,
                control = true,
                toolsPath = "/opt/android sdk",
                paneStacked = true,
                paneShare = 0.4f,
            )
        openDesktopDatabase(path).use { driver ->
            val settings = SqlDeviceScreenSettings(driver, Dispatchers.Unconfined)
            assertEquals(DeviceScreenPreferences(), settings.load())
            settings.save(chosen)
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
        }
        openDesktopDatabase(path).use { driver ->
            val settings = SqlDeviceScreenSettings(driver, Dispatchers.Unconfined)
            assertEquals(chosen, settings.load())
            val stored = UltimaDatabase(driver).deviceSettingsQueries

            // Control never reads as on without the offer, however it was stored.
            settings.save(chosen.copy(offer = false, control = true))
            assertFalse(settings.load().control)
            stored.put("emulator.offer", "false")
            stored.put("emulator.control", "true")
            assertEquals(false to false, settings.load().let { it.offer to it.control })

            // A stored border outside the limits or unreadable is brought back.
            stored.put("emulator.pane_share", "7")
            assertEquals(SCREEN_PANE_SHARE_MAX, settings.load().paneShare)
            stored.put("emulator.pane_share", "-3")
            assertEquals(SCREEN_PANE_SHARE_MIN, settings.load().paneShare)
            for (bad in listOf("wide", "NaN", "Infinity")) {
                stored.put("emulator.pane_share", bad)
                assertEquals(DeviceScreenPreferences().paneShare, settings.load().paneShare, bad)
            }
            // No folder set reads as "find them".
            settings.save(chosen.copy(toolsPath = null))
            assertNull(settings.load().toolsPath)
            stored.put("emulator.tools_path", "   ")
            assertNull(settings.load().toolsPath)
        }
    }
}
