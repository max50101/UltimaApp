package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.Workspace
import app.ultima.domain.WorkspaceRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class SqlWorkspaceRepository(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    WorkspaceRepository {
    private val database = UltimaDatabase(driver)

    override suspend fun load(): Workspace =
        withContext(dispatcher) {
            Workspace(database.workspaceQueries.selectWorkspace().executeAsOne())
        }
}
