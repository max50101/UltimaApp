package app.ultima.presentation

import app.ultima.domain.*
import kotlin.random.Random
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
) {
    private val mutable = MutableStateFlow(ServerState(defaultDeviceName = deviceName))
    val state = mutable.asStateFlow()
    private val gate = Mutex()
    private var observedVersion = -1L
    private var pendingPair: ServerIntent.Pair? = null
    private var linkExpiresAt = 0L
    private val declined = mutableSetOf<String>()

    private fun List<PairRequest>.undeclined() = filterNot { it.id in declined }

    private suspend fun loadDevices() {
        val (devices, requests) = sync.devices()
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
                lastSyncLabel = label,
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
                    failures = 0
                }
                if (state.value.error != null) failures = (failures + 1).coerceAtMost(5)
            }
            delay((5_000L shl failures) + Random.nextLong(1000))
        }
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

    private suspend fun pair(attempt: ServerIntent.Pair) {
        pendingPair = null
        mutable.update { it.copy(waitingApproval = false) }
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
        }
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

    suspend fun handle(intent: ServerIntent) = gate.withLock {
        protect {
            when (intent) {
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
                        )
                    )
                }
                ServerIntent.CancelPairing -> {
                    pendingPair = null
                    mutable.update { it.copy(waitingApproval = false) }
                }
                is ServerIntent.Decline -> {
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
                ServerIntent.SyncNow -> {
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
                    val link = PairingLink(connection, code).encode()
                    linkExpiresAt = now() + LINK_LIFE_MILLIS
                    declined.clear()
                    mutable.update {
                        it.copy(
                            pairingLink = link,
                            pairingSecondsLeft = (LINK_LIFE_MILLIS / 1000).toInt(),
                        )
                    }
                }
                ServerIntent.HideCode -> mutable.update { it.copy(pairingLink = null) }
                ServerIntent.RefreshDevices -> {
                    loadDevices()
                    return@protect
                }
                is ServerIntent.Confirm -> {
                    sync.confirmPairing(intent.id)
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
        const val UNAVAILABLE =
            "Server unavailable or request rejected. Local work is preserved. Check the connection or re-pair if this device was revoked."
    }
}
