package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ultima.domain.JoinCheck
import app.ultima.presentation.*

/**
 * Joining an account by its ID on a new device (ADR-032): the server is found on the local
 * network, the user types the account ID, and both devices show a check code that the user
 * compares on the connected device. The connection link stays the alternative below.
 *
 * A workspace that is linked but not connected signs in again as the same device (ADR-034): its
 * server, account ID and name are known, so nothing is searched or typed, and its records already
 * belong to the account, so that consent is not asked again.
 */
@Composable
internal fun AccountJoinCard(state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val join = state.join
    var accountId by remember { mutableStateOf("") }
    var name by remember(state.defaultDeviceName) { mutableStateOf(state.defaultDeviceName) }
    var chosen by remember { mutableStateOf<String?>(null) }
    var typed by remember { mutableStateOf("https://") }
    var linkGuest by remember { mutableStateOf(false) }
    var sessionOnly by remember { mutableStateOf(false) }
    val linked = state.status.account
    // The server is looked for as soon as the card appears; after Cancel the user asks again.
    LaunchedEffect(linked == null) { if (linked == null && state.join == null) onIntent(ServerIntent.FindServers) }
    Surface(
        Modifier.fillMaxWidth().softShadow(MaterialTheme.shapes.large).testTag("account-join"),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (linked != null) "Sign in again with your account ID" else "Join my account",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            when {
                linked != null && join?.stage == null -> {
                    val known = state.status.accountNumber
                    ScreenNote(
                        "This device is not connected. Sign in again as ${linked.deviceName} on ${linked.connection.endpoint}: a connected device of your account shows a check code and allows it. The previous sign-in of this device stops working."
                    )
                    if (known != null) Text("Account ID ${known.display}", Modifier.testTag("rejoin-account-id"))
                    else
                        OutlinedTextField(
                            accountId,
                            { accountId = it },
                            label = { Text("Account ID") },
                            placeholder = { Text("482 119 034") },
                            singleLine = true,
                            enabled = !state.busy,
                            modifier = Modifier.fillMaxWidth().testTag("account-id"),
                        )
                    ConsentCheck(sessionOnly, "Keep credentials only until the app closes (sign in again next time)", !state.busy) {
                        sessionOnly = it
                    }
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    AppButton(
                        onClick = {
                            onIntent(
                                ServerIntent.StartJoin(
                                    linked.connection.endpoint,
                                    known?.digits ?: accountId,
                                    linked.deviceName,
                                    false,
                                    sessionOnly,
                                )
                            )
                        },
                        enabled = !state.busy && (known != null || accountId.isNotBlank()),
                        modifier = Modifier.testTag("rejoin"),
                    ) {
                        Text("Sign in again")
                    }
                }
                else -> when (join?.stage) {
                null -> {
                    ScreenNote("Use the account ID shown on a device that is already connected, under Server & devices.")
                    AppButton(onClick = { onIntent(ServerIntent.FindServers) }, enabled = !state.busy) {
                        Text("Join my account")
                    }
                }
                JoinStage.SEARCHING -> Waiting("Looking for your server on this network…")
                JoinStage.ENTER -> {
                    val servers = join.servers
                    val endpoint =
                        when {
                            servers.isEmpty() -> typed.trim()
                            chosen in servers -> chosen.orEmpty()
                            else -> servers.first()
                        }
                    ScreenNote("Enter the account ID shown on a device that is already connected, under Server & devices.")
                    OutlinedTextField(
                        accountId,
                        { accountId = it },
                        label = { Text("Account ID") },
                        placeholder = { Text("482 119 034") },
                        singleLine = true,
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth().testTag("account-id"),
                    )
                    OutlinedTextField(
                        name,
                        { name = it },
                        label = { Text("Device name") },
                        singleLine = true,
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    when (servers.size) {
                        0 -> {
                            ScreenNote("No server was found on this network. Enter its address, or use a connection link below.")
                            OutlinedTextField(
                                typed,
                                { typed = it.trim() },
                                label = { Text("Server address") },
                                singleLine = true,
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        1 -> ScreenNote("Server found: ${servers.single()}")
                        else -> {
                            ScreenNote("Several servers were found. Choose the one your other device uses:")
                            servers.forEach { server ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .selectable(server == endpoint, enabled = !state.busy, role = Role.RadioButton) {
                                            chosen = server
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(server == endpoint, onClick = null, enabled = !state.busy)
                                    Text(server, Modifier.padding(vertical = 8.dp))
                                }
                            }
                        }
                    }
                    TextButton(onClick = { onIntent(ServerIntent.FindServers) }, enabled = !state.busy) {
                        Text("Search again")
                    }
                    ConsentCheck(linkGuest, "Link this workspace and its existing local records to this account", !state.busy) {
                        linkGuest = it
                    }
                    ConsentCheck(sessionOnly, "Keep credentials only until the app closes (join again next time)", !state.busy) {
                        sessionOnly = it
                    }
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AppButton(
                            onClick = {
                                onIntent(ServerIntent.StartJoin(endpoint, accountId, name, linkGuest, sessionOnly))
                            },
                            enabled =
                                !state.busy && linkGuest && accountId.isNotBlank() && name.isNotBlank() &&
                                    endpoint.removePrefix("https://").isNotBlank(),
                        ) {
                            Text("Join")
                        }
                        TextButton(onClick = { onIntent(ServerIntent.CancelJoin) }, enabled = !state.busy) {
                            Text("Cancel")
                        }
                    }
                }
                JoinStage.WAITING -> {
                    Waiting("Now go to a connected device of your account, with Ultima open, and press Show the number there.")
                    CancelJoin(state, onIntent)
                }
                JoinStage.COMPARE -> {
                    Text("Check code", style = MaterialTheme.typography.labelLarge, color = WorkspaceStyle.muted)
                    Text(
                        JoinCheck.displayCode(join.code.orEmpty()),
                        Modifier.testTag("join-code"),
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    ScreenNote(
                        "Your connected device shows a code too. If both are the same, press Allow there. If they differ, press Decline there: something else may be posing as your server."
                    )
                    CancelJoin(state, onIntent)
                }
                JoinStage.DECLINED, JoinStage.EXPIRED, JoinStage.FAILED -> {
                    Text(
                        when (join.stage) {
                            JoinStage.DECLINED -> "The request was declined on your other device."
                            JoinStage.EXPIRED -> "The request expired before it was allowed."
                            else -> state.error ?: "Joining stopped."
                        },
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AppButton(
                            // A linked workspace has nothing to search for: back to its first step.
                            onClick = { onIntent(if (linked != null) ServerIntent.CancelJoin else ServerIntent.FindServers) },
                            enabled = !state.busy,
                        ) {
                            Text("Try again")
                        }
                        TextButton(onClick = { onIntent(ServerIntent.CancelJoin) }, enabled = !state.busy) {
                            Text("Close")
                        }
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun Waiting(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(text, Modifier.weight(1f))
    }
}

@Composable
private fun CancelJoin(state: ServerState, onIntent: (ServerIntent) -> Unit) {
    TextButton(onClick = { onIntent(ServerIntent.CancelJoin) }, enabled = !state.busy) { Text("Cancel") }
}
