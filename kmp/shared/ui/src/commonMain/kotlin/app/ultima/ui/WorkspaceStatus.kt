package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@Composable
internal fun WorkspaceStatus(
    activity: ActivityState,
    onActivity: (ActivityIntent) -> Unit,
    server: ServerState,
    onServer: (ServerIntent) -> Unit,
) {
    server.error?.let { error ->
        Text(
            error,
            color = MaterialTheme.colorScheme.error,
            modifier =
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics {
                    liveRegion = LiveRegionMode.Polite
                },
        )
    }
    server.status.time
        ?.takeIf { !it.ownedHere }
        ?.remote
        ?.let { remote ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Last known timer: ${remote.activity} on ${remote.deviceName} · ${server.lastSyncLabel}",
                    Modifier.weight(1f),
                )
                TextButton(
                    onClick = { onServer(ServerIntent.TakeTimer) },
                    enabled = server.status.connected && !server.busy,
                ) {
                    Text("Take timer here")
                }
            }
        }
    val visibleFailure =
        activity.error?.takeIf { activity.reminderEditor == null } ?: activity.runtimeError
    if (visibleFailure != null) {
        Text(
            visibleFailure,
            color = MaterialTheme.colorScheme.error,
            modifier =
                Modifier.fillMaxWidth().padding(12.dp).semantics {
                    liveRegion = LiveRegionMode.Polite
                },
        )
        TextButton(
            onClick = { onActivity(ActivityIntent.Reload) },
            enabled = !activity.busy,
        ) {
            Text("Retry local services")
        }
    }
}
