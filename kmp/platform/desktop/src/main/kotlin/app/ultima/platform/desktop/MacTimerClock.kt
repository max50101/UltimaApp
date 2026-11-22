package app.ultima.platform.desktop

import app.ultima.domain.ClockSnapshot
import app.ultima.domain.TimerClock
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * macOS has no /proc. Time since boot, sleep included, is the wall clock minus the kernel's boot
 * time. Only the clock is adapted for macOS; focus, reminders, keyring and login start-up remain
 * Linux-only and report themselves unavailable there.
 */
class MacTimerClock(
    private val bootTime: () -> String = {
        val process = ProcessBuilder("/usr/sbin/sysctl", "-n", "kern.boottime").start()
        try {
            check(process.waitFor(5, TimeUnit.SECONDS)) { "sysctl did not answer" }
            process.inputStream.bufferedReader().readText()
        } finally {
            process.destroy()
        }
    }
) : TimerClock {
    override suspend fun now(): ClockSnapshot =
        withContext(Dispatchers.IO) {
            val bootMillis = macBootMillis(bootTime())
            val wall = System.currentTimeMillis()
            // The boot second identifies the boot; the kernel keeps it stable until restart.
            ClockSnapshot(wall, wall - bootMillis, "mac-${bootMillis / 1000}")
        }
}

/** Parses `{ sec = 1795250000, usec = 123456 } Sat Nov 21 ...` from `sysctl -n kern.boottime`. */
internal fun macBootMillis(output: String): Long {
    val match =
        Regex("""sec\s*=\s*(\d+),\s*usec\s*=\s*(\d+)""").find(output)
            ?: error("Unexpected kern.boottime format")
    return match.groupValues[1].toLong() * 1000 + match.groupValues[2].toLong() / 1000
}

fun desktopTimerClock(): TimerClock =
    if (System.getProperty("os.name").orEmpty().startsWith("Mac")) MacTimerClock()
    else LinuxTimerClock()
