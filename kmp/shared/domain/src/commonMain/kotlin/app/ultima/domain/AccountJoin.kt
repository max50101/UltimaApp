package app.ultima.domain

/**
 * The short number that selects an account when a device joins it on the local network
 * (ADR-032). Nine decimal digits, shown in groups of three. It is not a secret and grants nothing
 * by itself: a connected device must still approve the join after comparing a [JoinCheck] code.
 */
data class AccountId(val digits: String) {
    init {
        require(digits.length == LENGTH && digits.all { it in '0'..'9' }) { "An account ID has $LENGTH digits." }
    }

    /** `482 119 034`. */
    val display: String
        get() = digits.chunked(3).joinToString(" ")

    override fun toString() = display

    companion object {
        const val LENGTH = 9

        /**
         * Reads what a user typed or pasted. Spaces, hyphens and dots between digits are ignored;
         * anything else is refused. Throws [SyncFailure] with a message for the user.
         */
        fun parse(text: String): AccountId {
            val trimmed = text.trim()
            if (trimmed.length > 32) throw invalid()
            if (trimmed.any { it !in '0'..'9' && it != ' ' && it != '-' && it != '.' }) throw invalid()
            val digits = trimmed.filter { it in '0'..'9' }
            if (digits.length != LENGTH) throw invalid()
            return AccountId(digits)
        }

        private fun invalid() =
            SyncFailure("An account ID has nine digits, for example 482 119 034. It is shown on a connected device.")
    }
}

/** Where a join request stands. The server keeps it; both devices follow it. */
enum class JoinRequestState {
    /** Created by the new device with its commitment; waits for the approving device's value. */
    WAITING_FOR_APPROVER,
    /** The approving device sent its value; waits for the new device to reveal its own. */
    WAITING_FOR_REVEAL,
    /** Both values are known; both screens show the check code and wait for Allow or Decline. */
    READY_TO_COMPARE,
    /** Allowed on the approving device; the new device collects its credential once. */
    ALLOWED,
    DECLINED,
    EXPIRED,
}

/**
 * The computations of the join exchange in ADR-032 that both devices must do identically. They
 * never come from the server: a server that posed as the real one must not be able to choose them.
 *
 * Names follow docs/implementation/account-id-join.md: N is the new device, A the approving
 * device. N commits to its random value `r_N` before it learns `r_A`, A sends `r_A` before it
 * learns `r_N`, and each then shows [code], N from the certificate it was shown and A from the one
 * it pins. Different certificates give different codes except by chance, one in a million.
 */
object JoinCheck {
    /** Length in bytes of each device's random value. */
    const val VALUE_BYTES = 32

    /** Six digits. */
    const val CODE_DIGITS = 6

    private const val CONTEXT = "ultima-join-1"
    private const val CONTEXT_WITHOUT_CERTIFICATE = "ultima-join-2 no certificate"
    private val requestId = Regex("[A-Za-z0-9-]{1,64}")
    private val fingerprint = Regex("[0-9a-f]{64}")

    /** What the new device sends first: SHA-256 of its value, which hides it until the reveal. */
    fun commitment(newDeviceValue: ByteArray): ByteArray {
        requireValue(newDeviceValue)
        return Sha256.digest(newDeviceValue)
    }

    /** Whether a revealed value is the one committed to. Compares in constant time. */
    fun matches(commitment: ByteArray, revealedValue: ByteArray): Boolean {
        if (commitment.size != 32 || revealedValue.size != VALUE_BYTES) return false
        val actual = Sha256.digest(revealedValue)
        var difference = 0
        for (i in actual.indices) difference = difference or (actual[i].toInt() xor commitment[i].toInt())
        return difference == 0
    }

    /**
     * The code both screens show, as six digits with leading zeros.
     *
     * Input to SHA-256, in this order and without separators: the ASCII text `ultima-join-1`; the
     * certificate fingerprint as its 32 bytes; the request ID as ASCII; `r_N`; `r_A`. All parts
     * except the request ID have a fixed length, so the order cannot be read two ways. The first
     * eight bytes of the hash, as an unsigned big-endian number, modulo one million, are the code.
     *
     * [certificateFingerprint] is the SHA-256 of the server certificate as 64 hexadecimal digits;
     * colons and upper case, as shown by other tools, are accepted.
     *
     * A device that reaches its server without a pinned certificate (a publicly trusted one, or
     * loopback) passes null (ADR-042). The input is then the ASCII text
     * `ultima-join-2 no certificate`, the request ID, `r_N`, `r_A`. Each device decides this from
     * what it pins itself, never from the server; the two labels differ, so two devices that
     * decide differently show different codes, as they do for different certificates.
     */
    fun code(
        certificateFingerprint: String?,
        requestId: String,
        newDeviceValue: ByteArray,
        approverValue: ByteArray,
    ): String {
        val pin = certificateFingerprint?.replace(":", "")?.lowercase()
        require(pin == null || fingerprint.matches(pin)) { "A certificate fingerprint has 64 hexadecimal digits." }
        require(JoinCheck.requestId.matches(requestId)) { "Unexpected request ID." }
        requireValue(newDeviceValue)
        requireValue(approverValue)
        val head =
            if (pin == null) CONTEXT_WITHOUT_CERTIFICATE.encodeToByteArray()
            else CONTEXT.encodeToByteArray() + pin.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val input =
            head +
                requestId.encodeToByteArray() +
                newDeviceValue +
                approverValue
        val hash = Sha256.digest(input)
        var number = 0UL
        for (i in 0 until 8) number = (number shl 8) or (hash[i].toUByte().toULong())
        return (number % 1_000_000UL).toString().padStart(CODE_DIGITS, '0')
    }

    /** `048 213`: easier to compare aloud and at a glance. */
    fun displayCode(code: String): String = code.chunked(3).joinToString(" ")

    private fun requireValue(value: ByteArray) =
        require(value.size == VALUE_BYTES) { "A join value has $VALUE_BYTES bytes." }
}

/** Where joining stands on the new device. [code] is set once both values are known. */
data class JoinProgress(val state: JoinRequestState, val expiresAt: Long, val code: String? = null)

/** Who is asking to join, as the server knows the device ID of the request (ADR-034). */
enum class JoinKind {
    /** A device the account does not have yet. */
    NEW,
    /** A device of the account signing in again: allowing replaces its key, the old one stops working. */
    AGAIN,
    /** A device removed from the account. It cannot be allowed; only a connection link brings it back. */
    REMOVED,
    /** The request claims to be the device that shows it. It cannot be allowed. */
    THIS_DEVICE,
    /**
     * A device of the account asks only to compare the number, so that the two devices confirm
     * each other's keys (ADR-042). Allowing changes nothing about its sign-in.
     */
    CONFIRM,
}

/**
 * A join request as a connected device shows it. [code] is set only after this device checked the
 * new device's revealed value against its commitment; Allow is refused without it. For a device
 * the account knows, [deviceName] is its name on record, not the one the request claims.
 */
data class JoinApproval(
    val id: String,
    val deviceName: String,
    val state: JoinRequestState,
    val expiresAt: Long,
    val code: String? = null,
    val kind: JoinKind = JoinKind.NEW,
)

/**
 * Joining an account by its ID (ADR-032). The new device calls [startJoin] once and then
 * [advanceJoin] every few seconds; a connected device calls [joinRequests] the same way and
 * [allowJoin] or [declineJoin] after the user compared the codes.
 */
interface AccountJoining {
    /**
     * New device: sends the request to [endpoint], recording the server certificate it was shown.
     * Linking local records and session-only credentials need the same consent as pairing.
     */
    suspend fun startJoin(
        endpoint: String,
        accountId: AccountId,
        deviceName: String,
        linkGuest: Boolean,
        sessionOnly: Boolean,
    ): JoinProgress

    /**
     * New device: checks the request, reveals this device's value once the approving device sent
     * its own, and links the workspace when the request was allowed. Ends the attempt when it
     * was declined or expired.
     */
    suspend fun advanceJoin(): JoinProgress

    /** New device: forgets the attempt. The request expires on the server by itself. */
    suspend fun cancelJoin()

    /**
     * Connected device: live requests for its account. Nothing is answered by looking: while this
     * device shows a number for one request, only that request is returned.
     */
    suspend fun joinRequests(): List<JoinApproval>

    /**
     * Connected device: the user asked to see the number for request [id]. Only then does this
     * device send its value, for that request alone and a few times an hour at most (ADR-042):
     * every answer is a number the server learns, so none is given unasked.
     */
    suspend fun answerJoin(id: String)

    /**
     * What the user must be told once about a number comparison that ended in a way that does
     * not happen by itself (ADR-042): the server took away or changed a request this device had
     * answered. Null when there is nothing to tell.
     */
    suspend fun joinWarning(): String? = null

    suspend fun allowJoin(id: String)

    suspend fun declineJoin(id: String)
}
