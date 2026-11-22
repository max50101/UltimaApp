package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@Composable
internal fun FileSharingPanel(
    state: FileTransferView,
    pickerBusy: Boolean,
    onIntent: (FileIntent) -> Unit,
    onChoose: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf("") }
    val sources = state.status.items.filter { it.shareable && it.phase == TransferPhase.UPLOADED }
    val source = sources.firstOrNull { it.id == selected }
    ScreenSection("Share with another user") {
        ScreenNote(
            "Both accounts must use this backend. Upload a sharing source, then enter the recipient's one-use receive code to grant their account access."
        )
        AppButton(onClick = { onChoose("@share") }, enabled = !state.busy && !pickerBusy) {
            Text("Choose file to share")
        }
        Box {
            AppOutlinedButton(
                onClick = { expanded = true },
                enabled = sources.isNotEmpty() && !state.busy,
            ) {
                Text(source?.name ?: "Choose uploaded sharing source")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                sources.forEach { item ->
                    DropdownMenuItem(
                        text = { Text(item.name) },
                        onClick = {
                            selected = item.id
                            expanded = false
                        },
                    )
                }
            }
        }
        OutlinedTextField(
            code,
            { code = it.trim().take(64) },
            label = { Text("Recipient's receive code") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        AppButton(
            onClick = { source?.let { onIntent(FileIntent.Grant(it.id, code)) } },
            enabled = source != null && Regex("[0-9a-f]{64}").matches(code) && !state.busy,
        ) {
            Text("Grant account access")
        }
        Text(
            "The recipient chooses Save as. Revocation stops future server chunks after confirmation; copies already downloaded cannot be retracted.",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
    }
    Spacer(Modifier.height(20.dp))
    ScreenSection("Receive from another user") {
        ScreenNote(
            "Generate a code and send it to the intended sender. It grants one file to your account; any of your paired devices can explicitly save it."
        )
        AppOutlinedButton(onClick = { onIntent(FileIntent.ReceiveCode) }, enabled = !state.busy) {
            Text("Create receive code")
        }
        state.status.sharing.code?.let { invitation ->
            SelectionContainer { Text(invitation.code) }
            Text(
                "One use · expires 10 minutes after generation. This is not a public download link.",
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        }
        state.status.sharing.notice?.let {
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun SharedGrantCard(item: FileGrantItem, busy: Boolean, onIntent: (FileIntent) -> Unit) {
    var confirm by remember(item.id) { mutableStateOf(false) }
    ScreenSection {
        TransferHead(true, item.fileName, "Account access for ${item.peer}") {
            when {
                item.revokePending -> ScreenBadge("Revoking", BadgeTone.AMBER)
                item.state == "ACTIVE" -> ScreenBadge("Shared", BadgeTone.GREEN)
                else -> ScreenBadge("Ended")
            }
        }
        Text(
            if (item.revokePending) "Revocation waiting for server"
            else
                when (item.state) {
                    "ACTIVE" -> "Access granted"
                    "REVOKED" -> "Access revoked"
                    else -> "Delivery expired or unavailable"
                },
            style = MaterialTheme.typography.labelLarge,
            color = WorkspaceStyle.muted,
        )
        if (item.savedAt != null)
            Text(
                "Recipient account reports saved and verified",
                style = MaterialTheme.typography.labelLarge,
                color = WorkspaceStyle.muted,
            )
        if (item.state == "ACTIVE" && !item.revokePending)
            TextButton(onClick = { confirm = true }, enabled = !busy) {
                Text("Revoke account access")
            }
    }
    if (confirm)
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Revoke account access?") },
            text = {
                Text(
                    "New downloads stop after server confirmation. Saved copies cannot be retracted."
                )
            },
            confirmButton = {
                AppButton(
                    onClick = {
                        onIntent(FileIntent.RevokeGrant(item.id))
                        confirm = false
                    }
                ) {
                    Text("Confirm revoke access")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Keep access") } },
        )
}
