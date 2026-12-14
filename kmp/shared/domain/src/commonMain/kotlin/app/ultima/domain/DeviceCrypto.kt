package app.ultima.domain

/**
 * The cryptographic building blocks for encryption between the devices of an account (ADR-042),
 * implemented per platform with what the platform itself provides. This is only the primitives:
 * which keys are agreed when, and what is sealed, is decided by the code that uses them.
 *
 * Keys are raw bytes: 32 for every private and public key, as RFC 7748 and RFC 8032 write them.
 * Private keys and what is derived from them must never be logged or shown.
 */
interface DeviceCrypto {
    /** 32 bytes from the platform's secure random source; a private key for agreement or signing. */
    fun newPrivateKey(): ByteArray

    /** The X25519 public key of [privateKey] (RFC 7748). */
    fun agreementPublicKey(privateKey: ByteArray): ByteArray

    /**
     * The X25519 shared secret, to be fed to [hkdf] and never used as a key itself. Null when
     * [peerPublicKey] cannot be used: a wrong length, or a point that gives the same secret for
     * every private key.
     */
    fun agree(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray?

    /** The Ed25519 public key of [privateKey] (RFC 8032). */
    fun signingPublicKey(privateKey: ByteArray): ByteArray

    /** A 64-byte Ed25519 signature of [message]. */
    fun sign(privateKey: ByteArray, message: ByteArray): ByteArray

    /** False for a wrong signature, a wrong key and anything malformed; never throws for input. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean

    /** HMAC-SHA-256 (RFC 2104): 32 bytes that only a holder of [key] can make for [message]. */
    fun hmac(key: ByteArray, message: ByteArray): ByteArray

    /** HKDF with HMAC-SHA-256 (RFC 5869): extract with [salt], expand with [info] to [length] bytes. */
    fun hkdf(salt: ByteArray, input: ByteArray, info: ByteArray, length: Int): ByteArray

    /**
     * ChaCha20-Poly1305 (RFC 8439). The nonce is four zero bytes and [counter] as eight bytes,
     * lowest first. The caller must never seal twice with the same [key] and [counter]. Returns the
     * ciphertext followed by the 16-byte tag; [associated] is authenticated and not encrypted.
     */
    fun seal(key: ByteArray, counter: Long, associated: ByteArray, plaintext: ByteArray): ByteArray

    /**
     * The plaintext, or null when [sealed] was not made with this [key], [counter] and
     * [associated], or was changed. A caller that expects counters in order thereby refuses
     * repeated and reordered messages.
     */
    fun open(key: ByteArray, counter: Long, associated: ByteArray, sealed: ByteArray): ByteArray?

    companion object {
        const val KEY_BYTES = 32
        const val SIGNATURE_BYTES = 64
        const val TAG_BYTES = 16
    }
}
