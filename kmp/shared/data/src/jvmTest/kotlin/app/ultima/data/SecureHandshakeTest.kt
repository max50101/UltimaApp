package app.ultima.data

import app.ultima.domain.DeviceCrypto
import java.security.MessageDigest
import kotlin.test.*

class SecureHandshakeTest {
    private val crypto = JdkDeviceCrypto()
    private val viewerKey = ByteArray(32) { 1 }
    private val sourceKey = ByteArray(32) { 2 }
    private val viewerSigning = crypto.signingPublicKey(viewerKey)
    private val sourceSigning = crypto.signingPublicKey(sourceKey)
    private val context = "account,viewer,source,terminal,t1".encodeToByteArray() + viewerSigning + sourceSigning

    private fun viewer(c: DeviceCrypto = crypto, peer: ByteArray = sourceSigning) =
        SecureHandshake(c, context, peer) { crypto.sign(viewerKey, it) }

    private fun source(c: DeviceCrypto = crypto, stream: ByteArray = context) =
        SecureHandshake(c, stream, viewerSigning) { crypto.sign(sourceKey, it) }

    private fun fixed(n: Byte) = object : DeviceCrypto by crypto {
        override fun newPrivateKey() = ByteArray(32) { n }
    }

    private fun ByteArray.digest() = MessageDigest.getInstance("SHA-256").digest(this).hex()

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test
    fun signedNoiseMessagesAndDirectionalKeysMatchAnIndependentVector() {
        // Generated independently with Python cryptography (X25519, Ed25519, HKDF and ChaCha20Poly1305).
        val viewer = viewer(fixed(3))
        val source = source(fixed(4))
        val offer = viewer.offer()
        assertEquals("64cc5da45a7a7ba62ec182c7b05116846fb80f6986c46e46a1c5761ad442fc95", offer.digest())
        val answer = assertNotNull(source.answer(offer))
        assertEquals("63804d3845e71f0508b1025c2fba67d25092e262669fbbac91c24752cce0a3dc", answer.digest())
        assertTrue(viewer.finish(answer))
        assertEquals("04c8207adda951fb732b0c1d37ac5646bc784a5c0ec6995ad7ac3b922b1161a5", viewer.toSource.hex())
        assertEquals("ecdf66378e00e635e03b915b9d1297fa3cc12a93e9576e60e294c13e50c5dee3", viewer.toViewer.hex())
        assertContentEquals(source.toSource, viewer.toSource)
        assertContentEquals(source.toViewer, viewer.toViewer)
        assertFalse(viewer.finish(answer))
        assertNull(source.answer(offer))
        assertFailsWith<IllegalStateException> { viewer.offer() }
    }

    @Test
    fun refusesOtherStreamsKeysReplaysAndMalformedMessages() {
        val viewer = viewer()
        val offer = viewer.offer()
        assertNull(source(stream = context + 0).answer(offer))
        assertNull(source().answer(offer.copyOf(95)))
        assertNull(source().answer(offer.changed()))
        val answer = assertNotNull(source().answer(offer))
        assertFalse(viewer.finish(answer.changed()))
        assertFalse(viewer.finish(answer))
        val later = viewer()
        later.offer()
        assertFalse(later.finish(answer))
        val wrongSource = viewer(peer = viewerSigning)
        assertFalse(wrongSource.finish(assertNotNull(source().answer(wrongSource.offer()))))
        val truncated = viewer()
        truncated.offer()
        assertFalse(truncated.finish(answer.copyOf(111)))
    }

    @Test
    fun replayedOfferDoesNotRecoverOldTransportKeys() {
        val offer = viewer().offer()
        val first = source()
        val second = source()
        assertNotNull(first.answer(offer))
        assertNotNull(second.answer(offer))
        assertFalse(first.toSource.contentEquals(second.toSource))
        assertFalse(first.toViewer.contentEquals(second.toViewer))
    }

    private fun ByteArray.changed() = copyOf().also { it[lastIndex] = (it.last().toInt() xor 1).toByte() }
}
