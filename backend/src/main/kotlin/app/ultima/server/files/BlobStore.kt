package app.ultima.server.files

import java.io.IOException

/** Keys are opaque server-generated UUIDs. Display names never participate in paths. */
interface BlobStore {
    fun append(key: String, offset: Long, data: ByteArray)

    fun matches(key: String, offset: Long, data: ByteArray): Boolean

    fun finish(key: String, size: Long, sha256: String)

    fun read(key: String, offset: Long, count: Int, expectedSize: Long): ByteArray

    fun delete(key: String)
}

class BlobIntegrityFailure(message: String) : IOException(message)
