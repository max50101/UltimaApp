package app.ultima.platform.desktop

/** One frame cut out of an H.264 byte stream, with whether it can be decoded by itself. */
internal class H264Unit(val keyFrame: Boolean, val bytes: ByteArray)

/**
 * Cuts the H.264 byte stream an emulator records into frames (ADR-039). The stream is a run of
 * parts, each after the bytes 00 00 01; a frame is the picture parts that belong together and the
 * parameter parts in front of them.
 *
 * Where the last frame ends is only known when the next one begins, so [takeComplete] holds the
 * last frame back. When the recording goes quiet the caller takes it with [takeAll], because a
 * still screen sends nothing more and the picture would otherwise never be shown.
 */
internal class H264Units {
    private var buffer = ByteArray(64 * 1024)
    private var length = 0

    fun add(bytes: ByteArray, count: Int) {
        if (length + count > LIMIT) {
            // Not a stream this class understands; start over rather than grow without end.
            length = 0
            if (count > LIMIT) return
        }
        if (length + count > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, length + count))
        System.arraycopy(bytes, 0, buffer, length, count)
        length += count
    }

    /** Every frame that is certainly whole: all but the last one. */
    fun takeComplete(): List<H264Unit> = take(all = false)

    /** Everything held, the last frame included. */
    fun takeAll(): List<H264Unit> = take(all = true)

    private fun take(all: Boolean): List<H264Unit> {
        // Where each part starts, counted from its 00 00 01 (and the zero before it, if any).
        val starts = ArrayList<Int>()
        val kinds = ArrayList<Int>()
        val first = ArrayList<Boolean>()
        var at = 0
        while (at + 3 < length) {
            if (buffer[at].toInt() == 0 && buffer[at + 1].toInt() == 0 && buffer[at + 2].toInt() == 1) {
                val header = buffer[at + 3].toInt()
                starts += if (at > 0 && buffer[at - 1].toInt() == 0) at - 1 else at
                kinds += header and 0x1f
                // A picture part that begins at the first block of the picture begins a frame.
                first += at + 4 < length && (buffer[at + 4].toInt() and 0x80) != 0
                at += 3
            } else at++
        }
        if (starts.isEmpty()) {
            if (all) length = 0
            return emptyList()
        }
        // Frame borders: a frame that already has a picture part ends before a parameter part,
        // or before a picture part that begins a new picture.
        val borders = ArrayList<Int>()
        borders += 0
        var hasPicture = false
        for (index in starts.indices) {
            val picture = kinds[index] in 1..5
            val opens = !picture && kinds[index] in 6..9 || picture && first[index]
            if (hasPicture && opens) {
                borders += index
                hasPicture = false
            }
            if (picture) hasPicture = true
        }
        val frames = if (all) borders.size else borders.size - 1
        val units = ArrayList<H264Unit>(frames)
        for (frame in 0 until frames) {
            val from = starts[borders[frame]]
            val to = if (frame + 1 < borders.size) starts[borders[frame + 1]] else length
            val parts = borders[frame] until (if (frame + 1 < borders.size) borders[frame + 1] else starts.size)
            // Parameter parts alone are not a frame; they stay in front of the picture to come.
            if (parts.none { kinds[it] in 1..5 }) {
                if (frame + 1 == borders.size) {
                    // Held back even when everything is taken: the picture has not come yet.
                    val rest = length - from
                    System.arraycopy(buffer, from, buffer, 0, rest)
                    length = rest
                    return units
                }
                continue
            }
            units += H264Unit(parts.any { kinds[it] == 5 }, buffer.copyOfRange(from, to))
        }
        val kept = if (all) length else starts[borders.last()]
        System.arraycopy(buffer, kept, buffer, 0, length - kept)
        length -= kept
        return units
    }

    private companion object {
        /** Far above any frame of a phone screen. */
        const val LIMIT = 8 * 1024 * 1024
    }
}
