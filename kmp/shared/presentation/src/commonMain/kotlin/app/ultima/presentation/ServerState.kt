package app.ultima.presentation

import app.ultima.domain.*

data class ServerState(
    val status: ServerStatus = ServerStatus(),
    val busy: Boolean = false,
    val error: String? = null,
    /** Connection link for the next device (ADR-030); as secret as the one-use code inside it. */
    val pairingLink: String? = null,
    val pairingSecondsLeft: Int = 0,
    /** This device submitted a link or code and is checking by itself until it is approved. */
    val waitingApproval: Boolean = false,
    val defaultDeviceName: String = "Desktop",
    val lastSyncLabel: String = "Never synced",
    val timeReviewLabels: Map<String, String> = emptyMap(),
    val pausedLabels: Map<String, String> = emptyMap(),
)

sealed interface ServerIntent {
    data class Pair(
        val connection: ServerConnection,
        val code: String,
        val deviceName: String,
        val linkGuest: Boolean,
        val sessionOnly: Boolean,
    ) : ServerIntent

    data class LoadPaused(val more: Boolean = false) : ServerIntent

    data class FinishTimer(val id: String) : ServerIntent

    data class ResumeTimer(val id: String) : ServerIntent

    data object TakeTimer : ServerIntent

    data class ReviewTime(val id: String) : ServerIntent

    data object RecoverSnapshot : ServerIntent

    data object SyncNow : ServerIntent

    data object Disconnect : ServerIntent

    data object CreateCode : ServerIntent

    /** Join with a connection link pasted from a connected device. */
    data class PairWithLink(
        val link: String,
        val deviceName: String,
        val linkGuest: Boolean,
        val sessionOnly: Boolean,
        val allowHttp: Boolean,
    ) : ServerIntent

    /** Stop waiting for approval on this device. */
    data object CancelPairing : ServerIntent

    /** Dismiss a pairing request here; the other device stays unapproved until its link expires. */
    data class Decline(val id: String) : ServerIntent

    data object HideCode : ServerIntent

    data object RefreshDevices : ServerIntent

    data class Confirm(val id: String) : ServerIntent

    data class Revoke(val id: String) : ServerIntent

    data class Resolve(val id: String, val keepLocal: Boolean) : ServerIntent
}
