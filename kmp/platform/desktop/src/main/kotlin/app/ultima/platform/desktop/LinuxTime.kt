package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** /proc/uptime includes suspend, unlike Linux CLOCK_MONOTONIC used by nanoTime. */
class LinuxTimerClock : TimerClock {
    override suspend fun now(): ClockSnapshot =
        withContext(Dispatchers.IO) {
            val bootId = Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).trim()
            val uptime =
                Files.readString(Path.of("/proc/uptime")).substringBefore(' ').toBigDecimal()
            ClockSnapshot(System.currentTimeMillis(), uptime.movePointRight(3).toLong(), bootId)
        }
}

class DesktopReminderCalendar(private val zone: ZoneId = ZoneId.systemDefault()) :
    ReminderCalendar {
    override val defaultZone: String
        get() = zone.id

    private val inputFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")

    override fun inputAt(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis).atZone(zone).format(inputFormat)

    override fun display(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis)
            .atZone(zone)
            .format(DateTimeFormatter.ofPattern("dd MMM uuuu, HH:mm"))

    override fun resolve(localDateTime: String, zoneId: String): ResolvedReminderTime {
        try {
            val targetZone = ZoneId.of(zoneId.trim())
            val local =
                LocalDateTime.parse(
                    localDateTime.trim(),
                    inputFormat.withResolverStyle(java.time.format.ResolverStyle.STRICT),
                )
            val offsets = targetZone.rules.getValidOffsets(local)
            val resolved =
                if (offsets.isEmpty()) {
                    val transition = requireNotNull(targetZone.rules.getTransition(local))
                    transition.dateTimeAfter.atZone(targetZone)
                } else ZonedDateTime.ofLocal(local, targetZone, offsets.first())
            val notice =
                when {
                    offsets.isEmpty() ->
                        "This time falls in a clock-change gap. Using the next valid time: ${resolved.format(inputFormat)}."
                    offsets.size > 1 ->
                        "This time occurs twice. Using the first occurrence (${resolved.offset})."
                    else -> null
                }
            return ResolvedReminderTime(
                resolved.toInstant().toEpochMilli(),
                resolved.format(inputFormat),
                targetZone.id,
                notice,
            )
        } catch (_: DateTimeException) {
            throw ReminderFailure(
                "Use YYYY-MM-DD HH:mm and a valid IANA timezone, for example Europe/Moscow."
            )
        }
    }
}
