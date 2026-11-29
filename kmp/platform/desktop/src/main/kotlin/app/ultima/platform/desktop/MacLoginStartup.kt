package app.ultima.platform.desktop

import app.ultima.domain.LoginStartup
import app.ultima.domain.LoginStartupState
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * A launch agent for the current user on macOS (ADR-038): a file in `~/Library/LaunchAgents` that
 * macOS reads at login. Written or removed only when the user changes the setting; available only
 * when the app was started by the bundle's launcher, whose path is then known.
 *
 * macOS lets the user switch a login item off in System Settings without removing this file, so
 * "enabled" here means the file is in place and starts this copy of Ultima.
 */
class MacLoginStartup
internal constructor(private val home: Path, launcher: Path?) : LoginStartup {
    constructor() :
        this(
            Path.of(System.getProperty("user.home")),
            // Set by ultima.command; absent when started from Gradle or an IDE.
            System.getProperty("ultima.launcher")?.takeIf(String::isNotBlank)?.let(Path::of),
        )

    private val agents = home.resolve("Library").resolve("LaunchAgents")

    private val entry = agents.resolve("$LABEL.plist")

    private val runnable = launcher?.takeIf { Files.isExecutable(it) }?.toAbsolutePath()

    // macOS does not let a program started at login read these folders without asking, and at
    // login nobody is asked: the start would fail without a word.
    private val guarded =
        runnable != null &&
            listOf("Downloads", "Documents", "Desktop").any { runnable.startsWith(home.resolve(it)) }

    // A control character cannot be written into the file; such a path is not offered.
    private val command =
        runnable?.takeUnless { guarded }?.toString()?.takeIf { path ->
            path.none { it.isISOControl() }
        }

    /** The file counts only when it starts this copy of Ultima. */
    private fun written(): Boolean =
        command != null &&
            try {
                Files.isRegularFile(entry) && program(command) in Files.readString(entry)
            } catch (_: java.io.IOException) {
                false
            }

    override fun state(): LoginStartupState {
        val enabled = written()
        return LoginStartupState(
            command != null,
            enabled,
            when {
                guarded ->
                    "Open at login needs the Ultima folder outside Downloads, Documents and Desktop."
                command == null ->
                    "Open at login is available when Ultima is started with ultima.command."
                enabled ->
                    "Ultima opens when you log in to this Mac. macOS can switch this off under System Settings, General, Login Items."
                Files.exists(entry) ->
                    "Open at login is set for another copy of Ultima. Switch it on to use this one."
                else -> "Ultima opens only when you start it."
            },
        )
    }

    override fun set(enabled: Boolean): LoginStartupState {
        if (enabled) {
            val path = checkNotNull(command) { "Open at login is unavailable" }
            Files.createDirectories(agents)
            Files.writeString(
                entry,
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                  <key>Label</key><string>$LABEL</string>
                  <key>ProgramArguments</key>${program(path)}
                  <key>RunAtLoad</key><true/>
                  <key>LimitLoadToSessionType</key><string>Aqua</string>
                </dict>
                </plist>
                """
                    .trimIndent() + "\n",
            )
            // macOS ignores a launch agent that others may write to.
            Files.setPosixFilePermissions(entry, PosixFilePermissions.fromString("rw-r--r--"))
        } else Files.deleteIfExists(entry)
        return state()
    }

    private fun program(path: String) = "<array><string>${xml(path)}</string></array>"

    private fun xml(text: String) =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private companion object {
        const val LABEL = "app.ultima.desktop"
    }
}

fun desktopLoginStartup(): LoginStartup =
    if (System.getProperty("os.name").orEmpty().startsWith("Mac")) MacLoginStartup()
    else LinuxLoginStartup()
