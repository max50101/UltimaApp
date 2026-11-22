package app.ultima.domain
import kotlin.test.*

class TimeRulesTest {
    private val segment = TimeSegment("segment", "session", "device", 10000, null, 500, "boot-a", 1000, 10000)
    @Test fun monotonicElapsedIncludesSleepAndIgnoresWallClockJumps() {
        val slept = advanceSegment(segment, ClockSnapshot(3_610_000, 3_601_000, "boot-a"))
        assertEquals(3_600_500L, slept.elapsedMillis)
        assertFalse(slept.estimated)
        val forward = advanceSegment(segment, ClockSnapshot(7_210_000, 2000, "boot-a"))
        assertEquals(1500L, forward.elapsedMillis)
        assertTrue(forward.clockChanged)
        val backward = advanceSegment(segment, ClockSnapshot(0, 2000, "boot-a"))
        assertEquals(1500L, backward.elapsedMillis)
    }
    @Test fun rebootEstimatesOnceAndThenUsesNewBootClock() {
        val recovered = advanceSegment(segment, ClockSnapshot(15000, 100, "boot-b"))
        assertEquals(5500L, recovered.elapsedMillis)
        assertTrue(recovered.estimated)
        val next = advanceSegment(recovered, ClockSnapshot(17000, 2100, "boot-b"))
        assertEquals(7500L, next.elapsedMillis)
        val wrongWall = advanceSegment(segment, ClockSnapshot(5000, 100, "boot-b"))
        assertEquals(500L, wrongWall.elapsedMillis)
        assertTrue(wrongWall.estimated)
    }
    @Test fun finalizedSegmentsAreImmutable() {
        val closed = advanceSegment(segment, ClockSnapshot(12000, 3000, "boot-a"), finish = true)
        assertEquals(closed, advanceSegment(closed, ClockSnapshot(999999, 9000, "boot-b"), finish = true))
    }
    @Test fun completionAsksWithoutChangingTimerOwnership() {
        val before = Task("task", "owner", TaskDraft("Task"), 1, 1)
        val done = before.copy(draft = before.draft.copy(status = TaskStatus.DONE))
        val timer = TrackedSession("timer", "task", "Task", 0, TimerStatus.RUNNING, 1, 0, false, false)
        assertTrue(completionNeedsTimerChoice(before, done, timer))
        assertFalse(completionNeedsTimerChoice(done, done, timer))
        assertFalse(completionNeedsTimerChoice(before, before.copy(draft = before.draft.copy(status = TaskStatus.REVIEW)), timer))
        assertFalse(completionNeedsTimerChoice(before, done, timer.copy(taskId = "other")))
        assertFalse(completionNeedsTimerChoice(before, done, timer.copy(status = TimerStatus.PAUSED)))
        assertFalse(completionNeedsTimerChoice(before, done.copy(deleted = true), timer))
    }
}
