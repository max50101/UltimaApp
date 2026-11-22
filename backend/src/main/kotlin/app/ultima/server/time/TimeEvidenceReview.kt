package app.ultima.server.time

import app.ultima.protocol.AccountTimeState
import app.ultima.protocol.ResolveTime
import app.ultima.protocol.TimeEvidence
import app.ultima.protocol.TimerAuthority
import app.ultima.server.ApiFailure
import app.ultima.server.Principal
import app.ultima.server.persistence.EvidenceRecord
import app.ultima.server.persistence.TimerRepository
import app.ultima.server.sha256
import app.ultima.server.syncJson
import kotlinx.serialization.json.*

/** Computes provisional totals and reviews whole intervals without deleting raw measurements. */
internal class TimeEvidenceReview {
    fun state(rows: List<EvidenceRecord>, authority: TimerAuthority): AccountTimeState {
        val overlaps = overlapping(rows)
        var confirmed = 0L
        var provisional = 0L
        val review = mutableListOf<TimeEvidence>()
        rows.filterNot { it.excluded }
            .sortedWith(compareByDescending<EvidenceRecord> { it.dto.startedAt }.thenBy { it.dto.segmentId })
            .forEach { evidence ->
                val reason = when {
                    evidence.dto.endedAt == null -> "Still running"
                    evidence.dto.segmentId in overlaps -> "Overlapping time"
                    !evidence.approved && (evidence.estimated || evidence.boundaryExceeded) -> "Estimated or continued after handoff"
                    else -> null
                }
                if (reason == null) {
                    confirmed = Math.addExact(confirmed, evidence.dto.elapsedMillis)
                } else {
                    provisional = Math.addExact(provisional, evidence.dto.elapsedMillis)
                    if (review.size < 101) review += evidence.dto.copy(reason = reason)
                }
            }
        return AccountTimeState(authority, confirmed, provisional, review.take(100), review.size > 100, reviewToken(rows))
    }

    fun resolve(repository: TimerRepository, principal: Principal, request: ResolveTime) {
        val snapshot = repository.evidence(principal.accountId)
        if (request.expectedToken != reviewToken(snapshot)) {
            throw ApiFailure(409, "time_review_changed", "Time evidence changed. Refresh and review the current intervals before choosing.")
        }
        val rows = snapshot.filterNot { it.excluded }
        val selected = rows.firstOrNull { it.dto.segmentId == request.segmentId }
            ?: throw ApiFailure(404, "evidence_missing", "Time evidence not found.")
        val end = selected.dto.endedAt ?: throw ApiFailure(409, "timer_running", "Stop the interval before reviewing it.")
        val others = rows.filter {
            it.dto.segmentId != request.segmentId && it.dto.startedAt < end &&
                (it.dto.endedAt ?: Long.MAX_VALUE) > selected.dto.startedAt
        }
        if (others.any { it.dto.endedAt == null }) {
            throw ApiFailure(409, "timer_running", "An overlapping interval is still running. Stop it first.")
        }
        others.forEach { repository.exclude(principal.accountId, it.dto.segmentId) }
        repository.approve(principal.accountId, selected.dto.segmentId)
    }

    private fun reviewToken(rows: List<EvidenceRecord>): String = sha256(JsonArray(
        rows.sortedBy { it.dto.segmentId }.map { evidence ->
            buildJsonObject {
                put("record", syncJson.encodeToJsonElement(evidence.dto))
                put("approved", evidence.approved)
                put("excluded", evidence.excluded)
                put("estimated", evidence.estimated)
                put("boundaryExceeded", evidence.boundaryExceeded)
            }
        },
    ).toString())

    private fun overlapping(rows: List<EvidenceRecord>): Set<String> {
        val sorted = rows.filterNot { it.excluded }.sortedBy { it.dto.startedAt }
        val overlap = mutableSetOf<String>()
        var end = Long.MIN_VALUE
        sorted.forEachIndexed { index, evidence ->
            val start = evidence.dto.startedAt
            val finish = evidence.dto.endedAt ?: Long.MAX_VALUE
            val overlapsNext = index + 1 < sorted.size && sorted[index + 1].dto.startedAt < finish
            if (end > start || overlapsNext) overlap.add(evidence.dto.segmentId)
            end = maxOf(end, finish)
        }
        return overlap
    }
}
