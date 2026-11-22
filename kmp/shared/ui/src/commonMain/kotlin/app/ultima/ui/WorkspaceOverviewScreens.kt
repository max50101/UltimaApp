package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ultima.domain.*
import app.ultima.presentation.*

/** The prototype's overview uses real workspace snapshots; no preview totals or fake devices. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TodayScreen(
    board: TaskBoardState,
    activity: ActivityState,
    onBoard: (BoardIntent) -> Unit,
    onActivity: (ActivityIntent) -> Unit,
) {
    val open = { destination: WorkspaceDestination ->
        onActivity(ActivityIntent.Navigate(destination))
    }
    ScreenSurface {
        LazyColumn(
            Modifier.fillMaxSize().testTag("today-screen"),
            contentPadding = PaddingValues(32.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            item {
                ScreenHeading(
                    "Today",
                    "A fresh start. Make room for the important things.",
                    eyebrow = "A LITTLE PROGRESS, EVERY DAY",
                ) {
                    AppButton(
                        onClick = {
                            // The task editor belongs to the board, so it opens there.
                            onBoard(BoardIntent.Create())
                            open(WorkspaceDestination.TASKS)
                        },
                        enabled = !board.loading && !board.busy,
                    ) {
                        Text("+  New task")
                    }
                }
            }
            item { CurrentSession(activity, onActivity) }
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
                        ScreenSection(
                            "Up next",
                            action = {
                                TextButton(onClick = { open(WorkspaceDestination.TASKS) }) {
                                    Text("Open board")
                                }
                            },
                        ) {
                            val next = board.tasks.filter { !it.completed }.take(5)
                            if (next.isEmpty())
                                Text(
                                    "Your next task starts here. Add one to your board.",
                                    color = WorkspaceStyle.muted,
                                )
                            Column {
                                next.forEachIndexed { index, task ->
                                    if (index > 0) HorizontalDivider(color = WorkspaceStyle.line)
                                    UpNextRow(
                                        task,
                                        canComplete = !board.busy,
                                        canTrack =
                                            !activity.busy &&
                                                !activity.loading &&
                                                activity.time.running == null,
                                        onComplete = {
                                            onBoard(BoardIntent.Move(task.id, TaskStatus.DONE))
                                        },
                                        onTrack = {
                                            onActivity(
                                                ActivityIntent.Start(task.id, task.draft.title)
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    },
                    second = {
                        ScreenSection(
                            "Recent rhythm",
                            action = {
                                if (WorkspaceDestination.REMINDERS !in activity.hidden)
                                    TextButton(
                                        onClick = { open(WorkspaceDestination.REMINDERS) }
                                    ) {
                                        Text("See reminders")
                                    }
                            },
                        ) {
                            if (activity.history.isEmpty())
                                Text(
                                    "Recorded sessions will appear here.",
                                    color = WorkspaceStyle.muted,
                                )
                            Column {
                                activity.history.take(4).forEachIndexed { index, row ->
                                    if (index > 0) HorizontalDivider(color = WorkspaceStyle.line)
                                    RhythmRow(row)
                                }
                            }
                        }
                        if (WorkspaceDestination.FOCUS !in activity.hidden)
                            ScreenSection("Keep distractions in check") {
                                Text(
                                    "Choose what releases your distractions.",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = WorkspaceStyle.muted,
                                )
                                DestinationButton(WorkspaceDestination.FOCUS, "Review focus rule") {
                                    open(WorkspaceDestination.FOCUS)
                                }
                            }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(
                                    WorkspaceDestination.TERMINALS to "Terminals",
                                    WorkspaceDestination.SERVER to "Devices",
                                    WorkspaceDestination.SETTINGS to "Settings",
                                )
                                .filter { it.first !in activity.hidden }
                                .forEach { (destination, label) ->
                                    DestinationButton(destination, label) { open(destination) }
                                }
                        }
                    },
                )
            }
        }
    }
}

/** The tinted banner: what is being tracked on the left, the clock and its controls on the right. */
@Composable
private fun CurrentSession(activity: ActivityState, onActivity: (ActivityIntent) -> Unit) {
    val current = activity.time.current
    val shape = RoundedCornerShape(20.dp)
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFFEAF1FF), Color(0xFFF3EEFB), Color(0xFFF7F4FC))
                )
            )
            .border(1.dp, Color(0xFFE2E5F2), shape)
            .padding(30.dp)
    ) {
        val about: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(color = WorkspaceStyle.soft, shape = RoundedCornerShape(6.dp)) {
                    Text(
                        "CURRENT SESSION · THIS DEVICE",
                        Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF315E9E),
                    )
                }
                Text(
                    current?.activity ?: "Your next focused session",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    "One task, a little less noise. Your timer follows you across the workspace.",
                    Modifier.widthIn(max = 450.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color(0xFF52627E),
                )
            }
        }
        val clock: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    current?.let { formatElapsed(it.elapsedMillis) } ?: "Ready when you are",
                    fontSize = if (current == null) 25.sp else 46.sp,
                    lineHeight = 52.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = if (current == null) (-0.5).sp else (-2).sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (current != null) {
                        val running = current.status == TimerStatus.RUNNING
                        AppButton(
                            onClick = {
                                onActivity(
                                    if (running) ActivityIntent.Pause(current.id)
                                    else ActivityIntent.Resume(current.id)
                                )
                            },
                            enabled = !activity.busy && !activity.loading,
                        ) {
                            Text(if (running) "Pause session" else "Resume session")
                        }
                    }
                    if (WorkspaceDestination.TIME !in activity.hidden)
                        DestinationButton(WorkspaceDestination.TIME, "Open time tracking") {
                            onActivity(ActivityIntent.Navigate(WorkspaceDestination.TIME))
                        }
                }
            }
        }
        if (maxWidth >= 640.dp)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) { about() }
                clock()
            }
        else
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                about()
                clock()
            }
    }
}

@Composable
private fun UpNextRow(
    task: Task,
    canComplete: Boolean,
    canTrack: Boolean,
    onComplete: () -> Unit,
    onTrack: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // The design's round tick: completing here moves the task to Done, as on the board.
        Box(
            Modifier.size(36.dp)
                .clip(CircleShape)
                .clickable(enabled = canComplete, role = Role.Button, onClick = onComplete)
                .semantics { contentDescription = "Complete ${task.draft.title}" },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(22.dp)
                    .background(MaterialTheme.colorScheme.surface, CircleShape)
                    .border(1.5.dp, Color(0xFFAEB5C4), CircleShape)
            )
        }
        Column(Modifier.weight(1f)) {
            Text(task.draft.title, style = MaterialTheme.typography.titleSmall)
            Text(
                listOf(task.draft.area.ifBlank { "Task" }, task.draft.plannedDate)
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        }
        IconButton(
            onClick = onTrack,
            enabled = canTrack,
            modifier = Modifier.semantics { contentDescription = "Track ${task.draft.title}" },
        ) {
            val tint = if (canTrack) WorkspaceStyle.accent else Color(0xFFAEB5C4)
            Canvas(Modifier.size(16.dp).clearAndSetSemantics {}) {
                drawPath(
                    Path().apply {
                        moveTo(size.width * 0.25f, size.height * 0.12f)
                        lineTo(size.width * 0.88f, size.height * 0.5f)
                        lineTo(size.width * 0.25f, size.height * 0.88f)
                        close()
                    },
                    tint,
                )
            }
        }
    }
}

@Composable
private fun RhythmRow(row: SessionRow) {
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(
            Modifier.width(3.dp)
                .fillMaxHeight()
                .background(Color(0xFFD3DCF6), RoundedCornerShape(3.dp))
        )
        Column(Modifier.weight(1f)) {
            Text(row.session.activity, style = MaterialTheme.typography.titleSmall)
            Text(
                row.startedLabel,
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        }
        Text(formatElapsed(row.session.elapsedMillis), style = MaterialTheme.typography.labelMedium)
    }
}

/** An outlined button that leads to another destination, with that destination's icon. */
@Composable
private fun DestinationButton(
    destination: WorkspaceDestination,
    label: String,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick,
        shape = RoundedCornerShape(9.dp),
        colors =
            ButtonDefaults.outlinedButtonColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = WorkspaceStyle.ink,
            ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
    ) {
        WorkspaceIcon(destination, WorkspaceStyle.ink, Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}
