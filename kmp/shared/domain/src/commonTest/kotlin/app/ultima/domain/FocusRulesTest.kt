package app.ultima.domain

import kotlin.test.*

class FocusRulesTest {
    private val day = FocusDay("2030-01-01", 1000, "20:00")
    private val task = Task("task", "owner", TaskDraft("Work"), 0, 1)
    private val policy = FocusPolicy(enabled = true, taskIds = setOf(task.id))

    @Test
    fun anyAndAllUseOnlyEnabledConditions() {
        assertTrue(evaluateFocus(policy, listOf(task), 999, day).block)
        assertFalse(evaluateFocus(policy, listOf(task), 1000, day).block)
        assertTrue(
            evaluateFocus(policy.copy(match = FocusMatch.ALL), listOf(task), 1000, day).block
        )
        val done = task.copy(draft = task.draft.copy(status = TaskStatus.DONE))
        assertFalse(
            evaluateFocus(policy.copy(match = FocusMatch.ALL), listOf(done), 1000, day).block
        )
        assertFalse(
            evaluateFocus(
                    policy.copy(timeEnabled = false, match = FocusMatch.ALL),
                    listOf(done),
                    0,
                    day,
                )
                .block
        )
        assertFalse(
            evaluateFocus(
                    policy.copy(tasksEnabled = false, taskIds = emptySet()),
                    emptyList(),
                    1000,
                    day,
                )
                .block
        )
    }

    @Test
    fun emptyMissingDeletedAndReviewTasksNeverCompleteTheTaskCondition() {
        assertFailsWith<FocusFailure> { policy.copy(taskIds = emptySet()).validated() }
        assertTrue(evaluateFocus(policy.copy(timeEnabled = false), emptyList(), 999, day).block)
        for (status in listOf(TaskStatus.TODO, TaskStatus.IN_PROGRESS, TaskStatus.REVIEW)) {
            assertTrue(
                evaluateFocus(
                        policy.copy(timeEnabled = false),
                        listOf(task.copy(draft = task.draft.copy(status = status))),
                        999,
                        day,
                    )
                    .block
            )
        }
        val deleted = task.copy(deleted = true, draft = task.draft.copy(status = TaskStatus.DONE))
        assertTrue(evaluateFocus(policy.copy(timeEnabled = false), listOf(deleted), 999, day).block)
    }

    @Test
    fun overrideExpiresAtLocalMidnightAndReopenedTasksReblock() {
        val tasksOnly = policy.copy(timeEnabled = false)
        assertFalse(
            evaluateFocus(tasksOnly.copy(overrideDay = day.key), listOf(task), 0, day).block
        )
        assertTrue(
            evaluateFocus(tasksOnly.copy(overrideDay = "2029-12-31"), listOf(task), 0, day).block
        )
        assertFalse(
            evaluateFocus(
                    tasksOnly,
                    listOf(task.copy(draft = task.draft.copy(status = TaskStatus.DONE))),
                    0,
                    day,
                )
                .block
        )
        assertTrue(evaluateFocus(tasksOnly, listOf(task), 0, day).block)
    }

    @Test
    fun invalidRulesAndUnapprovedAppsAreRejected() {
        assertFailsWith<FocusFailure> {
            policy.copy(tasksEnabled = false, timeEnabled = false).validated()
        }
        assertFailsWith<FocusFailure> { policy.copy(releaseTime = "25:00").validated() }
        assertFailsWith<FocusFailure> { policy.copy(appIds = setOf("system-settings")).validated() }
        policy.copy(appIds = setOf("steam", "twitch", "youtube", "site:example.com")).validated()
        assertEquals("site:news.example.com", focusSiteId(" https://www.News.Example.com:443/a?b "))
        for (bad in listOf("", "localhost", "exa mple.com", "10.0.0.1", "a\");//.com", "-a.com"))
            assertNull(focusSiteId(bad), bad)
        assertFailsWith<FocusFailure> { policy.copy(appIds = setOf("site:\"x.com")).validated() }
        assertFailsWith<FocusFailure> {
            policy.copy(appIds = (1..51).map { "site:a$it.example.com" }.toSet()).validated()
        }
    }
}
