package app.ultima.server.time

import app.ultima.protocol.TimerAuthority
import app.ultima.protocol.TimerCommand
import app.ultima.server.ApiFailure
import app.ultima.server.Principal
import app.ultima.server.persistence.RepositorySession
import app.ultima.server.persistence.TimerRepository
import app.ultima.server.uuid

/** Changes authoritative ownership only after every precondition has been checked. */
internal class TimerCommands {
    fun apply(session: RepositorySession, principal: Principal, request: TimerCommand, timestamp: Long): TimerAuthority {
        uuid(request.sessionId)
        val repository = session.timers
        val authority = repository.authority(principal.accountId)
        validateAction(repository, principal, request, authority)
        validateSegment(repository, principal, request)

        if (request.action == "finish") {
            repository.setSessionStatus(principal.accountId, request.sessionId, "STOPPED", controlled = true)
            session.emitTimer(principal, request.sessionId, request.commandId)
        }
        authority.sessionId?.let { previousSession ->
            repository.closeBoundary(principal.accountId, requireNotNull(authority.segmentId), timestamp)
            repository.setSessionStatus(principal.accountId, previousSession, if (request.action == "stop") "STOPPED" else "PAUSED")
            session.emitTimer(principal, previousSession, request.commandId)
        }
        val running = request.action in setOf("claim", "take", "resume")
        if (running) {
            if (request.action in setOf("take", "resume")) {
                repository.insertOwnedSegment(principal.accountId, request.sessionId,
                    requireNotNull(request.segmentId), principal.deviceId, timestamp)
            }
            repository.setSessionStatus(principal.accountId, request.sessionId, "RUNNING", controlled = true)
            session.emitTimer(principal, request.sessionId, request.commandId)
        }
        repository.updateAuthority(
            principal.accountId,
            request.sessionId.takeIf { running },
            principal.deviceId.takeIf { running },
            request.segmentId.takeIf { running },
        )
        return repository.authority(principal.accountId)
    }

    private fun validateAction(repository: TimerRepository, principal: Principal, request: TimerCommand, authority: TimerAuthority) {
        if (request.expectedGeneration != authority.generation) {
            throw ApiFailure(409, "timer_generation_changed", "Timer ownership changed. Refresh before trying again.")
        }
        val action = request.action
        if (action !in setOf("claim", "take", "resume", "finish", "pause", "stop")) {
            throw ApiFailure(400, "invalid_command", "Unknown timer command.")
        }
        if (action == "claim" && authority.sessionId != null) {
            throw ApiFailure(409, "timer_owned_elsewhere", "An authoritative timer already exists. Take it explicitly.")
        }
        if (action in setOf("pause", "stop") &&
            (authority.deviceId != principal.deviceId.toString() || authority.sessionId != request.sessionId)
        ) {
            throw ApiFailure(409, "timer_not_owned", "Only the current owning device may pause or stop this timer.")
        }
        if (action == "take" && (authority.sessionId == null || authority.sessionId != request.sessionId)) {
            throw ApiFailure(409, "timer_changed", "The requested timer is no longer active.")
        }
        if (action == "claim" && repository.isFinished(principal.accountId, request.sessionId)) {
            throw ApiFailure(409, "session_finished", "This account session has finished. Start a new activity instead.")
        }
        if (action in setOf("resume", "finish")) {
            if (authority.sessionId != null) {
                throw ApiFailure(409, "timer_already_active", "Pause the active account timer before changing a paused session.")
            }
            if (!repository.isResumable(principal.accountId, request.sessionId)) {
                throw ApiFailure(409, "session_not_paused", "This session is no longer paused, or its source interval is still running.")
            }
        }
    }

    private fun validateSegment(repository: TimerRepository, principal: Principal, request: TimerCommand) {
        if (request.action !in setOf("claim", "take", "resume")) return
        val segmentId = request.segmentId ?: throw ApiFailure(400, "segment_required", "A segment identifier is required.")
        uuid(segmentId)
        val existing = repository.segment(principal.accountId, segmentId)
        if (existing != null && (existing.deviceId != principal.deviceId.toString() ||
                existing.sessionId != request.sessionId || existing.endedAt != null || existing.hasBoundary)
        ) {
            throw ApiFailure(409, "segment_changed", "The target segment is unavailable.")
        }
        if (request.action == "claim" && existing == null) {
            throw ApiFailure(409, "evidence_required", "Upload the local segment before claiming it.")
        }
        if (request.action in setOf("take", "resume") && existing != null) {
            throw ApiFailure(409, "segment_reused", "Takeover requires a new segment.")
        }
    }
}
