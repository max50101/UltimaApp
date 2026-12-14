package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.persistence.IdentityRepository
import app.ultima.server.persistence.PairingRecord
import app.ultima.server.persistence.ServerDatabase
import app.ultima.domain.AccountId
import java.security.SecureRandom
import java.util.UUID

/**
 * Creates the device record and its credential once a device is allowed into [accountId], by a
 * pairing code or by an account-number join. The caller holds the account lock.
 */
internal fun admitDevice(
    repository: IdentityRepository,
    accountId: UUID,
    deviceId: UUID,
    deviceName: String,
): Pair<DeviceIdentity, String> {
    val existingAccount = repository.deviceAccount(deviceId)
    if (existingAccount != null && existingAccount != accountId) {
        throw ApiFailure(409, "device_account_mismatch", "Pair this workspace with its original account or use a different workspace.")
    }
    val credential = opaqueSecret()
    if (!repository.pairDevice(deviceId, accountId, deviceName, sha256(credential))) {
        throw ApiFailure(409, "device_account_mismatch", "Device belongs to another account.")
    }
    // The public keys on record belong to the sign-in that just ended (ADR-042, ADR-034). The
    // device makes new ones and uploads them; until then the directory has none for it.
    repository.clearDeviceKeys(deviceId)
    val identity =
        DeviceIdentity(
            accountId.toString(),
            repository.accountName(accountId),
            deviceId.toString(),
            deviceName,
            repository.accountNumber(accountId),
        )
    return identity to credential
}

/** Account and pairing rules. Persistence and HTTP transport are separate adapters. */
class IdentityService(
    private val database: ServerDatabase,
    private val random: SecureRandom = SecureRandom(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Local CLI only; administrative operations are never registered as HTTP routes. */
    fun bootstrap(name: String): PairingTicket = database.readWrite { session ->
        val accountId = UUID.randomUUID()
        val accountName = validName(name)
        // A taken number is retried; with a billion numbers a second try is already rare.
        while (!session.identities.createAccount(accountId, accountName, newAccountNumber())) Unit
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

    /** The record and revocation commit together. Devices verify signatures independently. */
    fun revokeSigned(principal: Principal, removal: DeviceRemoval) = database.readWrite(principal) {
        val subject = uuid(removal.deviceId)
        if (subject == principal.deviceId || subject.toString() != removal.deviceId || !SIGNATURE.matches(removal.signature))
            throw ApiFailure(400, "invalid_removal", "Invalid device removal statement.")
        publicKey(removal.signingKey)
        if (!it.identities.revoke(principal.accountId, subject))
            throw ApiFailure(404, "device_missing", "Device not found.")
        // The signed key is the one the revoker trusted. The subject may have replaced
        // its directory entry since then. Replacing a key must never prevent revocation.
        it.identities.recordRemoval(principal.deviceId, removal)
    }

    fun revoke(principal: Principal, deviceId: String) = database.readWrite(principal) {
        if (!it.identities.revoke(principal.accountId, uuid(deviceId))) {
            throw ApiFailure(404, "device_missing", "Device not found.")
        }
    }

    /**
     * A device uploads its own public keys (ADR-042); no device can set another's. Only the form is
     * checked: the server cannot tell whose keys these are, and clients do not trust it to.
     */
    fun publishKeys(principal: Principal, deviceId: String, keys: DevicePublicKeys) = database.readWrite(principal) {
        if (uuid(deviceId) != principal.deviceId) {
            throw ApiFailure(403, "not_own_device", "A device uploads only its own keys.")
        }
        val signing = publicKey(keys.signingKey)
        val agreement = publicKey(keys.agreementKey)
        val proof = keys.proof?.let(::proof)
        // Other keys are another statement: what was signed for the old ones, and what the old
        // ones signed, goes with them.
        val known = it.identities.deviceKeyOf(principal.deviceId)
        if (known != null && known != (signing to agreement)) it.identities.clearDeviceKeys(principal.deviceId)
        it.identities.storeDeviceKeys(principal.deviceId, signing, agreement, proof, now())
    }

    /**
     * A device signs the keys of another device of its account (ADR-042). The server checks who
     * may store what and the form; whether the signature holds is for the devices to check, each
     * for itself. A signature for keys the device no longer has is refused.
     */
    fun signKeys(principal: Principal, deviceId: String, request: SignDeviceKeys) = database.readWrite(principal) {
        val subject = uuid(deviceId)
        if (subject == principal.deviceId) {
            throw ApiFailure(400, "own_device", "A device does not sign its own keys.")
        }
        val signing = publicKey(request.signingKey)
        val agreement = publicKey(request.agreementKey)
        if (!SIGNATURE.matches(request.signature)) {
            throw ApiFailure(400, "invalid_signature", "A signature is 64 bytes as 128 lowercase hexadecimal digits.")
        }
        val proof = request.proof?.let(::proof)
        // Another account's device is answered like a missing one.
        val listed = it.identities.devices(principal.accountId).find { device -> device.id == deviceId }
        if (listed == null || listed.revoked) throw ApiFailure(404, "device_missing", "Device not found.")
        if (it.identities.deviceKeyOf(principal.deviceId) == null) {
            throw ApiFailure(409, "signer_without_keys", "Upload this device's own keys first.")
        }
        if (it.identities.deviceKeyOf(subject) != (signing to agreement)) {
            throw ApiFailure(409, "device_keys_changed", "That device has other keys now.")
        }
        it.identities.storeKeySignature(subject, principal.deviceId, request.signature, proof, now())
    }

    /** The public keys of the caller's account, without removed devices. */
    fun deviceKeys(principal: Principal): List<DeviceKeyEntry> = database.readWrite(principal) {
        it.identities.deviceKeys(principal.accountId)
    }

    private fun publicKey(value: String): String {
        if (!PUBLIC_KEY.matches(value)) {
            throw ApiFailure(400, "invalid_device_key", "A device key is 32 bytes as 64 lowercase hexadecimal digits.")
        }
        return value
    }

    private fun proof(value: String): String {
        if (!PUBLIC_KEY.matches(value)) {
            throw ApiFailure(400, "invalid_proof", "A proof is 32 bytes as 64 lowercase hexadecimal digits.")
        }
        return value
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
        val (identity, credential) = admitDevice(repository, pairing.accountId, deviceId, deviceName)
        repository.consumePairing(pairing.id)
        JoinReply("paired", identity, credential)
    }

    private fun newAccountNumber(): String =
        random.nextInt(1_000_000_000).toString().padStart(AccountId.LENGTH, '0')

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

    private companion object {
        val PUBLIC_KEY = Regex("[0-9a-f]{64}")
        val SIGNATURE = Regex("[0-9a-f]{128}")
    }
}
