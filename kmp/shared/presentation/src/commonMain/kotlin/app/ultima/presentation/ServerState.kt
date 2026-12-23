package app.ultima.presentation

import app.ultima.domain.*

enum class HostAction(val label: String) {
    STATUS("Refresh status"), START("Start server"), STOP("Stop server"), RESTART("Restart server"),
    LOGS("View logs"), BACKUP("Back up server"), ENABLE("Enable autostart"), DISABLE("Disable autostart"),
}

data class LocalServer(val running: Boolean, val database: String, val autoStart: Boolean, val version: String)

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
    /** Joining by account ID is possible in this runtime (ADR-032). */
    val joinAvailable: Boolean = false,
    /** New device: where joining by account ID stands; null when not joining. */
    val join: JoinView? = null,
    /** Connected device: live requests to join this account by its ID. */
    val joinApprovals: List<JoinApproval> = emptyList(),
    /** Devices can confirm each other's keys in this runtime (ADR-042). */
    val confirmAvailable: Boolean = false,
    /**
     * A number this device showed in an exchange the other device allowed. This device accepts
     * the other one's keys only after its own user says the other device showed the same.
     */
    val keyCheck: KeyCheck? = null,
    /**
     * A number comparison ended in a way that does not happen by itself (ADR-042). Shown until
     * the user dismisses it, also over the next request, which would otherwise look like the last.
     */
    val joinWarning: String? = null,
    val host: LocalServer? = null,
    val hostMessage: String? = null,
    val hostBusy: Boolean = false,
    val refreshAvailable: Boolean = false,
    /** null where unavailable, empty for the direct connection. */
    val vpnAddress: String? = null,
) {
    val connectionLabel: String get() = when {
        status.locked || status.authorizationRequired -> "Authorization required"
        status.reconnecting -> "Reconnecting"
        status.connected -> "Connected"
        status.account == null -> "Local workspace"
        else -> "Offline"
    }

    /** Without the connection link, which is as secret as the pairing code inside it. */
    override fun toString() =
        "ServerState(connected=${status.connected}, busy=$busy, link=${pairingLink != null}, waiting=$waitingApproval, join=${join?.stage})"
}

/** Where joining by account ID stands on the new device. */
enum class JoinStage {
    /** Looking for a server announced on the local network. */
    SEARCHING,
    /** The user enters the account ID and picks or types the server. */
    ENTER,
    /** Waiting for a connected device of the account to answer. */
    WAITING,
    /** Both devices show [JoinView.code]; the user compares them on the connected device. */
    COMPARE,
    DECLINED,
    EXPIRED,
    /** Ended with the message in [ServerState.error]. */
    FAILED,
}

data class JoinView(
    val stage: JoinStage,
    /** Server addresses announced on the local network, in a stable order. */
    val servers: List<String> = emptyList(),
    /** Six digits, set in [JoinStage.COMPARE]. */
    val code: String? = null,
)

sealed interface ServerIntent {
    data class SetVpnRoute(val address: String) : ServerIntent
    data object PollServer : ServerIntent
    data object PollDevices : ServerIntent
    data class ManageHost(val action: HostAction) : ServerIntent
    data class Pair(
        val connection: ServerConnection,
        val code: String,
        val deviceName: String,
        val linkGuest: Boolean,
        val sessionOnly: Boolean,
        /** The part of a connection link the server never receives (ADR-042); null without a link or in an old one. */
        val linkSecret: String? = null,
    ) : ServerIntent {
        /** Without the pairing code and the link's secret part. */
        override fun toString() = "Pair(${connection.endpoint})"
    }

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
    ) : ServerIntent {
        /** Without the link. */
        override fun toString() = "PairWithLink"
    }

    /** New device: look for servers on the local network and open the join form. */
    data object FindServers : ServerIntent

    /** New device: ask to join the account [accountId] (as typed) on [endpoint]. */
    data class StartJoin(
        val endpoint: String,
        val accountId: String,
        val deviceName: String,
        val linkGuest: Boolean,
        val sessionOnly: Boolean,
    ) : ServerIntent

    /** New device: stop joining by account ID and close the join form. */
    data object CancelJoin : ServerIntent

    /**
     * Connected device: the user asks to see the number for this request. Only then does the
     * device answer it, and it shows nothing else until that request ended (ADR-042).
     */
    data class ShowJoinNumber(val id: String) : ServerIntent

    /** The user has read [ServerState.joinWarning]. */
    data object DismissJoinWarning : ServerIntent

    /** Connected device: allow a join request after the user compared the codes. */
    data class AllowJoin(val id: String) : ServerIntent

    data class DeclineJoin(val id: String) : ServerIntent

    /**
     * Connected device: ask another connected device of the account to compare a number, so the
     * two confirm each other's keys (ADR-042). Followed and cancelled like joining.
     */
    data object CompareNumber : ServerIntent

    /** Whether the other device showed the same number as [ServerState.keyCheck]. */
    data class AnswerKeyCheck(val same: Boolean) : ServerIntent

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
