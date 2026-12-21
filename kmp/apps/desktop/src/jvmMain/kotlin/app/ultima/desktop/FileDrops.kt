package app.ultima.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.*
import androidx.compose.ui.graphics.Color
import app.ultima.domain.PairedDevice
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.util.UUID

/** Drag only an opaque, single-use reference. Never interpret clipboard text as a path or a command. */
internal class FileDrops {
    data class Drag(val from: FileLocation, val file: PublishedFile, val token: String = UUID.randomUUID().toString())
    data class Drop(val drag: Drag, val recipient: PairedDevice?)
    var active: Drag? = null
    var pending by mutableStateOf<Drop?>(null)

    fun accepts(recipient: PairedDevice?): Boolean {
        val drag = active ?: return false
        return (drag.from.local != null && recipient != null) || (drag.from.peer != null && recipient == null)
    }

    fun receive(token: String, recipient: PairedDevice?): Boolean {
        val drag = active ?: return false
        if (!accepts(recipient) || drag.token != token || pending != null) return false
        active = null
        pending = Drop(drag, recipient)
        return true
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.dragFile(drops: FileDrops, from: FileLocation, file: PublishedFile): Modifier =
    if (file.folder) this else dragAndDropSource {
        val drag = FileDrops.Drag(from, file)
        drops.active = drag
        DragAndDropTransferData(
            transferable = DragAndDropTransferable(StringSelection(drag.token)),
            supportedActions = listOf(DragAndDropTransferAction.Copy),
            onTransferCompleted = { if (drops.active === drag) drops.active = null },
        )
    }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.fileTarget(drops: FileDrops, recipient: PairedDevice?): Modifier {
    var hover by remember(drops, recipient?.id) { mutableStateOf(false) }
    val target = remember(drops, recipient?.id) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { hover = true }
            override fun onExited(event: DragAndDropEvent) { hover = false }
            override fun onEnded(event: DragAndDropEvent) { hover = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                hover = false
                val token = runCatching { event.awtTransferable.getTransferData(DataFlavor.stringFlavor) as String }
                    .getOrNull() ?: return false
                return drops.receive(token, recipient)
            }
        }
    }
    return background(if (hover) Color(0x330068dc) else Color.Transparent)
        .dragAndDropTarget({ drops.accepts(recipient) }, target)
}
