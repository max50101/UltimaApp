package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.DeviceKeyEntry
import app.ultima.protocol.DeviceKeySignature
import app.ultima.protocol.DevicePublicKeys
import app.ultima.protocol.SignDeviceKeys
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Which keys a device accepts (ADR-042), against a directory that behaves like the server's and
 * can be made to lie like a server that was broken into. No key or secret is printed.
 */
class DeviceTrustTest {
    private val crypto = JdkDeviceCrypto()
    private val accountId = UUID.randomUUID().toString()
    private var clock = 1_000_000L

    private class Vault : CredentialStore {
        val values = mutableMapOf<String, String>()

        override suspend fun read(key: String) = values[key]

        override suspend fun write(key: String, credential: String): Boolean {
            values[key] = credential
            return true
        }

        override suspend fun remove(key: String): Boolean {
            values.remove(key)
            return true
        }
    }

    private class Marker : KeyMarker {
        val states = mutableMapOf<String, String>()

        override suspend fun get(storeKey: String) = states[storeKey]

        override suspend fun set(storeKey: String, state: String) {
            states[storeKey] = state
        }
    }

    /** The directory with the server's rules; the token of a call is the calling device's ID. */
    private class Directory(private val unused: DesktopSyncTransport = DesktopSyncTransport()) : SyncTransport by unused, AutoCloseable {
        val keys = linkedMapOf<String, DevicePublicKeys>()
        val signatures = mutableMapOf<String, MutableMap<String, DeviceKeySignature>>()

        /** What a broken server hands out instead of the truth. */
        var lie: (List<DeviceKeyEntry>) -> List<DeviceKeyEntry> = { it }

        /** The server cannot be reached. */
        var down = false

        /** Devices the server reports as removed from the account. */
        val removed = mutableSetOf<String>()

        /** A broken server takes any signature for anything; what devices tried to sign is kept. */
        var takeAll = false
        val taken = mutableListOf<Triple<String, String, SignDeviceKeys>>()

        override suspend fun devices(connection: ServerConnection, token: String): List<app.ultima.protocol.DeviceInfo> {
            if (down) throw TransportFailure(503, "unavailable")
            return (keys.keys + removed).map { app.ultima.protocol.DeviceInfo(it, "Device", it in removed) }
        }

        fun honest() =
            keys.map { (id, own) ->
                DeviceKeyEntry(id, own.signingKey, own.agreementKey, own.proof, signatures[id].orEmpty().values.toList())
            }

        override suspend fun publishDeviceKeys(connection: ServerConnection, token: String, deviceId: String, keys: DevicePublicKeys) {
            check(token == deviceId)
            val known = this.keys[deviceId]
            if (known != null && (known.signingKey != keys.signingKey || known.agreementKey != keys.agreementKey)) {
                signatures.remove(deviceId)
                signatures.values.forEach { it.remove(deviceId) }
            }
            this.keys[deviceId] = keys
        }

        override suspend fun deviceKeys(connection: ServerConnection, token: String): List<DeviceKeyEntry> {
            if (down) throw TransportFailure(503, "unavailable")
            return lie(honest())
        }

        override suspend fun signDeviceKeys(connection: ServerConnection, token: String, deviceId: String, request: SignDeviceKeys) {
            taken += Triple(token, deviceId, request)
            if (takeAll) return
            val known = keys[deviceId] ?: throw TransportFailure(409, "device_keys_changed")
            if (known.signingKey != request.signingKey || known.agreementKey != request.agreementKey)
                throw TransportFailure(409, "device_keys_changed")
            signatures.getOrPut(deviceId) { mutableMapOf() }[token] = DeviceKeySignature(token, request.signature, request.proof)
        }

        fun signers(deviceId: String): Set<String> = signatures[deviceId].orEmpty().keys.toSet()

        override fun close() = unused.close()
    }

    private inner class Device(val directory: Directory, account: String = accountId) : AutoCloseable {
        val id = UUID.randomUUID().toString()
        private val driver = openDesktopDatabase(Files.createTempDirectory("ultima-trust-").resolve("ultima.db"))
        // The key store of a linked device holds its credential beside the keys.
        val keys = DeviceKeys(Vault().apply { values[id] = "c".repeat(64) }, crypto, Marker())
        val trust = DeviceTrust(UltimaDatabase(driver), Dispatchers.IO, directory, crypto, keys, { clock }, { clock })
        val account = LinkedAccount(ServerConnection("https://server.example"), account, "Personal", id, "Device")

        suspend fun set(): DeviceKeySet {
            val public = keys.current(id)
            return assertNotNull(DeviceKeySet.parse(id, public.signingKey, public.agreementKey))
        }

        /** Uploads the keys, new ones when the device signed in again, with whatever it has to prove. */
        suspend fun publish(again: Boolean = false) {
            val public = if (again) keys.renew(id, persist = true) else keys.current(id)
            directory.publishDeviceKeys(account.connection, id, id, public.copy(proof = trust.proof(account.accountId, set())))
        }

        suspend fun refresh() = trust.refresh(account, id, id)

        /** As the application does it: a failed reading is not an error to the user, and leaves nothing known. */
        suspend fun look() = runCatching { refresh() }.isSuccess

        suspend fun sees(other: Device): KeyTrust {
            refresh()
            return trust.trustOf(other.id)
        }

        fun statement(subject: DeviceKeySet, account: String = this.account.accountId) =
            Hex.encode(assertNotNull(keys.sign(id, KeyConfirmation.statement(account, subject, id))))

        override fun close() = driver.close()
    }

    private fun scene(block: suspend (Directory) -> Unit) = runBlocking {
        Directory().use { block(it) }
    }

    /** [maker] shows a link, [pasting] is connected with it; both do their part until nothing moves. */
    private suspend fun link(maker: Device, pasting: Device, secret: String? = maker.trust.newLinkSecret()) {
        pasting.trust.pasted(secret)
        pasting.publish(again = true)
        repeat(2) {
            maker.refresh()
            pasting.refresh()
        }
    }

    @Test
    fun aTrustedDeviceCanReportARemovalEvenWhenTheServerStillListsTheDevice() = scene { directory ->
        val owner = Device(directory)
        val viewer = Device(directory)
        val laptop = Device(directory)
        owner.publish()
        link(owner, viewer)
        link(owner, laptop)
        assertEquals(KeyTrust.VOUCHED, viewer.sees(laptop))
        val removal = assertNotNull(owner.trust.removal(owner.account, laptop.id, owner.id))
        fun deliver(proof: app.ultima.protocol.DeviceRemoval) {
            directory.lie = { entries ->
                entries.map { if (it.deviceId == owner.id) it.copy(removals = listOf(proof)) else it }
            }
        }
        deliver(removal.copy(signature = "00".repeat(64)))
        assertEquals(KeyTrust.VOUCHED, viewer.sees(laptop))
        val otherAccount = owner.account.copy(accountId = UUID.randomUUID().toString())
        assertNull(owner.trust.removal(otherAccount, laptop.id, owner.id))
        directory.lie = { entries ->
            entries.map { if (it.deviceId == laptop.id) it.copy(signingKey = "ab".repeat(32)) else it }
        }
        owner.refresh()
        assertEquals(removal, owner.trust.removal(owner.account, laptop.id, owner.id))
        val wrongAccount = KeyConfirmation.removal(otherAccount.accountId, laptop.id, laptop.set().signingKey, owner.id)
        deliver(removal.copy(signature = Hex.encode(assertNotNull(owner.keys.sign(owner.id, wrongAccount)))))
        assertEquals(KeyTrust.VOUCHED, viewer.sees(laptop))
        val before = assertNotNull(viewer.trust.streamIdentity(viewer.account, viewer.id) { true })
        viewer.refresh()
        assertTrue(before.active())
        deliver(removal)
        assertEquals(KeyTrust.REMOVED, viewer.sees(laptop))
        assertFalse(before.active())
        assertNull(before.sign(byteArrayOf()))
        directory.lie = { it }
        assertEquals(KeyTrust.REMOVED, viewer.sees(laptop))
        val stream = assertNotNull(viewer.trust.streamIdentity(viewer.account, viewer.id) { true })
        assertNull(stream.peers[laptop.id])
        assertTrue(assertNotNull(stream.peers[owner.id]).sameKeys(owner.set()))
        val message = "stream".encodeToByteArray()
        assertTrue(crypto.verify(viewer.set().signingKey, message, assertNotNull(stream.sign(message))))
        directory.down = true
        assertFalse(viewer.look())
        assertNull(viewer.trust.streamIdentity(viewer.account, viewer.id) { true })
        assertFalse(stream.active())
    }

    @Test
    fun theSecretPartOfALinkConfirmsBothDevicesAndTheirSignaturesCarryTheRest() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val phone = Device(directory)
        desktop.publish()
        assertEquals(KeyTrust.THIS_DEVICE, desktop.sees(desktop))

        link(desktop, laptop)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        assertEquals(KeyTrust.CONFIRMED, laptop.sees(desktop))
        assertEquals(KeyTrust.THIS_DEVICE, laptop.sees(laptop))
        // Each signed the other, and nothing waits any more.
        assertEquals(setOf(desktop.id), directory.signers(laptop.id))
        assertEquals(setOf(laptop.id), directory.signers(desktop.id))
        assertFalse(desktop.trust.waiting() || laptop.trust.waiting())

        // The phone is connected by the laptop; the desktop never met it and follows the laptop.
        link(laptop, phone)
        assertEquals(KeyTrust.CONFIRMED, laptop.sees(phone))
        assertEquals(KeyTrust.CONFIRMED, phone.sees(laptop))
        assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
        assertEquals(KeyTrust.VOUCHED, phone.sees(desktop))
        // Each device signs what it accepts, also on another device's word.
        assertEquals(setOf(laptop.id, desktop.id), directory.signers(phone.id))
        assertEquals(setOf(laptop.id, phone.id), directory.signers(desktop.id))
        listOf(desktop, laptop, phone).forEach { it.close() }
    }

    @Test
    fun withoutTheSecretPartOrWithAnotherOneNothingIsConfirmed() = scene { directory ->
        val desktop = Device(directory)
        val old = Device(directory)
        val wrong = Device(directory)
        val late = Device(directory)
        desktop.publish()
        // A link of the old form: the device joins and proves nothing.
        link(desktop, old, secret = null)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(old))
        assertEquals(KeyTrust.UNCONFIRMED, old.sees(desktop))
        // A secret the desktop never made.
        desktop.trust.newLinkSecret()
        link(desktop, wrong, secret = Hex.encode(crypto.newPrivateKey()))
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(wrong))
        assertEquals(KeyTrust.UNCONFIRMED, wrong.sees(desktop))
        assertTrue(directory.signatures.isEmpty())
        // A secret that has run out.
        val secret = desktop.trust.newLinkSecret()
        clock += DeviceTrust.LIFETIME_MILLIS
        link(desktop, late, secret)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(late))
        listOf(desktop, old, wrong, late).forEach { it.close() }
    }

    @Test
    fun aSecretPartAdmitsOneDeviceOnce() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val second = Device(directory)
        desktop.publish()
        val secret = desktop.trust.newLinkSecret()
        link(desktop, laptop, secret)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        // Whoever gets hold of the link later proves nothing with it.
        link(desktop, second, secret)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(second))
        listOf(desktop, laptop, second).forEach { it.close() }
    }

    @Test
    fun aServerThatSwapsAKeyConfirmsNothingByLink() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        desktop.publish()
        val intruder = crypto.newPrivateKey()
        fun swapped(entry: DeviceKeyEntry) =
            entry.copy(signingKey = Hex.encode(crypto.signingPublicKey(intruder)), agreementKey = Hex.encode(crypto.agreementPublicKey(intruder)))

        // The laptop's keys are swapped on the way to the desktop; its tag is passed on as it is.
        directory.lie = { list -> list.map { if (it.deviceId == laptop.id) swapped(it) else it } }
        link(desktop, laptop)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(laptop))
        assertTrue(directory.signatures.isEmpty())
        // The desktop's keys are swapped on the way to the laptop.
        directory.lie = { list -> list.map { if (it.deviceId == desktop.id) swapped(it) else it } }
        assertEquals(KeyTrust.UNCONFIRMED, laptop.sees(desktop))
        // With the truth served again, the same link still does its work.
        directory.lie = { it }
        repeat(2) {
            desktop.refresh()
            laptop.refresh()
        }
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        assertEquals(KeyTrust.CONFIRMED, laptop.sees(desktop))

        // Later the server swaps a key that was confirmed: it is refused, and the confirmation
        // comes back with the true key, so the server cannot wear it out.
        directory.lie = { list -> list.map { if (it.deviceId == laptop.id) swapped(it) else it } }
        assertEquals(KeyTrust.CHANGED, desktop.sees(laptop))
        directory.lie = { list -> list.filterNot { it.deviceId == laptop.id } }
        assertEquals(KeyTrust.CHANGED, desktop.sees(laptop))
        directory.lie = { it }
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        listOf(desktop, laptop).forEach { it.close() }
    }

    @Test
    fun aRenewedKeyIsUnconfirmedEverywhereAndAnOldSignatureDoesNotCoverIt() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val phone = Device(directory)
        desktop.publish()
        link(desktop, laptop)
        link(laptop, phone)
        assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
        val before = directory.honest().single { it.deviceId == phone.id }
        assertEquals(setOf(laptop.id, desktop.id), before.signatures.map { it.signerId }.toSet())

        // The phone signs in again and has new keys.
        phone.publish(again = true)
        assertEquals(KeyTrust.CHANGED, laptop.sees(phone))
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        assertTrue(directory.signatures[phone.id].isNullOrEmpty())

        // The server puts the old signatures, the laptop's and the desktop's own, beside the new keys.
        directory.lie = { list -> list.map { if (it.deviceId == phone.id) it.copy(signatures = before.signatures) else it } }
        assertEquals(KeyTrust.CHANGED, laptop.sees(phone))
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        directory.lie = { it }

        // What the phone signed with its old key no longer counts either: the laptop's keys are
        // still accepted by the desktop only because the desktop confirmed them itself.
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        // Confirmed again by the laptop, the laptop accepts it. The desktop, which had accepted
        // the earlier keys on the laptop's word, cannot tell newer keys from older ones by the
        // signatures alone, so for it the phone stays changed until it confirms the phone itself.
        link(laptop, phone)
        assertEquals(KeyTrust.CONFIRMED, laptop.sees(phone))
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        number(phone, desktop)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(phone))
        listOf(desktop, laptop, phone).forEach { it.close() }
    }

    @Test
    fun aSignatureCountsOnlyFromAnAcceptedDeviceForThisAccountThisDeviceAndTheseKeys() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val phone = Device(directory)
        val stranger = Device(directory)
        val elsewhere = Device(directory, UUID.randomUUID().toString())
        desktop.publish()
        link(desktop, laptop)
        phone.publish()
        stranger.publish()
        elsewhere.publish()
        val phoneKeys = phone.set()
        val strangerKeys = stranger.set()
        val strangerSignsPhone = stranger.statement(phoneKeys)
        val phoneSignsStranger = phone.statement(strangerKeys)
        fun forged(vararg signatures: DeviceKeySignature): (List<DeviceKeyEntry>) -> List<DeviceKeyEntry> = { list ->
            list.map { if (it.deviceId == phone.id) it.copy(signatures = signatures.toList()) else it }
        }
        suspend fun refused(vararg signatures: DeviceKeySignature) {
            directory.lie = forged(*signatures)
            assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(phone))
        }

        // By a device nobody confirmed, under its own name and under the laptop's.
        refused(DeviceKeySignature(stranger.id, stranger.statement(phoneKeys)))
        refused(DeviceKeySignature(laptop.id, stranger.statement(phoneKeys)))
        // The laptop's signature made for another account.
        refused(DeviceKeySignature(laptop.id, laptop.statement(phoneKeys, elsewhere.account.accountId)))
        // For another device with the same keys, and for this device with one key exchanged.
        refused(DeviceKeySignature(laptop.id, laptop.statement(DeviceKeySet(stranger.id, phoneKeys.signingKey, phoneKeys.agreementKey))))
        refused(DeviceKeySignature(laptop.id, laptop.statement(DeviceKeySet(phone.id, phoneKeys.signingKey, strangerKeys.agreementKey))))
        refused(DeviceKeySignature(laptop.id, laptop.statement(DeviceKeySet(phone.id, strangerKeys.signingKey, phoneKeys.agreementKey))))
        // The laptop's signature of another device, moved here; and one presented as the desktop's own.
        refused(DeviceKeySignature(laptop.id, laptop.statement(desktop.set())))
        refused(DeviceKeySignature(desktop.id, laptop.statement(phoneKeys)))
        // Malformed, and a chain that starts at nobody.
        refused(DeviceKeySignature(laptop.id, "zz"), DeviceKeySignature("not-an-id", laptop.statement(phoneKeys)))
        directory.lie = { list ->
            list.map {
                when (it.deviceId) {
                    phone.id -> it.copy(signatures = listOf(DeviceKeySignature(stranger.id, strangerSignsPhone)))
                    stranger.id -> it.copy(signatures = listOf(DeviceKeySignature(phone.id, phoneSignsStranger)))
                    else -> it
                }
            }
        }
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(phone))
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(stranger))
        // The laptop's true signature is accepted; this is what the forgeries were measured against.
        directory.lie = forged(DeviceKeySignature(laptop.id, laptop.statement(phoneKeys)))
        assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
        // The same device listed twice with different keys: the second is not looked at.
        directory.lie = { list -> list + list.filter { it.deviceId == laptop.id }.map { it.copy(signingKey = Hex.encode(strangerKeys.signingKey)) } }
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        listOf(desktop, laptop, phone, stranger, elsewhere).forEach { it.close() }
    }

    /** One number exchange between [asking] and [allowing], as the join exchange drives it. */
    private suspend fun number(asking: Device, allowing: Device, allow: Boolean = true, same: Boolean? = true, again: Boolean = false) {
        if (again) asking.keys.renew(asking.id, persist = true)
        val (askingValue, askingOpening) = asking.trust.commit(asking.set())
        val (allowingValue, allowingOpening) = allowing.trust.commit(allowing.set())
        if (allow) allowing.trust.allowed(asking.id, askingValue, allowingOpening)
        asking.trust.exchanged("048213", allowingValue, askingOpening)
        asking.publish()
        assertEquals(KeyCheck("048213"), asking.trust.check())
        if (same != null) asking.trust.answer(same)
        repeat(2) {
            allowing.refresh()
            asking.refresh()
        }
    }

    @Test
    fun aComparedNumberConfirmsEachDeviceOnlyAfterItsOwnUserAnswered() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        desktop.publish()
        laptop.publish()
        // Allowed on the desktop; the laptop's user has not answered yet.
        number(laptop, desktop, same = null)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        assertEquals(KeyTrust.UNCONFIRMED, laptop.sees(desktop))
        assertNotNull(laptop.trust.check())
        // The answer on the laptop finishes it; the question is asked once.
        laptop.trust.answer(true)
        assertNull(laptop.trust.check())
        assertEquals(KeyTrust.CONFIRMED, laptop.sees(desktop))
        assertEquals(setOf(desktop.id), directory.signers(laptop.id))
        assertEquals(setOf(laptop.id), directory.signers(desktop.id))
        listOf(desktop, laptop).forEach { it.close() }
    }

    @Test
    fun aNumberThatWasNotTheSameOrNotAllowedConfirmsNothing() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val phone = Device(directory)
        listOf(desktop, laptop, phone).forEach { it.publish() }
        // The user saw another number on the laptop and said so.
        number(laptop, desktop, same = false)
        assertEquals(KeyTrust.UNCONFIRMED, laptop.sees(desktop))
        // The server said "allowed" though nobody allowed: the desktop holds nothing for it.
        number(phone, desktop, allow = false)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(phone))
        assertEquals(KeyTrust.UNCONFIRMED, phone.sees(desktop))
        // An answer that comes too late counts for nothing.
        number(laptop, desktop, same = null)
        clock += DeviceTrust.LIFETIME_MILLIS
        laptop.trust.answer(true)
        assertEquals(KeyTrust.UNCONFIRMED, laptop.sees(desktop))
        listOf(desktop, laptop, phone).forEach { it.close() }
    }

    @Test
    fun aServerThatSwapsAKeyConfirmsNothingByNumber() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val intruder = Device(directory)
        listOf(desktop, laptop, intruder).forEach { it.publish() }
        val keys = intruder.set()
        fun swapped(entry: DeviceKeyEntry) = entry.copy(signingKey = Hex.encode(keys.signingKey), agreementKey = Hex.encode(keys.agreementKey))

        // Both users compared and agreed, and the server shows each device other keys for the
        // other one, with the true openings beside them.
        directory.lie = { list -> list.map { if (it.deviceId == laptop.id || it.deviceId == desktop.id) swapped(it) else it } }
        number(laptop, desktop)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(laptop))
        assertEquals(KeyTrust.UNCONFIRMED, laptop.sees(desktop))

        // The opening of one exchange does not serve another device's entry or another exchange.
        directory.lie = { list ->
            val proof = list.single { it.deviceId == laptop.id }.proof
            list.map { if (it.deviceId == intruder.id) it.copy(proof = proof) else it }
        }
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(intruder))
        directory.lie = { it }
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        listOf(desktop, laptop, intruder).forEach { it.close() }
    }

    @Test
    fun whatWasConfirmedIsKeptOnTheDeviceAndMemoryIsNot() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        desktop.publish()
        link(desktop, laptop)
        desktop.trust.newLinkSecret()
        assertTrue(desktop.trust.waiting())
        desktop.trust.reset()
        assertFalse(desktop.trust.waiting())
        assertEquals(KeyTrust.UNKNOWN, desktop.trust.trustOf(laptop.id))
        // Read again from the database after the directory was looked at.
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        // A device without keys of its own accepts nobody.
        val bare = Device(directory)
        bare.refresh()
        assertEquals(KeyTrust.UNCONFIRMED, bare.trust.trustOf(desktop.id))
        listOf(desktop, laptop, bare).forEach { it.close() }
    }

    @Test
    fun keysOtherThanTheOnesConfirmedHereAreChangedWhateverAnyoneSigned() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val phone = Device(directory)
        val late = Device(directory)
        desktop.publish()
        link(desktop, laptop)
        link(desktop, phone)
        link(laptop, late)
        // The laptop signed the phone's first keys on the desktop's word.
        assertEquals(KeyTrust.VOUCHED, laptop.sees(phone))
        val old = directory.honest().single { it.deviceId == phone.id }
        assertTrue(old.signatures.any { it.signerId == laptop.id })

        // The phone signs in again and the desktop confirms its new keys.
        link(desktop, phone)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(phone))

        // The server serves the phone's first keys again, with the signatures they once had.
        directory.lie = { list -> list.map { if (it.deviceId == phone.id) old else it } }
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        assertNull(desktop.trust.device(phone.id).keys)
        // A device that never confirmed the phone itself cannot tell (no counter on keys): the
        // old keys are still validly signed for it. This is the known limit.
        assertEquals(KeyTrust.VOUCHED, late.sees(phone))
        directory.lie = { it }
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(phone))
        listOf(desktop, laptop, phone, late).forEach { it.close() }
    }

    @Test
    fun whenTheDirectoryCannotBeReadNothingIsKnownAndNoEarlierAnswerStands() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        desktop.publish()
        link(desktop, laptop)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        // The level and the keys come from one reading, and the keys are the laptop's own.
        val seen = desktop.trust.device(laptop.id)
        assertEquals(KeyTrust.CONFIRMED, seen.trust)
        assertTrue(assertNotNull(seen.keys).sameKeys(laptop.set()))
        assertTrue(assertNotNull(desktop.trust.device(desktop.id).keys).sameKeys(desktop.set()))

        // The laptop's keys change while the desktop cannot reach the server.
        laptop.publish(again = true)
        directory.down = true
        assertFalse(desktop.look())
        for (id in listOf(laptop.id, desktop.id, "unheard-of")) {
            assertEquals(KeyTrust.UNKNOWN, desktop.trust.device(id).trust)
            assertNull(desktop.trust.device(id).keys)
        }
        directory.down = false
        assertTrue(desktop.look())
        assertEquals(KeyTrust.CHANGED, desktop.trust.trustOf(laptop.id))
        assertNull(desktop.trust.device(laptop.id).keys)
        // A device that is not accepted never comes with keys.
        val stranger = Device(directory)
        stranger.publish()
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(stranger))
        assertNull(desktop.trust.device(stranger.id).keys)
        listOf(desktop, laptop, stranger).forEach { it.close() }
    }

    @Test
    fun whatADeviceSpokeForOutlivesItAndOnlyForTheSameKeys() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val phone = Device(directory)
        desktop.publish()
        link(desktop, laptop)
        link(laptop, phone)
        assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
        assertEquals(KeyTrust.VOUCHED, phone.sees(desktop))

        // The laptop, the only device that confirmed the phone, is removed from the account.
        directory.keys.remove(laptop.id)
        directory.signatures.remove(laptop.id)
        directory.signatures.values.forEach { it.remove(laptop.id) }
        // The desktop and the phone signed each other on the laptop's word, and that holds.
        assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
        assertEquals(KeyTrust.VOUCHED, phone.sees(desktop))
        // A device connected afterwards by the desktop follows the desktop to the phone.
        val later = Device(directory)
        link(desktop, later)
        assertEquals(KeyTrust.VOUCHED, later.sees(phone))

        // It holds for the keys that were signed and no others.
        phone.publish(again = true)
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        assertEquals(KeyTrust.CHANGED, later.sees(phone))
        // And a device signs nothing it does not accept by its own reading.
        assertTrue(directory.signers(phone.id).isEmpty())
        val stranger = Device(directory)
        stranger.publish()
        listOf(desktop, phone, later).forEach { it.refresh() }
        assertTrue(directory.signers(stranger.id).isEmpty())
        listOf(desktop, laptop, phone, later, stranger).forEach { it.close() }
    }

    @Test
    fun aLinkGivenUpOrReplacedConfirmsNothingAndItsSecretLivesAsLongAsTheLink() = scene { directory ->
        val desktop = Device(directory)
        val hidden = Device(directory)
        val replaced = Device(directory)
        val slow = Device(directory)
        val quick = Device(directory)
        desktop.publish()
        // Hidden or declined before use.
        val first = desktop.trust.newLinkSecret()
        desktop.trust.dropLinkSecret()
        assertFalse(desktop.trust.waiting())
        link(desktop, hidden, first)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(hidden))
        // A new link takes the place of the one before.
        val second = desktop.trust.newLinkSecret()
        val third = desktop.trust.newLinkSecret()
        link(desktop, replaced, second)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(replaced))
        // Five minutes, as the link itself.
        clock += DeviceTrust.LINK_LIFETIME_MILLIS
        link(desktop, slow, third)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(slow))
        val fourth = desktop.trust.newLinkSecret()
        clock += DeviceTrust.LINK_LIFETIME_MILLIS - 1
        link(desktop, quick, fourth)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(quick))
        listOf(desktop, hidden, replaced, slow, quick).forEach { it.close() }
    }

    @Test
    fun anAnswerThatComesTooLateIsReportedAsSuch() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        desktop.publish()
        laptop.publish()
        number(laptop, desktop, same = null)
        // In time: taken.
        assertTrue(laptop.trust.answer(true))
        number(laptop, desktop, same = null)
        clock += DeviceTrust.LIFETIME_MILLIS
        // Too late for "the same"; "different" needs nothing to be remembered.
        assertFalse(laptop.trust.answer(true))
        assertTrue(laptop.trust.answer(false))
        listOf(desktop, laptop).forEach { it.close() }
    }

    /**
     * Second review: a removed (stolen) device's key kept speaking for keys, and the desktop then
     * signed what it accepted on that word, so every other device followed.
     */
    @Test
    fun aRemovedDevicesKeyNoLongerSpeaksForAnythingAndNothingIsSignedOnItsWord() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory) // will be stolen and removed
        val phone = Device(directory)
        val tablet = Device(directory)
        desktop.publish()
        link(desktop, laptop)
        link(laptop, phone)
        link(desktop, tablet)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
        assertEquals(KeyTrust.VOUCHED, tablet.sees(phone))
        val stolenEntry = directory.honest().single { it.deviceId == laptop.id }
        val truePhone = directory.honest().single { it.deviceId == phone.id }

        // The user removes the laptop on the desktop. An honest server drops its keys and signatures.
        clock += 1
        desktop.trust.remove(desktop.account, laptop.id)
        assertEquals(KeyTrust.UNKNOWN, desktop.trust.trustOf(phone.id))
        directory.keys.remove(laptop.id)
        directory.signatures.remove(laptop.id)
        directory.signatures.values.forEach { it.remove(laptop.id) }

        // The thief, with the laptop's key store, and the server: keys of their own for the
        // phone, signed with the laptop's key, and a device that never existed.
        val attackerPhone = DeviceKeySet(phone.id, crypto.signingPublicKey(crypto.newPrivateKey()), crypto.agreementPublicKey(crypto.newPrivateKey()))
        val ghostId = UUID.randomUUID().toString()
        val ghost = DeviceKeySet(ghostId, crypto.signingPublicKey(crypto.newPrivateKey()), crypto.agreementPublicKey(crypto.newPrivateKey()))
        val signedPhone = laptop.statement(attackerPhone)
        val signedGhost = laptop.statement(ghost)
        fun entry(set: DeviceKeySet, signature: String) =
            DeviceKeyEntry(set.deviceId, Hex.encode(set.signingKey), Hex.encode(set.agreementKey), null, listOf(DeviceKeySignature(laptop.id, signature)))
        directory.takeAll = true
        directory.taken.clear()
        directory.lie = { list -> list.filter { it.deviceId != phone.id } + stolenEntry + entry(attackerPhone, signedPhone) + entry(ghost, signedGhost) }

        // The laptop's key is refused for good, as a device's key and behind a signature.
        assertEquals(KeyTrust.REMOVED, desktop.sees(laptop))
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        assertNull(desktop.trust.device(phone.id).keys)
        assertEquals(KeyTrust.UNCONFIRMED, desktop.trust.trustOf(ghostId))
        // The desktop signed nothing of it, so nobody can follow the desktop there.
        assertTrue(directory.taken.none { it.first == desktop.id && (it.second == phone.id || it.second == ghostId || it.second == laptop.id) })

        // What rested on the laptop's word alone is no longer accepted either, true keys or not.
        directory.lie = { list -> list.filter { it.deviceId != phone.id } + stolenEntry + truePhone }
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        // What the desktop confirmed itself stands.
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(tablet))

        // The tablet did not remove the laptop itself and only hears of it from the server: that
        // word is enough to take trust away, and it lasts when the server changes its mind.
        directory.lie = { list -> list + stolenEntry + entry(ghost, signedGhost) }
        directory.removed += laptop.id
        assertEquals(KeyTrust.REMOVED, tablet.sees(laptop))
        assertEquals(KeyTrust.UNCONFIRMED, tablet.trust.trustOf(ghostId))
        directory.removed.clear()
        assertEquals(KeyTrust.REMOVED, tablet.sees(laptop))
        assertEquals(KeyTrust.UNCONFIRMED, tablet.trust.trustOf(ghostId))
        assertTrue(directory.taken.none { it.first == tablet.id && (it.second == ghostId || it.second == laptop.id) })

        // The laptop found again and connected anew gets new keys, and is accepted only where it
        // is confirmed directly, never on a signature.
        directory.lie = { it }
        directory.takeAll = false
        clock += 1
        link(desktop, laptop)
        assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
        assertEquals(KeyTrust.REMOVED, tablet.sees(laptop))
        listOf(desktop, laptop, phone, tablet).forEach { it.close() }
    }

    /**
     * Second review: signatures carry no order, so after a device signed in again the server
     * could show its old keys with the old signatures to every device that had only a voucher.
     */
    @Test
    fun oldKeysWithOldSignaturesAreNotAcceptedAgain() = scene { directory ->
        val desktop = Device(directory)
        val laptop = Device(directory)
        val phone = Device(directory)
        desktop.publish()
        link(desktop, laptop)
        link(laptop, phone)
        assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
        val old = directory.honest().single { it.deviceId == phone.id }
        assertTrue(old.signatures.any { it.signerId == desktop.id })
        // The phone signs in again, for instance because its old keys leaked.
        phone.publish(again = true)
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        // The server shows the phone as it was.
        directory.takeAll = true
        directory.lie = { list -> list.map { if (it.deviceId == phone.id) old else it } }
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        assertNull(desktop.trust.device(phone.id).keys)
        // The desktop's own old signature is no evidence for the desktop.
        directory.lie = { list -> list.map { if (it.deviceId == phone.id) old.copy(signatures = old.signatures.filter { s -> s.signerId == desktop.id }) else it } }
        assertEquals(KeyTrust.CHANGED, desktop.sees(phone))
        // And alone it never was: a device that sees only its own signature accepts nothing.
        val stranger = Device(directory)
        stranger.publish()
        val own = desktop.statement(stranger.set())
        directory.lie = { list -> list.map { if (it.deviceId == stranger.id) it.copy(signatures = listOf(DeviceKeySignature(desktop.id, own))) else it } }
        assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(stranger))
        listOf(desktop, laptop, phone, stranger).forEach { it.close() }
    }
}
