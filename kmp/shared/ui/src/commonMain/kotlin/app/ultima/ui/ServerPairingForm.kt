package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.ultima.domain.ServerConnection
import app.ultima.presentation.*

@Composable
internal fun ServerPairingForm(
    state: ServerState,
    form: ServerPairingFormState,
    onIntent: (ServerIntent) -> Unit,
) {
    val linked = state.status.account
    Surface(
        Modifier.fillMaxWidth().softShadow(MaterialTheme.shapes.large),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                when {
                    linked != null -> "Reconnect this workspace"
                    state.joinAvailable -> "Or connect with a link"
                    else -> "Connect this workspace"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            ScreenNote(
                "On a device that is already connected choose Add a device, copy the link and paste it here. For the very first device use what the server command prints."
            )
            OutlinedTextField(
                form.link,
                { form.link = it.trim() },
                label = { Text("Connection link") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                enabled = !state.busy && !state.waitingApproval,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                form.name,
                { form.name = it },
                label = { Text("Device name") },
                singleLine = true,
                enabled = !state.busy && !state.waitingApproval,
                modifier = Modifier.fillMaxWidth(),
            )
            if (linked == null)
                ConsentCheck(
                    form.linkGuest,
                    "Link this workspace and its existing local records to this account",
                    !state.busy,
                ) {
                    form.linkGuest = it
                }
            ConsentCheck(
                form.sessionOnly,
                "Keep credentials only until the app closes (re-pair next time)",
                !state.busy,
            ) {
                form.sessionOnly = it
            }
            Text(
                "Otherwise Ultima uses the Linux Secret Service keyring through secret-tool. Credentials are never stored in the workspace database.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { form.advanced = !form.advanced }) {
                Text(
                    if (form.advanced) "Hide manual details"
                    else "Advanced: enter details manually"
                )
            }
            if (form.advanced) {
                OutlinedTextField(
                    form.endpoint,
                    { form.endpoint = it.trim() },
                    label = { Text("Server URL") },
                    enabled = linked == null && !state.busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    form.code,
                    { form.code = it.trim() },
                    label = { Text("One-use pairing code") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    form.pin,
                    { form.pin = it.trim() },
                    label = { Text("Trusted SHA-256 certificate fingerprint (optional)") },
                    enabled = linked == null && !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Leave the fingerprint empty for a publicly trusted certificate. For a self-signed server, obtain its fingerprint through a trusted channel; the hostname and expiry must also match.",
                    style = MaterialTheme.typography.bodySmall,
                )
                ConsentCheck(
                    form.allowHttp,
                    "Allow HTTP development connection on 127.0.0.1 or ::1",
                    linked == null && !state.busy,
                ) {
                    form.allowHttp = it
                }
            }
            if (state.waitingApproval)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        "Waiting for approval on your other device. This finishes by itself.",
                        Modifier.weight(1f),
                    )
                    TextButton(onClick = { onIntent(ServerIntent.CancelPairing) }) {
                        Text("Cancel")
                    }
                }
            else
                AppButton(
                    onClick = {
                        if (form.link.isNotBlank())
                            onIntent(
                                ServerIntent.PairWithLink(
                                    form.link,
                                    form.name,
                                    form.linkGuest,
                                    form.sessionOnly,
                                    form.allowHttp,
                                )
                            )
                        else
                            onIntent(
                                ServerIntent.Pair(
                                    ServerConnection(
                                        form.endpoint.trimEnd('/'),
                                        form.pin,
                                        form.allowHttp,
                                    ),
                                    form.code,
                                    form.name,
                                    form.linkGuest,
                                    form.sessionOnly,
                                )
                            )
                    },
                    enabled =
                        !state.busy &&
                            form.name.isNotBlank() &&
                            (form.link.isNotBlank() ||
                                (form.advanced && form.code.isNotBlank()) ||
                                state.error != null),
                ) {
                    Text("Connect")
                }
        }
    }
}

@Composable
internal fun ConsentCheck(
    checked: Boolean,
    label: String,
    enabled: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onChecked,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(label, Modifier.weight(1f).padding(vertical = 8.dp))
    }
}
