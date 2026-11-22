package app.ultima.presentation

import app.ultima.domain.*

enum class WorkspaceDestination {
    TODAY,
    TASKS,
    TIME,
    REMINDERS,
    SERVER,
    FOCUS,
    INBOX,
    TERMINALS,
    SETTINGS;

    /** Tasks is the home of the workspace and Settings is where a hidden feature is restored. */
    val canHide: Boolean
        get() = this != TASKS && this != SETTINGS
}

data class ReminderEditor(
    val taskId: String,
    val title: String,
    val localDateTime: String,
    val zoneId: String,
    val resolved: ResolvedReminderTime? = null,
    val targetDeviceId: String? = null,
)

data class SessionRow(val session: TrackedSession, val startedLabel: String)

data class ActivityState(
    val time: TimeOverview = TimeOverview(),
    val history: List<SessionRow> = emptyList(),
    val reminders: List<Reminder> = emptyList(),
    val loading: Boolean = true,
    val busy: Boolean = false,
    val historyLimit: Long = 100,
    val reminderLimit: Long = 100,
    val destination: WorkspaceDestination = WorkspaceDestination.TASKS,
    val standaloneLabel: String = "",
    val reminderEditor: ReminderEditor? = null,
    val completionPrompt: TrackedSession? = null,
    val notifications: NotificationAvailability =
        NotificationAvailability(false, "Checking desktop notifications…"),
    val startup: LoginStartupState =
        LoginStartupState(false, false, "Open at login is available in the installed app."),
    val message: String? = null,
    val error: String? = null,
    val runtimeError: String? = null,
    /** Destinations this device hides from its menu; their data and background work continue. */
    val hidden: Set<WorkspaceDestination> = emptySet(),
)

sealed interface ActivityIntent {
    data class Navigate(val destination: WorkspaceDestination) : ActivityIntent

    data class ActivityLabel(val value: String) : ActivityIntent

    data class Start(val taskId: String?, val label: String) : ActivityIntent

    data class Pause(val id: String) : ActivityIntent

    data class Resume(val id: String) : ActivityIntent

    data class Stop(val id: String) : ActivityIntent

    data class NewReminder(val task: Task) : ActivityIntent

    data class ReminderDraft(val editor: ReminderEditor) : ActivityIntent

    data object SaveReminder : ActivityIntent

    data object CloseReminder : ActivityIntent

    data class CancelReminder(val id: String) : ActivityIntent

    data class RetryReminder(val id: String) : ActivityIntent

    data object MoreHistory : ActivityIntent

    data object MoreReminders : ActivityIntent

    data object Reload : ActivityIntent

    data object KeepTimer : ActivityIntent

    data object StopCompletedTimer : ActivityIntent

    data class OpenAtLogin(val enabled: Boolean) : ActivityIntent

    data class ShowFeature(val destination: WorkspaceDestination, val visible: Boolean) :
        ActivityIntent

    data object ShowAllFeatures : ActivityIntent
}
