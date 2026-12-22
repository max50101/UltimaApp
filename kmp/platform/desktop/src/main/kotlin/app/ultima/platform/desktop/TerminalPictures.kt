package app.ultima.platform.desktop

import app.ultima.domain.ProjectRequest
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

class TerminalPreview internal constructor(
    val id: String,
    val bytes: ByteArray,
    internal val image: BufferedImage,
    val request: suspend (String) -> String,
)

/** A short OSC command replaces the PNG in scrollback. Coordinates are one-based terminal cells. */
internal data class PictureRef(val id: String, val size: Int, val cols: Int, val rows: Int, val x: Int, val y: Int) {
    fun marker() = "\u001b]1341;$TAG;$id;$size;$cols;$rows\u0007"

    fun remove() = "\u001b]1341;$TAG;remove;$id\u0007"

    companion object {
        const val MAX_VISIBLE = 6
        const val TAG = "ultima-preview"
        const val CLEAR = "\u001b]1341;$TAG\u0007"
        const val LIMIT = 8 * 1024 * 1024
        const val BLOCK = 196608

        fun parse(args: List<String>, x: Int, y: Int): PictureRef? {
            if (args.size != 5 || args[0] != TAG || !ProjectRequest.uuid.matches(args[1])) return null
            val size = args[2].toIntOrNull() ?: return null
            val cols = args[3].toIntOrNull() ?: return null
            val rows = args[4].toIntOrNull() ?: return null
            if (size !in 1..LIMIT || cols !in 1..1000 || rows !in 1..500) return null
            return PictureRef(args[1], size, cols, rows, x, y)
        }
    }
}

/** Keep the same placements for live output and the first frame sent to a new viewer. */
internal class PictureLayout {
    val refs = MutableStateFlow<List<PictureRef>>(emptyList())

    fun command(args: List<String>, x: Int, y: Int) {
        if (args.firstOrNull() != PictureRef.TAG) return
        if (args.size == 1) return clear()
        if (args.size == 3 && args[1] == "remove") {
            refs.update { list -> list.filterNot { it.id == args[2] } }
            return
        }
        val ref = PictureRef.parse(args, x, y) ?: return
        refs.update { list ->
            (list.filterNot { it.id == ref.id || (it.x == x && it.y == y) } + ref).takeLast(PictureRef.MAX_VISIBLE)
        }
    }

    fun clear() { refs.value = emptyList() }
}

/** Kitty direct PNG transfers, bounded per PTY. Never follow a file name
 * or shared-memory reference supplied by a terminal program. Only the reader calls filter. */
internal class TerminalPictures {
    private data class Picture(
        val ref: PictureRef, val png: ByteArray, val number: String?, val pixels: Long, val placed: Boolean = true,
    )
    private class Transfer(val cols: Int, val rows: Int, val number: String?) {
        val bytes = ByteArrayOutputStream()
    }
    // One writer (PTY reader), immutable snapshots for concurrent encrypted block reads.
    @Volatile private var pictures = emptyList<Picture>()
    private var transfer: Transfer? = null
    private val packet = ByteArrayOutputStream()
    private var state = 0

    fun filter(input: ByteArray): ByteArray {
        if (state == 0 && !input.contains(27.toByte())) return input
        val out = ByteArrayOutputStream(input.size)
        for (byte in input) {
            val b = byte.toInt() and 255
            when (state) {
                0 -> if (b == 27) state = 1 else out.write(b)
                1 -> if (b == '_'.code) state = 2 else {
                    out.write(27)
                    if (b != 27) { out.write(b); state = 0 }
                }
                2 -> if (b == 'G'.code) state = 3 else {
                    out.write(27); out.write('_'.code); out.write(b)
                    state = 0
                }
                3 -> if (b == 27) state = 4 else if (packet.size() <= 4608) packet.write(b)
                4 -> {
                    if (b == '\\'.code && packet.size() <= 4608) {
                        val marker = accept(packet.toString(Charsets.US_ASCII))
                        if (marker != null) out.write(marker.toByteArray())
                    } else transfer = null
                    packet.reset()
                    state = 0
                }
            }
        }
        return out.toByteArray()
    }

    private fun accept(command: String): String? {
        val header = command.substringBefore(';')
        if (header.length > 256) { transfer = null; return null }
        val fields = header.split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
        if ("a" in fields) {
            transfer = null
            if (fields["a"] == "d") {
                val number = fields["i"]
                if (number != null) {
                    val removed = pictures.find { it.number == number } ?: return null
                    // Kitty d=i hides a placement. Codex reuses the stored PNG on scroll.
                    // Uppercase d=I also discards its bytes and permanently revokes the token.
                    pictures = if (fields["d"] == "i") {
                        pictures.map { if (it === removed) it.copy(placed = false) else it }
                    } else pictures - removed
                    return if (pictures.none { it.placed }) PictureRef.CLEAR else removed.ref.remove()
                }
                if (fields["d"] == "i" || fields["d"] == "I") return null
                pictures = emptyList()
                return PictureRef.CLEAR
            }
            if (fields["a"] == "p") {
                val number = fields["i"] ?: return null
                val stored = pictures.find { it.number == number } ?: return null
                val cols = fields.getOrDefault("c", stored.ref.cols.toString()).toIntOrNull() ?: return null
                val rows = fields.getOrDefault("r", stored.ref.rows.toString()).toIntOrNull() ?: return null
                if (cols !in 1..1000 || rows !in 1..500) return null
                val ref = stored.ref.copy(cols = cols, rows = rows)
                pictures = (pictures - stored) + stored.copy(ref = ref, placed = true)
                return ref.marker()
            }
            if (fields["a"] != "T" || fields["f"] != "100" || (fields["t"] ?: "d") != "d") return null
            val cols = fields["c"]?.toIntOrNull()?.takeIf { it in 1..1000 } ?: return null
            val rows = fields["r"]?.toIntOrNull()?.takeIf { it in 1..500 } ?: return null
            transfer = Transfer(cols, rows, fields["i"])
        }
        val pending = transfer ?: return null
        transfer = null
        val block = try {
            Base64.getDecoder().decode(command.substringAfter(';', ""))
        } catch (_: IllegalArgumentException) { return null }
        if (block.isEmpty() || pending.bytes.size() + block.size > PictureRef.LIMIT) return null
        pending.bytes.write(block)
        if (fields["m"] == "1") {
            transfer = pending
            return null
        }
        val png = pending.bytes.toByteArray()
        val pixels = pngPixels(png) ?: return null
        val ref = PictureRef(UUID.randomUUID().toString(), png.size, pending.cols, pending.rows, 1, 1)
        val before = pictures
        val kept = before.filterNot { pending.number != null && it.number == pending.number }.toMutableList()
        kept.add(Picture(ref, png, pending.number, pixels))
        // Bound both transferred bytes and the decoded footprint of simultaneous previews.
        while (kept.size > PictureRef.MAX_VISIBLE || kept.sumOf { it.png.size } > 2 * PictureRef.LIMIT ||
            kept.sumOf { it.pixels } > 16_777_216L) {
            kept.removeAt(kept.indexOfFirst { !it.placed }.coerceAtLeast(0))
        }
        pictures = kept
        return buildString {
            for (old in before) if (old !in kept) append(old.ref.remove())
            append(ref.marker())
        }
    }

    fun request(query: String, save: (String, ByteArray) -> String): String {
        val parts = query.split(' ')
        val picture = requireNotNull(pictures.find { it.placed && it.ref.id == parts.getOrNull(1) })
        if (parts[0] == "preview-save" && parts.size == 2) return save(picture.ref.id, picture.png)
        require(parts[0] == "preview-read" && parts.size == 3)
        val offset = parts[2].toInt()
        require(offset in picture.png.indices)
        val end = minOf(picture.png.size, offset + PictureRef.BLOCK)
        return Base64.getEncoder().encodeToString(picture.png.copyOfRange(offset, end))
    }

    companion object {
        private fun pngPixels(bytes: ByteArray): Long? {
            if (bytes.size !in 33..PictureRef.LIMIT) return null
            val data = ByteBuffer.wrap(bytes)
            if (data.long != 0x89504E470D0A1A0AuL.toLong() || data.int != 13 || data.int != 0x49484452) return null
            val width = data.int
            val height = data.int
            if (width !in 1..8192 || height !in 1..8192) return null
            return (width.toLong() * height).takeIf { it <= 8_388_608 }
        }

        suspend fun load(ref: PictureRef, fetch: suspend (String) -> String): Pair<ByteArray, BufferedImage> {
            val bytes = ByteArray(ref.size)
            var offset = 0
            while (offset < bytes.size) {
                val block = Base64.getDecoder().decode(fetch("preview-read ${ref.id} $offset"))
                require(block.size == minOf(PictureRef.BLOCK, bytes.size - offset))
                block.copyInto(bytes, offset)
                offset += block.size
            }
            requireNotNull(pngPixels(bytes))
            val image = MemoryCacheImageInputStream(bytes.inputStream()).use { stream ->
                val reader = ImageIO.getImageReadersByFormatName("png").next()
                try {
                    reader.input = stream
                    reader.read(0)
                } finally { reader.dispose() }
            }
            return bytes to image
        }
    }
}
