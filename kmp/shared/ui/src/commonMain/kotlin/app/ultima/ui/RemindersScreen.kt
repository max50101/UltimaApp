package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RemindersScreen(state: ActivityState, onIntent: (ActivityIntent) -> Unit) {
    ScreenSurface {
        LazyColumn(
            Modifier.fillMaxSize().testTag("reminders"),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            contentPadding = PaddingValues(28.dp),
        ) {
            item {
                ScreenHeading("Reminders", "Keep your next commitments in view.")
            }
            item {
                ScreenMetrics(
                    listOf(
                        "Pending" to
                            state.reminders
                                .count { it.status == ReminderStatus.PENDING }
                                .toString(),
                        "Need attention" to
                            state.reminders
                                .count {
                                    it.status in
                                        setOf(ReminderStatus.FAILED, ReminderStatus.UNCERTAIN)
                                }
                                .toString(),
                        "Notifications" to
                            if (state.notifications.available) "Available" else "Unavailable",
                    )
                )
            }
            item {
                ScreenSection("Desktop delivery") {
                    Text(
                        "Ultima must be running in your desktop session to submit alerts. Missed reminders are reconciled when it opens."
                    )
                    Text(
                        state.notifications.message,
                        color =
                            if (state.notifications.available) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.error,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AppButton(
                            onClick = {
                                onIntent(ActivityIntent.Navigate(WorkspaceDestination.TASKS))
                            }
                        ) {
                            Text("Choose a task to set a reminder")
                        }
                        TextButton(
                            onClick = { onIntent(ActivityIntent.Reload) },
                            enabled = !state.busy,
                        ) {
                            Text("Check notifications")
                        }
                    }
                    state.message?.let {
                        Text(
                            it,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
            item { Text("Your reminders", style = MaterialTheme.typography.titleLarge) }
            if (state.reminders.isEmpty())
                item {
                    ScreenSection {
                        Text(
                            "No reminders yet. Open a task’s Actions menu and choose Set reminder."
                        )
                    }
                }
            items(state.reminders, key = Reminder::id) { reminder ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(reminder.title, style = MaterialTheme.typography.titleMedium)
                        Text("${reminder.localDateTime} · ${reminder.zoneId}")
                        Text(
                            when (reminder.status) {
                                ReminderStatus.PENDING ->
                                    if (!reminder.deliversHere)
                                        "For another device; scheduling and delivery update after sync"
                                    else if (state.notifications.available) "Scheduled locally"
                                    else "Saved locally — desktop delivery unavailable"
                                ReminderStatus.DISPATCHING -> "Submitting to desktop…"
                                ReminderStatus.SUBMITTED ->
                                    if (reminder.deliversHere)
                                        "Submitted to desktop; system settings may silence the alert"
                                    else
                                        "Recipient submitted the alert; its system settings may still silence it"
                                ReminderStatus.FAILED ->
                                    "Submission failed. Check notification settings, then retry."
                                ReminderStatus.UNCERTAIN ->
                                    "Delivery uncertain after interruption. Retrying may show the alert twice."
                                ReminderStatus.CANCELLED ->
                                    if (reminder.deliversHere) "Cancelled locally"
                                    else
                                        "Cancellation requested; an offline recipient may already be delivering"
                            }
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (
                                reminder.status in
                                    setOf(
                                        ReminderStatus.PENDING,
                                        ReminderStatus.FAILED,
                                        ReminderStatus.UNCERTAIN,
                                    )
                            ) {
                                TextButton(
                                    onClick = {
                                        onIntent(ActivityIntent.CancelReminder(reminder.id))
                                    },
                                    enabled = !state.busy && reminder.canCancel,
                                ) {
                                    Text("Cancel reminder")
                                }
                            }
                            if (
                                reminder.status in
                                    setOf(ReminderStatus.FAILED, ReminderStatus.UNCERTAIN)
                            ) {
                                TextButton(
                                    onClick = {
                                        onIntent(ActivityIntent.RetryReminder(reminder.id))
                                    },
                                    enabled = !state.busy && reminder.deliversHere,
                                ) {
                                    Text(
                                        if (reminder.status == ReminderStatus.UNCERTAIN)
                                            "Retry (may repeat)"
                                        else "Retry reminder"
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (state.reminders.size.toLong() >= state.reminderLimit)
                item {
                    TextButton(
                        onClick = { onIntent(ActivityIntent.MoreReminders) },
                        enabled = !state.busy,
                    ) {
                        Text("Load more reminders")
                    }
                }
        }
    }
}
