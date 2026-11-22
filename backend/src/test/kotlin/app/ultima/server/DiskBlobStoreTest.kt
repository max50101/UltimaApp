package app.ultima.server

import app.ultima.server.files.*
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.*

class DiskBlobStoreTest {
    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun partialTailAndFinalRenameRecoverIdempotently() {
        val root = Files.createTempDirectory("ultima-blobs-")
        try {
            val key = UUID.randomUUID().toString()
            val store = DiskBlobStore(root)
            val bytes = ByteArray(20000) { (it % 251).toByte() }
            store.append(
                key,
                0,
                ByteArray(19000) { 9 },
            ) // Uncommitted bytes after a simulated interrupted transaction.
            store.append(key, 0, bytes.copyOfRange(0, 500))
            assertEquals(500L, Files.size(root.resolve("$key.part")))
            assertTrue(store.matches(key, 0, bytes.copyOfRange(0, 500)))
            store.append(key, 500, bytes.copyOfRange(500, bytes.size))
            store.finish(key, bytes.size.toLong(), hash(bytes))
            DiskBlobStore(root).finish(key, bytes.size.toLong(), hash(bytes))
            assertContentEquals(bytes, store.read(key, 0, bytes.size, bytes.size.toLong()))
            assertTrue(store.read(key, bytes.size.toLong(), 1, bytes.size.toLong()).isEmpty())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun wrongHashDoesNotPublishAndNamesNeverResolveOutsideTheRoot() {
        val root = Files.createTempDirectory("ultima-blobs-")
        val outside = Files.createTempFile("ultima-outside-", ".txt")
        try {
            Files.writeString(outside, "Preserve")
            val store = DiskBlobStore(root)
            val key = UUID.randomUUID().toString()
            assertFailsWith<IllegalArgumentException> {
                store.append("../outside", 0, byteArrayOf(1))
            }
            Files.createSymbolicLink(root.resolve("$key.part"), outside)
            assertFailsWith<IOException> { store.append(key, 0, byteArrayOf(1)) }
            store.delete(key)
            assertEquals("Preserve", Files.readString(outside))
            store.append(key, 0, byteArrayOf(1))
            assertFailsWith<BlobIntegrityFailure> { store.finish(key, 1, hash(byteArrayOf(2))) }
            assertFalse(Files.exists(root.resolve("$key.blob")))
            val empty = UUID.randomUUID().toString()
            store.finish(empty, 0, hash(byteArrayOf()))
            assertTrue(store.read(empty, 0, 1, 0).isEmpty())
        } finally {
            root.toFile().deleteRecursively()
            Files.deleteIfExists(outside)
        }
    }
}
