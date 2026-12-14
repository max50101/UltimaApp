package app.ultima.data

import app.ultima.domain.DeviceCrypto
import app.ultima.domain.DeviceCrypto.Companion.KEY_BYTES
import app.ultima.domain.DeviceCrypto.Companion.SIGNATURE_BYTES
import app.ultima.domain.DeviceCrypto.Companion.TAG_BYTES
import java.security.MessageDigest

/**
 * One Noise_NN_25519_ChaChaPoly_SHA256 exchange (https://noiseprotocol.org/noise.html §§5–7).
 * NN supplies ephemeral agreement. Ultima authenticates it with an Ed25519 signature as each
 * handshake payload, over the transcript hash just before that payload. The prologue [context]
 * must bind the account, ordered device identities and signing keys, stream kind and stream ID.
 *
 * The viewer initiates. An offer can be replayed, so the source must verify the viewer's first
 * encrypted record under [toSource] before authorizing input or disclosing a stream key.
 */
internal class SecureHandshake(
    private val crypto: DeviceCrypto,
    context: ByteArray,
    peerSigning: ByteArray,
    private val sign: (ByteArray) -> ByteArray,
) {
    private val peer = peerSigning.copyOf()
    private val prologueHash = hash(PROTOCOL + context)
    private var started = false
    private var pending: Pending? = null

    private class Pending(val secret: ByteArray, val hash: ByteArray)

    lateinit var toSource: ByteArray
        private set
    lateinit var toViewer: ByteArray
        private set

    @Synchronized
    fun offer(): ByteArray {
        check(!started)
        started = true
        val secret = crypto.newPrivateKey()
        val e = crypto.agreementPublicKey(secret)
        val h = hash(prologueHash + e)
        val signature = sign(VIEWER + h)
        pending = Pending(secret, hash(h + signature))
        return e + signature
    }

    @Synchronized
    fun answer(offer: ByteArray): ByteArray? {
        if (started || offer.size != KEY_BYTES + SIGNATURE_BYTES) return null
        started = true
        val remote = offer.copyOf(KEY_BYTES)
        val signature = offer.copyOfRange(KEY_BYTES, offer.size)
        val h = hash(prologueHash + remote)
        if (!crypto.verify(peer, VIEWER + h, signature)) return null

        val secret = crypto.newPrivateKey()
        val e = crypto.agreementPublicKey(secret)
        val transcript = hash(hash(h + signature) + e)
        val mixed = mixKey(secret, remote) ?: return null
        val payload = crypto.seal(mixed.copyOfRange(KEY_BYTES, mixed.size), 0, transcript, sign(SOURCE + transcript))
        split(mixed)
        return e + payload
    }

    @Synchronized
    fun finish(answer: ByteArray): Boolean {
        val sent = pending ?: return false
        pending = null
        if (answer.size != KEY_BYTES + SIGNATURE_BYTES + TAG_BYTES) {
            sent.secret.fill(0)
            return false
        }
        val e = answer.copyOf(KEY_BYTES)
        val transcript = hash(sent.hash + e)
        val mixed = mixKey(sent.secret, e) ?: return false
        val payload = answer.copyOfRange(KEY_BYTES, answer.size)
        val signature = crypto.open(mixed.copyOfRange(KEY_BYTES, mixed.size), 0, transcript, payload) ?: return false
        if (!crypto.verify(peer, SOURCE + transcript, signature)) return false
        split(mixed)
        return true
    }

    // NN's only MixKey is ee. The first 32 bytes are the new chaining key, the rest seal the answer.
    private fun mixKey(secret: ByteArray, remote: ByteArray): ByteArray? {
        val shared = try {
            crypto.agree(secret, remote)
        } finally {
            secret.fill(0)
        } ?: return null
        return try {
            crypto.hkdf(PROTOCOL, shared, EMPTY, 2 * KEY_BYTES)
        } finally {
            shared.fill(0)
        }
    }

    private fun split(mixed: ByteArray) {
        val keys = crypto.hkdf(mixed.copyOf(KEY_BYTES), EMPTY, EMPTY, 2 * KEY_BYTES)
        mixed.fill(0)
        toSource = keys.copyOf(KEY_BYTES)
        toViewer = keys.copyOfRange(KEY_BYTES, keys.size)
        keys.fill(0)
    }

    private companion object {
        // Exactly SHA-256's output length, so InitializeSymmetric uses these bytes unchanged.
        val PROTOCOL = "Noise_NN_25519_ChaChaPoly_SHA256".encodeToByteArray()
        val VIEWER = "Ultima-v4-viewer".encodeToByteArray()
        val SOURCE = "Ultima-v4-source".encodeToByteArray()
        val EMPTY = ByteArray(0)

        fun hash(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
