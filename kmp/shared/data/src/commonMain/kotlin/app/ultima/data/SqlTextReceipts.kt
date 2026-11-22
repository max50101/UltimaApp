package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.LinkedAccount
import app.ultima.protocol.*
import kotlinx.coroutines.*

/** Persistent receive acknowledgments are distinct from server acceptance and reading. */
internal class SqlTextReceipts(
    private val database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
    private val now: () -> Long,
) {
    private val q = database.textReceiptsQueries

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    suspend fun synchronize(account: LinkedAccount, token: String) {
        val timestamp = now()
        val pending = db { q.pending(account.accountId, timestamp).executeAsList() }
        val watched = db {
            q.watched(account.accountId, timestamp, account.accountId).executeAsList()
        }
        for ((ids, incoming) in listOf(pending to true, watched to false)) {
            if (ids.isEmpty()) continue
            db { ids.forEach { q.waitForRetry(timestamp + 60000, null, account.accountId, it) } }
            try {
                val request = TextReceiptQuery(ids)
                val response =
                    (if (incoming) transport.reportTextReceived(account.connection, token, request)
                        else transport.textReceipts(account.connection, token, request))
                        .receipts
                require(
                    response.size == ids.size &&
                        response.map { it.id }.toSet() == ids.toSet() &&
                        response.all { (it.receivedAt ?: 1) > 0 }
                )
                db {
                    response.forEach { receipt ->
                        if (receipt.receivedAt != null)
                            q.confirmed(receipt.receivedAt, account.accountId, receipt.id)
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (failure: Exception) {
                if (failure is TransportFailure && failure.status == 401) throw failure
                db {
                    ids.forEach {
                        q.waitForRetry(
                            timestamp + 60000,
                            "Receipt synchronization is pending; text is retained.",
                            account.accountId,
                            it,
                        )
                    }
                }
            }
        }
    }
}
