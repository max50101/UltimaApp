package app.ultima.server

import app.ultima.protocol.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import org.flywaydb.core.Flyway
import java.util.UUID
import kotlin.test.*

/** Runs only with a dedicated test database; each run uses a fresh non-production schema. */
class AccountSyncTest {
    private fun id() = UUID.randomUUID().toString()
    private fun database(target: String? = null, schema: String = "test_" + UUID.randomUUID().toString().replace("-", "")): PgStore {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL test database required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        require(url.startsWith("jdbc:postgresql:"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val migration = Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema)
        if (target != null) migration.target(target)
        migration.load().migrate()
        return PgStore(url + if ('?' in url) "&currentSchema=$schema" else "?currentSchema=$schema", user, password)
    }
    private fun IdentityService.bootstrapDevice(name: String = "Account"): Pair<Principal, String> {
        val ticket = bootstrap(name)
        val reply = join(JoinRequest(ticket.code, id(), "Desktop"))
        assertEquals("paired", reply.status)
        val identity = requireNotNull(reply.identity)
        val token = requireNotNull(reply.credential)
        return Principal(UUID.fromString(identity.accountId), UUID.fromString(identity.deviceId), sha256(token)) to token
    }
    private fun task(entityId: String = id(), expected: Long = 0, title: String = "Example", before: String? = null, deleted: Boolean = false) = SyncOperation(
        id(), "task", entityId, expected,
        syncJson.encodeToJsonElement(TaskOperation(entityId, id(), title, "", "TODO", 0, "", null, null, expected, deleted, true, before)),
    )
    @Test fun confirmedPairingExpiryAndRevocation() {
        val store = database()
        var now = 1_000L
        val identity = IdentityService(store) { now }
        val (owner, token) = identity.bootstrapDevice()
        assertEquals(owner, store.authenticate(token))
        val ticket = identity.createPairing(owner)
        val request = JoinRequest(ticket.code, id(), "Laptop")
        assertEquals("pending_confirmation", identity.join(request).status)
        assertEquals(request.deviceId, identity.pending(owner).single().deviceId)
        val (stranger, _) = identity.bootstrapDevice("Other")
        assertEquals(409, assertFailsWith<ApiFailure> { identity.confirm(stranger, ticket.id) }.status)
        identity.confirm(owner, ticket.id)
        assertEquals(409, assertFailsWith<ApiFailure> { identity.join(request.copy(deviceName = "Changed")) }.status)
        val joined = identity.join(request)
        val credential = requireNotNull(joined.credential)
        assertEquals(owner.accountId, store.authenticate(credential).accountId)
        assertEquals(410, assertFailsWith<ApiFailure> { identity.join(request) }.status)
        identity.revoke(owner, request.deviceId)
        assertEquals(401, assertFailsWith<ApiFailure> { store.authenticate(credential) }.status)
        val stale = identity.createPairing(owner)
        now += 300_001
        assertEquals(410, assertFailsWith<ApiFailure> { identity.join(JoinRequest(stale.code, id(), "Late")) }.status)
        assertEquals(409, assertFailsWith<ApiFailure> { identity.join(JoinRequest(identity.bootstrap("Third").code, owner.deviceId.toString(), "Collision")) }.status)
    }
    @Test fun localOperatorCanRecoverLastDeviceWithoutChangingAccount() {
        val store = database()
        val identities = IdentityService(store)
        val (owner, oldToken) = identities.bootstrapDevice()
        identities.revoke(owner, owner.deviceId.toString())
        val ticket = identities.recoveryPairing(owner.accountId.toString())
        val request = JoinRequest(ticket.code, owner.deviceId.toString(), "Recovered desktop")
        val reply = identities.join(request)
        val recovered = store.authenticate(requireNotNull(reply.credential))
        assertEquals(owner.accountId, recovered.accountId)
        assertEquals(owner.deviceId, recovered.deviceId)
        assertEquals(401, assertFailsWith<ApiFailure> { store.authenticate(oldToken) }.status)
        assertEquals(410, assertFailsWith<ApiFailure> { identities.join(request) }.status)
        assertEquals(404, assertFailsWith<ApiFailure> { identities.recoveryPairing(id()) }.status)
    }
    @Test fun revisionsDeduplicationOrderingAndAccountIsolation() {
        val store = database()
        val identity = IdentityService(store)
        val (owner, _) = identity.bootstrapDevice()
        val (stranger, _) = identity.bootstrapDevice("Other")
        val sync = SyncService(store)
        val first = task()
        val accepted = sync.push(owner, PushRequest(operations = listOf(first))).results.single()
        assertTrue(accepted.accepted)
        assertEquals(accepted, sync.push(owner, PushRequest(operations = listOf(first))).results.single())
        assertEquals(1, sync.pull(owner, 0).latestCursor)
        assertTrue(sync.pull(stranger, 0).changes.isEmpty())
        assertEquals(409, assertFailsWith<ApiFailure> { sync.push(owner, PushRequest(operations = listOf(first.copy(expectedRevision = 1)))) }.status)
        val stale = sync.push(owner, PushRequest(operations = listOf(task(first.entityId, 0, "Stale")))).results.single()
        assertFalse(stale.accepted)
        assertEquals("revision_conflict", stale.code)
        val second = task(before = first.entityId)
        assertTrue(sync.push(owner, PushRequest(operations = listOf(second))).results.single().accepted)
        val ordered = sync.snapshot(owner, null, "").records.map { syncJson.decodeFromJsonElement<TaskOperation>(it.payload) }.sortedBy { it.order }
        assertEquals(listOf(second.entityId, first.entityId), ordered.map { it.taskId })
        val anchor = task(before = id())
        assertEquals("anchor_conflict", sync.push(owner, PushRequest(operations = listOf(anchor))).results.single().code)
        val deletion = task(first.entityId, 1, deleted = true)
        assertTrue(sync.push(owner, PushRequest(operations = listOf(deletion))).results.single().accepted)
        assertFalse(sync.push(owner, PushRequest(operations = listOf(task(first.entityId, 2)))).results.single().accepted)
        assertTrue(sync.pull(owner, 999).resetRequired)
        assertTrue(sync.snapshot(owner, 1, "").records.single().deleted.not())
        val cachedPrincipal = owner
        identity.revoke(owner, owner.deviceId.toString())
        assertEquals(401, assertFailsWith<ApiFailure> { sync.pull(cachedPrincipal, 0) }.status)
    }
    @Test fun competingWritesHaveOneWinnerAndPairingRedeemsOnce() {
        val store = database()
        val identities = IdentityService(store)
        val (owner, _) = identities.bootstrapDevice()
        val sync = SyncService(store)
        val entity = id()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val gate = java.util.concurrent.CountDownLatch(1)
            val futures = (1..2).map { index -> executor.submit<OperationResult> {
                gate.await()
                sync.push(owner, PushRequest(operations = listOf(task(entity, title = "Edit $index")))).results.single()
            } }
            gate.countDown()
            assertEquals(1, futures.count { it.get(15, java.util.concurrent.TimeUnit.SECONDS).accepted })
            assertEquals(1, sync.pull(owner, 0).latestCursor)
            val ticket = identities.createPairing(owner)
            val join = JoinRequest(ticket.code, id(), "New device")
            identities.join(join); identities.confirm(owner, ticket.id)
            val redeemGate = java.util.concurrent.CountDownLatch(1)
            val attempts = (1..2).map { executor.submit<Int> {
                redeemGate.await()
                try { identities.join(join); 200 } catch (failure: ApiFailure) { failure.status }
            } }
            redeemGate.countDown()
            assertEquals(listOf(200, 410), attempts.map { it.get(15, java.util.concurrent.TimeUnit.SECONDS) }.sorted())
        } finally { executor.shutdownNow() }
    }
    @Test fun snapshotPaginationKeepsItsWatermarkAndPairingIsRateLimited() {
        val store = database()
        val (owner, _) = IdentityService(store).bootstrapDevice()
        val sync = SyncService(store)
        val operations = (1..101).map { task(title = "Task $it") }
        assertEquals(400, assertFailsWith<ApiFailure> { sync.push(owner, PushRequest(operations = operations)) }.status)
        sync.push(owner, PushRequest(operations = operations.take(100)))
        sync.push(owner, PushRequest(operations = operations.takeLast(1)))
        val page = sync.snapshot(owner, null, "")
        assertFalse(page.done)
        assertEquals(100, page.records.size)
        val old = syncJson.decodeFromJsonElement<TaskOperation>(page.records.first().payload)
        sync.push(owner, PushRequest(operations = listOf(task(old.taskId, 1, "Later edit"))))
        val tail = sync.snapshot(owner, page.cursor, requireNotNull(page.after))
        assertTrue(tail.done)
        assertEquals(page.cursor, tail.cursor)
        assertEquals(101, (page.records + tail.records).map { it.id }.distinct().size)
        assertEquals(100, sync.pull(owner, 0).changes.size)
        assertEquals(2, sync.pull(owner, 100).changes.size)
        repeat(20) { store.rateLimit("test-peer", 1000) }
        assertEquals(429, assertFailsWith<ApiFailure> { store.rateLimit("test-peer", 1000) }.status)
        store.rateLimit("test-peer", 61_001)
    }
    @Test fun endpointsRequireCredentialsAndBoundBodies() = testApplication {
        val store = database()
        application { foundation(store) }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/sync/push") { setBody("{}") }.status)
        val (_, token) = IdentityService(store).bootstrapDevice()
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { bearerAuth(token) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/sync/push") { bearerAuth(token); setBody("invalid") }.status)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/v1/sync/push") { bearerAuth(token); setBody("x".repeat(1_048_577)) }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/bootstrap").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/recover-pairing").status)
    }
    @Test fun reminderReceiptsAndRecipientsAreAuthorizedIndependentlyOfTaskPayloads() {
        val store=database();val identity=IdentityService(store)
        val (owner,_)=identity.bootstrapDevice()
        val ticket=identity.createPairing(owner);val join=JoinRequest(ticket.code,id(),"Recipient")
        identity.join(join);identity.confirm(owner,ticket.id)
        val recipient=store.authenticate(requireNotNull(identity.join(join).credential))
        val sync=SyncService(store);val task=task()
        sync.push(owner,PushRequest(operations=listOf(task)))
        val reminder=ReminderOperation(id(),owner.accountId.toString(),recipient.deviceId.toString(),task.entityId,"Notice",2000,"2030-01-01 12:00","UTC",id(),"PENDING",1,0,id())
        fun operation(payload:ReminderOperation,revision:Long)=SyncOperation(id(),"reminder",payload.id,revision,syncJson.encodeToJsonElement(payload))
        val accepted=sync.push(owner,PushRequest(operations=listOf(operation(reminder,0)))).results.single()
        val canonical=syncJson.decodeFromJsonElement<ReminderOperation>(requireNotNull(accepted.record).payload)
        assertEquals(owner.deviceId.toString(),canonical.senderDeviceId)
        val duplicate=canonical.copy(id=id())
        assertEquals("duplicate_occurrence",sync.push(owner,PushRequest(operations=listOf(operation(duplicate,0)))).results.single().code)
        assertEquals(403,assertFailsWith<ApiFailure> { sync.push(owner,PushRequest(operations=listOf(operation(canonical.copy(status="SUBMITTED"),1)))) }.status)
        assertEquals(409,assertFailsWith<ApiFailure> { sync.push(recipient,PushRequest(operations=listOf(operation(canonical.copy(title="Changed"),1)))) }.status)
        sync.push(recipient,PushRequest(operations=listOf(operation(canonical.copy(status="SUBMITTED",attempts=1),1))))
        assertEquals(403,assertFailsWith<ApiFailure> { sync.push(owner,PushRequest(operations=listOf(operation(canonical.copy(status="PENDING"),2)))) }.status)
    }

    @Test fun focusProfilesAreRevisionedAccountScopedAndOwnedByTheirSourceDevice() {
        val store = database()
        val identities = IdentityService(store)
        val (owner, _) = identities.bootstrapDevice()
        val (stranger, _) = identities.bootstrapDevice("Other")
        val sync = SyncService(store)
        val task = task()
        assertTrue(sync.push(owner, PushRequest(operations = listOf(task))).results.single().accepted)
        val profile = FocusProfile(owner.deviceId.toString(), stranger.accountId.toString(), owner.deviceId.toString(),
            "Forged name", "ANY", true, true, listOf(task.entityId), listOf("steam"), "20:00", "UTC")
        fun operation(value: FocusProfile = profile, revision: Long = 0) = SyncOperation(
            id(), "focus", value.id, revision, syncJson.encodeToJsonElement(value),
        )
        val first = operation()
        val accepted = sync.push(owner, PushRequest(operations = listOf(first))).results.single()
        assertTrue(accepted.accepted)
        assertEquals(accepted, sync.push(owner, PushRequest(operations = listOf(first))).results.single())
        val canonical = syncJson.decodeFromJsonElement<FocusProfile>(requireNotNull(accepted.record).payload)
        assertEquals(owner.accountId.toString(), canonical.ownerId)
        assertEquals("Desktop", canonical.deviceName)
        assertEquals(1L, canonical.revision)
        assertTrue(sync.snapshot(stranger, null, "").records.none { it.kind == "focus" })
        assertEquals(403, assertFailsWith<ApiFailure> { sync.push(stranger, PushRequest(operations = listOf(operation()))) }.status)
        val foreignTasks = profile.copy(id = stranger.deviceId.toString(), sourceDeviceId = stranger.deviceId.toString())
        assertEquals("focus_task_missing", sync.push(stranger, PushRequest(operations = listOf(operation(foreignTasks)))).results.single().code)
        val invalidApps = operation(profile.copy(appIds = listOf("system-settings")), 1)
        assertEquals(400, assertFailsWith<ApiFailure> { sync.push(owner, PushRequest(operations = listOf(invalidApps))) }.status)
        val invalidZone = operation(profile.copy(zoneId = "Not/AZone"), 1)
        assertEquals(400, assertFailsWith<ApiFailure> { sync.push(owner, PushRequest(operations = listOf(invalidZone))) }.status)
        val remoteActivation = operation(revision = 1).let { it.copy(payload = JsonObject(it.payload.jsonObject + ("enabled" to JsonPrimitive(true)))) }
        assertFailsWith<kotlinx.serialization.SerializationException> { sync.push(owner, PushRequest(operations = listOf(remoteActivation))) }
        val updated = sync.push(owner, PushRequest(operations = listOf(operation(profile.copy(match = "ALL"), 1)))).results.single()
        assertTrue(updated.accepted)
        assertEquals(2L, requireNotNull(updated.record).revision)
        identities.revoke(owner, owner.deviceId.toString())
        assertEquals(401, assertFailsWith<ApiFailure> { sync.pull(owner, 0) }.status)
    }
    @Test fun everyMigrationStepKeepsExistingAccountsCredentialsAndTasks() {
        // V2 introduces accounts; each later step must upgrade a database that already has data.
        for (step in 2..10) {
            val schema = "step_" + id().replace("-", "")
            val old = database(step.toString(), schema)
            val (owner, token) = old.legacyDevice()
            val kept = task(title = "Kept across V$step")
            assertTrue(SyncService(old).push(owner, PushRequest(operations = listOf(kept))).results.single().accepted, "V$step")
            val current = database(schema = schema)
            assertEquals(owner.accountId, current.authenticate(token).accountId, "V$step")
            assertEquals(listOf(kept.entityId), SyncService(current).pull(owner, 0).changes.map { it.id }, "V$step")
            // V11 gives every existing account its number.
            assertTrue(Regex("[0-9]{9}").matches(IdentityService(current).identity(owner).accountNumber), "V$step")
        }
    }
    @Test fun focusAuditIsImmutableAccountScopedAndSourceAuthenticated() {
        val store = database()
        val identities = IdentityService(store)
        val (owner, _) = identities.bootstrapDevice()
        val (other, _) = identities.bootstrapDevice("Other")
        val sync = SyncService(store)
        val event = FocusAuditEvent(id(), other.accountId.toString(), owner.deviceId.toString(), "Spoofed", 1, "OVERRIDE_TODAY")
        fun operation(value: FocusAuditEvent = event, revision: Long = 0) = SyncOperation(id(), "focus_event", value.id, revision, syncJson.encodeToJsonElement(value))
        val request = operation()
        val first = sync.push(owner, PushRequest(operations = listOf(request))).results.single()
        assertTrue(first.accepted)
        assertEquals(first, sync.push(owner, PushRequest(operations = listOf(request))).results.single())
        val canonical = syncJson.decodeFromJsonElement<FocusAuditEvent>(requireNotNull(first.record).payload)
        assertEquals(owner.accountId.toString(), canonical.ownerId)
        assertEquals("Desktop", canonical.deviceName)
        assertTrue(sync.pull(other, 0).changes.isEmpty())
        assertEquals(403, assertFailsWith<ApiFailure> { sync.push(other, PushRequest(operations = listOf(operation()))) }.status)
        assertEquals(409, assertFailsWith<ApiFailure> { sync.push(owner, PushRequest(operations = listOf(operation(event.copy(action = "DISABLED"), 1)))) }.status)
        assertEquals(400, assertFailsWith<ApiFailure> { sync.push(owner, PushRequest(operations = listOf(operation(event.copy(id = id(), action = "PAUSE_ALL_PROCESSES"))))) }.status)
        assertTrue(sync.push(owner, PushRequest(operations = listOf(operation(event.copy(id = id(), action = "APP_CLOSED"))))).results.single().accepted)
        identities.revoke(owner, owner.deviceId.toString())
        assertEquals(401, assertFailsWith<ApiFailure> { sync.push(owner, PushRequest(operations = listOf(request))) }.status)
    }
    @Test fun textInboxRestrictsRecipientsAndPreservesExactRetry() {
        val store=database()
        val identity=IdentityService(store)
        val (sender,_)=identity.bootstrapDevice()
        fun pair(name:String):Principal {
            val ticket=identity.createPairing(sender)
            val request=JoinRequest(ticket.code,id(),name)
            identity.join(request); identity.confirm(sender,ticket.id)
            return store.authenticate(requireNotNull(identity.join(request).credential))
        }
        val recipient=pair("Laptop")
        val unrelated=pair("Tablet")
        val (stranger,_)=identity.bootstrapDevice("Other account")
        val inbox=InboxService(store)
        val request=SendInboxText(id(),recipient.deviceId.toString(),"Explicit private delivery")
        val sent=inbox.send(sender,request)
        assertEquals(sent,inbox.send(sender,request))
        assertEquals(listOf(sent),inbox.pull(recipient,0).messages)
        assertTrue(inbox.pull(sender,0).messages.isEmpty())
        assertTrue(inbox.pull(unrelated,0).messages.isEmpty())
        assertTrue(inbox.pull(stranger,0).messages.isEmpty())
        assertTrue(inbox.pull(recipient,sent.sequence).messages.isEmpty())
        assertEquals(409,assertFailsWith<ApiFailure>{inbox.send(sender,request.copy(text="Changed"))}.status)
        assertEquals(409,assertFailsWith<ApiFailure>{inbox.send(unrelated,request)}.status)
        assertEquals(403,assertFailsWith<ApiFailure>{inbox.send(sender,request.copy(id=id(),recipientDeviceId=stranger.deviceId.toString()))}.status)
        identity.revoke(sender,recipient.deviceId.toString())
        assertEquals(401,assertFailsWith<ApiFailure>{inbox.pull(recipient,0)}.status)
        assertEquals(403,assertFailsWith<ApiFailure>{inbox.send(sender,request.copy(id=id()))}.status)
    }
    @Test fun textInboxValidatesBytesAndExpiresWithoutRecreatingMessages() {
        val store=database()
        val identity=IdentityService(store)
        val (sender,_)=identity.bootstrapDevice()
        val ticket=identity.createPairing(sender)
        val join=JoinRequest(ticket.code,id(),"Laptop")
        identity.join(join);identity.confirm(sender,ticket.id)
        val recipient=store.authenticate(requireNotNull(identity.join(join).credential))
        var now=1000L
        val inbox=InboxService(store){now}
        val request=SendInboxText(id(),recipient.deviceId.toString(),"Retained exactly")
        inbox.send(sender,request)
        assertEquals(400,assertFailsWith<ApiFailure>{inbox.send(sender,request.copy(id=id(),text=" "))}.status)
        assertEquals(400,assertFailsWith<ApiFailure>{inbox.send(sender,request.copy(id=id(),text="🙂".repeat(5000)))}.status)
        now+=7*86400000L
        assertTrue(inbox.pull(recipient,0).messages.isEmpty())
        assertEquals(410,assertFailsWith<ApiFailure>{inbox.send(sender,request)}.status)
        store.transaction(sender) { c -> c.execute("INSERT INTO inbox_text(account_id,id,sender_id,sender_name,recipient_id,body,request_hash,created_at,expires_at) SELECT ?,gen_random_uuid(),?,'Desktop',?,'x','fixture',?,? FROM generate_series(1,1000)",sender.accountId,sender.deviceId,recipient.deviceId,now,now+1000) }
        assertEquals(429,assertFailsWith<ApiFailure>{inbox.send(sender,request.copy(id=id()))}.status)
        val page=inbox.pull(recipient,0)
        assertEquals(100,page.messages.size);assertTrue(page.more)
        assertTrue(inbox.pull(recipient,page.cursor).messages.all{it.sequence>page.cursor})
        now+=1001
        assertNotNull(inbox.send(sender,request.copy(id=id())))
    }
    @Test fun aMessageNamesItsFileAndOlderRequestsKeepTheirHash() {
        val store=database()
        val identity=IdentityService(store)
        val (sender,_)=identity.bootstrapDevice()
        val ticket=identity.createPairing(sender)
        val join=JoinRequest(ticket.code,id(),"Laptop")
        identity.join(join);identity.confirm(sender,ticket.id)
        val recipient=store.authenticate(requireNotNull(identity.join(join).credential))
        val inbox=InboxService(store)
        val file=id()
        val attached=SendInboxText(id(),recipient.deviceId.toString(),"",file)
        val sent=inbox.send(sender,attached)
        assertEquals(file,sent.fileId)
        assertEquals(sent,inbox.send(sender,attached))
        assertEquals(listOf(sent),inbox.pull(recipient,0).messages)
        // The file is part of what was sent: the same message cannot be repointed.
        assertEquals(409,assertFailsWith<ApiFailure>{inbox.send(sender,attached.copy(fileId=id()))}.status)
        assertEquals(409,assertFailsWith<ApiFailure>{inbox.send(sender,attached.copy(fileId=null,text="x"))}.status)
        assertEquals(400,assertFailsWith<ApiFailure>{inbox.send(sender,attached.copy(id=id(),fileId="not-a-file"))}.status)
        assertEquals(400,assertFailsWith<ApiFailure>{inbox.send(sender,attached.copy(id=id(),fileId=null))}.status)
        // A message stored before the field existed is retried with the hash it was stored under.
        val old=SendInboxText(id(),recipient.deviceId.toString(),"Queued before the upgrade")
        val hash=sha256("""{"id":"${old.id}","recipientDeviceId":"${old.recipientDeviceId}","text":"${old.text}"}""")
        store.transaction(sender) { c -> c.execute("INSERT INTO inbox_text(account_id,id,sender_id,sender_name,recipient_id,body,request_hash,created_at,expires_at) VALUES(?,?,?,'Desktop',?,?,?,?,?)",sender.accountId,java.util.UUID.fromString(old.id),sender.deviceId,recipient.deviceId,old.text,hash,System.currentTimeMillis(),System.currentTimeMillis()+100000) }
        val again=inbox.send(sender,old)
        assertEquals(old.text,again.text);assertNull(again.fileId)
        assertFalse("fileId" in syncJson.encodeToString(SendInboxText.serializer(),old))
        assertFalse("fileId" in syncJson.encodeToString(InboxText.serializer(),again))
    }

}
