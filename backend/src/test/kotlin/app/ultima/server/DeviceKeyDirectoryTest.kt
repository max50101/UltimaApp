package app.ultima.server

import app.ultima.protocol.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.*
import java.util.UUID
import kotlin.test.*
import kotlinx.serialization.decodeFromString
import org.flywaydb.core.Flyway

/**
 * ADR-042, the server's directory of public keys. Runs only with a dedicated test database, like
 * the other storage tests. The keys here are made-up digits, not keys of any device.
 */
class DeviceKeyDirectoryTest {
    private fun id() = UUID.randomUUID().toString()

    private fun keys(digit: Char) = DevicePublicKeys("$digit".repeat(64), "${digit}0".repeat(32))

    private fun database(): PgStore {
        org.junit.Assume.assumeTrue(
            "Dedicated PostgreSQL test database required",
            System.getenv("ULTIMA_TEST_DATABASE_URL") != null,
        )
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "keys_" + id().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        return PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
    }

    private fun PgStore.principal(reply: JoinReply): Principal {
        val who = requireNotNull(reply.identity)
        return Principal(UUID.fromString(who.accountId), UUID.fromString(who.deviceId), sha256(requireNotNull(reply.credential)))
    }

    private fun IdentityService.owner(store: PgStore, name: String = "Personal"): Principal =
        store.principal(join(JoinRequest(bootstrap(name).code, id(), "Desktop")))

    /** A second device of [owner]'s account, admitted with a pairing code the owner confirms. */
    private fun IdentityService.second(store: PgStore, owner: Principal, deviceId: String = id()): Principal {
        val ticket = createPairing(owner)
        val request = JoinRequest(ticket.code, deviceId, "Laptop")
        assertEquals("pending_confirmation", join(request).status)
        confirm(owner, ticket.id)
        return store.principal(join(request))
    }

    private fun IdentityService.publish(device: Principal, keys: DevicePublicKeys) =
        publishKeys(device, device.deviceId.toString(), keys)

    @Test
    fun aDeviceUploadsItsOwnKeysAndItsAccountReadsThem() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val laptop = identities.second(store, desktop)
        assertTrue(identities.deviceKeys(desktop).isEmpty())

        identities.publish(desktop, keys('a'))
        // A device without keys yet is simply absent.
        assertEquals(
            listOf(DeviceKeyEntry(desktop.deviceId.toString(), keys('a').signingKey, keys('a').agreementKey)),
            identities.deviceKeys(laptop),
        )
        identities.publish(laptop, keys('b'))
        assertEquals(
            setOf(desktop.deviceId.toString() to keys('a').signingKey, laptop.deviceId.toString() to keys('b').signingKey),
            identities.deviceKeys(desktop).map { it.deviceId to it.signingKey }.toSet(),
        )
        // Uploading again replaces, and the same upload twice changes nothing.
        identities.publish(desktop, keys('c'))
        identities.publish(desktop, keys('c'))
        val entry = identities.deviceKeys(laptop).single { it.deviceId == desktop.deviceId.toString() }
        assertEquals(keys('c').signingKey, entry.signingKey)
        assertEquals(keys('c').agreementKey, entry.agreementKey)
    }

    @Test
    fun anotherAccountNeitherReadsNorWritesTheseKeys() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val stranger = identities.owner(store, "Other")
        identities.publish(desktop, keys('a'))

        assertTrue(identities.deviceKeys(stranger).isEmpty())
        assertEquals(403, assertFailsWith<ApiFailure> {
            identities.publishKeys(stranger, desktop.deviceId.toString(), keys('e'))
        }.status)
        identities.publish(stranger, keys('e'))
        assertEquals(keys('a').signingKey, identities.deviceKeys(desktop).single().signingKey)
        assertEquals(stranger.deviceId.toString(), identities.deviceKeys(stranger).single().deviceId)
    }

    @Test
    fun aDeviceCannotSetTheKeysOfAnotherDeviceOfItsAccount() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val laptop = identities.second(store, desktop)
        identities.publish(desktop, keys('a'))

        val refused = assertFailsWith<ApiFailure> { identities.publishKeys(laptop, desktop.deviceId.toString(), keys('e')) }
        assertEquals(403, refused.status)
        assertEquals("not_own_device", refused.code)
        assertEquals(403, assertFailsWith<ApiFailure> { identities.publishKeys(laptop, id(), keys('e')) }.status)
        assertEquals(400, assertFailsWith<ApiFailure> { identities.publishKeys(laptop, "not-an-id", keys('e')) }.status)
        assertEquals(keys('a').signingKey, identities.deviceKeys(laptop).single().signingKey)
    }

    @Test
    fun malformedKeysAreRefusedAndNothingIsStored() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val good = "a".repeat(64)
        val bad =
            listOf(
                "", "a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64), "a".repeat(62) + "  ",
                "0x" + "a".repeat(62), "a".repeat(64) + "\n", "a".repeat(128),
            )
        for (value in bad) {
            for (keys in listOf(DevicePublicKeys(value, good), DevicePublicKeys(good, value))) {
                val refused = assertFailsWith<ApiFailure> { identities.publish(desktop, keys) }
                assertEquals(400, refused.status)
                assertEquals("invalid_device_key", refused.code)
            }
        }
        assertTrue(identities.deviceKeys(desktop).isEmpty())
        // The table refuses the same by itself, should a later code path forget the check.
        assertFails {
            store.transaction { it.execute(
                "INSERT INTO device_key(device_id, signing_key, agreement_key, updated_at) VALUES (?, ?, ?, 0)",
                desktop.deviceId, "A".repeat(64), good,
            ) }
        }
    }

    @Test
    fun aRemovedDeviceIsNotServedAndCannotUploadOrRead() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val laptop = identities.second(store, desktop)
        identities.publish(desktop, keys('a'))
        identities.publish(laptop, keys('b'))

        identities.revoke(desktop, laptop.deviceId.toString())
        assertEquals(listOf(desktop.deviceId.toString()), identities.deviceKeys(desktop).map { it.deviceId })
        assertEquals(401, assertFailsWith<ApiFailure> { identities.publish(laptop, keys('c')) }.status)
        assertEquals(401, assertFailsWith<ApiFailure> { identities.deviceKeys(laptop) }.status)
        assertEquals(listOf(desktop.deviceId.toString()), identities.deviceKeys(desktop).map { it.deviceId })
    }

    @Test
    fun signingInAgainDropsTheOldKeysUntilNewOnesArrive() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val laptop = identities.second(store, desktop)
        identities.publish(laptop, keys('b'))
        assertEquals(1, identities.deviceKeys(desktop).size)

        // The same device is admitted again (a new link here; the account-ID join admits the same way).
        val again = identities.second(store, desktop, laptop.deviceId.toString())
        assertEquals(laptop.deviceId, again.deviceId)
        assertTrue(identities.deviceKeys(desktop).isEmpty())
        // The sign-in that ended can no longer put its keys back.
        assertEquals(401, assertFailsWith<ApiFailure> { identities.publish(laptop, keys('b')) }.status)
        identities.publish(again, keys('d'))
        assertEquals(keys('d').signingKey, identities.deviceKeys(desktop).single().signingKey)
    }

    @Test
    fun theMigrationAddsTheDirectoryToAnExistingDatabase() {
        val url = System.getenv("ULTIMA_TEST_DATABASE_URL")
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL test database required", url != null)
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "keys_" + id().replace("-", "")
        fun migrate(target: String?) {
            val migration = Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema)
            if (target != null) migration.target(target)
            migration.load().migrate()
        }
        migrate("13")
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val identities = IdentityService(store)
        // Written as the server of that version would have: its code knows no key table to clear.
        val credentialHash = sha256(opaqueSecret())
        val desktop = Principal(UUID.randomUUID(), UUID.randomUUID(), credentialHash)
        store.transaction { connection ->
            connection.execute("INSERT INTO account(id, name, number) VALUES (?, 'Personal', '123456789')", desktop.accountId)
            connection.execute(
                "INSERT INTO device(id, account_id, name, credential_hash) VALUES (?, ?, 'Desktop', ?)",
                desktop.deviceId, desktop.accountId, credentialHash,
            )
        }
        migrate(null)
        // A device paired before the directory existed has no keys and can upload them.
        assertTrue(identities.deviceKeys(desktop).isEmpty())
        identities.publish(desktop, keys('a'))
        assertEquals(desktop.deviceId.toString(), identities.deviceKeys(desktop).single().deviceId)
    }

    @Test
    fun theRoutesNeedADeviceCredentialAndCarryTheDirectory() = testApplication {
        val store = database()
        application { foundation(store) }
        val identities = IdentityService(store)
        val reply = identities.join(JoinRequest(identities.bootstrap("Personal").code, id(), "Desktop"))
        val token = requireNotNull(reply.credential)
        val device = requireNotNull(reply.identity).deviceId
        val other = identities.join(JoinRequest(identities.bootstrap("Other").code, id(), "Desktop"))
        val otherToken = requireNotNull(other.credential)
        suspend fun post(path: String, body: String, bearer: String? = null) =
            client.post("/v1$path") {
                contentType(ContentType.Application.Json)
                bearer?.let(::bearerAuth)
                setBody(body)
            }
        val body = syncJson.encodeToString(DevicePublicKeys.serializer(), keys('a'))

        assertEquals(HttpStatusCode.Unauthorized, post("/devices/$device/keys", body).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/devices/keys").status)
        assertEquals(HttpStatusCode.Unauthorized, post("/devices/$device/keys", body, "0".repeat(64)).status)
        assertEquals(HttpStatusCode.Forbidden, post("/devices/$device/keys", body, otherToken).status)
        assertEquals(HttpStatusCode.BadRequest, post("/devices/$device/keys", """{"signingKey":"zz","agreementKey":"zz"}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, post("/devices/$device/keys", """{"signingKey":"${"a".repeat(64)}"}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, post("/devices/$device/keys", "not json", token).status)
        assertEquals("[]", client.get("/v1/devices/keys") { bearerAuth(token) }.bodyAsText())

        assertEquals(HttpStatusCode.NoContent, post("/devices/$device/keys", body, token).status)
        val listed = syncJson.decodeFromString<List<DeviceKeyEntry>>(client.get("/v1/devices/keys") { bearerAuth(token) }.bodyAsText())
        assertEquals(listOf(DeviceKeyEntry(device, keys('a').signingKey, keys('a').agreementKey)), listed)
        assertEquals("[]", client.get("/v1/devices/keys") { bearerAuth(otherToken) }.bodyAsText())
        // The device list is unchanged by the directory.
        assertEquals(HttpStatusCode.OK, client.get("/v1/devices") { bearerAuth(token) }.status)
    }

    // Step 2: proofs and signatures. The server stores and serves them; it checks form and who
    // may store what, never whether a signature holds.

    private fun signature(digit: Char) = "$digit".repeat(128)

    private fun proof(digit: Char) = "$digit".repeat(64)

    private fun IdentityService.sign(signer: Principal, subject: Principal, keys: DevicePublicKeys, signature: String, proof: String? = null) =
        signKeys(signer, subject.deviceId.toString(), SignDeviceKeys(keys.signingKey, keys.agreementKey, signature, proof))

    @Test
    fun aDeviceSignsAnotherDevicesKeysAndTheDirectoryServesProofsAndSignatures() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val laptop = identities.second(store, desktop)
        identities.publish(desktop, keys('a'))
        identities.publish(laptop, keys('b').copy(proof = proof('1')))

        identities.sign(desktop, laptop, keys('b'), signature('c'), proof('2'))
        val entry = identities.deviceKeys(laptop).single { it.deviceId == laptop.deviceId.toString() }
        assertEquals(proof('1'), entry.proof)
        assertEquals(listOf(DeviceKeySignature(desktop.deviceId.toString(), signature('c'), proof('2'))), entry.signatures)
        assertTrue(identities.deviceKeys(laptop).single { it.deviceId == desktop.deviceId.toString() }.signatures.isEmpty())
        // A second signature of the same signer replaces the first; there is one per signer.
        identities.sign(desktop, laptop, keys('b'), signature('d'))
        assertEquals(
            listOf(DeviceKeySignature(desktop.deviceId.toString(), signature('d'), null)),
            identities.deviceKeys(desktop).single { it.deviceId == laptop.deviceId.toString() }.signatures,
        )
        // The same keys uploaded again keep the signatures and replace the proof.
        identities.publish(laptop, keys('b'))
        val kept = identities.deviceKeys(desktop).single { it.deviceId == laptop.deviceId.toString() }
        assertNull(kept.proof)
        assertEquals(1, kept.signatures.size)
    }

    @Test
    fun aSignatureIsStoredOnlyForADeviceOfTheSameAccountWithExactlyThoseKeys() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val laptop = identities.second(store, desktop)
        val stranger = identities.owner(store, "Other")
        identities.publish(laptop, keys('b'))
        identities.publish(stranger, keys('e'))

        fun refused(status: Int, code: String, block: () -> Unit) {
            val failure = assertFailsWith<ApiFailure> { block() }
            assertEquals(status to code, failure.status to failure.code)
        }
        // The signer has no keys of its own yet.
        refused(409, "signer_without_keys") { identities.sign(desktop, laptop, keys('b'), signature('c')) }
        identities.publish(desktop, keys('a'))
        refused(400, "own_device") { identities.sign(desktop, desktop, keys('a'), signature('c')) }
        // Another account's device, in either direction, is answered like a missing one.
        refused(404, "device_missing") { identities.sign(desktop, stranger, keys('e'), signature('c')) }
        refused(404, "device_missing") { identities.sign(stranger, laptop, keys('b'), signature('c')) }
        refused(404, "device_missing") { identities.signKeys(desktop, id(), SignDeviceKeys(keys('b').signingKey, keys('b').agreementKey, signature('c'))) }
        // Keys other than the ones on record, also with only one of the two differing.
        refused(409, "device_keys_changed") { identities.sign(desktop, laptop, keys('c'), signature('c')) }
        refused(409, "device_keys_changed") {
            identities.sign(desktop, laptop, DevicePublicKeys(keys('b').signingKey, keys('c').agreementKey), signature('c'))
        }
        for (bad in listOf("", "c".repeat(127), "c".repeat(129), "C".repeat(128), "g".repeat(128)))
            refused(400, "invalid_signature") { identities.sign(desktop, laptop, keys('b'), bad) }
        for (bad in listOf("", "1".repeat(63), "G".repeat(64)))
            refused(400, "invalid_proof") { identities.sign(desktop, laptop, keys('b'), signature('c'), bad) }
        refused(400, "invalid_proof") { identities.publish(desktop, keys('a').copy(proof = "short")) }
        assertTrue(identities.deviceKeys(desktop).all { it.signatures.isEmpty() })
        assertTrue(identities.deviceKeys(stranger).all { it.signatures.isEmpty() })
        // A device without keys cannot be signed.
        val third = identities.second(store, desktop)
        refused(409, "device_keys_changed") { identities.sign(desktop, third, keys('f'), signature('c')) }
        // The table refuses the same by itself.
        assertFails {
            store.transaction { it.execute(
                "INSERT INTO device_key_signature(device_id, signer_id, signature, created_at) VALUES (?, ?, ?, 0)",
                laptop.deviceId, laptop.deviceId, signature('c'),
            ) }
        }
    }

    @Test
    fun signaturesGoWithTheKeysTheyWereMadeForAndWithTheSigner() {
        val store = database()
        val identities = IdentityService(store)
        val desktop = identities.owner(store)
        val laptop = identities.second(store, desktop)
        val phone = identities.second(store, desktop)
        identities.publish(desktop, keys('a'))
        identities.publish(laptop, keys('b'))
        identities.publish(phone, keys('c'))
        fun signatures() =
            identities.deviceKeys(desktop).associate { entry -> entry.deviceId to entry.signatures.map { it.signerId }.toSet() }
        fun all() {
            identities.sign(desktop, laptop, identities.deviceKeys(desktop).single { it.deviceId == laptop.deviceId.toString() }.let { DevicePublicKeys(it.signingKey, it.agreementKey) }, signature('1'))
            identities.sign(laptop, desktop, keys('a'), signature('2'))
            identities.sign(laptop, phone, keys('c'), signature('3'))
            identities.sign(phone, laptop, identities.deviceKeys(desktop).single { it.deviceId == laptop.deviceId.toString() }.let { DevicePublicKeys(it.signingKey, it.agreementKey) }, signature('4'))
        }
        all()
        assertEquals(setOf(desktop.deviceId.toString(), phone.deviceId.toString()), signatures()[laptop.deviceId.toString()])

        // The laptop uploads other keys: an old signature must not stand beside them, and what
        // the old key signed is no longer served either.
        identities.publish(laptop, keys('d'))
        assertEquals(
            mapOf(desktop.deviceId.toString() to emptySet(), laptop.deviceId.toString() to emptySet<String>(), phone.deviceId.toString() to emptySet()),
            signatures(),
        )
        // Nor can the old signature be stored again for the new keys' device under the old keys.
        assertEquals(409, assertFailsWith<ApiFailure> { identities.sign(desktop, laptop, keys('b'), signature('1')) }.status)

        // Signing in again does the same, before any new keys arrive.
        all()
        val again = identities.second(store, desktop, laptop.deviceId.toString())
        assertTrue(signatures().values.all { it.isEmpty() })
        assertNull(identities.deviceKeys(desktop).find { it.deviceId == laptop.deviceId.toString() })
        identities.publish(again, keys('d'))

        // A removed device is not served, and neither is what it signed.
        identities.sign(phone, desktop, keys('a'), signature('5'))
        identities.sign(desktop, phone, keys('c'), signature('6'))
        identities.revoke(desktop, phone.deviceId.toString())
        assertEquals(
            mapOf(desktop.deviceId.toString() to emptySet(), laptop.deviceId.toString() to emptySet<String>()),
            signatures(),
        )
        assertEquals(404, assertFailsWith<ApiFailure> { identities.sign(desktop, phone, keys('c'), signature('6')) }.status)
        assertEquals(401, assertFailsWith<ApiFailure> { identities.sign(phone, desktop, keys('a'), signature('5')) }.status)
    }

    @Test
    fun theSignatureMigrationKeepsTheKeysAlreadyStored() {
        val url = System.getenv("ULTIMA_TEST_DATABASE_URL")
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL test database required", url != null)
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "keys_" + id().replace("-", "")
        fun migrate(target: String?) {
            val migration = Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema)
            if (target != null) migration.target(target)
            migration.load().migrate()
        }
        migrate("14")
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val identities = IdentityService(store)
        // Written as the server of that version would have.
        val credentialHash = sha256(opaqueSecret())
        val desktop = Principal(UUID.randomUUID(), UUID.randomUUID(), credentialHash)
        store.transaction { connection ->
            connection.execute("INSERT INTO account(id, name, number) VALUES (?, 'Personal', '123456789')", desktop.accountId)
            connection.execute(
                "INSERT INTO device(id, account_id, name, credential_hash) VALUES (?, ?, 'Desktop', ?)",
                desktop.deviceId, desktop.accountId, credentialHash,
            )
        }
        store.transaction { it.execute(
            "INSERT INTO device_key(device_id, signing_key, agreement_key, updated_at) VALUES (?, ?, ?, 0)",
            desktop.deviceId, keys('a').signingKey, keys('a').agreementKey,
        ) }
        migrate(null)
        assertEquals(
            listOf(DeviceKeyEntry(desktop.deviceId.toString(), keys('a').signingKey, keys('a').agreementKey)),
            identities.deviceKeys(desktop),
        )
        val laptop = identities.second(store, desktop)
        identities.publish(laptop, keys('b'))
        identities.sign(laptop, desktop, keys('a'), signature('1'))
        assertEquals(1, identities.deviceKeys(desktop).single { it.deviceId == desktop.deviceId.toString() }.signatures.size)
    }

    @Test
    fun aSignedRevocationIsAtomicAndOnlyVisibleInItsAccount() = testApplication {
        val store = database()
        application { foundation(store) }
        val identities = IdentityService(store)
        val first = identities.join(JoinRequest(identities.bootstrap("Personal").code, id(), "Desktop"))
        val desktop = store.principal(first)
        val laptop = identities.second(store, desktop)
        val stranger = identities.owner(store, "Other")
        identities.publish(desktop, keys('a'))
        identities.publish(laptop, keys('b'))
        identities.publish(stranger, keys('c'))
        val record = DeviceRemoval(laptop.deviceId.toString(), keys('b').signingKey, signature('d'))
        assertFailsWith<ApiFailure> { identities.revokeSigned(stranger, record) }
        assertFailsWith<ApiFailure> { identities.revokeSigned(desktop, record.copy(signingKey = "invalid")) }
        assertFalse(identities.devices(desktop).any { it.revoked })
        // The former key remains the subject of the proof even if the device replaced it.
        identities.publish(laptop, keys('d'))
        suspend fun post(token: String?) = client.post("/v1/devices/revoke-signed") {
            contentType(ContentType.Application.Json)
            token?.let(::bearerAuth)
            setBody(syncJson.encodeToString(DeviceRemoval.serializer(), record))
        }
        assertEquals(HttpStatusCode.Unauthorized, post(null).status)
        identities.revokeSigned(desktop, record.copy(signingKey = keys('d').signingKey))
        repeat(2) { assertEquals(HttpStatusCode.NoContent, post(requireNotNull(first.credential)).status) }
        assertEquals(listOf(record), identities.deviceKeys(desktop).single().removals)
        assertTrue(identities.deviceKeys(stranger).single().removals.isEmpty())
        assertEquals(laptop.deviceId.toString(), identities.devices(desktop).single { it.revoked }.id)
    }

    @Test
    fun theSignatureRouteNeedsADeviceCredential() = testApplication {
        val store = database()
        application { foundation(store) }
        val identities = IdentityService(store)
        val first = identities.join(JoinRequest(identities.bootstrap("Personal").code, id(), "Desktop"))
        val desktop = store.principal(first)
        val laptop = identities.second(store, desktop)
        identities.publish(desktop, keys('a'))
        identities.publish(laptop, keys('b'))
        val token = requireNotNull(first.credential)
        val path = "/v1/devices/${laptop.deviceId}/signature"
        val body = syncJson.encodeToString(SignDeviceKeys.serializer(), SignDeviceKeys(keys('b').signingKey, keys('b').agreementKey, signature('c'), proof('2')))
        suspend fun post(content: String, bearer: String? = null) =
            client.post(path) {
                contentType(ContentType.Application.Json)
                bearer?.let(::bearerAuth)
                setBody(content)
            }
        assertEquals(HttpStatusCode.Unauthorized, post(body).status)
        assertEquals(HttpStatusCode.Unauthorized, post(body, "0".repeat(64)).status)
        assertEquals(HttpStatusCode.BadRequest, post("""{"signingKey":"x"}""", token).status)
        assertEquals(HttpStatusCode.NoContent, post(body, token).status)
        val listed = syncJson.decodeFromString<List<DeviceKeyEntry>>(client.get("/v1/devices/keys") { bearerAuth(token) }.bodyAsText())
        assertEquals(
            listOf(DeviceKeySignature(desktop.deviceId.toString(), signature('c'), proof('2'))),
            listed.single { it.deviceId == laptop.deviceId.toString() }.signatures,
        )
    }
}
