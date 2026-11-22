package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class FeatureVisibilityTest {
    @Test
    fun hiddenFeaturesSurviveReopeningAndNeverEnterTheOutbox() = runBlocking {
        val path = Files.createTempDirectory("ultima-features-").resolve("ultima.db")
        openDesktopDatabase(path).use { driver ->
            val features = SqlFeatureVisibility(driver, Dispatchers.Unconfined)
            assertTrue(features.hidden().isEmpty())
            features.setHidden("FOCUS", true)
            features.setHidden("FOCUS", true)
            features.setHidden("TIME", true)
            features.setHidden("TIME", false)
            assertEquals(setOf("FOCUS"), features.hidden())
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
        }
        openDesktopDatabase(path).use { driver ->
            val features = SqlFeatureVisibility(driver, Dispatchers.Unconfined)
            assertEquals(setOf("FOCUS"), features.hidden())
            features.setHidden("INBOX", true)
            features.showAll()
            assertTrue(features.hidden().isEmpty())
        }
    }
}
