package app.ultima.presentation

import app.ultima.domain.*
import kotlin.random.Random
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ServerPresenter(
    private val sync: ServerSync,
    private val changed: suspend () -> Unit,
    private val now: () -> Long,
    private val formatTime: (Long) -> String = { "" },
    deviceName: String = "Desktop",
    /** Joining by account ID (ADR-032); without it only connection links are offered. */
    private val joining: AccountJoining? = null,
    /** Finds servers on the local network for joining; without it the address is typed. */
    private val discovery: ServerDiscovery? = null,
    /** Confirming device keys without relying on the server (ADR-042); without it nothing is confirmed. */
    private val confirming: KeyConfirming? = null,
    private val vpnAddress: (ServerConnection) -> String? = { null },
    private val setVpnRoute: (suspend (ServerConnection, String) -> Unit)? = null,
    private val manageHost: (suspend (ServerConnection, HostAction) -> Pair<LocalServer, String?>?)? = null,
    /** Milliseconds that only move forward: how long a number has been on screen (ADR-042). */
    private val monotonic: () -> Long = TimeSource.Monotonic.markNow().let { start -> { start.elapsedNow().inWholeMilliseconds } },
) {
    private val mutable =
        MutableStateFlow(
            ServerState(
                defaultDeviceName = deviceName,
                refreshAvailable = true,
                joinAvailable = joining != null,
                confirmAvailable = confirming != null && joining != null,
            )
        )
    val state = mutable.asStateFlow()
    private val gate = Mutex()
    private val presencePoll = Mutex()
    private var observedVersion = -1L
    private var pendingPair: ServerIntent.Pair? = null
    private var linkExpiresAt = 0L
    private var joinExpiresAt = 0L
    /** Until then the device list is read again with every synchronization; see [followConfirmation]. */
    private var confirmingUntil = 0L
    private val declined = mutableSetOf<String>()

    /** Join requests the user declined or whose number ran out here; not shown again whatever the server lists. */
    private val closedJoins = MutableStateFlow(emptySet<String>())

    /**
     * When each number now on screen was first shown, by [monotonic]. Like [closedJoins] it is
     * replaced whole, because the timer that takes numbers off the screen does not wait for the
     * gate: a server that keeps a call hanging must not keep a number up.
     */
    private val numberShownAt = MutableStateFlow(emptyMap<String, Long>())

    private fun List<PairRequest>.undeclined() = filterNot { it.id in declined }

    private suspend fun loadDevices() {
        val (devices, requests) =
            try {
                sync.devices()
            } catch (failure: Exception) {
                // What the list said about keys came from an earlier reading and no longer stands.
                if (failure !is CancellationException)
                    mutable.update {
                        it.copy(
                            status =
                                it.status.copy(
                                    devices =
                                        it.status.devices.map { device ->
                                            if (device.trust == KeyTrust.THIS_DEVICE) device else device.copy(trust = KeyTrust.UNKNOWN, seenSecondsAgo = null)
                                        }
                                )
                        )
                    }
                throw failure
            }
        mutable.update {
            it.copy(status = it.status.copy(devices = devices, requests = requests.undeclined()))
        }
    }

    private suspend fun refresh() {
        val status = sync.status()
        if (status.workspaceVersion != observedVersion) {
            changed()
            observedVersion = status.workspaceVersion
        }
        val check = if (status.connected) confirming?.keyCheck() else null
        val age = status.lastSync?.let { ((now() - it).coerceAtLeast(0) / 1000) }
        val label =
            when {
                age == null -> "Never synced"
                age < 60 -> "Synced $age seconds ago"
                age < 3600 -> "Synced ${age / 60} minutes ago"
                else -> "Synced ${age / 3600} hours ago"
            }
        mutable.update {
            it.copy(
                keyCheck = check,
                host = it.host.takeIf { _ -> !status.locked && status.account == it.status.account },
                hostMessage = it.hostMessage.takeIf { _ -> !status.locked && status.account == it.status.account },
                lastSyncLabel = label,
                vpnAddress = status.account?.connection?.let(vpnAddress),
                pausedLabels =
                    status.time?.pausedSessions.orEmpty().associate { row ->
                        row.id to formatTime(row.startedAt)
                    },
                timeReviewLabels =
                    status.time?.reviews.orEmpty().associate { row ->
                        row.id to formatTime(row.startedAt)
                    },
                status =
                    status.copy(
                        devices = if (status.connected) it.status.devices else emptyList(),
                        requests =
                            if (status.connected) it.status.requests.undeclined() else emptyList(),
                    ),
            )
        }
    }

    suspend fun run() = coroutineScope {
        launch { watchLink() }
        launch { awaitApproval() }
        launch { followJoin() }
        launch { watchJoinRequests() }
        launch { expireShownNumbers() }
        gate.withLock {
            protect(userIntent = false) {
                sync.reconnect()
                refresh()
            }
        }
        var failures = 0
        while (isActive) {
            gate.withLock {
                protect(userIntent = false) {
                    sync.synchronize()
                    refresh()
                    followConfirmation()
                    failures = 0
                }
                if (state.value.error != null) failures = (failures + 1).coerceAtMost(3)
            }
            delay((5_000L shl failures) + Random.nextLong(1000))
        }
    }

    /**
     * Two devices confirm each other in turns, each when it next looks at the server. For a while
     * after this device did its part the list is read again, so what the other device answered
     * shows by itself. Runs inside the gate.
     */
    private suspend fun followConfirmation() {
        if (confirming == null || now() >= confirmingUntil || !state.value.status.connected) return
        loadDevices()
    }

    private fun expectConfirmation() {
        confirmingUntil = now() + CONFIRM_FOLLOW_MILLIS
    }

    /**
     * While a connection link is on screen this device looks for the request it will cause, so the
     * approval prompt appears by itself. It stops when the link is hidden, used or expired.
     */
    private suspend fun watchLink() =
        state
            .map { it.pairingLink }
            .distinctUntilChanged()
            .collectLatest { link ->
                if (link == null) return@collectLatest
                while (true) {
                    val left = ((linkExpiresAt - now()) / 1000).toInt()
                    if (left <= 0) {
                        confirming?.dropLinkSecret()
                        mutable.update { it.copy(pairingLink = null, pairingSecondsLeft = 0) }
                        break
                    }
                    mutable.update { it.copy(pairingSecondsLeft = left) }
                    gate.withLock {
                        try {
                            loadDevices()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // The periodic synchronization reports connection trouble.
                        }
                    }
                    delay(REQUEST_POLL_MILLIS)
                }
            }

    /** The joining device checks by itself until it is approved, refused or the link expires. */
    private suspend fun awaitApproval() =
        state
            .map { it.waitingApproval }
            .distinctUntilChanged()
            .collectLatest { waiting ->
                while (waiting) {
                    delay(REQUEST_POLL_MILLIS)
                    gate.withLock {
                        val attempt = pendingPair ?: return@withLock
                        try {
                            if (
                                sync.pair(
                                    attempt.connection,
                                    attempt.code,
                                    attempt.deviceName,
                                    attempt.linkGuest,
                                    attempt.sessionOnly,
                                )
                            ) {
                                pendingPair = null
                                expectConfirmation()
                                refresh()
                                mutable.update { it.copy(waitingApproval = false, error = null) }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            pendingPair = null
                            refresh()
                            mutable.update {
                                it.copy(
                                    waitingApproval = false,
                                    error =
                                        if (failure is SyncFailure) failure.message else UNAVAILABLE,
                                )
                            }
                        }
                    }
                }
            }

    /** New device: looks for announced servers, then opens the form. Does not hold the gate. */
    private suspend fun findServers() {
        mutable.update { it.copy(join = JoinView(JoinStage.SEARCHING), error = null) }
        val found =
            try {
                discovery?.browse(BROWSE_MILLIS).orEmpty().sorted()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Nothing found is shown the same way; the address can still be typed.
                emptyList()
            }
        mutable.update {
            if (it.join?.stage == JoinStage.SEARCHING) it.copy(join = JoinView(JoinStage.ENTER, found)) else it
        }
    }

    private suspend fun startJoin(intent: ServerIntent.StartJoin) {
        val joining = joining ?: throw SyncFailure("Joining by account ID is unavailable here.")
        val accountId = AccountId.parse(intent.accountId)
        if (intent.endpoint.isBlank()) throw SyncFailure("Choose the server or enter its address.")
        val progress =
            joining.startJoin(intent.endpoint, accountId, intent.deviceName, intent.linkGuest, intent.sessionOnly)
        joinExpiresAt = progress.expiresAt
        if (progress.state == JoinRequestState.ALLOWED) {
            // A credential issued earlier was saved now; nothing is left to compare.
            mutable.update { it.copy(join = null) }
            return
        }
        mutable.update { it.copy(join = JoinView(JoinStage.WAITING, it.join?.servers.orEmpty())) }
    }

    /** New device: checks the request every few seconds while it waits or shows the code. */
    private suspend fun followJoin() =
        state
            .map { it.join?.stage == JoinStage.WAITING || it.join?.stage == JoinStage.COMPARE }
            .distinctUntilChanged()
            .collectLatest { active ->
                while (active) {
                    delay(REQUEST_POLL_MILLIS)
                    gate.withLock { advanceJoin() }
                }
            }

    private suspend fun advanceJoin() {
        val joining = joining ?: return
        val stage = state.value.join?.stage
        if (stage != JoinStage.WAITING && stage != JoinStage.COMPARE) return
        val progress =
            try {
                joining.advanceJoin()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SyncFailure) {
                refresh()
                mutable.update { it.copy(join = it.join?.copy(stage = JoinStage.FAILED, code = null), error = failure.message) }
                return
            } catch (_: Exception) {
                // The server is out of reach for now; the request expires there by itself.
                if (now() > joinExpiresAt + EXPIRY_GRACE_MILLIS) {
                    joining.cancelJoin()
                    mutable.update { it.copy(join = it.join?.copy(stage = JoinStage.EXPIRED, code = null)) }
                }
                return
            }
        joinExpiresAt = progress.expiresAt
        val next =
            when (progress.state) {
                JoinRequestState.WAITING_FOR_APPROVER,
                JoinRequestState.WAITING_FOR_REVEAL -> JoinStage.WAITING
                JoinRequestState.READY_TO_COMPARE -> JoinStage.COMPARE
                JoinRequestState.ALLOWED -> null
                JoinRequestState.DECLINED -> JoinStage.DECLINED
                JoinRequestState.EXPIRED -> JoinStage.EXPIRED
            }
        if (next == null) {
            expectConfirmation()
            refresh()
            mutable.update { it.copy(join = null, error = null) }
        } else
            mutable.update {
                it.copy(join = it.join?.copy(stage = next, code = progress.code.takeIf { next == JoinStage.COMPARE }))
            }
    }

    /**
     * Connected device: looks for join requests by account ID while connected, more often while
     * one is open, so the prompt appears by itself.
     */
    private suspend fun watchJoinRequests() {
        val joining = joining ?: return
        state
            .map { it.status.connected }
            .distinctUntilChanged()
            .collectLatest { connected ->
                if (!connected) {
                    mutable.update { it.copy(joinApprovals = emptyList()) }
                    return@collectLatest
                }
                while (true) {
                    val requests =
                        gate.withLock {
                            try {
                                listJoins(joining)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // An older server or a lost connection; the periodic synchronization
                                // reports it. Nothing can be said about the requests now, so nothing
                                // stays on screen: a number the server may have dropped is not left
                                // there for the user to compare.
                                mutable.update { it.copy(joinApprovals = emptyList()) }
                                null
                            }
                        }
                    delay(if (requests.isNullOrEmpty()) JOIN_WATCH_MILLIS else REQUEST_POLL_MILLIS)
                }
            }
    }

    private fun List<JoinApproval>.open() =
        filter {
            it.id !in closedJoins.value &&
                (it.state == JoinRequestState.WAITING_FOR_APPROVER ||
                    it.state == JoinRequestState.WAITING_FOR_REVEAL ||
                    it.state == JoinRequestState.READY_TO_COMPARE)
        }

    /**
     * Reads the join requests into the state, with the warning about one that ended abnormally,
     * and notes when a number first came on screen. Runs inside the gate.
     */
    private suspend fun listJoins(joining: AccountJoining): List<JoinApproval> {
        val requests = joining.joinRequests().open()
        val warning = joining.joinWarning()
        val at = monotonic()
        numberShownAt.update { earlier ->
            requests.filter { it.code != null }.associate { it.id to (earlier[it.id] ?: at) }
        }
        mutable.update { it.copy(joinApprovals = requests, joinWarning = warning ?: it.joinWarning) }
        return requests
    }

    /**
     * A number leaves the screen after [NUMBER_LIFE_MILLIS] by this device's own clock, whether
     * or not the server answers anything in the meantime (ADR-042): a number the user can still
     * read is a number the user can still be made to confirm.
     */
    private suspend fun expireShownNumbers() {
        while (true) {
            delay(1_000)
            val at = monotonic()
            val old = numberShownAt.value.filterValues { at - it >= NUMBER_LIFE_MILLIS }.keys.toSet()
            if (old.isEmpty()) continue
            closedJoins.update { it + old }
            numberShownAt.update { it - old }
            mutable.update { it.copy(joinApprovals = it.joinApprovals.open()) }
        }
    }

    private suspend fun pair(attempt: ServerIntent.Pair) {
        pendingPair = null
        mutable.update { it.copy(waitingApproval = false) }
        // Kept in memory only, for the device that made the link to recognize this one's keys.
        confirming?.useLinkSecret(attempt.linkSecret)
        val paired =
            sync.pair(
                attempt.connection,
                attempt.code,
                attempt.deviceName,
                attempt.linkGuest,
                attempt.sessionOnly,
            )
        if (!paired) {
            pendingPair = attempt
            mutable.update { it.copy(waitingApproval = true) }
        } else expectConfirmation()
    }

    /**
     * Only a user action marks the screen busy and clears the previous error up front. The
     * periodic synchronization must not: every control is disabled while busy, so doing it on a
     * timer makes the whole screen flicker, and a standing error would blink on every retry.
     */
    private suspend fun protect(userIntent: Boolean = true, block: suspend () -> Unit) {
        if (userIntent) mutable.update { it.copy(busy = true, error = null) }
        try {
            block()
            if (!userIntent) mutable.update { it.copy(error = null) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            refresh()
            mutable.update {
                it.copy(
                    error =
                        if (failure is SyncFailure) failure.message else UNAVAILABLE
                )
            }
        } finally {
            if (userIntent) mutable.update { it.copy(busy = false) }
        }
    }

    private val hostGate = Mutex()

    private suspend fun localHost(action: HostAction) {
        val execute = manageHost ?: return
        val status = state.value.status
        val account = status.account ?: return
        if (status.locked || !hostGate.tryLock()) return
        try {
            if (action != HostAction.STATUS) mutable.update { it.copy(hostBusy = true) }
            val result = execute(account.connection, action)
            mutable.update {
                if (it.status.account != account || it.status.locked) it
                else it.copy(host = result?.first, hostMessage = result?.second ?: it.hostMessage)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutable.update { it.copy(hostMessage = "Operation failed. Check local Docker access and server status.") }
        } finally {
            mutable.update { it.copy(hostBusy = false) }
            hostGate.unlock()
        }
    }

    suspend fun handle(intent: ServerIntent) {
        if (intent is ServerIntent.ManageHost) return localHost(intent.action)
        if (intent == ServerIntent.PollServer || intent == ServerIntent.PollDevices) {
            if (intent == ServerIntent.PollServer) localHost(HostAction.STATUS)
            // Keep one pending poll behind a slow sync. Subsequent ticks must not queue up.
            if (!presencePoll.tryLock()) return
            try {
                gate.withLock {
                    val status = state.value.status
                    if (status.connected && !status.reconnecting && !status.locked) {
                        try {
                            loadDevices()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // loadDevices clears stale presence and trust. Retry on the next poll.
                        }
                    }
                }
            } finally {
                presencePoll.unlock()
            }
            return
        }
        if (intent == ServerIntent.FindServers) findServers() else handleLocked(intent)
    }

    private suspend fun handleLocked(intent: ServerIntent) = gate.withLock {
        protect {
            when (intent) {
                ServerIntent.FindServers, ServerIntent.PollServer, ServerIntent.PollDevices, is ServerIntent.ManageHost -> Unit
                ServerIntent.DismissJoinWarning -> {
                    mutable.update { it.copy(joinWarning = null) }
                    return@protect
                }
                is ServerIntent.StartJoin -> startJoin(intent)
                ServerIntent.CancelJoin -> {
                    joining?.cancelJoin()
                    mutable.update { it.copy(join = null) }
                }
                is ServerIntent.ShowJoinNumber -> {
                    val joining = joining ?: return@protect
                    try {
                        joining.answerJoin(intent.id)
                    } finally {
                        // Also after a refusal: what is open may have changed.
                        listJoins(joining)
                    }
                }
                is ServerIntent.AllowJoin -> {
                    val joining = joining ?: return@protect
                    joining.allowJoin(intent.id)
                    expectConfirmation()
                    listJoins(joining)
                    loadDevices()
                }
                is ServerIntent.DeclineJoin -> {
                    val joining = joining ?: return@protect
                    // Declined here is gone here, also when the server does not take the decline
                    // or keeps listing the request: the dialog must not be kept open from outside.
                    closedJoins.update { it + intent.id }
                    mutable.update { it.copy(joinApprovals = it.joinApprovals.open()) }
                    joining.declineJoin(intent.id)
                    listJoins(joining)
                }
                is ServerIntent.Pair -> pair(intent)
                is ServerIntent.PairWithLink -> {
                    val link = PairingLink.parse(intent.link)
                    pair(
                        ServerIntent.Pair(
                            link.connection.copy(allowLoopbackHttp = intent.allowHttp),
                            link.code,
                            intent.deviceName,
                            intent.linkGuest,
                            intent.sessionOnly,
                            link.secret,
                        )
                    )
                }
                ServerIntent.CompareNumber -> {
                    val confirming = confirming ?: throw SyncFailure("Confirming devices is unavailable here.")
                    val progress = confirming.startKeyComparison()
                    joinExpiresAt = progress.expiresAt
                    mutable.update { it.copy(join = JoinView(JoinStage.WAITING)) }
                }
                is ServerIntent.AnswerKeyCheck -> {
                    confirming?.answerKeyCheck(intent.same)
                    expectConfirmation()
                    if (sync.status().connected) loadDevices()
                }
                ServerIntent.CancelPairing -> {
                    pendingPair = null
                    mutable.update { it.copy(waitingApproval = false) }
                }
                is ServerIntent.Decline -> {
                    // The device the link was for is turned away; its secret part goes too.
                    confirming?.dropLinkSecret()
                    declined += intent.id
                    mutable.update {
                        it.copy(status = it.status.copy(requests = it.status.requests.undeclined()))
                    }
                    return@protect
                }
                is ServerIntent.LoadPaused -> sync.loadPausedTimers(intent.more)
                is ServerIntent.FinishTimer -> sync.finishTimer(intent.id)
                is ServerIntent.ResumeTimer -> sync.resumeTimer(intent.id)
                ServerIntent.TakeTimer -> sync.takeTimer()
                is ServerIntent.ReviewTime -> sync.reviewTime(intent.id)
                ServerIntent.RecoverSnapshot -> sync.rebootstrap()
                is ServerIntent.SetVpnRoute -> {
                    val connection = sync.status().account?.connection ?: return@protect
                    val save = setVpnRoute ?: return@protect
                    save(connection, intent.address.trim())
                    if (!sync.status().connected && sync.status().autoConnect) sync.reconnect()
                }
                ServerIntent.SyncNow -> {
                    if (!sync.status().connected) sync.reconnect()
                    sync.synchronize()
                }
                ServerIntent.Disconnect -> {
                    sync.disconnect()
                    mutable.update { it.copy(pairingLink = null) }
                }
                ServerIntent.CreateCode -> {
                    val code = sync.createPairing()
                    val connection =
                        sync.status().account?.connection
                            ?: throw SyncFailure("Connect this workspace before adding a device.")
                    // The secret part stays out of every request; the device that pastes the
                    // link and this one use it to recognize each other's keys (ADR-042).
                    val link = PairingLink(connection, code, confirming?.newLinkSecret()).encode()
                    expectConfirmation()
                    linkExpiresAt = now() + LINK_LIFE_MILLIS
                    declined.clear()
                    mutable.update {
                        it.copy(
                            pairingLink = link,
                            pairingSecondsLeft = (LINK_LIFE_MILLIS / 1000).toInt(),
                        )
                    }
                }
                ServerIntent.HideCode -> {
                    // A link taken off the screen before a device was approved is given up whole.
                    // After approval the link is gone already and its secret part is still owed.
                    if (state.value.pairingLink != null) confirming?.dropLinkSecret()
                    mutable.update { it.copy(pairingLink = null) }
                }
                ServerIntent.RefreshDevices -> {
                    loadDevices()
                    return@protect
                }
                is ServerIntent.Confirm -> {
                    sync.confirmPairing(intent.id)
                    expectConfirmation()
                    // The link has done its job; the joining device finishes by itself.
                    mutable.update { it.copy(pairingLink = null) }
                    loadDevices()
                }
                is ServerIntent.Revoke -> {
                    sync.revokeDevice(intent.id)
                    if (sync.status().connected) loadDevices()
                }
                is ServerIntent.Resolve -> {
                    sync.resolve(intent.id, intent.keepLocal)
                }
            }
            refresh()
        }
    }

    private companion object {
        const val LINK_LIFE_MILLIS = 300_000L
        const val REQUEST_POLL_MILLIS = 2_000L
        const val JOIN_WATCH_MILLIS = 5_000L
        const val BROWSE_MILLIS = 3_000L
        const val EXPIRY_GRACE_MILLIS = 30_000L
        const val CONFIRM_FOLLOW_MILLIS = 120_000L
        const val NUMBER_LIFE_MILLIS = 180_000L
        const val UNAVAILABLE =
            "Server unavailable or request rejected. Local work is preserved. Check the connection or re-pair if this device was revoked."
    }
}
