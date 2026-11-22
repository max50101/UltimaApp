package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ultima.presentation.FocusIntent
import app.ultima.presentation.FocusState

@Composable
internal fun FocusActivityHistory(state: FocusState, onIntent: (FocusIntent) -> Unit) {
    if (!state.sharing.linked) return
    Text("Recent synced focus activity", style = MaterialTheme.typography.titleMedium)
    ScreenNote(
        "Up to 50 events, ordered by device-reported time. History may arrive late while offline and never controls another device."
    )
    TextButton(onClick = { onIntent(FocusIntent.RetryHistory) }, enabled = !state.busy) {
        Text("Retry activity uploads")
    }
    state.sharing.historyMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (state.sharing.history.isEmpty()) ScreenNote("No synced focus activity yet.")
    state.sharing.history.forEach { event ->
        OutlinedCard(Modifier.fillMaxWidth()) {
            Text("${event.deviceName} · ${actionLabel(event.action)}", Modifier.padding(12.dp))
        }
    }
}

private fun actionLabel(action: String): String =
    when (action.substringBefore(':')) {
        "ACTIVATED" -> "Focus activated"
        "OVERRIDE_TODAY" -> "Focus overridden for the day"
        "DISABLED" -> "Focus disabled"
        "IMPORTED" -> "Shared rule imported"
        "TASK_REMOVED" -> "Task removed from focus"
        "PUBLISH_REQUESTED" -> "Rule publication requested"
        "APP_CLOSED" -> "Steam closed by focus"
        else -> "Focus settings saved"
    }
