package app.ultima.domain

/** Public state deliberately excludes pairing codes and device credentials. */
data class ServerConnection(val endpoint: String, val certificatePin: String = "", val allowLoopbackHttp: Boolean = false)
data class LinkedAccount(val connection: ServerConnection, val accountId: String, val accountName: String, val deviceId: String, val deviceName: String)
data class TaskSyncConflict(val id: String, val localTitle: String, val serverTitle: String, val serverDeleted: Boolean, val reason: String, val localDraft: TaskDraft, val serverDraft: TaskDraft, val serverAbsent: Boolean = false)
data class PairedDevice(val id: String, val name: String, val revoked: Boolean)
data class PairRequest(val id: String, val deviceName: String)
data class ServerStatus(val account: LinkedAccount? = null, val connected: Boolean = false, val pending: Int = 0,
    val conflicts: List<TaskSyncConflict> = emptyList(), val lastSync: Long? = null,
    val devices: List<PairedDevice> = emptyList(), val requests: List<PairRequest> = emptyList(),
    val locked: Boolean = false, val recovering: Boolean = false, val reminderNotices: List<String> = emptyList(), val workspaceVersion: Long = 0, val time: SyncedTime? = null, val message: String = "Tasks are saved locally. Connect a server to synchronize them.",
    /** The account's number for joining by account ID (ADR-032); null when not connected or from an older server. */
    val accountNumber: AccountId? = null)
class SyncFailure(message: String) : Exception(message)
interface CredentialStore {
    suspend fun read(key: String): String?
    suspend fun write(key: String, credential: String): Boolean
    suspend fun remove(key: String): Boolean
}
interface ServerSync {
    suspend fun logout()
    suspend fun rebootstrap()
    suspend fun loadPausedTimers(more: Boolean)
    suspend fun finishTimer(id: String)
    suspend fun resumeTimer(id: String)
    suspend fun takeTimer()
    suspend fun reviewTime(segmentId: String)
    suspend fun status(): ServerStatus
    suspend fun reconnect()
    /** Linking guest data requires explicit consent. Session-only credentials also require consent. */
    suspend fun pair(connection: ServerConnection, code: String, deviceName: String, linkGuest: Boolean, sessionOnly: Boolean): Boolean
    suspend fun disconnect()
    suspend fun synchronize()
    suspend fun resolve(taskId: String, keepLocal: Boolean)
    suspend fun createPairing(): String
    suspend fun confirmPairing(id: String)
    suspend fun devices(): Pair<List<PairedDevice>, List<PairRequest>>
    suspend fun revokeDevice(id: String)
}

data class RemoteTimer(val sessionId: String, val deviceId: String, val deviceName: String, val activity: String)
data class TimeReview(val id: String, val activity: String, val deviceName: String, val startedAt: Long,
    val elapsedMillis: Long, val open: Boolean, val reason: String)
data class SyncedTime(val remote: RemoteTimer? = null, val ownedHere: Boolean = false, val confirmedMillis: Long = 0,
    val provisionalMillis: Long = 0, val reviews: List<TimeReview> = emptyList(), val moreReviews: Boolean = false, val pausedSessions: List<PausedSession> = emptyList(), val pausedLoaded: Boolean = false, val morePaused: Boolean = false)

data class PausedSession(val id: String, val activity: String, val startedAt: Long, val rawElapsedMillis: Long)
