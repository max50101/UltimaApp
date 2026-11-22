package app.ultima.data

import app.ultima.domain.SyncFailure
import app.ultima.protocol.FILE_MAX_BYTES
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Only this component touches private snapshots/partials; user source/final files are never
 * deleted.
 */
internal class TransferFiles(directory: Path) {
    private val root =
        Files.createDirectories(
                directory,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
            .toRealPath()

    fun cache(nonce: String): Path {
        require(UUID.fromString(nonce).toString() == nonce)
        return root.resolve("$nonce.bin")
    }

    fun canonicalDestination(raw: String): Path {
        val path = Path.of(raw).toAbsolutePath().normalize()
        val parent = path.parent ?: throw SyncFailure("Choose a file destination.")
        val target = parent.toRealPath().resolve(path.fileName)
        if (
            target.startsWith(root) ||
                Regex("\\.ultima-[0-9a-f-]{36}\\.part").matches(target.fileName.toString())
        )
            throw SyncFailure("Choose a destination outside Ultima's private cache/staging names.")
        return target
    }

    fun staging(nonce: String, destination: String): Path {
        cache(nonce)
        val target = Path.of(destination)
        return target.parent.resolve(".ultima-$nonce.part")
    }

    private fun open(path: Path, write: Boolean = false, create: Boolean = false): FileChannel {
        val options = mutableSetOf<java.nio.file.OpenOption>(READ, LinkOption.NOFOLLOW_LINKS)
        if (write) options.add(WRITE)
        if (create) options.add(CREATE)
        return FileChannel.open(
            path,
            options,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
        )
    }

    fun source(raw: String): Pair<Path, BasicFileAttributes> {
        val path = Path.of(raw).toRealPath()
        val attrs =
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.size() !in 0..FILE_MAX_BYTES)
            throw SyncFailure("Choose a regular file up to 64 MiB.")
        return path to attrs
    }

    suspend fun snapshot(source: Path, attributes: BasicFileAttributes, nonce: String): String {
        open(source).use { input ->
            open(cache(nonce), true, true).use { output ->
                output.truncate(0)
                val buffer = ByteBuffer.allocate(65536)
                var size = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > attributes.size())
                        throw SyncFailure("Source changed while copying; choose it again.")
                    buffer.flip()
                    while (buffer.hasRemaining()) output.write(buffer)
                    buffer.clear()
                }
                if (size != attributes.size())
                    throw SyncFailure("Source changed while copying; choose it again.")
                output.force(true)
            }
        }
        val after =
            Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (
            after.size() != attributes.size() ||
                after.lastModifiedTime() != attributes.lastModifiedTime() ||
                after.fileKey() != attributes.fileKey()
        )
            throw SyncFailure("Source changed while copying; choose it again.")
        sync(root)
        return hash(cache(nonce), attributes.size())
    }

    fun read(nonce: String, offset: Long, count: Int, size: Long): ByteArray =
        open(cache(nonce)).use { channel ->
            if (channel.size() != size)
                throw SyncFailure(
                    "The private upload snapshot is missing or changed; cancel and choose the file again."
                )
            channel.position(offset)
            val buffer = ByteBuffer.allocate(count)
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0)
                throw SyncFailure("Upload snapshot is incomplete.")
            buffer.array()
        }

    fun write(nonce: String, offset: Long, bytes: ByteArray) {
        open(cache(nonce), true, true).use { channel ->
            if (channel.size() < offset)
                throw SyncFailure("Partial download changed; retry from the beginning.")
            channel.truncate(offset)
            channel.position(offset)
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        sync(root)
    }

    fun hash(path: Path, size: Long): String =
        open(path).use { channel ->
            if (channel.size() != size) throw SyncFailure("File size changed.")
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocate(65536)
            while (channel.read(buffer) >= 0) {
                buffer.flip()
                digest.update(buffer)
                buffer.clear()
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }

    suspend fun stage(nonce: String, destination: String, size: Long, sha: String): Path {
        val target = Path.of(destination)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (hash(target, size) == sha) return target
            throw SyncFailure("Destination already exists; choose another name.")
        }
        val partial = staging(nonce, destination)
        open(cache(nonce)).use { input ->
            open(partial, true, true).use { output ->
                output.truncate(0)
                val buffer = ByteBuffer.allocate(65536)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (input.read(buffer) < 0) break
                    buffer.flip()
                    while (buffer.hasRemaining()) output.write(buffer)
                    buffer.clear()
                }
                output.force(true)
            }
        }
        if (hash(partial, size) != sha) throw SyncFailure("Saved staging file failed its checksum.")
        return partial
    }

    fun publish(staged: Path, destination: String) {
        val target = Path.of(destination)
        if (staged != target)
            Files.move(staged, target) // Deliberately no REPLACE_EXISTING or automatic opening.
        sync(target.parent)
    }

    fun cleanupStaging(nonce: String, destination: String?) {
        if (destination != null) {
            val partial = staging(nonce, destination)
            Files.deleteIfExists(partial)
            if (Files.isDirectory(partial.parent)) sync(partial.parent)
        }
    }

    fun cleanup(nonce: String, destination: String?) {
        Files.deleteIfExists(cache(nonce))
        sync(root)
        cleanupStaging(nonce, destination)
    }

    private fun sync(directory: Path) {
        FileChannel.open(directory, READ).use { it.force(true) }
    }
}
