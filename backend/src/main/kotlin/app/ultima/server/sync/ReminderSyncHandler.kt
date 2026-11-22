package app.ultima.server.sync

import app.ultima.protocol.EntityRecord
import app.ultima.protocol.ReminderOperation
import app.ultima.protocol.SyncOperation
import app.ultima.server.ApiFailure
import app.ultima.server.Principal
import app.ultima.server.persistence.SyncRepository
import app.ultima.server.syncJson
import app.ultima.server.uuid
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** Creator requests and recipient delivery receipts share a revisioned occurrence. */
internal class ReminderSyncHandler {
    fun apply(repository: SyncRepository, principal: Principal, operation: SyncOperation): EntityRecord {
        val input = syncJson.decodeFromJsonElement<ReminderOperation>(operation.payload)
        if (input.id != operation.entityId || input.title.isBlank() || input.title.length > 200 || input.attempts < 0) {
            throw ApiFailure(400, "invalid_reminder", "Invalid reminder.")
        }
        val previous = repository.entity(principal.accountId, "reminder", input.id)
        if (!repository.recipientExists(principal.accountId, input.targetDeviceId, includeRevoked = previous != null)) {
            throw ApiFailure(400, "invalid_recipient", "Reminder recipient is unavailable.")
        }
        uuid(input.occurrenceId)
        if (repository.occurrenceExists(principal.accountId, input.occurrenceId, input.id)) {
            throw SyncConflict("duplicate_occurrence")
        }
        val old = previous?.let { syncJson.decodeFromJsonElement<ReminderOperation>(it.payload) }
        val sender = old?.senderDeviceId ?: previous?.deviceId ?: principal.deviceId.toString()
        validateAuthority(input, old, sender, principal)
        validateDetails(input, old)

        val task = repository.entity(principal.accountId, "task", input.taskId)
        if (old == null && input.status == "PENDING" && (task == null || task.deleted)) {
            throw SyncConflict("task_missing")
        }
        validateSchedule(input)
        val canonical = input.copy(
            ownerId = principal.accountId.toString(),
            senderDeviceId = sender,
            attempts = if (principal.deviceId.toString() == input.targetDeviceId) input.attempts else old?.attempts ?: input.attempts,
        )
        return repository.save(principal, "reminder", input.id, syncJson.encodeToJsonElement(canonical), false, operation.operationId)
    }

    private fun validateAuthority(input: ReminderOperation, old: ReminderOperation?, sender: String, principal: Principal) {
        val deviceId = principal.deviceId.toString()
        if (deviceId !in setOf(sender, input.targetDeviceId)) {
            throw ApiFailure(403, "reminder_forbidden", "Only sender or recipient may change this reminder.")
        }
        if (deviceId != input.targetDeviceId && input.status !in setOf("PENDING", "CANCELLED")) {
            throw ApiFailure(403, "receipt_forbidden", "Only the recipient may report delivery or retry.")
        }
        if (old != null && deviceId != input.targetDeviceId && input.status == "PENDING" && old.status != "PENDING") {
            throw ApiFailure(403, "retry_forbidden", "Only the recipient may retry an existing occurrence.")
        }
        if (old != null && deviceId == input.targetDeviceId && input.attempts < old.attempts) {
            throw ApiFailure(400, "invalid_reminder", "Delivery attempts cannot decrease.")
        }
    }

    private fun validateDetails(input: ReminderOperation, old: ReminderOperation?) {
        if (old == null) return
        val sameDetails = input.copy(ownerId = old.ownerId, status = old.status, revision = old.revision,
            attempts = old.attempts, senderDeviceId = old.senderDeviceId) == old
        if (!sameDetails) {
            throw ApiFailure(409, "immutable_reminder", "Create a new occurrence to change reminder details or recipient.")
        }
    }

    private fun validateSchedule(input: ReminderOperation) {
        try {
            ZoneId.of(input.zoneId)
            LocalDateTime.parse(input.localDateTime.replace(' ', 'T'))
        } catch (_: DateTimeException) {
            throw ApiFailure(400, "invalid_reminder", "Reminder timezone or time is invalid.")
        }
        if (input.status !in setOf("PENDING", "DISPATCHING", "SUBMITTED", "FAILED", "UNCERTAIN", "CANCELLED")) {
            throw ApiFailure(400, "invalid_reminder", "Invalid reminder state.")
        }
    }
}
