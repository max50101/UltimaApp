package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Reminder notifications on macOS through the `osascript` tool macOS ships (ADR-038). macOS shows
 * them under the name Script Editor, and whether they are allowed is that entry's setting, which
 * this adapter cannot read: an accepted notification may still be silenced.
 */
class MacNotifications(private val tool: Path = Path.of("/usr/bin/osascript")) :
    DesktopNotifications {
    override suspend fun availability(): NotificationAvailability =
        if (Files.isExecutable(tool))
            NotificationAvailability(
                true,
                "Notifications are sent through macOS as Script Editor. If none appear, open Script Editor once, then allow it under System Settings, Notifications.",
            )
        else
            NotificationAvailability(
                false,
                "Notifications need osascript, which this Mac does not provide. Tasks and timers remain available.",
            )

    override suspend fun submit(reminder: Reminder): NotificationSubmission =
        submit(reminder.title, "Task reminder · ${reminder.localDateTime} (${reminder.zoneId})")

    override suspend fun projectActivity(message: String): NotificationSubmission =
        submit("Ultima · Projects", message)

    override suspend fun connection(device: String): NotificationSubmission =
        submit("Remote access", "Connected · $device")

    private suspend fun submit(title: String, message: String): NotificationSubmission =
        try {
            // The script is fixed text. The time line and the title are handed over as arguments of
            // the script, never as part of it, so nothing in a title can run as AppleScript. The
            // time line goes first: it never starts with a dash, so the tool stops reading options
            // there and a title that looks like an option stays a title.
            val exit =
                run(
                    listOf(
                        tool.toString(),
                        "-e",
                        "on run argv",
                        "-e",
                        "display notification (item 1 of argv) with title \"Ultima\" subtitle (item 2 of argv)",
                        "-e",
                        "end run",
                        message,
                        title,
                    )
                )
            NotificationSubmission(
                exit == 0,
                if (exit == 0) "Submitted to macOS notifications."
                else "macOS rejected the reminder. Check notification settings and retry.",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            NotificationSubmission(
                false,
                "Could not submit the reminder. Check notification settings and retry.",
            )
        }

    private suspend fun run(arguments: List<String>): Int =
        runInterruptible(Dispatchers.IO) {
            val process =
                ProcessBuilder(arguments)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
            try {
                process.outputStream.close()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Notification command timed out" }
                process.exitValue()
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
}

fun desktopNotifications(): DesktopNotifications =
    if (System.getProperty("os.name").orEmpty().startsWith("Mac")) MacNotifications()
    else LinuxNotifications()
