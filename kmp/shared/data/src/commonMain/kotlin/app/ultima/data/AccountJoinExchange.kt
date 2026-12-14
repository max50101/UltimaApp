package app.ultima.data

import app.ultima.data.NumberExchangeLog.Event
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
 *
 * ADR-042: with a [binding] each device's value is not plain random bytes but a commitment to its
 * own keys, so the number the user compares also speaks for the keys, and a device of the account
 * can run the exchange only to compare ([start] with `confirming`).
 *
 * The server is not trusted here. Every answer of the approving device and every start of the
 * joining device is one draw at the number that the server learns, and a draw it does not like
 * it can only throw away by ending the exchange. So:
 *
 * - The approving device answers nothing by itself. It answers the one request the user asked to
 *   see the number for ([answer]), exactly as it was shown then (device, name, kind,
 *   commitment), and holds at most one answered request at any time. While it does, nothing
 *   else is shown.
 * - The other device's value must arrive within [REVEAL_WAIT_MILLIS] of the answer, once, and fit
 *   the commitment; the number is then shown for [ANSWER_LIFE_MILLIS] at most. Anything else
 *   about the request changing ends it. A request answered once is never answered again.
 * - The joining device holds one attempt, started only by its user, for [ATTEMPT_LIFE_MILLIS] at
 *   most.
 * - Answers and starts are limited to [MAX_PER_HOUR] an hour each. An exchange that ends in a way
 *   that does not happen by itself is recorded and told to the user ([takeWarning]); after
 *   [MAX_ABNORMAL_PER_HOUR] of them within an hour this device compares no numbers until the hour
 *   has passed. All of that is counted in [log], which outlives the application's run.
 *
 * Lifetimes are measured with [now], which must only move forward.
 */
internal class AccountJoinExchange(
    private val transport: SyncTransport,
    private val random: (Int) -> ByteArray,
    private val binding: KeyBinding?,
    private val log: NumberExchangeLog,
    /** Milliseconds of a clock that is never set back; see [monotonicMillis]. */
    private val now: () -> Long,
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
        /** The opening of [value] when it commits to this device's keys. */
        val opening: ByteArray?,
        val confirmOnly: Boolean,
        val startedAt: Long,
    ) {
        var approverValue: ByteArray? = null

        /** This device sent its value: from here the server knows the number. */
        var revealed = false

        /** This device showed the number to its user. */
        var shown = false
    }

    /** What both devices showed: the number, the approving device's value, this device's opening. */
    class Compared(val code: String, val approverValue: ByteArray, val opening: ByteArray?)

    class Advance(val progress: JoinProgress, val admission: Admission? = null, val compared: Compared? = null)

    /** A credential for the new device, ready to be saved and linked. */
    class Admission(
        val connection: ServerConnection,
        val reply: JoinReply,
        val sessionOnly: Boolean,
    )

    private var attempt: Attempt? = null

    /** Approving side: the one request this device answered, and everything it answered to. */
    private class Answered(
        val id: String,
        val deviceId: String,
        val name: String,
        val kind: JoinKind,
        val commitment: String,
        val value: ByteArray,
        val opening: ByteArray?,
        val answeredAt: Long,
    ) {
        /** The other device's value, once it fitted the commitment; the number was computed from it. */
        var revealed: ByteArray? = null
        var code: String? = null
    }

    private var active: Answered? = null

    /** Approving side: a request shown to the user, with what the user was told about it. */
    private class Shown(val request: AccountJoinPending, val name: String, val kind: JoinKind)

    /** Approving side: the requests of the latest listing that may be answered, as they were shown. */
    private var shown: Map<String, Shown> = emptyMap()

    /** Approving side: shown requests that must not be answered or allowed here, with the reason. */
    private var barred: Map<String, String> = emptyMap()

    /** What the user must be told about an exchange that ended abnormally; see [takeWarning]. */
    private var warning: String? = null

    /** The warning about an exchange that ended in a way that does not happen by itself, once. */
    fun takeWarning(): String? = warning.also { warning = null }

    suspend fun start(
        endpoint: String,
        accountId: AccountId,
        deviceId: String,
        deviceName: String,
        sessionOnly: Boolean,
        /** The certificate a linked workspace already trusts; another one ends the attempt. */
        pinned: String? = null,
        /** A connected device compares the number only: its account, whose keys it keeps (ADR-042). */
        confirming: LinkedAccount? = null,
    ): JoinProgress {
        val name = deviceName.trim()
        if (name.isEmpty()) throw SyncFailure("Enter a name for this device.")
        attempt = null
        refuseWhenLocked()
        if (log.withinTheHour(Event.START) >= MAX_PER_HOUR)
            throw SyncFailure(
                "This device started $MAX_PER_HOUR number comparisons within an hour, which is its limit. Wait before trying again, or use a connection link."
            )
        val bound = binding?.commit(confirming, deviceId)
        val value = bound?.first ?: random(JoinCheck.VALUE_BYTES)
        val trusted = confirming != null && confirming.connection.certificatePin.isBlank()
        val request =
            AccountJoinRequest(
                accountId.digits, deviceId, name, JoinCheck.commitment(value).hex(), confirming != null,
                if (trusted) FORM_UNPINNED else FORM_PINNED,
            )
        // Counted before anything is sent: the server learns of the attempt either way.
        log.record(Event.START, deviceId)
        val connection: ServerConnection
        val ticket: AccountJoinTicket
        if (trusted) {
            // A connected device without a pinned certificate reaches its server the way it
            // always does, and the number then leaves the certificate out (see [JoinCheck.code]).
            connection = confirming!!.connection
            ticket = transport.requestAccountJoinTrusted(connection, request)
        } else {
            val recorded = transport.requestAccountJoin(endpoint.trim(), request)
            val pin = recorded.certificateFingerprint
            if (!hex64.matches(pin)) throw SyncFailure("The server certificate could not be recorded.")
            if (pinned != null && pinned.replace(":", "").lowercase() != pin)
                throw SyncFailure(
                    "The server presented a different certificate than the one this workspace trusts. Joining stopped."
                )
            connection = ServerConnection(endpoint.trim().trimEnd('/'), pin)
            ticket = recorded.ticket
        }
        attempt =
            Attempt(
                connection,
                accountId,
                deviceId,
                ticket.requestId,
                ticket.secret,
                value,
                sessionOnly,
                ticket.expiresAt,
                bound?.second,
                confirming != null,
                now(),
            )
        return JoinProgress(JoinRequestState.WAITING_FOR_APPROVER, ticket.expiresAt)
    }

    /**
     * One check of the attempt. Returns the progress and, once the request was allowed, the
     * credential to admit. A finished attempt is forgotten.
     */
    suspend fun advance(): Advance {
        val current = attempt ?: throw SyncFailure("Start joining on this device first.")
        // This device's own clock, whatever the server says about the request's time.
        if (now() - current.startedAt >= ATTEMPT_LIFE_MILLIS) return gone(current, timedOut = true)
        val poll = AccountJoinPoll(current.requestId, current.secret)
        var status = ended { transport.accountJoinStatus(current.connection, poll) } ?: return gone(current)
        current.expiresAt = status.expiresAt
        if (state(current, status) == JoinRequestState.WAITING_FOR_REVEAL) {
            remember(current, status.approverValue)
            val reveal = AccountJoinReveal(current.requestId, current.secret, current.value.hex())
            // From this call on the server holds both values and knows this device's number.
            current.revealed = true
            status = ended { transport.revealAccountJoin(current.connection, reveal) } ?: return gone(current)
        }
        val state = state(current, status)
        if (state == JoinRequestState.READY_TO_COMPARE || state == JoinRequestState.ALLOWED)
            remember(current, status.approverValue)
        return when (state) {
            JoinRequestState.WAITING_FOR_APPROVER,
            JoinRequestState.WAITING_FOR_REVEAL -> {
                // Back to waiting after this device revealed: not a step the exchange has.
                if (current.revealed) unseen(current)
                Advance(JoinProgress(state, status.expiresAt))
            }
            JoinRequestState.READY_TO_COMPARE -> {
                val code = code(current)
                current.shown = true
                Advance(JoinProgress(state, status.expiresAt, code))
            }
            JoinRequestState.ALLOWED -> {
                val identity = status.identity
                val credential = status.credential
                attempt = null
                val code = code(current)
                val compared =
                    Compared(code, current.approverValue ?: throw SyncFailure("The other device has not answered yet."), current.opening)
                if (current.confirmOnly) return Advance(JoinProgress(state, status.expiresAt, code), compared = compared)
                if (identity == null || credential == null)
                    throw SyncFailure("This request was already used. Start joining again.")
                if (identity.deviceId != current.deviceId || identity.accountNumber != current.accountId.digits)
                    throw SyncFailure("The server answered for another device or account. Start joining again.")
                Advance(
                    JoinProgress(state, status.expiresAt, code),
                    Admission(
                        current.connection,
                        JoinReply("paired", identity, credential),
                        current.sessionOnly,
                    ),
                    compared,
                )
            }
            JoinRequestState.DECLINED,
            JoinRequestState.EXPIRED -> {
                attempt = null
                if (current.revealed && !current.shown) unseen(current)
                if (state == JoinRequestState.DECLINED && status.reason == "device_removed")
                    throw SyncFailure(
                        "This device was removed from your account. Connect it with a connection link from a connected device."
                    )
                Advance(JoinProgress(state, status.expiresAt))
            }
        }
    }

    fun cancel() {
        attempt = null
    }

    /**
     * Approving side: what to show. Nothing is answered here. While this device holds an answered
     * request, that request alone is returned, and it ends when anything about it is not as this
     * device answered it.
     */
    suspend fun requests(account: LinkedAccount, token: String): List<JoinApproval> {
        // By this device's clock first, so a server that does not answer cannot keep a number alive.
        expire(account, token)
        val pending = transport.accountJoinPending(account.connection, token)
        val ownForm = if (pin(account) == null) FORM_UNPINNED else FORM_PINNED
        val listed = LinkedHashMap<String, Shown>()
        val approvals = LinkedHashMap<String, JoinApproval>()
        val refused = mutableMapOf<String, String>()
        for (request in pending) {
            if (request.requestId in listed) continue
            // A state this device does not know is a request that is gone.
            val state = runCatching { JoinRequestState.valueOf(request.state) }.getOrNull() ?: continue
            if (state != JoinRequestState.WAITING_FOR_APPROVER && state != JoinRequestState.WAITING_FOR_REVEAL &&
                state != JoinRequestState.READY_TO_COMPARE
            ) continue
            // ADR-034. The name on record, not the one the request claims, for a known device.
            val own = request.deviceId == account.deviceId
            // Comparing the number is for a device the account has; anything else is not shown.
            if (request.confirmOnly && !own && !request.removed && !request.rejoin) continue
            // A device that joins by account ID records the server's certificate and puts it into
            // the number. A device that pins none could never show the same number, so it does
            // not offer to.
            if (ownForm == FORM_UNPINNED && !request.confirmOnly) continue
            val kind = kind(account, request)
            val name = name(request, kind)
            when {
                kind == JoinKind.THIS_DEVICE -> refused[request.requestId] = "This request uses this device's own identity. Decline it."
                kind == JoinKind.REMOVED -> refused[request.requestId] = "$name was removed from your account and cannot sign in with the account ID. Decline it."
                // What the request says about itself is the server's word and decides nothing but
                // this refusal: each device puts into the number what it pins itself.
                request.form != null && request.form != ownForm ->
                    refused[request.requestId] =
                        "$name and this device reach the server differently: one of them pins the server's certificate and the other does not, so their numbers could never be the same. Decline this, and connect $name with a connection link instead."
                else -> Unit
            }
            listed[request.requestId] = Shown(request, name, kind)
            approvals[request.requestId] = JoinApproval(request.requestId, name, state, request.expiresAt, null, kind)
        }

        val current = active
        if (current != null) {
            val found = listed[current.id]
            val code = if (found == null) null else continued(account, current, found)
            if (found != null && code != null) {
                // Only what the user asked to see is on screen until it ended.
                shown = emptyMap()
                barred = emptyMap()
                return listOf(approvals.getValue(current.id).copy(code = code.ifEmpty { null }))
            }
            end(account, token, current, abnormal = true)
        }
        // What this device answered once is over for good, whatever the server lists.
        val open = listed.filterKeys { !log.wasAnswered(it) }
        shown = open.filter { it.value.request.state == JoinRequestState.WAITING_FOR_APPROVER.name && it.key !in refused }
        barred = refused.filterKeys { it in open }
        return open.keys.map { approvals.getValue(it) }
    }

    /**
     * Approving side: ends the answered request when its time is up, by this device's clock and
     * without asking the server anything first. Called before every listing and by a timer.
     */
    suspend fun expire(account: LinkedAccount, token: String) {
        val current = active ?: return
        val age = now() - current.answeredAt
        when {
            // Its own time running out is how a shown number normally ends when nobody acts.
            age >= ANSWER_LIFE_MILLIS -> end(account, token, current, abnormal = false)
            // The other device's value comes within seconds of the answer or not at all: a
            // request kept waiting is a number kept in reserve.
            current.revealed == null && age >= REVEAL_WAIT_MILLIS -> end(account, token, current, abnormal = true)
        }
    }

    /**
     * Approving side: the user asked to see the number for request [id]. This device answers that
     * request, as it was last shown, and no other until it ended.
     */
    suspend fun answer(account: LinkedAccount, token: String, id: String) {
        barred[id]?.let { throw SyncFailure(it) }
        refuseWhenLocked()
        if (active != null) throw SyncFailure("This device is already showing a number for another request. Finish or decline that one first.")
        val request = shown[id]
        if (request == null || log.wasAnswered(id))
            throw SyncFailure("This request is no longer open. Start again on the other device.")
        if (log.withinTheHour(Event.ANSWER) >= MAX_PER_HOUR)
            throw SyncFailure(
                "This device showed a number $MAX_PER_HOUR times within an hour, which is its limit. Wait before comparing again. If you did not start that many requests yourself, decline what appears and check your server."
            )
        val bound = binding?.commit(account, account.deviceId)
        val value = bound?.first ?: random(JoinCheck.VALUE_BYTES)
        // Counted and remembered before anything is sent: the server may keep a value even when
        // it then says the call failed.
        log.record(Event.ANSWER, id)
        shown = emptyMap()
        try {
            transport.challengeAccountJoin(account.connection, token, id, AccountJoinChallenge(value.hex()))
        } catch (failure: TransportFailure) {
            // Another device of the account answered first; that device shows the code.
            if (failure.status == 409)
                throw SyncFailure("Another of your devices answered this request. Look at the number there.")
            throw failure
        }
        active = Answered(id, request.request.deviceId, request.name, request.kind, request.request.commitment, value, bound?.second, now())
    }

    suspend fun allow(account: LinkedAccount, token: String, id: String) {
        barred[id]?.let { throw SyncFailure(it) }
        expire(account, token)
        val current = active
        if (current == null || current.id != id || current.code == null)
            throw SyncFailure("This device cannot show the check code for that request. Decline it and start again on the new device.")
        transport.allowAccountJoin(account.connection, token, id)
        active = null
        // The user compared the number for exactly these values; the keys follow from them.
        val opening = current.opening
        val value = current.revealed
        if (opening != null && value != null) binding?.allowed(current.deviceId, value, opening)
    }

    suspend fun decline(account: LinkedAccount, token: String, id: String) {
        if (active?.id == id) active = null
        transport.declineAccountJoin(account.connection, token, id)
    }

    /**
     * Whether [found] is still the request this device answered: the same device, name and kind
     * as the user was shown, the same commitment, this device's value, and a state that follows
     * from the answer. Returns the number once the other device's value fits the commitment, an
     * empty text while it has not revealed, and null when the request must end.
     */
    private fun continued(account: LinkedAccount, current: Answered, found: Shown): String? {
        val request = found.request
        if (request.deviceId != current.deviceId || request.commitment != current.commitment) return null
        // What the user read in the dialog when asking for the number stays what is allowed.
        if (found.kind != current.kind || found.name != current.name) return null
        if (request.approverValue != current.value.hex()) return null
        val value = request.newDeviceValue?.unhex()
        when (request.state) {
            JoinRequestState.WAITING_FOR_REVEAL.name -> return if (current.revealed != null || value != null) null else ""
            JoinRequestState.READY_TO_COMPARE.name -> Unit
            else -> return null
        }
        if (value == null) return null
        val earlier = current.revealed
        // The value arrives once; a second one is a second number for the same answer.
        if (earlier != null) return if (earlier.contentEquals(value)) current.code else null
        // The commitment this device saw before it answered, not whatever the request shows now.
        val commitment = current.commitment.unhex() ?: return null
        if (!JoinCheck.matches(commitment, value)) return null
        val code = runCatching { JoinCheck.code(pin(account), request.requestId, value, current.value) }.getOrNull() ?: return null
        current.revealed = value
        current.code = code
        return code
    }

    /** Drops the answered request and tells the server, which may or may not listen. */
    private suspend fun end(account: LinkedAccount, token: String, current: Answered, abnormal: Boolean) {
        active = null
        if (abnormal) {
            log.record(Event.ABNORMAL, current.id)
            warning =
                "The request of ${current.name} that this device showed a number for was taken away or changed by the server before you allowed or declined it. That does not happen by itself. Nothing was confirmed. Ask for a number only when you started the comparison yourself; after $MAX_ABNORMAL_PER_HOUR such ends within an hour this device compares no numbers for the rest of that hour."
        }
        try {
            transport.declineAccountJoin(account.connection, token, current.id)
        } catch (_: TransportFailure) {
            // It is over on this device either way.
        }
    }

    /** The joining device's attempt ended after the server learned its number and before the user saw one. */
    private suspend fun unseen(current: Attempt): Nothing {
        attempt = null
        log.record(Event.ABNORMAL, current.requestId)
        throw SyncFailure(
            "This attempt was ended right after this device sent its value, before it could show you a number. That does not happen by itself: it is what a server does that tries numbers one after another. Nothing was confirmed. If it happens again, stop and connect with a connection link; after $MAX_ABNORMAL_PER_HOUR such ends within an hour this device compares no numbers for the rest of that hour."
        )
    }

    private suspend fun refuseWhenLocked() {
        if (log.withinTheHour(Event.ABNORMAL) >= MAX_ABNORMAL_PER_HOUR)
            throw SyncFailure(
                "Number comparison is locked on this device for up to an hour: $MAX_ABNORMAL_PER_HOUR comparisons ended in a way that does not happen by itself, as when a server tries numbers one after another. Connect devices with a connection link meanwhile, and check your server."
            )
    }

    private fun kind(account: LinkedAccount, request: AccountJoinPending): JoinKind =
        when {
            request.deviceId == account.deviceId -> JoinKind.THIS_DEVICE
            request.removed -> JoinKind.REMOVED
            request.confirmOnly -> JoinKind.CONFIRM
            request.rejoin -> JoinKind.AGAIN
            else -> JoinKind.NEW
        }

    private fun name(request: AccountJoinPending, kind: JoinKind): String =
        request.knownName?.takeIf { kind != JoinKind.NEW } ?: request.deviceName

    /** The pinned certificate's fingerprint, or null for a server this device reaches without one. */
    private fun pin(account: LinkedAccount): String? {
        val pin = account.connection.certificatePin.replace(":", "").lowercase()
        if (pin.isEmpty()) return null
        if (!hex64.matches(pin)) throw SyncFailure("This workspace's pinned certificate is not readable. Connect it again with a connection link.")
        return pin
    }

    private suspend fun remember(attempt: Attempt, approverValue: String?) {
        val value = approverValue?.unhex()
        if (value == null || value.size != JoinCheck.VALUE_BYTES) {
            this.attempt = null
            throw SyncFailure("The server sent an unexpected answer. Start joining again.")
        }
        val earlier = attempt.approverValue
        if (earlier != null && !earlier.contentEquals(value)) {
            if (attempt.revealed && !attempt.shown) unseen(attempt)
            this.attempt = null
            throw SyncFailure("The answer of the other device changed. Start joining again.")
        }
        attempt.approverValue = value
    }

    private fun code(attempt: Attempt): String =
        JoinCheck.code(
            attempt.connection.certificatePin.ifBlank { null },
            attempt.requestId,
            attempt.value,
            attempt.approverValue ?: throw SyncFailure("The other device has not answered yet."),
        )

    private suspend fun state(attempt: Attempt, status: AccountJoinStatus): JoinRequestState =
        runCatching { JoinRequestState.valueOf(status.state) }.getOrNull()
            ?: run {
                if (attempt.revealed && !attempt.shown) unseen(attempt)
                this.attempt = null
                throw SyncFailure("The server sent an unexpected answer. Start joining again.")
            }

    /** Runs a call of the new device; null when the server says the request is gone. */
    private suspend fun ended(call: suspend () -> AccountJoinStatus): AccountJoinStatus? =
        try {
            call()
        } catch (failure: TransportFailure) {
            if (failure.status == 404 || failure.status == 410) null else throw failure
        }

    private suspend fun gone(attempt: Attempt, timedOut: Boolean = false): Advance {
        this.attempt = null
        // The server's "gone" after the reveal and before a number: a draw thrown away unseen.
        if (!timedOut && attempt.revealed && !attempt.shown) unseen(attempt)
        return Advance(JoinProgress(JoinRequestState.EXPIRED, attempt.expiresAt))
    }

    companion object {
        /** How long the approving device shows a number for the request it answered. */
        const val ANSWER_LIFE_MILLIS = 180_000L

        /** How long the approving device waits for the other device's value after it answered. */
        const val REVEAL_WAIT_MILLIS = 30_000L

        /** How long the joining device keeps one attempt, and so its number on screen. */
        const val ATTEMPT_LIFE_MILLIS = 600_000L

        /** Answers as the approving device, and starts as the joining device, each per hour. */
        const val MAX_PER_HOUR = 6

        /** Abnormal ends within an hour after which this device compares no numbers. */
        const val MAX_ABNORMAL_PER_HOUR = 2

        const val FORM_PINNED = "pinned"
        const val FORM_UNPINNED = "unpinned"

        private val hex64 = Regex("[0-9a-f]{64}")

        private fun ByteArray.hex() = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        private fun String.unhex(): ByteArray? =
            if (!hex64.matches(this)) null else ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/** Ties the values of the number exchange to device keys (ADR-042); see [KeyConfirmation.commitment]. */
internal interface KeyBinding {
    /**
     * A value that commits to the keys of [deviceId], and its opening; null when the device has
     * no keys. With [account] the keys in use for that account are meant, without it the keys
     * the sign-in being asked for will get.
     */
    fun commit(account: LinkedAccount?, deviceId: String): Pair<ByteArray, ByteArray>?

    /** The user compared the number on this device and allowed [deviceId], which revealed [newDeviceValue]. */
    fun allowed(deviceId: String, newDeviceValue: ByteArray, opening: ByteArray)
}
