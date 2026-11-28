package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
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
import app.ultima.domain.PairedDevice
import app.ultima.presentation.*

/** The Messages tab of Shared inbox: the text composer while it is open, then the messages. */
@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.inboxMessages(
    state: InboxState,
    composer: Boolean,
    onIntent: (InboxIntent) -> Unit,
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
        item { ScreenSection { Text(message, color = MaterialTheme.colorScheme.error) } }
    }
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
