package app.ultima.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

const val SYNC_PROTOCOL_VERSION = 1
/** [accountNumber] is the account's short number for joining (ADR-032); empty from older servers. */
@Serializable data class DeviceIdentity(val accountId: String, val accountName: String, val deviceId: String, val deviceName: String,
    val accountNumber: String = "")
@Serializable data class DeviceInfo(val id: String, val name: String, val revoked: Boolean)
@Serializable data class PairingTicket(val id: String, val code: String, val expiresAt: Long)
@Serializable data class JoinRequest(val code: String, val deviceId: String, val deviceName: String)
@Serializable data class JoinReply(val status: String, val identity: DeviceIdentity? = null, val credential: String? = null)
@Serializable data class PendingPairing(val id: String, val deviceId: String, val deviceName: String, val expiresAt: Long)

// Joining an account by its number (ADR-032). Values are 32 bytes as 64 lowercase hexadecimal
// digits. The request secret authorizes the new device's later calls and is sent only in bodies.
@Serializable data class AccountJoinRequest(val accountNumber: String, val deviceId: String, val deviceName: String, val commitment: String)
@Serializable data class AccountJoinTicket(val requestId: String, val secret: String, val expiresAt: Long)
@Serializable data class AccountJoinPoll(val requestId: String, val secret: String)
@Serializable data class AccountJoinReveal(val requestId: String, val secret: String, val value: String)
/** What the new device learns. [credential] and [identity] are sent once, when the request was allowed. */
/** [reason] is set only when the server itself ended the request: `device_removed` (ADR-034). */
@Serializable data class AccountJoinStatus(val state: String, val expiresAt: Long, val approverValue: String? = null,
    val identity: DeviceIdentity? = null, val credential: String? = null, val reason: String? = null)
/**
 * A request as a connected device of the account sees it, with what it needs to check the reveal itself.
 * ADR-034: [rejoin] says the device ID is an active device of this account signing in again, [removed]
 * that it is one removed from the account, which cannot be allowed; [knownName] is its name on record.
 */
@Serializable data class AccountJoinPending(val requestId: String, val deviceId: String, val deviceName: String, val state: String,
    val commitment: String, val approverValue: String? = null, val newDeviceValue: String? = null, val expiresAt: Long,
    val rejoin: Boolean = false, val removed: Boolean = false, val knownName: String? = null)
@Serializable data class AccountJoinChallenge(val value: String)
@Serializable data class EntityRecord(val kind: String, val id: String, val revision: Long, val payload: JsonElement,
    val deleted: Boolean, val deviceId: String, val operationId: String, val cursor: Long)
@Serializable data class SyncOperation(val operationId: String, val kind: String, val entityId: String,
    val expectedRevision: Long, val payload: JsonElement)
@Serializable data class PushRequest(val protocolVersion: Int = SYNC_PROTOCOL_VERSION, val operations: List<SyncOperation>)
@Serializable data class OperationResult(val operationId: String, val accepted: Boolean, val record: EntityRecord? = null, val code: String? = null)
@Serializable data class PushReply(val results: List<OperationResult>)
@Serializable data class PullReply(val changes: List<EntityRecord>, val cursor: Long, val latestCursor: Long, val resetRequired: Boolean = false)
@Serializable data class SnapshotReply(val records: List<EntityRecord>, val cursor: Long, val after: String? = null, val done: Boolean = true)
