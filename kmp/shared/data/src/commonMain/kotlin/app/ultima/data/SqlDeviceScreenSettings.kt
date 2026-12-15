package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.EmulatorWindowBounds
import app.ultima.domain.AppAccess
import app.ultima.domain.DesktopApp
import app.ultima.domain.DeviceScreenPreferences
import app.ultima.domain.DeviceScreenSettings
import app.ultima.domain.SCREEN_PANE_SHARE_MAX
import app.ultima.domain.SCREEN_PANE_SHARE_MIN
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Stored in the workspace's local database only; nothing here reaches the server (ADR-039). */
class SqlDeviceScreenSettings(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    DeviceScreenSettings {
    private val database = UltimaDatabase(driver)
    private val q = database.deviceSettingsQueries

    private inline fun <reified T> read(text: String?): T? =
        try {
            text?.let { Json.decodeFromString<T>(it) }
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun bounds(text: String?): Map<String, EmulatorWindowBounds> =
        read<Map<String, List<Int>>>(text).orEmpty().mapNotNull { (key, values) ->
            if (key.isBlank() || values.size != 5 || values[2] <= 0 || values[3] <= 0 || values[4] !in 0..1) null
            else key to EmulatorWindowBounds(values[0], values[1], values[2], values[3], values[4] == 1)
        }.toMap()

    override suspend fun load(): DeviceScreenPreferences =
        withContext(dispatcher) {
            val stored = q.all().executeAsList().associate { it.name to it.value_ }
            val defaults = DeviceScreenPreferences()
            val offer = stored[OFFER] == "true"
            val windows = read<List<String>>(stored[OPEN]).orEmpty().filter { it.isNotBlank() }.distinct()
            val hidden = "TERMINALS" in database.featuresQueries.hidden().executeAsList()
            if (hidden && windows.isNotEmpty()) q.put(OPEN, "[]")
            val access = read<Map<String, String>>(stored[APPS]).orEmpty()
            DeviceScreenPreferences(
                windows = if (hidden) emptyList() else windows,
                windowBounds = bounds(stored[BOUNDS]),
                offer = offer,
                allowStarts = !hidden && offer && stored[STARTS] == "true",
                appAccess = if (hidden) emptyMap() else DesktopApp.entries.mapNotNull { app ->
                    AppAccess.entries.firstOrNull { it != AppAccess.OFF && it.name == access[app.name] }?.let { app to it }
                }.toMap(),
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
                val hidden = "TERMINALS" in database.featuresQueries.hidden().executeAsList()
                q.put(STARTS, (!hidden && preferences.offer && preferences.allowStarts).toString())
                val access = if (hidden) emptyMap() else preferences.appAccess.filterValues { it != AppAccess.OFF }
                q.put(APPS, Json.encodeToString(access.entries.associate { it.key.name to it.value.name }))
                val open = preferences.windows.takeUnless { hidden }
                q.put(OPEN, Json.encodeToString(open.orEmpty()))
                q.put(BOUNDS, Json.encodeToString(preferences.windowBounds.mapValues { (_, b) ->
                    listOf(b.x, b.y, b.width, b.height, if (b.onTop) 1 else 0)
                }))
            }
        }

    internal companion object {
        const val STARTS = "emulator.starts"
        const val APPS = "terminal.app_access"
        const val OPEN = "emulator.window.open"
        const val BOUNDS = "emulator.window.bounds"
        const val OFFER = "emulator.offer"
        const val CONTROL = "emulator.control"
        const val TOOLS_PATH = "emulator.tools_path"
        const val STACKED = "emulator.pane_stacked"
        const val SHARE = "emulator.pane_share"
    }
}
