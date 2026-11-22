package app.ultima.presentation

import app.ultima.domain.*

internal data class LocalActivitySnapshot(
    val time: TimeOverview,
    val history: List<SessionRow>,
    val reminders: List<Reminder>,
)

/** Runs inside the presenter's mutex; owns periodic recovery, checkpoints and native delivery. */
internal class ActivityMonitor(
    private val time: TrackTime,
    private val reminders: ReminderRepository,
    private val clock: TimerClock,
    private val calendar: ReminderCalendar,
    private val notifications: DesktopNotifications,
) {
    private var recoverNeeded = true
    private var tick = 0

    fun requireRecovery() {
        recoverNeeded = true
    }

    fun reset() {
        tick = 0
        recoverNeeded = true
    }

    suspend fun refresh(
        state: ActivityState,
        processDue: Boolean,
        publishAvailability: (NotificationAvailability) -> Unit,
    ): LocalActivitySnapshot {
        if (recoverNeeded) {
            reminders.recoverInterrupted()
            time.checkpoint()
            recoverNeeded = false
        } else if (tick % 15 == 0) time.checkpoint()
        val availability =
            if (tick % 10 == 0) notifications.availability().also(publishAvailability)
            else state.notifications
        if (processDue && availability.available) {
            for (reminder in reminders.claimDue(clock.now().wallMillis)) {
                // The claim transaction finishes before native submission begins.
                val result = notifications.submit(reminder)
                reminders.complete(reminder.id, reminder.revision, result)
            }
        }
        val overview = time.overview(state.historyLimit)
        val storedReminders = reminders.reminders(state.reminderLimit)
        tick++
        return LocalActivitySnapshot(
            overview,
            overview.sessions.map { SessionRow(it, calendar.display(it.startedAt)) },
            storedReminders,
        )
    }
}
