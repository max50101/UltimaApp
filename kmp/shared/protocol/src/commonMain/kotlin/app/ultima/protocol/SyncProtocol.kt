package app.ultima.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

const val SYNC_PROTOCOL_VERSION = 1
/** [accountNumber] is the account's short number for joining (ADR-032); empty from older servers. */
@Serializable data class DeviceIdentity(val accountId: String, val accountName: String, val deviceId: String, val deviceName: String,
    val accountNumber: String = "")
@Serializable data class DeviceInfo(val id: String, val name: String, val revoked: Boolean, val seenSecondsAgo: Long? = null)
// The text form of a value that holds a pairing code, a request secret or a credential leaves
// it out, so that none of them reaches a log or a message through string formatting.
@Serializable data class PairingTicket(val id: String, val code: String, val expiresAt: Long) {
    override fun toString() = "PairingTicket($id)"
}
@Serializable data class JoinRequest(val code: String, val deviceId: String, val deviceName: String) {
    override fun toString() = "JoinRequest($deviceId)"
}
@Serializable data class JoinReply(val status: String, val identity: DeviceIdentity? = null, val credential: String? = null) {
    override fun toString() = "JoinReply($status)"
}
@Serializable data class PendingPairing(val id: String, val deviceId: String, val deviceName: String, val expiresAt: Long)

// The public keys of a device (ADR-042): Ed25519 for signing and X25519 for agreement, each 32
// bytes as 64 lowercase hexadecimal digits. The server stores and hands them out and is not
// trusted for them: a device may use another device's key only after confirming it by itself.
//
// [DevicePublicKeys.proof] and [DeviceKeySignature.proof] are 32 bytes, as hexadecimal, with which
// two devices that just confirmed each other show that these keys took part: a tag under the
// secret part of a connection link, or the opening of a commitment from the number exchange.
// The server stores and relays them and can make neither. A signature is 64 bytes, Ed25519, by
// the signer's key over the statement in the domain's KeyConfirmation.
@Serializable data class DevicePublicKeys(val signingKey: String, val agreementKey: String, val proof: String? = null)
@Serializable data class DeviceKeySignature(val signerId: String, val signature: String, val proof: String? = null)
@Serializable data class DeviceKeyEntry(val deviceId: String, val signingKey: String, val agreementKey: String,
    val proof: String? = null, val signatures: List<DeviceKeySignature> = emptyList(),
    val removals: List<DeviceRemoval> = emptyList())
/** Signed by the device whose directory entry carries it. Names the removed device and its old signing key. */
@Serializable data class DeviceRemoval(val deviceId: String, val signingKey: String, val signature: String)
/** A device signs another device's keys; the keys are named so a signature never lands on newer ones. */
@Serializable data class SignDeviceKeys(val signingKey: String, val agreementKey: String, val signature: String, val proof: String? = null)

// Joining an account by its number (ADR-032). Values are 32 bytes as 64 lowercase hexadecimal
// digits. The request secret authorizes the new device's later calls and is sent only in bodies.
/** [confirmOnly] (ADR-042): a device of the account runs the exchange only to compare the number; nothing is issued. */
@Serializable data class AccountJoinRequest(val accountNumber: String, val deviceId: String, val deviceName: String, val commitment: String,
    val confirmOnly: Boolean = false,
    /**
     * `pinned` or `unpinned`: whether the asking device puts a certificate into its number. The
     * server only passes it on. It lets the other device refuse early when the two could never
     * show the same number; it never decides what a device puts into its own number.
     */
    val form: String? = null)
@Serializable data class AccountJoinTicket(val requestId: String, val secret: String, val expiresAt: Long) {
    override fun toString() = "AccountJoinTicket($requestId)"
}
@Serializable data class AccountJoinPoll(val requestId: String, val secret: String) {
    override fun toString() = "AccountJoinPoll($requestId)"
}
@Serializable data class AccountJoinReveal(val requestId: String, val secret: String, val value: String) {
    override fun toString() = "AccountJoinReveal($requestId)"
}
/** What the new device learns. [credential] and [identity] are sent once, when the request was allowed. */
/** [reason] is set only when the server itself ended the request: `device_removed` (ADR-034). */
@Serializable data class AccountJoinStatus(val state: String, val expiresAt: Long, val approverValue: String? = null,
    val identity: DeviceIdentity? = null, val credential: String? = null, val reason: String? = null) {
    override fun toString() = "AccountJoinStatus($state)"
}
/**
 * A request as a connected device of the account sees it, with what it needs to check the reveal itself.
 * ADR-034: [rejoin] says the device ID is an active device of this account signing in again, [removed]
 * that it is one removed from the account, which cannot be allowed; [knownName] is its name on record.
 */
@Serializable data class AccountJoinPending(val requestId: String, val deviceId: String, val deviceName: String, val state: String,
    val commitment: String, val approverValue: String? = null, val newDeviceValue: String? = null, val expiresAt: Long,
    val rejoin: Boolean = false, val removed: Boolean = false, val knownName: String? = null, val confirmOnly: Boolean = false,
    val form: String? = null)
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
