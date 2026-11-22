package app.ultima.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

/** The prototype's overview uses real workspace snapshots; no preview totals or fake devices. */
@Composable
internal fun TodayScreen(
    board: TaskBoardState,
    activity: ActivityState,
    onBoard: (BoardIntent) -> Unit,
    onActivity: (ActivityIntent) -> Unit,
) {
    ScreenSurface {
        LazyColumn(
            Modifier.fillMaxSize().testTag("today-screen"),
            contentPadding = PaddingValues(32.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            item {
                ScreenHeading(
                    "A little progress, every day",
                    "A fresh start. Make room for the important things.",
                )
            }
            item {
                Surface(shape = RoundedCornerShape(20.dp)) {
                    Column(
                        Modifier.fillMaxWidth()
                            .background(
                                Brush.horizontalGradient(
                                    listOf(Color(0xFFEAF1FF), Color(0xFFF3EEFB))
                                )
                            )
                            .padding(28.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            "CURRENT SESSION · THIS DEVICE",
                            style = MaterialTheme.typography.labelSmall,
                            color = WorkspaceStyle.accent,
                        )
                        Text(
                            activity.time.current?.activity ?: "Your next focused session",
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            "One task, a little less noise. Your timer follows you across the workspace.",
                            color = WorkspaceStyle.muted,
                        )
                        Text(
                            activity.time.current?.let { formatElapsed(it.elapsedMillis) }
                                ?: "Ready when you are",
                            style = MaterialTheme.typography.headlineLarge,
                        )
                        if (WorkspaceDestination.TIME !in activity.hidden)
                            AppButton(
                                onClick = {
                                    onActivity(ActivityIntent.Navigate(WorkspaceDestination.TIME))
                                }
                            ) {
                                Text("Open time tracking")
                            }
                    }
                }
            }
            item {
                ScreenMetrics(
                    listOf(
                        "To move forward" to board.tasks.count { !it.completed }.toString(),
                        "Completed tasks" to board.tasks.count { it.completed }.toString(),
                        "Pending reminders" to
                            activity.reminders
                                .count { it.status == ReminderStatus.PENDING }
                                .toString(),
                    )
                )
            }
            item {
                ScreenDashboardColumns(
                    first = {
                        ScreenSection("Up next") {
                            val next = board.tasks.filter { !it.completed }.take(5)
                            if (next.isEmpty())
                                Text(
                                    "Your next task starts here. Add one to your board.",
                                    color = WorkspaceStyle.muted,
                                )
                            next.forEach { task ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Checkbox(
                                        checked = false,
                                        onCheckedChange = {
                                            onBoard(BoardIntent.Move(task.id, TaskStatus.DONE))
                                        },
                                        enabled = !board.busy,
                                        modifier =
                                            Modifier.semantics {
                                                contentDescription = "Complete ${task.draft.title}"
                                            },
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            task.draft.title,
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        Text(
                                            task.draft.area.ifBlank { "Task" },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WorkspaceStyle.muted,
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            onActivity(
                                                ActivityIntent.Start(task.id, task.draft.title)
                                            )
                                        },
                                        enabled =
                                            !activity.busy &&
                                                !activity.loading &&
                                                activity.time.running == null,
                                    ) {
                                        Text("Track")
                                    }
                                }
                                HorizontalDivider(color = WorkspaceStyle.line)
                            }
                            TextButton(
                                onClick = {
                                    onActivity(ActivityIntent.Navigate(WorkspaceDestination.TASKS))
                                }
                            ) {
                                Text("Open board")
                            }
                        }
                    },
                    second = {
                        ScreenSection("Recent rhythm") {
                            if (activity.history.isEmpty())
                                Text(
                                    "Recorded sessions will appear here.",
                                    color = WorkspaceStyle.muted,
                                )
                            activity.history.take(4).forEach { row ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Box(
                                        Modifier.width(3.dp)
                                            .height(38.dp)
                                            .background(Color(0xFFD3DCF6), RoundedCornerShape(3.dp))
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            row.session.activity,
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        Text(
                                            row.startedLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WorkspaceStyle.muted,
                                        )
                                    }
                                    Text(
                                        formatElapsed(row.session.elapsedMillis),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                            if (WorkspaceDestination.REMINDERS !in activity.hidden)
                                TextButton(
                                    onClick = {
                                        onActivity(
                                            ActivityIntent.Navigate(WorkspaceDestination.REMINDERS)
                                        )
                                    }
                                ) {
                                    Text("See reminders")
                                }
                        }
                    },
                )
            }
        }
    }
}
