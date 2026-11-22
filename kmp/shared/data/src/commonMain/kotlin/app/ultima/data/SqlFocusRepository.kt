package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Device-local policy; task completion still follows ordinary account task synchronization. */
class SqlFocusRepository(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    FocusRepository {
    private val database = UltimaDatabase(driver)
    private val queries = database.focusQueries

    internal fun loadStored(): FocusPolicy? =
        queries.policy().executeAsOneOrNull()?.let {
            FocusPolicy(
                it.revision,
                it.enabled != 0L,
                FocusMatch.valueOf(it.match_mode),
                it.tasks_enabled != 0L,
                it.time_enabled != 0L,
                Json.decodeFromString<List<String>>(it.task_ids).toSet(),
                Json.decodeFromString<List<String>>(it.app_ids).toSet(),
                it.release_time,
                it.zone_id,
                it.override_day,
            )
        }

    override suspend fun load(): FocusPolicy? = withContext(dispatcher) { loadStored() }

    override suspend fun save(
        policy: FocusPolicy,
        expectedRevision: Long,
        action: String,
        now: Long,
    ): FocusPolicy =
        withContext(dispatcher) {
            database.transactionWithResult {
                saveStored(policy, expectedRevision, action, now)
            }
        }

    override suspend fun record(action: String, now: Long) {
        withContext(dispatcher) { queries.recordEvent(Uuid.random().toString(), now, action) }
    }

    internal fun saveStored(
        policy: FocusPolicy,
        expectedRevision: Long,
        action: String,
        now: Long,
    ): FocusPolicy {
        val previous = loadStored()
        if ((previous?.revision ?: 0) != expectedRevision)
            throw FocusFailure("Focus settings changed. Reload before saving.")
        val next = policy.validated().copy(revision = expectedRevision + 1)
        queries.savePolicy(
            next.revision,
            if (next.enabled) 1 else 0,
            next.match.name,
            if (next.tasksEnabled) 1 else 0,
            if (next.timeEnabled) 1 else 0,
            Json.encodeToString(next.taskIds.sorted()),
            Json.encodeToString(next.appIds.sorted()),
            next.releaseTime,
            next.zoneId,
            next.overrideDay,
        )
        queries.recordEvent(Uuid.random().toString(), now, action)
        return next
    }
}
