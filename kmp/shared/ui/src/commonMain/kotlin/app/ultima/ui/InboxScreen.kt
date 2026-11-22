package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.InboxDelivery
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InboxScreen(
    state: InboxState,
    onIntent: (InboxIntent) -> Unit,
    files: FileTransferView = FileTransferView(),
    onFiles: (FileIntent) -> Unit = {},
    pickerBusy: Boolean = false,
    chooseFile: (String) -> Unit = {},
    saveFile: (String, String) -> Unit = { _, _ -> },
) {
    var expanded by remember { mutableStateOf(false) }
    var composerOpen by remember { mutableStateOf(false) }
    ScreenSurface {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item {
                ScreenHeading(
                    "Shared inbox",
                    "Pick up a note or file wherever you continue.",
                    eyebrow = "BETWEEN YOUR DEVICES",
                ) {
                    AppButton(
                        onClick = { composerOpen = !composerOpen },
                        enabled = state.status.linked,
                    ) {
                        Text(if (composerOpen) "Close composer" else "Send something")
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (state.status.linked)
                        TextButton(
                            onClick = { onIntent(InboxIntent.Refresh) },
                            enabled = !state.busy,
                        ) {
                            Text("Refresh inbox")
                        }
                    if (files.status.linked)
                        TextButton(
                            onClick = { onFiles(FileIntent.Refresh) },
                            enabled = !files.busy,
                        ) {
                            Text("Refresh files")
                        }
                }
                if (!composerOpen) {
                    files.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    files.status.notice?.let { Text(it, color = WorkspaceStyle.muted) }
                }
            }
            state.error?.let { error ->
                item {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            if (!state.status.linked)
                item {
                    ScreenSection {
                        ScreenNote("Pair this workspace in Server to send and receive text and files.")
                    }
                }
            else {
                if (composerOpen)
                    item {
                        ScreenSection("Send text") {
                            ScreenNote(
                                "Choose another paired device. Queued text survives app restarts and sends during automatic sync. Server delivery expires after seven days."
                            )
                            Box {
                                AppOutlinedButton(onClick = { expanded = true }) {
                                    Text(
                                        state.status.devices
                                            .firstOrNull { it.id == state.recipient }
                                            ?.name ?: "Choose recipient"
                                    )
                                }
                                DropdownMenu(
                                    expanded = expanded,
                                    onDismissRequest = { expanded = false },
                                ) {
                                    state.status.devices.forEach { device ->
                                        DropdownMenuItem(
                                            text = { Text(device.name) },
                                            onClick = {
                                                onIntent(InboxIntent.Recipient(device.id))
                                                expanded = false
                                            },
                                        )
                                    }
                                }
                            }
                            if (state.status.devices.isEmpty())
                                ScreenNote(
                                    "Refresh the inbox to load available devices. Pair another desktop if none are listed."
                                )
                            OutlinedTextField(
                                state.draft,
                                { onIntent(InboxIntent.Draft(it)) },
                                label = { Text("Text to send") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                maxLines = 8,
                                supportingText = {
                                    Text(
                                        "Up to 16 KiB. Clipboard contents are never read automatically."
                                    )
                                },
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                AppButton(
                                    onClick = { onIntent(InboxIntent.Send) },
                                    enabled =
                                        !state.busy &&
                                            state.status.devices.any { it.id == state.recipient } &&
                                            state.draft.isNotBlank(),
                                ) {
                                    Text("Queue text")
                                }
                                TextButton(
                                    onClick = { onIntent(InboxIntent.Retry) },
                                    enabled = !state.busy,
                                ) {
                                    Text("Retry failed sends")
                                }
                            }
                            Text(
                                "Server acceptance and device receipt are separate. Neither confirms the message was read.",
                                style = MaterialTheme.typography.bodySmall,
                                color = WorkspaceStyle.muted,
                            )
                        }
                    }
                state.status.notice?.let { message ->
                    item {
                        ScreenSection { Text(message, color = MaterialTheme.colorScheme.error) }
                    }
                }
                if (files.status.linked) {
                    if (composerOpen)
                        item {
                            FileTransferControls(
                                files,
                                state.recipient?.takeIf { id ->
                                    state.status.devices.any { it.id == id }
                                },
                                pickerBusy,
                                onFiles,
                                chooseFile,
                            )
                        }
                    items(
                        files.status.sharing.grants.filter { !it.incoming },
                        key = { "grant-${it.id}" },
                    ) { grant ->
                        SharedGrantCard(grant, files.busy, onFiles)
                    }
                    items(files.status.items, key = { "file-${it.id}" }) { file ->
                        FileTransferCard(file, files.busy, pickerBusy, onFiles, saveFile)
                    }
                }
                item { Text("Recent text", style = MaterialTheme.typography.titleLarge) }
                if (state.status.items.isEmpty())
                    item {
                        // The design's blue note: what the inbox does with incoming text.
                        Surface(
                            Modifier.fillMaxWidth(),
                            color = Color(0xFFF4F6FC),
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(1.dp, Color(0xFFE1E6F2)),
                        ) {
                            Text(
                                "Your inbox is empty. Received text appears here; select it to copy. Nothing overwrites your clipboard.",
                                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFF5C6D88),
                            )
                        }
                    }
                items(state.status.items, key = { it.id }) { item ->
                    ScreenSection {
                        val received = item.status == InboxDelivery.RECEIVED
                        TransferHead(!received, (if (received) "From " else "To ") + item.peer, "Text") {
                            when (item.status) {
                                InboxDelivery.QUEUED -> ScreenBadge("Waiting")
                                InboxDelivery.SENT ->
                                    if (item.receivedAt != null)
                                        ScreenBadge("Delivered", BadgeTone.GREEN)
                                    else ScreenBadge("On server", BadgeTone.BLUE)
                                InboxDelivery.RECEIVED -> ScreenBadge("Received", BadgeTone.GREEN)
                                InboxDelivery.CANCELLED -> ScreenBadge("Ended")
                                else -> ScreenBadge("Attention", BadgeTone.AMBER)
                            }
                        }
                        Text(
                            when (item.status) {
                                InboxDelivery.QUEUED -> "Queued locally"
                                InboxDelivery.SENT ->
                                    if (item.receivedAt != null) "Recipient device reports received"
                                    else "Sent to server · no receive receipt yet"
                                InboxDelivery.RECEIVED -> "Received · select text to copy"
                                InboxDelivery.CANCELLED -> "Cancelled locally"
                                else -> "Send failed"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = WorkspaceStyle.muted,
                        )
                        item.receiptNotice?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                        Surface(
                            Modifier.fillMaxWidth(),
                            color = Color(0xFFF6F6F9),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            SelectionContainer { Text(item.text, Modifier.padding(14.dp)) }
                        }
                        item.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (item.status in setOf(InboxDelivery.QUEUED, InboxDelivery.FAILED))
                            TextButton(
                                onClick = { onIntent(InboxIntent.Cancel(item.id)) },
                                enabled = !state.busy,
                            ) {
                                Text("Cancel queued send")
                            }
                    }
                }
            }
        }
    }
}
