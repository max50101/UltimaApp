package app.ultima.ui

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import app.ultima.domain.PairedDevice
import app.ultima.presentation.*

/** The Files tab of Shared inbox: sending and sharing while the composer is open, then every file. */
internal fun LazyListScope.inboxFiles(
    files: FileTransferView,
    devices: List<PairedDevice>,
    recipient: String?,
    onRecipient: (String) -> Unit,
    composer: Boolean,
    pickerBusy: Boolean,
    onFiles: (FileIntent) -> Unit,
    chooseFile: (String) -> Unit,
    saveFile: (String, String) -> Unit,
) {
    if (composer)
        item {
            FileTransferControls(
                files,
                devices,
                recipient?.takeIf { id -> devices.any { it.id == id } },
                onRecipient,
                pickerBusy,
                onFiles,
                chooseFile,
            )
        }
    else {
        files.error?.let { error ->
            item {
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        files.status.notice?.let { item { Text(it, color = WorkspaceStyle.muted) } }
    }
    val granted = files.status.sharing.grants.filter { !it.incoming }
    if (granted.isEmpty() && files.status.items.isEmpty())
        item {
            ScreenSection {
                ScreenNote(
                    "No files yet. A received file appears here and downloads only when you preview or save it."
                )
            }
        }
    items(granted, key = { "grant-${it.id}" }) { grant -> SharedGrantCard(grant, files.busy, onFiles) }
    items(files.status.items, key = { "file-${it.id}" }) { file ->
        FileTransferCard(file, files.busy, pickerBusy, onFiles, saveFile)
    }
}
