package app.ultima.presentation

import app.ultima.domain.*
import kotlin.test.*
import kotlinx.coroutines.*

class FocusPresenterTest {
    private class Policies : FocusRepository {
        var policy: FocusPolicy? = null
        val events = mutableListOf<String>()

        override suspend fun load() = policy

        override suspend fun save(
            policy: FocusPolicy,
            expectedRevision: Long,
            action: String,
            now: Long,
        ): FocusPolicy {
            check((this.policy?.revision ?: 0) == expectedRevision)
            events.add(action)
            return policy.copy(revision = expectedRevision + 1).also { this.policy = it }
        }

        override suspend fun record(action: String, now: Long) {
            events.add(action)
        }
    }

    private class Tasks : TaskRepository {
        var values = listOf(Task("task", "owner", TaskDraft("Work"), 0, 1))

        override suspend fun tasks() = values

        override suspend fun create(draft: TaskDraft): TaskMutation = error("unused")

        override suspend fun edit(
            id: String,
            expectedRevision: Long,
            draft: TaskDraft,
        ): TaskMutation = error("unused")

        override suspend fun move(
            id: String,
            expectedRevision: Long,
            status: TaskStatus,
            beforeId: String?,
        ): TaskMutation = error("unused")

        override suspend fun undo(change: UndoTask): TaskMutation = error("unused")
    }

    private class Enforcer : FocusEnforcer {
        var available = true
        var probes = 0
        var applied = 0
        var released = 0
        var game = false
        var running = false

        override suspend fun capability() = FocusCapability(available, emptyList(), "Capability")

        override suspend fun refreshCapability(): FocusCapability {
            probes++
            return capability()
        }

        override suspend fun apply(appIds: Set<String>): FocusEnforcement {
            applied++
            // Like the adapter: a running application is closed once, then stays closed.
            val closed = running
            running = false
            return FocusEnforcement(available, if (closed) 0 else 1, "Closed", closedNow = closed)
        }

        override suspend fun gameRunning(appIds: Set<String>) = game

        override suspend fun release() {
            released++
        }
    }

    private class Calendar : FocusCalendar {
        override val defaultZone = "UTC"

        override fun day(now: Long, time: String, zoneId: String) =
            FocusDay((now / 1000).toString(), now / 1000 * 1000 + 500, "20:00")

        override fun clock(time: Long, zoneId: String) = "at $time"
    }

    @Test
    fun offlineTimeReleaseOverrideExpiryAndAuditDoNotNeedAServer() = runBlocking {
        val policies = Policies()
        val enforcer = Enforcer()
        var now = 0L
        val presenter = FocusPresenter(policies, Tasks(), Calendar(), enforcer) { now }
        presenter.handle(FocusIntent.Save(FocusPolicy(tasksEnabled = false)))
        presenter.handle(FocusIntent.Activate)
        assertTrue(presenter.state.value.decision.block)
        assertTrue(enforcer.applied > 0)
        now = 600
        presenter.handle(FocusIntent.Reload)
        assertFalse(presenter.state.value.decision.block)
        now = 1000
        presenter.handle(FocusIntent.OverrideToday)
        assertFalse(presenter.state.value.decision.block)
        now = 2000
        presenter.handle(FocusIntent.Reload)
        assertTrue(presenter.state.value.decision.block)
        assertTrue("OVERRIDE_TODAY" in policies.events)
        presenter.close()
        assertTrue(enforcer.released > 0)
    }

    @Test
    fun taskSyncChangesReleaseAndReopenReblocksWithoutChangingMembership() = runBlocking {
        val policies = Policies()
        val tasks = Tasks()
        val enforcer = Enforcer()
        val presenter = FocusPresenter(policies, tasks, Calendar(), enforcer) { 0 }
        presenter.handle(
            FocusIntent.Save(FocusPolicy(taskIds = setOf("task"), timeEnabled = false))
        )
        presenter.handle(FocusIntent.Activate)
        tasks.values =
            listOf(tasks.values.single().copy(draft = TaskDraft("Work", status = TaskStatus.DONE)))
        presenter.handle(FocusIntent.Reload)
        assertFalse(presenter.state.value.decision.block)
        tasks.values = tasks.values + Task("new-task", "owner", TaskDraft("Unrelated task"), 1, 1)
        assertEquals(setOf("task"), presenter.state.value.policy.taskIds)
        tasks.values = tasks.values.map { it.copy(draft = it.draft.copy(status = TaskStatus.TODO)) }
        presenter.handle(FocusIntent.Reload)
        assertTrue(presenter.state.value.decision.block)
        presenter.handle(
            FocusIntent.Save(presenter.state.value.policy.copy(taskIds = setOf("new-task")))
        )
        assertNotNull(presenter.state.value.error)
        assertEquals(setOf("task"), requireNotNull(policies.policy).taskIds)
    }

    @Test
    fun unavailableAdapterCannotActivateOrClaimProtection() = runBlocking {
        val enforcer = Enforcer().apply { available = false }
        val presenter = FocusPresenter(Policies(), Tasks(), Calendar(), enforcer) { 0 }
        presenter.handle(FocusIntent.Save(FocusPolicy(tasksEnabled = false)))
        presenter.handle(FocusIntent.Activate)
        assertFalse(presenter.state.value.enforcement.available)
        assertFalse(presenter.state.value.policy.enabled)
        assertNotNull(presenter.state.value.error)
        Unit
    }

    @Test
    fun activationIsRefusedWhileAGameRunsAndEachCloseIsRecordedOnce() = runBlocking {
        val policies = Policies()
        val enforcer = Enforcer().apply { game = true }
        var now = 0L
        val presenter = FocusPresenter(policies, Tasks(), Calendar(), enforcer) { now }
        presenter.handle(FocusIntent.Save(FocusPolicy(tasksEnabled = false)))
        presenter.handle(FocusIntent.Activate)
        assertFalse(requireNotNull(policies.policy).enabled)
        assertTrue("game" in requireNotNull(presenter.state.value.error))
        assertEquals(0, enforcer.applied)
        enforcer.game = false
        enforcer.running = true
        presenter.handle(FocusIntent.Activate)
        assertEquals("at 0", presenter.state.value.lastClosed)
        now = 100
        presenter.handle(FocusIntent.Reload)
        assertEquals(1, policies.events.count { it == "APP_CLOSED" })
        assertEquals("at 0", presenter.state.value.lastClosed)
        enforcer.running = true // The user started the application again.
        presenter.handle(FocusIntent.Reload)
        assertEquals(2, policies.events.count { it == "APP_CLOSED" })
        assertEquals("at 100", presenter.state.value.lastClosed)
    }

    @Test
    fun retryServicesRequestsAFreshCapabilityProbeWithoutActivatingFocus() = runBlocking {
        val enforcer = Enforcer()
        val presenter = FocusPresenter(Policies(), Tasks(), Calendar(), enforcer) { 0 }
        presenter.handle(FocusIntent.Reload)
        assertEquals(1, enforcer.probes)
        assertEquals(0, enforcer.applied)
        assertFalse(presenter.state.value.policy.enabled)
    }

    @Test
    fun idleRefreshEmitsNothingAndOnlyIntentsMarkTheScreenBusy() = runBlocking {
        val saving = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val policies =
            object : FocusRepository {
                override suspend fun load(): FocusPolicy? = null

                override suspend fun save(
                    policy: FocusPolicy,
                    expectedRevision: Long,
                    action: String,
                    now: Long,
                ): FocusPolicy {
                    entered.complete(Unit)
                    saving.await()
                    return policy
                }

                override suspend fun record(action: String, now: Long) = Unit
            }
        val presenter = FocusPresenter(policies, Tasks(), Calendar(), Enforcer()) { 0 }
        val states = mutableListOf<FocusState>()
        val collector = launch(Dispatchers.Default) { presenter.state.collect { states.add(it) } }
        val loop = launch(Dispatchers.Default) { presenter.run() }
        withTimeout(3000) { while (presenter.state.value.loading) delay(10) }
        delay(100)
        val loaded = states.size
        delay(2300) // Two further one-second refreshes.
        assertEquals(loaded, states.size)
        assertTrue(states.none { it.busy })
        val intent =
            launch(Dispatchers.Default) {
                presenter.handle(FocusIntent.Save(FocusPolicy(tasksEnabled = false)))
            }
        entered.await()
        assertTrue(presenter.state.value.busy)
        saving.complete(Unit)
        intent.join()
        assertFalse(presenter.state.value.busy)
        loop.cancelAndJoin()
        collector.cancelAndJoin()
    }
}
