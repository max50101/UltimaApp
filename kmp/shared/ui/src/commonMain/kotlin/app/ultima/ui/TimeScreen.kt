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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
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
            item {
                Text("Session history", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Sleep counts while a timer runs. Pauses do not. Estimated intervals are marked for review.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.history.isEmpty())
                item {
                    ScreenSection {
                        Text(
                            if (state.loading) "Loading time history…"
                            else "No sessions yet. Start an activity or a task timer."
                        )
                    }
                }
            items(state.history, key = { it.session.id }) { row ->
                val session = row.session
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(session.activity, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${row.startedLabel} · ${session.status.name.lowercase()} · ${formatElapsed(session.elapsedMillis)}"
                        )
                        if (session.estimated)
                            Text(
                                "Estimated interval after clock/boot continuity was lost.",
                                color = MaterialTheme.colorScheme.error,
                            )
                        if (session.clockChanged)
                            Text("Clock continuity changed; elapsed duration is retained.")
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
                }
            }
            item {
                Text(
                    "Showing ${state.history.size} recent sessions; the total includes all locally recorded sessions.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.history.size.toLong() >= state.historyLimit)
                    TextButton(
                        onClick = { onIntent(ActivityIntent.MoreHistory) },
                        enabled = !state.busy,
                    ) {
                        Text("Load more history")
                    }
            }
        }
    }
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
                                    else androidx.compose.ui.graphics.Color(0xFFDDE8FA),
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
