package app.ultima.data

import app.ultima.domain.DeviceKeySet
import app.ultima.domain.Hex
import app.ultima.domain.KeyConfirmation
import java.security.MessageDigest
import kotlin.test.*

/**
 * The messages devices sign, hash and authenticate to confirm each other's keys (ADR-042). The
 * expected values were computed apart from this code, with Python's hashlib and hmac, from the
 * construction written in [KeyConfirmation]. The keys are counting bytes, not keys of a device.
 */
class KeyConfirmationTest {
    private val crypto = JdkDeviceCrypto()
    private val account = "11111111-2222-4333-8444-555555555555"
    private val approverId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val newId = "01234567-89ab-4cde-8f01-23456789abcd"

    private fun counting(from: Int) = ByteArray(32) { (from + it).toByte() }

    private val approver = DeviceKeySet(approverId, counting(0), counting(32))
    private val newDevice = DeviceKeySet(newId, counting(64), counting(96))
    private val opening = ByteArray(32) { 7 }
    private val secret = ByteArray(32) { 9 }

    private fun sha256(bytes: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun theMessagesAreBuiltAsWritten() {
        val statement = KeyConfirmation.statement(account, newDevice, approverId)
        assertEquals(141, statement.size)
        assertEquals("ultima-device-key-signature-1", statement.copyOf(29).toString(Charsets.US_ASCII))
        assertEquals("fa51a74a22711cca0eb0654b7ab311c86b14e2bb382a6eb6b6cab877fd60f7c1", sha256(statement))
        assertEquals(
            "d30a7c82a3cea10f359fef6ba4bcc5eb90084d0479c8216eadf82992af656f17",
            Hex.encode(KeyConfirmation.commitment(opening, newDevice)),
        )
        assertEquals(
            "a159869d1ed574cc18d4baafdd323bc2388eeb3d02eead9f3e7cfcb05c9ebb80",
            Hex.encode(KeyConfirmation.newDeviceTag(crypto, secret, account, newDevice)),
        )
        assertEquals(
            "7e0d59f04b4139d4c4d9437fec770ead8a6390e589accd481a11d545c4dd70a1",
            Hex.encode(KeyConfirmation.approverTag(crypto, secret, account, approver, newDevice)),
        )
    }

    private fun DeviceKeySet.with(signing: ByteArray = signingKey, agreement: ByteArray = agreementKey, id: String = deviceId) =
        DeviceKeySet(id, signing, agreement)

    @Test
    fun aSignatureSpeaksForOneAccountOneDeviceAndBothKeysOnly() {
        val signer = crypto.newPrivateKey()
        val signerPublic = crypto.signingPublicKey(signer)
        val signature = crypto.sign(signer, KeyConfirmation.statement(account, newDevice, approverId))
        fun holds(statement: ByteArray) = crypto.verify(signerPublic, statement, signature)
        assertTrue(holds(KeyConfirmation.statement(account, newDevice, approverId)))
        // Another account, another device, either key swapped, another signer.
        assertFalse(holds(KeyConfirmation.statement("11111111-2222-4333-8444-555555555556", newDevice, approverId)))
        assertFalse(holds(KeyConfirmation.statement(account, newDevice.with(id = approverId), approverId)))
        assertFalse(holds(KeyConfirmation.statement(account, newDevice.with(signing = counting(1)), approverId)))
        assertFalse(holds(KeyConfirmation.statement(account, newDevice.with(agreement = counting(1)), approverId)))
        assertFalse(holds(KeyConfirmation.statement(account, newDevice.with(newDevice.agreementKey, newDevice.signingKey), approverId)))
        assertFalse(holds(KeyConfirmation.statement(account, newDevice, newId)))
        assertFalse(crypto.verify(crypto.signingPublicKey(crypto.newPrivateKey()), KeyConfirmation.statement(account, newDevice, approverId), signature))
    }

    @Test
    fun aCommitmentFitsOneOpeningAndOneSetOfKeys() {
        val value = KeyConfirmation.commitment(opening, newDevice)
        assertEquals(32, value.size)
        assertFalse(KeyConfirmation.same(value, KeyConfirmation.commitment(ByteArray(32) { 8 }, newDevice)))
        assertFalse(KeyConfirmation.same(value, KeyConfirmation.commitment(opening, newDevice.with(signing = counting(1)))))
        assertFalse(KeyConfirmation.same(value, KeyConfirmation.commitment(opening, newDevice.with(agreement = counting(1)))))
        assertFalse(KeyConfirmation.same(value, KeyConfirmation.commitment(opening, newDevice.with(id = approverId))))
        assertFailsWith<IllegalArgumentException> { KeyConfirmation.commitment(ByteArray(31), newDevice) }
    }

    @Test
    fun aLinkTagNeedsTheSecretAndFitsOneDirectionAndOneSetOfKeys() {
        val fromNew = KeyConfirmation.newDeviceTag(crypto, secret, account, newDevice)
        val fromApprover = KeyConfirmation.approverTag(crypto, secret, account, approver, newDevice)
        val other = ByteArray(32) { 10 }
        assertFalse(KeyConfirmation.same(fromNew, KeyConfirmation.newDeviceTag(crypto, other, account, newDevice)))
        assertFalse(KeyConfirmation.same(fromNew, KeyConfirmation.newDeviceTag(crypto, secret, account, newDevice.with(agreement = counting(1)))))
        assertFalse(KeyConfirmation.same(fromNew, KeyConfirmation.newDeviceTag(crypto, secret, approverId, newDevice)))
        assertFalse(KeyConfirmation.same(fromApprover, KeyConfirmation.approverTag(crypto, other, account, approver, newDevice)))
        assertFalse(KeyConfirmation.same(fromApprover, KeyConfirmation.approverTag(crypto, secret, account, approver.with(signing = counting(1)), newDevice)))
        assertFalse(KeyConfirmation.same(fromApprover, KeyConfirmation.approverTag(crypto, secret, account, approver, newDevice.with(signing = counting(1)))))
        // Neither direction's tag can be played back as the other's, also for a device naming itself.
        assertFalse(KeyConfirmation.same(fromApprover, KeyConfirmation.approverTag(crypto, secret, account, newDevice, approver)))
        assertFalse(KeyConfirmation.same(fromNew, fromApprover))
        assertFailsWith<IllegalArgumentException> { KeyConfirmation.newDeviceTag(crypto, ByteArray(16), account, newDevice) }
    }

    @Test
    fun malformedIdsAndKeysAreRefused() {
        assertNull(DeviceKeySet.parse(newId, "zz".repeat(32), Hex.encode(counting(0))))
        assertNull(DeviceKeySet.parse(newId, Hex.encode(counting(0)), Hex.encode(counting(0)).uppercase()))
        assertNull(DeviceKeySet.parse(newId, Hex.encode(counting(0)).dropLast(2), Hex.encode(counting(0))))
        assertNull(DeviceKeySet.parse("not-an-id", Hex.encode(counting(0)), Hex.encode(counting(0))))
        assertNull(DeviceKeySet.parse(newId.uppercase(), Hex.encode(counting(0)), Hex.encode(counting(0))))
        assertNotNull(DeviceKeySet.parse(newId, Hex.encode(counting(0)), Hex.encode(counting(0))))
        assertTrue(KeyConfirmation.same(byteArrayOf(1, 2), byteArrayOf(1, 2)))
        assertFalse(KeyConfirmation.same(byteArrayOf(1, 2), byteArrayOf(1, 3)))
        assertFalse(KeyConfirmation.same(byteArrayOf(1, 2), byteArrayOf(1)))
    }
}
