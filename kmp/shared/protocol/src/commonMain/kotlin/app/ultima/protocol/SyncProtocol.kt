package app.ultima.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

const val SYNC_PROTOCOL_VERSION = 1
@Serializable data class DeviceIdentity(val accountId: String, val accountName: String, val deviceId: String, val deviceName: String)
@Serializable data class DeviceInfo(val id: String, val name: String, val revoked: Boolean)
@Serializable data class PairingTicket(val id: String, val code: String, val expiresAt: Long)
@Serializable data class JoinRequest(val code: String, val deviceId: String, val deviceName: String)
@Serializable data class JoinReply(val status: String, val identity: DeviceIdentity? = null, val credential: String? = null)
@Serializable data class PendingPairing(val id: String, val deviceId: String, val deviceName: String, val expiresAt: Long)
@Serializable data class EntityRecord(val kind: String, val id: String, val revision: Long, val payload: JsonElement,
    val deleted: Boolean, val deviceId: String, val operationId: String, val cursor: Long)
@Serializable data class SyncOperation(val operationId: String, val kind: String, val entityId: String,
    val expectedRevision: Long, val payload: JsonElement)
@Serializable data class PushRequest(val protocolVersion: Int = SYNC_PROTOCOL_VERSION, val operations: List<SyncOperation>)
@Serializable data class OperationResult(val operationId: String, val accepted: Boolean, val record: EntityRecord? = null, val code: String? = null)
@Serializable data class PushReply(val results: List<OperationResult>)
@Serializable data class PullReply(val changes: List<EntityRecord>, val cursor: Long, val latestCursor: Long, val resetRequired: Boolean = false)
@Serializable data class SnapshotReply(val records: List<EntityRecord>, val cursor: Long, val after: String? = null, val done: Boolean = true)
