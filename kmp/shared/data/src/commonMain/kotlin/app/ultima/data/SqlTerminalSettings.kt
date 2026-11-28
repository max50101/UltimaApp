package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TERMINAL_FONT_MIN
import app.ultima.domain.TerminalPreferences
import app.ultima.domain.TerminalSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Stored in the workspace's local database only; nothing here reaches the server. */
class SqlTerminalSettings(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    TerminalSettings {
    private val q = UltimaDatabase(driver).deviceSettingsQueries

    override suspend fun load(): TerminalPreferences =
        withContext(dispatcher) {
            val stored = q.all().executeAsList().associate { it.name to it.value_ }
            val defaults = TerminalPreferences()
            TerminalPreferences(
                shareNew = stored[SHARE_NEW] == "true",
                typeNew = stored[TYPE_NEW] == "true",
                fontSize =
                    stored[FONT_SIZE]?.toIntOrNull()?.coerceIn(TERMINAL_FONT_MIN, TERMINAL_FONT_MAX)
                        ?: defaults.fontSize,
            )
        }

    override suspend fun save(preferences: TerminalPreferences) =
        withContext(dispatcher) {
            q.transaction {
                q.put(SHARE_NEW, preferences.shareNew.toString())
                q.put(TYPE_NEW, preferences.typeNew.toString())
                q.put(FONT_SIZE, preferences.fontSize.toString())
            }
        }

    private companion object {
        const val SHARE_NEW = "terminal.share_new"
        const val TYPE_NEW = "terminal.type_new"
        const val FONT_SIZE = "terminal.font_size"
    }
}
