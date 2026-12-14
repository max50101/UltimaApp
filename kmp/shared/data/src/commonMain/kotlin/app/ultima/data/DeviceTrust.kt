package app.ultima.data

import app.ultima.protocol.DeviceRemoval
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.DeviceKeyEntry
import app.ultima.protocol.SignDeviceKeys
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Which keys of other devices this device accepts, and why (ADR-042). The server's directory is
 * read here and believed nowhere: keys count only when
 *
 * - they are this device's own, taken from its key store;
 * - this device confirmed them itself, through the secret part of a connection link or through a
 *   number the user compared, and they are still the same keys ([KeyTrust.CONFIRMED]); or
 * - a device accepted by these rules signed them ([KeyTrust.VOUCHED]). This device's own
 *   signature is no evidence for itself: what it accepted on other devices' word it remembers
 *   locally, with whose word that was.
 *
 * What takes acceptance away:
 *
 * - Keys other than the ones this device last accepted, by its own confirmation or on others'
 *   word, are [KeyTrust.CHANGED] until confirmed here, whoever signed them. Old keys with their
 *   old signatures therefore do not come back.
 * - A device this device removed, or that the server reports as removed, is [KeyTrust.REMOVED]
 *   for good: its signing keys are never accepted again, as a device's keys or behind a
 *   signature, and what rested on its word alone is no longer accepted. The server's word can
 *   only take trust away here, never give it.
 * - When the server cannot be read nothing is known ([KeyTrust.UNKNOWN]); no earlier answer is kept.
 *
 * This device signs every key it accepts by the reading it just made, also those it accepts
 * through others, so that a device in between can go without undoing what it spoke for.
 *
 * Everything kept is in the local database and never synchronized. Link secrets, openings and
 * compared values live in memory only, for a short time by a clock that is never set back
 * ([now]), and are used once. Nothing here is logged.
 */
internal class DeviceTrust(
    database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
    private val crypto: DeviceCrypto,
    private val keys: DeviceKeys,
    /** Milliseconds of a clock that only moves forward, for what lives in memory. */
    private val now: () -> Long,
    /** The time of day, only to date what is kept in the database. */
    private val wallNow: () -> Long,
) {
    private val queries = database.deviceTrustQueries

    private class Timed<T>(val value: T, val expiresAt: Long)

    /** A number exchange this device allowed: the other device, its value, and this device's opening. */
    private class Allowed(val deviceId: String, val newDeviceValue: ByteArray, val opening: ByteArray)

    /** What one validated reading of the directory says about a device: the level and, when accepted, the keys. */
    class Seen(val trust: KeyTrust, val keys: DeviceKeySet?)

    /** The secret part of the link this device shows; the device that pastes it proves its keys with it. */
    private var linkSecret: Timed<ByteArray>? = null

    /** The secret part of the link this device was connected with; the link's maker answers with it. */
    private var pasted: Timed<ByteArray>? = null

    private val allowed = mutableListOf<Timed<Allowed>>()

    /** Values of the other device from exchanges whose number the user said was the same here. */
    private val compared = mutableListOf<Timed<ByteArray>>()

    /** The number of a finished exchange, and the other device's value, until the user answers. */
    private var check: Timed<Pair<String, ByteArray>>? = null

    /** The opening of this device's value in its latest exchange; published with its keys. */
    private var opening: ByteArray? = null

    /** What this device still owes a device it confirmed, to go with its signature. */
    private val answers = mutableMapOf<String, String>()

    /** The latest reading of the directory, whole; null when it failed or was never made. */
    private var seen: Map<String, Seen>? = null

    /** A live stream may outlast the sync lock. A lost or changed trust reading retires it. */
    @kotlin.concurrent.Volatile
    private var generation = Any()

    /** Signing keys seen for each device in the latest readings, so a removal can name them. */
    private val lastKeys = mutableMapOf<String, String>()

    /**
     * The level and the keys of [deviceId] from one and the same reading. Keys are given only
     * for a device that is accepted; whoever uses them needs no second look at the server.
     */
    fun device(deviceId: String): Seen {
        val reading = seen ?: return Seen(KeyTrust.UNKNOWN, null)
        return reading[deviceId] ?: Seen(KeyTrust.UNCONFIRMED, null)
    }

    fun streamIdentity(account: LinkedAccount, storeKey: String, active: () -> Boolean): StreamIdentity? {
        val reading = seen ?: return null
        val own = reading[account.deviceId]?.takeIf { it.trust == KeyTrust.THIS_DEVICE }?.keys ?: return null
        val peers = reading.values.mapNotNull { it.keys }.associateBy { it.deviceId } - account.deviceId
        val atStart = generation
        val current = { generation === atStart && active() }
        return StreamIdentity(crypto, own, peers, sign = { message ->
            if (current()) keys.sign(storeKey, message) else null
        }, active = current)
    }

    fun trustOf(deviceId: String): KeyTrust = device(deviceId).trust

    /** Whether this device holds keys of its own in the latest reading; without them it can confirm nobody. */
    fun hasOwnKeys(deviceId: String): Boolean = seen?.get(deviceId)?.trust == KeyTrust.THIS_DEVICE

    /** Whether an exchange with another device is still open, so the directory is worth reading. */
    fun waiting(): Boolean {
        prune()
        return linkSecret != null || pasted != null || allowed.isNotEmpty() || compared.isNotEmpty() || answers.isNotEmpty()
    }

    /** For the link this device is about to show; it replaces the secret of an earlier link. */
    fun newLinkSecret(): String {
        val secret = crypto.newPrivateKey()
        linkSecret = Timed(secret, now() + LINK_LIFETIME_MILLIS)
        return Hex.encode(secret)
    }

    /** The link was hidden or declined before it did its work. */
    fun dropLinkSecret() {
        linkSecret = null
    }

    /** The secret part of the link this device is being connected with; null forgets it. */
    fun pasted(secret: String?) {
        pasted = secret?.let { Hex.decode(it, KeyConfirmation.SECRET_BYTES) }?.let { Timed(it, now() + LINK_LIFETIME_MILLIS) }
        if (pasted != null) opening = null
    }

    /** A value for the number exchange that speaks for [set], and its opening. */
    fun commit(set: DeviceKeySet): Pair<ByteArray, ByteArray> {
        val random = crypto.newPrivateKey()
        return KeyConfirmation.commitment(random, set) to random
    }

    /** The user compared the number on this device and allowed the other one. */
    fun allowed(deviceId: String, newDeviceValue: ByteArray, opening: ByteArray) {
        prune()
        if (allowed.size >= MAX_OPEN) allowed.removeAt(0)
        allowed += Timed(Allowed(deviceId, newDeviceValue, opening), now() + LIFETIME_MILLIS)
    }

    /**
     * The other device allowed this device's exchange. Its user compared the number there; this
     * device has only the server's word for that, so it asks its own user before it believes the
     * value the exchange gave it ([check], [answer]).
     */
    fun exchanged(code: String, approverValue: ByteArray, opening: ByteArray?) {
        if (opening != null) {
            this.opening = opening
            pasted = null
        }
        check = Timed(code to approverValue, now() + LIFETIME_MILLIS)
    }

    fun check(): KeyCheck? {
        prune()
        return check?.let { KeyCheck(it.value.first) }
    }

    /**
     * The user's answer to [check]. False when the answer was "the same" and the question had
     * already run out: nothing is confirmed then, and the user must be told.
     */
    fun answer(same: Boolean): Boolean {
        prune()
        val asked = check
        check = null
        if (!same) return true
        if (asked == null) return false
        if (compared.size >= MAX_OPEN) compared.removeAt(0)
        compared += Timed(asked.value.second, now() + LIFETIME_MILLIS)
        return true
    }

    /** What goes to the directory beside this device's keys, for the device that confirms them. */
    fun proof(accountId: String, own: DeviceKeySet): String? {
        prune()
        pasted?.let { return Hex.encode(KeyConfirmation.newDeviceTag(crypto, it.value, accountId, own)) }
        return opening?.let(Hex::encode)
    }

    /** Forgets everything held in memory; what was confirmed and what was removed stay in the database. */
    fun reset() {
        linkSecret = null
        pasted = null
        allowed.clear()
        compared.clear()
        check = null
        opening = null
        answers.clear()
        lastKeys.clear()
        generation = Any()
        seen = null
    }

    /** Sign only a locally accepted key. A directory substitution must not redirect a removal. */
    suspend fun removal(account: LinkedAccount, deviceId: String, storeKey: String): DeviceRemoval? {
        if (deviceId == account.deviceId) return null
        val signing = db {
            queries.confirmed(account.accountId).executeAsList().find { it.device_id == deviceId }?.signing_key
                ?: queries.accepted(account.accountId).executeAsList().find { it.device_id == deviceId }?.signing_key
        } ?: return null
        val bytes = Hex.decode(signing, DeviceCrypto.KEY_BYTES) ?: return null
        val statement = KeyConfirmation.removal(account.accountId, deviceId, bytes, account.deviceId)
        val signature = keys.sign(storeKey, statement) ?: return null
        return DeviceRemoval(deviceId, signing, Hex.encode(signature))
    }

    /**
     * This device's user removed [deviceId] from the account. From now on it is never accepted on
     * anybody's signature, the signing keys this device knows for it are never accepted at all,
     * and nothing is known about anybody until the directory is read again.
     */
    suspend fun remove(account: LinkedAccount, deviceId: String) {
        generation = Any()
        seen = null
        deny(account.accountId, deviceId, emptyList())
    }

    /**
     * Reads the device list and the directory, takes what other devices proved, works out which
     * keys are accepted and signs them. [storeKey] names this device's own keys. When anything
     * fails, nothing is known afterwards: the reading before is not kept.
     */
    suspend fun refresh(account: LinkedAccount, token: String, storeKey: String) {
        val previous = seen
        seen = null
        try {
            readDirectory(account, token, storeKey)
        } finally {
            // A refresh does not interrupt an active stream unless accepted keys changed.
            val current = seen
            if (previous == null || current == null || previous.any { (id, before) ->
                    val old = before.keys ?: return@any false
                    current[id]?.keys?.sameKeys(old) != true
                }) generation = Any()
        }
    }

    private suspend fun readDirectory(account: LinkedAccount, token: String, storeKey: String) {
        val public = keys.held(storeKey)
        val own = public?.let { DeviceKeySet.parse(account.deviceId, it.signingKey, it.agreementKey) }
        if (public == null || own == null) {
            // Without keys of its own this device accepts nobody; that much is known.
            seen = emptyMap()
            return
        }
        prune()
        // Who was removed is the server's word, and is taken only as a reason not to accept.
        val removedNow = transport.devices(account.connection, token).filter { it.revoked && it.id != account.deviceId }.map { it.id }.toSet()
        val directory = transport.deviceKeys(account.connection, token)
        val others = LinkedHashMap<String, Pair<DeviceKeySet, DeviceKeyEntry>>()
        for (entry in directory) {
            if (entry.deviceId == account.deviceId || entry.deviceId in others) continue
            val set = DeviceKeySet.parse(entry.deviceId, entry.signingKey, entry.agreementKey) ?: continue
            others[entry.deviceId] = set to entry
            lastKeys[entry.deviceId] = entry.signingKey
        }
        for (id in removedNow) deny(account.accountId, id, listOfNotNull(others[id]?.second?.signingKey))
        val mine =
            directory.firstOrNull { it.deviceId == account.deviceId }
                ?.takeIf { it.signingKey == public.signingKey && it.agreementKey == public.agreementKey }
        resolve(account, token, storeKey, own, mine, others, removedNow, checkRemovals = true)
    }

    private suspend fun resolve(
        account: LinkedAccount,
        token: String,
        storeKey: String,
        own: DeviceKeySet,
        mine: DeviceKeyEntry?,
        others: Map<String, Pair<DeviceKeySet, DeviceKeyEntry>>,
        removedNow: Set<String>,
        checkRemovals: Boolean,
    ) {
        val denied = db { queries.denied(account.accountId).executeAsList() }
        val deniedKeys = denied.map { it.signing_key }.filter { it.isNotEmpty() }.toSet()
        val deniedSince = denied.filter { it.signing_key.isEmpty() }.associate { it.device_id to it.denied_at }
        fun refusedKey(entry: DeviceKeyEntry) = entry.signingKey in deniedKeys

        // What another device answers this one is attached to its signature on this device's
        // keys, and counts only while the server shows these keys as they are.
        if (checkRemovals)
            take(account, own, others.filterValues { !refusedKey(it.second) && it.first.deviceId !in removedNow }, mine)

        val confirmed = db { queries.confirmed(account.accountId).executeAsList() }.associateBy { it.device_id }
        val remembered = db { queries.accepted(account.accountId).executeAsList() }.associateBy { it.device_id }
        val accepted = HashMap<String, DeviceKeySet>()
        val result = HashMap<String, Seen>()
        accepted[own.deviceId] = own
        result[own.deviceId] = Seen(KeyTrust.THIS_DEVICE, own)
        for ((id, found) in others) {
            val entry = found.second
            if (refusedKey(entry) || id in removedNow) {
                result[id] = Seen(KeyTrust.REMOVED, null)
                continue
            }
            val row = confirmed[id]
            val since = deniedSince[id]
            if (row != null) {
                if (row.signing_key != entry.signingKey || row.agreement_key != entry.agreementKey) {
                    // What this device confirmed itself outweighs any signature: other keys are
                    // changed keys, also when they are older ones that somebody once signed.
                    result[id] = Seen(KeyTrust.CHANGED, null)
                } else if (since == null || row.confirmed_at > since) {
                    accepted[id] = found.first
                    result[id] = Seen(KeyTrust.CONFIRMED, found.first)
                } else result[id] = Seen(KeyTrust.REMOVED, null)
                continue
            }
            // Once removed, a device comes back only by being confirmed here, never on a signature.
            if (since != null) {
                result[id] = Seen(KeyTrust.REMOVED, null)
                continue
            }
            val earlier = remembered[id]
            if (earlier != null && (earlier.vouchers == CHANGED_MARK || earlier.signing_key != entry.signingKey || earlier.agreement_key != entry.agreementKey)) {
                // Signatures carry no order, so once other keys were seen for a device accepted
                // on others' word, nothing served afterwards counts, the earlier keys included,
                // until this device confirms it itself.
                if (earlier.vouchers != CHANGED_MARK)
                    db { queries.accept(account.accountId, id, earlier.signing_key, earlier.agreement_key, CHANGED_MARK, wallNow()) }
                result[id] = Seen(KeyTrust.CHANGED, null)
            }
        }
        // A signature counts when its signer is another device that is accepted, with the keys
        // it has now. This device's own signatures are for the others, not for itself: what it
        // accepted before is in its own record, with whose word it was.
        val vouchers = HashMap<String, Set<String>>()
        var grew = true
        while (grew) {
            grew = false
            for ((id, found) in others) {
                if (id in result) continue
                val live =
                    found.second.signatures
                        .filter { signature ->
                            if (signature.signerId == own.deviceId) return@filter false
                            val signer = accepted[signature.signerId] ?: return@filter false
                            val bytes = Hex.decode(signature.signature, DeviceCrypto.SIGNATURE_BYTES) ?: return@filter false
                            crypto.verify(signer.signingKey, KeyConfirmation.statement(account.accountId, found.first, signature.signerId), bytes)
                        }
                        .map { it.signerId }
                // Whose word it was before, as long as none of them was removed since.
                val kept = remembered[id]?.vouchers?.split(' ')?.filter { it.isNotEmpty() && it !in deniedSince && it !in removedNow }.orEmpty()
                if (live.isEmpty() && kept.isEmpty()) continue
                accepted[id] = found.first
                result[id] = Seen(KeyTrust.VOUCHED, found.first)
                vouchers[id] = (kept + live).toSet()
                grew = true
            }
        }
        // Resolve the signer first, but persist no vouching and sign nothing until all verified
        // removals have been applied. Recompute once against the same immutable directory.
        if (checkRemovals && applyRemovals(account, others, accepted, deniedKeys)) {
            resolve(account, token, storeKey, own, mine, others, removedNow, checkRemovals = false)
            return
        }
        for ((id, names) in vouchers) {
            val entry = others.getValue(id).second
            val text = names.sorted().joinToString(" ")
            val earlier = remembered[id]
            if (earlier == null || earlier.vouchers != text)
                db { queries.accept(account.accountId, id, entry.signingKey, entry.agreementKey, text, wallNow()) }
        }
        for (id in confirmed.keys + remembered.keys) {
            if (id in result) continue
            // Accepted before and not now: no keys are served for it, or nobody left speaks for them.
            result[id] = Seen(if (id in others) KeyTrust.UNCONFIRMED else KeyTrust.CHANGED, null)
        }
        for (id in deniedSince.keys + removedNow) if (id !in accepted) result[id] = Seen(KeyTrust.REMOVED, null)

        // This device says which keys it accepts, by this very reading and no earlier one, so the
        // account's other devices can follow and a device in between can go without undoing it.
        for ((id, found) in others) {
            if (id !in accepted) continue
            val statement = KeyConfirmation.statement(account.accountId, found.first, own.deviceId)
            val answer = answers[id]
            val present =
                found.second.signatures.any { signature ->
                    signature.signerId == own.deviceId &&
                        Hex.decode(signature.signature, DeviceCrypto.SIGNATURE_BYTES)?.let { crypto.verify(own.signingKey, statement, it) } == true
                }
            if (present && answer == null) continue
            val signature = keys.sign(storeKey, statement) ?: continue
            try {
                transport.signDeviceKeys(
                    account.connection,
                    token,
                    id,
                    SignDeviceKeys(found.second.signingKey, found.second.agreementKey, Hex.encode(signature), answer),
                )
                answers.remove(id)
            } catch (failure: TransportFailure) {
                // The device has other keys by now or is gone: the answer was for the old ones.
                if (failure.status == 404 || failure.status == 409) answers.remove(id) else throw failure
            }
        }
        seen = result
    }

    private suspend fun applyRemovals(
        account: LinkedAccount,
        others: Map<String, Pair<DeviceKeySet, DeviceKeyEntry>>,
        accepted: Map<String, DeviceKeySet>,
        deniedKeys: Set<String>,
    ): Boolean {
        var changed = false
        for ((signerId, found) in others) {
            val signer = accepted[signerId] ?: continue
            for (record in found.second.removals) {
                val id = record.deviceId
                if (id == signerId || id == account.deviceId || record.signingKey in deniedKeys) continue
                val key = Hex.decode(record.signingKey, DeviceCrypto.KEY_BYTES) ?: continue
                val signature = Hex.decode(record.signature, DeviceCrypto.SIGNATURE_BYTES) ?: continue
                val statement = runCatching { KeyConfirmation.removal(account.accountId, id, key, signerId) }.getOrNull() ?: continue
                if (!crypto.verify(signer.signingKey, statement, signature)) continue
                // A proof for an earlier sign-in cannot undo a later direct confirmation.
                val direct = db { queries.confirmed(account.accountId).executeAsList().find { it.device_id == id } }
                if (direct != null && direct.signing_key != record.signingKey) {
                    db { queries.deny(account.accountId, id, record.signingKey, wallNow()) }
                } else {
                    deny(account.accountId, id, listOf(record.signingKey))
                }
                changed = true
            }
        }
        return changed
    }

    /** Confirms the devices that proved their keys with something only they and this device hold. */
    private suspend fun take(
        account: LinkedAccount,
        own: DeviceKeySet,
        others: Map<String, Pair<DeviceKeySet, DeviceKeyEntry>>,
        mine: DeviceKeyEntry?,
    ) {
        for ((set, entry) in others.values) {
            val proof = entry.proof?.let { Hex.decode(it, KeyConfirmation.SECRET_BYTES) } ?: continue
            // This device made a link; the device that pasted it shows a tag over its keys.
            linkSecret
                ?.takeIf { KeyConfirmation.same(KeyConfirmation.newDeviceTag(crypto, it.value, account.accountId, set), proof) }
                ?.let { used ->
                    linkSecret = null
                    confirm(account, set, KeyConfirmedBy.LINK)
                    answers[set.deviceId] = Hex.encode(KeyConfirmation.approverTag(crypto, used.value, account.accountId, own, set))
                }
            // This device allowed a number exchange; the other device opens its value, which
            // shows the keys the compared number spoke for.
            allowed
                .firstOrNull { it.value.deviceId == set.deviceId && KeyConfirmation.same(KeyConfirmation.commitment(proof, set), it.value.newDeviceValue) }
                ?.let { used ->
                    allowed.remove(used)
                    confirm(account, set, KeyConfirmedBy.NUMBER)
                    answers[set.deviceId] = Hex.encode(used.value.opening)
                }
        }
        for (signature in mine?.signatures.orEmpty()) {
            val proof = signature.proof?.let { Hex.decode(it, KeyConfirmation.SECRET_BYTES) } ?: continue
            val signer = others[signature.signerId]?.first ?: continue
            // This device pasted a link; its maker answers with a tag over both devices' keys.
            pasted?.let { secret ->
                if (KeyConfirmation.same(KeyConfirmation.approverTag(crypto, secret.value, account.accountId, signer, own), proof)) {
                    pasted = null
                    confirm(account, signer, KeyConfirmedBy.LINK)
                }
            }
            // The user said here that the numbers were the same; the other device opens its value.
            compared
                .firstOrNull { KeyConfirmation.same(KeyConfirmation.commitment(proof, signer), it.value) }
                ?.let { used ->
                    compared.remove(used)
                    confirm(account, signer, KeyConfirmedBy.NUMBER)
                }
        }
    }

    /** Confirmed here: this replaces whatever this device accepted for the device on others' word. */
    private suspend fun confirm(account: LinkedAccount, set: DeviceKeySet, by: KeyConfirmedBy) = db {
        queries.confirm(account.accountId, set.deviceId, Hex.encode(set.signingKey), Hex.encode(set.agreementKey), by.name, wallNow())
        queries.forgetAccepted(account.accountId, set.deviceId)
    }

    /**
     * Records [deviceId] as removed: the device as such, and every signing key this device knows
     * for it. What it confirmed or accepted for that device is deleted with it.
     */
    private suspend fun deny(accountId: String, deviceId: String, served: List<String>) = db {
        val known =
            served +
                listOfNotNull(lastKeys[deviceId]) +
                queries.confirmed(accountId).executeAsList().filter { it.device_id == deviceId }.map { it.signing_key } +
                queries.accepted(accountId).executeAsList().filter { it.device_id == deviceId }.map { it.signing_key }
        val at = wallNow()
        queries.deny(accountId, deviceId, "", at)
        for (key in known.toSet()) queries.deny(accountId, deviceId, key, at)
        queries.unconfirm(accountId, deviceId)
        queries.forgetAccepted(accountId, deviceId)
    }

    private fun prune() {
        val at = now()
        allowed.removeAll { it.expiresAt <= at }
        compared.removeAll { it.expiresAt <= at }
        if (linkSecret?.let { it.expiresAt <= at } == true) linkSecret = null
        if (pasted?.let { it.expiresAt <= at } == true) pasted = null
        if (check?.let { it.expiresAt <= at } == true) check = null
    }

    private suspend fun <T> db(block: () -> T): T = withContext(dispatcher) { block() }

    companion object {
        /** A link's secret part lives as long as the link's pairing code. */
        const val LINK_LIFETIME_MILLIS = 300_000L

        /** How long the two halves of a compared number wait for each other and for the user. */
        const val LIFETIME_MILLIS = 900_000L
        private const val MAX_OPEN = 8

        /** In place of the vouchers of a device whose keys were seen to differ from the accepted ones. */
        private const val CHANGED_MARK = "!"
    }
}

/** A snapshot for a live connection. It exposes no private keys and never acquires the sync gate. */
internal class StreamIdentity(
    val crypto: DeviceCrypto,
    val own: DeviceKeySet,
    val peers: Map<String, DeviceKeySet>,
    val sign: (ByteArray) -> ByteArray?,
    val active: () -> Boolean = { true },
)
