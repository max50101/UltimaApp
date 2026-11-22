package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.persistence.RepositorySession
import app.ultima.server.persistence.ServerDatabase
import app.ultima.server.sync.FocusAuditHandler
import app.ultima.server.sync.FocusProfileHandler
import app.ultima.server.sync.ReminderSyncHandler
import app.ultima.server.sync.SyncConflict
import app.ultima.server.sync.TaskSyncHandler
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

val syncJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

/** Coordinates revision checks, exact retry and atomic change-log publication. */
class SyncService(private val database: ServerDatabase) {
    private val tasks = TaskSyncHandler()
    private val reminders = ReminderSyncHandler()
    private val focus = FocusProfileHandler()
    private val focusAudit = FocusAuditHandler()

    fun push(principal: Principal, request: PushRequest): PushReply {
        if (request.protocolVersion != SYNC_PROTOCOL_VERSION) {
            throw ApiFailure(
                426,
                "upgrade_required",
                "Client protocol is unsupported. Upgrade the application.",
            )
        }
        if (request.operations.size > 100) {
            throw ApiFailure(400, "batch_too_large", "Send at most 100 operations.")
        }
        return PushReply(
            request.operations.map { operation ->
                database.readWrite(principal) { session -> apply(session, principal, operation) }
            }
        )
    }

    private fun apply(
        session: RepositorySession,
        principal: Principal,
        operation: SyncOperation,
    ): OperationResult {
        uuid(operation.operationId)
        uuid(operation.entityId)
        if (operation.expectedRevision < 0 || operation.payload.toString().length > 131072) {
            throw ApiFailure(400, "invalid_operation", "Operation exceeds supported limits.")
        }
        val repository = session.sync
        val hash = sha256(syncJson.encodeToString(operation))
        val cached = repository.operation(principal.accountId, operation.operationId)
        if (cached != null) {
            if (cached.deviceId != principal.deviceId || cached.requestHash != hash) {
                throw ApiFailure(
                    409,
                    "operation_reused",
                    "Operation identifier was reused with different content.",
                )
            }
            return syncJson.decodeFromString<OperationResult>(cached.result)
        }
        val previous = repository.entity(principal.accountId, operation.kind, operation.entityId)
        val revisionChanged = (previous?.revision ?: 0) != operation.expectedRevision
        val resurrectsDeleted =
            previous?.deleted == true &&
                !operation.payload.jsonObject["deleted"].toString().toBoolean()
        val result =
            if (revisionChanged || resurrectsDeleted) {
                OperationResult(operation.operationId, false, previous, "revision_conflict")
            } else {
                try {
                    val record =
                        when (operation.kind) {
                            "task" -> tasks.apply(repository, principal, operation)
                            "focus" -> focus.apply(session, principal, operation)
                            "focus_event" -> focusAudit.apply(session, principal, operation)
                            "reminder" -> reminders.apply(repository, principal, operation)
                            "timer" ->
                                throw ApiFailure(
                                    501,
                                    "timer_sync_unavailable",
                                    "Timer synchronization is not available yet.",
                                )
                            else ->
                                throw ApiFailure(
                                    400,
                                    "unsupported_entity",
                                    "Unsupported entity type.",
                                )
                        }
                    OperationResult(operation.operationId, true, record)
                } catch (failure: SyncConflict) {
                    OperationResult(operation.operationId, false, previous, failure.reason)
                }
            }
        repository.recordOperation(
            principal,
            operation.operationId,
            hash,
            syncJson.encodeToString(result),
        )
        return result
    }

    fun pull(principal: Principal, cursor: Long): PullReply =
        database.readWrite(principal) { session ->
            if (cursor < 0) throw ApiFailure(400, "invalid_cursor", "Cursor must be nonnegative.")
            val latest = session.sync.cursor(principal.accountId)
            if (cursor > latest) return@readWrite PullReply(emptyList(), cursor, latest, true)
            val records = session.sync.changes(principal.accountId, cursor)
            PullReply(records, records.lastOrNull()?.cursor ?: cursor, latest)
        }

    fun snapshot(principal: Principal, watermark: Long?, after: String): SnapshotReply =
        database.readWrite(principal) { session ->
            val latest = session.sync.cursor(principal.accountId)
            val point = watermark ?: latest
            if (point !in 0..latest || after.length > 100) {
                throw ApiFailure(400, "invalid_snapshot", "Invalid snapshot cursor.")
            }
            val records = session.sync.snapshot(principal.accountId, point, after)
            SnapshotReply(
                records,
                point,
                records.lastOrNull()?.let { "${it.kind}:${it.id}" },
                records.size < 100,
            )
        }
}
