package app.ultima.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
                ScreenHeading(
                    "Reminders",
                    "Keep your next commitments in view.",
                    eyebrow = "RIGHT ON TIME",
                )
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
                ScreenSection(
                    "Desktop delivery",
                    action = {
                        if (state.notifications.available)
                            ScreenBadge("Available", BadgeTone.GREEN)
                        else ScreenBadge("Unavailable", BadgeTone.AMBER)
                    },
                ) {
                    ScreenNote(
                        "Ultima must be running in your desktop session to submit alerts. Missed reminders are reconciled when it opens."
                    )
                    if (state.notifications.available) ScreenNote(state.notifications.message)
                    else ScreenCallout(state.notifications.message)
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
                        ScreenNote(
                            "No reminders yet. Open a task’s Actions menu and choose Set reminder."
                        )
                    }
                }
            items(state.reminders, key = Reminder::id) { reminder ->
                ScreenSection {
                    // The design's timeline row: a coloured line, what and when, the state on the right.
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.width(3.dp)
                                .fillMaxHeight()
                                .background(Color(0xFFD3DCF6), RoundedCornerShape(3.dp))
                        )
                        Column(Modifier.weight(1f)) {
                            Text(reminder.title, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${reminder.localDateTime} · ${reminder.zoneId}",
                                style = MaterialTheme.typography.bodySmall,
                                color = WorkspaceStyle.muted,
                            )
                        }
                        when (reminder.status) {
                            ReminderStatus.PENDING ->
                                if (!reminder.deliversHere) ScreenBadge("Other device")
                                else if (state.notifications.available)
                                    ScreenBadge("Scheduled", BadgeTone.BLUE)
                                else ScreenBadge("No alert", BadgeTone.AMBER)
                            ReminderStatus.DISPATCHING -> ScreenBadge("Sending", BadgeTone.BLUE)
                            ReminderStatus.SUBMITTED -> ScreenBadge("Shown", BadgeTone.GREEN)
                            ReminderStatus.FAILED,
                            ReminderStatus.UNCERTAIN -> ScreenBadge("Attention", BadgeTone.AMBER)
                            ReminderStatus.CANCELLED -> ScreenBadge("Ended")
                        }
                    }
                    run {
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
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = WorkspaceStyle.muted,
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
