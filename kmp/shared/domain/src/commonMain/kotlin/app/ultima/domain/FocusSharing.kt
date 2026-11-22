package app.ultima.domain

/** Published settings are inert templates; the local device retains its activation consent. */
data class SharedFocusRule(
    val id: String,
    val revision: Long,
    val deviceName: String,
    val policy: FocusPolicy,
)

data class FocusAuditEntry(
    val id: String,
    val deviceName: String,
    val happenedAt: Long,
    val action: String,
)

data class FocusSharingState(
    val linked: Boolean = false,
    val pending: Boolean = false,
    val rules: List<SharedFocusRule> = emptyList(),
    val message: String? = null,
    val history: List<FocusAuditEntry> = emptyList(),
    val historyMessage: String? = null,
)

interface FocusSharing {
    suspend fun status(): FocusSharingState

    suspend fun retryHistory()

    suspend fun publish(expectedLocalRevision: Long, now: Long)

    suspend fun importRule(
        id: String,
        expectedSharedRevision: Long,
        expectedLocalRevision: Long,
        now: Long,
    )
}
