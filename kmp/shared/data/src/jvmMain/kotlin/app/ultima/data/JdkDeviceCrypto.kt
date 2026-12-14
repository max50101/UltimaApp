package app.ultima.data

import app.ultima.domain.DeviceCrypto
import app.ultima.domain.DeviceCrypto.Companion.KEY_BYTES
import app.ultima.domain.DeviceCrypto.Companion.SIGNATURE_BYTES
import app.ultima.domain.DeviceCrypto.Companion.TAG_BYTES
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.EdECPrivateKey
import java.security.interfaces.EdECPublicKey
import java.security.spec.EdECPoint
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.EdECPublicKeySpec
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPrivateKeySpec
import java.security.spec.XECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * [DeviceCrypto] with the algorithms the Java runtime ships (ADR-042): X25519 and
 * ChaCha20-Poly1305 since Java 11, Ed25519 since Java 15, HMAC-SHA-256. The runtime has no HKDF
 * of its own before Java 24, so the few lines of RFC 5869 are written here over its HMAC.
 *
 * The runtime works with key objects, not raw bytes; this class only converts between the two.
 */
class JdkDeviceCrypto(private val random: SecureRandom = SecureRandom()) : DeviceCrypto {
    override fun newPrivateKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    override fun agreementPublicKey(privateKey: ByteArray): ByteArray =
        // The public key is the private key applied to the base point, whose u-coordinate is 9.
        checkNotNull(x25519(privateKey, BigInteger.valueOf(9)))

    override fun agree(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray? {
        if (peerPublicKey.size != KEY_BYTES) return null
        // RFC 7748: the highest bit of the last byte is not part of the coordinate.
        val u = peerPublicKey.copyOf().also { it[KEY_BYTES - 1] = (it[KEY_BYTES - 1].toInt() and 0x7f).toByte() }
        return x25519(privateKey, littleEndian(u))
    }

    private fun x25519(privateKey: ByteArray, u: BigInteger): ByteArray? {
        require(privateKey.size == KEY_BYTES) { "An agreement key has 32 bytes." }
        val factory = KeyFactory.getInstance("X25519")
        val agreement = KeyAgreement.getInstance("X25519")
        agreement.init(factory.generatePrivate(XECPrivateKeySpec(NamedParameterSpec.X25519, privateKey)))
        val secret =
            try {
                agreement.doPhase(factory.generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, u)), true)
                agreement.generateSecret()
            } catch (_: GeneralSecurityException) {
                // The runtime refuses a point of small order here.
                return null
            }
        // The same refusal stated here, so it does not rest on one runtime's behaviour.
        return secret.takeIf { bytes -> bytes.any { it != 0.toByte() } }
    }

    override fun signingPublicKey(privateKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_BYTES) { "A signing key has 32 bytes." }
        // The runtime derives a public key only while generating a pair, and takes the private
        // key from the random source it is given. Handing it the key instead is checked below:
        // a runtime that drew differently fails here instead of answering with another key.
        val generator = KeyPairGenerator.getInstance("Ed25519")
        generator.initialize(NamedParameterSpec.ED25519, Fixed(privateKey))
        val pair = generator.generateKeyPair()
        val drawn = (pair.private as EdECPrivateKey).bytes.orElse(null)
        check(drawn != null && drawn.contentEquals(privateKey)) { "The runtime did not use the given signing key." }
        val point = (pair.public as EdECPublicKey).point
        // RFC 8032: the y-coordinate, lowest byte first, with the sign of x in the highest bit.
        val y = point.y.toByteArray()
        val encoded = ByteArray(KEY_BYTES)
        for (index in 0 until minOf(y.size, KEY_BYTES)) encoded[index] = y[y.size - 1 - index]
        if (point.isXOdd) encoded[KEY_BYTES - 1] = (encoded[KEY_BYTES - 1].toInt() or 0x80).toByte()
        return encoded
    }

    override fun sign(privateKey: ByteArray, message: ByteArray): ByteArray {
        require(privateKey.size == KEY_BYTES) { "A signing key has 32 bytes." }
        val key = KeyFactory.getInstance("Ed25519").generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, privateKey))
        return Signature.getInstance("Ed25519").run {
            initSign(key)
            update(message)
            sign()
        }
    }

    override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != KEY_BYTES || signature.size != SIGNATURE_BYTES) return false
        // RFC 8032 5.1.7: the second half of a signature must be below the group order, or one
        // message would have several valid signatures.
        if (littleEndian(signature.copyOfRange(KEY_BYTES, SIGNATURE_BYTES)) >= ED25519_ORDER) return false
        return try {
            Signature.getInstance("Ed25519").run {
                initVerify(signingKey(publicKey))
                update(message)
                verify(signature)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    private fun signingKey(publicKey: ByteArray): PublicKey {
        val y = publicKey.copyOf()
        val xOdd = y[KEY_BYTES - 1].toInt() and 0x80 != 0
        y[KEY_BYTES - 1] = (y[KEY_BYTES - 1].toInt() and 0x7f).toByte()
        return KeyFactory.getInstance("Ed25519")
            .generatePublic(EdECPublicKeySpec(NamedParameterSpec.ED25519, EdECPoint(xOdd, littleEndian(y))))
    }

    override fun hkdf(salt: ByteArray, input: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * HASH_BYTES) { "HKDF gives 1 to 8160 bytes." }
        // RFC 5869 2.2: no salt means as many zero bytes as the hash is long.
        val key = hmac(if (salt.isEmpty()) ByteArray(HASH_BYTES) else salt)
        val expand = hmac(key.doFinal(input))
        val output = ByteArray(length)
        var block = ByteArray(0)
        var filled = 0
        var number = 1
        while (filled < length) {
            expand.update(block)
            expand.update(info)
            expand.update(number.toByte())
            block = expand.doFinal()
            block.copyInto(output, filled, 0, minOf(block.size, length - filled))
            filled += block.size
            number++
        }
        return output
    }

    override fun hmac(key: ByteArray, message: ByteArray): ByteArray {
        require(key.isNotEmpty()) { "An authentication key is not empty." }
        return hmac(key).doFinal(message)
    }

    private fun hmac(key: ByteArray): Mac =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }

    override fun seal(key: ByteArray, counter: Long, associated: ByteArray, plaintext: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce(counter), associated).doFinal(plaintext)

    override fun open(key: ByteArray, counter: Long, associated: ByteArray, sealed: ByteArray): ByteArray? =
        open(key, nonce(counter), associated, sealed)

    /** With the nonce given whole, for the published examples that do not start it with zeros. */
    internal fun seal(key: ByteArray, nonce: ByteArray, associated: ByteArray, plaintext: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce, associated).doFinal(plaintext)

    internal fun open(key: ByteArray, nonce: ByteArray, associated: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < TAG_BYTES) return null
        return try {
            cipher(Cipher.DECRYPT_MODE, key, nonce, associated).doFinal(sealed)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, associated: ByteArray): Cipher {
        require(key.size == KEY_BYTES) { "A sealing key has 32 bytes." }
        return Cipher.getInstance("ChaCha20-Poly1305").apply {
            init(mode, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
            updateAAD(associated)
        }
    }

    private fun nonce(counter: Long): ByteArray {
        require(counter >= 0) { "A message counter is not negative." }
        return ByteArray(NONCE_BYTES) { index -> if (index < 4) 0 else (counter ushr (8 * (index - 4))).toByte() }
    }

    /** A number written lowest byte first, as both curves write theirs. */
    private fun littleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

    /** Answers one request for exactly the given bytes and nothing else. */
    private class Fixed(private val bytes: ByteArray) : SecureRandom() {
        private var used = false

        override fun nextBytes(target: ByteArray) {
            check(!used && target.size == bytes.size) { "The runtime drew a signing key in an unexpected way." }
            used = true
            bytes.copyInto(target)
        }
    }

    private companion object {
        const val HASH_BYTES = 32
        const val NONCE_BYTES = 12
        /** 2^252 + 27742317777372353535851937790883648493, the order of the Ed25519 group. */
        val ED25519_ORDER: BigInteger =
            BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
    }
}
