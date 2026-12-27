package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.CredentialStore
import app.ultima.domain.SyncFailure
import app.ultima.domain.TERMINAL_FONT_DEFAULT
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TerminalPreferences
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class TerminalSettingsTest {
    @Test
    fun choicesDefaultToPrivateSurviveReopeningAndNeverEnterTheOutbox() = runBlocking {
        val path = Files.createTempDirectory("ultima-terminal-settings-").resolve("ultima.db")
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            assertEquals(TerminalPreferences(shareNew = false, fontSize = TERMINAL_FONT_DEFAULT), settings.load())
            settings.save(TerminalPreferences(shareNew = true, fontSize = 18))
            settings.save(TerminalPreferences(shareNew = true, fontSize = 19, typeNew = true, detached = true))
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
        }
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            assertEquals(TerminalPreferences(shareNew = true, fontSize = 19, typeNew = true, detached = true), settings.load())
            // A stored value outside the limits is brought back inside them.
            UltimaDatabase(driver).deviceSettingsQueries.put("terminal.font_size", "500")
            assertEquals(TERMINAL_FONT_MAX, settings.load().fontSize)
            UltimaDatabase(driver).deviceSettingsQueries.put("terminal.font_size", "big")
            assertEquals(TERMINAL_FONT_DEFAULT, settings.load().fontSize)
        }
    }

    @Test
    fun pinnedProjectsAreLocalToThisWorkspaceAndScopedByComputer() = runBlocking {
        val path = Files.createTempDirectory("ultima-pins-").resolve("ultima.db")
        val id = "10000000-0000-0000-0000-000000000001"
        val remote = "20000000-0000-0000-0000-000000000001"
        val pins = setOf(null to id, remote to id)
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            assertTrue(settings.loadProjectPins().isEmpty())
            settings.saveChatPins(pins)
            assertTrue(settings.loadProjectPins().isEmpty())
            settings.saveProjectPins(pins)
            settings.save(TerminalPreferences(fontSize = 17))
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
        }
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            assertEquals(pins, settings.loadProjectPins())
            settings.saveProjectPins(pins - (null to id))
            assertEquals(remote to id, settings.loadProjectPins().single())
            settings.saveProjectPins(emptySet())
            assertEquals(pins, settings.loadChatPins())
            settings.saveChatPins(emptySet())
            assertTrue(settings.loadChatPins().isEmpty())
            assertTrue(settings.loadProjectPins().isEmpty())
        }
    }

    private val guarded = TerminalPreferences(shareNew = true, typeNew = true, startNew = true, startPassword = true)

    private class Vault : CredentialStore {
        val records = mutableMapOf<String, String>()
        var available = true
        var missedReads = 0
        override suspend fun read(key: String): String? {
            if (missedReads > 0) {
                missedReads--
                return null
            }
            return if (available) records[key] else null
        }
        override suspend fun write(key: String, credential: String): Boolean {
            if (!available) return false
            records[key] = credential
            return true
        }
        override suspend fun remove(key: String) = records.remove(key) != null
    }

    @Test
    fun bootGrantIsReadOnlyScopedAndRevokedByPasswordChangeLockoutAndDisconnect() = runBlocking {
        val path = Files.createTempDirectory("ultima-boot-").resolve("ultima.db")
        val workspace = path.parent.toString()
        val io = Dispatchers.Unconfined
        val vault = Vault()
        val endpoint = "https://example.test"
        val key = accountStoreKey(endpoint, "account", "device")
        vault.write(key, "a".repeat(64))
        vault.write(DeviceKeys.signingEntry(key), "b".repeat(64))
        vault.write(DeviceKeys.agreementEntry(key), "c".repeat(64))
        vault.write("unrelated", "d".repeat(64))
        lateinit var sealed: ByteArray
        openDesktopDatabase(path).use { driver ->
            val db = UltimaDatabase(driver)
            db.syncQueries.bindAccount(endpoint, "f".repeat(64), "account", "Test", "device", "PC")
            val settings = SqlTerminalSettings(driver, io)
            val grant = BootTerminalGrant(driver, io, workspace)
            assertFailsWith<IllegalStateException> { grant.enroll(vault) { fail() } }
            RemoteStartAccess(driver, io, vault, workspace).configure(guarded, "first", true)
            settings.save(guarded)
            vault.available = false
            assertFailsWith<IllegalStateException> { grant.enroll(vault) { fail() } }
            vault.available = true
            grant.enroll(vault) { sealed = it.copyOf() }
            assertTrue(db.deviceSettingsQueries.all().executeAsList().none { it.value_ in vault.records.values })
        }
        openDesktopDatabase(path).use { driver ->
            val grant = BootTerminalGrant(driver, io, workspace)
            val db = UltimaDatabase(driver)
            val settings = SqlTerminalSettings(driver, io)
            suspend fun restore() = grant.open(sealed.copyOf())
            suspend fun enroll() = grant.enroll(vault) { sealed = it.copyOf() }
            assertNull(grant.open(sealed + 0.toByte()))
            assertNull(grant.open(sealed.copyOf(12)))
            assertNull(BootTerminalGrant(driver, io, "elsewhere").open(sealed.copyOf()))
            db.recoveryQueries.lockWorkspace(1)
            assertNull(restore())
            db.recoveryQueries.lockWorkspace(0)
            db.syncQueries.setAutoConnect(0)
            assertNull(restore())
            db.syncQueries.setAutoConnect(1)
            val store = assertNotNull(restore())
            assertEquals(vault.read(key), store.read(key))
            assertNull(store.read("unrelated"))
            assertFalse(store.write(key, "x"))
            assertFalse(store.remove(key))
            val old = sealed.copyOf()
            enroll()
            assertNull(grant.open(old))
            val boot = RemoteStartAccess(driver, io, assertNotNull(restore()), workspace)
            boot.configure(settings.load(), null)
            assertTrue(boot.verify("first"))
            repeat(5) { assertFalse(boot.verify("wrong")) }
            assertTrue(boot.locked)
            val gui = RemoteStartAccess(driver, io, vault, workspace)
            gui.configure(guarded, null, true)
            settings.save(guarded)
            assertNull(restore())
            enroll()
            gui.configure(guarded, "replacement", true)
            settings.save(guarded)
            assertNull(restore())
            enroll()
            settings.save(guarded.copy(startPassword = false))
            assertNull(restore())
            settings.save(guarded)
            assertNull(restore())
            enroll()
            settings.save(guarded.copy(startNew = false))
            settings.save(guarded)
            assertNull(restore())
            enroll()
            val visibility = SqlFeatureVisibility(driver, io)
            visibility.setHidden("TERMINALS", true)
            visibility.showAll()
            assertNull(restore())
            enroll()
            DesktopSyncTransport().use { transport ->
                SqlServerSync(driver, io, transport, vault, System::currentTimeMillis).disconnect()
            }
            db.syncQueries.setAutoConnect(1)
            assertNull(restore())
        }
    }

    @Test
    fun temporaryKeyringMissDoesNotDisarmOrBypassPasswordChecks() = runBlocking {
        val path = Files.createTempDirectory("ultima-start-").resolve("ultima.db")
        val store = Vault()
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            val access = RemoteStartAccess(driver, Dispatchers.Unconfined, store, path.toString())
            access.configure(guarded, "local test", reenable = true)
            settings.save(guarded)
            store.missedReads = 1
            assertFalse(access.verify("wrong"))
            assertEquals(1, settings.failedStarts())
            assertTrue(access.enabled)
            assertTrue(settings.load().startNew)
            store.missedReads = 2
            assertTrue(access.verify("local test"))
            assertTrue(settings.load().startNew)
            assertEquals(0, settings.failedStarts())
            store.available = false
            assertFalse(access.verify("local test"))
            assertFalse(access.enabled)
            assertTrue(settings.load().startNew)
            assertEquals(0, settings.failedStarts())

            // A restart while the store is locked must neither forget the user's switch
            // nor let an empty password through. Only a new request can resume access.
            val restored = RemoteStartAccess(driver, Dispatchers.Unconfined, store, path.toString())
            restored.configure(settings.load(), null)
            assertFalse(restored.enabled)
            store.available = true
            assertFalse(restored.verify(""))
            assertEquals(1, settings.failedStarts())
            assertTrue(restored.verify("local test"))
            assertTrue(restored.enabled)
            store.available = false
            assertFalse(restored.verify("local test"))
            restored.configure(guarded.copy(startNew = false), null)
            store.available = true
            assertFalse(restored.verify("local test"))
        }
    }

    @Test
    fun remoteStartRequiresSharingTypingAndVisibleTerminals() = runBlocking {
        val path = Files.createTempDirectory("ultima-start-").resolve("ultima.db")
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            val access = RemoteStartAccess(driver, Dispatchers.Unconfined, Vault(), path.toString())
            assertFalse(access.verify(""))
            val open = guarded.copy(startPassword = false)
            for (off in listOf(open.copy(shareNew = false), open.copy(typeNew = false), open.copy(startNew = false))) {
                settings.save(off)
                access.configure(off, null)
                assertFalse(access.enabled)
                assertFalse(settings.load().startNew)
            }
            settings.save(open)
            access.configure(settings.load(), null)
            assertTrue(access.verify(""))
            SqlFeatureVisibility(driver, Dispatchers.Unconfined).setHidden("TERMINALS", true)
            access.configure(settings.load(), null)
            assertFalse(access.enabled)
            SqlFeatureVisibility(driver, Dispatchers.Unconfined).showAll()
            assertFalse(settings.load().startNew)
            settings.save(open)
            val unavailable = Vault().also { it.available = false }
            val change = RemoteStartAccess(driver, Dispatchers.Unconfined, unavailable, path.toString())
            change.configure(settings.load(), null)
            assertTrue(change.enabled)
            assertFailsWith<SyncFailure> { change.configure(guarded, "a new password") }
            assertFalse(change.enabled)
            assertFalse(settings.load().startNew)
            Unit
        }
    }

    @Test
    fun verifierStaysInTheWorkspaceKeyStoreAndFiveFailuresLockAcrossRestarts() = runBlocking {
        val path = Files.createTempDirectory("ultima-start-").resolve("ultima.db")
        val store = Vault()
        val password = "local workspace test"
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            val access = RemoteStartAccess(driver, Dispatchers.Unconfined, store, path.toString())
            access.configure(guarded, password, reenable = true)
            settings.save(guarded)
            val record = store.records.values.single()
            assertTrue(Regex("[0-9a-f]{64}").matches(record))
            assertTrue(UltimaDatabase(driver).deviceSettingsQueries.all().executeAsList().none {
                it.value_ == record || it.value_ == password
            })
            assertTrue(access.verify(password))
            val other = RemoteStartAccess(driver, Dispatchers.Unconfined, store, "another workspace")
            assertFailsWith<SyncFailure> { other.configure(guarded, null, reenable = true) }
            assertFalse(other.enabled)
            repeat(4) { assertFalse(access.verify("wrong")) }
            assertTrue(access.enabled)
        }
        openDesktopDatabase(path).use { driver ->
            val settings = SqlTerminalSettings(driver, Dispatchers.Unconfined)
            val access = RemoteStartAccess(driver, Dispatchers.Unconfined, store, path.toString())
            access.configure(settings.load(), null)
            assertTrue(access.enabled)
            assertFalse(access.verify("wrong"))
            assertTrue(access.locked)
            assertFalse(access.enabled)
            assertFalse(settings.load().startNew)
            // A stale save from the presenter must not undo the lockout.
            settings.save(guarded)
            assertFalse(settings.load().startNew)
            val reopened = RemoteStartAccess(driver, Dispatchers.Unconfined, store, path.toString())
            reopened.configure(guarded, null)
            assertTrue(reopened.locked)
            assertFalse(reopened.verify(password))
            reopened.configure(guarded, null, reenable = true)
            assertFalse(reopened.locked)
            assertTrue(reopened.verify(password))
            settings.save(guarded)
            store.available = false
            assertFalse(reopened.verify(password))
            assertTrue(settings.load().startNew)
            assertFalse(reopened.enabled)
            assertFailsWith<SyncFailure> { reopened.configure(guarded, password, reenable = true) }
            assertFalse(settings.load().startNew)
            store.available = true
            assertFalse(reopened.verify(password))
            assertFalse(reopened.enabled)
            assertEquals(0L, UltimaDatabase(driver).outboxQueries.changedRows().executeAsOne())
        }
    }
}
