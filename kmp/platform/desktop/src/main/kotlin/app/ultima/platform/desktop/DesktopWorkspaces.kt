package app.ultima.platform.desktop

import java.nio.file.*
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

interface WorkspaceSelection {
    fun initial(): Path

    fun select(directory: Path): Boolean
}

/** Non-secret selected-workspace preference. Account databases remain in distinct directories. */
class DesktopWorkspaces(
    private val preference: Path,
    private val fallback: Path,
    private val override: Path? = null,
) : WorkspaceSelection {
    override fun initial(): Path =
        override
            ?: try {
                if (Files.isRegularFile(preference)) Path.of(Files.readString(preference))
                else fallback
            } catch (_: java.io.IOException) {
                fallback
            } catch (_: InvalidPathException) {
                fallback
            }

    override fun select(directory: Path): Boolean {
        if (override != null)
            return true // Explicit ULTIMA_DATA_DIR is authoritative across launches.
        return try {
            Files.createDirectories(preference.parent)
            val temporary = Files.createTempFile(preference.parent, "workspace-", ".tmp")
            Files.writeString(temporary, directory.toAbsolutePath().normalize().toString())
            try {
                Files.move(
                    temporary,
                    preference,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, preference, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: java.io.IOException) {
            false
        }
    }
}

suspend fun chooseWorkspaceDirectory(title: String, initial: Path?): Path? =
    suspendCancellableCoroutine { continuation ->
        val current = AtomicReference<JFileChooser?>()
        continuation.invokeOnCancellation {
            SwingUtilities.invokeLater { current.get()?.cancelSelection() }
        }
        SwingUtilities.invokeLater {
            if (!continuation.isActive) return@invokeLater
            val chooser =
                JFileChooser(initial?.toFile()).apply {
                    dialogTitle = title
                    fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                    isAcceptAllFileFilterUsed = false
                }
            current.set(chooser)
            val result =
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION)
                    chooser.selectedFile.toPath()
                else null
            if (continuation.isActive) continuation.resume(result)
        }
    }
