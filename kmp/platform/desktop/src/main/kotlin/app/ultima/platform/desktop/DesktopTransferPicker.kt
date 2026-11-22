package app.ultima.platform.desktop

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** Dialogs select paths only; cache/download publication is owned by the transfer repository. */
suspend fun chooseTransferFile(save: Boolean, suggestedName: String? = null): Path? =
    suspendCancellableCoroutine { continuation ->
        val current = AtomicReference<JFileChooser?>()
        continuation.invokeOnCancellation {
            SwingUtilities.invokeLater { current.get()?.cancelSelection() }
        }
        SwingUtilities.invokeLater {
            if (!continuation.isActive) return@invokeLater
            val chooser =
                JFileChooser().apply {
                    dialogTitle =
                        if (save) "Save received file — choose a new filename"
                        else "Choose a file to send"
                    fileSelectionMode = JFileChooser.FILES_ONLY
                    if (save && suggestedName != null) selectedFile = java.io.File(suggestedName)
                }
            current.set(chooser)
            val result = if (save) chooser.showSaveDialog(null) else chooser.showOpenDialog(null)
            if (continuation.isActive)
                continuation.resume(
                    if (result == JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath()
                    else null
                )
        }
    }
