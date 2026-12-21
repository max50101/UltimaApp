package app.ultima.domain

enum class ReminderStatus { PENDING, DISPATCHING, SUBMITTED, FAILED, UNCERTAIN, CANCELLED }
data class Reminder(
    val id: String, val taskId: String, val title: String, val dueAt: Long,
    val localDateTime: String, val zoneId: String, val occurrenceId: String,
    val status: ReminderStatus, val revision: Long, val attempts: Long,
    val targetDeviceId: String? = null, val deliversHere: Boolean = true, val canCancel: Boolean = true,
)
data class ResolvedReminderTime(val epochMillis: Long, val localDateTime: String, val zoneId: String, val notice: String? = null)
interface ReminderCalendar {
    val defaultZone: String
    fun inputAt(epochMillis: Long): String
    fun display(epochMillis: Long): String
    fun resolve(localDateTime: String, zoneId: String): ResolvedReminderTime
}
data class NotificationAvailability(val available: Boolean, val message: String)
data class NotificationSubmission(val accepted: Boolean, val message: String)
interface DesktopNotifications {
    suspend fun projectActivity(message: String): NotificationSubmission =
        NotificationSubmission(false, "Project notifications unavailable.")
    suspend fun connection(device: String): NotificationSubmission =
        NotificationSubmission(false, "Connection notifications unavailable.")
    suspend fun availability(): NotificationAvailability
    suspend fun submit(reminder: Reminder): NotificationSubmission
}
class ReminderFailure(message: String) : Exception(message)
interface ReminderRepository {
    suspend fun reminders(limit: Long = 100): List<Reminder>
    suspend fun schedule(taskId: String, title: String, time: ResolvedReminderTime, nowMillis: Long, targetDeviceId: String? = null)
    suspend fun cancel(id: String, expectedRevision: Long)
    suspend fun retry(id: String, expectedRevision: Long)
    suspend fun recoverInterrupted()
    suspend fun claimDue(nowMillis: Long): List<Reminder>
    suspend fun complete(id: String, expectedRevision: Long, submission: NotificationSubmission)
}
