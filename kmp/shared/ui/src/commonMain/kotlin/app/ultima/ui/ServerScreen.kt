package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerScreen(state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val linked = state.status.account
    val pairing = rememberServerPairingForm(linked, state.defaultDeviceName)
    var recover by remember { mutableStateOf(false) }
    var revokeId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.status.connected) {
        if (state.status.connected) {
            pairing.code = ""
            pairing.link = ""
        }
    }
    DisposableEffect(Unit) { onDispose { onIntent(ServerIntent.HideCode) } }
    ScreenSurface {
        LazyColumn(
            Modifier.fillMaxSize().testTag("server-screen"),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            contentPadding = PaddingValues(28.dp),
        ) {
            item {
                ScreenHeading(
                    "Server & devices",
                    "Connect your workspace. Keep your devices in step.",
                )
            }
            item {
                ScreenMetrics(
                    listOf(
                        "Connection" to if (state.status.connected) "Connected" else "Offline",
                        "Pending changes" to state.status.pending.toString(),
                        "Conflicts" to state.status.conflicts.size.toString(),
                    )
                )
            }
            item {
                ScreenSection("Connection status") {
                    Text(state.status.message)
                    Text(state.lastSyncLabel)
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.error?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    linked?.let {
                        Text("Account: ${it.accountName} · This device: ${it.deviceName}")
                        SelectionContainer { Text(it.connection.endpoint) }
                    }
                }
            }
            if (state.status.locked && linked != null)
                item {
                    SelectionContainer { Text("Account ID: ${linked.accountId}") }
                    Text(
                        "Pair again using another paired device. If none remains, the server operator can run recover-pairing with this account ID on the server."
                    )
                }
            if (state.status.recovering)
                item {
                    Text(
                        "Snapshot recovery is in progress. Local drafts and history are retained; Sync now continues interrupted downloads."
                    )
                }
            items(state.status.reminderNotices) {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            if (state.status.conflicts.isNotEmpty())
                item { Text("Changes to review", style = MaterialTheme.typography.titleLarge) }
            items(state.status.conflicts, key = { "conflict-${it.id}" }) { conflict ->
                TaskConflictCard(conflict, state.busy, onIntent)
            }
            if (state.status.time != null) item { AccountTimePanel(state, onIntent) }
            if (!state.status.connected) item { ServerPairingForm(state, pairing, onIntent) }
            if (state.status.connected)
                item {
                    ScreenSection("Manage connection") {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AppButton(
                                onClick = { onIntent(ServerIntent.SyncNow) },
                                enabled = !state.busy,
                            ) {
                                Text("Sync now")
                            }
                            AppOutlinedButton(
                                onClick = { onIntent(ServerIntent.RefreshDevices) },
                                enabled = !state.busy,
                            ) {
                                Text("Refresh devices & requests")
                            }
                            AppOutlinedButton(
                                onClick = { onIntent(ServerIntent.CreateCode) },
                                enabled = !state.busy,
                            ) {
                                Text("Add a device")
                            }
                            AppOutlinedButton(onClick = { recover = true }, enabled = !state.busy) {
                                Text("Recover server snapshot")
                            }
                            TextButton(
                                onClick = { onIntent(ServerIntent.Disconnect) },
                                enabled = !state.busy,
                            ) {
                                Text("Disconnect (keep local workspace)")
                            }
                        }
                        Text(
                            "Disconnect disables automatic reconnect and attempts to remove the saved credential. This account’s local workspace stays on this PC. Use Open workspace or New local workspace to keep accounts in separate directories.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            state.pairingLink?.let { link -> item { AddDeviceCard(link, state, onIntent) } }
            val listedRequests = if (state.pairingLink == null) state.status.requests else emptyList()
            if (listedRequests.isNotEmpty())
                item { Text("Pairing requests", style = MaterialTheme.typography.titleLarge) }
            items(listedRequests, key = { "request-${it.id}" }) { request ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text("Pairing request: ${request.deviceName}", Modifier.weight(1f))
                        AppButton(
                            onClick = { onIntent(ServerIntent.Confirm(request.id)) },
                            enabled = !state.busy,
                        ) {
                            Text("Approve device")
                        }
                    }
                }
            }
            if (state.status.devices.isNotEmpty())
                item { Text("Your devices", style = MaterialTheme.typography.titleLarge) }
            items(state.status.devices, key = { "device-${it.id}" }) { device ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(
                            "${device.name}${if (device.id == linked?.deviceId) " (this device)" else ""}${if (device.revoked) " · Revoked" else ""}",
                            Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { revokeId = device.id },
                            enabled = !device.revoked && !state.busy,
                        ) {
                            Text("Revoke")
                        }
                    }
                }
            }
        }
        if (recover)
            AlertDialog(
                onDismissRequest = { recover = false },
                title = { Text("Recover synchronization after a server restore?") },
                text = {
                    Text(
                        "Download a consistent server snapshot and rebuild synchronization metadata. Local drafts, queued-operation history and time intervals remain stored. Differences require review; local records absent from the restored server are queued again."
                    )
                },
                confirmButton = {
                    AppButton(
                        onClick = {
                            onIntent(ServerIntent.RecoverSnapshot)
                            recover = false
                        }
                    ) {
                        Text("Recover snapshot")
                    }
                },
                dismissButton = { TextButton(onClick = { recover = false }) { Text("Cancel") } },
            )
        revokeId?.let { id ->
            AlertDialog(
                onDismissRequest = { revokeId = null },
                title = { Text("Revoke device?") },
                text = {
                    Text(
                        "This device will lose server access. Its existing local records are retained."
                    )
                },
                confirmButton = {
                    AppButton(
                        onClick = {
                            onIntent(ServerIntent.Revoke(id))
                            revokeId = null
                        }
                    ) {
                        Text("Revoke")
                    }
                },
                dismissButton = { TextButton(onClick = { revokeId = null }) { Text("Cancel") } },
            )
        }
    }
}

/**
 * Shown on a connected device while its connection link is valid (ADR-030). The request the link
 * causes appears here by itself, so approving a new device is one click.
 */
@Composable
private fun AddDeviceCard(link: String, state: ServerState, onIntent: (ServerIntent) -> Unit) {
    @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
    var copied by remember(link) { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth().testTag("add-device")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Add a device", style = MaterialTheme.typography.titleLarge)
            Text(
                "Copy the link and paste it into Ultima on the new device. It works once. Send it privately: anyone who has it can ask to join, and you still decide here."
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AppButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(link))
                        copied = true
                    }
                ) {
                    Text(if (copied) "Copied" else "Copy link")
                }
                Text(
                    "Expires in ${state.pairingSecondsLeft / 60}:${(state.pairingSecondsLeft % 60).toString().padStart(2, '0')}",
                    color = WorkspaceStyle.muted,
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { onIntent(ServerIntent.HideCode) }) { Text("Hide link") }
            }
            if (state.status.requests.isEmpty())
                Text(
                    "Waiting for the new device. Its request will appear here.",
                    color = WorkspaceStyle.muted,
                    style = MaterialTheme.typography.bodySmall,
                )
            state.status.requests.forEach { request ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Allow ${request.deviceName} to join?",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(
                        onClick = { onIntent(ServerIntent.Decline(request.id)) },
                        enabled = !state.busy,
                    ) {
                        Text("Decline")
                    }
                    AppButton(
                        onClick = { onIntent(ServerIntent.Confirm(request.id)) },
                        enabled = !state.busy,
                    ) {
                        Text("Allow")
                    }
                }
            }
        }
    }
}
