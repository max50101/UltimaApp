package app.ultima.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ultima.domain.*
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TimeScreen(
    state: ActivityState,
    onIntent: (ActivityIntent) -> Unit,
    server: ServerState,
    onServer: (ServerIntent) -> Unit,
) {
    ScreenSurface {
        LazyColumn(
            Modifier.fillMaxSize().testTag("time-history"),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            contentPadding = PaddingValues(28.dp),
        ) {
            item {
                ScreenHeading(
                    "Time, well spent",
                    "Make room for focused work. Track an activity and review your sessions.",
                    eyebrow = "TRACK YOUR PROGRESS",
                )
            }
            item {
                ScreenMetrics(
                    listOf(
                        "Tracked on this device" to formatElapsed(state.time.totalMillis),
                        "Recent sessions" to state.history.size.toString(),
                        "Timer" to
                            (state.time.current?.status?.name?.lowercase()?.replaceFirstChar {
                                it.uppercase()
                            } ?: "Ready"),
                    )
                )
            }

            item {
                ScreenDashboardColumns(
                    first = { RecentSessionChart(state) },
                    second = {
                        CurrentTimer(state, onIntent)
                        ScreenSection("New activity") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedTextField(
                                    state.standaloneLabel,
                                    { onIntent(ActivityIntent.ActivityLabel(it)) },
                                    label = { Text("Standalone activity") },
                                    modifier =
                                        Modifier.widthIn(max = 500.dp).testTag("activity-name"),
                                    singleLine = true,
                                )
                                AppButton(
                                    onClick = {
                                        onIntent(ActivityIntent.Start(null, state.standaloneLabel))
                                    },
                                    enabled =
                                        !state.loading && !state.busy && state.time.running == null,
                                    modifier = Modifier.padding(top = 8.dp),
                                ) {
                                    Text("Start activity")
                                }
                            }
                        }
                    },
                )
            }
            if (server.status.time != null) item { AccountTimePanel(server, onServer) }
            item { SessionHistory(state, onIntent) }
        }
    }
}

/** The design's "Current session" panel: the timer of this device with its state and controls. */
@Composable
private fun CurrentTimer(state: ActivityState, onIntent: (ActivityIntent) -> Unit) {
    val current = state.time.current
    val running = current?.status == TimerStatus.RUNNING
    ScreenSection(
        "Current session",
        action = {
            when {
                current == null -> ScreenBadge("Ready")
                running -> ScreenBadge("Running", BadgeTone.GREEN)
                else -> ScreenBadge("Paused", BadgeTone.AMBER)
            }
        },
    ) {
        if (current == null) {
            Text(
                "No timer is running. Start an activity below or a timer from a task.",
                color = WorkspaceStyle.muted,
            )
            return@ScreenSection
        }
        Text(current.activity, style = MaterialTheme.typography.titleMedium)
        Text(
            formatElapsed(current.elapsedMillis),
            fontSize = 46.sp,
            lineHeight = 52.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = (-2).sp,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppButton(
                onClick = {
                    onIntent(
                        if (running) ActivityIntent.Pause(current.id)
                        else ActivityIntent.Resume(current.id)
                    )
                },
                enabled = !state.busy && !state.loading,
            ) {
                Text(if (running) "Pause timer" else "Resume timer")
            }
            AppOutlinedButton(
                onClick = { onIntent(ActivityIntent.Stop(current.id)) },
                enabled = !state.busy && !state.loading,
            ) {
                Text("Stop timer")
            }
        }
        Text(
            "Saved on this device.",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
    }
}

/** The design's history table. A narrow window stacks each row instead of squeezing the columns. */
@Composable
private fun SessionHistory(state: ActivityState, onIntent: (ActivityIntent) -> Unit) {
    ScreenSection(
        "Session history",
        action = {
            Text(
                "${state.history.size} recent sessions",
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        },
    ) {
        Text(
            "Sleep counts while a timer runs. Pauses do not. Estimated intervals are marked for review.",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
        if (state.history.isEmpty())
            Text(
                if (state.loading) "Loading time history…"
                else "No sessions yet. Start an activity or a task timer."
            )
        else
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val table = maxWidth >= 560.dp
                Column {
                    if (table)
                        Row(
                            Modifier.fillMaxWidth()
                                .background(WorkspaceStyle.canvas)
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            listOf("ACTIVITY" to 2.4f, "STARTED" to 1.6f, "DURATION" to 1f, "STATUS" to 1f)
                                .forEach { (label, weight) ->
                                    Text(
                                        label,
                                        Modifier.weight(weight),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WorkspaceStyle.muted,
                                    )
                                }
                        }
                    state.history.forEach { row -> SessionHistoryRow(row, table, state, onIntent) }
                }
            }
        Text(
            "Showing ${state.history.size} recent sessions; the total includes all locally recorded sessions.",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
        if (state.history.size.toLong() >= state.historyLimit)
            TextButton(onClick = { onIntent(ActivityIntent.MoreHistory) }, enabled = !state.busy) {
                Text("Load more history")
            }
    }
}

@Composable
private fun SessionHistoryRow(
    row: SessionRow,
    table: Boolean,
    state: ActivityState,
    onIntent: (ActivityIntent) -> Unit,
) {
    val session = row.session
    val status: @Composable () -> Unit = {
        when {
            session.estimated -> ScreenBadge("Estimated", BadgeTone.AMBER)
            session.status == TimerStatus.RUNNING -> ScreenBadge("Running", BadgeTone.BLUE)
            session.status == TimerStatus.PAUSED -> ScreenBadge("Paused", BadgeTone.AMBER)
            else -> ScreenBadge("Recorded", BadgeTone.GREEN)
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (table)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    session.activity,
                    Modifier.weight(2.4f),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(row.startedLabel, Modifier.weight(1.6f), style = MaterialTheme.typography.labelLarge)
                Text(
                    formatElapsed(session.elapsedMillis),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                )
                Box(Modifier.weight(1f)) { status() }
            }
        else {
            Text(session.activity, style = MaterialTheme.typography.titleSmall)
            Text(
                "${row.startedLabel} · ${formatElapsed(session.elapsedMillis)}",
                style = MaterialTheme.typography.labelLarge,
            )
            status()
        }
        if (session.estimated)
            Text(
                "Estimated interval after clock/boot continuity was lost.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        if (session.clockChanged)
            Text(
                "Clock continuity changed; elapsed duration is retained.",
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        if (session.status == TimerStatus.PAUSED)
            Row {
                TextButton(
                    onClick = { onIntent(ActivityIntent.Resume(session.id)) },
                    enabled = !state.busy && state.time.running == null,
                ) {
                    Text("Resume session")
                }
                TextButton(
                    onClick = { onIntent(ActivityIntent.Stop(session.id)) },
                    enabled = !state.busy,
                ) {
                    Text("Finish session")
                }
            }
    }
    HorizontalDivider(color = WorkspaceStyle.line)
}

@Composable
private fun RecentSessionChart(state: ActivityState) {
    val rows = state.history.filter { it.session.status == TimerStatus.STOPPED }.take(7).reversed()
    ScreenSection("Recent session durations") {
        Text(
            "Recorded on this device · most recent completed sessions",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
        if (rows.isEmpty())
            Text("Complete a session to see your rhythm here.", color = WorkspaceStyle.muted)
        else {
            val maximum = rows.maxOf { it.session.elapsedMillis }.coerceAtLeast(1)
            Row(
                Modifier.fillMaxWidth().height(180.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                rows.forEachIndexed { index, row ->
                    Column(
                        Modifier.weight(1f).semantics {
                            contentDescription =
                                "${row.session.activity}: ${formatElapsed(row.session.elapsedMillis)} recorded, ${row.startedLabel}"
                        },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "${row.session.elapsedMillis/60000}m",
                            style = MaterialTheme.typography.labelSmall,
                            color = WorkspaceStyle.muted,
                        )
                        Box(
                            Modifier.widthIn(max = 44.dp)
                                .fillMaxWidth()
                                .height(
                                    (row.session.elapsedMillis.toDouble() / maximum * 130)
                                        .coerceAtLeast(3.0)
                                        .dp
                                )
                                .background(
                                    if (index == rows.lastIndex) WorkspaceStyle.accent
                                    else WorkspaceStyle.soft,
                                    RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp),
                                )
                        )
                        Text(
                            "${index+1}",
                            style = MaterialTheme.typography.labelSmall,
                            color = WorkspaceStyle.muted,
                        )
                    }
                }
            }
            HorizontalDivider(color = WorkspaceStyle.line)
            Text(
                "Session order, not daily totals. Estimated intervals remain marked in history.",
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        }
    }
}
