package app.ultima.server.time

import app.ultima.protocol.SegmentOperation
import app.ultima.protocol.TimerOperation
import app.ultima.server.ApiFailure
import app.ultima.server.Principal
import app.ultima.server.persistence.RepositorySession
import app.ultima.server.persistence.StoredSegment
import app.ultima.server.uuid

/** Raw device measurements are retained independently of authoritative timer boundaries. */
internal class TimerEvidenceUpload {
    fun apply(session: RepositorySession, principal: Principal, input: TimerOperation, now: () -> Long, operationId: String) {
        validateSession(input)
        val repository = session.timers
        val old = repository.session(principal.accountId, input.id)
        if (old != null && (old.activity != input.activity || old.taskId != input.taskId)) {
            throw ApiFailure(409, "session_changed", "Session activity/reference cannot be rewritten.")
        }
        repository.insertSession(principal.accountId, input)
        input.segments.forEach { part ->
            uuid(part.id)
            if (part.deviceId != principal.deviceId.toString() || part.elapsedMillis < 0 || part.elapsedMillis > 31_536_000_000L) {
                throw ApiFailure(400, "invalid_time", "Only this device’s bounded segment evidence can be uploaded.")
            }
            val before = repository.segment(principal.accountId, part.id)
            if (before != null) {
                validateSegment(before, part, input.id, principal)
                if (before.endedAt == null && (before.elapsedMillis != part.elapsedMillis || before.endedAt != part.endedAt)) {
                    repository.clearApproval(principal.accountId, part.id)
                }
            }
            repository.saveSegment(principal.accountId, input.id, principal.deviceId, part, now())
        }
        if (repository.authority(principal.accountId).sessionId != input.id) {
            repository.updateUncontrolledStatus(principal.accountId, input.id, if (input.status == "RUNNING") "PAUSED" else input.status)
        }
        session.emitTimer(principal, input.id, operationId)
    }

    private fun validateSession(input: TimerOperation) {
        uuid(input.id)
        if (input.activity.isBlank() || input.activity.length > 200 || input.segments.size > 1000 ||
            input.status !in setOf("RUNNING", "PAUSED", "STOPPED")
        ) {
            throw ApiFailure(400, "invalid_time", "Invalid time evidence.")
        }
        input.taskId?.let(::uuid)
        if (input.segments.map { it.id }.distinct().size != input.segments.size) {
            throw ApiFailure(400, "invalid_time", "Duplicate segment identifiers.")
        }
    }

    private fun validateSegment(before: StoredSegment, part: SegmentOperation, sessionId: String, principal: Principal) {
        if (before.deviceId != principal.deviceId.toString() || before.sessionId != sessionId || before.startedAt != part.startedAt) {
            throw ApiFailure(409, "segment_changed", "Segment identity cannot be reassigned.")
        }
        if (before.endedAt != null && (before.endedAt != part.endedAt || before.elapsedMillis != part.elapsedMillis ||
                before.estimated != part.estimated || before.clockChanged != part.clockChanged)
        ) {
            throw ApiFailure(409, "segment_finalized", "Finalized evidence is immutable.")
        }
        if (part.elapsedMillis < before.elapsedMillis || before.estimated && !part.estimated || before.clockChanged && !part.clockChanged) {
            throw ApiFailure(409, "segment_regressed", "Segment evidence cannot regress.")
        }
    }
}
