package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.ultima.domain.*
import app.ultima.presentation.*

@Composable
internal fun ReminderDialog(
    editor: ReminderEditor,
    state: ActivityState,
    onIntent: (ActivityIntent) -> Unit,
    server: ServerState,
    onServer: (ServerIntent) -> Unit,
) {
    Dialog(onDismissRequest = { onIntent(ActivityIntent.CloseReminder) }) {
        Surface(
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 700.dp),
        ) {
            Column(
                Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Set task reminder", style = MaterialTheme.typography.headlineSmall)
                OutlinedTextField(
                    editor.title,
                    { onIntent(ActivityIntent.ReminderDraft(editor.copy(title = it))) },
                    label = { Text("Reminder title") },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                )
                OutlinedTextField(
                    editor.localDateTime,
                    { onIntent(ActivityIntent.ReminderDraft(editor.copy(localDateTime = it))) },
                    label = { Text("Local time (YYYY-MM-DD HH:mm)") },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                )
                OutlinedTextField(
                    editor.zoneId,
                    { onIntent(ActivityIntent.ReminderDraft(editor.copy(zoneId = it))) },
                    label = { Text("Timezone, e.g. Europe/Moscow") },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                )
                editor.resolved?.notice?.let {
                    Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                Text("Deliver on", style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = {
                        onIntent(ActivityIntent.ReminderDraft(editor.copy(targetDeviceId = null)))
                    },
                    enabled = !state.busy,
                ) {
                    Text(
                        if (editor.targetDeviceId == null) "This device (selected)"
                        else "This device"
                    )
                }
                server.status.devices
                    .filterNot { it.revoked || it.id == server.status.account?.deviceId }
                    .forEach { device ->
                        TextButton(
                            onClick = {
                                onIntent(
                                    ActivityIntent.ReminderDraft(
                                        editor.copy(targetDeviceId = device.id)
                                    )
                                )
                            },
                            enabled = !state.busy,
                        ) {
                            Text(
                                device.name +
                                    if (editor.targetDeviceId == device.id) " (selected)" else ""
                            )
                        }
                    }
                if (server.status.connected)
                    TextButton(
                        onClick = { onServer(ServerIntent.RefreshDevices) },
                        enabled = !server.busy,
                    ) {
                        Text("Refresh recipient devices")
                    }
                Text(
                    "The recipient app must stay open or minimized. Remote reminders arrive after synchronization, possibly after their due time. Cancellation is best effort while a device is offline."
                )
                state.error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = { onIntent(ActivityIntent.CloseReminder) },
                        enabled = !state.busy,
                    ) {
                        Text("Cancel")
                    }
                    AppButton(
                        onClick = { onIntent(ActivityIntent.SaveReminder) },
                        enabled = !state.busy,
                    ) {
                        Text("Save reminder")
                    }
                }
            }
        }
    }
}
