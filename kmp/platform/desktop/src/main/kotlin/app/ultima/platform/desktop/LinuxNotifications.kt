package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

class LinuxNotifications : DesktopNotifications {
    private suspend fun run(arguments: List<String>): Pair<Int, String> =
        runInterruptible(Dispatchers.IO) {
            val process = ProcessBuilder(arguments).redirectErrorStream(true).start()
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    error("Desktop notification command timed out")
                }
                process.exitValue() to process.inputStream.bufferedReader().readText()
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

    override suspend fun availability(): NotificationAvailability {
        val toolsReady =
            withContext(Dispatchers.IO) {
                Files.isExecutable(Path.of("/usr/bin/notify-send")) &&
                    Files.isExecutable(Path.of("/usr/bin/gdbus"))
            }
        if (!toolsReady) {
            return NotificationAvailability(
                false,
                "Desktop notifications need notify-send and gdbus. Tasks and timers remain available.",
            )
        }
        return try {
            val result =
                run(
                    listOf(
                        "/usr/bin/gdbus",
                        "call",
                        "--session",
                        "--dest",
                        "org.freedesktop.Notifications",
                        "--object-path",
                        "/org/freedesktop/Notifications",
                        "--method",
                        "org.freedesktop.Notifications.GetServerInformation",
                    )
                )
            val ready = result.first == 0
            NotificationAvailability(
                ready,
                if (ready)
                    "Desktop notifications available. System notification settings may silence alerts."
                else
                    "Notifications unavailable in this session. Enable the desktop notification service, then retry.",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            NotificationAvailability(
                false,
                "Cannot reach desktop notifications. Check your session notification settings, then retry.",
            )
        }
    }

    override suspend fun submit(reminder: Reminder): NotificationSubmission =
        submit(reminder.title, "Task reminder · ${reminder.localDateTime} (${reminder.zoneId})")

    override suspend fun projectActivity(message: String): NotificationSubmission =
        submit("Ultima · Projects", message)

    override suspend fun connection(device: String): NotificationSubmission =
        submit("Remote access", "Connected · $device")

    private suspend fun submit(title: String, message: String): NotificationSubmission =
        try {
            // Pass data as arguments, never through a shell. Escape notification body markup.
            val body =
                message
                    .replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
            val result =
                run(listOf("/usr/bin/notify-send", "--app-name=Ultima", "--", title, body))
            NotificationSubmission(
                result.first == 0,
                if (result.first == 0) "Submitted to the desktop notification service."
                else "The desktop rejected the reminder. Check notification settings and retry.",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            NotificationSubmission(
                false,
                "Could not submit the reminder. Check notification settings and retry.",
            )
        }
}
