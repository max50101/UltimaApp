package app.ultima.data

import java.math.BigInteger
import kotlin.test.*

/**
 * The published examples of RFC 7748, RFC 8032, RFC 5869 and RFC 8439, and what must be refused
 * (ADR-042). Every key here is printed in those documents; none belongs to a device.
 */
class JdkDeviceCryptoTest {
    private val crypto = JdkDeviceCrypto()

    private fun hex(text: String): ByteArray {
        val digits = text.filterNot(Char::isWhitespace)
        return ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun range(first: Int, count: Int) = ByteArray(count) { (first + it).toByte() }

    private fun ByteArray.flipped(index: Int) = copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }

    // RFC 7748, section 5.2 and section 6.1.

    @Test fun x25519MatchesThePublishedResults() {
        assertEquals(
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            crypto.agree(
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"),
            )?.hex(),
        )
        // This coordinate has its highest bit set, which must be ignored.
        assertEquals(
            "95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            crypto.agree(
                hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"),
            )?.hex(),
        )
    }

    @Test fun twoPartiesAgreeOnThePublishedSecret() {
        val alice = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bob = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val alicePublic = crypto.agreementPublicKey(alice)
        val bobPublic = crypto.agreementPublicKey(bob)
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", alicePublic.hex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", bobPublic.hex())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, crypto.agree(alice, bobPublic)?.hex())
        assertEquals(shared, crypto.agree(bob, alicePublic)?.hex())
    }

    @Test fun agreementRefusesKeysThatGiveEveryoneTheSameSecret() {
        val own = crypto.newPrivateKey()
        // The points of small order: 0, 1, and two more that RFC 7748 implementations refuse.
        assertNull(crypto.agree(own, ByteArray(32)))
        assertNull(crypto.agree(own, ByteArray(32).also { it[0] = 1 }))
        assertNull(crypto.agree(own, hex("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800")))
        assertNull(crypto.agree(own, hex("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157")))
        assertNull(crypto.agree(own, ByteArray(31)))
        assertNull(crypto.agree(own, ByteArray(33)))
    }

    @Test fun freshAgreementKeysMeetAndStrangersDoNot() {
        val first = crypto.newPrivateKey()
        val second = crypto.newPrivateKey()
        val third = crypto.newPrivateKey()
        assertFalse(first.contentEquals(second))
        val shared = assertNotNull(crypto.agree(first, crypto.agreementPublicKey(second)))
        assertContentEquals(shared, crypto.agree(second, crypto.agreementPublicKey(first)))
        assertFalse(shared.contentEquals(crypto.agree(third, crypto.agreementPublicKey(first))))
    }

    // RFC 8032, section 7.1, tests 1 to 3.

    private class Signed(val privateKey: String, val publicKey: String, val message: String, val signature: String)

    private val signed =
        listOf(
            Signed(
                "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
                "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                    "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ),
            Signed(
                "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
                "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                    "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ),
            Signed(
                "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
                "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
                "af82",
                "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                    "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
        )

    @Test fun ed25519MatchesThePublishedSignatures() {
        for (example in signed) {
            val publicKey = crypto.signingPublicKey(hex(example.privateKey))
            assertEquals(example.publicKey, publicKey.hex())
            assertEquals(example.signature, crypto.sign(hex(example.privateKey), hex(example.message)).hex())
            assertTrue(crypto.verify(hex(example.publicKey), hex(example.message), hex(example.signature)))
        }
    }

    @Test fun aSignatureHoldsOnlyForItsMessageAndKey() {
        val example = signed[2]
        val key = hex(example.publicKey)
        val message = hex(example.message)
        val signature = hex(example.signature)
        assertFalse(crypto.verify(key, message.flipped(0), signature))
        assertFalse(crypto.verify(key, message + 0, signature))
        assertFalse(crypto.verify(key, message, signature.flipped(0)))
        assertFalse(crypto.verify(key, message, signature.flipped(63)))
        assertFalse(crypto.verify(hex(signed[0].publicKey), message, signature))
        assertFalse(crypto.verify(key, message, hex(signed[1].signature)))
        assertFalse(crypto.verify(key, message, signature.copyOf(63)))
        assertFalse(crypto.verify(key, message, signature + 0))
        assertFalse(crypto.verify(key.copyOf(31), message, signature))
        assertFalse(crypto.verify(ByteArray(32) { 0xff.toByte() }, message, signature))
    }

    @Test fun aSecondFormOfTheSameSignatureIsRefused() {
        val example = signed[0]
        val signature = hex(example.signature)
        // Adding the group order to the second half gives the same point arithmetic.
        val order = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        val moved = BigInteger(1, signature.copyOfRange(32, 64).reversedArray()).add(order).toByteArray().reversedArray()
        val forged = signature.copyOfRange(0, 32) + moved.copyOf(32)
        assertFalse(forged.contentEquals(signature))
        assertFalse(crypto.verify(hex(example.publicKey), hex(example.message), forged))
    }

    @Test fun freshSigningKeysSignAndVerify() {
        val privateKey = crypto.newPrivateKey()
        val publicKey = crypto.signingPublicKey(privateKey)
        assertContentEquals(publicKey, crypto.signingPublicKey(privateKey))
        val message = "a device key".toByteArray()
        val signature = crypto.sign(privateKey, message)
        assertEquals(64, signature.size)
        assertTrue(crypto.verify(publicKey, message, signature))
        assertFalse(crypto.verify(crypto.signingPublicKey(crypto.newPrivateKey()), message, signature))
    }

    // RFC 5869, appendix A, test cases 1 to 3.

    @Test fun hkdfMatchesThePublishedOutputs() {
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            crypto.hkdf(range(0x00, 13), ByteArray(22) { 0x0b }, range(0xf0, 10), 42).hex(),
        )
        assertEquals(
            "b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c" +
                "59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71" +
                "cc30c58179ec3e87c14c01d5c1f3434f1d87",
            crypto.hkdf(range(0x60, 80), range(0x00, 80), range(0xb0, 80), 82).hex(),
        )
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            crypto.hkdf(ByteArray(0), ByteArray(22) { 0x0b }, ByteArray(0), 42).hex(),
        )
    }

    @Test fun hkdfSeparatesByInfoAndRefusesImpossibleLengths() {
        val input = ByteArray(32) { 7 }
        val salt = ByteArray(32) { 9 }
        assertFalse(crypto.hkdf(salt, input, byteArrayOf(1), 32).contentEquals(crypto.hkdf(salt, input, byteArrayOf(2), 32)))
        // A shorter output is the start of a longer one, as the construction defines.
        assertContentEquals(crypto.hkdf(salt, input, byteArrayOf(1), 64).copyOf(32), crypto.hkdf(salt, input, byteArrayOf(1), 32))
        assertFailsWith<IllegalArgumentException> { crypto.hkdf(salt, input, byteArrayOf(1), 0) }
        assertFailsWith<IllegalArgumentException> { crypto.hkdf(salt, input, byteArrayOf(1), 255 * 32 + 1) }
    }

    // RFC 4231, test cases 1, 2 and 6.

    @Test fun hmacMatchesThePublishedOutputs() {
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            crypto.hmac(ByteArray(20) { 0x0b }, "Hi There".toByteArray()).hex(),
        )
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            crypto.hmac("Jefe".toByteArray(), "what do ya want for nothing?".toByteArray()).hex(),
        )
        assertEquals(
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
            crypto.hmac(ByteArray(131) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First".toByteArray()).hex(),
        )
        assertFalse(crypto.hmac(ByteArray(32) { 1 }, byteArrayOf(1)).contentEquals(crypto.hmac(ByteArray(32) { 2 }, byteArrayOf(1))))
    }

    // RFC 8439, section 2.8.2 and appendix A.5.

    @Test fun sealingMatchesThePublishedExample() {
        val key = range(0x80, 32)
        val nonce = hex("070000004041424344454647")
        val associated = hex("50515253c0c1c2c3c4c5c6c7")
        val plaintext =
            "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
                .toByteArray(Charsets.US_ASCII)
        val expected =
            "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d6" +
                "3dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b36" +
                "92ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc" +
                "3ff4def08e4b7a9de576d26586cec64b6116" +
                "1ae10b594f09e26a7e902ecbd0600691"
        assertEquals(expected, crypto.seal(key, nonce, associated, plaintext).hex())
        assertContentEquals(plaintext, crypto.open(key, nonce, associated, hex(expected)))
    }

    private val draftKey = hex("1c9240a5eb55d38af333888604f6b5f0473917c1402b80099dca5cbc207075c0")
    // The example's nonce is 00 00 00 00 01 02 03 04 05 06 07 08: four zeros and this counter.
    private val draftCounter = 0x0807060504030201L
    private val draftAssociated = hex("f33388860000000000004e91")
    private val draftSealed =
        hex(
            """
            64a0861575861af460f062c79be643bd5e805cfd345cf389f108670ac76c8cb2
            4c6cfc18755d43eea09ee94e382d26b0bdb7b73c321b0100d4f03b7f355894cf
            332f830e710b97ce98c8a84abd0b948114ad176e008d33bd60f982b1ff37c855
            9797a06ef4f0ef61c186324e2b3506383606907b6a7c02b0f9f6157b53c867e4
            b9166c767b804d46a59b5216cde7a4e99040c5a40433225ee282a1b0a06c523e
            af4534d7f83fa1155b0047718cbc546a0d072b04b3564eea1b422273f548271a
            0bb2316053fa76991955ebd63159434ecebb4e466dae5a1073a6727627097a10
            49e617d91d361094fa68f0ff77987130305beaba2eda04df997b714d6c6f2c29
            a6ad5cb4022b02709b
            eead9d67890cbb22392336fea1851f38
            """
        )

    @Test fun theCounterNonceOpensThePublishedMessage() {
        val plaintext = assertNotNull(crypto.open(draftKey, draftCounter, draftAssociated, draftSealed))
        assertEquals(265, plaintext.size)
        assertTrue(plaintext.toString(Charsets.UTF_8).startsWith("Internet-Drafts are draft documents valid for a maximum of six months"))
        assertContentEquals(draftSealed, crypto.seal(draftKey, draftCounter, draftAssociated, plaintext))
    }

    @Test fun aChangedRepeatedOrForeignMessageDoesNotOpen() {
        for (index in listOf(0, 100, draftSealed.size - 17, draftSealed.size - 16, draftSealed.size - 1))
            assertNull(crypto.open(draftKey, draftCounter, draftAssociated, draftSealed.flipped(index)))
        assertNull(crypto.open(draftKey, draftCounter, draftAssociated.flipped(0), draftSealed))
        assertNull(crypto.open(draftKey, draftCounter, ByteArray(0), draftSealed))
        assertNull(crypto.open(draftKey.flipped(0), draftCounter, draftAssociated, draftSealed))
        assertNull(crypto.open(draftKey, draftCounter, draftAssociated, draftSealed.copyOf(draftSealed.size - 1)))
        assertNull(crypto.open(draftKey, draftCounter, draftAssociated, ByteArray(15)))
        // A receiver that counts refuses a message played again or out of its turn.
        assertNull(crypto.open(draftKey, draftCounter + 1, draftAssociated, draftSealed))
        assertNull(crypto.open(draftKey, draftCounter - 1, draftAssociated, draftSealed))
        assertNull(crypto.open(draftKey, 0, draftAssociated, draftSealed))
    }

    @Test fun countedMessagesOpenOnlyAtTheirOwnNumber() {
        val key = crypto.hkdf(ByteArray(0), ByteArray(32) { 1 }, "test".toByteArray(), 32)
        val associated = byteArrayOf(4)
        val first = crypto.seal(key, 0, associated, "first".toByteArray())
        val second = crypto.seal(key, 1, associated, "second".toByteArray())
        assertEquals("first".length + 16, first.size)
        assertContentEquals("first".toByteArray(), crypto.open(key, 0, associated, first))
        assertContentEquals("second".toByteArray(), crypto.open(key, 1, associated, second))
        assertNull(crypto.open(key, 1, associated, first))
        assertNull(crypto.open(key, 0, associated, second))
        // An empty message is still authenticated.
        val empty = crypto.seal(key, 2, associated, ByteArray(0))
        assertEquals(16, empty.size)
        assertEquals(0, crypto.open(key, 2, associated, empty)?.size)
        assertNull(crypto.open(key, 3, associated, empty))
        assertFailsWith<IllegalArgumentException> { crypto.seal(key, -1, associated, ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { crypto.seal(ByteArray(16), 0, associated, ByteArray(0)) }
    }
}
