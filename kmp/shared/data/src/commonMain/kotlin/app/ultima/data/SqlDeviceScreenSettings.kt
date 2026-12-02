package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.DeviceScreenPreferences
import app.ultima.domain.DeviceScreenSettings
import app.ultima.domain.SCREEN_PANE_SHARE_MAX
import app.ultima.domain.SCREEN_PANE_SHARE_MIN
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Stored in the workspace's local database only; nothing here reaches the server (ADR-039). */
class SqlDeviceScreenSettings(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    DeviceScreenSettings {
    private val q = UltimaDatabase(driver).deviceSettingsQueries

    override suspend fun load(): DeviceScreenPreferences =
        withContext(dispatcher) {
            val stored = q.all().executeAsList().associate { it.name to it.value_ }
            val defaults = DeviceScreenPreferences()
            val offer = stored[OFFER] == "true"
            DeviceScreenPreferences(
                offer = offer,
                // Control without the offer has no meaning and is never read as on.
                control = offer && stored[CONTROL] == "true",
                toolsPath = stored[TOOLS_PATH]?.ifBlank { null },
                paneStacked = stored[STACKED] == "true",
                paneShare =
                    stored[SHARE]?.toFloatOrNull()?.takeIf { it.isFinite() }
                        ?.coerceIn(SCREEN_PANE_SHARE_MIN, SCREEN_PANE_SHARE_MAX)
                        ?: defaults.paneShare,
            )
        }

    override suspend fun save(preferences: DeviceScreenPreferences) =
        withContext(dispatcher) {
            q.transaction {
                q.put(OFFER, preferences.offer.toString())
                q.put(CONTROL, (preferences.offer && preferences.control).toString())
                q.put(TOOLS_PATH, preferences.toolsPath.orEmpty())
                q.put(STACKED, preferences.paneStacked.toString())
                q.put(SHARE, preferences.paneShare.toString())
            }
        }

    private companion object {
        const val OFFER = "emulator.offer"
        const val CONTROL = "emulator.control"
        const val TOOLS_PATH = "emulator.tools_path"
        const val STACKED = "emulator.pane_stacked"
        const val SHARE = "emulator.pane_share"
    }
}
