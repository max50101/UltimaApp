package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.TERMINAL_FONT_DEFAULT
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TerminalPreferences
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class TerminalSettingsTest {
    @Test
    fun choicesDefaultToPrivateSurviveReopeningAndNeverEnterTheOutbox() = runBlocking {
        val path = Files.createTempDirectory("ultima-terminal-settings-").resolve("ultima.db")
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            assertEquals(TerminalPreferences(shareNew = false, fontSize = TERMINAL_FONT_DEFAULT), settings.load())
            settings.save(TerminalPreferences(shareNew = true, fontSize = 18))
            settings.save(TerminalPreferences(shareNew = true, fontSize = 19, typeNew = true))
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
        }
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            assertEquals(TerminalPreferences(shareNew = true, fontSize = 19, typeNew = true), settings.load())
            // A stored value outside the limits is brought back inside them.
            UltimaDatabase(driver).deviceSettingsQueries.put("terminal.font_size", "500")
            assertEquals(TERMINAL_FONT_MAX, settings.load().fontSize)
            UltimaDatabase(driver).deviceSettingsQueries.put("terminal.font_size", "big")
            assertEquals(TERMINAL_FONT_DEFAULT, settings.load().fontSize)
        }
    }
}
