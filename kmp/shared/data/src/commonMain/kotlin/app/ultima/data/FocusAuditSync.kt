package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Immutable history only; received events never touch focus_policy or native enforcement. */
internal class FocusAuditSync(
    private val database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
) {
    private val queries = database.focusAuditQueries
    private val sync = database.syncQueries
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    fun accept(record: EntityRecord, account: LinkedAccount, ack: String? = null) {
        val event = json.decodeFromJsonElement<FocusAuditEvent>(record.payload)
        if (
            record.deleted ||
                record.kind != "focus_event" ||
                event.id != record.id ||
                event.ownerId != account.accountId ||
                event.sourceDeviceId != record.deviceId ||
                event.revision != 1L ||
                record.revision != 1L
        ) {
            throw SyncFailure("Server returned invalid focus activity ownership.")
        }
        if (ack != null) sync.acknowledge(ack)
        val matching =
            queries.pending(account.accountId).executeAsList().firstOrNull {
                it.operation_id == record.operationId && it.wire_request != null
            }
        if (matching != null) sync.acknowledge(matching.operation_id)
        queries.cache(event.id, account.accountId, event.happenedAt, json.encodeToString(event))
    }

    suspend fun synchronize(account: LinkedAccount, token: String) {
        db {
            queries.missing(account.accountId).executeAsList().forEach { local ->
                val event =
                    FocusAuditEvent(
                        local.id,
                        account.accountId,
                        account.deviceId,
                        account.deviceName,
                        local.happened_at,
                        local.action,
                    )
                database.outboxQueries.queueOperation(
                    Uuid.random().toString(),
                    account.accountId,
                    local.id,
                    "focus_event",
                    0,
                    json.encodeToString(event),
                )
            }
        }
        for (attempt in 0 until 100) {
            val operation =
                db {
                    val pending =
                        queries.pending(account.accountId).executeAsList().firstOrNull()
                            ?: return@db null
                    val wire =
                        pending.wire_request
                            ?: json.encodeToString(
                                SyncOperation(
                                    pending.operation_id,
                                    "focus_event",
                                    pending.task_id,
                                    0,
                                    json.parseToJsonElement(pending.payload),
                                )
                            )
                    sync.freeze(wire, pending.operation_id)
                    json.decodeFromString<SyncOperation>(wire)
                } ?: break
            val result =
                try {
                    transport
                        .push(
                            account.connection,
                            token,
                            PushRequest(operations = listOf(operation)),
                        )
                        .results
                        .singleOrNull()
                        ?: throw SyncFailure("Server omitted the focus activity result.")
                } catch (failure: TransportFailure) {
                    if (
                        failure.code !in
                            setOf(
                                "invalid_focus_event",
                                "focus_event_forbidden",
                                "focus_event_immutable",
                                "unsupported_entity",
                            )
                    )
                        throw failure
                    db { reject(account, operation.entityId) }
                    continue
                }
            if (result.operationId != operation.operationId)
                throw SyncFailure("Server returned the wrong focus activity acknowledgment.")
            db {
                val record = result.record
                if (result.accepted) {
                    if (record == null || record.id != operation.entityId)
                        throw SyncFailure("Server omitted the accepted focus activity.")
                    accept(record, account, operation.operationId)
                } else {
                    val existing = record?.let {
                        json.decodeFromJsonElement<FocusAuditEvent>(it.payload)
                    }
                    val requested = json.decodeFromJsonElement<FocusAuditEvent>(operation.payload)
                    if (
                        existing != null &&
                            record.kind == "focus_event" &&
                            record.id == operation.entityId &&
                            existing ==
                                requested.copy(
                                    ownerId = existing.ownerId,
                                    deviceName = existing.deviceName,
                                    revision = existing.revision,
                                )
                    ) {
                        accept(record, account)
                        // The entity already exists, but this rejected operation was not
                        // acknowledged.
                        queries.supersede(account.accountId, operation.entityId)
                    } else reject(account, operation.entityId)
                }
            }
        }
    }

    private fun reject(account: LinkedAccount, id: String) {
        queries.supersede(account.accountId, id)
        queries.reject(id)
        queries.setNotice(
            "A focus activity upload was rejected. Its local record and original request are retained; check the backend version, then use Retry activity uploads."
        )
    }
}
