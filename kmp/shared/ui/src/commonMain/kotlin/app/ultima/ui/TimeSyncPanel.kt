package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ultima.domain.TimeReview
import app.ultima.presentation.*

/** Account totals are a downloaded snapshot; native elapsed time stays in ActivityState. */
@Composable
fun AccountTimePanel(state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val time = state.status.time ?: return
    var finish by remember { mutableStateOf<app.ultima.domain.PausedSession?>(null) }
    var selected by remember { mutableStateOf<TimeReview?>(null) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Account time", style = MaterialTheme.typography.titleLarge)
            Text(
                "Confirmed: ${formatElapsed(time.confirmedMillis)} · Provisional: ${formatElapsed(time.provisionalMillis)}"
            )
            Text(
                "${state.lastSyncLabel}. Downloaded totals may be stale while offline. Provisional raw time may overlap and is excluded from confirmed totals."
            )
            Text(
                "Reminder alerts run on their selected recipient device while its app is open.",
                style = MaterialTheme.typography.bodySmall,
            )
            time.remote?.let { active ->
                Text(
                    "${active.activity} · ${if(time.ownedHere) "owned by this device" else "running on ${active.deviceName}"}"
                )
                if (!time.ownedHere)
                    AppButton(
                        onClick = { onIntent(ServerIntent.TakeTimer) },
                        enabled = state.status.connected && !state.busy,
                    ) {
                        Text("Take timer here")
                    }
            }
            HorizontalDivider()
            Text("Paused account sessions", style = MaterialTheme.typography.titleMedium)
            Text(
                "This is a downloaded list. Refresh it to see changes from other devices. Recorded time below is raw history and may include provisional intervals.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(
                onClick = { onIntent(ServerIntent.LoadPaused()) },
                enabled = state.status.connected && !state.busy,
            ) {
                Text("Refresh paused sessions")
            }
            if (time.pausedLoaded && time.pausedSessions.isEmpty())
                Text("No paused account sessions available.")
            if (time.pausedSessions.isNotEmpty())
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(time.pausedSessions, key = { it.id }) { session ->
                        Column {
                            Text(
                                "${session.activity} · Recorded: ${formatElapsed(session.rawElapsedMillis)}"
                            )
                            state.pausedLabels[session.id]?.takeIf(String::isNotBlank)?.let {
                                Text(it)
                            }
                            TextButton(
                                onClick = { onIntent(ServerIntent.ResumeTimer(session.id)) },
                                enabled =
                                    state.status.connected && !state.busy && time.remote == null,
                            ) {
                                Text("Resume ${session.activity} here")
                            }
                            TextButton(
                                onClick = { finish = session },
                                enabled =
                                    state.status.connected && !state.busy && time.remote == null,
                            ) {
                                Text("Finish ${session.activity} account session")
                            }
                        }
                    }
                }
            if (time.morePaused)
                TextButton(
                    onClick = { onIntent(ServerIntent.LoadPaused(true)) },
                    enabled = state.status.connected && !state.busy,
                ) {
                    Text("Load more paused sessions")
                }
            if (time.remote != null && time.pausedSessions.isNotEmpty())
                Text(
                    "Pause the active account timer on its owning device before resuming another session."
                )
            if (time.reviews.isNotEmpty())
                Text("Intervals to review", style = MaterialTheme.typography.titleMedium)
            time.reviews.forEach { row ->
                HorizontalDivider()
                Text("${row.activity} · ${row.deviceName} · ${formatElapsed(row.elapsedMillis)}")
                state.timeReviewLabels[row.id]?.takeIf(String::isNotBlank)?.let { Text(it) }
                Text(row.reason)
                TextButton(
                    onClick = { selected = row },
                    enabled = !row.open && state.status.connected && !state.busy,
                ) {
                    Text("Keep this interval")
                }
                if (row.open)
                    Text(
                        "Pause or stop it before reviewing.",
                        style = MaterialTheme.typography.bodySmall,
                    )
            }
            if (time.moreReviews)
                Text(
                    "More intervals need review. Resolve these and sync again to load the next group."
                )
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    finish?.let { session ->
        AlertDialog(
            onDismissRequest = { finish = null },
            title = { Text("Finish this account session?") },
            text = {
                Text(
                    "${session.activity} will be marked finished for the account. Its recorded intervals are retained. To track it again afterward, start a new activity."
                )
            },
            confirmButton = {
                AppButton(
                    onClick = {
                        onIntent(ServerIntent.FinishTimer(session.id))
                        finish = null
                    }
                ) {
                    Text("Finish account session")
                }
            },
            dismissButton = { TextButton(onClick = { finish = null }) { Text("Cancel") } },
        )
    }
    selected?.let { row ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("Keep this time interval?") },
            text = {
                Text(
                    "Keep ${row.activity} (${formatElapsed(row.elapsedMillis)}) from ${row.deviceName}. Other complete intervals overlapping it will be excluded from confirmed totals in full. Original records are retained. Running overlaps must be stopped first."
                )
            },
            confirmButton = {
                AppButton(
                    onClick = {
                        onIntent(ServerIntent.ReviewTime(row.id))
                        selected = null
                    }
                ) {
                    Text("Keep interval and exclude overlaps")
                }
            },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("Cancel") } },
        )
    }
}
