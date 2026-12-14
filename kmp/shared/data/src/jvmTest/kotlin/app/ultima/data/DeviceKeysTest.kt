package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.DeviceKeyEntry
import app.ultima.protocol.DevicePublicKeys
import app.ultima.server.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway

/**
 * The device's own keys (ADR-042): where the private halves are kept, when they are made and
 * replaced, and that the server's directory gets the public halves. Assertions compare keys and
 * never print them.
 */
class DeviceKeysTest {
    /** Accepts what the real stores accept: 64 hexadecimal digits per entry. */
    private class Vault : CredentialStore {
        val values = mutableMapOf<String, String>()
        var refuseKeys = false

        /** Entries the store cannot be asked about right now. */
        var unreadable = emptySet<String>()

        override suspend fun read(key: String) = values[key].takeIf { key !in unreadable }

        override suspend fun lookup(key: String): StoredCredential =
            when {
                key in unreadable -> StoredCredential.Unreadable
                else -> values[key]?.let { StoredCredential.Found(it) } ?: StoredCredential.Absent
            }

        override suspend fun write(key: String, credential: String): Boolean {
            if (!Regex("[0-9a-f]{64}").matches(credential)) return false
            if (refuseKeys && key.endsWith("-key")) return false
            values[key] = credential
            return true
        }

        override suspend fun remove(key: String): Boolean {
            values.remove(key)
            return true
        }

        fun keyEntries() = values.filterKeys { it.endsWith("-key") }
    }

    private val crypto = JdkDeviceCrypto()

    /** What the device remembers about its keys outside the key store; it outlives a restart. */
    private class Marker : KeyMarker {
        val states = mutableMapOf<String, String>()

        override suspend fun get(storeKey: String) = states[storeKey]

        override suspend fun set(storeKey: String, state: String) {
            states[storeKey] = state
        }
    }

    private val marker = Marker()

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    /** The public keys that belong to the private halves in [vault]. */
    private fun publicOf(vault: Vault): DevicePublicKeys {
        val entries = vault.keyEntries()
        assertEquals(2, entries.size)
        return DevicePublicKeys(
            crypto.signingPublicKey(bytes(entries.entries.single { it.key.endsWith("|signing-key") }.value)).hex(),
            crypto.agreementPublicKey(bytes(entries.entries.single { it.key.endsWith("|agreement-key") }.value)).hex(),
        )
    }

    private fun assertKeys(expected: DevicePublicKeys, actual: DevicePublicKeys) =
        assertTrue(expected == actual, "The public keys differ.")

    /** A key store that holds the device credential, as it does for a linked device. */
    private fun linked(vararg workspaces: String) = Vault().apply { workspaces.forEach { values[it] = "c".repeat(64) } }

    @Test
    fun keysAreMadeOnceKeptInTheStoreAndFoundAgain() = runBlocking<Unit> {
        val vault = linked("workspace", "other")
        val first = DeviceKeys(vault, crypto, marker).current("workspace")
        assertEquals(setOf("workspace|signing-key", "workspace|agreement-key"), vault.keyEntries().keys)
        assertTrue(Regex("[0-9a-f]{64}").matches(first.signingKey) && Regex("[0-9a-f]{64}").matches(first.agreementKey))
        assertKeys(first, publicOf(vault))
        // Two different private keys, and the public halves are not the stored values.
        assertEquals(2, vault.keyEntries().values.toSet().size)
        assertFalse(first.signingKey in vault.values.values || first.agreementKey in vault.values.values)
        // The next start reads the same keys instead of making new ones.
        assertKeys(first, DeviceKeys(vault, crypto, marker).current("workspace"))
        // Another workspace has keys of its own.
        val other = DeviceKeys(vault, crypto, marker).current("other")
        assertFalse(other == first)
        assertEquals(4, vault.keyEntries().size)
    }

    @Test
    fun signingInAgainReplacesTheKeys() = runBlocking<Unit> {
        val vault = linked("workspace")
        val keys = DeviceKeys(vault, crypto, marker)
        val first = keys.current("workspace")
        val second = keys.renew("workspace", persist = true)
        assertFalse(first.signingKey == second.signingKey || first.agreementKey == second.agreementKey)
        assertKeys(second, publicOf(vault))
        assertKeys(second, keys.current("workspace"))
        assertKeys(second, DeviceKeys(vault, crypto, marker).current("workspace"))
    }

    @Test
    fun withoutTheStoreKeysLastForTheSessionAndNothingIsWritten() = runBlocking<Unit> {
        val vault = linked("workspace")
        val earlier = DeviceKeys(vault, crypto, marker).current("workspace")
        // A session-only sign-in also removes the keys of the sign-in before it.
        val keys = DeviceKeys(vault, crypto, marker)
        val session = keys.renew("workspace", persist = false)
        assertTrue(vault.keyEntries().isEmpty())
        assertFalse(session == earlier)
        assertKeys(session, keys.current("workspace"))

        // A store that refuses the keys leaves none behind, not half a pair either.
        vault.refuseKeys = true
        val refused = DeviceKeys(vault, crypto, marker)
        val held = refused.renew("workspace", persist = true)
        assertTrue(vault.keyEntries().isEmpty())
        assertKeys(held, refused.current("workspace"))
    }

    @Test
    fun aStoreThatCannotBeReadIsNotTakenForAStoreWithoutKeys() = runBlocking<Unit> {
        val vault = linked("workspace")
        val first = DeviceKeys(vault, crypto, marker).current("workspace")
        val stored = vault.values.toMap()
        suspend fun refused(what: String) {
            assertFailsWith<DeviceKeysUnreadable>(what) { DeviceKeys(vault, crypto, marker).current("workspace") }
        }

        // A locked keyring: nothing is made, nothing is written, and the keys are there afterwards.
        vault.unreadable = setOf("workspace|signing-key", "workspace|agreement-key")
        refused("both entries unreadable")
        vault.unreadable = setOf("workspace|agreement-key")
        refused("one entry unreadable")
        vault.unreadable = emptySet()
        assertEquals(stored, vault.values.toMap())
        assertKeys(first, DeviceKeys(vault, crypto, marker).current("workspace"))

        // Half a pair and a damaged entry are not replaced behind the user's back either.
        vault.values.remove("workspace|agreement-key")
        refused("half a pair")
        assertEquals(setOf("workspace", "workspace|signing-key"), vault.values.keys)
        vault.values["workspace|agreement-key"] = "not a key"
        refused("a damaged entry")
        vault.values.remove("workspace|agreement-key")
        vault.values.remove("workspace|signing-key")

        // "No keys" is believed only from a store that answers for the credential beside them:
        // a keyring that says "not found" to everything may simply be locked.
        vault.unreadable = setOf("workspace")
        refused("the credential is unreadable")
        vault.unreadable = emptySet()
        val credential = vault.values.remove("workspace")
        refused("the credential is not found either")
        assertTrue(vault.values.isEmpty())
        // The credential answers again and the keys still do not: this device knows the store
        // kept keys for it, so "none here" is not believed and nothing is made.
        vault.values["workspace"] = credential!!
        refused("keys on record as stored are not found")
        assertEquals(setOf("workspace"), vault.values.keys)
        assertFalse(DeviceKeys(vault, crypto, marker).takeRemadeAfterLoss())
    }

    @Test
    fun keysAreMadeWithoutAskingOnlyForADeviceThatNeverHadAny() = runBlocking<Unit> {
        // Linked before keys existed: the store has the credential, and nothing is on record.
        val vault = linked("workspace")
        val keys = DeviceKeys(vault, crypto, marker)
        val made = keys.current("workspace")
        assertKeys(made, publicOf(vault))
        assertFalse(keys.takeRemadeAfterLoss())
        assertEquals(KeyMarker.STORED, marker.states["workspace"])

        // A sign-in whose keys the store refused while it took the credential: they lasted for
        // that run. The next start makes new ones, and says so instead of doing it in silence.
        vault.refuseKeys = true
        val session = DeviceKeys(vault, crypto, marker).renew("workspace", persist = true)
        assertEquals(KeyMarker.SESSION, marker.states["workspace"])
        vault.refuseKeys = false
        val next = DeviceKeys(vault, crypto, marker)
        val remade = next.current("workspace")
        assertFalse(remade == session)
        assertTrue(next.takeRemadeAfterLoss())
        assertFalse(next.takeRemadeAfterLoss())
        assertEquals(KeyMarker.STORED, marker.states["workspace"])

        // Keys found in the store put themselves on record, for stores filled before the record existed.
        marker.states.clear()
        assertKeys(remade, DeviceKeys(vault, crypto, marker).current("workspace"))
        assertEquals(KeyMarker.STORED, marker.states["workspace"])
        // Forgetting clears the record with the keys.
        DeviceKeys(vault, crypto, marker).forget("workspace")
        assertEquals(KeyMarker.NONE, marker.states["workspace"])
    }

    @Test
    fun forgettingRemovesStoredAndHeldKeys() = runBlocking<Unit> {
        val vault = linked("workspace")
        val keys = DeviceKeys(vault, crypto, marker)
        val first = keys.current("workspace")
        assertTrue(keys.forget("workspace"))
        assertTrue(vault.keyEntries().isEmpty())
        assertFalse(first == keys.current("workspace"))
    }

    // Against the real server.

    private class OldServer(private val real: SyncTransport) : SyncTransport by real {
        override suspend fun publishDeviceKeys(connection: ServerConnection, token: String, deviceId: String, keys: DevicePublicKeys) =
            throw TransportFailure(404, "request_failed")
    }

    private inner class Client(
        transport: SyncTransport,
        val vault: Vault = Vault(),
        val path: Path = Files.createTempDirectory("ultima-keys-").resolve("ultima.db"),
        withKeys: Boolean = true,
    ) : AutoCloseable {
        val driver = openDesktopDatabase(path)
        val sync =
            SqlServerSync(
                driver, Dispatchers.IO.limitedParallelism(1), transport, vault, System::currentTimeMillis,
                deviceCrypto = crypto.takeIf { withKeys },
            )

        override fun close() = driver.close()
    }

    private suspend fun server(block: suspend (PgStore, ServerConnection) -> Unit) {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "keys_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        val store = PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        try {
            block(store, ServerConnection("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true))
        } finally {
            server.stop(0, 1000)
        }
    }

    /** What the server's directory hands the account of [client], read with the client's own credential. */
    private fun directory(store: PgStore, client: Client): List<DeviceKeyEntry> {
        val credential = client.vault.values.entries.single { !it.key.endsWith("-key") }.value
        return IdentityService(store).deviceKeys(store.authenticate(credential))
    }

    private suspend fun Client.entry(): DeviceKeyEntry {
        val own = publicOf(vault)
        return DeviceKeyEntry(sync.status().account!!.deviceId, own.signingKey, own.agreementKey)
    }

    @Test
    fun aNewDeviceAndOneLinkedEarlierBothGetKeysAndTheDirectoryServesThem() = runBlocking<Unit> {
        server { store, connection ->
            DesktopSyncTransport().use { transport ->
                val identities = IdentityService(store)
                Client(transport).use { desktop ->
                    assertTrue(desktop.sync.pair(connection, identities.bootstrap("Personal").code, "Desktop", true, false))
                    assertTrue(desktop.sync.deviceKeysPublished)
                    assertEquals(listOf(desktop.entry()), directory(store, desktop))

                    // A laptop linked by an application from before the keys existed has none.
                    val vault = Vault()
                    val path = Files.createTempDirectory("ultima-keys-").resolve("ultima.db")
                    Client(transport, vault, path, withKeys = false).use { old ->
                        val ticket = desktop.sync.createPairing()
                        assertFalse(old.sync.pair(connection, ticket, "Laptop", true, false))
                        desktop.sync.confirmPairing(desktop.sync.devices().second.single().id)
                        assertTrue(old.sync.pair(connection, ticket, "Laptop", true, false))
                        assertFalse(old.sync.deviceKeysPublished)
                    }
                    assertTrue(vault.keyEntries().isEmpty())
                    assertEquals(1, directory(store, desktop).size)

                    // The updated application makes them at its next start, without pairing again.
                    val first =
                        Client(transport, vault, path).use { laptop ->
                            laptop.sync.reconnect()
                            assertTrue(laptop.sync.status().connected)
                            assertTrue(laptop.sync.deviceKeysPublished)
                            assertEquals(setOf(desktop.entry(), laptop.entry()), directory(store, desktop).toSet())
                            laptop.entry()
                        }
                    // And keeps them from then on.
                    Client(transport, vault, path).use { laptop ->
                        laptop.sync.reconnect()
                        assertTrue(first == laptop.entry())
                        assertEquals(setOf(desktop.entry(), first), directory(store, laptop).toSet())

                        // Signing in again replaces them, here and in the directory (ADR-034).
                        val ticket = desktop.sync.createPairing()
                        assertFalse(laptop.sync.pair(connection, ticket, "Laptop", true, false))
                        desktop.sync.confirmPairing(desktop.sync.devices().second.single().id)
                        assertTrue(laptop.sync.pair(connection, ticket, "Laptop", true, false))
                        val second = laptop.entry()
                        assertEquals(first.deviceId, second.deviceId)
                        assertFalse(first.signingKey == second.signingKey || first.agreementKey == second.agreementKey)
                        assertEquals(setOf(desktop.entry(), second), directory(store, desktop).toSet())

                        // Disconnecting removes the private halves with the credential.
                        laptop.sync.disconnect()
                        assertTrue(vault.values.isEmpty())
                    }
                }
            }
        }
    }

    @Test
    fun aConnectionDoesNotDependOnTheKeys() = runBlocking<Unit> {
        server { store, connection ->
            DesktopSyncTransport().use { transport ->
                val identities = IdentityService(store)
                // A server from before the directory.
                val vault = Vault()
                val path = Files.createTempDirectory("ultima-keys-").resolve("ultima.db")
                Client(OldServer(transport), vault, path).use { client ->
                    assertTrue(client.sync.pair(connection, identities.bootstrap("First").code, "Desktop", true, false))
                    assertTrue(client.sync.status().connected)
                    assertFalse(client.sync.deviceKeysPublished)
                    assertTrue(directory(store, client).isEmpty())
                }
                // The keys were made all the same, and reach an updated server on the next connection.
                Client(transport, vault, path).use { updated ->
                    updated.sync.reconnect()
                    assertTrue(updated.sync.deviceKeysPublished)
                    assertEquals(listOf(updated.entry()), directory(store, updated))
                }
                // A key store that takes the credential and refuses the keys.
                Client(transport, Vault().apply { refuseKeys = true }).use { client ->
                    assertTrue(client.sync.pair(connection, identities.bootstrap("Second").code, "Desktop", true, false))
                    assertTrue(client.sync.status().connected)
                    assertTrue(client.vault.keyEntries().isEmpty())
                    assertTrue(client.sync.deviceKeysPublished)
                    assertEquals(1, directory(store, client).size)
                }
                // A session-only sign-in stores neither the credential nor the keys.
                Client(transport).use { client ->
                    assertTrue(client.sync.pair(connection, identities.bootstrap("Third").code, "Desktop", true, true))
                    assertTrue(client.sync.status().connected)
                    assertTrue(client.vault.values.isEmpty())
                    assertTrue(client.sync.deviceKeysPublished)
                }
            }
        }
    }
}
