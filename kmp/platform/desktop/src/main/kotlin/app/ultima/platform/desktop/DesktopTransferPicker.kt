package app.ultima.platform.desktop

import app.ultima.domain.SyncFailure
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageOutputStream
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Dialogs select paths only; cache/download publication is owned by the transfer repository. */
suspend fun chooseTransferFile(save: Boolean, suggestedName: String? = null, imagesOnly: Boolean = false): Path? =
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
                    if (imagesOnly) {
                        dialogTitle = "Attach image to Codex"
                        isAcceptAllFileFilterUsed = false
                        fileFilter = javax.swing.filechooser.FileNameExtensionFilter("PNG or JPEG", "png", "jpg", "jpeg")
                    }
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

/** Read only on Paste. Snapshot pixels once so the confirmed image survives clipboard changes. */
suspend fun pasteTransferImage(clipboard: Clipboard? = null): ByteArray = withContext(Dispatchers.IO) {
    val source = clipboard ?: Toolkit.getDefaultToolkit().systemClipboard
    if (!source.isDataFlavorAvailable(DataFlavor.imageFlavor))
        throw SyncFailure("Copy an image or take a screenshot to the clipboard first.")
    val image = source.getData(DataFlavor.imageFlavor) as Image
    val width = image.getWidth(null)
    val height = image.getHeight(null)
    if (width <= 0 || height <= 0) throw SyncFailure("Image unavailable. Copy it again.")
    if (width > 16384 || height > 16384 || width.toLong() * height > 16_000_000)
        throw SyncFailure("Image too large. Copy a smaller area or send the saved file.")
    val pixels = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val graphics = pixels.createGraphics()
    try {
        graphics.composite = java.awt.AlphaComposite.Src
        check(graphics.drawImage(image, 0, 0, null))
    } finally { graphics.dispose() }
    val png = ByteArrayOutputStream()
    MemoryCacheImageOutputStream(png).use { check(ImageIO.write(pixels, "png", it)) }
    png.toByteArray()
}
