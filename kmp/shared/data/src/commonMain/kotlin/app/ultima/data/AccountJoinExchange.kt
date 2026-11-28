package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.*

/**
 * Both sides of joining an account by its ID (ADR-032, docs/implementation/account-id-join.md).
 * This class holds the order the security of the exchange depends on; [SqlServerSync] supplies
 * the connected account and links the workspace with what [advance] returns.
 *
 * - The new device commits to its value, reveals it only after it holds the approving device's
 *   value, and computes the code from the certificate it recorded, never from the server.
 * - The approving device sends its own value once, keeps it in memory, checks the reveal against
 *   the commitment itself and allows only a request whose code it computed.
 *
 * Values, the request secret and codes stay in memory and are never logged. After a restart the
 * new device starts again, and the approving device can only decline requests it answered before.
 */
internal class AccountJoinExchange(
    private val transport: SyncTransport,
    private val random: (Int) -> ByteArray,
) {
    private class Attempt(
        val connection: ServerConnection,
        val accountId: AccountId,
        val deviceId: String,
        val requestId: String,
        val secret: String,
        val value: ByteArray,
        val sessionOnly: Boolean,
        var expiresAt: Long,
    ) {
        var approverValue: ByteArray? = null
    }

    /** A credential for the new device, ready to be saved and linked. */
    class Admission(
        val connection: ServerConnection,
        val reply: JoinReply,
        val sessionOnly: Boolean,
    )

    private var attempt: Attempt? = null

    /** Approving side: this device's value per request it answered. */
    private val answered = mutableMapOf<String, ByteArray>()

    /** Approving side: requests whose code this device computed after checking the reveal. */
    private val compared = mutableSetOf<String>()

    /** Approving side: requests that must not be allowed here, with what the user is told. */
    private val barred = mutableMapOf<String, String>()

    suspend fun start(
        endpoint: String,
        accountId: AccountId,
        deviceId: String,
        deviceName: String,
        sessionOnly: Boolean,
        /** The certificate a linked workspace already trusts; another one ends the attempt. */
        pinned: String? = null,
    ): JoinProgress {
        val name = deviceName.trim()
        if (name.isEmpty()) throw SyncFailure("Enter a name for this device.")
        attempt = null
        val value = random(JoinCheck.VALUE_BYTES)
        val recorded =
            transport.requestAccountJoin(
                endpoint.trim(),
                AccountJoinRequest(accountId.digits, deviceId, name, JoinCheck.commitment(value).hex()),
            )
        val pin = recorded.certificateFingerprint
        if (!hex64.matches(pin)) throw SyncFailure("The server certificate could not be recorded.")
        if (pinned != null && pinned.replace(":", "").lowercase() != pin)
            throw SyncFailure(
                "The server presented a different certificate than the one this workspace trusts. Joining stopped."
            )
        val ticket = recorded.ticket
        attempt =
            Attempt(
                ServerConnection(endpoint.trim().trimEnd('/'), pin),
                accountId,
                deviceId,
                ticket.requestId,
                ticket.secret,
                value,
                sessionOnly,
                ticket.expiresAt,
            )
        return JoinProgress(JoinRequestState.WAITING_FOR_APPROVER, ticket.expiresAt)
    }

    /**
     * One check of the attempt. Returns the progress and, once the request was allowed, the
     * credential to admit. A finished attempt is forgotten.
     */
    suspend fun advance(): Pair<JoinProgress, Admission?> {
        val current = attempt ?: throw SyncFailure("Start joining on this device first.")
        val poll = AccountJoinPoll(current.requestId, current.secret)
        var status = ended { transport.accountJoinStatus(current.connection, poll) } ?: return gone(current)
        current.expiresAt = status.expiresAt
        if (state(status) == JoinRequestState.WAITING_FOR_REVEAL) {
            remember(current, status.approverValue)
            val reveal = AccountJoinReveal(current.requestId, current.secret, current.value.hex())
            status = ended { transport.revealAccountJoin(current.connection, reveal) } ?: return gone(current)
        }
        val state = state(status)
        if (state == JoinRequestState.READY_TO_COMPARE || state == JoinRequestState.ALLOWED)
            remember(current, status.approverValue)
        return when (state) {
            JoinRequestState.WAITING_FOR_APPROVER,
            JoinRequestState.WAITING_FOR_REVEAL -> JoinProgress(state, status.expiresAt) to null
            JoinRequestState.READY_TO_COMPARE -> JoinProgress(state, status.expiresAt, code(current)) to null
            JoinRequestState.ALLOWED -> {
                val identity = status.identity
                val credential = status.credential
                attempt = null
                if (identity == null || credential == null)
                    throw SyncFailure("This request was already used. Start joining again.")
                if (identity.deviceId != current.deviceId || identity.accountNumber != current.accountId.digits)
                    throw SyncFailure("The server answered for another device or account. Start joining again.")
                JoinProgress(state, status.expiresAt, code(current)) to
                    Admission(
                        current.connection,
                        JoinReply("paired", identity, credential),
                        current.sessionOnly,
                    )
            }
            JoinRequestState.DECLINED,
            JoinRequestState.EXPIRED -> {
                attempt = null
                if (state == JoinRequestState.DECLINED && status.reason == "device_removed")
                    throw SyncFailure(
                        "This device was removed from your account. Connect it with a connection link from a connected device."
                    )
                JoinProgress(state, status.expiresAt) to null
            }
        }
    }

    fun cancel() {
        attempt = null
    }

    /** Approving side: the live requests of [account], answering new ones with this device's value. */
    suspend fun requests(account: LinkedAccount, token: String): List<JoinApproval> {
        val pin = pin(account)
        val pending = transport.accountJoinPending(account.connection, token)
        val live = pending.map { it.requestId }.toSet()
        answered.keys.retainAll(live)
        compared.retainAll(live)
        barred.keys.retainAll(live)
        return pending.mapNotNull { request ->
            val state = runCatching { JoinRequestState.valueOf(request.state) }.getOrNull() ?: return@mapNotNull null
            // ADR-034. The name on record, not the one the request claims, for a known device.
            val own = request.deviceId == account.deviceId
            val kind =
                when {
                    own -> JoinKind.THIS_DEVICE
                    request.removed -> JoinKind.REMOVED
                    request.rejoin -> JoinKind.AGAIN
                    else -> JoinKind.NEW
                }
            val name = request.knownName?.takeIf { kind != JoinKind.NEW } ?: request.deviceName
            when (kind) {
                JoinKind.THIS_DEVICE -> barred[request.requestId] = "This request uses this device's own identity. Decline it."
                JoinKind.REMOVED -> barred[request.requestId] = "$name was removed from your account and cannot sign in with the account ID. Decline it."
                else -> barred.remove(request.requestId)
            }
            fun approval(code: String? = null) =
                JoinApproval(request.requestId, name, state, request.expiresAt, code, kind)
            when (state) {
                JoinRequestState.WAITING_FOR_APPROVER -> {
                    // A request this device may not allow is not answered by it either, so no
                    // other device is told that this one shows a code.
                    if (request.requestId !in barred) answer(account, token, request.requestId)
                    approval()
                }
                JoinRequestState.READY_TO_COMPARE -> {
                    val code = check(pin, request)
                    if (code == null && request.requestId in answered) {
                        // This device answered, yet the reveal does not fit: end it here as well.
                        decline(account, token, request.requestId)
                        return@mapNotNull null
                    }
                    if (code != null) compared += request.requestId
                    approval(code)
                }
                else -> approval()
            }
        }
    }

    suspend fun allow(account: LinkedAccount, token: String, id: String) {
        barred[id]?.let { throw SyncFailure(it) }
        if (id !in compared)
            throw SyncFailure("This device cannot show the check code for that request. Decline it and start again on the new device.")
        transport.allowAccountJoin(account.connection, token, id)
        answered.remove(id)
        compared.remove(id)
    }

    suspend fun decline(account: LinkedAccount, token: String, id: String) {
        transport.declineAccountJoin(account.connection, token, id)
        answered.remove(id)
        compared.remove(id)
        barred.remove(id)
    }

    private suspend fun answer(account: LinkedAccount, token: String, id: String) {
        if (id in answered) return
        val value = random(JoinCheck.VALUE_BYTES)
        try {
            transport.challengeAccountJoin(account.connection, token, id, AccountJoinChallenge(value.hex()))
            answered[id] = value
        } catch (failure: TransportFailure) {
            // Another device of the account answered first; that device shows the code.
            if (failure.status != 409) throw failure
        }
    }

    /** The code, only when this device answered and the reveal fits the commitment. */
    private fun check(pin: String, request: AccountJoinPending): String? {
        val own = answered[request.requestId] ?: return null
        val revealed = request.newDeviceValue?.unhex() ?: return null
        val commitment = request.commitment.unhex() ?: return null
        if (request.approverValue != own.hex()) return null
        if (!JoinCheck.matches(commitment, revealed)) return null
        return runCatching { JoinCheck.code(pin, request.requestId, revealed, own) }.getOrNull()
    }

    private fun pin(account: LinkedAccount): String {
        val pin = account.connection.certificatePin.replace(":", "").lowercase()
        if (!hex64.matches(pin))
            throw SyncFailure("Joining by account ID needs a server whose certificate this device pins.")
        return pin
    }

    private fun remember(attempt: Attempt, approverValue: String?) {
        val value = approverValue?.unhex()
        if (value == null || value.size != JoinCheck.VALUE_BYTES) {
            this.attempt = null
            throw SyncFailure("The server sent an unexpected answer. Start joining again.")
        }
        val earlier = attempt.approverValue
        if (earlier != null && !earlier.contentEquals(value)) {
            this.attempt = null
            throw SyncFailure("The answer of the other device changed. Start joining again.")
        }
        attempt.approverValue = value
    }

    private fun code(attempt: Attempt): String =
        JoinCheck.code(
            attempt.connection.certificatePin,
            attempt.requestId,
            attempt.value,
            attempt.approverValue ?: throw SyncFailure("The other device has not answered yet."),
        )

    private fun state(status: AccountJoinStatus): JoinRequestState =
        runCatching { JoinRequestState.valueOf(status.state) }.getOrNull()
            ?: run {
                attempt = null
                throw SyncFailure("The server sent an unexpected answer. Start joining again.")
            }

    /** Runs a call of the new device; null when the server says the request is gone. */
    private suspend fun ended(call: suspend () -> AccountJoinStatus): AccountJoinStatus? =
        try {
            call()
        } catch (failure: TransportFailure) {
            if (failure.status == 404 || failure.status == 410) null else throw failure
        }

    private fun gone(attempt: Attempt): Pair<JoinProgress, Admission?> {
        this.attempt = null
        return JoinProgress(JoinRequestState.EXPIRED, attempt.expiresAt) to null
    }

    private companion object {
        val hex64 = Regex("[0-9a-f]{64}")

        fun ByteArray.hex() = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        fun String.unhex(): ByteArray? =
            if (!hex64.matches(this)) null else ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
