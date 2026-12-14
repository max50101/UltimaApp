package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import app.ultima.server.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import kotlinx.coroutines.*
import org.flywaydb.core.Flyway
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class ServerSyncTest {
    private class Vault(var available: Boolean = true) : CredentialStore {
        val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, credential: String): Boolean { if (available) values[key] = credential; return available }
        override suspend fun remove(key: String): Boolean { if (available) values.remove(key); return available }
    }
    private class Faults(private val real: SyncTransport) : SyncTransport by real {
        override suspend fun identity(connection: ServerConnection, token: String): DeviceIdentity {
            if (offline) throw java.io.IOException("Offline at startup")
            return real.identity(connection, token)
        }
        var dropSnapshotPage = false
        override suspend fun snapshot(connection:ServerConnection,token:String,cursor:Long?,after:String?):SnapshotReply {
            val reply=real.snapshot(connection,token,cursor,after)
            if(dropSnapshotPage&&cursor!=null) { dropSnapshotPage=false;throw java.io.IOException("Interrupted snapshot page") }
            return reply
        }
        override suspend fun pullInboxText(connection:ServerConnection,token:String,cursor:Long):InboxTextPage {
            if(offline) throw java.io.IOException("Inbox offline")
            return real.pullInboxText(connection,token,cursor)
        }
        var dropInboxReply=false
        override suspend fun sendInboxText(connection:ServerConnection,token:String,request:SendInboxText):InboxText {
            val sent=real.sendInboxText(connection,token,request)
            if(dropInboxReply){dropInboxReply=false;throw java.io.IOException("Lost inbox acknowledgment")}
            return sent
        }
        var rejectAudit = false
        var dropReply = false
        var offline = false
        var dropTimerReply = false
        override suspend fun timerCommand(connection: ServerConnection, token: String, request: TimerCommand): TimerAuthority {
            val reply = real.timerCommand(connection, token, request)
            if (dropTimerReply) { dropTimerReply = false; throw java.io.IOException("Simulated lost timer reply") }
            return reply
        }
        override suspend fun pull(connection: ServerConnection, token: String, cursor: Long): PullReply {
            if (offline) throw java.io.IOException("Simulated outage")
            return real.pull(connection, token, cursor)
        }
        override suspend fun push(connection: ServerConnection, token: String, request: PushRequest): PushReply {
            if (rejectAudit && request.operations.any { it.kind == "focus_event" }) throw TransportFailure(400, "unsupported_entity")
            val reply = real.push(connection, token, request)
            if (dropReply) { dropReply = false; throw java.io.IOException("Simulated lost response") }
            return reply
        }
    }
    private suspend fun fixture(block: suspend (IdentityService, ServerConnection) -> Unit) = fixtureDatabase { identity,connection,_ -> block(identity,connection) }
    private suspend fun fixtureDatabase(block: suspend (IdentityService, ServerConnection,PgStore) -> Unit)=fixtureControlled { identity,connection,store,_ -> block(identity,connection,store) }
    private suspend fun fixtureControlled(block: suspend (IdentityService,ServerConnection,PgStore,()->Unit) -> Unit) {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "client_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            val port = server.engine.resolvedConnectors().first().port
            block(IdentityService(store), ServerConnection("http://127.0.0.1:$port", allowLoopbackHttp = true),store,{ server.stop(0,1000) })
        } finally { server.stop(0, 1000) }
    }
    private class Client(val faults: Faults, val vault: Vault = Vault(), val clock: TimerClock? = null) : AutoCloseable {
        val path = Files.createTempDirectory("ultima-client-").resolve("ultima.db")
        val driver = openDesktopDatabase(path)
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val tasks = SqlTaskRepository(driver, dispatcher)
        val sync = SqlServerSync(driver, dispatcher, faults, vault, System::currentTimeMillis, clock)
        override fun close() { driver.close() }
    }
    @Test fun twoWorkspacesExchangeTasksAndPreserveOfflineDrafts() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { first -> Client(Faults(transport)).use { second ->
                val guest = first.tasks.create(TaskDraft("Existing guest task")).task
                val timer = SqlTimerRepository(first.driver, first.dispatcher)
                val reminders = SqlReminderRepository(first.driver, first.dispatcher)
                timer.start(guest.id, guest.draft.title, ClockSnapshot(1000, 1000, "boot"))
                reminders.schedule(guest.id, "Remember", ResolvedReminderTime(10_000, "2030-01-01 12:00", "UTC", "Scheduled"), 1000)
                val oldPayload = UltimaDatabase(first.driver).outboxQueries.operations(guest.ownerId).executeAsList().first().payload
                assertTrue(first.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                val linked = requireNotNull(first.sync.status().account)
                assertEquals(guest.id, first.tasks.tasks().single().id)
                assertNotNull(timer.overview(ClockSnapshot(2000, 2000, "boot"), 100).running)
                assertEquals("Remember", reminders.reminders().single().title)
                assertEquals(linked.accountId, first.tasks.tasks().single().ownerId)
                assertEquals(oldPayload, UltimaDatabase(first.driver).outboxQueries.operations(linked.accountId).executeAsList().first().payload)
                val ticket = first.sync.createPairing()
                assertFalse(second.sync.pair(connection, ticket, "Laptop", true, false))
                first.sync.confirmPairing(first.sync.devices().second.single().id)
                assertTrue(second.sync.pair(connection, ticket, "Laptop", true, false))
                first.sync.synchronize(); second.sync.synchronize()
                assertEquals(listOf(guest.id), second.tasks.tasks().map { it.id })
                val remote = second.tasks.tasks().single()
                second.tasks.edit(remote.id, remote.revision, remote.draft.copy(status = TaskStatus.IN_PROGRESS))
                second.sync.synchronize(); first.sync.synchronize()
                assertEquals(TaskStatus.IN_PROGRESS, first.tasks.tasks().single().draft.status)
                val one = first.tasks.tasks().single()
                first.faults.offline = true
                first.tasks.edit(one.id, one.revision, one.draft.copy(title = "Offline draft"))
                assertFailsWith<java.io.IOException> { first.sync.synchronize() }
                val two = second.tasks.tasks().single()
                second.tasks.edit(two.id, two.revision, two.draft.copy(notes = "Server notes"))
                second.sync.synchronize()
                first.faults.offline = false
                first.sync.synchronize()
                assertEquals("Offline draft", first.tasks.tasks().single().draft.title)
                assertEquals(1, first.sync.status().conflicts.size)
                first.sync.resolve(one.id, keepLocal = true)
                first.sync.synchronize(); second.sync.synchronize()
                assertEquals("Offline draft", second.tasks.tasks().single().draft.title)
                assertTrue(first.sync.status().conflicts.isEmpty())
                val extra = first.tasks.create(TaskDraft("Second task", status = TaskStatus.IN_PROGRESS)).task
                first.sync.synchronize(); second.sync.synchronize()
                val localExtra = second.tasks.tasks().first { it.id == extra.id }
                second.tasks.move(extra.id, localExtra.revision, TaskStatus.IN_PROGRESS, one.id)
                second.sync.synchronize(); first.sync.synchronize()
                assertEquals(listOf(extra.id, one.id), first.tasks.tasks().map { it.id })
                assertEquals(listOf(extra.id, one.id), second.tasks.tasks().map { it.id })
                val editFirst = second.tasks.tasks().first()
                second.tasks.edit(editFirst.id, editFirst.revision, editFirst.draft.copy(notes = "Edited without moving"))
                second.sync.synchronize(); first.sync.synchronize()
                assertEquals(listOf(extra.id, one.id), second.tasks.tasks().map { it.id })
                assertEquals(listOf(extra.id, one.id), first.tasks.tasks().map { it.id })
                first.sync.revokeDevice(requireNotNull(second.sync.status().account).deviceId)
                assertEquals(401, assertFailsWith<TransportFailure> { second.sync.synchronize() }.status)
                assertFalse(second.sync.status().connected)
                assertEquals(2, second.tasks.tasks().size)
            } }
        } }
    }
    @Test fun lostReplyAndRestartDoNotDuplicateTasksOrLoseFrozenOperations() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { client ->
                client.sync.pair(connection, identities.bootstrap("Retries").code, "Desktop", true, false)
                val created = client.tasks.create(TaskDraft("Do once")).task
                client.faults.dropReply = true
                assertFailsWith<java.io.IOException> { client.sync.synchronize() }
                assertEquals(1, client.sync.status().pending)
                val account = requireNotNull(client.sync.status().account)
                val frozen = UltimaDatabase(client.driver).syncQueries.pending(account.accountId).executeAsOne().wire_request
                assertNotNull(frozen)
                val restarted = SqlServerSync(client.driver, client.dispatcher, client.faults, client.vault, System::currentTimeMillis)
                client.faults.offline = true
                assertFailsWith<java.io.IOException> { restarted.reconnect() }
                assertTrue(restarted.status().reconnecting)
                client.faults.offline = false
                restarted.synchronize()
                assertTrue(restarted.status().connected)
                assertFalse(restarted.status().reconnecting)
                assertEquals(0, restarted.status().pending)
                assertEquals(listOf(created.id), client.tasks.tasks().map { it.id })
                assertEquals(1, UltimaDatabase(client.driver).syncQueries.base("task", created.id).executeAsOne().revision)
                restarted.disconnect()
                assertTrue(client.vault.values.isEmpty())
                assertEquals(1, client.tasks.tasks().size)
            }
        } }
    }
    @Test fun unavailableKeyringRequiresExplicitSessionConsentAndRetainsRedeemedGrant() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport), Vault(false)).use { client ->
                val code = identities.bootstrap("Session").code
                assertFailsWith<SyncFailure> { client.sync.pair(connection, code, "Desktop", false, false) }
                assertFailsWith<SyncFailure> { client.sync.pair(connection, code, "Desktop", true, false) }
                assertNull(client.sync.status().account)
                assertTrue(client.sync.pair(connection, "", "Desktop", true, true))
                assertTrue(client.vault.values.isEmpty())
                val restarted = SqlServerSync(client.driver, client.dispatcher, client.faults, client.vault, System::currentTimeMillis)
                restarted.reconnect()
                assertFalse(restarted.status().connected)
                assertFailsWith<SyncFailure> { client.sync.pair(connection.copy(endpoint = "http://127.0.0.1:9"), "unused", "Desktop", true, true) }
            }
        } }
    }
    @Test fun serverDeletionPreservesOfflineDraftAndExplicitCopyUsesNewId() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { first -> Client(Faults(transport)).use { second ->
                first.sync.pair(connection, identities.bootstrap("Deletion").code, "Desktop", true, false)
                val code = first.sync.createPairing()
                second.sync.pair(connection, code, "Laptop", true, false)
                first.sync.confirmPairing(first.sync.devices().second.single().id)
                second.sync.pair(connection, code, "Laptop", true, false)
                val task = first.tasks.create(TaskDraft("Original")).task
                first.sync.synchronize(); second.sync.synchronize()
                val draft = second.tasks.tasks().single()
                second.tasks.edit(draft.id, draft.revision, draft.draft.copy(title = "Keep this draft"))
                val synced = first.tasks.tasks().single()
                first.tasks.undo(UndoTask(synced.id, synced.revision, null, null))
                first.sync.synchronize(); second.sync.synchronize()
                assertTrue(second.sync.status().conflicts.single().serverDeleted)
                assertEquals("Keep this draft", second.tasks.tasks().single().draft.title)
                second.sync.resolve(task.id, true)
                val copy = second.tasks.tasks().single()
                assertNotEquals(task.id, copy.id)
                second.sync.synchronize(); first.sync.synchronize()
                assertEquals(copy.id, first.tasks.tasks().single().id)
                assertEquals("Keep this draft", first.tasks.tasks().single().draft.title)
            } }
        } }
    }
    @Test fun disconnectSurvivesRestartWhenKeyringCannotBeCleared() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { client ->
                client.sync.pair(connection, identities.bootstrap("Disconnect").code, "Desktop", true, false)
                assertTrue(client.vault.values.isNotEmpty())
                client.vault.available = false
                client.sync.disconnect()
                assertTrue(client.vault.values.isNotEmpty())
                client.vault.available = true
                val restarted = SqlServerSync(client.driver, client.dispatcher, client.faults, client.vault, System::currentTimeMillis)
                restarted.reconnect()
                assertFalse(restarted.status().connected)
            }
        } }
    }
    private class Clock : TimerClock {
        var wall = System.currentTimeMillis()
        var tick = 1000L
        fun advance(ms: Long) { wall += ms; tick += ms }
        override suspend fun now() = ClockSnapshot(wall,tick,"test-boot")
    }
    private suspend fun pairClients(first: Client, second: Client, identities: IdentityService, connection: ServerConnection) {
        first.sync.pair(connection,identities.bootstrap("Timer account").code,"Desktop",true,false)
        val code=first.sync.createPairing()
        second.sync.pair(connection,code,"Laptop",true,false)
        first.sync.confirmPairing(first.sync.devices().second.single().id)
        second.sync.pair(connection,code,"Laptop",true,false)
    }
    @Test fun timerTakeoverPausesOldClockAndRetainsOfflineOverlap() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            val c1=Clock();val c2=Clock()
            Client(Faults(transport),clock=c1).use { first -> Client(Faults(transport),clock=c2).use { second ->
                pairClients(first,second,identities,connection)
                val timer1=SqlTimerRepository(first.driver,first.dispatcher)
                val timer2=SqlTimerRepository(second.driver,second.dispatcher)
                timer1.start(null,"Focused",c1.now())
                first.sync.synchronize();second.sync.synchronize()
                assertTrue(requireNotNull(first.sync.status().time).ownedHere)
                assertFalse(requireNotNull(second.sync.status().time).ownedHere)
                second.sync.takeTimer()
                assertNotNull(timer2.overview(c2.now(),100).running)
                c1.advance(5000);c2.advance(1000)
                first.sync.synchronize()
                assertNull(timer1.overview(c1.now(),100).running)
                assertEquals(5000,timer1.overview(c1.now(),100).totalMillis)
                val running=requireNotNull(timer2.overview(c2.now(),100).running)
                timer2.stop(running.id,running.revision,c2.now())
                second.sync.synchronize();first.sync.synchronize()
                val state=requireNotNull(first.sync.status().time)
                assertEquals(0,state.confirmedMillis)
                val keep=state.reviews.first { it.deviceName=="Desktop" }
                first.sync.reviewTime(keep.id)
                second.sync.synchronize()
                assertEquals(5000,requireNotNull(second.sync.status().time).confirmedMillis)
                assertEquals(5000,timer1.overview(c1.now(),100).totalMillis)
            } }
        } }
    }
    @Test fun lostTakeoverReplyCannotRestartAfterAnotherHandoff() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            val c1=Clock();val c2=Clock()
            Client(Faults(transport),clock=c1).use { first -> Client(Faults(transport),clock=c2).use { second ->
                pairClients(first,second,identities,connection)
                val timer1=SqlTimerRepository(first.driver,first.dispatcher)
                val timer2=SqlTimerRepository(second.driver,second.dispatcher)
                timer1.start(null,"Focused",c1.now());first.sync.synchronize();second.sync.synchronize()
                second.faults.dropTimerReply=true
                assertFailsWith<java.io.IOException> { second.sync.takeTimer() }
                assertNull(timer2.overview(c2.now(),100).running)
                first.sync.synchronize()
                assertNull(timer1.overview(c1.now(),100).running)
                first.sync.takeTimer()
                val restarted=SqlServerSync(second.driver,second.dispatcher,second.faults,second.vault,System::currentTimeMillis,c2)
                restarted.reconnect();restarted.synchronize()
                assertNull(timer2.overview(c2.now(),100).running)
                assertEquals(requireNotNull(first.sync.status().account).deviceId,requireNotNull(restarted.status().time).remote?.deviceId)
            } }
        } }
    }
    @Test fun lostClaimReplyStillClosesNativeClockAfterRemoteTakeover() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            val c1=Clock();val c2=Clock()
            Client(Faults(transport),clock=c1).use { first -> Client(Faults(transport),clock=c2).use { second ->
                pairClients(first,second,identities,connection)
                val timer=SqlTimerRepository(first.driver,first.dispatcher)
                timer.start(null,"Focused",c1.now())
                first.faults.dropTimerReply=true
                assertFailsWith<java.io.IOException> { first.sync.synchronize() }
                second.sync.synchronize();second.sync.takeTimer()
                c1.advance(500)
                val restarted=SqlServerSync(first.driver,first.dispatcher,first.faults,first.vault,System::currentTimeMillis,c1)
                restarted.reconnect();restarted.synchronize()
                assertNull(timer.overview(c1.now(),100).running)
                assertEquals(500,timer.overview(c1.now(),100).totalMillis)
            } }
        } }
    }
    @Test fun fastPauseResumeDoesNotLeaveTheOldServerSegmentOwned() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            val clock=Clock()
            Client(Faults(transport),clock=clock).use { client ->
                client.sync.pair(connection,identities.bootstrap("Fast resume").code,"Desktop",true,false)
                val timer=SqlTimerRepository(client.driver,client.dispatcher)
                timer.start(null,"Focused",clock.now());client.sync.synchronize()
                val running=requireNotNull(timer.overview(clock.now(),100).running)
                timer.pause(running.id,running.revision,clock.now())
                val paused=requireNotNull(timer.overview(clock.now(),100).current)
                timer.resume(paused.id,paused.revision,clock.now())
                client.sync.synchronize();client.sync.synchronize()
                assertTrue(requireNotNull(client.sync.status().time).ownedHere)
                val native=UltimaDatabase(client.driver).timeQueries.openSegment(requireNotNull(client.sync.status().account).accountId).executeAsOne()
                assertEquals(native.id,transport.timeState(connection,client.vault.values.values.single()).authority.segmentId)
            }
        } }
    }
    @Test fun pausedSessionResumesOnAnotherWorkspaceAndRecoversLostReply() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            val c1=Clock();val c2=Clock()
            Client(Faults(transport),clock=c1).use { first -> Client(Faults(transport),clock=c2).use { second ->
                pairClients(first,second,identities,connection)
                val timer1=SqlTimerRepository(first.driver,first.dispatcher)
                val timer2=SqlTimerRepository(second.driver,second.dispatcher)
                timer1.start(null,"Continue later",c1.now());first.sync.synchronize()
                c1.advance(1000)
                val running=requireNotNull(timer1.overview(c1.now(),100).running)
                timer1.pause(running.id,running.revision,c1.now());first.sync.synchronize();second.sync.synchronize()
                second.sync.loadPausedTimers(false)
                val paused=requireNotNull(second.sync.status().time).pausedSessions.single()
                assertEquals(running.id,paused.id)
                second.faults.dropTimerReply=true
                assertFailsWith<java.io.IOException> { second.sync.resumeTimer(paused.id) }
                assertNull(timer2.overview(c2.now(),100).running)
                val restarted=SqlServerSync(second.driver,second.dispatcher,second.faults,second.vault,System::currentTimeMillis,c2)
                restarted.reconnect();restarted.synchronize();restarted.synchronize()
                assertEquals(running.id,timer2.overview(c2.now(),100).running?.id)
                assertTrue(requireNotNull(restarted.status().time).ownedHere)
                val owner=requireNotNull(restarted.status().account).accountId
                assertEquals(1,UltimaDatabase(second.driver).timeQueries.sessionSegments(owner,running.id).executeAsList().size)
                assertEquals(1000,timer1.overview(c1.now(),100).totalMillis)
                val resumed=requireNotNull(timer2.overview(c2.now(),100).running)
                timer2.pause(resumed.id,resumed.revision,c2.now());restarted.synchronize()
                first.sync.loadPausedTimers(false)
                first.sync.finishTimer(paused.id)
                assertEquals(TimerStatus.STOPPED,timer1.overview(c1.now(),100).sessions.single().status)
                restarted.synchronize();restarted.loadPausedTimers(false)
                assertEquals(TimerStatus.STOPPED,timer2.overview(c2.now(),100).sessions.single().status)
                assertTrue(requireNotNull(restarted.status().time).pausedSessions.isEmpty())
                assertFailsWith<SyncFailure> { restarted.resumeTimer(paused.id) }
            } }
        } }
    }
    @Test fun stalePausedListCannotReplaceAnActiveTimer() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            val c1=Clock();val c2=Clock()
            Client(Faults(transport),clock=c1).use { first -> Client(Faults(transport),clock=c2).use { second ->
                pairClients(first,second,identities,connection)
                val timer1=SqlTimerRepository(first.driver,first.dispatcher)
                val timer2=SqlTimerRepository(second.driver,second.dispatcher)
                timer1.start(null,"Paused",c1.now());first.sync.synchronize()
                val run=requireNotNull(timer1.overview(c1.now(),100).running)
                timer1.pause(run.id,run.revision,c1.now());first.sync.synchronize();second.sync.synchronize()
                second.sync.loadPausedTimers(false)
                timer1.start(null,"Already active",c1.now());first.sync.synchronize()
                assertFailsWith<SyncFailure> { second.sync.resumeTimer(run.id) }
                assertNull(timer2.overview(c2.now(),100).running)
                assertEquals("Already active",requireNotNull(first.sync.status().time).remote?.activity)
            } }
        } }
    }
    @Test fun targetedReminderAlertsOnlyRecipientAndCancellationCannotEraseDelivery() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { first -> Client(Faults(transport)).use { second ->
                pairClients(first,second,identities,connection)
                val task=first.tasks.create(TaskDraft("Remote reminder")).task
                first.sync.synchronize();second.sync.synchronize()
                val sender=SqlReminderRepository(first.driver,first.dispatcher)
                val target=SqlReminderRepository(second.driver,second.dispatcher)
                sender.schedule(task.id,"Remote alert",ResolvedReminderTime(2000,"2030-01-01 12:00","UTC"),1000,requireNotNull(second.sync.status().account).deviceId)
                first.sync.synchronize();second.sync.synchronize()
                assertTrue(sender.claimDue(3000).isEmpty())
                val source=sender.reminders().single()
                // Recipient is offline while cancellation is accepted on the server.
                sender.cancel(source.id,source.revision);first.sync.synchronize()
                val claimed=target.claimDue(3000).single()
                target.complete(claimed.id,claimed.revision,NotificationSubmission(true,"Test notification submitted"))
                second.sync.synchronize();first.sync.synchronize()
                assertEquals(ReminderStatus.SUBMITTED,sender.reminders().single().status)
                assertTrue(first.sync.status().reminderNotices.isNotEmpty())
                val restarted=SqlServerSync(second.driver,second.dispatcher,second.faults,second.vault,System::currentTimeMillis)
                restarted.reconnect();restarted.synchronize()
                assertTrue(target.claimDue(4000).isEmpty())
            } }
        } }
    }
    @Test fun syncingAnInFlightReminderDoesNotInvalidateNativeCompletion() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { client ->
                client.sync.pair(connection,identities.bootstrap("Notification").code,"Desktop",true,false)
                val task=client.tasks.create(TaskDraft("Alert")).task
                val reminders=SqlReminderRepository(client.driver,client.dispatcher)
                reminders.schedule(task.id,"Alert",ResolvedReminderTime(2000,"2030-01-01 12:00","UTC"),1000)
                client.sync.synchronize()
                val claimed=reminders.claimDue(3000).single()
                client.sync.synchronize()
                reminders.complete(claimed.id,claimed.revision,NotificationSubmission(true,"Submitted"))
                client.sync.rebootstrap()
                assertEquals(ReminderStatus.SUBMITTED,reminders.reminders().single().status)
                assertTrue(reminders.claimDue(3500).isEmpty())
                client.sync.synchronize()
                assertEquals(ReminderStatus.SUBMITTED,reminders.reminders().single().status)
                assertTrue(reminders.claimDue(4000).isEmpty())
            }
        } }
    }
    @Test fun logoutLocksWorkspaceAcrossRestartAndRePairingRestoresSameAccount() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { first -> Client(Faults(transport)).use { second ->
                pairClients(first,second,identities,connection)
                val task=first.tasks.create(TaskDraft("Private account task")).task
                first.sync.synchronize();second.sync.synchronize()
                first.vault.available=false
                first.sync.logout()
                assertTrue(first.sync.status().locked)
                assertTrue(first.sync.status().conflicts.isEmpty())
                assertNull(first.sync.status().time)
                first.vault.available=true
                val restarted=SqlServerSync(first.driver,first.dispatcher,first.faults,first.vault,System::currentTimeMillis)
                restarted.reconnect()
                assertTrue(restarted.status().locked)
                assertFalse(restarted.status().connected)
                val code=second.sync.createPairing()
                assertFalse(restarted.pair(connection,code,"Desktop",false,false))
                second.sync.confirmPairing(second.sync.devices().second.single().id)
                assertTrue(restarted.pair(connection,code,"Desktop",false,false))
                assertFalse(restarted.status().locked)
                assertEquals(task.id,first.tasks.tasks().single().id)
                assertEquals(requireNotNull(second.sync.status().account).accountId,requireNotNull(restarted.status().account).accountId)
            } }
        } }
    }
    @Test fun explicitSnapshotRecoveryPreservesAckedDraftsMissingTasksAndTime() = runBlocking<Unit> {
        fixtureDatabase { identities,connection,store -> DesktopSyncTransport().use { transport ->
            val clock=Clock()
            Client(Faults(transport),clock=clock).use { first -> Client(Faults(transport)).use { second ->
                pairClients(first,second,identities,connection)
                val original=first.tasks.create(TaskDraft("Backup version")).task
                first.sync.synchronize();second.sync.synchronize()
                val principal=store.authenticate(first.vault.values.values.single())
                val backup=SyncService(store).snapshot(principal,null,"")
                val current=first.tasks.tasks().single()
                first.tasks.edit(current.id,current.revision,current.draft.copy(title="Acknowledged newer draft"))
                first.tasks.create(TaskDraft("Acknowledged missing task"))
                val timer=SqlTimerRepository(first.driver,first.dispatcher)
                timer.start(null,"Preserved history",clock.now());clock.advance(1000)
                val active=requireNotNull(timer.overview(clock.now(),100).running)
                timer.stop(active.id,active.revision,clock.now())
                first.sync.synchronize()
                val operations=UltimaDatabase(first.driver).outboxQueries.operations(principal.accountId.toString()).executeAsList().map { it.operation_id }.toSet()
                // Restore only this disposable test account to the earlier backup, leaving credentials intact.
                store.transaction(principal) { c ->
                    c.execute("DELETE FROM sync_change WHERE account_id=? AND cursor>?",principal.accountId,backup.cursor)
                    c.execute("DELETE FROM sync_entity WHERE account_id=?",principal.accountId)
                    c.execute("DELETE FROM operation_result WHERE account_id=?",principal.accountId)
                    c.execute("DELETE FROM timer_request WHERE account_id=?",principal.accountId)
                    c.execute("DELETE FROM timer_authority WHERE account_id=?",principal.accountId)
                    c.execute("DELETE FROM timer_segment WHERE account_id=?",principal.accountId)
                    c.execute("DELETE FROM timer_session WHERE account_id=?",principal.accountId)
                    backup.records.forEach { record -> c.execute("INSERT INTO sync_entity VALUES (?,?,?,?,?,?,?,?,?)",principal.accountId,record.kind,UUID.fromString(record.id),record.revision,record.payload.toString(),record.deleted,UUID.fromString(record.deviceId),UUID.fromString(record.operationId),record.cursor) }
                    c.execute("UPDATE account SET cursor=? WHERE id=?",backup.cursor,principal.accountId)
                }
                assertFailsWith<SyncFailure> { first.sync.synchronize() }
                first.sync.rebootstrap()
                assertEquals("Acknowledged newer draft",first.tasks.tasks().first { it.id==original.id }.draft.title)
                assertEquals(1,first.sync.status().conflicts.size)
                first.sync.resolve(original.id,true);first.sync.synchronize();second.sync.synchronize()
                assertEquals(setOf("Acknowledged newer draft","Acknowledged missing task"),second.tasks.tasks().map { it.draft.title }.toSet())
                assertEquals(1000,timer.overview(clock.now(),100).totalMillis)
                assertEquals(1000,TimeService(store).state(principal).confirmedMillis)
                assertTrue(UltimaDatabase(first.driver).outboxQueries.operations(principal.accountId.toString()).executeAsList().map { it.operation_id }.containsAll(operations))
            } }
        } }
    }
    @Test fun interruptedSnapshotDownloadResumesWithoutChangingLocalTasks() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { client ->
                client.sync.pair(connection,identities.bootstrap("Recovery").code,"Desktop",true,false)
                repeat(101) { client.tasks.create(TaskDraft("Task $it")) }
                client.sync.synchronize();client.sync.synchronize()
                val ids=client.tasks.tasks().map { it.id }.toSet()
                client.faults.dropSnapshotPage=true
                assertFailsWith<java.io.IOException> { client.sync.rebootstrap() }
                assertTrue(client.sync.status().recovering)
                assertEquals(ids,client.tasks.tasks().map { it.id }.toSet())
                val restarted=SqlServerSync(client.driver,client.dispatcher,client.faults,client.vault,System::currentTimeMillis)
                restarted.reconnect();restarted.synchronize()
                assertFalse(restarted.status().recovering)
                assertEquals(ids,client.tasks.tasks().map { it.id }.toSet())
                assertTrue(restarted.status().conflicts.isEmpty())
            }
        } }
    }
    @Test fun revokedReminderRecipientDoesNotBlockOtherQueuedReminders() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { first -> Client(Faults(transport)).use { second ->
                pairClients(first,second,identities,connection)
                val task=first.tasks.create(TaskDraft("Reminder targets")).task
                first.sync.synchronize()
                val reminders=SqlReminderRepository(first.driver,first.dispatcher)
                val peer=requireNotNull(second.sync.status().account).deviceId
                reminders.schedule(task.id,"Unavailable recipient",ResolvedReminderTime(2000,"2030-01-01 12:00","UTC"),1000,peer)
                reminders.schedule(task.id,"This device",ResolvedReminderTime(2000,"2030-01-01 12:00","UTC"),1000)
                first.sync.revokeDevice(peer)
                first.sync.synchronize()
                assertEquals(ReminderStatus.FAILED,reminders.reminders().first { it.title=="Unavailable recipient" }.status)
                assertEquals(listOf("This device"),reminders.claimDue(3000).map { it.title })
                assertTrue(first.sync.status().reminderNotices.isNotEmpty())
            } }
        } }
    }
    @Test fun actualServerShutdownPreservesOfflineTasksTimeAndRemindersAcrossRestart() = runBlocking<Unit> {
        fixtureControlled { identities,connection,_,shutdown -> DesktopSyncTransport().use { transport ->
            val clock=Clock()
            val path=Client(Faults(transport),clock=clock).use { client ->
                client.sync.pair(connection,identities.bootstrap("Outage").code,"Desktop",true,false)
                client.tasks.create(TaskDraft("Before shutdown"));client.sync.synchronize()
                shutdown()
                assertFails { client.sync.synchronize() }
                val offline=client.tasks.create(TaskDraft("Saved with server down")).task
                val timer=SqlTimerRepository(client.driver,client.dispatcher)
                timer.start(offline.id,"Offline work",clock.now());clock.advance(2000)
                val running=requireNotNull(timer.overview(clock.now(),100).running)
                timer.stop(running.id,running.revision,clock.now())
                SqlReminderRepository(client.driver,client.dispatcher).schedule(offline.id,"Offline reminder",ResolvedReminderTime(clock.wall+1000,"2030-01-01 12:00","UTC"),clock.wall)
                client.path
            }
            openDesktopDatabase(path).use { driver ->
                assertEquals(setOf("Before shutdown","Saved with server down"),SqlTaskRepository(driver,Dispatchers.IO).tasks().map { it.draft.title }.toSet())
                assertEquals(2000,SqlTimerRepository(driver,Dispatchers.IO).overview(clock.now(),100).totalMillis)
                assertEquals("Offline reminder",SqlReminderRepository(driver,Dispatchers.IO).reminders().single().title)
            }
        } }
    }
    @Test fun separateAccountWorkspacesDoNotShareContentOrLogoutState() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            val sharedVault=Vault()
            Client(Faults(transport),sharedVault).use { first -> Client(Faults(transport),sharedVault).use { second ->
                first.sync.pair(connection,identities.bootstrap("Account A").code,"Desktop A",true,false)
                second.sync.pair(connection,identities.bootstrap("Account B").code,"Desktop B",true,false)
                first.tasks.create(TaskDraft("Private A"));second.tasks.create(TaskDraft("Private B"))
                first.sync.synchronize();second.sync.synchronize()
                assertNotEquals(requireNotNull(first.sync.status().account).accountId,requireNotNull(second.sync.status().account).accountId)
                assertFalse(Files.isSameFile(first.path,second.path))
                first.sync.logout()
                assertTrue(first.sync.status().locked)
                assertFalse(second.sync.status().locked)
                assertTrue(second.sync.status().connected)
                assertEquals(listOf("Private B"),second.tasks.tasks().map { it.draft.title })
                assertEquals(1,sharedVault.values.size)
                assertEquals(listOf("Private A"),first.tasks.tasks().map { it.draft.title }) // Retained on disk, hidden by logout UI.
            } }
        } }
    }
    @Test fun transportRejectsPlainLanHttpBeforeSendingCode() = runBlocking<Unit> {
        DesktopSyncTransport().use { transport ->
            assertFailsWith<SyncFailure> { transport.join(ServerConnection("http://192.0.2.1", allowLoopbackHttp = true), JoinRequest("never-send", UUID.randomUUID().toString(), "Desktop")) }
            assertFailsWith<SyncFailure> { transport.join(ServerConnection("http://localhost", allowLoopbackHttp = true), JoinRequest("never-send", UUID.randomUUID().toString(), "Desktop")) }
        }
    }
    @Test fun remoteTaskCompletionReleasesFocusOnlyAfterSyncAndReopeningReblocks() = runBlocking<Unit> {
        fixture { identities, connection ->
            DesktopSyncTransport().use { transport ->
                Client(Faults(transport)).use { first ->
                    Client(Faults(transport)).use { second ->
                        pairClients(first, second, identities, connection)
                        val task = first.tasks.create(TaskDraft("Focus task")).task
                        first.sync.synchronize()
                        second.sync.synchronize()
                        val policy = SqlFocusRepository(first.driver, first.dispatcher).save(
                            FocusPolicy(enabled = true, timeEnabled = false, taskIds = setOf(task.id)),
                            0, "ACTIVATED", 0,
                        )
                        val day = FocusDay("2030-01-01", 1000, "20:00")
                        val remote = second.tasks.tasks().single()
                        second.tasks.move(remote.id, remote.revision, TaskStatus.DONE, null)
                        second.sync.synchronize()
                        assertTrue(evaluateFocus(policy, first.tasks.tasks(), 0, day).block)
                        first.sync.synchronize()
                        assertFalse(evaluateFocus(policy, first.tasks.tasks(), 0, day).block)
                        val done = second.tasks.tasks().single()
                        second.tasks.move(done.id, done.revision, TaskStatus.TODO, null)
                        second.sync.synchronize()
                        first.sync.synchronize()
                        assertTrue(evaluateFocus(policy, first.tasks.tasks(), 0, day).block)
                    }
                }
            }
        }
    }
    @Test fun publishedFocusSettingsRetryAndRequireDisabledLocalImport() = runBlocking<Unit> {
        fixture { identities, connection ->
            DesktopSyncTransport().use { transport ->
                Client(Faults(transport)).use { first ->
                    Client(Faults(transport)).use { second ->
                        pairClients(first, second, identities, connection)
                        val task = first.tasks.create(TaskDraft("Shared focus task")).task
                        first.sync.synchronize(); second.sync.synchronize()
                        val firstPolicies = SqlFocusRepository(first.driver, first.dispatcher)
                        val active = firstPolicies.save(FocusPolicy(enabled = true, overrideDay = "2030-01-01", taskIds = setOf(task.id)), 0, "ACTIVATED", 0)
                        val firstSharing = SqlFocusSharing(first.driver, first.dispatcher)
                        val secondSharing = SqlFocusSharing(second.driver, second.dispatcher)
                        firstSharing.publish(active.revision, 1)
                        first.faults.dropReply = true
                        assertFailsWith<java.io.IOException> { first.sync.synchronize() }
                        assertTrue(firstSharing.status().pending)
                        first.sync.synchronize(); second.sync.synchronize()
                        assertFalse(firstSharing.status().pending)
                        val shared = secondSharing.status().rules.single()
                        assertFalse(shared.policy.enabled)
                        assertNull(shared.policy.overrideDay)
                        val secondPolicies = SqlFocusRepository(second.driver, second.dispatcher)
                        assertNull(secondPolicies.load())
                        secondSharing.importRule(shared.id, shared.revision, 0, 2)
                        val imported = requireNotNull(secondPolicies.load())
                        assertFalse(imported.enabled)
                        assertNull(imported.overrideDay)
                        assertEquals(setOf(task.id), imported.taskIds)
                        secondPolicies.save(imported.copy(enabled = true), imported.revision, "ACTIVATED", 3)
                        assertFailsWith<FocusFailure> { secondSharing.importRule(shared.id, shared.revision, imported.revision + 1, 4) }
                        val current = requireNotNull(firstPolicies.load())
                        firstPolicies.save(current.copy(enabled = false, releaseTime = "21:00"), current.revision, "SETTINGS_SAVED", 5)
                        firstSharing.publish(current.revision + 1, 6)
                        first.sync.synchronize(); second.sync.synchronize()
                        assertEquals("21:00", secondSharing.status().rules.single().policy.releaseTime)
                        assertEquals("20:00", requireNotNull(secondPolicies.load()).releaseTime)
                        assertTrue(requireNotNull(secondPolicies.load()).enabled)
                        val beforeImport = requireNotNull(secondPolicies.load())
                        val disabled = secondPolicies.save(beforeImport.copy(enabled = false), beforeImport.revision, "DISABLED", 7)
                        assertFailsWith<FocusFailure> { secondSharing.importRule(shared.id, shared.revision, disabled.revision, 8) }
                        assertEquals(disabled, secondPolicies.load())
                        secondPolicies.save(disabled.copy(enabled = true), disabled.revision, "ACTIVATED", 9)
                        first.sync.revokeDevice(requireNotNull(second.sync.status().account).deviceId)
                        val local = requireNotNull(secondPolicies.load())
                        secondSharing.publish(local.revision, 7)
                        assertEquals(401, assertFailsWith<TransportFailure> { second.sync.synchronize() }.status)
                        assertTrue(secondSharing.status().pending)
                        assertTrue(requireNotNull(secondPolicies.load()).enabled)
                    }
                }
            }
        }
    }

    @Test fun restoredServerRequeuesPublishedFocusWithoutActivatingOrLosingLocalSettings() = runBlocking<Unit> {
        fixtureDatabase { identities, connection, store ->
            DesktopSyncTransport().use { transport ->
                Client(Faults(transport)).use { first ->
                    first.sync.pair(connection, identities.bootstrap("Focus restore").code, "Desktop", true, false)
                    val policies = SqlFocusRepository(first.driver, first.dispatcher)
                    val sharing = SqlFocusSharing(first.driver, first.dispatcher)
                    val policy = policies.save(FocusPolicy(tasksEnabled = false, enabled = true), 0, "ACTIVATED", 0)
                    sharing.publish(policy.revision, 1)
                    first.sync.synchronize()
                    assertEquals(1, sharing.status().rules.size)
                    val principal = store.authenticate(first.vault.values.values.single())
                    // Simulated older backup of this disposable test account only.
                    store.transaction(principal) { connection ->
                        connection.execute("DELETE FROM sync_change WHERE account_id=?", principal.accountId)
                        connection.execute("DELETE FROM sync_entity WHERE account_id=?", principal.accountId)
                        connection.execute("DELETE FROM operation_result WHERE account_id=?", principal.accountId)
                        connection.execute("UPDATE account SET cursor=0 WHERE id=?", principal.accountId)
                    }
                    assertFailsWith<SyncFailure> { first.sync.synchronize() }
                    first.sync.rebootstrap()
                    assertEquals(policy, policies.load())
                    assertTrue(sharing.status().pending)
                    first.sync.synchronize()
                    assertFalse(sharing.status().pending)
                    assertEquals(1, sharing.status().rules.size)
                    assertEquals(policy, policies.load())
                }
            }
        }
    }
    @Test fun focusAuditRetriesAndNeverChangesAnotherDevicesLocalOverride() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { first -> Client(Faults(transport)).use { second ->
                pairClients(first, second, identities, connection)
                val source = SqlFocusRepository(first.driver, first.dispatcher)
                val peer = SqlFocusRepository(second.driver, second.dispatcher)
                val initial = source.save(FocusPolicy(tasksEnabled = false, enabled = true), 0, "ACTIVATED", 1)
                source.save(initial.copy(overrideDay = "2030-01-01"), initial.revision, "OVERRIDE_TODAY", 2)
                val unchanged = peer.save(FocusPolicy(tasksEnabled = false, enabled = true), 0, "ACTIVATED", 3)
                first.faults.dropReply = true
                assertFailsWith<java.io.IOException> { first.sync.synchronize() }
                first.sync.synchronize(); second.sync.synchronize(); first.sync.synchronize()
                val history = SqlFocusSharing(second.driver, second.dispatcher).status().history
                assertEquals(3, history.size)
                assertEquals(3, history.map { it.id }.distinct().size)
                assertEquals(1, history.count { it.action == "OVERRIDE_TODAY" })
                assertEquals(unchanged, peer.load())
                assertNull(requireNotNull(peer.load()).overrideDay)
                first.sync.revokeDevice(requireNotNull(second.sync.status().account).deviceId)
                val disabled = peer.save(unchanged.copy(enabled = false), unchanged.revision, "DISABLED", 4)
                assertEquals(401, assertFailsWith<TransportFailure> { second.sync.synchronize() }.status)
                assertEquals(disabled, peer.load())
            } }
        } }
    }

    @Test fun focusAuditRestoresMissingHistoryWithoutChangingLocalPolicy() = runBlocking<Unit> {
        fixtureDatabase { identities, connection, store -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { client ->
                client.sync.pair(connection, identities.bootstrap("Audit recovery").code, "Desktop", true, false)
                val repository = SqlFocusRepository(client.driver, client.dispatcher)
                val policy = repository.save(FocusPolicy(tasksEnabled = false, enabled = true, overrideDay = "2030-01-01"), 0, "OVERRIDE_TODAY", 1)
                client.sync.synchronize()
                val history = SqlFocusSharing(client.driver, client.dispatcher).status().history
                assertEquals(1, history.size)
                val principal = store.authenticate(client.vault.values.values.single())
                store.transaction(principal) { c ->
                    c.execute("DELETE FROM sync_change WHERE account_id=?", principal.accountId)
                    c.execute("DELETE FROM sync_entity WHERE account_id=?", principal.accountId)
                    c.execute("DELETE FROM operation_result WHERE account_id=?", principal.accountId)
                    c.execute("UPDATE account SET cursor=0 WHERE id=?", principal.accountId)
                }
                assertFailsWith<SyncFailure> { client.sync.synchronize() }
                client.sync.rebootstrap(); client.sync.synchronize()
                assertEquals(history, SqlFocusSharing(client.driver, client.dispatcher).status().history)
                assertEquals(policy, repository.load())
            }
        } }
    }
    @Test fun rejectedAuditRemainsLocalAndExplicitRetryWorksAfterBackendUpgrade() = runBlocking<Unit> {
        fixture { identities, connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { client ->
                client.sync.pair(connection, identities.bootstrap("Audit retry").code, "Desktop", true, false)
                val policy = SqlFocusRepository(client.driver, client.dispatcher).save(FocusPolicy(tasksEnabled = false), 0, "SETTINGS_SAVED", 1)
                val sharing = SqlFocusSharing(client.driver, client.dispatcher)
                client.faults.rejectAudit = true
                client.sync.synchronize()
                assertTrue(sharing.status().history.isEmpty())
                assertNotNull(sharing.status().historyMessage)
                assertEquals(policy, SqlFocusRepository(client.driver, client.dispatcher).load())
                sharing.publish(policy.revision, 2); client.sync.synchronize()
                assertNotNull(sharing.status().historyMessage)
                client.faults.rejectAudit = false
                client.sync.synchronize()
                assertTrue(sharing.status().history.isEmpty())
                sharing.retryHistory(); client.sync.synchronize()
                assertEquals(setOf("SETTINGS_SAVED", "PUBLISH_REQUESTED"), sharing.status().history.map { it.action }.toSet())
                assertEquals(policy, SqlFocusRepository(client.driver, client.dispatcher).load())
            }
        } }
    }
    @Test fun addressedTextSurvivesLostAckRestartAndDeduplicatesReceipt() = runBlocking<Unit> {
        fixture { identities,connection -> DesktopSyncTransport().use { transport ->
            Client(Faults(transport)).use { first -> Client(Faults(transport)).use { second ->
                assertTrue(first.sync.pair(connection,identities.bootstrap("Inbox test").code,"Desktop",true,false))
                val code=first.sync.createPairing()
                assertFalse(second.sync.pair(connection,code,"Laptop",true,false))
                first.sync.confirmPairing(first.sync.devices().second.single().id)
                assertTrue(second.sync.pair(connection,code,"Laptop",true,false))
                first.sync.refreshInbox()
                val target=requireNotNull(second.sync.status().account).deviceId
                first.faults.offline=true
                first.sync.queueText(target,"Durable text with a link: https://example.test")
                assertEquals(InboxDelivery.QUEUED,first.sync.inboxStatus().items.single().status)
                assertFailsWith<java.io.IOException>{first.sync.refreshInbox()}
                first.faults.offline=false
                first.faults.dropInboxReply=true
                assertFailsWith<java.io.IOException>{first.sync.refreshInbox()}
                val restarted=SqlServerSync(first.driver,first.dispatcher,first.faults,first.vault,System::currentTimeMillis)
                restarted.reconnect();restarted.refreshInbox()
                assertEquals(InboxDelivery.SENT,restarted.inboxStatus().items.single().status)
                second.sync.refreshInbox();second.sync.refreshInbox()
                assertEquals("Durable text with a link: https://example.test",second.sync.inboxStatus().items.single().text)
                assertEquals(InboxDelivery.RECEIVED,second.sync.inboxStatus().items.single().status)
                restarted.queueText(target,"Do not send this")
                val cancelled=restarted.inboxStatus().items.first{it.status==InboxDelivery.QUEUED}
                restarted.cancelInbox(cancelled.id);restarted.refreshInbox();second.sync.refreshInbox()
                assertEquals(1,second.sync.inboxStatus().items.size)
                restarted.queueText(target,"Retain after revocation")
                restarted.revokeDevice(target);restarted.refreshInbox()
                assertTrue(restarted.inboxStatus().items.any{it.status==InboxDelivery.FAILED && it.text=="Retain after revocation"})
            } }
        } }
    }

}
