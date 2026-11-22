package app.ultima.presentation

import app.ultima.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ActivityPresenter(
    private val time: TrackTime,
    private val reminders: ReminderRepository,
    private val clock: TimerClock,
    private val calendar: ReminderCalendar,
    private val notifications: DesktopNotifications,
    private val startup: LoginStartup? = null,
    private val features: FeatureVisibility? = null,
) {
    private val mutableState =
        MutableStateFlow(startup?.let { ActivityState(startup = it.state()) } ?: ActivityState())
    val state = mutableState.asStateFlow()
    private val gate = Mutex()
    private val monitor = ActivityMonitor(time, reminders, clock, calendar, notifications)
    var lastFailure: Throwable? = null
        private set

    /** The composition root owns this coroutine and cancels it before closing the database. */
    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            gate.withLock {
                try {
                    refresh(processDue = true)
                    mutableState.update { it.copy(runtimeError = null) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    lastFailure = failure
                    monitor.requireRecovery()
                    mutableState.update {
                        it.copy(
                            loading = false,
                            runtimeError =
                                "Could not refresh local time/reminders. Your records are preserved; retrying.",
                        )
                    }
                }
            }
            delay(1000)
        }
    }

    private var featuresLoaded = false

    private suspend fun loadFeatures() {
        val names = features?.hidden().orEmpty()
        val hidden = WorkspaceDestination.entries.filter { it.canHide && it.name in names }.toSet()
        mutableState.update {
            it.copy(
                hidden = hidden,
                // Opening a hidden destination leads to Settings, where it can be shown again.
                destination =
                    if (it.destination in hidden) WorkspaceDestination.SETTINGS else it.destination,
            )
        }
        featuresLoaded = true
    }

    private suspend fun refresh(processDue: Boolean) {
        if (!featuresLoaded) loadFeatures()
        val snapshot =
            monitor.refresh(state.value, processDue) { availability ->
                mutableState.update { it.copy(notifications = availability) }
            }
        mutableState.update {
            it.copy(
                time = snapshot.time,
                history = snapshot.history,
                reminders = snapshot.reminders,
                loading = false,
            )
        }
    }

    private fun preview(editor: ReminderEditor): ReminderEditor =
        try {
            editor.copy(resolved = calendar.resolve(editor.localDateTime, editor.zoneId))
        } catch (_: ReminderFailure) {
            editor.copy(resolved = null)
        }

    private fun session(id: String): TrackedSession =
        state.value.time.sessions.firstOrNull { it.id == id }
            ?: throw TimeFailure("The timer changed. Reload before trying again.")

    private fun reminder(id: String): Reminder =
        state.value.reminders.firstOrNull { it.id == id }
            ?: throw ReminderFailure("The reminder changed. Reload before trying again.")

    fun taskChanged(before: Task?, after: Task?) {
        val running = state.value.time.running
        if (completionNeedsTimerChoice(before, after, running))
            mutableState.update { it.copy(completionPrompt = running) }
    }

    suspend fun handle(intent: ActivityIntent) {
        when (intent) {
            is ActivityIntent.Navigate -> {
                mutableState.update {
                    it.copy(
                        destination =
                            if (intent.destination in it.hidden) WorkspaceDestination.SETTINGS
                            else intent.destination
                    )
                }
                return
            }
            is ActivityIntent.ActivityLabel -> {
                mutableState.update { it.copy(standaloneLabel = intent.value) }
                return
            }
            is ActivityIntent.ReminderDraft -> {
                mutableState.update { it.copy(reminderEditor = preview(intent.editor)) }
                return
            }
            ActivityIntent.CloseReminder -> {
                if (!state.value.busy)
                    mutableState.update { it.copy(reminderEditor = null, error = null) }
                return
            }
            ActivityIntent.KeepTimer -> {
                mutableState.update { it.copy(completionPrompt = null) }
                return
            }
            else -> Unit
        }
        if (state.value.busy) return
        gate.withLock {
            mutableState.update { it.copy(busy = true, error = null) }
            try {
                when (intent) {
                    is ActivityIntent.Start -> {
                        time.start(intent.taskId, intent.label)
                        mutableState.update {
                            it.copy(standaloneLabel = "", message = "Timer started locally.")
                        }
                    }
                    is ActivityIntent.Pause -> time.pause(session(intent.id))
                    is ActivityIntent.Resume -> time.resume(session(intent.id))
                    is ActivityIntent.Stop -> time.stop(session(intent.id))
                    is ActivityIntent.NewReminder -> {
                        val now = clock.now()
                        mutableState.update {
                            it.copy(
                                reminderEditor =
                                    preview(
                                        ReminderEditor(
                                            intent.task.id,
                                            intent.task.draft.title,
                                            calendar.inputAt(now.wallMillis + 3600_000),
                                            calendar.defaultZone,
                                        )
                                    )
                            )
                        }
                    }
                    ActivityIntent.SaveReminder -> {
                        val editor = state.value.reminderEditor ?: return@withLock
                        val resolved = calendar.resolve(editor.localDateTime, editor.zoneId)
                        reminders.schedule(
                            editor.taskId,
                            editor.title,
                            resolved,
                            clock.now().wallMillis,
                            editor.targetDeviceId,
                        )
                        mutableState.update {
                            it.copy(
                                reminderEditor = null,
                                destination = WorkspaceDestination.REMINDERS,
                                message =
                                    if (it.notifications.available) "Reminder saved locally."
                                    else
                                        "Reminder saved locally; desktop delivery is unavailable. Check notification settings.",
                            )
                        }
                    }
                    is ActivityIntent.CancelReminder -> {
                        val reminder = reminder(intent.id)
                        reminders.cancel(reminder.id, reminder.revision)
                    }
                    is ActivityIntent.RetryReminder -> {
                        val reminder = reminder(intent.id)
                        reminders.retry(reminder.id, reminder.revision)
                    }
                    ActivityIntent.StopCompletedTimer -> {
                        val chosen = state.value.completionPrompt ?: return@withLock
                        time.stop(session(chosen.id))
                        mutableState.update { it.copy(completionPrompt = null) }
                    }
                    ActivityIntent.MoreHistory ->
                        mutableState.update { it.copy(historyLimit = it.historyLimit + 100) }
                    ActivityIntent.MoreReminders ->
                        mutableState.update { it.copy(reminderLimit = it.reminderLimit + 100) }
                    ActivityIntent.Reload -> {
                        monitor.reset()
                    }
                    is ActivityIntent.OpenAtLogin ->
                        startup?.let { port ->
                            val next = port.set(intent.enabled)
                            mutableState.update { it.copy(startup = next) }
                        }
                    is ActivityIntent.ShowFeature ->
                        if (intent.destination.canHide) {
                            features?.setHidden(intent.destination.name, !intent.visible)
                            loadFeatures()
                        }
                    ActivityIntent.ShowAllFeatures -> {
                        features?.showAll()
                        loadFeatures()
                    }
                }
                refresh(processDue = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                lastFailure = failure
                mutableState.update {
                    it.copy(
                        error =
                            when (failure) {
                                is TimeFailure,
                                is ReminderFailure -> failure.message
                                else ->
                                    "Could not save this change. Your records and input are preserved. Retry."
                            }
                    )
                }
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }
}

fun formatElapsed(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return "${seconds / 3600}:${(seconds / 60 % 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"
}
