package app.ultima.server

import app.ultima.domain.JoinCheck
import app.ultima.protocol.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.*
import java.security.SecureRandom
import java.util.UUID
import kotlin.test.*
import kotlinx.serialization.decodeFromString
import org.flywaydb.core.Flyway

/** ADR-032 server side. Runs only with a dedicated test database, like the other storage tests. */
class AccountJoinServiceTest {
    private val random = SecureRandom()
    private val fingerprint = "a1".repeat(32)

    private fun id() = UUID.randomUUID().toString()

    private fun value() = ByteArray(JoinCheck.VALUE_BYTES).also(random::nextBytes)

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun String.bytes() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun database(): PgStore {
        org.junit.Assume.assumeTrue(
            "Dedicated PostgreSQL test database required",
            System.getenv("ULTIMA_TEST_DATABASE_URL") != null,
        )
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "join_" + id().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        return PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
    }

    private fun IdentityService.owner(name: String = "Personal"): Pair<Principal, String> {
        val reply = join(JoinRequest(bootstrap(name).code, id(), "Desktop"))
        val who = requireNotNull(reply.identity)
        val token = requireNotNull(reply.credential)
        return Principal(UUID.fromString(who.accountId), UUID.fromString(who.deviceId), sha256(token)) to token
    }

    /** The new device's side of one request. */
    private inner class NewDevice(val joins: AccountJoinService, number: String, val deviceId: String = id(), name: String = "Laptop") {
        val own = value()
        val ticket = joins.request(AccountJoinRequest(number, deviceId, name, JoinCheck.commitment(own).hex()))
        val poll = AccountJoinPoll(ticket.requestId, ticket.secret)

        fun status() = joins.status(poll)

        fun reveal(revealed: ByteArray = own) =
            joins.reveal(AccountJoinReveal(ticket.requestId, ticket.secret, revealed.hex()))
    }

    @Test
    fun aConnectedDeviceAllowsAfterBothSidesComputedTheSameCode() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, _) = identities.owner()
        val number = identities.identity(owner).accountNumber
        assertTrue(Regex("[0-9]{9}").matches(number))

        val laptop = NewDevice(joins, number)
        assertEquals("WAITING_FOR_APPROVER", laptop.status().state)
        // The reveal waits for the approving device's value, and Allow waits for the reveal.
        assertEquals(409, assertFailsWith<ApiFailure> { laptop.reveal() }.status)

        val seen = joins.pending(owner).single()
        assertEquals(laptop.ticket.requestId, seen.requestId)
        assertEquals("Laptop", seen.deviceName)
        assertNull(seen.newDeviceValue)
        val approver = value()
        joins.challenge(owner, seen.requestId, AccountJoinChallenge(approver.hex()))
        assertEquals(409, assertFailsWith<ApiFailure> {
            joins.challenge(owner, seen.requestId, AccountJoinChallenge(value().hex()))
        }.status)
        assertEquals(409, assertFailsWith<ApiFailure> { joins.allow(owner, seen.requestId) }.status)

        val waiting = laptop.status()
        assertEquals("WAITING_FOR_REVEAL", waiting.state)
        assertEquals(approver.hex(), waiting.approverValue)
        assertEquals("READY_TO_COMPARE", laptop.reveal().state)

        // Each side computes the code itself: the laptop from the certificate it was shown,
        // the connected device from the one it pins. Here both saw the same server.
        val ready = joins.pending(owner).single()
        val revealed = requireNotNull(ready.newDeviceValue).bytes()
        assertTrue(JoinCheck.matches(ready.commitment.bytes(), revealed))
        assertEquals(
            JoinCheck.code(fingerprint, laptop.ticket.requestId, laptop.own, approver),
            JoinCheck.code(fingerprint, ready.requestId, revealed, requireNotNull(waiting.approverValue).bytes()),
        )
        joins.allow(owner, ready.requestId)

        val joined = laptop.status()
        assertEquals("ALLOWED", joined.state)
        val credential = requireNotNull(joined.credential)
        val identity = requireNotNull(joined.identity)
        assertEquals(number, identity.accountNumber)
        assertEquals(laptop.deviceId, identity.deviceId)
        assertEquals(owner.accountId, store.authenticate(credential).accountId)
        // The credential is handed out once; a replayed poll gets no second one.
        val again = laptop.status()
        assertEquals("ALLOWED", again.state)
        assertNull(again.credential)
        assertTrue(joins.pending(owner).isEmpty())
        assertEquals(409, assertFailsWith<ApiFailure> { laptop.reveal() }.status)
    }

    /** Runs one request up to the compared code and returns the approver's view of it. */
    private fun ready(joins: AccountJoinService, approver: Principal, device: NewDevice): AccountJoinPending {
        val seen = joins.pending(approver).single { it.requestId == device.ticket.requestId }
        joins.challenge(approver, seen.requestId, AccountJoinChallenge(value().hex()))
        assertEquals("READY_TO_COMPARE", device.reveal().state)
        return joins.pending(approver).single { it.requestId == device.ticket.requestId }
    }

    @Test
    fun aKnownDeviceSignsInAgainAsItselfWithANewKey() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, _) = identities.owner()
        val number = identities.identity(owner).accountNumber

        // First time: a new device, and the approver is told so.
        val first = NewDevice(joins, number)
        val asNew = ready(joins, owner, first)
        assertFalse(asNew.rejoin)
        assertFalse(asNew.removed)
        assertNull(asNew.knownName)
        joins.allow(owner, asNew.requestId)
        val oldKey = requireNotNull(first.status().credential)
        val laptop = store.authenticate(oldKey)
        assertEquals(2, identities.devices(owner).size)

        // Again with the same device ID and another name: the approver sees a rejoin and the
        // name on record, while the requester sees nothing different from a first request.
        val again = NewDevice(joins, number, first.deviceId, "Another name")
        assertEquals(AccountJoinStatus("WAITING_FOR_APPROVER", again.ticket.expiresAt), again.status())
        val asRejoin = ready(joins, owner, again)
        assertTrue(asRejoin.rejoin)
        assertFalse(asRejoin.removed)
        assertEquals("Laptop", asRejoin.knownName)
        // Before Allow the old key still works.
        assertEquals(laptop.deviceId, store.authenticate(oldKey).deviceId)
        joins.allow(owner, asRejoin.requestId)
        val joined = again.status()
        val newKey = requireNotNull(joined.credential)
        assertEquals(first.deviceId, requireNotNull(joined.identity).deviceId)
        // The name on record stays; the one the request claimed is not taken.
        assertEquals("Laptop", requireNotNull(joined.identity).deviceName)
        assertEquals(listOf("Desktop", "Laptop"), identities.devices(owner).map { it.name }.sorted())

        // One device record, the new key works and the old one is refused at once.
        assertEquals(2, identities.devices(owner).size)
        assertEquals(laptop.deviceId, store.authenticate(newKey).deviceId)
        assertNotEquals(oldKey, newKey)
        assertEquals(401, assertFailsWith<ApiFailure> { store.authenticate(oldKey) }.status)
    }

    @Test
    fun theApproverCannotAllowItsOwnIdentityAndARemovedDeviceStaysRemoved() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, ownerKey) = identities.owner()
        val number = identities.identity(owner).accountNumber

        // Someone asks to join as the approving device itself.
        val impostor = NewDevice(joins, number, owner.deviceId.toString())
        val own = ready(joins, owner, impostor)
        assertTrue(own.rejoin)
        val refusal = assertFailsWith<ApiFailure> { joins.allow(owner, own.requestId) }
        assertEquals(409 to "own_device", refusal.status to refusal.code)
        assertEquals("READY_TO_COMPARE", impostor.status().state)
        assertEquals(owner.deviceId, store.authenticate(ownerKey).deviceId)
        joins.decline(owner, own.requestId)
        assertNull(impostor.status().reason)

        // A second device joins and is then removed from the account.
        val laptop = NewDevice(joins, number)
        joins.allow(owner, ready(joins, owner, laptop).requestId)
        val laptopKey = requireNotNull(laptop.status().credential)
        identities.revoke(owner, laptop.deviceId)
        assertEquals(401, assertFailsWith<ApiFailure> { store.authenticate(laptopKey) }.status)

        // It asks again: until a connected device acts, the request looks like any other.
        val back = NewDevice(joins, number, laptop.deviceId)
        assertEquals("WAITING_FOR_APPROVER", back.status().state)
        assertNull(back.status().reason)
        val seen = ready(joins, owner, back)
        assertTrue(seen.removed)
        assertFalse(seen.rejoin)
        assertEquals("Laptop", seen.knownName)
        assertNull(back.status().reason)
        // Allow does not bring it back: the request ends with the reason, and no key is issued.
        joins.allow(owner, seen.requestId)
        val ended = back.status()
        assertEquals("DECLINED" to "device_removed", ended.state to ended.reason)
        assertNull(ended.credential)
        assertTrue(identities.devices(owner).single { it.id == laptop.deviceId }.revoked)
        assertTrue(joins.pending(owner).isEmpty())

        // Removed after Allow but before the key was collected: still no key.
        val tablet = NewDevice(joins, number)
        joins.allow(owner, ready(joins, owner, tablet).requestId)
        requireNotNull(tablet.status().credential)
        val late = NewDevice(joins, number, tablet.deviceId)
        joins.allow(owner, ready(joins, owner, late).requestId)
        identities.revoke(owner, tablet.deviceId)
        val refused = late.status()
        assertEquals("DECLINED" to "device_removed", refused.state to refused.reason)
        assertNull(refused.credential)
        assertTrue(identities.devices(owner).single { it.id == tablet.deviceId }.revoked)
    }

    @Test
    fun onlyTheAnsweringDeviceAllowsAndADeclinedRemovedDeviceIsToldWhy() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, _) = identities.owner()
        val number = identities.identity(owner).accountNumber
        val laptop = NewDevice(joins, number)
        joins.allow(owner, ready(joins, owner, laptop).requestId)
        val second = store.authenticate(requireNotNull(laptop.status().credential))

        // The owner answered this request and computed its code; the laptop did not.
        val phone = NewDevice(joins, number)
        val seen = ready(joins, owner, phone)
        val refusal = assertFailsWith<ApiFailure> { joins.allow(second, seen.requestId) }
        assertEquals(409 to "not_approver", refusal.status to refusal.code)
        assertEquals("READY_TO_COMPARE", phone.status().state)
        joins.allow(owner, seen.requestId)
        requireNotNull(phone.status().credential)

        // Declining the request of a removed device tells it why; any other decline does not.
        identities.revoke(owner, phone.deviceId)
        val back = NewDevice(joins, number, phone.deviceId)
        joins.decline(owner, joins.pending(owner).single().requestId)
        val ended = back.status()
        assertEquals("DECLINED" to "device_removed", ended.state to ended.reason)
        val stranger = NewDevice(joins, number)
        joins.decline(second, joins.pending(second).single().requestId)
        assertEquals("DECLINED" to null, stranger.status().let { it.state to it.reason })
    }

    @Test
    fun aNumberWithoutAnAccountIsAnsweredLikeOneWithAnAccount() {
        var now = 1_000L
        val store = database()
        val identities = IdentityService(store) { now }
        val joins = AccountJoinService(store) { now }
        val (owner, _) = identities.owner()
        val known = identities.identity(owner).accountNumber
        val unknown = (0..999_999_999).asSequence().map { it.toString().padStart(9, '0') }.first { it != known }

        for (number in listOf(known, unknown)) {
            val first = NewDevice(joins, number)
            assertEquals(64, first.ticket.secret.length)
            assertEquals(now + AccountJoinService.LIFETIME_MILLIS, first.ticket.expiresAt)
            assertEquals(AccountJoinStatus("WAITING_FOR_APPROVER", first.ticket.expiresAt), first.status())
            repeat(2) { NewDevice(joins, number) }
            // The same limit, with the same answer, whether or not the number has an account.
            val refused = assertFailsWith<ApiFailure> { NewDevice(joins, number) }
            assertEquals(429 to "join_busy", refused.status to refused.code, number)
        }
        now += AccountJoinService.LIFETIME_MILLIS
        for (number in listOf(known, unknown)) NewDevice(joins, number)
        assertEquals(1, joins.pending(owner).size)
    }

    @Test
    fun theNewDevicesCallsNeedItsSecretAndOtherAccountsSeeNothing() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, _) = identities.owner()
        val (stranger, _) = identities.owner("Other")
        val laptop = NewDevice(joins, identities.identity(owner).accountNumber)

        for (secret in listOf(opaqueSecret(), "not hex", ""))
            assertEquals(404, assertFailsWith<ApiFailure> { joins.status(AccountJoinPoll(laptop.ticket.requestId, secret)) }.status)
        assertEquals(404, assertFailsWith<ApiFailure> { joins.status(AccountJoinPoll(id(), laptop.ticket.secret)) }.status)

        assertTrue(joins.pending(stranger).isEmpty())
        for (call in listOf<() -> Unit>(
            { joins.challenge(stranger, laptop.ticket.requestId, AccountJoinChallenge(value().hex())) },
            { joins.allow(stranger, laptop.ticket.requestId) },
            { joins.decline(stranger, laptop.ticket.requestId) },
        ))
            assertEquals(404, assertFailsWith<ApiFailure> { call() }.status)
        assertEquals("WAITING_FOR_APPROVER", laptop.status().state)
    }

    @Test
    fun aRevealThatDoesNotMatchTheCommitmentEndsTheRequest() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, _) = identities.owner()
        val laptop = NewDevice(joins, identities.identity(owner).accountNumber)
        joins.challenge(owner, laptop.ticket.requestId, AccountJoinChallenge(value().hex()))
        // A value chosen after seeing the approver's would let a false server steer the code.
        assertEquals("DECLINED", laptop.reveal(value()).state)
        assertEquals("DECLINED", laptop.status().state)
        assertEquals(409, assertFailsWith<ApiFailure> { laptop.reveal() }.status)
        assertEquals(409, assertFailsWith<ApiFailure> { joins.allow(owner, laptop.ticket.requestId) }.status)
    }

    @Test
    fun declineAndExpiryIssueNoCredential() {
        var now = 1_000L
        val store = database()
        val identities = IdentityService(store) { now }
        val joins = AccountJoinService(store) { now }
        val (owner, _) = identities.owner()
        val number = identities.identity(owner).accountNumber

        val declined = NewDevice(joins, number)
        joins.decline(owner, declined.ticket.requestId)
        assertEquals(AccountJoinStatus("DECLINED", declined.ticket.expiresAt), declined.status())

        val late = NewDevice(joins, number)
        val approver = value()
        joins.challenge(owner, late.ticket.requestId, AccountJoinChallenge(approver.hex()))
        late.reveal()
        now += AccountJoinService.LIFETIME_MILLIS
        assertEquals(410, assertFailsWith<ApiFailure> { joins.allow(owner, late.ticket.requestId) }.status)
        assertEquals("EXPIRED", late.status().state)
        assertNull(late.status().credential)
    }

    @Test
    fun aDeviceOfAnotherAccountCannotMoveByJoining() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, _) = identities.owner()
        val (stranger, _) = identities.owner("Other")
        val moved = NewDevice(joins, identities.identity(owner).accountNumber, stranger.deviceId.toString())
        joins.challenge(owner, moved.ticket.requestId, AccountJoinChallenge(value().hex()))
        moved.reveal()
        joins.allow(owner, moved.ticket.requestId)
        assertEquals(409, assertFailsWith<ApiFailure> { moved.status() }.status)
        assertEquals(stranger.accountId, identities.identity(stranger).let { UUID.fromString(it.accountId) })
    }

    @Test
    fun malformedRequestsAreRefusedBeforeAnythingIsStored() {
        val store = database()
        val joins = AccountJoinService(store)
        val good = AccountJoinRequest("123456789", id(), "Laptop", JoinCheck.commitment(value()).hex())
        for (bad in listOf(
            good.copy(accountNumber = "12345678"),
            good.copy(accountNumber = "123 456 789"),
            good.copy(accountNumber = "12345678a"),
            good.copy(commitment = "AB".repeat(32)),
            good.copy(commitment = "ab".repeat(31)),
            good.copy(deviceId = "laptop"),
            good.copy(deviceName = " "),
        ))
            assertEquals(400, assertFailsWith<ApiFailure> { joins.request(bad) }.status, bad.toString())
    }

    @Test
    fun theRoutesCarryTheExchangeAndLimitStartsPerAddress() = testApplication {
        val store = database()
        application { foundation(store) }
        val (_, token) = IdentityService(store).owner()
        val number = syncJson.decodeFromString<DeviceIdentity>(client.get("/v1/me") { bearerAuth(token) }.bodyAsText()).accountNumber
        val own = value()
        suspend fun post(path: String, body: String, bearer: String? = null) =
            client.post("/v1$path") {
                contentType(ContentType.Application.Json)
                bearer?.let(::bearerAuth)
                setBody(body)
            }

        val ticket = syncJson.decodeFromString<AccountJoinTicket>(
            post("/join/request", """{"accountNumber":"$number","deviceId":"${id()}","deviceName":"Laptop","commitment":"${JoinCheck.commitment(own).hex()}"}""").bodyAsText(),
        )
        val pending = syncJson.decodeFromString<List<AccountJoinPending>>(client.get("/v1/join/pending") { bearerAuth(token) }.bodyAsText())
        assertEquals(ticket.requestId, pending.single().requestId)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/join/pending").status)
        assertEquals(HttpStatusCode.Unauthorized, post("/join/${ticket.requestId}/allow", "").status)
        assertEquals(HttpStatusCode.NoContent, post("/join/${ticket.requestId}/challenge", """{"value":"${value().hex()}"}""", token).status)
        assertEquals(HttpStatusCode.OK, post("/join/reveal", """{"requestId":"${ticket.requestId}","secret":"${ticket.secret}","value":"${own.hex()}"}""").status)
        assertEquals(HttpStatusCode.NoContent, post("/join/${ticket.requestId}/allow", "", token).status)
        val joined = syncJson.decodeFromString<AccountJoinStatus>(
            post("/join/status", """{"requestId":"${ticket.requestId}","secret":"${ticket.secret}"}""").bodyAsText(),
        )
        assertEquals("ALLOWED", joined.state)
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { bearerAuth(requireNotNull(joined.credential)) }.status)

        // Starting requests is limited per address like pairing; malformed ones count too.
        val statuses = (1..25).map { post("/join/request", """{"accountNumber":"1"}""").status }
        assertTrue(HttpStatusCode.TooManyRequests in statuses)
    }

    /** A device of the account asks only to compare the number (ADR-042). */
    private inner class Comparing(val joins: AccountJoinService, number: String, val deviceId: String) {
        val own = value()
        val ticket = joins.request(AccountJoinRequest(number, deviceId, "Laptop", JoinCheck.commitment(own).hex(), confirmOnly = true))

        fun status() = joins.status(AccountJoinPoll(ticket.requestId, ticket.secret))

        fun reveal() = joins.reveal(AccountJoinReveal(ticket.requestId, ticket.secret, own.hex()))

        /** Runs the exchange up to the compared number and returns the approver's view. */
        fun ready(approver: Principal): AccountJoinPending {
            val seen = joins.pending(approver).single { it.requestId == ticket.requestId }
            joins.challenge(approver, seen.requestId, AccountJoinChallenge(value().hex()))
            assertEquals("READY_TO_COMPARE", reveal().state)
            return joins.pending(approver).single { it.requestId == ticket.requestId }
        }
    }

    @Test
    fun comparingTheNumberIssuesNothingAndChangesNothing() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, ownerKey) = identities.owner()
        val number = identities.identity(owner).accountNumber
        val joining = NewDevice(joins, number)
        joins.allow(owner, ready(joins, owner, joining).requestId)
        val laptopKey = requireNotNull(joining.status().credential)
        val laptop = store.authenticate(laptopKey)
        identities.publishKeys(laptop, laptop.deviceId.toString(), DevicePublicKeys("a".repeat(64), "b".repeat(64)))

        val comparing = Comparing(joins, number, joining.deviceId)
        val seen = comparing.ready(owner)
        assertTrue(seen.confirmOnly)
        assertTrue(seen.rejoin)
        assertEquals("Laptop", seen.knownName)
        joins.allow(owner, seen.requestId)
        val allowed = comparing.status()
        assertEquals("ALLOWED", allowed.state)
        assertNull(allowed.credential)
        assertNull(allowed.identity)
        assertEquals(seen.approverValue, allowed.approverValue)
        // Asking again changes nothing either.
        assertNull(comparing.status().credential)
        assertTrue(joins.pending(owner).isEmpty())
        // The device keeps its sign-in, its record and its keys.
        assertEquals(laptop.deviceId, store.authenticate(laptopKey).deviceId)
        assertEquals(owner.deviceId, store.authenticate(ownerKey).deviceId)
        assertEquals(2, identities.devices(owner).size)
        assertEquals(1, identities.deviceKeys(owner).size)
        // An ordinary request is not marked.
        assertFalse(ready(joins, owner, NewDevice(joins, number)).confirmOnly)
    }

    @Test
    fun comparingTheNumberIsOnlyForDevicesTheAccountHas() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, ownerKey) = identities.owner()
        val number = identities.identity(owner).accountNumber

        // A device the account does not have cannot be allowed, and gets nothing.
        val stranger = Comparing(joins, number, id())
        val unknown = stranger.ready(owner)
        val refusal = assertFailsWith<ApiFailure> { joins.allow(owner, unknown.requestId) }
        assertEquals(409 to "device_missing", refusal.status to refusal.code)
        assertEquals("READY_TO_COMPARE", stranger.status().state)
        assertEquals(1, identities.devices(owner).size)
        joins.decline(owner, unknown.requestId)

        // The approving device's own identity cannot be allowed there.
        val own = Comparing(joins, number, owner.deviceId.toString()).ready(owner)
        assertEquals("own_device", assertFailsWith<ApiFailure> { joins.allow(owner, own.requestId) }.code)
        joins.decline(owner, own.requestId)
        assertEquals(owner.deviceId, store.authenticate(ownerKey).deviceId)

        // A removed device stays removed and is told so, as with a request to sign in again.
        val joining = NewDevice(joins, number)
        joins.allow(owner, ready(joins, owner, joining).requestId)
        requireNotNull(joining.status().credential)
        identities.revoke(owner, joining.deviceId)
        val removed = Comparing(joins, number, joining.deviceId)
        val asRemoved = removed.ready(owner)
        assertTrue(asRemoved.removed)
        joins.allow(owner, asRemoved.requestId)
        val ended = removed.status()
        assertEquals("DECLINED" to "device_removed", ended.state to ended.reason)
        assertTrue(identities.devices(owner).single { it.id == joining.deviceId }.revoked)
    }

    @Test
    fun theFormOfARequestIsPassedOnAsItCameAndNothingElseIsTaken() {
        val store = database()
        val identities = IdentityService(store)
        val joins = AccountJoinService(store)
        val (owner, _) = identities.owner()
        val number = identities.identity(owner).accountNumber
        fun request(form: String?) = AccountJoinRequest(number, id(), "Laptop", JoinCheck.commitment(value()).hex(), form = form)
        val pinned = joins.request(request("pinned")).requestId
        val unpinned = joins.request(request("unpinned")).requestId
        val old = joins.request(request(null)).requestId
        val seen = joins.pending(owner).associate { it.requestId to it.form }
        assertEquals(mapOf(pinned to "pinned", unpinned to "unpinned", old to null), seen)
        val refusal = assertFailsWith<ApiFailure> { joins.request(request("anything")) }
        assertEquals(400 to "invalid_join_form", refusal.status to refusal.code)
    }
}
