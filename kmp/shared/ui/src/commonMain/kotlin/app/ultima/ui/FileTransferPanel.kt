package app.ultima.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FileTransferControls(
    state: FileTransferView,
    devices: List<PairedDevice>,
    recipient: String?,
    onRecipient: (String) -> Unit,
    pickerBusy: Boolean,
    onIntent: (FileIntent) -> Unit,
    onChoose: (String) -> Unit,
) {
    ScreenSection("Files") {
        ScreenNote(
            "Choose a file to queue a private snapshot (up to 64 MiB). Received files download only after Save as; saved files are never opened automatically."
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RecipientPicker(devices, recipient, onRecipient)
            AppButton(
                onClick = { recipient?.let(onChoose) },
                enabled = recipient != null && !state.busy && !pickerBusy,
            ) {
                Text("Choose file to send")
            }
        }
        if (devices.isEmpty())
            ScreenNote("Refresh to load available devices. Pair another desktop if none are listed.")
        else if (recipient == null) ScreenNote("Choose a recipient before adding a file.")
        Text(
            "Transfers resume when this workspace reopens and reconnects. Save receipts are device reports; they do not confirm a file was opened or read.",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
        state.error?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        state.status.notice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    Spacer(Modifier.height(20.dp))
    FileSharingPanel(state, pickerBusy, onIntent, onChoose)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FileTransferCard(
    item: FileTransferItem,
    busy: Boolean,
    pickerBusy: Boolean,
    onIntent: (FileIntent) -> Unit,
    onSave: (String, String) -> Unit,
) {
    var revoke by remember(item.id, item.phase) { mutableStateOf(false) }
    ScreenSection {
        TransferHead(
            outgoing = item.direction == TransferDirection.OUTGOING,
            title = item.name,
            detail =
                (if (item.direction == TransferDirection.OUTGOING) "To " else "From ") +
                    item.peer +
                    " · ${fileSize(item.progress)} / ${fileSize(item.size)}",
        ) {
            when (item.phase) {
                TransferPhase.PREPARING,
                TransferPhase.QUEUED -> ScreenBadge("Waiting")
                TransferPhase.UPLOADING,
                TransferPhase.DOWNLOADING ->
                    ScreenBadge(
                        "${if (item.size == 0L) 100 else item.progress * 100 / item.size}%",
                        BadgeTone.BLUE,
                    )
                TransferPhase.UPLOADED -> ScreenBadge("On server", BadgeTone.GREEN)
                TransferPhase.AVAILABLE -> ScreenBadge("Ready", BadgeTone.BLUE)
                TransferPhase.DOWNLOADED -> ScreenBadge("Saved", BadgeTone.GREEN)
                TransferPhase.CANCEL_PENDING,
                TransferPhase.CANCELLED,
                TransferPhase.EXPIRED -> ScreenBadge("Ended")
                TransferPhase.FAILED -> ScreenBadge("Attention", BadgeTone.AMBER)
            }
        }
        Text(
            transferPhaseText(item),
            style = MaterialTheme.typography.labelLarge,
            color = WorkspaceStyle.muted,
        )
        if (
            item.direction == TransferDirection.OUTGOING &&
                !item.shareable &&
                item.phase != TransferPhase.PREPARING
        ) {
            Text(
                if (item.recipientSavedAt != null) "Recipient reports saved and verified"
                else "No save receipt yet",
                style = MaterialTheme.typography.labelLarge,
                color = WorkspaceStyle.muted,
            )
        }
        if (item.attached)
            Text(
                "Attached to a message",
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        if (item.direction == TransferDirection.INCOMING && item.receiptPending)
            Text(
                "Saved locally · receipt waiting to send",
                style = MaterialTheme.typography.bodySmall,
            )
        item.receiptNotice?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (
            item.phase in
                setOf(TransferPhase.QUEUED, TransferPhase.UPLOADING, TransferPhase.DOWNLOADING)
        )
            LinearProgressIndicator(
                progress = {
                    if (item.size == 0L) 1f
                    else (item.progress.toDouble() / item.size).toFloat().coerceIn(0f, 1f)
                },
                trackColor = WorkspaceStyle.line,
                modifier =
                    Modifier.fillMaxWidth().semantics {
                        contentDescription = "Transfer progress for ${item.name}"
                    },
            )
        if (item.phase == TransferPhase.DOWNLOADED)
            item.destination?.let {
                Text("Saved to $it", style = MaterialTheme.typography.bodySmall)
            }
        item.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InboxImageButton(item, busy || pickerBusy)
            if (item.savable) {
                AppButton(onClick = { onSave(item.id, item.name) }, enabled = !busy && !pickerBusy) {
                    Text(
                        if (item.phase == TransferPhase.DOWNLOADED) "Save another copy"
                        else "Save as…"
                    )
                }
            }
            if (item.phase == TransferPhase.FAILED)
                TextButton(onClick = { onIntent(FileIntent.Retry(item.id)) }, enabled = !busy) {
                    Text("Retry transfer")
                }
            if (
                item.direction == TransferDirection.OUTGOING && item.phase == TransferPhase.UPLOADED
            )
                TextButton(onClick = { revoke = true }, enabled = !busy) { Text("Revoke file") }
            else if (
                item.phase in
                    setOf(
                        TransferPhase.PREPARING,
                        TransferPhase.QUEUED,
                        TransferPhase.UPLOADING,
                        TransferPhase.DOWNLOADING,
                        TransferPhase.FAILED,
                    )
            )
                TextButton(onClick = { onIntent(FileIntent.Cancel(item.id)) }, enabled = !busy) {
                    Text("Cancel transfer")
                }
        }
    }
    if (revoke)
        AlertDialog(
            onDismissRequest = { revoke = false },
            title = { Text("Revoke this file?") },
            text = {
                Text(
                    "New server downloads will be blocked after the server confirms. Copies already downloaded or saved cannot be retracted."
                )
            },
            confirmButton = {
                AppButton(
                    onClick = {
                        onIntent(FileIntent.Cancel(item.id))
                        revoke = false
                    }
                ) {
                    Text("Confirm revoke file")
                }
            },
            dismissButton = { TextButton(onClick = { revoke = false }) { Text("Keep available") } },
        )
}

/**
 * The first line of an inbox entry in the design: an icon tile, the name with one line of detail,
 * and the state on the right.
 */
@Composable
internal fun TransferHead(
    outgoing: Boolean,
    title: String,
    detail: String,
    state: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp, 44.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                .border(1.dp, WorkspaceStyle.line, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val ink = WorkspaceStyle.muted
            Canvas(Modifier.size(18.dp).clearAndSetSemantics {}) {
                val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                val w = size.width
                val h = size.height
                if (outgoing) {
                    // An arrow leaving to the upper right.
                    drawLine(ink, Offset(w * 0.2f, h * 0.8f), Offset(w * 0.8f, h * 0.2f), stroke.width, StrokeCap.Round)
                    drawLine(ink, Offset(w * 0.4f, h * 0.2f), Offset(w * 0.8f, h * 0.2f), stroke.width, StrokeCap.Round)
                    drawLine(ink, Offset(w * 0.8f, h * 0.2f), Offset(w * 0.8f, h * 0.6f), stroke.width, StrokeCap.Round)
                } else {
                    // A sheet with two lines.
                    drawRoundRect(
                        ink,
                        Offset(w * 0.2f, h * 0.08f),
                        Size(w * 0.6f, h * 0.84f),
                        CornerRadius(w * 0.1f),
                        style = stroke,
                    )
                    drawLine(ink, Offset(w * 0.36f, h * 0.4f), Offset(w * 0.64f, h * 0.4f), stroke.width, StrokeCap.Round)
                    drawLine(ink, Offset(w * 0.36f, h * 0.62f), Offset(w * 0.64f, h * 0.62f), stroke.width, StrokeCap.Round)
                }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = WorkspaceStyle.muted)
        }
        state()
    }
}

val LocalInboxImage = staticCompositionLocalOf<((FileTransferItem) -> Unit)?> { null }

@Composable
internal fun InboxImageButton(item: FileTransferItem, busy: Boolean) {
    val preview = LocalInboxImage.current ?: return
    if (item.savable && previewableImage(item.name, item.size)) {
        AppOutlinedButton({ preview(item) }, enabled = !busy) { Text("View image") }
    }
}

/** A received file that can be saved now, also again after a save or a failed attempt. */
internal val FileTransferItem.savable
    get() =
        direction == TransferDirection.INCOMING &&
            phase in
                setOf(
                    TransferPhase.AVAILABLE,
                    TransferPhase.DOWNLOADED,
                    TransferPhase.CANCELLED,
                    TransferPhase.FAILED,
                )

/** What a transfer is doing now, in one line. */
internal fun transferPhaseText(item: FileTransferItem) =
    when (item.phase) {
        TransferPhase.PREPARING -> "Preparing private snapshot"
        TransferPhase.QUEUED -> "Queued locally"
        TransferPhase.UPLOADING -> "Uploading"
        TransferPhase.UPLOADED ->
            if (item.shareable) "Uploaded sharing source" else "Accepted by server"
        TransferPhase.AVAILABLE -> "Available — choose Save as to download"
        TransferPhase.DOWNLOADING -> "Downloading and verifying"
        TransferPhase.DOWNLOADED -> "Saved and verified"
        TransferPhase.CANCEL_PENDING -> "Cancellation waiting for server"
        TransferPhase.CANCELLED -> "Cancelled"
        TransferPhase.FAILED -> "Transfer needs attention"
        TransferPhase.EXPIRED -> "Server access ended or expired"
    }

internal fun fileSize(bytes: Long) =
    when {
        bytes < 1024 -> "$bytes B"
        bytes < 1048576 -> "${bytes/1024} KiB"
        else -> "${bytes/1048576} MiB"
    }
