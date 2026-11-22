package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.persistence.IdentityRepository
import app.ultima.server.persistence.PairingRecord
import app.ultima.server.persistence.ServerDatabase
import java.util.UUID

/** Account and pairing rules. Persistence and HTTP transport are separate adapters. */
class IdentityService(
    private val database: ServerDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Local CLI only; administrative operations are never registered as HTTP routes. */
    fun bootstrap(name: String): PairingTicket = database.readWrite { session ->
        val accountId = UUID.randomUUID()
        session.identities.createAccount(accountId, validName(name))
        ticket(session.identities, accountId, approved = true)
    }

    fun recoveryPairing(accountId: String): PairingTicket = database.readWrite { session ->
        val account = uuid(accountId)
        if (!session.identities.lockAccount(account)) {
            throw ApiFailure(404, "account_missing", "Account not found.")
        }
        ticket(session.identities, account, approved = true)
    }

    fun identity(principal: Principal): DeviceIdentity = database.readWrite(principal) {
        it.identities.identity(principal)
    }

    fun devices(principal: Principal): List<DeviceInfo> = database.readWrite(principal) {
        it.identities.devices(principal.accountId)
    }

    fun revoke(principal: Principal, deviceId: String) = database.readWrite(principal) {
        if (!it.identities.revoke(principal.accountId, uuid(deviceId))) {
            throw ApiFailure(404, "device_missing", "Device not found.")
        }
    }

    fun createPairing(principal: Principal): PairingTicket = database.readWrite(principal) {
        ticket(it.identities, principal.accountId, approved = false)
    }

    fun pending(principal: Principal): List<PendingPairing> = database.readWrite(principal) {
        it.identities.pending(principal.accountId, now())
    }

    fun confirm(principal: Principal, id: String) = database.readWrite(principal) {
        if (!it.identities.confirm(principal.accountId, uuid(id), now())) {
            throw ApiFailure(409, "pairing_unavailable", "Pairing expired or has no pending request.")
        }
    }

    fun join(request: JoinRequest): JoinReply = database.readWrite { session ->
        if (!Regex("[0-9a-f]{64}").matches(request.code)) {
            throw unavailablePairing()
        }
        val deviceId = uuid(request.deviceId)
        val deviceName = validName(request.deviceName)
        val repository = session.identities
        val codeHash = sha256(request.code)
        val accountId = repository.pairingAccount(codeHash) ?: throw unavailablePairing()

        // Keep account-before-pairing lock order consistent with authenticated requests.
        repository.lockAccount(accountId)
        val pairing = repository.lockPairing(codeHash) ?: throw unavailablePairing()
        validatePairing(pairing, deviceId, deviceName)
        repository.requestPairing(pairing.id, deviceId, deviceName)
        if (!pairing.approved) return@readWrite JoinReply("pending_confirmation")

        repository.lockAccount(pairing.accountId)
        val existingAccount = repository.deviceAccount(deviceId)
        if (existingAccount != null && existingAccount != pairing.accountId) {
            throw ApiFailure(409, "device_account_mismatch", "Pair this workspace with its original account or use a different workspace.")
        }
        val credential = opaqueSecret()
        if (!repository.pairDevice(deviceId, pairing.accountId, deviceName, sha256(credential))) {
            throw ApiFailure(409, "device_account_mismatch", "Device belongs to another account.")
        }
        repository.consumePairing(pairing.id)
        JoinReply(
            "paired",
            DeviceIdentity(pairing.accountId.toString(), repository.accountName(pairing.accountId), request.deviceId, deviceName),
            credential,
        )
    }

    private fun ticket(repository: IdentityRepository, accountId: UUID, approved: Boolean): PairingTicket {
        val id = UUID.randomUUID()
        val code = opaqueSecret()
        val expiresAt = now() + 300_000
        repository.createPairing(id, accountId, sha256(code), expiresAt, approved)
        return PairingTicket(id.toString(), code, expiresAt)
    }

    private fun validatePairing(pairing: PairingRecord, deviceId: UUID, deviceName: String) {
        if (pairing.consumed || pairing.expiresAt <= now()) {
            throw ApiFailure(410, "pairing_unavailable", "Pairing code is consumed or expired. Request a new code.")
        }
        if (pairing.requestedDevice != null &&
            (pairing.requestedDevice != deviceId.toString() || pairing.requestedName != deviceName)
        ) {
            throw ApiFailure(409, "pairing_claimed", "This code already has a requesting device.")
        }
    }

    private fun unavailablePairing() = ApiFailure(400, "pairing_unavailable", "Pairing code is invalid or expired.")
}
