package app.ultima.domain

import kotlin.test.*

/**
 * The expected codes below were computed with Python's hashlib from the description in
 * [JoinCheck.code], not with this implementation. Every client (desktop now, iOS later) must
 * produce the same values.
 */
class AccountJoinTest {
    private val fingerprint = "a1".repeat(32)
    private val requestId = "7f3c2b1e-0d4a-4c8e-9b6f-2a1d3e4f5a6b"
    private val newDevice = ByteArray(32) { it.toByte() }
    private val approver = ByteArray(32) { (it + 32).toByte() }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    @Test
    fun sha256MatchesTheStandardTestVectors() {
        // FIPS 180-4 examples, including two-block and exactly-one-block-of-padding inputs.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            hex(Sha256.digest(ByteArray(0))),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hex(Sha256.digest("abc".encodeToByteArray())),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            hex(Sha256.digest("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray())),
        )
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            hex(Sha256.digest(ByteArray(1_000_000) { 'a'.code.toByte() })),
        )
    }

    @Test
    fun checkCodeMatchesTheReferenceVectors() {
        assertEquals("032409", JoinCheck.code(fingerprint, requestId, newDevice, approver))
        assertEquals("558915", JoinCheck.code("00".repeat(32), "r", ByteArray(32), ByteArray(32)))
        // Leading zeros are kept: the code always has six digits.
        assertEquals("003714", JoinCheck.code("00".repeat(32), "lead-30", ByteArray(32), ByteArray(32)))
        assertEquals("003 714", JoinCheck.displayCode("003714"))
    }

    @Test
    fun aDifferentCertificateGivesADifferentCode() {
        // What a device sees when a false server sits between it and the real one.
        assertEquals("215825", JoinCheck.code("b2".repeat(32), requestId, newDevice, approver))
        assertNotEquals(
            JoinCheck.code(fingerprint, requestId, newDevice, approver),
            JoinCheck.code("b2".repeat(32), requestId, newDevice, approver),
        )
    }

    @Test
    fun theFingerprintIsAcceptedAsOtherToolsPrintIt() {
        val coloned = fingerprint.uppercase().chunked(2).joinToString(":")
        assertEquals("032409", JoinCheck.code(coloned, requestId, newDevice, approver))
    }

    @Test
    fun everyInputChangesTheCode() {
        val base = JoinCheck.code(fingerprint, requestId, newDevice, approver)
        val swapped = JoinCheck.code(fingerprint, requestId, approver, newDevice)
        val otherRequest = JoinCheck.code(fingerprint, "other", newDevice, approver)
        val otherValue = JoinCheck.code(fingerprint, requestId, newDevice.copyOf().also { it[31] = 99 }, approver)
        assertEquals(4, setOf(base, swapped, otherRequest, otherValue).size)
    }

    @Test
    fun theRevealIsCheckedAgainstTheCommitment() {
        val commitment = JoinCheck.commitment(newDevice)
        assertEquals("630dcd2966c4336691125448bbb25b4ff412a49c732db2c8abc1b8581bd710dd", hex(commitment))
        assertTrue(JoinCheck.matches(commitment, newDevice))
        assertFalse(JoinCheck.matches(commitment, approver))
        assertFalse(JoinCheck.matches(commitment, newDevice.copyOf(31)))
        assertFalse(JoinCheck.matches(commitment.copyOf(31), newDevice))
    }

    @Test
    fun malformedInputIsRefused() {
        for (bad in listOf("", "a1".repeat(31), "g1".repeat(32), "a1".repeat(33)))
            assertFailsWith<IllegalArgumentException> { JoinCheck.code(bad, requestId, newDevice, approver) }
        for (bad in listOf("", "a b", "x".repeat(65), "ü"))
            assertFailsWith<IllegalArgumentException> { JoinCheck.code(fingerprint, bad, newDevice, approver) }
        assertFailsWith<IllegalArgumentException> { JoinCheck.code(fingerprint, requestId, ByteArray(31), approver) }
        assertFailsWith<IllegalArgumentException> { JoinCheck.code(fingerprint, requestId, newDevice, ByteArray(33)) }
        assertFailsWith<IllegalArgumentException> { JoinCheck.commitment(ByteArray(16)) }
    }

    @Test
    fun accountIdIsReadAsTypedAndShownInGroups() {
        val id = AccountId.parse(" 482 119 034 ")
        assertEquals("482119034", id.digits)
        assertEquals("482 119 034", id.display)
        for (typed in listOf("482119034", "482-119-034", "482.119.034", "  4 8 2 1 1 9 0 3 4"))
            assertEquals(id, AccountId.parse(typed))
        assertEquals("000 000 001", AccountId.parse("000000001").display)
    }

    @Test
    fun anythingElseIsNotAnAccountId() {
        for (bad in listOf("", "48211903", "4821190345", "482 119 03a", "482_119_034", "٤٨٢١١٩٠٣٤", "111" + " ".repeat(30) + "111111"))
            assertFailsWith<SyncFailure>(bad) { AccountId.parse(bad) }
        assertFailsWith<IllegalArgumentException> { AccountId("12345678") }
    }

    @Test
    fun withoutAPinnedCertificateTheCodeLeavesItOutAndNeverMeetsTheOtherForm() {
        // SHA-256("ultima-join-2 no certificate" + "r" + 32 zero bytes + 32 zero bytes), as above.
        assertEquals("311100", JoinCheck.code(null, "r", ByteArray(32), ByteArray(32)))
        // One device pinning and the other not gives two codes, like two certificates do.
        assertNotEquals(JoinCheck.code(null, requestId, newDevice, approver), JoinCheck.code(fingerprint, requestId, newDevice, approver))
        assertNotEquals(JoinCheck.code(null, requestId, newDevice, approver), JoinCheck.code("00".repeat(32), requestId, newDevice, approver))
        // The values and the request still decide it.
        val base = JoinCheck.code(null, requestId, newDevice, approver)
        assertNotEquals(base, JoinCheck.code(null, requestId, approver, newDevice))
        assertNotEquals(base, JoinCheck.code(null, "other", newDevice, approver))
        assertNotEquals(base, JoinCheck.code(null, requestId, newDevice, approver.copyOf().also { it[0] = 99 }))
        // An empty text is not "no certificate": that is said with null and nothing else.
        assertFailsWith<IllegalArgumentException> { JoinCheck.code("", requestId, newDevice, approver) }
    }
}
