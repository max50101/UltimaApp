package app.ultima.domain

/**
 * What this device thinks of another device's keys (ADR-042). The server's directory hands out
 * keys and is not trusted for them, so every state but [UNCONFIRMED] and [CHANGED] rests on
 * something the server could not have made.
 */
enum class KeyTrust {
    /** This device's own keys, taken from its key store and never from the server. */
    THIS_DEVICE,
    /** Confirmed on this device: through the secret part of a connection link, or by comparing a number. */
    CONFIRMED,
    /** Signed by a device this device accepts, down to one it confirmed itself. */
    VOUCHED,
    /** No keys, or keys nothing here speaks for. Never used. */
    UNCONFIRMED,
    /** Keys other than the ones confirmed here, whoever signed them. Never used until confirmed again. */
    CHANGED,
    /** The directory could not be read, so nothing is known now. Never used; no earlier answer is kept. */
    UNKNOWN,
    /**
     * Removed from the account on this device, or reported as removed by the server. Never used,
     * and nothing it signed counts; its keys are not accepted again.
     */
    REMOVED,
}

/** How this device confirmed keys itself. */
enum class KeyConfirmedBy { LINK, NUMBER }

/** A number the user compares on two devices, and the answer this device still waits for. */
data class KeyCheck(val code: String)

/** The public keys of one device, as raw bytes. */
class DeviceKeySet(val deviceId: String, val signingKey: ByteArray, val agreementKey: ByteArray) {
    init {
        require(signingKey.size == DeviceCrypto.KEY_BYTES && agreementKey.size == DeviceCrypto.KEY_BYTES) {
            "A device key has 32 bytes."
        }
        KeyConfirmation.uuidBytes(deviceId)
    }

    fun sameKeys(other: DeviceKeySet) =
        deviceId == other.deviceId && signingKey.contentEquals(other.signingKey) && agreementKey.contentEquals(other.agreementKey)

    companion object {
        /** From the directory's text form; null when anything in it is malformed. */
        fun parse(deviceId: String, signingKey: String, agreementKey: String): DeviceKeySet? {
            val signing = Hex.decode(signingKey, DeviceCrypto.KEY_BYTES) ?: return null
            val agreement = Hex.decode(agreementKey, DeviceCrypto.KEY_BYTES) ?: return null
            return runCatching { DeviceKeySet(deviceId, signing, agreement) }.getOrNull()
        }
    }
}

/** Lowercase hexadecimal, the text form of every fixed-size value the devices exchange. */
object Hex {
    fun encode(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /** Null unless [text] is exactly [size] bytes in lowercase hexadecimal. */
    fun decode(text: String, size: Int): ByteArray? {
        if (text.length != size * 2 || text.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return ByteArray(size) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/**
 * The byte strings that are signed, hashed or authenticated when devices confirm each other's
 * keys (ADR-042). Both devices must build them identically, and none of them comes from the
 * server. Every part has a fixed length, so no message can be read two ways; every message starts
 * with (or is keyed by) a label of its own, so none can stand in for another.
 *
 * An ID is the 16 bytes of its UUID; a key is its 32 bytes. "Keys of a device" below is always
 * device ID, signing key, agreement key: 80 bytes.
 */
object KeyConfirmation {
    /** Length of a link secret and of the random part of a commitment. */
    const val SECRET_BYTES = 32

    /** Bound to the account, removed device and key, and the device that did the removal. */
    fun removal(accountId: String, removedId: String, signingKey: ByteArray, signerId: String): ByteArray {
        require(signingKey.size == DeviceCrypto.KEY_BYTES)
        return "ultima-device-removal-1".encodeToByteArray() + uuidBytes(accountId) + uuidBytes(removedId) +
            signingKey + uuidBytes(signerId)
    }

    private const val SIGNATURE_LABEL = "ultima-device-key-signature-1"
    private const val COMMITMENT_LABEL = "ultima-device-key-commitment-1"
    private const val LINK_NEW_LABEL = "ultima-link-confirmation-1 new device"
    private const val LINK_APPROVER_LABEL = "ultima-link-confirmation-1 approver"

    /**
     * What a device signs with its Ed25519 key to say "these are the keys of that device of this
     * account": label, account ID, the subject's keys, the signer's device ID. 141 bytes.
     */
    fun statement(accountId: String, subject: DeviceKeySet, signerDeviceId: String): ByteArray =
        SIGNATURE_LABEL.encodeToByteArray() + uuidBytes(accountId) + keys(subject) + uuidBytes(signerDeviceId)

    /**
     * The value a device puts into the number exchange (ADR-032) instead of plain random bytes:
     * SHA-256 of label, [opening] (32 random bytes), and its keys. It is as unpredictable as the
     * opening, and once the opening is published it shows which keys took part in the exchange
     * whose number the user compared.
     */
    fun commitment(opening: ByteArray, keys: DeviceKeySet): ByteArray {
        require(opening.size == SECRET_BYTES) { "An opening has $SECRET_BYTES bytes." }
        return Sha256.digest(COMMITMENT_LABEL.encodeToByteArray() + opening + keys(keys))
    }

    /**
     * What the new device shows the device that made its connection link: HMAC-SHA-256 over
     * account ID and its own keys, under a key derived from the link's secret part for this
     * direction only.
     */
    fun newDeviceTag(crypto: DeviceCrypto, secret: ByteArray, accountId: String, newDevice: DeviceKeySet): ByteArray =
        crypto.hmac(linkKey(crypto, secret, LINK_NEW_LABEL), uuidBytes(accountId) + keys(newDevice))

    /**
     * The answer of the device that made the link: HMAC-SHA-256 over account ID, its own keys and
     * the new device's keys, under the key for the other direction.
     */
    fun approverTag(
        crypto: DeviceCrypto,
        secret: ByteArray,
        accountId: String,
        approver: DeviceKeySet,
        newDevice: DeviceKeySet,
    ): ByteArray =
        crypto.hmac(linkKey(crypto, secret, LINK_APPROVER_LABEL), uuidBytes(accountId) + keys(approver) + keys(newDevice))

    /** Compares without stopping at the first difference. */
    fun same(first: ByteArray, second: ByteArray): Boolean {
        if (first.size != second.size) return false
        var difference = 0
        for (index in first.indices) difference = difference or (first[index].toInt() xor second[index].toInt())
        return difference == 0
    }

    /** The 16 bytes of a canonical lowercase UUID. */
    fun uuidBytes(id: String): ByteArray {
        require(id.length == 36 && id[8] == '-' && id[13] == '-' && id[18] == '-' && id[23] == '-') { "Not a device or account ID." }
        return requireNotNull(Hex.decode(id.replace("-", ""), 16)) { "Not a device or account ID." }
    }

    private fun keys(set: DeviceKeySet) = uuidBytes(set.deviceId) + set.signingKey + set.agreementKey

    private fun linkKey(crypto: DeviceCrypto, secret: ByteArray, label: String): ByteArray {
        require(secret.size == SECRET_BYTES) { "A link secret has $SECRET_BYTES bytes." }
        return crypto.hkdf(ByteArray(0), secret, label.encodeToByteArray(), DeviceCrypto.KEY_BYTES)
    }
}

/**
 * Confirming device keys without relying on the server (ADR-042), as far as the user is involved:
 * the secret part of a connection link, and the number compared on two devices.
 */
interface KeyConfirming {
    /**
     * Connected device: a secret for the connection link it is about to show, remembered until
     * the device that pastes the link proves its keys with it. Null when this device has no keys.
     */
    suspend fun newLinkSecret(): String?

    /** Connected device: the link was hidden or declined before a device used it; its secret is forgotten. */
    suspend fun dropLinkSecret()

    /** New device: the secret part of the link it is being connected with; null when the link has none. */
    suspend fun useLinkSecret(secret: String?)

    /**
     * Connected device: asks another connected device of the account to compare a number. It is
     * followed like joining by account ID, with [AccountJoining.advanceJoin] and [AccountJoining.cancelJoin];
     * nothing about this device's sign-in changes.
     */
    suspend fun startKeyComparison(): JoinProgress

    /**
     * The number of an exchange the other device allowed, while this device still needs its own
     * user to say whether the other device showed the same. Allowed there is only what the
     * server reports; this device believes its own user.
     */
    suspend fun keyCheck(): KeyCheck?

    /** Throws [SyncFailure] when the answer came too late to count, so the user is told that nothing was confirmed. */
    suspend fun answerKeyCheck(same: Boolean)
}
