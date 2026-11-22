package app.ultima.server.persistence

import app.ultima.protocol.*
import java.util.UUID

data class StoredSegment(
    val deviceId: String,
    val sessionId: String,
    val startedAt: Long,
    val endedAt: Long?,
    val elapsedMillis: Long,
    val estimated: Boolean,
    val clockChanged: Boolean,
    val hasBoundary: Boolean,
)

data class EvidenceRecord(
    val dto: TimeEvidence,
    val approved: Boolean,
    val excluded: Boolean,
    val estimated: Boolean,
    val boundaryExceeded: Boolean,
)

interface TimerRepository {
    fun authority(accountId: UUID): TimerAuthority
    fun request(accountId: UUID, operationId: UUID): StoredOperation?
    fun recordRequest(accountId: UUID, operationId: UUID, deviceId: UUID, hash: String, result: String)
    fun session(accountId: UUID, sessionId: String): TimerOperation?
    fun insertSession(accountId: UUID, input: TimerOperation)
    fun segment(accountId: UUID, segmentId: String): StoredSegment?
    fun clearApproval(accountId: UUID, segmentId: String)
    fun saveSegment(accountId: UUID, sessionId: String, deviceId: UUID, segment: SegmentOperation, now: Long)
    fun updateUncontrolledStatus(accountId: UUID, sessionId: String, status: String)
    fun isFinished(accountId: UUID, sessionId: String): Boolean
    fun isResumable(accountId: UUID, sessionId: String): Boolean
    fun setSessionStatus(accountId: UUID, sessionId: String, status: String, controlled: Boolean? = null)
    fun closeBoundary(accountId: UUID, segmentId: String, timestamp: Long)
    fun insertOwnedSegment(accountId: UUID, sessionId: String, segmentId: String, deviceId: UUID, timestamp: Long)
    fun updateAuthority(accountId: UUID, sessionId: String?, deviceId: UUID?, segmentId: String?)
    fun paused(accountId: UUID, before: Long, beforeId: UUID): List<PausedTimer>
    fun evidence(accountId: UUID): List<EvidenceRecord>
    fun exclude(accountId: UUID, segmentId: String)
    fun approve(accountId: UUID, segmentId: String)
}
