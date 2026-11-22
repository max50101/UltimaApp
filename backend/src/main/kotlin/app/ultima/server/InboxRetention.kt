package app.ultima.server

import app.ultima.protocol.FileDeliveryState
import app.ultima.server.files.BlobStore
import app.ultima.server.persistence.ServerDatabase
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class RetentionBatch(val next: UUID?, val failures: Int)

/** No public endpoint: lifecycle-owned maintenance shares the normal account lock. */
internal class InboxRetention(
    private val database: ServerDatabase,
    private val blobs: BlobStore?,
    private val now: () -> Long = System::currentTimeMillis,
    private val batchSize: Int = 50,
) {
    init {
        require(batchSize in 1..100)
    }

    suspend fun sweep(after: UUID? = null): RetentionBatch {
        val timestamp = now()
        val accounts = database.readWrite {
            it.retention.dueAccounts(timestamp, after, batchSize, blobs != null)
        }
        var failures = 0
        for (account in accounts) {
            currentCoroutineContext().ensureActive()
            try {
                // Commit expiry/text removal independently of potentially failing storage IO.
                val pending = database.readWrite { session ->
                    if (!session.identities.lockAccount(account)) return@readWrite emptyList()
                    session.inbox.expire(account, timestamp)
                    if (blobs == null) return@readWrite emptyList()
                    session.files.expire(account, timestamp)
                    session.files.purgeable(account).map { it.file.id }
                }
                for (id in pending) {
                    currentCoroutineContext().ensureActive()
                    try {
                        database.readWrite { session ->
                            if (!session.identities.lockAccount(account)) return@readWrite
                            val record = session.files.find(account, id) ?: return@readWrite
                            if (
                                !record.purged &&
                                    record.file.state in
                                        setOf(
                                            FileDeliveryState.CANCELLED,
                                            FileDeliveryState.EXPIRED,
                                        )
                            ) {
                                requireNotNull(blobs).delete(record.blobKey)
                                session.files.markPurged(account, id)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failures++
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failures++
            }
        }
        // Advance even past failed accounts so a broken blob cannot starve other accounts.
        return RetentionBatch(accounts.lastOrNull().takeIf { accounts.size == batchSize }, failures)
    }
}
