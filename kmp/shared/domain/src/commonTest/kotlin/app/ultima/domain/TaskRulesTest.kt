package app.ultima.domain
import kotlin.test.*
class TaskRulesTest {
    private fun task(status: TaskStatus, deleted: Boolean = false) = Task("id", "owner", TaskDraft("Title", status = status), 1, 1, deleted)
    @Test fun onlyDoneSatisfiesFocusTaskCondition() {
        TaskStatus.entries.forEach { status -> assertEquals(status == TaskStatus.DONE, selectedTasksComplete(setOf("id"), listOf(task(status)))) }
        assertFalse(selectedTasksComplete(emptySet(), listOf(task(TaskStatus.DONE))))
        assertFalse(selectedTasksComplete(setOf("missing"), listOf(task(TaskStatus.DONE))))
        assertFalse(selectedTasksComplete(setOf("id"), listOf(task(TaskStatus.DONE, true))))
        assertFalse(selectedTasksComplete(setOf("id", "missing"), listOf(task(TaskStatus.DONE))))
    }
    @Test fun validatesCalendarDatesAndTaskLimits() {
        assertEquals("2028-02-29", TaskDraft(" Valid ", plannedDate = "2028-02-29").validated().plannedDate)
        listOf("2027-02-29", "2026-13-01", "0000-01-01", "2026-04-31").forEach { date ->
            assertFailsWith<TaskFailure.Invalid> { TaskDraft("Title", plannedDate = date).validated() }
        }
        assertFailsWith<TaskFailure.Invalid> { TaskDraft("Title", estimateMinutes = "0").validated() }
        assertFailsWith<TaskFailure.Invalid> { TaskDraft("Title", estimateMinutes = "infinite").validated() }
        assertFailsWith<TaskFailure.Invalid> { TaskDraft("x".repeat(201)).validated() }
    }
}
