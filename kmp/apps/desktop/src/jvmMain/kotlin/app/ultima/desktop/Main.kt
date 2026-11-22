package app.ultima.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.window.application
import app.ultima.platform.desktop.DesktopWorkspaces
import java.nio.file.Path

fun main() = application {
    val controller = remember {
        val base =
            System.getenv("XDG_DATA_HOME")?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), ".local", "share")
        val selection =
            DesktopWorkspaces(
                base.resolve("ultima/selected-workspace"),
                base.resolve("ultima"),
                System.getenv("ULTIMA_DATA_DIR")?.takeIf(String::isNotBlank)?.let(Path::of),
            )
        DesktopController(selection, DesktopSessionFactory())
    }
    DesktopApplication(controller, ::exitApplication)
}
