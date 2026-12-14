package app.ultima.data

import app.ultima.data.NumberExchangeLog.Event
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * The number exchange against a server that was broken into (ADR-042). Every answer of the
 * approving device and every start of the joining device is a number the server learns, so the
 * tests count them: the server gets one per action of the user, cannot throw one away unseen
 * more than twice an hour, and gets nothing by listing, parking, re-listing or restarting.
 */
class AccountJoinExchangeTest {
    private val random = SecureRandom()

    /** The clock that only moves forward, and the time of day, which a test may set back. */
    private var clock = 1_000_000L
    private var wall = 1_700_000_000_000L
    private val pin = "a1".repeat(32)
    private val account =
        LinkedAccount(ServerConnection("https://server.example", pin), UUID.randomUUID().toString(), "Personal", UUID.randomUUID().toString(), "Desktop")

    private fun bytes() = ByteArray(32).also(random::nextBytes)

    private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)

    /** What a device keeps about its comparisons; one instance is one device, across restarts. */
    private inner class Memory : NumberExchangeLog {
        val events = mutableListOf<Triple<Event, String, Long>>()

        override suspend fun wasAnswered(requestId: String) = events.any { it.first == Event.ANSWER && it.second == requestId }

        override suspend fun withinTheHour(event: Event) = events.count { it.first == event && it.third > wall - 3_600_000 }

        override suspend fun record(event: Event, requestId: String) {
            events += Triple(event, requestId, wall)
        }
    }

    /** A server that lists what the test tells it to and keeps everything a device sends. */
    private class Hostile(private val unused: DesktopSyncTransport = DesktopSyncTransport()) : SyncTransport by unused, AutoCloseable {
        var listing = listOf<AccountJoinPending>()
        var listingFails = false
        val answers = mutableListOf<Pair<String, String>>()
        val allowed = mutableListOf<String>()
        val declined = mutableListOf<String>()
        var refuseAnswer: TransportFailure? = null

        // The joining device's side.
        val started = mutableListOf<AccountJoinRequest>()
        val tickets = mutableListOf<String>()
        var trusted = 0
        var status: (AccountJoinPoll) -> AccountJoinStatus = { throw TransportFailure(404, "join_unavailable") }
        var onReveal: ((AccountJoinReveal) -> AccountJoinStatus)? = null
        val revealed = mutableListOf<String>()

        override suspend fun accountJoinPending(connection: ServerConnection, token: String): List<AccountJoinPending> {
            if (listingFails) throw TransportFailure(503, "unavailable")
            return listing
        }

        override suspend fun challengeAccountJoin(connection: ServerConnection, token: String, id: String, challenge: AccountJoinChallenge) {
            answers += id to challenge.value
            refuseAnswer?.let { throw it }
        }

        override suspend fun allowAccountJoin(connection: ServerConnection, token: String, id: String) {
            allowed += id
        }

        override suspend fun declineAccountJoin(connection: ServerConnection, token: String, id: String) {
            declined += id
        }

        private fun ticket(): AccountJoinTicket {
            val id = UUID.randomUUID().toString()
            tickets += id
            return AccountJoinTicket(id, "5e".repeat(32), Long.MAX_VALUE)
        }

        override suspend fun requestAccountJoin(endpoint: String, request: AccountJoinRequest): RecordedJoin {
            started += request
            return RecordedJoin("a1".repeat(32), ticket())
        }

        override suspend fun requestAccountJoinTrusted(connection: ServerConnection, request: AccountJoinRequest): AccountJoinTicket {
            started += request
            trusted++
            return ticket()
        }

        override suspend fun accountJoinStatus(connection: ServerConnection, poll: AccountJoinPoll) = status(poll)

        override suspend fun revealAccountJoin(connection: ServerConnection, reveal: AccountJoinReveal): AccountJoinStatus {
            revealed += reveal.value
            return onReveal?.invoke(reveal) ?: status(AccountJoinPoll(reveal.requestId, reveal.secret))
        }

        override fun close() = unused.close()
    }

    /** A request the server made up: it knows the value behind the commitment. */
    private inner class Made(val id: String = UUID.randomUUID().toString(), val deviceId: String = UUID.randomUUID().toString()) {
        val value = bytes()
        val commitment = Hex.encode(sha256(value))

        fun waiting() = AccountJoinPending(id, deviceId, "Laptop", "WAITING_FOR_APPROVER", commitment, expiresAt = Long.MAX_VALUE)

        fun answered(by: String) = waiting().copy(state = "WAITING_FOR_REVEAL", approverValue = by)

        fun ready(by: String, reveal: ByteArray = value) = answered(by).copy(state = "READY_TO_COMPARE", newDeviceValue = Hex.encode(reveal))

        /** The number the server can work out once it holds the device's answer. */
        fun number(by: String) = JoinCheck.code(pin, id, value, assertNotNull(Hex.decode(by, 32)))
    }

    private fun exchange(server: Hostile, log: NumberExchangeLog = Memory()) =
        AccountJoinExchange(server, { size -> ByteArray(size).also(random::nextBytes) }, null, log) { clock }

    private fun scene(block: suspend (Hostile, AccountJoinExchange) -> Unit) = runBlocking {
        Hostile().use { server -> block(server, exchange(server)) }
    }

    private suspend fun AccountJoinExchange.look() = requests(account, "token")

    @Test
    fun lookingAtRequestsAnswersNoneHoweverManyTheServerLists() = scene { server, exchange ->
        val made = List(5_000) { Made() }
        server.listing = made.map { it.waiting() }
        repeat(3) { assertEquals(5_000, exchange.look().size) }
        assertTrue(server.answers.isEmpty())
        // Listed as answered or compared by somebody: still nothing from this device, and no number.
        server.listing = made.map { it.ready("0b".repeat(32)) }
        assertTrue(exchange.look().all { it.code == null })
        assertTrue(server.answers.isEmpty())
        assertFailsWith<SyncFailure> { exchange.allow(account, "token", made.first().id) }
        assertTrue(server.allowed.isEmpty())
        assertNull(exchange.takeWarning())
    }

    @Test
    fun oneRequestIsAnsweredWhenTheUserAsksAndNoOtherUntilItEnded() = scene { server, exchange ->
        val made = List(50) { Made() }
        server.listing = made.map { it.waiting() }
        exchange.look()
        val chosen = made[7]
        exchange.answer(account, "token", chosen.id)
        val (id, value) = server.answers.single()
        assertEquals(chosen.id, id)

        // While it is open nothing else is shown or answered, whatever is listed.
        server.listing = made.map { if (it === chosen) it.answered(value) else it.waiting() }
        assertEquals(listOf(chosen.id), exchange.look().map { it.id })
        assertFailsWith<SyncFailure> { exchange.answer(account, "token", made[8].id) }
        assertFailsWith<SyncFailure> { exchange.answer(account, "token", chosen.id) }
        assertEquals(1, server.answers.size)

        // The reveal fits the commitment this device answered: the number, and Allow for it only.
        server.listing = made.map { if (it === chosen) it.ready(value) else it.ready("0b".repeat(32)) }
        val shown = exchange.look().single()
        assertEquals(chosen.id to chosen.number(value), shown.id to shown.code)
        assertFailsWith<SyncFailure> { exchange.allow(account, "token", made[8].id) }
        exchange.allow(account, "token", chosen.id)
        assertEquals(listOf(chosen.id), server.allowed)
        // Over: it is not shown again and cannot be allowed twice. Allowed is a normal end.
        assertTrue(exchange.look().none { it.id == chosen.id })
        assertFailsWith<SyncFailure> { exchange.allow(account, "token", chosen.id) }
        assertNull(exchange.takeWarning())
    }

    @Test
    fun anAnsweredRequestThatIsParkedOrChangedIsOverNeverComesBackAndTheUserIsTold() {
        val other = Made()
        val tricks: List<Pair<String, (Made, String) -> List<AccountJoinPending>>> =
            listOf(
                "a state this device does not know" to { made, value -> listOf(made.answered(value).copy(state = "PARKED")) },
                "not listed" to { _, _ -> emptyList() },
                "ended states" to { made, value -> listOf(made.answered(value).copy(state = "ALLOWED")) },
                "another commitment" to { made, value -> listOf(made.ready(value).copy(commitment = other.commitment, newDeviceValue = Hex.encode(other.value))) },
                "another device" to { made, value -> listOf(made.answered(value).copy(deviceId = other.deviceId)) },
                "another answer than this device gave" to { made, _ -> listOf(made.answered("0b".repeat(32))) },
                "not answered after all" to { made, _ -> listOf(made.waiting()) },
                "a reveal that does not fit" to { made, value -> listOf(made.ready(value, other.value)) },
                "a reveal before the state says so" to { made, value -> listOf(made.answered(value).copy(newDeviceValue = made.commitment)) },
                // What the user read when asking for the number: the name and what allowing does.
                "another name" to { made, value -> listOf(made.ready(value).copy(deviceName = "Phone")) },
                "a first sign-in turned into signing in again" to { made, value -> listOf(made.ready(value).copy(rejoin = true, knownName = "Laptop")) },
                "turned into a removed device" to { made, value -> listOf(made.ready(value).copy(removed = true, knownName = "Laptop")) },
                "turned into a comparison only" to { made, value -> listOf(made.ready(value).copy(confirmOnly = true, rejoin = true, knownName = "Laptop")) },
            )
        for ((what, trick) in tricks) scene { server, exchange ->
            val made = Made()
            server.listing = listOf(made.waiting())
            exchange.look()
            exchange.answer(account, "token", made.id)
            val value = server.answers.single().second
            server.listing = trick(made, value)
            assertTrue(exchange.look().none { it.id == made.id }, what)
            assertEquals(listOf(made.id), server.declined, what)
            // Not in silence: the next request would otherwise look like this one going on.
            assertContains(exchange.takeWarning().orEmpty(), "does not happen by itself", message = what)
            assertNull(exchange.takeWarning(), what)

            // The server brings it back, complete and consistent: it stays gone.
            for (again in listOf(made.ready(value), made.answered(value), made.waiting())) {
                server.listing = listOf(again)
                assertTrue(exchange.look().isEmpty(), what)
                assertFailsWith<SyncFailure>(what) { exchange.answer(account, "token", made.id) }
                assertFailsWith<SyncFailure>(what) { exchange.allow(account, "token", made.id) }
            }
            assertEquals(1, server.answers.size, what)
            assertTrue(server.allowed.isEmpty(), what)
        }
    }

    @Test
    fun aNumberOnScreenCannotBeExchangedForAnother() = scene { server, exchange ->
        val made = Made()
        server.listing = listOf(made.waiting())
        exchange.look()
        exchange.answer(account, "token", made.id)
        val value = server.answers.single().second
        server.listing = listOf(made.ready(value))
        val number = exchange.look().single().code
        assertEquals(made.number(value), number)
        // The same request with another reveal: it ends instead of showing a second number.
        server.listing = listOf(made.ready(value, bytes()))
        assertTrue(exchange.look().isEmpty())
        server.listing = listOf(made.ready(value))
        assertTrue(exchange.look().isEmpty())
        assertFailsWith<SyncFailure> { exchange.allow(account, "token", made.id) }
    }

    @Test
    fun theDevicesOwnClockEndsWhatItAnsweredAlsoWhenTheServerSaysNothing() = scene { server, exchange ->
        val made = Made()
        server.listing = listOf(made.waiting())
        exchange.look()
        exchange.answer(account, "token", made.id)
        val value = server.answers.single().second
        // The server says the request lives forever.
        server.listing = listOf(made.ready(value))
        assertNotNull(exchange.look().single().code)
        clock += AccountJoinExchange.ANSWER_LIFE_MILLIS - 1
        assertNotNull(exchange.look().single().code)
        clock += 1
        // From here the server fails every listing. Allow is refused all the same.
        server.listingFails = true
        assertFailsWith<SyncFailure> { exchange.allow(account, "token", made.id) }
        assertTrue(server.allowed.isEmpty())
        assertEquals(listOf(made.id), server.declined)
        server.listingFails = false
        assertTrue(exchange.look().isEmpty())
        // Its own time running out is a normal end: no warning, nothing counted against the device.
        assertNull(exchange.takeWarning())
    }

    @Test
    fun aRequestKeptWaitingForTheOtherValueIsNotANumberKeptInReserve() = scene { server, exchange ->
        val made = Made()
        server.listing = listOf(made.waiting())
        exchange.look()
        exchange.answer(account, "token", made.id)
        val value = server.answers.single().second
        server.listing = listOf(made.answered(value))
        clock += AccountJoinExchange.REVEAL_WAIT_MILLIS - 1
        assertEquals(listOf(made.id), exchange.look().map { it.id })
        clock += 1
        assertTrue(exchange.look().isEmpty())
        assertNotNull(exchange.takeWarning())
        // The value arrives now, fitting: too late, no number.
        server.listing = listOf(made.ready(value))
        assertTrue(exchange.look().isEmpty())
        assertFailsWith<SyncFailure> { exchange.allow(account, "token", made.id) }
    }

    @Test
    fun aDeviceAnswersAFewTimesAnHourAndEveryAttemptCounts() = scene { server, exchange ->
        suspend fun ask(): Made {
            val made = Made()
            server.listing = listOf(made.waiting())
            exchange.look()
            exchange.answer(account, "token", made.id)
            // Declined by the user, so the next one can be asked for.
            exchange.decline(account, "token", made.id)
            return made
        }
        repeat(AccountJoinExchange.MAX_PER_HOUR - 1) { ask() }
        // An answer the server claims it refused may have been kept all the same: it counts.
        val refused = Made()
        server.listing = listOf(refused.waiting())
        exchange.look()
        server.refuseAnswer = TransportFailure(500, "internal_error")
        assertFailsWith<TransportFailure> { exchange.answer(account, "token", refused.id) }
        server.refuseAnswer = null
        assertEquals(AccountJoinExchange.MAX_PER_HOUR, server.answers.size)
        // That request is burnt, and the limit is reached.
        assertTrue(exchange.look().isEmpty())
        val over = Made()
        server.listing = listOf(over.waiting())
        exchange.look()
        assertContains(assertFailsWith<SyncFailure> { exchange.answer(account, "token", over.id) }.message.orEmpty(), "limit")
        assertEquals(AccountJoinExchange.MAX_PER_HOUR, server.answers.size)
        wall += 3_599_999
        exchange.look()
        assertFailsWith<SyncFailure> { exchange.answer(account, "token", over.id) }
        // Setting the time of day back frees nothing either.
        wall -= 7_200_000
        exchange.look()
        assertFailsWith<SyncFailure> { exchange.answer(account, "token", over.id) }
        wall += 7_200_001
        exchange.look()
        exchange.answer(account, "token", over.id)
        assertEquals(AccountJoinExchange.MAX_PER_HOUR + 1, server.answers.size)
    }

    @Test
    fun aRequestThatMayNotBeAllowedIsNotAnsweredEither() = scene { server, exchange ->
        val own = Made(deviceId = account.deviceId)
        val removed = Made()
        val stranger = Made()
        server.listing =
            listOf(own.waiting(), removed.waiting().copy(removed = true, knownName = "Old phone"), stranger.waiting().copy(confirmOnly = true))
        val shown = exchange.look()
        // A comparison for a device the account does not have is not shown at all.
        assertEquals(listOf(JoinKind.THIS_DEVICE, JoinKind.REMOVED), shown.map { it.kind })
        for (made in listOf(own, removed, stranger)) assertFailsWith<SyncFailure> { exchange.answer(account, "token", made.id) }
        assertTrue(server.answers.isEmpty())
    }

    /**
     * The attack of the first review, played out: the server lists made-up requests to collect
     * numbers, parks them, and brings forward the one whose number equals the number the joining
     * device shows.
     */
    @Test
    fun aServerCannotCollectNumbersToMatchTheOneTheUserCompares() = scene { server, exchange ->
        val made = List(20_000) { Made() }
        // 1. Collect: list everything and keep polling.
        server.listing = made.map { it.waiting() }
        repeat(5) { exchange.look() }
        assertTrue(server.answers.isEmpty(), "No number was given away by listing requests")

        // 2. The user presses "Show the number" for the request on screen: the one draw.
        val seen = exchange.look().first()
        exchange.answer(account, "token", seen.id)
        val drawn = made.single { it.id == seen.id }
        val value = server.answers.single().second

        // 3. Park it and try to get further draws while the user waits: nothing is answered.
        server.listing = made.map { if (it === drawn) it.answered(value).copy(state = "PARKED") else it.waiting() }
        exchange.look()
        assertEquals(1, server.answers.size)
        // 4. Bring forward any request as ready to compare, with any answer the server likes.
        val numbers = mutableSetOf<String>()
        for (candidate in made.take(200)) {
            server.listing = listOf(candidate.ready(value), drawn.ready(value))
            numbers += exchange.look().mapNotNull { it.code }
        }
        // No number appears for a request the user did not ask for, and the parked one is gone.
        assertTrue(numbers.isEmpty())
        assertEquals(1, server.answers.size)
        assertTrue(server.allowed.isEmpty())
    }

    /**
     * Second review: with one answer of the approving device in hand, the server makes the
     * joining device start again and again, learns each of its numbers at the reveal, and says
     * "gone" on every miss before a number is shown. Each such start was a draw nobody saw.
     */
    @Test
    fun aServerCannotThrowAwayTheJoiningDevicesNumbersUnseenForLong() = runBlocking<Unit> {
        Hostile().use { server ->
            val approver = exchange(server)
            val joiner = exchange(server)
            val held = Made()
            server.listing = listOf(held.waiting())
            approver.look()
            approver.answer(account, "token", held.id) // the single press
            val answer = server.answers.single().second
            // The approving device is kept waiting for the reveal and shows no number yet.
            server.listing = listOf(held.answered(answer))

            val deviceN = UUID.randomUUID().toString()
            var draws = 0
            var refusedStarts = 0
            repeat(5) {
                try {
                    joiner.start("https://server.example", AccountId("482119034"), deviceN, "Laptop", false)
                } catch (refused: SyncFailure) {
                    // The second miss locked number comparison on this device.
                    assertContains(refused.message.orEmpty(), "locked")
                    refusedStarts++
                    return@repeat
                }
                val forged = bytes()
                server.status = { AccountJoinStatus("WAITING_FOR_REVEAL", Long.MAX_VALUE, Hex.encode(forged)) }
                server.onReveal = {
                    // The server holds both values and knows the number before the device shows it.
                    draws++
                    throw TransportFailure(404, "join_unavailable")
                }
                // Not "expired": the user is told what this is.
                val told = assertFailsWith<SyncFailure> { joiner.advance() }
                assertContains(told.message.orEmpty(), "before it could show you a number")
                clock += 2_000
            }
            assertEquals(AccountJoinExchange.MAX_ABNORMAL_PER_HOUR, draws)
            assertEquals(3, refusedStarts)
            assertEquals(AccountJoinExchange.MAX_ABNORMAL_PER_HOUR, server.started.size)

            // And the one answer does not wait for a hit: without the other value it ends.
            assertEquals(listOf(held.id), approver.look().map { it.id })
            clock += AccountJoinExchange.REVEAL_WAIT_MILLIS
            assertTrue(approver.look().isEmpty())
            server.listing = listOf(held.ready(answer))
            assertTrue(approver.look().isEmpty())
            assertEquals(1, server.answers.size)
        }
    }

    @Test
    fun theJoiningDeviceStartsAFewTimesAnHourAtMost() = runBlocking<Unit> {
        Hostile().use { server ->
            val joiner = exchange(server)
            val deviceN = UUID.randomUUID().toString()
            // Honest attempts that the user gives up, or that simply wait.
            repeat(AccountJoinExchange.MAX_PER_HOUR) {
                joiner.start("https://server.example", AccountId("482119034"), deviceN, "Laptop", false)
                joiner.cancel()
            }
            assertContains(
                assertFailsWith<SyncFailure> { joiner.start("https://server.example", AccountId("482119034"), deviceN, "Laptop", false) }.message.orEmpty(),
                "limit",
            )
            assertEquals(AccountJoinExchange.MAX_PER_HOUR, server.started.size)
            wall += 3_600_001
            joiner.start("https://server.example", AccountId("482119034"), deviceN, "Laptop", false)
            assertEquals(AccountJoinExchange.MAX_PER_HOUR + 1, server.started.size)
        }
    }

    /**
     * Second review: three runs of the application within an hour gave eighteen answers, and one
     * request was answered three times with three values. What counts is kept in the workspace
     * database now, so a restart changes nothing.
     */
    @Test
    fun aRestartKeepsTheLimitTheAnsweredRequestsAndTheLock() = runBlocking<Unit> {
        Hostile().use { server ->
            val file = Files.createTempDirectory("ultima-exchange-").resolve("ultima.db")
            val first = Made()
            var asked = 0
            var answered = 0
            repeat(3) { run ->
                // One run of the application: the database again, everything in memory anew.
                openDesktopDatabase(file).use { driver ->
                    val log = SqlNumberExchangeLog(UltimaDatabase(driver), Dispatchers.IO) { wall }
                    val exchange = exchange(server, log)
                    repeat(AccountJoinExchange.MAX_PER_HOUR) { n ->
                        val next = if (n == 0) first else Made()
                        server.listing = listOf(next.waiting())
                        exchange.look()
                        asked++
                        try {
                            exchange.answer(account, "token", next.requestId())
                            answered++
                            exchange.decline(account, "token", next.requestId())
                        } catch (_: SyncFailure) {
                            // Already answered in an earlier run, or over the hour's limit.
                        }
                    }
                    if (run == 0) assertEquals(AccountJoinExchange.MAX_PER_HOUR, answered)
                }
            }
            assertEquals(18, asked)
            assertEquals(AccountJoinExchange.MAX_PER_HOUR, answered)
            assertEquals(AccountJoinExchange.MAX_PER_HOUR, server.answers.size)
            assertEquals(1, server.answers.count { it.first == first.id })

            // The lock after abnormal ends is in the database too.
            wall += 3_600_001
            openDesktopDatabase(file).use { driver ->
                val log = SqlNumberExchangeLog(UltimaDatabase(driver), Dispatchers.IO) { wall }
                val exchange = exchange(server, log)
                repeat(AccountJoinExchange.MAX_ABNORMAL_PER_HOUR) {
                    val made = Made()
                    server.listing = listOf(made.waiting())
                    exchange.look()
                    exchange.answer(account, "token", made.id)
                    server.listing = emptyList()
                    exchange.look()
                    assertNotNull(exchange.takeWarning())
                }
            }
            openDesktopDatabase(file).use { driver ->
                val exchange = exchange(server, SqlNumberExchangeLog(UltimaDatabase(driver), Dispatchers.IO) { wall })
                val made = Made()
                server.listing = listOf(made.waiting())
                exchange.look()
                val before = server.answers.size
                assertContains(assertFailsWith<SyncFailure> { exchange.answer(account, "token", made.id) }.message.orEmpty(), "locked")
                assertContains(
                    assertFailsWith<SyncFailure> { exchange.start("https://server.example", AccountId("482119034"), account.deviceId, "Desktop", false) }.message.orEmpty(),
                    "locked",
                )
                assertEquals(before, server.answers.size)
                // Until the hour has passed.
                wall += 3_600_001
                exchange.look()
                exchange.answer(account, "token", made.id)
                assertEquals(before + 1, server.answers.size)
            }
        }
    }

    private fun Made.requestId() = id

    /**
     * Second review: the time of day set back by an hour kept an answered request alive for
     * fifty minutes. Lifetimes follow a clock that only moves forward now.
     */
    @Test
    fun theTimeOfDaySetBackKeepsNothingAlive() = scene { server, exchange ->
        val made = Made()
        server.listing = listOf(made.waiting())
        exchange.look()
        exchange.answer(account, "token", made.id)
        val value = server.answers.single().second
        server.listing = listOf(made.ready(value))
        assertNotNull(exchange.look().single().code)
        wall -= 3_600_000 // daylight saving handled badly, a time server's step, the user changing the date
        clock += AccountJoinExchange.ANSWER_LIFE_MILLIS
        assertTrue(exchange.look().isEmpty())
        assertFailsWith<SyncFailure> { exchange.allow(account, "token", made.id) }
        assertTrue(server.allowed.isEmpty())
    }

    /**
     * Second review: a device that joins by account ID always pins, so an approver without a pin
     * could never show its number; the press and the alarming mismatch were for nothing.
     */
    @Test
    fun devicesThatCouldNeverShowTheSameNumberDoNotStart() = runBlocking<Unit> {
        Hostile().use { server ->
            val joiner = exchange(server)
            val approver = exchange(server)
            val unpinned = account.copy(connection = ServerConnection("https://ultima.example"))
            val deviceN = UUID.randomUUID().toString()
            joiner.start("https://ultima.example", AccountId("482119034"), deviceN, "Laptop", false)
            val sent = server.started.single()
            assertEquals(AccountJoinExchange.FORM_PINNED, sent.form)
            // An honest server passes everything on. The approver without a pin does not offer it.
            val honest = AccountJoinPending(server.tickets.single(), deviceN, "Laptop", "WAITING_FOR_APPROVER", sent.commitment, expiresAt = Long.MAX_VALUE, form = sent.form)
            server.listing = listOf(honest)
            assertTrue(approver.requests(unpinned, "token").isEmpty())
            assertFailsWith<SyncFailure> { approver.answer(unpinned, "token", honest.requestId) }
            // Nor when the server leaves the form out or lies about it: a device that pins nothing
            // shows comparisons between connected devices only.
            for (form in listOf(null, AccountJoinExchange.FORM_UNPINNED)) {
                server.listing = listOf(honest.copy(form = form))
                assertTrue(approver.requests(unpinned, "token").isEmpty())
            }
            assertTrue(server.answers.isEmpty())

            // A comparison between connected devices of which one pins and one does not is shown
            // with the reason, and cannot be answered: no press is spent on it.
            val comparing = honest.copy(confirmOnly = true, rejoin = true, knownName = "Laptop")
            server.listing = listOf(comparing)
            assertEquals(JoinKind.CONFIRM, approver.requests(unpinned, "token").single().kind)
            assertContains(
                assertFailsWith<SyncFailure> { approver.answer(unpinned, "token", comparing.requestId) }.message.orEmpty(),
                "could never be the same",
            )
            server.listing = listOf(comparing.copy(form = AccountJoinExchange.FORM_UNPINNED))
            approver.requests(account, "token")
            assertContains(
                assertFailsWith<SyncFailure> { approver.answer(account, "token", comparing.requestId) }.message.orEmpty(),
                "could never be the same",
            )
            assertTrue(server.answers.isEmpty())

            // The form is the server's word and decides nothing else. Lied to match, the devices
            // answer, each puts into the number what it pins itself, and the numbers differ.
            server.listing = listOf(comparing.copy(form = AccountJoinExchange.FORM_UNPINNED))
            approver.requests(unpinned, "token")
            approver.answer(unpinned, "token", comparing.requestId)
            val answer = server.answers.single().second
            server.status = { AccountJoinStatus(if (server.revealed.isEmpty()) "WAITING_FOR_REVEAL" else "READY_TO_COMPARE", Long.MAX_VALUE, answer) }
            val onJoiner = assertNotNull(joiner.advance().progress.code)
            server.listing =
                listOf(comparing.copy(form = AccountJoinExchange.FORM_UNPINNED, state = "READY_TO_COMPARE", approverValue = answer, newDeviceValue = server.revealed.single()))
            val onApprover = assertNotNull(approver.requests(unpinned, "token").single().code)
            assertNotEquals(onJoiner, onApprover)
        }
    }

    // The joining device.

    @Test
    fun theJoiningDeviceHoldsOneAttemptAndNeverStartsAnotherByItself() = runBlocking<Unit> {
        Hostile().use { server ->
            val exchange = exchange(server)
            val deviceId = UUID.randomUUID().toString()
            fun readyAfterReveal(value: String, since: Int): (AccountJoinPoll) -> AccountJoinStatus = {
                AccountJoinStatus(if (server.revealed.size <= since) "WAITING_FOR_REVEAL" else "READY_TO_COMPARE", Long.MAX_VALUE, value)
            }
            exchange.start("https://server.example", AccountId("482119034"), deviceId, "Laptop", false)
            assertEquals(1, server.started.size)
            server.status = readyAfterReveal(Hex.encode(bytes()), 0)
            assertNotNull(exchange.advance().progress.code)
            // The server names another value, to get a second number out of the same attempt.
            server.status = { AccountJoinStatus("READY_TO_COMPARE", Long.MAX_VALUE, Hex.encode(bytes())) }
            assertFailsWith<SyncFailure> { exchange.advance() }
            assertEquals(1, server.revealed.size)
            // The attempt is over; nothing was started again, and nothing more is revealed.
            assertFailsWith<SyncFailure> { exchange.advance() }
            assertEquals(1, server.started.size)
            assertEquals(1, server.revealed.size)

            // "Gone" before this device revealed anything is an ordinary end, without a new start.
            exchange.start("https://server.example", AccountId("482119034"), deviceId, "Laptop", false)
            server.status = { throw TransportFailure(404, "join_unavailable") }
            assertEquals(JoinRequestState.EXPIRED, exchange.advance().progress.state)
            assertFailsWith<SyncFailure> { exchange.advance() }
            assertEquals(2, server.started.size)

            // Its own clock ends an attempt the server keeps open, number and all.
            exchange.start("https://server.example", AccountId("482119034"), deviceId, "Laptop", false)
            server.status = readyAfterReveal(Hex.encode(bytes()), 1)
            assertNotNull(exchange.advance().progress.code)
            clock += AccountJoinExchange.ATTEMPT_LIFE_MILLIS
            val ended = exchange.advance().progress
            assertEquals(JoinRequestState.EXPIRED, ended.state)
            assertNull(ended.code)
            assertFailsWith<SyncFailure> { exchange.advance() }
            assertEquals(3, server.started.size)
        }
    }

    @Test
    fun aConnectedDeviceWithoutAPinnedCertificateComparesWithoutOne() = runBlocking<Unit> {
        Hostile().use { server ->
            val exchange = exchange(server)
            val unpinned = account.copy(connection = ServerConnection("https://ultima.example"))
            exchange.start(unpinned.connection.endpoint, AccountId("482119034"), unpinned.deviceId, "Desktop", false, null, confirming = unpinned)
            // Over the connection it always uses, not the one that takes any certificate.
            assertEquals(1, server.trusted)
            assertTrue(server.started.single().confirmOnly)
            assertEquals(AccountJoinExchange.FORM_UNPINNED, server.started.single().form)
            val other = bytes()
            server.status = { AccountJoinStatus(if (server.revealed.isEmpty()) "WAITING_FOR_REVEAL" else "READY_TO_COMPARE", Long.MAX_VALUE, Hex.encode(other)) }
            val shown = assertNotNull(exchange.advance().progress.code)
            val own = assertNotNull(Hex.decode(server.revealed.single(), 32))
            // The other device, also without a pin, works out the same number from the same values.
            val made = Made(deviceId = unpinned.deviceId)
            Hostile().use { approverServer ->
                val approver = exchange(approverServer)
                val mine = account.copy(connection = ServerConnection("https://ultima.example"), deviceId = UUID.randomUUID().toString())
                val request =
                    AccountJoinPending(
                        made.id, unpinned.deviceId, "Desktop", "WAITING_FOR_APPROVER", Hex.encode(sha256(own)),
                        expiresAt = Long.MAX_VALUE, rejoin = true, confirmOnly = true, form = AccountJoinExchange.FORM_UNPINNED,
                    )
                approverServer.listing = listOf(request)
                assertEquals(JoinKind.CONFIRM, approver.requests(mine, "token").single().kind)
                approver.answer(mine, "token", made.id)
                val value = approverServer.answers.single().second
                approverServer.listing = listOf(request.copy(state = "READY_TO_COMPARE", approverValue = value, newDeviceValue = Hex.encode(own)))
                val code = assertNotNull(approver.requests(mine, "token").single().code)
                assertEquals(JoinCheck.code(null, made.id, own, assertNotNull(Hex.decode(value, 32))), code)
                // A device that pins shows another number for the very same values.
                assertNotEquals(code, JoinCheck.code(pin, made.id, own, assertNotNull(Hex.decode(value, 32))))
            }
            assertTrue(Regex("[0-9]{6}").matches(shown))
        }
    }
}
