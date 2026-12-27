package app.ultima.presentation

import app.ultima.domain.*
import kotlin.test.*
import kotlinx.coroutines.*

class ServerPresenterTest {
    @Test
    fun devicePollDuringSlowSyncReadsFreshPresenceWhenSyncFinishes() = runBlocking {
        val sync = Sync()
        val presenter = ServerPresenter(sync, {}, { 0 })
        val pc = PairedDevice("pc", "PC", false, seenSecondsAgo = 70)
        sync.listedDevices = listOf(pc)
        presenter.handle(ServerIntent.SyncNow)
        presenter.handle(ServerIntent.PollDevices)
        assertEquals(70L, presenter.state.value.status.devices.single().seenSecondsAgo)
        val release = CompletableDeferred<Unit>()
        sync.hold = release
        val work = launch { presenter.handle(ServerIntent.SyncNow) }
        sync.entered.await()
        val poll = launch(start = CoroutineStart.UNDISPATCHED) { presenter.handle(ServerIntent.PollDevices) }
        sync.listedDevices = listOf(pc.copy(seenSecondsAgo = 1))
        release.complete(Unit)
        work.join()
        poll.join()
        assertEquals(1L, presenter.state.value.status.devices.single().seenSecondsAgo)
    }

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

        var listedDevices = emptyList<PairedDevice>()
        var devicesFailure: Exception? = null

        override suspend fun devices(): Pair<List<PairedDevice>, List<PairRequest>> {
            devicesFailure?.let { throw it }
            return listedDevices to requests
        }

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
        val link = PairingLink(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "ab".repeat(32)).encode()

        // Check local validation before a successful background sync can clear the error.
        presenter.handle(ServerIntent.PairWithLink("not a link", "Laptop", true, true, false))
        assertContains(presenter.state.value.error.orEmpty(), "not an Ultima connection link")
        assertTrue(sync.pairs.isEmpty())

        val loop = launch(start = CoroutineStart.UNDISPATCHED) { presenter.run() }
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

        var listFailure: Exception? = null
        var listed = 0
        var warning: String? = null
        var declineFailure: Exception? = null

        override suspend fun joinRequests(): List<JoinApproval> {
            listed++
            listFailure?.let { throw it }
            return requests
        }

        override suspend fun joinWarning() = warning.also { warning = null }

        val answered = mutableListOf<String>()
        var answerFailure: Exception? = null

        override suspend fun answerJoin(id: String) {
            answerFailure?.let { throw it }
            answered += id
        }

        override suspend fun allowJoin(id: String) {
            allowed += id
            requests = emptyList()
        }

        override suspend fun declineJoin(id: String) {
            declineFailure?.let { throw it }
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

    /** ADR-042. The secret here is made-up digits. */
    private class Confirming : KeyConfirming {
        var secret: String? = "ef".repeat(32)
        val used = mutableListOf<String?>()
        var comparisons = 0
        var check: KeyCheck? = null
        val answers = mutableListOf<Boolean>()

        override suspend fun newLinkSecret() = secret

        var dropped = 0
        var late = false

        override suspend fun dropLinkSecret() {
            dropped++
        }

        override suspend fun useLinkSecret(secret: String?) {
            used += secret
        }

        override suspend fun startKeyComparison(): JoinProgress {
            comparisons++
            return JoinProgress(JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE)
        }

        override suspend fun keyCheck() = check

        override suspend fun answerKeyCheck(same: Boolean) {
            answers += same
            check = null
            if (late && same) throw SyncFailure("That comparison is too old to count. Nothing was confirmed; compare a number again.")
        }
    }

    @Test
    fun theLinkCarriesASecretPartThatGoesToTheKeyStoreOfThisSessionAndNotToPairing() = runBlocking {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "a", "Personal", "d", "Desktop")
        val sync = Sync().apply { this.account = account }
        val confirming = Confirming()
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = Joining(), confirming = confirming)
        assertTrue(presenter.state.value.confirmAvailable)
        assertFalse(ServerPresenter(sync, {}, { 0 }).state.value.confirmAvailable)

        // The device that shows the link puts the secret part into it.
        presenter.handle(ServerIntent.CreateCode)
        val shown = PairingLink.parse(assertNotNull(presenter.state.value.pairingLink))
        assertEquals("ef".repeat(32), shown.secret)
        assertEquals("ab".repeat(32), shown.code)
        // A device without keys still makes a link, of the old form.
        confirming.secret = null
        presenter.handle(ServerIntent.CreateCode)
        assertNull(PairingLink.parse(assertNotNull(presenter.state.value.pairingLink)).secret)

        // The device that pastes it keeps the secret part aside and pairs with the code alone.
        val link = PairingLink(account.connection, "ab".repeat(32), "12".repeat(32)).encode()
        presenter.handle(ServerIntent.PairWithLink(link, "Laptop", true, false, false))
        assertEquals(listOf<String?>("12".repeat(32)), confirming.used)
        assertEquals(account.connection to "ab".repeat(32), sync.pairs.single())
        // An old link clears what an earlier attempt left.
        presenter.handle(ServerIntent.PairWithLink(PairingLink(account.connection, "ab".repeat(32)).encode(), "Laptop", true, false, false))
        assertEquals(listOf("12".repeat(32), null), confirming.used)
        // Typed details have no secret part either.
        presenter.handle(ServerIntent.Pair(account.connection, "ab".repeat(32), "Laptop", true, false))
        assertEquals(listOf("12".repeat(32), null, null), confirming.used)
    }

    @Test
    fun aConnectedDeviceComparesANumberAndIsAskedItselfWhetherItWasTheSame() = runBlocking {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "a", "Personal", "d", "Desktop")
        val sync = Sync().apply { this.account = account }
        val joining = Joining()
        val confirming = Confirming()
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = joining, confirming = confirming)
        val loop = launch(Dispatchers.Default) { presenter.run() }
        until("connects") { presenter.state.value.status.connected }

        presenter.handle(ServerIntent.CompareNumber)
        assertEquals(1, confirming.comparisons)
        assertEquals(JoinStage.WAITING, presenter.state.value.join?.stage)
        // Nothing of joining an account is started for it.
        assertTrue(joining.started.isEmpty())

        joining.progress = JoinProgress(JoinRequestState.READY_TO_COMPARE, Long.MAX_VALUE, "048213")
        until("shows the number") { presenter.state.value.join?.code == "048213" }
        assertNull(presenter.state.value.keyCheck)

        // Allowed on the other device: this one asks its own user before it believes that.
        confirming.check = KeyCheck("048213")
        joining.progress = JoinProgress(JoinRequestState.ALLOWED, Long.MAX_VALUE, "048213")
        until("asks") { presenter.state.value.keyCheck == KeyCheck("048213") }
        assertNull(presenter.state.value.join)
        assertTrue(confirming.answers.isEmpty())
        presenter.handle(ServerIntent.AnswerKeyCheck(true))
        assertEquals(listOf(true), confirming.answers)
        assertNull(presenter.state.value.keyCheck)

        // Declined there: no question, and the answer "different" is passed on as it is.
        presenter.handle(ServerIntent.CompareNumber)
        joining.progress = JoinProgress(JoinRequestState.DECLINED, Long.MAX_VALUE)
        until("ends declined") { presenter.state.value.join?.stage == JoinStage.DECLINED }
        assertNull(presenter.state.value.keyCheck)
        presenter.handle(ServerIntent.CancelJoin)
        confirming.check = KeyCheck("111222")
        presenter.handle(ServerIntent.SyncNow)
        assertEquals(KeyCheck("111222"), presenter.state.value.keyCheck)
        presenter.handle(ServerIntent.AnswerKeyCheck(false))
        assertEquals(listOf(true, false), confirming.answers)
        assertNull(presenter.state.value.keyCheck)

        // Without the capability the intent says so and starts nothing.
        val plain = ServerPresenter(sync, {}, { 0 }, joining = joining)
        plain.handle(ServerIntent.CompareNumber)
        assertContains(plain.state.value.error.orEmpty(), "unavailable")
        loop.cancelAndJoin()
    }

    @Test
    fun aNumberIsShownOnlyWhenTheUserAsksAndALinkGivenUpTakesItsSecretPartAlong() = runBlocking {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "a", "Personal", "d", "Desktop")
        val sync = Sync().apply { this.account = account }
        val joining = Joining()
        val confirming = Confirming()
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = joining, confirming = confirming)
        val loop = launch(Dispatchers.Default) { presenter.run() }
        joining.requests = listOf(JoinApproval("j1", "Mac", JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE))
        until("shows the request") { presenter.state.value.joinApprovals.isNotEmpty() }
        // Watching the requests answers none of them.
        delay(2500)
        assertTrue(joining.answered.isEmpty())
        presenter.handle(ServerIntent.ShowJoinNumber("j1"))
        assertEquals(listOf("j1"), joining.answered)
        // A refusal, such as the hourly limit, is said to the user.
        joining.answerFailure = SyncFailure("This device showed a number 6 times within an hour, which is its limit.")
        presenter.handle(ServerIntent.ShowJoinNumber("j1"))
        assertContains(presenter.state.value.error.orEmpty(), "limit")
        assertEquals(listOf("j1"), joining.answered)

        // Hiding a link that is on screen gives its secret part up; hiding nothing does not.
        presenter.handle(ServerIntent.HideCode)
        assertEquals(0, confirming.dropped)
        presenter.handle(ServerIntent.CreateCode)
        presenter.handle(ServerIntent.HideCode)
        assertEquals(1, confirming.dropped)
        // Approving keeps it: the approved device still has to prove its keys with it.
        presenter.handle(ServerIntent.CreateCode)
        presenter.handle(ServerIntent.Confirm("p1"))
        assertNull(presenter.state.value.pairingLink)
        presenter.handle(ServerIntent.HideCode)
        assertEquals(1, confirming.dropped)
        // Turning the device away gives it up.
        presenter.handle(ServerIntent.Decline("p2"))
        assertEquals(2, confirming.dropped)

        // "Yes" to a comparison that ran out is not passed over in silence.
        confirming.check = KeyCheck("048213")
        confirming.late = true
        presenter.handle(ServerIntent.AnswerKeyCheck(true))
        assertContains(presenter.state.value.error.orEmpty(), "Nothing was confirmed")
        loop.cancelAndJoin()
    }

    @Test
    fun whatHoldsACodeALinkOrItsSecretPartDoesNotPrintIt() {
        val code = "ab".repeat(32)
        val secret = "ef".repeat(32)
        val connection = ServerConnection("https://192.168.0.100:8443", "cd".repeat(32))
        val link = PairingLink(connection, code, secret).encode()
        val texts =
            listOf(
                ServerIntent.Pair(connection, code, "Laptop", true, false, secret).toString(),
                ServerIntent.PairWithLink(link, "Laptop", true, false, false).toString(),
                ServerState(pairingLink = link).toString(),
                PairingLink(connection, code, secret).toString(),
            )
        for (text in texts) assertFalse(code in text || secret in text || link in text)
    }

    /**
     * Second review: the number stayed on screen for an hour while the server failed the listing,
     * because only a successful listing could take it away.
     */
    @Test
    fun aNumberDoesNotStayOnScreenWhenTheServerStopsAnsweringOrKeepsListingIt() = runBlocking {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "a", "Personal", "d", "Desktop")
        val sync = Sync().apply { this.account = account }
        val joining = Joining()
        var ticks = 0L
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = joining, confirming = Confirming(), monotonic = { ticks })
        val loop = launch(Dispatchers.Default) { presenter.run() }
        joining.requests = listOf(JoinApproval("j1", "Mac", JoinRequestState.READY_TO_COMPARE, Long.MAX_VALUE, "048213"))
        until("shows the number") { presenter.state.value.joinApprovals.firstOrNull()?.code == "048213" }
        // The server fails the listing from now on: nothing can be said about the request, so
        // nothing of it stays for the user to compare.
        joining.listFailure = IllegalStateException("503")
        until("takes the number away") { presenter.state.value.joinApprovals.isEmpty() }
        assertTrue(presenter.state.value.status.connected)

        // The server lists it again, and keeps listing it for as long as it likes: the number
        // goes after three minutes by this device's own clock, and does not come back.
        joining.listFailure = null
        until("shows it again") { presenter.state.value.joinApprovals.firstOrNull()?.code == "048213" }
        ticks += 179_000
        delay(1500)
        assertEquals("048213", presenter.state.value.joinApprovals.firstOrNull()?.code)
        ticks += 1_000
        until("its time is up") { presenter.state.value.joinApprovals.isEmpty() }
        val before = joining.listed
        until("listed again") { joining.listed >= before + 2 }
        assertTrue(presenter.state.value.joinApprovals.isEmpty())
        // Another request is shown as usual.
        joining.requests = listOf(JoinApproval("j2", "Mac", JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE))
        until("shows the next") { presenter.state.value.joinApprovals.singleOrNull()?.id == "j2" }
        loop.cancelAndJoin()
    }

    @Test
    fun anAbnormalEndIsToldUntilDismissedAndADeclinedRequestCannotBeKeptOpenFromOutside() = runBlocking {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "a", "Personal", "d", "Desktop")
        val sync = Sync().apply { this.account = account }
        val joining = Joining()
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = joining, confirming = Confirming())
        val loop = launch(Dispatchers.Default) { presenter.run() }
        joining.warning = "The request of Mac that this device showed a number for was taken away."
        joining.requests = listOf(JoinApproval("j1", "Mac", JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE))
        until("tells it") { presenter.state.value.joinWarning != null }
        // It stays over the next request, which would otherwise look like the last one going on.
        until("shows the next request") { presenter.state.value.joinApprovals.isNotEmpty() }
        delay(2500)
        assertContains(presenter.state.value.joinWarning.orEmpty(), "taken away")
        presenter.handle(ServerIntent.DismissJoinWarning)
        assertNull(presenter.state.value.joinWarning)

        // The server refuses the decline and keeps listing the request: it is gone here all the same.
        joining.declineFailure = IllegalStateException("503")
        presenter.handle(ServerIntent.DeclineJoin("j1"))
        assertTrue(presenter.state.value.joinApprovals.isEmpty())
        delay(2500)
        assertTrue(presenter.state.value.joinApprovals.isEmpty())
        assertTrue(joining.declined.isEmpty())
        loop.cancelAndJoin()
    }

    @Test
    fun aListThatCannotBeReadAgainNoLongerSaysConfirmed() = runBlocking {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "a", "Personal", "d", "Desktop")
        val sync = Sync().apply { this.account = account }
        sync.listedDevices =
            listOf(
                PairedDevice("d", "Desktop", false, KeyTrust.THIS_DEVICE),
                PairedDevice("l", "Laptop", false, KeyTrust.CONFIRMED),
                PairedDevice("p", "Phone", false, KeyTrust.VOUCHED),
            )
        val presenter = ServerPresenter(sync, {}, { 0 }, joining = Joining(), confirming = Confirming())
        val loop = launch(Dispatchers.Default) { presenter.run() }
        until("connects") { presenter.state.value.status.connected }
        presenter.handle(ServerIntent.RefreshDevices)
        assertEquals(listOf(KeyTrust.THIS_DEVICE, KeyTrust.CONFIRMED, KeyTrust.VOUCHED), presenter.state.value.status.devices.map { it.trust })
        sync.devicesFailure = IllegalStateException("503")
        presenter.handle(ServerIntent.RefreshDevices)
        assertNotNull(presenter.state.value.error)
        assertEquals(listOf(KeyTrust.THIS_DEVICE, KeyTrust.UNKNOWN, KeyTrust.UNKNOWN), presenter.state.value.status.devices.map { it.trust })
        loop.cancelAndJoin()
    }
}
