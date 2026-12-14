package app.ultima.server.persistence

import app.ultima.domain.JoinRequestState
import java.util.UUID

/** One join request (ADR-032). Values are 64 lowercase hexadecimal digits. */
data class AccountJoinRecord(
    val id: UUID,
    val accountNumber: String,
    val deviceId: UUID,
    val deviceName: String,
    val commitment: String,
    val approverValue: String?,
    val newDeviceValue: String?,
    val state: JoinRequestState,
    val collected: Boolean,
    val expiresAt: Long,
    /** Why the server ended the request itself; null when a device declined it or it is not declined. */
    val declineReason: String? = null,
    /** The connected device that sent the approver's value; only it may allow. */
    val approverDevice: UUID? = null,
    /** ADR-042: a device of the account compares the number only; no credential is issued. */
    val confirmOnly: Boolean = false,
    /** What the asking device said about its number; passed on, never used by the server. */
    val form: String? = null,
)

/**
 * A request is live while it has not expired, was not declined and its credential was not
 * collected yet. Requests are kept by account number, so a number without an account behaves
 * the same as one with an account.
 */
interface AccountJoinRepository {
    fun deleteExpired(before: Long)
    fun liveCount(now: Long): Int
    /** Serializes request creation for one number until the transaction ends. */
    fun lockNumber(number: String)
    fun liveForNumber(number: String, now: Long): Int
    fun create(
        id: UUID,
        number: String,
        deviceId: UUID,
        deviceName: String,
        secretHash: String,
        commitment: String,
        now: Long,
        expiresAt: Long,
        confirmOnly: Boolean = false,
        form: String? = null,
    )
    /** The request, only when [secretHash] belongs to it. */
    fun find(id: UUID, secretHash: String): AccountJoinRecord?
    fun lock(id: UUID): AccountJoinRecord?
    fun live(number: String, now: Long): List<AccountJoinRecord>
    fun challenge(id: UUID, value: String, approverDevice: UUID)
    fun reveal(id: UUID, value: String)
    fun state(id: UUID, state: JoinRequestState)
    /** Ends the request as declined by the server, with the reason the new device is told. */
    fun refuse(id: UUID, reason: String)
    fun collected(id: UUID)
}
