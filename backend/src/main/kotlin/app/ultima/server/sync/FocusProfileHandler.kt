package app.ultima.server.sync

import app.ultima.domain.FocusFailure
import app.ultima.domain.FocusMatch
import app.ultima.domain.FocusPolicy
import app.ultima.protocol.EntityRecord
import app.ultima.protocol.FocusProfile
import app.ultima.protocol.SyncOperation
import app.ultima.server.ApiFailure
import app.ultima.server.Principal
import app.ultima.server.persistence.RepositorySession
import app.ultima.server.syncJson
import app.ultima.server.uuid
import java.time.DateTimeException
import java.time.ZoneId
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** One published rule per source device. Peers can import it, never edit its ownership. */
internal class FocusProfileHandler {
    fun apply(
        session: RepositorySession,
        principal: Principal,
        operation: SyncOperation,
    ): EntityRecord {
        val input = syncJson.decodeFromJsonElement<FocusProfile>(operation.payload)
        if (
            input.id != operation.entityId ||
                input.id != principal.deviceId.toString() ||
                input.sourceDeviceId != input.id
        ) {
            throw ApiFailure(
                403,
                "focus_forbidden",
                "Only the source device may publish its focus rule.",
            )
        }
        if (
            input.taskIds.size > 500 ||
                input.taskIds.distinct().size != input.taskIds.size ||
                input.appIds.distinct().size != input.appIds.size
        ) {
            throw ApiFailure(
                400,
                "invalid_focus",
                "Use at most 500 distinct focus tasks and distinct application groups.",
            )
        }
        input.taskIds.forEach(::uuid)
        try {
            FocusPolicy(
                    match = FocusMatch.valueOf(input.match),
                    tasksEnabled = input.tasksEnabled,
                    timeEnabled = input.timeEnabled,
                    taskIds = input.taskIds.toSet(),
                    appIds = input.appIds.toSet(),
                    releaseTime = input.releaseTime,
                    zoneId = input.zoneId,
                )
                .validated()
            ZoneId.of(input.zoneId)
        } catch (failure: FocusFailure) {
            throw ApiFailure(400, "invalid_focus", failure.message.orEmpty())
        } catch (_: IllegalArgumentException) {
            throw ApiFailure(400, "invalid_focus", "Invalid focus match mode.")
        } catch (_: DateTimeException) {
            throw ApiFailure(400, "invalid_focus", "Invalid focus timezone.")
        }
        if (
            input.tasksEnabled &&
                input.taskIds.any {
                    session.sync.entity(principal.accountId, "task", it)?.deleted != false
                }
        ) {
            throw SyncConflict("focus_task_missing")
        }
        val canonical =
            input.copy(
                ownerId = principal.accountId.toString(),
                deviceName = session.identities.identity(principal).deviceName,
            )
        return session.sync.save(
            principal,
            "focus",
            input.id,
            syncJson.encodeToJsonElement(canonical),
            false,
            operation.operationId,
        )
    }
}
