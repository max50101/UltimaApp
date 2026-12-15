package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.AppAccess
import app.ultima.domain.DesktopApp
import app.ultima.domain.DeviceScreenPreferences
import app.ultima.domain.EmulatorWindowBounds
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
                allowStarts = true,
                appAccess = mapOf(DesktopApp.TELEGRAM to AppAccess.CONTROL, DesktopApp.CHROME to AppAccess.VIEW),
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
            assertFalse(settings.load().allowStarts)
            settings.save(chosen)
            val visibility = SqlFeatureVisibility(driver, Dispatchers.Unconfined)
            visibility.setHidden("TERMINALS", true)
            visibility.showAll()
            assertFalse(settings.load().allowStarts)
            assertTrue(settings.load().appAccess.isEmpty())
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

    @Test
    fun windowOrderAndGeometryAreLocalAndHidingTerminalsClearsOnlyOpenWindows() = runBlocking {
        val path = Files.createTempDirectory("ultima-windows-").resolve("ultima.db")
        val keys = listOf("remote:mac:emulator-5554", "emulator-5554")
        val saved = DeviceScreenPreferences(
            windows = keys,
            windowBounds = mapOf(
                keys[0] to EmulatorWindowBounds(-1620, 40, 510, 900, true),
                keys[1] to EmulatorWindowBounds(60, 110, 340, 620, false),
            ),
        )
        openDesktopDatabase(path).use { SqlDeviceScreenSettings(it, Dispatchers.Unconfined).save(saved) }
        openDesktopDatabase(path).use { driver ->
            val store = SqlDeviceScreenSettings(driver, Dispatchers.Unconfined)
            assertEquals(saved, store.load())
            val visibility = SqlFeatureVisibility(driver, Dispatchers.Unconfined)
            visibility.setHidden("TERMINALS", true)
            assertEquals(saved.copy(windows = emptyList()), store.load())
            visibility.showAll()
            assertTrue(store.load().windows.isEmpty())
            val db = UltimaDatabase(driver)
            db.deviceSettingsQueries.put("emulator.window.open", "broken")
            db.deviceSettingsQueries.put("emulator.window.bounds", """{"bad":[1,2,-1,4,0],"small":[1]}""")
            assertEquals(DeviceScreenPreferences(), store.load())
            assertEquals(0L, db.outboxQueries.changedRows().executeAsOne())
        }
    }
}
