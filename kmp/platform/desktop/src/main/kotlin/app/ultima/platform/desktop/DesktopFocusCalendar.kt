package app.ultima.platform.desktop

import app.ultima.domain.*
import java.time.*

/** Daily release uses the policy zone; gaps advance, repeated times use their first occurrence. */
class DesktopFocusCalendar : FocusCalendar {
    override val defaultZone: String
        get() = ZoneId.systemDefault().id

    override fun clock(time: Long, zoneId: String): String =
        try {
            Instant.ofEpochMilli(time)
                .atZone(ZoneId.of(zoneId))
                .toLocalTime()
                .withSecond(0)
                .withNano(0)
                .toString()
        } catch (_: DateTimeException) {
            throw FocusFailure("Choose a valid HH:mm time and IANA timezone.")
        }

    override fun day(now: Long, time: String, zoneId: String): FocusDay {
        try {
            val zone = ZoneId.of(zoneId)
            val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val local = date.atTime(LocalTime.parse(time))
            val offsets = zone.rules.getValidOffsets(local)
            val target =
                if (offsets.isEmpty())
                    requireNotNull(zone.rules.getTransition(local)).dateTimeAfter.atZone(zone)
                else ZonedDateTime.ofLocal(local, zone, offsets.first())
            return FocusDay(
                date.toString(),
                target.toInstant().toEpochMilli(),
                target.toString(),
                when {
                    offsets.isEmpty() ->
                        "Clock-change gap: release advances to the next valid time."
                    offsets.size > 1 -> "Repeated time: the first occurrence is used."
                    else -> null
                },
            )
        } catch (_: DateTimeException) {
            throw FocusFailure("Choose a valid HH:mm time and IANA timezone.")
        }
    }
}
