package app.ultima.server.persistence

import app.ultima.protocol.DeviceIdentity
import app.ultima.protocol.DeviceInfo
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
}
