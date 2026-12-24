package app.ultima.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ultima.domain.KeyTrust
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerScreen(state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val linked = state.status.account
    val send by rememberUpdatedState(onIntent)
    LaunchedEffect(linked, state.status.locked, state.refreshAvailable, state.status.connected) {
        if (linked != null && !state.status.locked && state.refreshAvailable) {
            while (true) {
                send(ServerIntent.PollServer)
                kotlinx.coroutines.delay(15_000)
            }
        }
    }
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
                    eyebrow = "CONTINUE ANYWHERE",
                    actions =
                        if (state.status.connected) {
                            {
                                AppButton(
                                    onClick = { onIntent(ServerIntent.CreateCode) },
                                    enabled = !state.busy,
                                ) {
                                    Text("Add a device")
                                }
                            }
                        } else null,
                )
            }
            item {
                ScreenMetrics(
                    listOf(
                        "Connection" to state.connectionLabel,
                        "Pending changes" to state.status.pending.toString(),
                        "Conflicts" to state.status.conflicts.size.toString(),
                    )
                )
            }
            item {
                ScreenSection(
                    "Connection status",
                    action = {
                        when {
                            state.status.reconnecting -> ScreenBadge("Retrying", BadgeTone.AMBER)
                            state.status.connected -> ScreenBadge("Online", BadgeTone.GREEN)
                            state.status.locked -> ScreenBadge("Access closed", BadgeTone.AMBER)
                            linked != null -> ScreenBadge("Offline", BadgeTone.AMBER)
                            else -> ScreenBadge("Local only")
                        }
                    },
                ) {
                    Text(if (state.status.reconnecting) "Sync interrupted. Ultima will retry automatically." else state.status.message)
                    if (state.status.autoConnect && !state.status.locked) {
                        ScreenNote("Automatic sign-in enabled on this device")
                        if (!state.status.connected)
                            AppOutlinedButton(onClick = { onIntent(ServerIntent.SyncNow) }, enabled = !state.busy) {
                                Text("Retry sign-in")
                            }
                    }
                    ScreenNote(state.lastSyncLabel)
                    state.vpnAddress?.let { active ->
                        var draft by remember(linked?.connection, active) { mutableStateOf(active) }
                        var editing by remember(linked?.connection, active) { mutableStateOf(false) }
                        if (!editing) {
                            TextButton({ editing = true }) {
                                Text(if (active.isEmpty()) "Set up VPN route" else "Auto · LAN or VPN ($active)")
                            }
                        } else {
                            OutlinedTextField(draft, { if (it.length <= 15) draft = it },
                                label = { Text("Server VPN address") }, singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("server-vpn-address"))
                            ScreenNote("Use the private IP of the computer running the Ultima bridge. Ultima tries LAN first, then VPN, using the paired certificate for both.")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                AppButton({ onIntent(ServerIntent.SetVpnRoute(draft)) },
                                    enabled = !state.busy && draft.isNotBlank()) { Text("Verify and enable auto-switching") }
                                if (active.isNotEmpty()) TextButton({ onIntent(ServerIntent.SetVpnRoute("")) },
                                    enabled = !state.busy) { Text("Use direct connection") }
                                TextButton({ draft = active; editing = false }) { Text("Cancel") }
                            }
                        }
                    }
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.error?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    // Only a connected device can allow a join, so only it offers the ID for adding one.
                    state.status.accountNumber?.takeIf { state.status.connected }?.let { number -> AccountNumberRow(number.display) }
                    linked?.let {
                        ScreenNote("Account: ${it.accountName} · This device: ${it.deviceName}")
                        SelectionContainer {
                            Text(
                                it.connection.endpoint,
                                style = MaterialTheme.typography.bodyMedium,
                                color = WorkspaceStyle.muted,
                            )
                        }
                    }
                }
            }
            if (linked != null && !state.status.locked) {
                state.host?.let { host -> item { LocalServerPanel(host, state, onIntent) } }
                state.hostMessage?.let { message -> item { SelectionContainer { Text(message) } } }
            }
            if (state.status.locked && linked != null)
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SelectionContainer { Text("Account UUID: ${linked.accountId}") }
                        ScreenCallout(
                            "Pair again using another paired device. If none remains, the server operator can run recover-pairing with this account ID on the server."
                        )
                    }
                }
            // ADR-042: a question this device must not answer for the user comes first.
            state.joinWarning?.let { warning -> item { JoinWarningCard(warning, state, onIntent) } }
            if (state.status.connected) state.keyCheck?.let { check -> item { KeyCheckCard(check, state, onIntent) } }
            if (state.status.connected && state.join != null) item { KeyComparisonCard(state, onIntent) }
            if (state.status.recovering)
                item {
                    ScreenCallout(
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
            // Also on a linked workspace that lost its key: it signs in again as itself (ADR-034).
            if (!state.status.connected && !state.status.locked && state.joinAvailable)
                item { AccountJoinCard(state, onIntent) }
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
                            color = WorkspaceStyle.muted,
                        )
                    }
                }
            state.pairingLink?.let { link -> item { AddDeviceCard(link, state, onIntent) } }
            val listedRequests = if (state.pairingLink == null) state.status.requests else emptyList()
            if (listedRequests.isNotEmpty())
                item {
                    ScreenSection(
                        "Pairing requests",
                        action = { ScreenBadge("${listedRequests.size} waiting", BadgeTone.AMBER) },
                    ) {
                        Column {
                            listedRequests.forEachIndexed { index, request ->
                                if (index > 0) HorizontalDivider(color = WorkspaceStyle.line)
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "Pairing request: ${request.deviceName}",
                                        Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    AppButton(
                                        onClick = { onIntent(ServerIntent.Confirm(request.id)) },
                                        enabled = !state.busy,
                                    ) {
                                        Text("Approve device")
                                    }
                                }
                            }
                        }
                    }
                }
            if (state.status.devices.isNotEmpty())
                item {
                    // The design's device table, without the columns the application has no data for.
                    ScreenSection(
                        "Your devices",
                        action = {
                            ScreenBadge("${state.status.devices.count { !it.revoked }} paired")
                        },
                    ) {
                        Column {
                            state.status.devices.forEachIndexed { index, device ->
                                if (index > 0) HorizontalDivider(color = WorkspaceStyle.line)
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(device.name, style = MaterialTheme.typography.titleSmall)
                                        if (!device.revoked) {
                                            val age = device.seenSecondsAgo
                                            val fresh = state.status.connected && !state.status.reconnecting
                                            val online = fresh && age != null && age < 45
                                            Text(
                                                when {
                                                    !fresh || age == null -> "Activity unknown"
                                                    online -> "Online now"
                                                    age < 60 -> "Offline · last seen ${age}s ago"
                                                    age < 3600 -> "Offline · last seen ${age / 60}m ago"
                                                    else -> "Offline · last seen ${age / 3600}h ago"
                                                },
                                                color = if (online) WorkspaceStyle.green else WorkspaceStyle.muted,
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                        Text(
                                            when {
                                                device.id == linked?.deviceId -> "This device"
                                                state.confirmAvailable && !device.revoked -> keyTrustLine(device.trust)
                                                else -> "Paired device"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WorkspaceStyle.muted,
                                        )
                                    }
                                    if (state.confirmAvailable && !device.revoked && device.id != linked?.deviceId)
                                        KeyTrustBadge(device)
                                    if (device.revoked) ScreenBadge("Revoked")
                                    else ScreenBadge("Has access", BadgeTone.GREEN)
                                    TextButton(
                                        onClick = { revokeId = device.id },
                                        enabled = !device.revoked && !state.busy,
                                    ) {
                                        Text("Revoke")
                                    }
                                }
                            }
                            val unconfirmed =
                                state.status.devices.any {
                                    !it.revoked && it.id != linked?.deviceId &&
                                        (it.trust == KeyTrust.UNCONFIRMED || it.trust == KeyTrust.CHANGED || it.trust == KeyTrust.REMOVED)
                                }
                            if (state.confirmAvailable && unconfirmed) {
                                HorizontalDivider(color = WorkspaceStyle.line)
                                Spacer(Modifier.height(12.dp))
                                ConfirmDevicesNote(
                                    state,
                                    ownKeys = state.status.devices.any { it.id == linked?.deviceId && it.trust == KeyTrust.THIS_DEVICE },
                                    onIntent,
                                )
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

/** The number a new device types to join this account (ADR-032); not a secret. */
@Composable
private fun AccountNumberRow(number: String) {
    @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
    var copied by remember(number) { mutableStateOf(false) }
    Row(
        Modifier.testTag("account-number"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Account ID", color = WorkspaceStyle.muted)
        SelectionContainer {
            Text(number, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
        TextButton(
            onClick = {
                clipboard.setText(AnnotatedString(number))
                copied = true
            }
        ) {
            Text(if (copied) "Copied" else "Copy")
        }
    }
    ScreenNote("To add a device, choose Join my account on it and type this ID. You then compare a code on both devices.")
}

/**
 * Shown on a connected device while its connection link is valid (ADR-030). The request the link
 * causes appears here by itself, so approving a new device is one click.
 */
@Composable
private fun AddDeviceCard(link: String, state: ServerState, onIntent: (ServerIntent) -> Unit) {
    @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
    var copied by remember(link) { mutableStateOf(false) }
    Surface(
        Modifier.fillMaxWidth().softShadow(MaterialTheme.shapes.large).testTag("add-device"),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Add a device",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            ScreenNote(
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalServerPanel(host: LocalServer, state: ServerState, onIntent: (ServerIntent) -> Unit) {
    var confirm by remember(state.status.account) { mutableStateOf<HostAction?>(null) }
    ScreenSection("Server on this PC", action = {
        if (host.running) ScreenBadge("Running", BadgeTone.GREEN) else ScreenBadge("Stopped", BadgeTone.AMBER)
    }) {
        ScreenNote("PostgreSQL ${host.database} · Image ${host.version} · Autostart ${if (host.autoStart) "on" else "off"}")
        val devices = state.status.devices.filterNot { it.revoked }
        if (state.status.connected && !state.status.reconnecting && devices.any { it.seenSecondsAgo != null }) {
            val online = devices.count { (it.seenSecondsAgo ?: Long.MAX_VALUE) < 45 }
            ScreenNote("$online of ${devices.size} devices active in the last 45 seconds")
        }
        if (state.hostBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val actions = buildList {
                if (host.running) {
                    add(HostAction.RESTART)
                    add(HostAction.STOP)
                } else add(HostAction.START)
                add(HostAction.LOGS)
                add(HostAction.BACKUP)
                add(if (host.autoStart) HostAction.DISABLE else HostAction.ENABLE)
            }
            actions.forEach { action ->
                AppOutlinedButton(
                    enabled = !state.hostBusy && (action != HostAction.BACKUP || host.database == "healthy"),
                    onClick = {
                        if (action == HostAction.LOGS || action == HostAction.START) onIntent(ServerIntent.ManageHost(action))
                        else confirm = action
                    },
                ) { Text(action.label) }
            }
        }
    }
    confirm?.let { action ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${action.label}?") },
            text = {
                Text(when (action) {
                    HostAction.BACKUP -> "Temporarily stop sharing and sync. The private backup in ~/Ultima-backups includes the database, files and TLS private key. Keep it protected."
                    HostAction.STOP -> "All devices will lose sync and sharing until you start the server again. PostgreSQL stays running."
                    HostAction.RESTART -> "All devices will briefly lose sync and sharing."
                    else -> "Change the restart policy for both local containers. Recreating them restores the LAN defaults."
                })
            },
            confirmButton = {
                TextButton(onClick = { confirm = null; onIntent(ServerIntent.ManageHost(action)) }) { Text("Confirm") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}
