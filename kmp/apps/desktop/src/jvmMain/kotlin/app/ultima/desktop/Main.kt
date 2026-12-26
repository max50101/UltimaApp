package app.ultima.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.window.application
import app.ultima.platform.desktop.DesktopWorkspaces
import app.ultima.ui.Appearance
import app.ultima.ui.LocalAppearance
import app.ultima.ui.LocalAppearanceError
import app.ultima.ui.LocalChangeAppearance
import app.ultima.ui.ThemeMode
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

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

internal fun DesktopWorkspaces.appearanceSettings(): Appearance {
    val fields = readAppearance()
    fun mode(index: Int) = ThemeMode.entries.find { it.name == fields.getOrNull(index) }
    return Appearance(mode(0) ?: ThemeMode.LIGHT, mode(1) ?: ThemeMode.DARK)
}

@Composable
internal fun DesktopAppearance(preferences: DesktopWorkspaces, initial: Appearance, content: @Composable () -> Unit) {
    var current by remember(preferences) { mutableStateOf(initial) }
    var failed by remember(preferences) { mutableStateOf(false) }
    val updates = remember(preferences) { Channel<Appearance>(Channel.CONFLATED) }
    LaunchedEffect(updates) {
        for (next in updates) {
            failed = !withContext(Dispatchers.IO) {
                preferences.saveAppearance(next.workspace.name, next.terminal.name)
            }
        }
    }
    CompositionLocalProvider(
        LocalAppearance provides current,
        LocalAppearanceError provides failed,
        LocalChangeAppearance provides { next ->
            current = next
            updates.trySend(next)
        },
        content = content,
    )
}

private fun desktopMain() {
    val workspaces = desktopWorkspaces()
    val appearance = workspaces.appearanceSettings()
    application {
        val controller = remember { DesktopController(workspaces, DesktopSessionFactory()) }
        DesktopAppearance(workspaces, appearance) { DesktopApplication(controller, ::exitApplication) }
    }
}
