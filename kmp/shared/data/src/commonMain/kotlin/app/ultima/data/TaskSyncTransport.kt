package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Freezes exact task envelopes and reconciles results without holding a transaction over IO. */
internal class TaskSyncTransport(
    private val database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
    private val tasks: SqlTaskSync,
) {
    private val q = database.syncQueries
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    suspend fun synchronize(account: LinkedAccount, credential: String) {
        for (attempt in 0 until 100) {
            val next =
                db {
                    val operation =
                        q.nextPending(account.accountId).executeAsOneOrNull() ?: return@db null
                    val wire =
                        operation.wire_request
                            ?: json.encodeToString(
                                SyncOperation(
                                    operation.operation_id,
                                    "task",
                                    operation.task_id,
                                    q.base("task", operation.task_id).executeAsOneOrNull()?.revision
                                        ?: 0,
                                    json.encodeToJsonElement(
                                        json
                                            .decodeFromString<TaskOperation>(operation.payload)
                                            .copy(ownerId = account.accountId)
                                    ),
                                )
                            )
                    q.freeze(wire, operation.operation_id)
                    json.decodeFromString<SyncOperation>(wire)
                } ?: break
            val result =
                transport
                    .push(account.connection, credential, PushRequest(operations = listOf(next)))
                    .results
                    .singleOrNull() ?: throw SyncFailure("Server omitted the operation result.")
            if (result.operationId != next.operationId)
                throw SyncFailure("Server returned an unexpected operation result.")
            db {
                if (result.accepted) {
                    val record =
                        result.record ?: throw SyncFailure("Server omitted the accepted task.")
                    if (record.id != next.entityId || record.kind != "task")
                        throw SyncFailure("Server returned the wrong task.")
                    tasks.accept(record, account, next.operationId)
                } else {
                    // An absent anchor may conflict with a task that has not been created on the
                    // server.
                    val record =
                        result.record
                            ?: EntityRecord(
                                "task",
                                next.entityId,
                                0,
                                next.payload,
                                false,
                                account.deviceId,
                                next.operationId,
                                0,
                            )
                    q.setConflict(
                        next.entityId,
                        json.encodeToString(record),
                        result.code ?: "revision_conflict",
                    )
                }
            }
        }
    }
}
