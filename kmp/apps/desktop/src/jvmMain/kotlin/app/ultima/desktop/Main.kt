package app.ultima.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.window.application
import app.ultima.platform.desktop.DesktopWorkspaces
import java.nio.file.Path

fun main(args: Array<String>) {
    if (args.singleOrNull() in setOf("--boot-terminal", "--enroll-boot-terminal")) {
        runBootTerminal(enroll = args.single() == "--enroll-boot-terminal")
        return
    }
    desktopMain()
}

internal fun desktopWorkspaces(): DesktopWorkspaces {
    val base =
        System.getenv("XDG_DATA_HOME")?.takeIf(String::isNotBlank)?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".local", "share")
    return DesktopWorkspaces(
        base.resolve("ultima/selected-workspace"),
        base.resolve("ultima"),
        System.getenv("ULTIMA_DATA_DIR")?.takeIf(String::isNotBlank)?.let(Path::of),
    )
}

private fun desktopMain() = application {
    val controller = remember { DesktopController(desktopWorkspaces(), DesktopSessionFactory()) }
    DesktopApplication(controller, ::exitApplication)
}
