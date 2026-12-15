package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ultima.domain.InboxDelivery
import app.ultima.domain.TransferDirection
import app.ultima.domain.TransferPhase
import app.ultima.presentation.*

private enum class InboxTab {
    MESSAGES,
    FILES,
}

/** Shared inbox: text on one tab and files on the other, each with its own composer. */
@Composable
fun InboxScreen(
    state: InboxState,
    onIntent: (InboxIntent) -> Unit,
    files: FileTransferView = FileTransferView(),
    onFiles: (FileIntent) -> Unit = {},
    pickerBusy: Boolean = false,
    chooseFile: (String) -> Unit = {},
    saveFile: (String, String) -> Unit = { _, _ -> },
    attachFile: () -> Unit = {},
    startWithFiles: Boolean = false,
) {
    var tab by rememberSaveable { mutableStateOf(if (startWithFiles) InboxTab.FILES else InboxTab.MESSAGES) }
    var composing by rememberSaveable { mutableStateOf<InboxTab?>(null) }
    var fileRecipient by rememberSaveable { mutableStateOf<String?>(null) }
    val onMessages = tab == InboxTab.MESSAGES
    val linked = if (onMessages) state.status.linked else files.status.linked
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
                        onClick = { composing = if (composing == tab) null else tab },
                        enabled = linked,
                    ) {
                        Text(
                            when {
                                composing == tab -> "Close composer"
                                onMessages -> "New message"
                                else -> "Send a file"
                            }
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    InboxTabChip(
                        "Messages",
                        state.status.items.count {
                            it.status == InboxDelivery.QUEUED || it.status == InboxDelivery.FAILED
                        },
                        state.error != null,
                        onMessages,
                        "inbox-tab-messages",
                    ) {
                        tab = InboxTab.MESSAGES
                    }
                    InboxTabChip(
                        "Files",
                        files.status.items.count {
                            it.direction == TransferDirection.INCOMING &&
                                it.phase == TransferPhase.AVAILABLE
                        },
                        files.error != null,
                        !onMessages,
                        "inbox-tab-files",
                    ) {
                        tab = InboxTab.FILES
                    }
                    if (linked)
                        TextButton(
                            onClick = {
                                if (onMessages) onIntent(InboxIntent.Refresh)
                                else onFiles(FileIntent.Refresh)
                            },
                            enabled = if (onMessages) !state.busy else !files.busy,
                        ) {
                            Text("Refresh")
                        }
                }
            }
            if (!linked)
                item {
                    ScreenSection {
                        ScreenNote("Pair this workspace in Server to send and receive text and files.")
                    }
                }
            else if (onMessages)
                inboxMessages(
                    state,
                    composing == InboxTab.MESSAGES,
                    onIntent,
                    files,
                    pickerBusy,
                    attachFile,
                    saveFile,
                )
            else
                inboxFiles(
                    files,
                    state.status.devices,
                    fileRecipient,
                    { fileRecipient = it },
                    composing == InboxTab.FILES,
                    pickerBusy,
                    onFiles,
                    chooseFile,
                    saveFile,
                )
        }
    }
}

/** A tab with what waits on it: a count of entries, or a mark when only an error does. */
@Composable
private fun InboxTabChip(
    name: String,
    waiting: Int,
    failed: Boolean,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                when {
                    waiting > 0 -> "$name · $waiting"
                    failed -> "$name · !"
                    else -> name
                }
            )
        },
        modifier = Modifier.testTag(tag).semantics { role = Role.Tab },
    )
}
