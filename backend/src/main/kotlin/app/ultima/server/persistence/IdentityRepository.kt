package app.ultima.server.persistence

import app.ultima.protocol.DeviceRemoval
import app.ultima.protocol.DeviceIdentity
import app.ultima.protocol.DeviceInfo
import app.ultima.protocol.DeviceKeyEntry
import app.ultima.protocol.PendingPairing
import app.ultima.server.Principal
import java.util.UUID

data class PairingRecord(
    val id: UUID,
    val accountId: UUID,
    val approved: Boolean,
    val expiresAt: Long,
    val consumed: Boolean,
    val requestedDevice: String?,
    val requestedName: String?,
)

interface IdentityRepository {
    /** False when [number] is taken by another account; nothing is written then. */
    fun createAccount(id: UUID, name: String, number: String): Boolean
    fun lockAccount(id: UUID): Boolean
    fun accountName(id: UUID): String
    fun accountNumber(id: UUID): String
    fun accountByNumber(number: String): UUID?
    fun identity(principal: Principal): DeviceIdentity
    fun devices(accountId: UUID): List<DeviceInfo>
    fun recordRemoval(signer: UUID, removal: DeviceRemoval)
    fun revoke(accountId: UUID, deviceId: UUID): Boolean
    fun createPairing(id: UUID, accountId: UUID, codeHash: String, expiresAt: Long, approved: Boolean)
    fun pending(accountId: UUID, now: Long): List<PendingPairing>
    fun confirm(accountId: UUID, pairingId: UUID, now: Long): Boolean
    fun pairingAccount(codeHash: String): UUID?
    fun lockPairing(codeHash: String): PairingRecord?
    fun requestPairing(id: UUID, deviceId: UUID, name: String)
    fun deviceAccount(deviceId: UUID): UUID?
    fun pairDevice(deviceId: UUID, accountId: UUID, name: String, credentialHash: String): Boolean
    fun consumePairing(id: UUID)
    /** ADR-042: the device's two public keys and its proof; a second call replaces them. */
    fun storeDeviceKeys(deviceId: UUID, signingKey: String, agreementKey: String, proof: String?, now: Long)
    /** The signing and the agreement key on record for the device. */
    fun deviceKeyOf(deviceId: UUID): Pair<String, String>?
    /** One signature per signer and device; a second one replaces the first. */
    fun storeKeySignature(deviceId: UUID, signerId: UUID, signature: String, proof: String?, now: Long)
    /** The keys of the account's devices that are not revoked, with the signatures of such devices. */
    fun deviceKeys(accountId: UUID): List<DeviceKeyEntry>
    /** Removes the device's keys, the signatures on them and the signatures it made. */
    fun clearDeviceKeys(deviceId: UUID)
}
