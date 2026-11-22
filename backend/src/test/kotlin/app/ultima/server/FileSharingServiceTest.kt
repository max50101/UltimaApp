package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.files.DiskBlobStore
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.flywaydb.core.Flyway

class FileSharingServiceTest {
    private fun id() = UUID.randomUUID().toString()

    private fun db(): PgStore {
        org.junit.Assume.assumeTrue(System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = System.getenv("ULTIMA_TEST_DATABASE_USER")
        val password = System.getenv("ULTIMA_TEST_DATABASE_PASSWORD")
        val schema = "sharing_" + id().replace("-", "")
        Flyway.configure()
            .dataSource(url, user, password)
            .schemas(schema)
            .defaultSchema(schema)
            .load()
            .migrate()
        return PgStore(
            url + (if ('?' in url) "&" else "?") + "currentSchema=$schema",
            user,
            password,
        )
    }

    private fun device(identity: IdentityService, owner: Principal? = null): Principal {
        val ticket =
            if (owner == null) identity.bootstrap("Account") else identity.createPairing(owner)
        val request = JoinRequest(ticket.code, id(), "Desktop")
        if (owner != null) {
            identity.join(request)
            identity.confirm(owner, ticket.id)
        }
        val reply = identity.join(request)
        val who = requireNotNull(reply.identity)
        return Principal(
            UUID.fromString(who.accountId),
            UUID.fromString(who.deviceId),
            sha256(requireNotNull(reply.credential)),
        )
    }

    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun upload(files: FileService, owner: Principal): StartFileUpload {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val request = StartFileUpload(id(), owner.deviceId.toString(), "shared.bin", 4, hash(bytes))
        files.beginShared(owner, request)
        files.upload(owner, request.id, FileChunk(0, Base64.getEncoder().encodeToString(bytes)))
        files.finish(owner, request.id)
        return request
    }

    @Test
    fun grantsAuthorizeAnAccountPerChunkAndCannotResurrectAfterRevocation() {
        val database = db()
        val identity = IdentityService(database)
        val a = device(identity)
        val b = device(identity)
        val b2 = device(identity, b)
        val stranger = device(identity)
        val root = Files.createTempDirectory("ultima-grant-")
        try {
            var time = 1000L
            val disk = DiskBlobStore(root)
            val files = FileService(database, disk) { time }
            val sharing = FileSharingService(database, disk) { time }
            val request = upload(files, a)
            assertTrue(files.list(a).files.isEmpty())
            val code = sharing.invite(b)
            val grant = sharing.grant(a, GrantSharedFile(request.id, code.code))
            assertEquals(grant, sharing.grant(a, GrantSharedFile(request.id, code.code)))
            assertEquals(grant.id, sharing.incoming(b2).grants.single().id)
            assertContentEquals(
                byteArrayOf(1, 2),
                Base64.getDecoder().decode(sharing.download(b2, grant.id, 0, 2).data),
            )
            for (p in listOf(a, stranger)) assertEquals(
                404,
                assertFailsWith<ApiFailure> { sharing.download(p, grant.id, 0, 1) }.status,
            )
            assertEquals(404, assertFailsWith<ApiFailure> { sharing.revoke(b, grant.id) }.status)
            val receipt = sharing.saved(b2, grant.id, FileSavedReceipt(request.sha256))
            assertEquals(time, receipt.savedAt)
            sharing.revoke(a, grant.id)
            assertEquals(
                410,
                assertFailsWith<ApiFailure> { sharing.download(b, grant.id, 2, 2) }.status,
            )
            assertEquals(
                SharedGrantState.REVOKED,
                sharing.grant(a, GrantSharedFile(request.id, code.code)).state,
            )
            val replacement = sharing.invite(b)
            assertEquals(
                410,
                assertFailsWith<ApiFailure> {
                        sharing.grant(a, GrantSharedFile(request.id, replacement.code))
                    }
                    .status,
            )
            time += 8 * 86400000L
            assertEquals(time, sharing.saved(b, grant.id, FileSavedReceipt(request.sha256)).savedAt)
            assertEquals(receipt, sharing.saved(b2, grant.id, FileSavedReceipt(request.sha256)))
            assertEquals(2, sharing.outgoing(a).grants.single().savedDeviceCount)
            identity.revoke(b, b2.deviceId.toString())
            assertEquals(
                401,
                assertFailsWith<ApiFailure> {
                        sharing.saved(b2, grant.id, FileSavedReceipt(request.sha256))
                    }
                    .status,
            )
            assertEquals(
                404,
                assertFailsWith<ApiFailure> {
                        sharing.saved(stranger, grant.id, FileSavedReceipt(request.sha256))
                    }
                    .status,
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun receiveCodesExpireRequireAnActiveIssuerAndOnlyBindOneDelivery() {
        val database = db()
        val identity = IdentityService(database)
        val a = device(identity)
        val b = device(identity)
        val issuer = device(identity, b)
        val root = Files.createTempDirectory("ultima-code-")
        try {
            var time = 1000L
            val disk = DiskBlobStore(root)
            val files = FileService(database, disk) { time }
            val sharing = FileSharingService(database, disk) { time }
            val request = upload(files, a)
            val other = upload(files, a)
            val used = sharing.invite(b)
            sharing.grant(a, GrantSharedFile(request.id, used.code))
            assertEquals(
                404,
                assertFailsWith<ApiFailure> {
                        sharing.grant(a, GrantSharedFile(other.id, used.code))
                    }
                    .status,
            )
            val expired = sharing.invite(b)
            time += 600001
            assertEquals(
                404,
                assertFailsWith<ApiFailure> {
                        sharing.grant(a, GrantSharedFile(other.id, expired.code))
                    }
                    .status,
            )
            val revoked = sharing.invite(issuer)
            identity.revoke(b, issuer.deviceId.toString())
            assertEquals(
                404,
                assertFailsWith<ApiFailure> {
                        sharing.grant(a, GrantSharedFile(other.id, revoked.code))
                    }
                    .status,
            )
            assertEquals(
                400,
                assertFailsWith<ApiFailure> {
                        sharing.grant(a, GrantSharedFile(other.id, sharing.invite(a).code))
                    }
                    .status,
            )
            val code = sharing.invite(b)
            assertEquals(
                404,
                assertFailsWith<ApiFailure> {
                        sharing.grant(b, GrantSharedFile(other.id, sharing.invite(a).code))
                    }
                    .status,
            )
            val unfinished = other.copy(id = id())
            files.beginShared(a, unfinished)
            assertEquals(
                409,
                assertFailsWith<ApiFailure> {
                        sharing.grant(a, GrantSharedFile(unfinished.id, code.code))
                    }
                    .status,
            )
            repeat(18) { sharing.invite(b) }
            assertEquals(429, assertFailsWith<ApiFailure> { sharing.invite(b) }.status)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun reciprocalAccountDownloadsUseAConsistentLockOrder() {
        val database = db()
        val identity = IdentityService(database)
        val a = device(identity)
        val b = device(identity)
        val root = Files.createTempDirectory("ultima-lock-order-")
        val pool = Executors.newFixedThreadPool(2)
        try {
            val disk = DiskBlobStore(root)
            val files = FileService(database, disk)
            val sharing = FileSharingService(database, disk)
            val ga = sharing.grant(a, GrantSharedFile(upload(files, a).id, sharing.invite(b).code))
            val gb = sharing.grant(b, GrantSharedFile(upload(files, b).id, sharing.invite(a).code))
            val ready = CountDownLatch(2)
            val futures =
                listOf(a to gb.id, b to ga.id).map { (p, id) ->
                    pool.submit {
                        ready.countDown()
                        check(ready.await(5, TimeUnit.SECONDS))
                        repeat(5) { sharing.download(p, id, 0, 4) }
                    }
                }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun textReceiptsAreDurableScopedAndNotReadClaims() {
        val database = db()
        val identity = IdentityService(database)
        val a = device(identity)
        val b = device(identity, a)
        val other = device(identity, a)
        val stranger = device(identity)
        var time = 1000L
        val inbox = InboxService(database) { time }
        val request = SendInboxText(id(), b.deviceId.toString(), "Persist before receipt")
        val query = TextReceiptQuery(listOf(request.id))
        inbox.send(a, request)
        assertNull(inbox.receipts(a, query).receipts.single().receivedAt)
        for (p in listOf(a, other, stranger)) assertNull(
            inbox.received(p, query).receipts.single().receivedAt
        )
        val receipt = inbox.received(b, query)
        time += 8 * 86400000L
        assertEquals(receipt, inbox.received(b, query))
        assertEquals(receipt, inbox.receipts(a, query))
        for (p in listOf(b, other, stranger)) assertNull(
            inbox.receipts(p, query).receipts.single().receivedAt
        )
        val mixed = inbox.receipts(a, TextReceiptQuery(listOf(request.id, id()))).receipts
        assertNotNull(mixed.first().receivedAt)
        assertNull(mixed.last().receivedAt)
        assertEquals(
            400,
            assertFailsWith<ApiFailure> { inbox.received(b, TextReceiptQuery(List(101) { id() })) }
                .status,
        )
        identity.revoke(a, b.deviceId.toString())
        assertEquals(401, assertFailsWith<ApiFailure> { inbox.received(b, query) }.status)
    }
}
