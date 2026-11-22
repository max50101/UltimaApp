package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.FeatureVisibility
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Stored in the workspace's local database only; nothing here reaches the server. */
class SqlFeatureVisibility(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    FeatureVisibility {
    private val q = UltimaDatabase(driver).featuresQueries

    override suspend fun hidden(): Set<String> =
        withContext(dispatcher) { q.hidden().executeAsList().toSet() }

    override suspend fun setHidden(name: String, hidden: Boolean) =
        withContext(dispatcher) {
            if (hidden) q.hide(name) else q.show(name)
            Unit
        }

    override suspend fun showAll() = withContext(dispatcher) { q.showAll() }.let {}
}
