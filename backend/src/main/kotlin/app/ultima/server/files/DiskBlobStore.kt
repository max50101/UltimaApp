package app.ultima.server.files

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID

/** Durable chunk writes precede SQL offset commits; finalization can be retried after rename. */
class DiskBlobStore(directory: Path) : BlobStore {
    private val root =
        Files.createDirectories(
                directory,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
            .toRealPath()

    private fun path(key: String, ready: Boolean): Path {
        require(UUID.fromString(key).toString() == key)
        return root.resolve(key + if (ready) ".blob" else ".part")
    }

    private fun open(path: Path, write: Boolean, create: Boolean = false): FileChannel {
        val options = mutableSetOf<java.nio.file.OpenOption>(READ, LinkOption.NOFOLLOW_LINKS)
        if (write) options.add(WRITE)
        if (create) options.add(CREATE)
        return FileChannel.open(
            path,
            options,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
        )
    }

    override fun append(key: String, offset: Long, data: ByteArray) {
        if (Files.exists(path(key, true), LinkOption.NOFOLLOW_LINKS))
            throw BlobIntegrityFailure("Final blob already exists")
        open(path(key, false), true, true).use { channel ->
            if (channel.size() < offset)
                throw BlobIntegrityFailure("Partial blob is shorter than its committed offset")
            channel.truncate(offset)
            channel.position(offset)
            val buffer = ByteBuffer.wrap(data)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        // Persist a newly created .part entry before its SQL offset can advance, including retries.
        syncDirectory()
    }

    override fun matches(key: String, offset: Long, data: ByteArray): Boolean =
        open(path(key, false), false).use { channel ->
            if (channel.size() < offset + data.size) return@use false
            channel.position(offset)
            val buffer = ByteBuffer.allocate(data.size)
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return@use false
            buffer.array().contentEquals(data)
        }

    override fun finish(key: String, size: Long, sha256: String) {
        val ready = path(key, true)
        val partial = path(key, false)
        val present = if (Files.exists(ready, LinkOption.NOFOLLOW_LINKS)) ready else partial
        if (size == 0L && present == partial && !Files.exists(partial, LinkOption.NOFOLLOW_LINKS))
            open(partial, true, true).use { it.force(true) }
        open(present, false).use { channel ->
            if (channel.size() != size)
                throw BlobIntegrityFailure("File size differs from declared size")
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocate(65536)
            while (channel.read(buffer) >= 0) {
                buffer.flip()
                digest.update(buffer)
                buffer.clear()
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != sha256) throw BlobIntegrityFailure("SHA-256 mismatch")
        }
        if (present == partial) {
            try {
                Files.move(partial, ready, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(partial, ready)
            }
        }
        // Also sync on retry: a prior rename may have succeeded before directory sync failed.
        syncDirectory()
    }

    override fun read(key: String, offset: Long, count: Int, expectedSize: Long): ByteArray =
        open(path(key, true), false).use { channel ->
            if (channel.size() != expectedSize)
                throw BlobIntegrityFailure("Final blob size changed")
            val buffer = ByteBuffer.allocate(minOf(count.toLong(), expectedSize - offset).toInt())
            channel.position(offset)
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0)
                throw BlobIntegrityFailure("Unexpected end of blob")
            buffer.array()
        }

    override fun delete(key: String) {
        Files.deleteIfExists(path(key, false))
        Files.deleteIfExists(path(key, true))
        // SQL may release the reservation only after deletion is durable.
        syncDirectory()
    }

    private fun syncDirectory() {
        FileChannel.open(root, READ).use { it.force(true) }
    }
}
