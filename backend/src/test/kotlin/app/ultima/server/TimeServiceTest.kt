package app.ultima.server

import app.ultima.protocol.*
import org.flywaydb.core.Flyway
import java.util.UUID
import java.util.concurrent.*
import kotlin.test.*

class TimeServiceTest {
    private fun id()=UUID.randomUUID().toString()
    private fun store(target: String? = null): PgStore {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required",System.getenv("ULTIMA_TEST_DATABASE_URL")!=null)
        val url=requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"));val user=requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"));val password=requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema="time_"+id().replace("-","")
        val migration=Flyway.configure().dataSource(url,user,password).schemas(schema).defaultSchema(schema)
        if(target!=null) migration.target(target)
        migration.load().migrate()
        return PgStore(url+(if('?' in url) "&" else "?")+"currentSchema=$schema",user,password)
    }
    private fun IdentityService.account(): Principal {
        val joined=join(JoinRequest(bootstrap("Time tests").code,id(),"Desktop"))
        val identity=requireNotNull(joined.identity)
        return Principal(UUID.fromString(identity.accountId),UUID.fromString(identity.deviceId),sha256(requireNotNull(joined.credential)))
    }
    private fun IdentityService.peer(owner: Principal): Principal {
        val ticket=createPairing(owner);val request=JoinRequest(ticket.code,id(),"Laptop")
        join(request);confirm(owner,ticket.id)
        val joined=join(request)
        return Principal(owner.accountId,UUID.fromString(request.deviceId),sha256(requireNotNull(joined.credential)))
    }
    private fun upload(p: Principal,session: String,segment: String,start: Long,end: Long?,elapsed: Long)=TimeUpload(id(),
        TimerOperation(session,p.accountId.toString(),null,"Focused",start,if(end==null) "RUNNING" else "STOPPED",1,
            listOf(SegmentOperation(segment,p.deviceId.toString(),start,end,elapsed,false,false))))
    @Test fun handoffFencesStaleCommandsAndRetainsOverlappingEvidence() {
        val store=store();val identity=IdentityService(store);val first=identity.account();val second=identity.peer(first)
        var now=1000L;val time=TimeService(store) { now };val session=id();val firstSegment=id();val secondSegment=id()
        time.upload(first,upload(first,session,firstSegment,1000,null,0))
        assertEquals(1,time.command(first,TimerCommand(id(),0,"claim",session,firstSegment)).generation)
        now=2000
        time.upload(first,upload(first,session,firstSegment,1000,null,1000))
        val take=TimerCommand(id(),1,"take",session,secondSegment)
        val authority=time.command(second,take)
        assertEquals(2,authority.generation)
        assertEquals(second.deviceId.toString(),authority.deviceId)
        assertEquals(authority,time.command(second,take))
        assertEquals(409,assertFailsWith<ApiFailure> { time.command(first,TimerCommand(id(),1,"stop",session)) }.status)
        now=4000
        time.upload(first,upload(first,session,firstSegment,1000,3000,2000))
        time.upload(second,upload(second,session,secondSegment,2000,4000,2000))
        time.command(second,TimerCommand(id(),2,"stop",session))
        val state=time.state(first)
        assertEquals(0,state.confirmedMillis)
        assertEquals(4000,state.provisionalMillis)
        assertEquals(2,state.reviews.size)
        val reviewed=state.reviewToken
        time.upload(second,upload(second,id(),id(),5000,6000,1000))
        assertEquals(409,assertFailsWith<ApiFailure> { time.resolve(first,ResolveTime(firstSegment,reviewed)) }.status)
        time.resolve(first,ResolveTime(firstSegment,time.state(first).reviewToken))
        assertEquals(3000,time.state(second).confirmedMillis)
        assertEquals(0,time.state(second).provisionalMillis)
        assertEquals(3,store.transaction(first) { c->c.rows("SELECT count(*) FROM timer_segment WHERE account_id=?",first.accountId) { it.getInt(1) }.single() })
    }
    @Test fun concurrentClaimsHaveOneWinner() {
        val store=store();val identity=IdentityService(store);val first=identity.account();val second=identity.peer(first);val time=TimeService(store) { 1000 }
        val pairs=listOf(first,second).map { p->val session=id();val segment=id();time.upload(p,upload(p,session,segment,1000,null,0));p to TimerCommand(id(),0,"claim",session,segment) }
        val pool=Executors.newFixedThreadPool(2);val gate=CountDownLatch(1)
        try {
            val futures=pairs.map { (p,command)->pool.submit<Int> { gate.await();try { time.command(p,command);200 } catch(f:ApiFailure) { f.status } } }
            gate.countDown()
            assertEquals(listOf(200,409),futures.map { it.get(15,TimeUnit.SECONDS) }.sorted())
            assertEquals(1,time.state(first).authority.generation)
        } finally { pool.shutdownNow() }
    }
    @Test fun finalizedEvidenceIsImmutableAndAccountScoped() {
        val store=store();val identity=IdentityService(store);val first=identity.account();val second=identity.peer(first);val outsider=identity.account();val time=TimeService(store) { 2000 }
        val session=id();val segment=id();val request=upload(first,session,segment,1000,2000,1000)
        val ack=time.upload(first,request)
        assertEquals(ack,time.upload(first,request))
        assertEquals(1000,time.state(second).confirmedMillis)
        assertEquals(0,time.state(outsider).confirmedMillis)
        assertEquals(409,assertFailsWith<ApiFailure> { time.upload(first,request.copy(operationId=id(),session=request.session.copy(segments=request.session.segments.map { it.copy(elapsedMillis=2000) }))) }.status)
        assertEquals(400,assertFailsWith<ApiFailure> { time.upload(second,request.copy(operationId=id())) }.status)
        assertEquals(404,assertFailsWith<ApiFailure> { time.resolve(outsider,ResolveTime(segment,time.state(outsider).reviewToken)) }.status)
        assertEquals(409,assertFailsWith<ApiFailure> { time.upload(first,request.copy(session=request.session.copy(status="PAUSED"))) }.status)
        identity.revoke(first,second.deviceId.toString())
        assertEquals(401,assertFailsWith<ApiFailure> { time.state(second) }.status)
    }
    @Test fun openOverlapsCannotBeConfirmed() {
        val store=store();val identity=IdentityService(store);val a=identity.account();val b=identity.peer(a);val time=TimeService(store) { 3000 }
        val s1=id();val s2=id();val part=id()
        time.upload(a,upload(a,s1,part,1000,2000,1000))
        time.upload(b,upload(b,s2,id(),1500,null,500))
        assertEquals(409,assertFailsWith<ApiFailure> { time.resolve(a,ResolveTime(part,time.state(a).reviewToken)) }.status)
        assertEquals(0,time.state(a).confirmedMillis)
    }
    private fun pausedSession(time: TimeService,p: Principal): String {
        val session=id();val segment=id()
        time.upload(p,upload(p,session,segment,1000,null,0))
        val generation=time.state(p).authority.generation
        time.command(p,TimerCommand(id(),generation,"claim",session,segment))
        time.upload(p,upload(p,session,segment,1000,1000,0))
        time.command(p,TimerCommand(id(),generation+1,"pause",session))
        return session
    }
    @Test fun pausedSessionsResumeOnAnotherDeviceButFinishedSessionsStayFinished() {
        val store=store();val identities=IdentityService(store);val owner=identities.account();val peer=identities.peer(owner);val outsider=identities.account()
        val time=TimeService(store) { 1000 };val session=pausedSession(time,owner)
        assertEquals(listOf(session),time.paused(peer,null).sessions.map { it.id })
        assertTrue(time.paused(outsider,null).sessions.isEmpty())
        val resume=TimerCommand(id(),2,"resume",session,id())
        val authority=time.command(peer,resume)
        assertEquals(peer.deviceId.toString(),authority.deviceId)
        assertEquals(3,authority.generation)
        assertEquals(authority,time.command(peer,resume))
        assertTrue(time.paused(owner,null).sessions.isEmpty())
        time.command(peer,TimerCommand(id(),3,"stop",session))
        val source=store.transaction(owner) { c-> c.rows("SELECT id FROM timer_segment WHERE account_id=? AND device_id=?",owner.accountId,owner.deviceId) { it.getString(1) }.single() }
        val late=upload(owner,session,source,1000,1000,0)
        time.upload(owner,late.copy(session=late.session.copy(status="RUNNING")))
        assertTrue(time.paused(peer,null).sessions.isEmpty())
        assertEquals(409,assertFailsWith<ApiFailure> { time.command(owner,TimerCommand(id(),4,"resume",session,id())) }.status)
        assertEquals(409,assertFailsWith<ApiFailure> { time.command(owner,TimerCommand(id(),2,"resume",session,id())) }.status)
        val unclaimed=id()
        time.upload(owner,upload(owner,session,unclaimed,2000,null,0))
        assertEquals(409,assertFailsWith<ApiFailure> { time.command(owner,TimerCommand(id(),4,"claim",session,unclaimed)) }.status)
        val finish=pausedSession(time,owner)
        val generation=time.state(owner).authority.generation
        val command=TimerCommand(id(),generation,"finish",finish)
        assertEquals(generation+1,time.command(peer,command).generation)
        assertEquals(time.command(peer,command),time.command(peer,command))
        assertTrue(time.paused(owner,null).sessions.none { it.id==finish })
    }
    @Test fun pausedSessionPagesAreBoundedAndAccountScoped() {
        val store=store();val identities=IdentityService(store);val owner=identities.account();val time=TimeService(store) { 1000 }
        repeat(51) {
            val request=upload(owner,id(),id(),1000,2000,1000)
            time.upload(owner,request.copy(session=request.session.copy(status="PAUSED")))
        }
        val first=time.paused(owner,null)
        assertEquals(50,first.sessions.size)
        val second=time.paused(owner,requireNotNull(first.nextCursor))
        assertEquals(1,second.sessions.size)
        assertNull(second.nextCursor)
        assertEquals(51,(first.sessions+second.sessions).map { it.id }.distinct().size)
        assertEquals(400,assertFailsWith<ApiFailure> { time.paused(owner,"invalid") }.status)
        assertEquals(400,assertFailsWith<ApiFailure> { time.paused(owner,"1000:not-a-uuid") }.status)
    }
    @Test fun competingResumesHaveOneWinner() {
        val store=store();val identities=IdentityService(store);val owner=identities.account();val peer=identities.peer(owner)
        val time=TimeService(store) { 1000 };val session=pausedSession(time,owner)
        val pool=Executors.newFixedThreadPool(2);val gate=CountDownLatch(1)
        try {
            val attempts=listOf(owner,peer).map { p->pool.submit<Int> { gate.await();try { time.command(p,TimerCommand(id(),2,"resume",session,id()));200 } catch(f:ApiFailure) { f.status } } }
            gate.countDown()
            assertEquals(listOf(200,409),attempts.map { it.get(15,TimeUnit.SECONDS) }.sorted())
            assertEquals(3,time.state(owner).authority.generation)
        } finally { pool.shutdownNow() }
    }

    @Test fun migrationRecognizesPriorAuthorityWithoutRewritingEvidence() {
        val store=store("3");val owner=IdentityService(store).account()
        val active=id();val paused=id();val unclaimed=id()
        val schema=store.transaction(owner) { c ->
            listOf(active,paused,unclaimed).forEach { session ->
                c.execute("INSERT INTO timer_session(account_id,id,activity,started_at,status) VALUES (?,?,?,1000,?)",owner.accountId,uuid(session),"Preserved",if(session==active) "RUNNING" else "PAUSED")
                c.execute("INSERT INTO timer_segment(account_id,id,session_id,device_id,started_at,ended_at,elapsed_ms,estimated,clock_changed,updated_at,boundary) VALUES (?,?,?,?,1000,?,1000,FALSE,FALSE,2000,?)",
                    owner.accountId,UUID.randomUUID(),uuid(session),owner.deviceId,if(session==active) null else 2000L,if(session==paused) 2000L else null)
            }
            c.execute("INSERT INTO timer_authority(account_id,generation,session_id,device_id) VALUES (?,1,?,?)",owner.accountId,uuid(active),owner.deviceId)
            c.rows("SELECT current_schema()") { it.getString(1) }.single()
        }
        Flyway.configure().dataSource(requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL")),requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER")),requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))).schemas(schema).defaultSchema(schema).load().migrate()
        val controlled=store.transaction(owner) { c->c.rows("SELECT id,controlled FROM timer_session WHERE account_id=?",owner.accountId) { it.getString(1) to it.getBoolean(2) }.toMap() }
        assertEquals(mapOf(active to true,paused to true,unclaimed to false),controlled)
        assertEquals(3,store.transaction(owner) { c->c.rows("SELECT count(*) FROM timer_segment WHERE account_id=?",owner.accountId) { it.getInt(1) }.single() })
    }

}
