package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.CredentialStore
import app.ultima.domain.DeviceCrypto
import app.ultima.domain.Hex
import app.ultima.domain.StoredCredential
import app.ultima.protocol.DevicePublicKeys
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The device's own signing and agreement keys (ADR-042). The private halves are kept in the same
 * system key store as the device credential, each as its own entry beside it, and nowhere else:
 * when the store cannot take them they live in memory until the application closes, like a
 * session-only credential, and are never written to a file or to SQLite.
 *
 * Only the public halves and signatures leave this class.
 */
internal class DeviceKeys(
    private val credentials: CredentialStore,
    private val crypto: DeviceCrypto,
    /** What this device knows, apart from the key store, about whether it has keys. */
    private val marker: KeyMarker,
) {
    private class Keys(val signing: ByteArray, val agreement: ByteArray)

    /** The keys in use, with the store entry they belong to. */
    @kotlin.concurrent.Volatile
    private var held: Pair<String, Keys>? = null

    /** Keys made ahead of a sign-in that is still being asked for; see [prepare]. */
    private var prepared: Keys? = null

    private var remadeAfterLoss = false

    /** Once true after [current] had to make new keys because the store never kept the last ones. */
    fun takeRemadeAfterLoss(): Boolean = remadeAfterLoss.also { remadeAfterLoss = false }

    /**
     * The keys of the device whose credential is stored under [storeKey]: the ones held or
     * stored. Used when a device that is already linked connects.
     *
     * New keys are made only when the store answers that it has neither key and still has the
     * credential beside them, and this device has no record of keys kept there: a device linked
     * before keys existed, or one whose store refused to keep them last time ([takeRemadeAfterLoss]
     * then says so). A store that cannot be read, half a pair, a damaged entry, or keys that are
     * on record as stored and not found throw [DeviceKeysUnreadable] and change nothing: new keys
     * would make this device "changed" on every other device for what may be a locked keyring.
     */
    suspend fun current(storeKey: String): DevicePublicKeys {
        held?.takeIf { it.first == storeKey }?.let { return public(it.second) }
        val signing = credentials.lookup(signingEntry(storeKey))
        val agreement = credentials.lookup(agreementEntry(storeKey))
        if (signing is StoredCredential.Found && agreement is StoredCredential.Found) {
            val pair =
                Keys(
                    Hex.decode(signing.value, DeviceCrypto.KEY_BYTES) ?: throw DeviceKeysUnreadable(),
                    Hex.decode(agreement.value, DeviceCrypto.KEY_BYTES) ?: throw DeviceKeysUnreadable(),
                )
            held = storeKey to pair
            if (marker.get(storeKey) != KeyMarker.STORED) marker.set(storeKey, KeyMarker.STORED)
            return public(pair)
        }
        if (signing != StoredCredential.Absent || agreement != StoredCredential.Absent) throw DeviceKeysUnreadable()
        // "Absent" is believed only from a store that answers for an entry known to exist, before
        // and after: a keyring that locks in between answers "not found" for everything.
        if (credentials.lookup(storeKey) !is StoredCredential.Found) throw DeviceKeysUnreadable()
        val known = marker.get(storeKey)
        // The store kept keys for this device once. That it now has none is not believed.
        if (known == KeyMarker.STORED) throw DeviceKeysUnreadable()
        val made = renew(storeKey, persist = true)
        remadeAfterLoss = known == KeyMarker.SESSION
        return made
    }

    /** The keys in use for [storeKey], without reading the store or making any. */
    fun held(storeKey: String): DevicePublicKeys? = held?.takeIf { it.first == storeKey }?.let { public(it.second) }

    /**
     * The keys the next sign-in will get, made now and kept in memory only. A device that asks to
     * join by comparing a number must name its keys before the server admits it, so that the
     * number speaks for them; [renew] then takes exactly these.
     */
    fun prepare(): DevicePublicKeys {
        val pair = prepared ?: Keys(crypto.newPrivateKey(), crypto.newPrivateKey()).also { prepared = it }
        return public(pair)
    }

    /**
     * New keys in place of any earlier ones: the [prepare]d ones when there are any. Used whenever
     * the server admitted the device, because a device that signs in again is a new sign-in the
     * other devices must confirm again (ADR-034). With [persist] false, or when the store refuses,
     * the keys last for this session only.
     */
    suspend fun renew(storeKey: String, persist: Boolean): DevicePublicKeys {
        val pair = prepared ?: Keys(crypto.newPrivateKey(), crypto.newPrivateKey())
        prepared = null
        val saved =
            persist &&
                credentials.write(signingEntry(storeKey), Hex.encode(pair.signing)) &&
                credentials.write(agreementEntry(storeKey), Hex.encode(pair.agreement))
        // Half a pair, or the pair of an earlier sign-in, must not be found at the next start.
        if (!saved) forget(storeKey)
        // On record apart from the key store, so that a store that later answers "nothing here"
        // is not taken at its word, and keys that were never kept are not replaced in silence.
        marker.set(storeKey, if (saved) KeyMarker.STORED else if (persist) KeyMarker.SESSION else KeyMarker.NONE)
        held = storeKey to pair
        return public(pair)
    }

    /** An Ed25519 signature by the key in use for [storeKey]; null when none is held. */
    fun sign(storeKey: String, message: ByteArray): ByteArray? =
        held?.takeIf { it.first == storeKey }?.let { crypto.sign(it.second.signing, message) }

    /** Removes the stored and the held keys; false when the store could not remove them. */
    suspend fun forget(storeKey: String): Boolean {
        if (held?.first == storeKey) held = null
        marker.set(storeKey, KeyMarker.NONE)
        val signing = credentials.remove(signingEntry(storeKey))
        val agreement = credentials.remove(agreementEntry(storeKey))
        return signing && agreement
    }

    private fun public(pair: Keys) =
        DevicePublicKeys(Hex.encode(crypto.signingPublicKey(pair.signing)), Hex.encode(crypto.agreementPublicKey(pair.agreement)))

    private companion object {
        // The stores accept 64 hexadecimal digits per entry, which is exactly one private key.
        fun signingEntry(storeKey: String) = "$storeKey|signing-key"

        fun agreementEntry(storeKey: String) = "$storeKey|agreement-key"
    }
}

/** The key store could not say what this device's keys are; nothing was changed. */
internal class DeviceKeysUnreadable : Exception("The device's own keys could not be read from the key store.")

/**
 * What a device remembers, outside the key store, about its own keys: whether the store kept
 * them. It holds no key. The key store alone cannot be asked "did you ever have keys for me".
 */
internal interface KeyMarker {
    suspend fun get(storeKey: String): String?

    suspend fun set(storeKey: String, state: String)

    companion object {
        /** The key store took both keys. */
        const val STORED = "stored"

        /** The key store refused them; they lasted for that run of the application only. */
        const val SESSION = "session"
        const val NONE = ""
    }
}

/** In the workspace database, among the device's own settings; never synchronized. */
internal class SqlKeyMarker(database: UltimaDatabase, private val dispatcher: CoroutineDispatcher) : KeyMarker {
    private val queries = database.deviceSettingsQueries

    override suspend fun get(storeKey: String): String? =
        withContext(dispatcher) { queries.all().executeAsList().firstOrNull { it.name == name(storeKey) }?.value_ }

    override suspend fun set(storeKey: String, state: String) {
        withContext(dispatcher) { queries.put(name(storeKey), state) }
    }

    private fun name(storeKey: String) = "device-keys|$storeKey"
}
