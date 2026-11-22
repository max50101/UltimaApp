package app.ultima.platform.desktop

import app.ultima.domain.LoginStartup
import app.ultima.domain.LoginStartupState
import java.nio.file.Files
import java.nio.file.Path

/**
 * XDG autostart entry for the current user. Written or removed only when the user changes the
 * setting; available only when the app runs from an installed package, whose launcher is known.
 */
class LinuxLoginStartup
internal constructor(private val autostart: Path, private val launcher: Path?) : LoginStartup {
    constructor() :
        this(
            (System.getenv("XDG_CONFIG_HOME")?.takeIf(String::isNotBlank)?.let(Path::of)
                    ?: Path.of(System.getProperty("user.home"), ".config"))
                .resolve("autostart"),
            // Set by the packaged launcher; absent when started from Gradle or an IDE.
            System.getProperty("jpackage.app-path")?.let(Path::of),
        )

    private val entry = autostart.resolve("ultima.desktop")

    // The desktop entry format needs quoting rules for unusual paths; such a path is not offered.
    private val command =
        launcher
            ?.takeIf { Files.isExecutable(it) }
            ?.toAbsolutePath()
            ?.toString()
            ?.takeIf { Regex("[A-Za-z0-9/._-]+").matches(it) }

    override fun state(): LoginStartupState {
        val enabled = Files.isRegularFile(entry)
        return LoginStartupState(
            command != null,
            enabled,
            when {
                command == null -> "Open at login is available in the installed app."
                enabled -> "Ultima opens when you log in to this computer."
                else -> "Ultima opens only when you start it."
            },
        )
    }

    override fun set(enabled: Boolean): LoginStartupState {
        if (enabled) {
            val path = checkNotNull(command) { "Open at login is unavailable" }
            Files.createDirectories(autostart)
            Files.writeString(
                entry,
                "[Desktop Entry]\nType=Application\nName=Ultima\nExec=$path\nX-GNOME-Autostart-enabled=true\n",
            )
        } else Files.deleteIfExists(entry)
        return state()
    }
}
