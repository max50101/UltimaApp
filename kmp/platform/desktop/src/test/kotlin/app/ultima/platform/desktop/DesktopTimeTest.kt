package app.ultima.platform.desktop
import app.ultima.domain.ReminderFailure
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.ZoneId
import kotlin.test.*

class DesktopTimeTest {
    private val calendar = DesktopReminderCalendar(ZoneId.of("UTC"))
    @Test fun timezoneAndDstAreExplicit() {
        val gap = calendar.resolve("2027-03-28 02:30", "Europe/Berlin")
        assertEquals(Instant.parse("2027-03-28T01:00:00Z").toEpochMilli(), gap.epochMillis)
        assertEquals("2027-03-28 03:00", gap.localDateTime)
        assertNotNull(gap.notice)
        val overlap = calendar.resolve("2027-10-31 02:30", "Europe/Berlin")
        assertEquals(Instant.parse("2027-10-31T00:30:00Z").toEpochMilli(), overlap.epochMillis)
        assertTrue(overlap.notice.orEmpty().contains("first occurrence"))
    }
    @Test fun invalidCalendarInputDoesNotBecomeASilentDifferentDate() {
        assertFailsWith<ReminderFailure> { calendar.resolve("2027-02-29 12:00", "UTC") }
        assertFailsWith<ReminderFailure> { calendar.resolve("2027-03-28 02:30", "Not/AZone") }
        assertFailsWith<ReminderFailure> { calendar.resolve("tomorrow", "UTC") }
    }
    @Test fun linuxClockIsComparableAcrossReadersWithinOneBoot() = runBlocking {
        val first = LinuxTimerClock().now()
        val second = LinuxTimerClock().now()
        assertEquals(first.bootId, second.bootId)
        assertTrue(second.elapsedMillis >= first.elapsedMillis)
        assertTrue(first.elapsedMillis > 0)
    }
    @Test fun macClockDerivesTimeSinceBootFromTheKernelBootTime() = runBlocking {
        assertEquals(1_795_250_000_123, macBootMillis("{ sec = 1795250000, usec = 123456 } Sat Nov 21 10:00:00 2026\n"))
        assertFailsWith<IllegalStateException> { macBootMillis("unknown") }
        val bootSecond = System.currentTimeMillis() / 1000 - 3600
        val snapshot = MacTimerClock { "{ sec = $bootSecond, usec = 0 } now" }.now()
        assertEquals("mac-$bootSecond", snapshot.bootId)
        assertTrue(snapshot.elapsedMillis in 3_599_000..3_602_000)
    }
}
