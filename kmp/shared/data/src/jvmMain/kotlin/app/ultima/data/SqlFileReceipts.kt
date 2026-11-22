package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.protocol.*
import kotlinx.coroutines.*

/** Receipt retries never mutate transfer phases or touch saved user files. */
internal class SqlFileReceipts(
    driver: SqlDriver,
    private val dispatcher: CoroutineDispatcher,
    private val sync: SqlServerSync,
    private val transport: SyncTransport,
    private val now: () -> Long,
) {
    private val database = UltimaDatabase(driver)
    private val q = database.fileReceiptsQueries

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) {
            database.transactionWithResult { block() }
        }

    private fun notice(failure: Exception) =
        if (failure is TransportFailure && failure.status in setOf(404, 501))
            "Update the backend for save receipts. Saved files are unaffected."
        else "Save receipt is waiting for synchronization; saved files are unaffected."

    suspend fun step(owner: String): Boolean {
        val timestamp = now()
        val pending = db { q.pending(owner, timestamp).executeAsOneOrNull() }
        if (pending != null) {
            try {
                val receipt =
                    sync.withFileConnection(owner) { account, token ->
                        if (pending.shared_grant != null)
                            transport.reportSharedFileSaved(
                                account.connection,
                                token,
                                pending.file_id,
                                FileSavedReceipt(pending.sha256),
                            )
                        else
                            transport.reportFileSaved(
                                account.connection,
                                token,
                                pending.file_id,
                                FileSavedReceipt(pending.sha256),
                            )
                    }
                require(receipt.id == pending.file_id && (receipt.savedAt ?: 0) > 0)
                db { q.confirmed(receipt.savedAt, owner, pending.file_id) }
                return true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                db { q.waitForRetry(timestamp + 30000, notice(failure), owner, pending.file_id) }
            }
        }
        val ids = db { q.watched(owner, timestamp, owner).executeAsList() }
        if (ids.isEmpty()) return false
        db { ids.forEach { q.waitForRetry(timestamp + 60000, null, owner, it) } }
        try {
            val response =
                sync
                    .withFileConnection(owner) { account, token ->
                        transport.fileReceipts(account.connection, token, FileReceiptQuery(ids))
                    }
                    .receipts
            require(response.size == ids.size && response.map { it.id }.toSet() == ids.toSet())
            require(response.all { (it.savedAt ?: 1) > 0 })
            db {
                response.forEach { receipt ->
                    if (receipt.savedAt != null) q.confirmed(receipt.savedAt, owner, receipt.id)
                }
            }
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            db { ids.forEach { q.waitForRetry(timestamp + 60000, notice(failure), owner, it) } }
        }
        return false
    }
}
