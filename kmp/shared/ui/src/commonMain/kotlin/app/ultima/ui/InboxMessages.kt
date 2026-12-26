package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.FileTransferItem
import app.ultima.domain.InboxDelivery
import app.ultima.domain.PairedDevice
import app.ultima.domain.TransferDirection
import app.ultima.domain.TransferPhase
import app.ultima.presentation.*

/** The Messages tab of Shared inbox: the text composer while it is open, then the messages. */
@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.inboxMessages(
    state: InboxState,
    composer: Boolean,
    onIntent: (InboxIntent) -> Unit,
    files: FileTransferView = FileTransferView(),
    pickerBusy: Boolean = false,
    attachFile: () -> Unit = {},
    saveFile: (String, String) -> Unit = { _, _ -> },
) {
    state.error?.let { error ->
        item {
            Text(
                error,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
    // Saving a file from its message reports here too, not only on Files.
    if (state.status.items.any { it.fileId != null })
        files.error?.let { error ->
            item {
                Text(
                    error,
                    Modifier.testTag("message-file-error"),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    if (composer)
        item {
            ScreenSection("Send text") {
                ScreenNote(
                    "Choose another paired device. Queued text survives app restarts and sends during automatic sync. Server delivery expires after seven days."
                )
                RecipientPicker(state.status.devices, state.recipient) {
                    onIntent(InboxIntent.Recipient(it))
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
                val attachment = state.attachment
                if (attachment != null)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            // Only the name: the folder it comes from is nobody else's business.
                            "Attached: " + fileName(attachment),
                            Modifier.testTag("inbox-attachment"),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        TextButton(
                            onClick = { onIntent(InboxIntent.Detach) },
                            enabled = !state.busy,
                        ) {
                            Text("Remove")
                        }
                    }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AppButton(
                        onClick = { onIntent(InboxIntent.Send) },
                        enabled =
                            !state.busy &&
                                state.status.devices.any { it.id == state.recipient } &&
                                (state.draft.isNotBlank() || attachment != null),
                    ) {
                        Text(if (attachment == null) "Queue text" else "Queue text and file")
                    }
                    if (files.status.linked)
                        AppOutlinedButton(
                            onClick = attachFile,
                            enabled = !state.busy && !pickerBusy,
                        ) {
                            Text(if (attachment == null) "Attach file" else "Choose another file")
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
        item { ScreenSection { Text(message, color = MaterialTheme.colorScheme.error) } }
    }
    if (state.status.items.isEmpty())
        item {
            // The design's blue note: what the inbox does with incoming text.
            Surface(
                Modifier.fillMaxWidth(),
                color = WorkspaceStyle.canvas,
                shape = RoundedCornerShape(9.dp),
                border = BorderStroke(1.dp, WorkspaceStyle.line),
            ) {
                Text(
                    "Your inbox is empty. Received text appears here; select it to copy. Nothing overwrites your clipboard.",
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = WorkspaceStyle.muted,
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
            if (item.text.isNotBlank())
                Surface(
                    Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    SelectionContainer { Text(item.text, Modifier.padding(14.dp)) }
                }
            item.fileId?.let { id ->
                MessageFile(
                    // Only a transfer in the message's own direction: a message cannot point
                    // at some other file this device happens to list.
                    files.status.items.firstOrNull {
                        it.id == id &&
                            it.direction ==
                                if (received) TransferDirection.INCOMING
                                else TransferDirection.OUTGOING
                    },
                    received,
                    files.busy || pickerBusy,
                    saveFile,
                )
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

/**
 * The file a message carries, as one line. The file is an ordinary transfer listed on Files; it is
 * missing here while it has not arrived, or once this device no longer lists it.
 */
@Composable
private fun MessageFile(
    file: FileTransferItem?,
    received: Boolean,
    busy: Boolean,
    saveFile: (String, String) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().testTag("message-file"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                file?.name ?: "Attached file",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                when {
                    file != null -> "${fileSize(file.size)} · ${transferPhaseText(file)}"
                    received ->
                        "Not on this device. It appears after the sender's upload finishes, unless the sender cancelled it."
                    else -> "No longer listed on this device."
                },
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        }
        if (file != null) InboxImageButton(file, busy)
        if (file != null && file.savable)
            AppOutlinedButton(onClick = { saveFile(file.id, file.name) }, enabled = !busy) {
                Text(if (file.phase == TransferPhase.DOWNLOADED) "Save another copy" else "Save as…")
            }
    }
}

/** One explicit choice among the account's other devices; nothing is chosen in advance. */
@Composable
internal fun RecipientPicker(
    devices: List<PairedDevice>,
    selected: String?,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AppOutlinedButton(onClick = { expanded = true }) {
            Text(devices.firstOrNull { it.id == selected }?.name ?: "Choose recipient")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            devices.forEach { device ->
                DropdownMenuItem(
                    text = { Text(device.name) },
                    onClick = {
                        onSelect(device.id)
                        expanded = false
                    },
                )
            }
        }
    }
}
