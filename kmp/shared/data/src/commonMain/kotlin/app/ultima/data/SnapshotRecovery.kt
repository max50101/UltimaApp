package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Resumes bounded snapshot downloads, then installs atomically through SqlSyncRecovery. */
internal class SnapshotRecovery(
    private val database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
    private val reminderSync: SqlReminderSync,
    private val focusSync: FocusProfileSync,
    private val accept: (EntityRecord, LinkedAccount) -> Unit,
    private val changed: () -> Unit,
) {
    private val installer = SqlSyncRecovery(database)
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    suspend fun recover(account: LinkedAccount, credential: String) {
        for (page in 0 until 100) {
            val progress = db { database.recoveryQueries.state().executeAsOneOrNull() } ?: return
            if (progress.done != 0L) break
            val snapshot =
                transport.snapshot(
                    account.connection,
                    credential,
                    progress.watermark,
                    progress.after_key.takeIf { it.isNotBlank() },
                )
            if (
                progress.watermark != null && snapshot.cursor != progress.watermark ||
                    !snapshot.done &&
                        (snapshot.records.isEmpty() || snapshot.after == progress.after_key)
            )
                throw SyncFailure(
                    "Server returned an invalid recovery page. Local data is preserved."
                )
            db {
                snapshot.records.forEach { record ->
                    if (record.kind !in setOf("task", "timer", "reminder", "focus", "focus_event"))
                        throw SyncFailure(
                            "Upgrade this client before recovering a newer server snapshot."
                        )
                    database.recoveryQueries.stage(
                        "${record.kind}:${record.id}",
                        json.encodeToString(record),
                    )
                }
                database.recoveryQueries.progress(
                    snapshot.cursor,
                    snapshot.after.orEmpty(),
                    if (snapshot.done) 1 else 0,
                )
            }
            if (snapshot.done) break
        }
        db {
            if (database.recoveryQueries.state().executeAsOne().done == 0L)
                throw SyncFailure(
                    "Recovery progress is saved. Sync again to download the next batch."
                )
            installer.install(account, { accept(it, account) }, reminderSync, focusSync)
            changed()
        }
    }
}
