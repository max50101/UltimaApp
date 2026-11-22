package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/**
 * Shared settings have no effect on native policy until an explicit local import and activation.
 */
internal class FocusProfileSync(
    private val database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
) {
    private val queries = database.focusSharingQueries
    private val sync = database.syncQueries
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    fun accept(record: EntityRecord, account: LinkedAccount, ack: String? = null) {
        val profile = json.decodeFromJsonElement<FocusProfile>(record.payload)
        if (
            record.deleted ||
                profile.id != record.id ||
                profile.ownerId != account.accountId ||
                profile.sourceDeviceId != record.deviceId ||
                profile.id != record.deviceId ||
                profile.revision != record.revision
        ) {
            throw SyncFailure("Server returned invalid focus profile ownership.")
        }
        profile.localPolicy()
        if (profile.taskIds.size > 500)
            throw SyncFailure("Server returned an oversized focus task set.")
        if (ack != null) sync.acknowledge(ack)
        val matching =
            queries.pending(account.accountId).executeAsList().firstOrNull {
                it.operation_id == record.operationId && it.wire_request != null
            }
        if (matching != null) sync.acknowledge(matching.operation_id)
        if (record.revision <= (sync.base("focus", record.id).executeAsOneOrNull()?.revision ?: 0))
            return
        sync.setBase("focus", record.id, record.revision, json.encodeToString(record))
        queries.applyProfile(
            record.id,
            account.accountId,
            record.revision,
            json.encodeToString(profile),
        )
    }

    /** Called inside the atomic snapshot install after bases/cache were rebuilt. */
    fun requeuePublication(account: LinkedAccount) {
        val desired =
            queries.publication().executeAsOneOrNull()?.let {
                json.decodeFromString<FocusProfile>(it)
            } ?: return
        if (desired.ownerId != account.accountId || desired.sourceDeviceId != account.deviceId)
            return
        val remote =
            queries.profile(account.accountId, account.deviceId).executeAsOneOrNull()?.let {
                json.decodeFromString<FocusProfile>(it.payload)
            }
        if (
            remote != null &&
                desired.copy(
                    ownerId = remote.ownerId,
                    deviceName = remote.deviceName,
                    revision = remote.revision,
                ) == remote
        )
            return
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            account.accountId,
            account.deviceId,
            "focus",
            0,
            json.encodeToString(desired),
        )
    }

    suspend fun synchronize(account: LinkedAccount, token: String) {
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
                                    "focus",
                                    pending.task_id,
                                    sync
                                        .base("focus", pending.task_id)
                                        .executeAsOneOrNull()
                                        ?.revision ?: 0,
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
                        ?: throw SyncFailure("Server omitted the focus publication result.")
                } catch (failure: TransportFailure) {
                    if (
                        failure.code !in
                            setOf("invalid_focus", "focus_forbidden", "unsupported_entity")
                    )
                        throw failure
                    db {
                        reject(
                            account,
                            "Focus publication was rejected (${failure.code}). The original request is retained. Check settings/backend version and publish again.",
                        )
                    }
                    continue
                }
            if (result.operationId != operation.operationId)
                throw SyncFailure("Server returned the wrong focus acknowledgment.")
            db {
                if (result.accepted) {
                    val record =
                        result.record
                            ?: throw SyncFailure("Server omitted the accepted focus rule.")
                    if (record.kind != "focus" || record.id != operation.entityId)
                        throw SyncFailure("Server returned the wrong focus rule.")
                    accept(record, account, operation.operationId)
                    queries.clearNotice()
                } else {
                    result.record?.let { record ->
                        if (record.kind != "focus" || record.id != operation.entityId)
                            throw SyncFailure("Server returned the wrong focus conflict.")
                        accept(record, account)
                    }
                    reject(
                        account,
                        "Focus publication needs review (${result.code}). Local settings and the original request are retained; check task availability, then publish again.",
                    )
                }
            }
        }
    }

    private fun reject(account: LinkedAccount, message: String) {
        queries.supersede(account.accountId)
        queries.setNotice(message)
    }
}
