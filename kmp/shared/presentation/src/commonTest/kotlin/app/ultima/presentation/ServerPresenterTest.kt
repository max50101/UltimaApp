package app.ultima.presentation

import app.ultima.domain.*
import kotlin.test.*
import kotlinx.coroutines.*

class ServerPresenterTest {
    private class Sync : ServerSync {
        var synchronizations = 0
        var failing = false
        var hold: CompletableDeferred<Unit>? = null
        val entered = CompletableDeferred<Unit>()

        override suspend fun synchronize() {
            synchronizations++
            hold?.let {
                entered.complete(Unit)
                it.await()
            }
            if (failing) throw IllegalStateException("offline")
        }

        override suspend fun status() = ServerStatus(account, connected = !failing)

        override suspend fun reconnect() = Unit

        override suspend fun logout() = Unit

        override suspend fun rebootstrap() = Unit

        override suspend fun loadPausedTimers(more: Boolean) = Unit

        override suspend fun finishTimer(id: String) = Unit

        override suspend fun resumeTimer(id: String) = Unit

        override suspend fun takeTimer() = Unit

        override suspend fun reviewTime(segmentId: String) = Unit

        var account: LinkedAccount? = null
        var approved = true
        var pairFailure: Exception? = null
        val pairs = mutableListOf<Pair<ServerConnection, String>>()
        var requests = emptyList<PairRequest>()
        val confirmed = mutableListOf<String>()

        override suspend fun pair(
            connection: ServerConnection,
            code: String,
            deviceName: String,
            linkGuest: Boolean,
            sessionOnly: Boolean,
        ): Boolean {
            pairs += connection to code
            pairFailure?.let { throw it }
            return approved
        }

        override suspend fun disconnect() = Unit

        override suspend fun resolve(taskId: String, keepLocal: Boolean) = Unit

        override suspend fun createPairing() = "ab".repeat(32)

        override suspend fun confirmPairing(id: String) {
            confirmed += id
            requests = emptyList()
        }

        override suspend fun devices() = emptyList<PairedDevice>() to requests

        override suspend fun revokeDevice(id: String) = Unit
    }

    @Test
    fun periodicSynchronizationNeverMarksTheScreenBusyButAUserActionDoes() = runBlocking {
        val sync = Sync().apply { failing = true }
        val presenter = ServerPresenter(sync, {}, { 0 })
        val states = mutableListOf<ServerState>()
        val collector = launch(Dispatchers.Default) { presenter.state.collect { states.add(it) } }
        val loop = launch(Dispatchers.Default) { presenter.run() }
        withTimeout(3000) { while (sync.synchronizations == 0 || presenter.state.value.error == null) delay(10) }
        delay(100)
        // A failed background attempt reports its error without ever disabling the controls.
        assertTrue(states.none { it.busy })
        assertNotNull(presenter.state.value.error)
        loop.cancelAndJoin()

        sync.failing = false
        sync.hold = CompletableDeferred()
        val action = launch(Dispatchers.Default) { presenter.handle(ServerIntent.SyncNow) }
        sync.entered.await()
        assertTrue(presenter.state.value.busy)
        assertNull(presenter.state.value.error)
        sync.hold!!.complete(Unit)
        action.join()
        assertFalse(presenter.state.value.busy)
        collector.cancelAndJoin()
    }

    private suspend fun until(what: String, condition: () -> Boolean) {
        withTimeoutOrNull(10_000) { while (!condition()) delay(20) } ?: fail("Timed out: $what")
    }

    @Test
    fun aJoiningDeviceWaitsByItselfUntilApprovedOrTheLinkStopsWorking() = runBlocking {
        val sync = Sync().apply { approved = false }
        val presenter = ServerPresenter(sync, {}, { 0 })
        val loop = launch(Dispatchers.Default) { presenter.run() }
        val link = PairingLink(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "ab".repeat(32)).encode()

        presenter.handle(ServerIntent.PairWithLink("not a link", "Laptop", true, true, false))
        assertContains(presenter.state.value.error.orEmpty(), "not an Ultima connection link")
        assertTrue(sync.pairs.isEmpty())

        presenter.handle(ServerIntent.PairWithLink(link, "Laptop", true, true, false))
        assertTrue(presenter.state.value.waitingApproval)
        // The server address and fingerprint come from the link, never from typed fields.
        assertEquals(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)) to "ab".repeat(32), sync.pairs.single())
        until("checks again by itself") { sync.pairs.size >= 2 }
        assertTrue(presenter.state.value.waitingApproval)
        sync.approved = true
        until("finishes without a second press") { !presenter.state.value.waitingApproval }
        assertNull(presenter.state.value.error)

        // An expired or refused link ends the wait with its reason.
        sync.approved = false
        presenter.handle(ServerIntent.PairWithLink(link, "Laptop", true, true, false))
        sync.pairFailure = SyncFailure("This connection link or code is invalid, already used or expired.")
        until("stops waiting") { !presenter.state.value.waitingApproval }
        assertContains(presenter.state.value.error.orEmpty(), "expired")
        val attempts = sync.pairs.size
        delay(2500)
        assertEquals(attempts, sync.pairs.size)

        sync.pairFailure = null
        presenter.handle(ServerIntent.PairWithLink(link, "Laptop", true, true, false))
        presenter.handle(ServerIntent.CancelPairing)
        assertFalse(presenter.state.value.waitingApproval)
        loop.cancelAndJoin()
    }

    @Test
    fun aConnectedDeviceOffersOneLinkAndSeesTheRequestWithoutRefreshing() = runBlocking {
        val connection = ServerConnection("https://192.168.0.100:8443", "cd".repeat(32))
        val sync = Sync().apply { account = LinkedAccount(connection, "a", "Personal", "d", "Desktop") }
        var clock = 1_000L
        val presenter = ServerPresenter(sync, {}, { clock }, deviceName = "workstation")
        assertEquals("workstation", presenter.state.value.defaultDeviceName)
        val loop = launch(Dispatchers.Default) { presenter.run() }

        presenter.handle(ServerIntent.CreateCode)
        val shown = PairingLink.parse(presenter.state.value.pairingLink!!)
        assertEquals(connection, shown.connection)
        assertEquals("ab".repeat(32), shown.code)
        assertEquals(300, presenter.state.value.pairingSecondsLeft)

        sync.requests = listOf(PairRequest("r1", "MacBook"), PairRequest("r2", "Stranger"))
        until("request appears by itself") { presenter.state.value.status.requests.size == 2 }
        presenter.handle(ServerIntent.Decline("r2"))
        delay(2500)
        assertEquals(listOf("r1"), presenter.state.value.status.requests.map { it.id })
        presenter.handle(ServerIntent.Confirm("r1"))
        assertEquals(listOf("r1"), sync.confirmed)
        assertNull(presenter.state.value.pairingLink)

        // A link that nobody used disappears when its five minutes are over.
        presenter.handle(ServerIntent.CreateCode)
        clock += 299_000
        until("counts down") { presenter.state.value.pairingSecondsLeft in 1..2 }
        clock += 2_000
        until("expires") { presenter.state.value.pairingLink == null }
        loop.cancelAndJoin()
    }

    private class Joining : AccountJoining {
        val started = mutableListOf<Pair<String, AccountId>>()
        var progress = JoinProgress(JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE)
        var failure: Exception? = null
        var cancelled = 0
        var requests = emptyList<JoinApproval>()
        val allowed = mutableListOf<String>()
        val declined = mutableListOf<String>()

        override suspend fun startJoin(
            endpoint: String,
            accountId: AccountId,
            deviceName: String,
            linkGuest: Boolean,
            sessionOnly: Boolean,
        ): JoinProgress {
            started += endpoint to accountId
            return JoinProgress(JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE)
        }

        override suspend fun advanceJoin(): JoinProgress {
            failure?.let { throw it }
            return progress
        }

        override suspend fun cancelJoin() {
            cancelled++
        }

        override suspend fun joinRequests() = requests

        override suspend fun allowJoin(id: String) {
            allowed += id
            requests = emptyList()
        }

        override suspend fun declineJoin(id: String) {
            declined += id
            requests = emptyList()
        }
    }

    private class Discovery(var found: List<String>) : ServerDiscovery {
        override suspend fun announce(endpoint: String) = awaitCancellation()

        override suspend fun browse(millis: Long) = found
    }

    @Test
    fun aNewDeviceFindsTheServerJoinsByAccountIdAndShowsTheCodeUntilAllowed() = runBlocking {
        val sync = Sync()
        val joining = Joining()
        val discovery = Discovery(listOf("https://192.168.0.100:8443"))
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = joining, discovery = discovery)
        assertTrue(presenter.state.value.joinAvailable)
        assertFalse(ServerPresenter(sync, {}, { 0 }).state.value.joinAvailable)
        val loop = launch(Dispatchers.Default) { presenter.run() }

        presenter.handle(ServerIntent.FindServers)
        assertEquals(JoinView(JoinStage.ENTER, listOf("https://192.168.0.100:8443")), presenter.state.value.join)

        // A mistyped ID never reaches the server.
        presenter.handle(ServerIntent.StartJoin("https://192.168.0.100:8443", "48211903", "Mac", true, false))
        assertContains(presenter.state.value.error.orEmpty(), "nine digits")
        assertTrue(joining.started.isEmpty())
        assertEquals(JoinStage.ENTER, presenter.state.value.join?.stage)

        presenter.handle(ServerIntent.StartJoin("https://192.168.0.100:8443", "482 119-034", "Mac", true, false))
        assertEquals("https://192.168.0.100:8443" to AccountId("482119034"), joining.started.single())
        assertEquals(JoinStage.WAITING, presenter.state.value.join?.stage)
        assertNull(presenter.state.value.error)

        joining.progress = JoinProgress(JoinRequestState.READY_TO_COMPARE, Long.MAX_VALUE, "048213")
        until("shows the code by itself") { presenter.state.value.join?.code == "048213" }
        assertEquals(JoinStage.COMPARE, presenter.state.value.join?.stage)

        joining.progress = JoinProgress(JoinRequestState.ALLOWED, Long.MAX_VALUE, "048213")
        until("joins by itself") { presenter.state.value.join == null }
        assertNull(presenter.state.value.error)

        // Declined on the other device: the code is gone and the user can try again.
        presenter.handle(ServerIntent.FindServers)
        presenter.handle(ServerIntent.StartJoin("https://192.168.0.100:8443", "482119034", "Mac", true, false))
        joining.progress = JoinProgress(JoinRequestState.DECLINED, Long.MAX_VALUE)
        until("ends declined") { presenter.state.value.join?.stage == JoinStage.DECLINED }
        assertNull(presenter.state.value.join?.code)

        // A failure of the exchange itself ends it with its reason.
        presenter.handle(ServerIntent.FindServers)
        presenter.handle(ServerIntent.StartJoin("https://192.168.0.100:8443", "482119034", "Mac", true, false))
        joining.failure = SyncFailure("The answer of the other device changed. Start joining again.")
        until("ends failed") { presenter.state.value.join?.stage == JoinStage.FAILED }
        assertContains(presenter.state.value.error.orEmpty(), "changed")

        // Nothing found on the network: the form opens without servers, for a typed address.
        discovery.found = emptyList()
        presenter.handle(ServerIntent.FindServers)
        assertEquals(JoinView(JoinStage.ENTER), presenter.state.value.join)
        presenter.handle(ServerIntent.CancelJoin)
        assertNull(presenter.state.value.join)
        assertEquals(1, joining.cancelled)
        loop.cancelAndJoin()
    }

    @Test
    fun aConnectedDeviceSeesJoinRequestsByItselfAndAllowsOrDeclinesThem() = runBlocking {
        val connection = ServerConnection("https://192.168.0.100:8443", "cd".repeat(32))
        val sync = Sync().apply { account = LinkedAccount(connection, "a", "Personal", "d", "Desktop") }
        val joining = Joining()
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = joining)
        val loop = launch(Dispatchers.Default) { presenter.run() }
        until("connected") { presenter.state.value.status.connected }

        joining.requests =
            listOf(
                JoinApproval("j1", "Mac", JoinRequestState.READY_TO_COMPARE, Long.MAX_VALUE, "048213"),
                JoinApproval("j0", "Old", JoinRequestState.EXPIRED, 0),
            )
        until("request appears by itself") { presenter.state.value.joinApprovals.isNotEmpty() }
        // Finished requests are not offered.
        assertEquals(listOf("j1"), presenter.state.value.joinApprovals.map { it.id })
        presenter.handle(ServerIntent.AllowJoin("j1"))
        assertEquals(listOf("j1"), joining.allowed)
        assertTrue(presenter.state.value.joinApprovals.isEmpty())

        joining.requests = listOf(JoinApproval("j2", "Stranger", JoinRequestState.WAITING_FOR_REVEAL, Long.MAX_VALUE))
        until("second request appears") { presenter.state.value.joinApprovals.isNotEmpty() }
        presenter.handle(ServerIntent.DeclineJoin("j2"))
        assertEquals(listOf("j2"), joining.declined)
        assertTrue(presenter.state.value.joinApprovals.isEmpty())
        loop.cancelAndJoin()
    }
}
