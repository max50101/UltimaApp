package app.ultima.server.sync

import app.ultima.protocol.*
import app.ultima.server.*
import app.ultima.server.persistence.RepositorySession
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

internal class FocusAuditHandler {
    fun apply(
        session: RepositorySession,
        principal: Principal,
        operation: SyncOperation,
    ): EntityRecord {
        val event = syncJson.decodeFromJsonElement<FocusAuditEvent>(operation.payload)
        if (
            event.id != operation.entityId || event.sourceDeviceId != principal.deviceId.toString()
        ) {
            throw ApiFailure(
                403,
                "focus_event_forbidden",
                "Only the source device may submit its focus history.",
            )
        }
        if (session.sync.entity(principal.accountId, "focus_event", event.id) != null) {
            throw ApiFailure(409, "focus_event_immutable", "Focus history cannot be rewritten.")
        }
        val action = event.action
        val ordinary =
            action in
                setOf(
                    "SETTINGS_SAVED",
                    "ACTIVATED",
                    "OVERRIDE_TODAY",
                    "DISABLED",
                    "PUBLISH_REQUESTED",
                    "APP_CLOSED",
                )
        val detail = action.split(':')
        val removal = detail.size == 2 && detail[0] == "TASK_REMOVED"
        val imported =
            detail.size == 3 && detail[0] == "IMPORTED" && (detail[2].toLongOrNull() ?: 0) > 0
        if (event.happenedAt < 0 || action.length > 150 || !(ordinary || removal || imported)) {
            throw ApiFailure(400, "invalid_focus_event", "Invalid device-reported focus history.")
        }
        if (removal || imported) uuid(detail[1])
        val canonical =
            event.copy(
                ownerId = principal.accountId.toString(),
                deviceName = session.identities.identity(principal).deviceName,
            )
        return session.sync.save(
            principal,
            "focus_event",
            event.id,
            syncJson.encodeToJsonElement(canonical),
            false,
            operation.operationId,
        )
    }
}
