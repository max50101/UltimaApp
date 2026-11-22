package app.ultima.presentation

import app.ultima.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Evaluates local task snapshots after sync; no server request is needed for time release. */
class FocusPresenter(
    private val repository: FocusRepository,
    private val tasks: TaskRepository,
    private val calendar: FocusCalendar,
    private val enforcer: FocusEnforcer,
    private val sharing: FocusSharing? = null,
    private val now: () -> Long,
) {
    private val mutable = MutableStateFlow(FocusState())
    val state = mutable.asStateFlow()
    private val gate = Mutex()
    var lastFailure: Throwable? = null
        private set

    suspend fun recover() = gate.withLock { enforcer.release() }

    suspend fun close() = gate.withLock { enforcer.release() }

    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            gate.withLock { protect(userIntent = false) { refresh() } }
            delay(1000)
        }
    }

    private suspend fun refresh() {
        val policy = repository.load() ?: FocusPolicy(zoneId = calendar.defaultZone)
        val currentTasks = tasks.tasks()
        val timestamp = now()
        val day = calendar.day(timestamp, policy.releaseTime, policy.zoneId)
        val decision = evaluateFocus(policy, currentTasks, timestamp, day)
        val capability = enforcer.capability()
        val enforcement =
            if (decision.block && capability.available) enforcer.apply(policy.appIds)
            else {
                enforcer.release()
                FocusEnforcement(
                    capability.available,
                    0,
                    if (decision.block) capability.message else decision.reason,
                )
            }
        // Recorded once per close: the adapter reports closedNow only when the application is gone.
        if (enforcement.closedNow) repository.record("APP_CLOSED", timestamp)
        val shared = sharing?.status() ?: FocusSharingState()
        mutable.update {
            it.copy(
                lastClosed =
                    if (enforcement.closedNow) calendar.clock(timestamp, policy.zoneId)
                    else it.lastClosed,
                policy = policy,
                tasks = currentTasks,
                day = day,
                decision = decision,
                capability = capability,
                enforcement = enforcement,
                loading = false,
                error = null,
                sharing = shared,
            )
        }
    }

    suspend fun handle(intent: FocusIntent) = gate.withLock {
        protect {
            val policy = repository.load() ?: FocusPolicy(zoneId = calendar.defaultZone)
            val timestamp = now()
            when (intent) {
                is FocusIntent.Save -> {
                    if (policy.enabled)
                        throw FocusFailure(
                            "Disable focus before editing its task set and conditions."
                        )
                    val next = intent.policy.copy(enabled = false, overrideDay = null).validated()
                    calendar.day(timestamp, next.releaseTime, next.zoneId)
                    repository.save(next, intent.policy.revision, "SETTINGS_SAVED", timestamp)
                }
                FocusIntent.Activate -> {
                    policy.validated()
                    if (!enforcer.capability().available)
                        throw FocusFailure("Protection is unavailable on this configuration.")
                    if (enforcer.gameRunning(policy.appIds))
                        throw FocusFailure(
                            "A game started from Steam is running. Close the game, then activate focus."
                        )
                    val present = tasks.tasks().map { it.id }.toSet()
                    if (policy.tasksEnabled && !present.containsAll(policy.taskIds))
                        throw FocusFailure(
                            "Selected tasks are missing. Update the selection before activating."
                        )
                    repository.save(
                        policy.copy(enabled = true, overrideDay = null),
                        policy.revision,
                        "ACTIVATED",
                        timestamp,
                    )
                }
                FocusIntent.OverrideToday ->
                    repository.save(
                        policy.copy(
                            overrideDay =
                                calendar.day(timestamp, policy.releaseTime, policy.zoneId).key
                        ),
                        policy.revision,
                        "OVERRIDE_TODAY",
                        timestamp,
                    )
                FocusIntent.Disable ->
                    repository.save(
                        policy.copy(enabled = false),
                        policy.revision,
                        "DISABLED",
                        timestamp,
                    )
                is FocusIntent.RemoveTask -> {
                    if (intent.id !in policy.taskIds || policy.taskIds.size <= 1)
                        throw FocusFailure(
                            "Keep at least one selected task, or disable focus to change the condition."
                        )
                    repository.save(
                        policy.copy(taskIds = policy.taskIds - intent.id),
                        policy.revision,
                        "TASK_REMOVED:${intent.id}",
                        timestamp,
                    )
                }
                is FocusIntent.Publish ->
                    (sharing ?: throw FocusFailure("Focus sharing is unavailable in this runtime."))
                        .publish(intent.localRevision, timestamp)
                is FocusIntent.Import ->
                    (sharing ?: throw FocusFailure("Focus sharing is unavailable in this runtime."))
                        .importRule(
                            intent.id,
                            intent.sharedRevision,
                            intent.localRevision,
                            timestamp,
                        )
                FocusIntent.RetryHistory ->
                    (sharing ?: throw FocusFailure("Focus sharing is unavailable in this runtime."))
                        .retryHistory()
                FocusIntent.Reload -> enforcer.refreshCapability()
            }
            refresh()
        }
    }

    /** Only user intents mark the screen busy; the periodic refresh must not disable controls. */
    private suspend fun protect(userIntent: Boolean = true, block: suspend () -> Unit) {
        if (userIntent) mutable.update { it.copy(busy = true) }
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            lastFailure = failure
            try {
                enforcer.release()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            mutable.update {
                it.copy(
                    loading = false,
                    error =
                        if (failure is FocusFailure) failure.message
                        else
                            "Focus is unavailable. Existing settings are retained; retry recovery.",
                    enforcement =
                        FocusEnforcement(
                            false,
                            0,
                            "Protection unavailable; recovery may be required.",
                        ),
                )
            }
        } finally {
            if (userIntent) mutable.update { it.copy(busy = false) }
        }
    }
}
