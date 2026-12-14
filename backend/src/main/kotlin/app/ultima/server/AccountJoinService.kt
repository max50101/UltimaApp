package app.ultima.server

import app.ultima.domain.AccountId
import app.ultima.domain.JoinCheck
import app.ultima.domain.JoinRequestState
import app.ultima.protocol.AccountJoinChallenge
import app.ultima.protocol.AccountJoinPending
import app.ultima.protocol.AccountJoinPoll
import app.ultima.protocol.AccountJoinRequest
import app.ultima.protocol.AccountJoinReveal
import app.ultima.protocol.AccountJoinStatus
import app.ultima.protocol.AccountJoinTicket
import app.ultima.server.persistence.AccountJoinRecord
import app.ultima.server.persistence.RepositorySession
import app.ultima.server.persistence.ServerDatabase
import java.util.UUID

/**
 * Joining an account by its number (ADR-032, docs/implementation/account-id-join.md). The server
 * only relays the two devices' values and enforces the order; it never computes or sees the check
 * code. A credential is issued only after a connected device allowed the request, only to the
 * holder of the request secret, and only once.
 *
 * A number without an account is handled exactly like one whose devices never answer: the request
 * is stored, counts against the same limits and waits until it expires. Nothing here is logged.
 *
 * A request with the ID of a device the account already has signs that device in again (ADR-034):
 * the record stays and its key is replaced, after the same approval. The approving device cannot
 * allow its own ID, and a device removed from the account is never brought back this way. The new
 * device learns none of this before a connected device has acted on the request. Only the device
 * that answered a request may allow it.
 */
class AccountJoinService(
    private val database: ServerDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** New device: start a request. Unauthenticated; the route rate-limits it per address. */
    fun request(request: AccountJoinRequest): AccountJoinTicket = database.readWrite { session ->
        val number = accountNumber(request.accountNumber)
        val deviceId = uuid(request.deviceId)
        val deviceName = validName(request.deviceName)
        val commitment = value(request.commitment)
        val form = request.form?.also {
            if (it != "pinned" && it != "unpinned") throw ApiFailure(400, "invalid_join_form", "Unknown form of a join request.")
        }
        val joins = session.joins
        val at = now()
        joins.deleteExpired(at - CLEANUP_AFTER_MILLIS)
        if (joins.liveCount(at) >= MAX_LIVE) throw busy()
        joins.lockNumber(number)
        if (joins.liveForNumber(number, at) >= MAX_LIVE_PER_ACCOUNT) {
            throw ApiFailure(
                429,
                "join_busy",
                "Several devices are already waiting to join this account. Try again in a few minutes.",
            )
        }
        val id = UUID.randomUUID()
        val secret = opaqueSecret()
        val expiresAt = at + LIFETIME_MILLIS
        joins.create(id, number, deviceId, deviceName, sha256(secret), commitment, at, expiresAt, request.confirmOnly, form)
        AccountJoinTicket(id.toString(), secret, expiresAt)
    }

    /**
     * New device: where the request stands. When it was allowed, the first call after that creates
     * the device and returns its credential; later calls say allowed without one.
     */
    fun status(poll: AccountJoinPoll): AccountJoinStatus = database.readWrite { session ->
        val found = owned(session.joins.find(uuid(poll.requestId), sha256(secret(poll.secret))))
        if (found.state != JoinRequestState.ALLOWED || found.collected || expired(found)) {
            return@readWrite view(found)
        }
        // Account before request, the same lock order as authenticated calls.
        val account = session.identities.accountByNumber(found.accountNumber) ?: return@readWrite view(found)
        session.identities.lockAccount(account)
        val record = session.joins.lock(found.id) ?: throw unavailable()
        if (record.state != JoinRequestState.ALLOWED || record.collected || expired(record)) {
            return@readWrite view(record)
        }
        // Removed between Allow and now: the key is not issued, and the device stays removed.
        val known = known(session, account, record.deviceId)
        if (known?.revoked == true) return@readWrite refused(session, record)
        if (record.confirmOnly) {
            // ADR-042: the devices only compared the number. Nothing is issued and nothing about
            // the device changes; what the comparison is worth, the devices decide themselves.
            session.joins.collected(record.id)
            return@readWrite AccountJoinStatus(JoinRequestState.ALLOWED.name, record.expiresAt, record.approverValue)
        }
        // A device signing in again keeps its name on record, the one the approver was shown.
        val (identity, credential) = admitDevice(session.identities, account, record.deviceId, known?.name ?: record.deviceName)
        session.joins.collected(record.id)
        AccountJoinStatus(JoinRequestState.ALLOWED.name, record.expiresAt, record.approverValue, identity, credential)
    }

    /**
     * New device: reveal its value, which is accepted only after the approving device sent its
     * own. A value that does not match the commitment ends the request.
     */
    fun reveal(reveal: AccountJoinReveal): AccountJoinStatus = database.readWrite { session ->
        val found = owned(session.joins.find(uuid(reveal.requestId), sha256(secret(reveal.secret))))
        val revealed = value(reveal.value)
        val record = session.joins.lock(found.id) ?: throw unavailable()
        if (expired(record)) throw ended()
        if (record.state != JoinRequestState.WAITING_FOR_REVEAL) throw outOfOrder()
        if (!JoinCheck.matches(record.commitment.hexBytes(), revealed.hexBytes())) {
            session.joins.state(record.id, JoinRequestState.DECLINED)
            return@readWrite view(record.copy(state = JoinRequestState.DECLINED))
        }
        session.joins.reveal(record.id, revealed)
        view(record.copy(state = JoinRequestState.READY_TO_COMPARE, newDeviceValue = revealed))
    }

    /** Connected device: requests for its account that are still live. */
    fun pending(principal: Principal): List<AccountJoinPending> = database.readWrite(principal) { session ->
        val number = session.identities.accountNumber(principal.accountId)
        val devices = session.identities.devices(principal.accountId).associateBy { it.id }
        session.joins.live(number, now()).map {
            val known = devices[it.deviceId.toString()]
            AccountJoinPending(
                it.id.toString(),
                it.deviceId.toString(),
                it.deviceName,
                it.state.name,
                it.commitment,
                it.approverValue,
                it.newDeviceValue,
                it.expiresAt,
                rejoin = known?.revoked == false,
                removed = known?.revoked == true,
                knownName = known?.name,
                confirmOnly = it.confirmOnly,
                form = it.form,
            )
        }
    }

    /** Connected device: send its value. Only once per request, before the new device reveals. */
    fun challenge(principal: Principal, id: String, challenge: AccountJoinChallenge) =
        database.readWrite(principal) { session ->
            val value = value(challenge.value)
            val record = accountRequest(session, principal, id)
            if (record.state != JoinRequestState.WAITING_FOR_APPROVER) throw outOfOrder()
            session.joins.challenge(record.id, value, principal.deviceId)
        }

    /** Connected device: the user compared the codes and pressed Allow. */
    fun allow(principal: Principal, id: String) = database.readWrite(principal) { session ->
        val record = accountRequest(session, principal, id)
        if (record.state != JoinRequestState.READY_TO_COMPARE) throw outOfOrder()
        // Only the device that answered the request computed its check code.
        if (record.approverDevice != principal.deviceId) {
            throw ApiFailure(409, "not_approver", "Another device of this account answered this request. Allow it there.")
        }
        // Allowing its own ID would replace this device's key and sign it out.
        if (record.deviceId == principal.deviceId) {
            throw ApiFailure(409, "own_device", "This request uses this device's own identity. Decline it.")
        }
        if (known(session, principal.accountId, record.deviceId)?.revoked == true) {
            refused(session, record)
            return@readWrite
        }
        // Comparing the number is for devices the account already has.
        if (record.confirmOnly && known(session, principal.accountId, record.deviceId) == null) {
            throw ApiFailure(409, "device_missing", "This request names a device your account does not have. Decline it.")
        }
        session.joins.state(record.id, JoinRequestState.ALLOWED)
    }

    /** The device with this ID in [account], active or removed; null when the account has none. */
    private fun known(session: RepositorySession, account: UUID, deviceId: UUID) =
        session.identities.devices(account).find { it.id == deviceId.toString() }

    private fun refused(session: RepositorySession, record: AccountJoinRecord): AccountJoinStatus {
        session.joins.refuse(record.id, REASON_DEVICE_REMOVED)
        return view(record.copy(state = JoinRequestState.DECLINED, declineReason = REASON_DEVICE_REMOVED))
    }

    /** Connected device: Decline. Ends the request on both devices; a declined request stays declined. */
    fun decline(principal: Principal, id: String) = database.readWrite(principal) { session ->
        val record = accountRequest(session, principal, id)
        if (record.state == JoinRequestState.DECLINED) return@readWrite
        if (record.collected) throw outOfOrder()
        // A removed device is told why, so it can ask for a connection link instead. Its ID is
        // not guessable, so this tells a stranger nothing.
        if (known(session, principal.accountId, record.deviceId)?.revoked == true) {
            refused(session, record)
            return@readWrite
        }
        session.joins.state(record.id, JoinRequestState.DECLINED)
    }

    private fun accountRequest(
        session: RepositorySession,
        principal: Principal,
        id: String,
    ): AccountJoinRecord {
        val number = session.identities.accountNumber(principal.accountId)
        val record = session.joins.lock(uuid(id))
        // Another account's request is answered like a missing one.
        if (record == null || record.accountNumber != number) throw unavailable()
        if (expired(record)) throw ended()
        return record
    }

    private fun view(record: AccountJoinRecord): AccountJoinStatus {
        val state =
            if (expired(record) && !(record.state == JoinRequestState.ALLOWED && record.collected))
                JoinRequestState.EXPIRED
            else record.state
        val reason = record.declineReason.takeIf { state == JoinRequestState.DECLINED }
        return AccountJoinStatus(state.name, record.expiresAt, record.approverValue, reason = reason)
    }

    private fun expired(record: AccountJoinRecord) = record.expiresAt <= now()

    private fun owned(record: AccountJoinRecord?) = record ?: throw unavailable()

    private fun accountNumber(text: String): String {
        if (text.length != AccountId.LENGTH || text.any { it !in '0'..'9' }) {
            throw ApiFailure(400, "invalid_account_number", "An account number has nine digits.")
        }
        return text
    }

    private fun secret(text: String): String {
        // Checked before hashing so arbitrary input is never stored or compared.
        if (!hex64.matches(text)) throw unavailable()
        return text
    }

    private fun value(text: String): String {
        if (!hex64.matches(text)) throw ApiFailure(400, "invalid_join_value", "A join value has 64 hexadecimal digits.")
        return text
    }

    private fun String.hexBytes() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun unavailable() = ApiFailure(404, "join_unavailable", "This join request is unknown or has ended.")

    private fun ended() = ApiFailure(410, "join_expired", "This join request has expired. Start again on the new device.")

    private fun outOfOrder() = ApiFailure(409, "join_out_of_order", "This step does not fit where the join request stands.")

    private fun busy() = ApiFailure(429, "rate_limited", "The server is busy with join requests. Try again later.")

    companion object {
        const val LIFETIME_MILLIS = 300_000L
        const val MAX_LIVE_PER_ACCOUNT = 3
        const val MAX_LIVE = 1000
        const val REASON_DEVICE_REMOVED = "device_removed"
        private const val CLEANUP_AFTER_MILLIS = 3_600_000L
        private val hex64 = Regex("[0-9a-f]{64}")
    }
}
