package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.FeatureVisibility
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Stored in the workspace's local database only; nothing here reaches the server. */
class SqlFeatureVisibility(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    FeatureVisibility {
    private val database = UltimaDatabase(driver)
    private val q = database.featuresQueries

    override suspend fun hidden(): Set<String> =
        withContext(dispatcher) { q.hidden().executeAsList().toSet() }

    override suspend fun setHidden(name: String, hidden: Boolean) =
        withContext(dispatcher) {
            if (hidden && name == "TERMINALS") {
                q.transaction {
                    q.hide(name)
                    database.deviceSettingsQueries.put(SqlTerminalSettings.BOOT_GRANT, "")
                    database.deviceSettingsQueries.put(SqlDeviceScreenSettings.STARTS, "false")
                    database.deviceSettingsQueries.put(SqlDeviceScreenSettings.APPS, "{}")
                }
            } else if (hidden) q.hide(name) else q.show(name)
            Unit
        }

    override suspend fun showAll() = withContext(dispatcher) { q.showAll() }.let {}
}
