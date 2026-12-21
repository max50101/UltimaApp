package app.ultima.platform.desktop

import app.ultima.domain.ProjectRequest
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

class TerminalPreview internal constructor(
    val id: String,
    val bytes: ByteArray,
    internal val image: BufferedImage,
    val request: suspend (String) -> String,
)

/** A short OSC command replaces the PNG in scrollback. Coordinates are one-based terminal cells. */
internal data class PictureRef(val id: String, val size: Int, val cols: Int, val rows: Int, val x: Int, val y: Int) {
    fun marker() = "\u001b]1341;$TAG;$id;$size;$cols;$rows\u0007"

    companion object {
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

/** Kitty direct PNG transfers, one visible Codex preview per PTY. Never follow a file name
 * or shared-memory reference supplied by a terminal program. Only the reader calls filter. */
internal class TerminalPictures {
    private class Picture(val ref: PictureRef, val png: ByteArray, val number: String?)
    private class Transfer(val cols: Int, val rows: Int, val number: String?) {
        val bytes = ByteArrayOutputStream()
    }
    @Volatile private var current: Picture? = null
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
                if (fields["i"] != null && fields["i"] != current?.number) return null
                current = null
                return PictureRef.CLEAR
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
        if (!validPng(png)) return null
        val ref = PictureRef(UUID.randomUUID().toString(), png.size, pending.cols, pending.rows, 1, 1)
        current = Picture(ref, png, pending.number)
        return ref.marker()
    }

    fun request(query: String, save: (String, ByteArray) -> String): String {
        val parts = query.split(' ')
        val picture = requireNotNull(current)
        require(parts.getOrNull(1) == picture.ref.id)
        if (parts[0] == "preview-save" && parts.size == 2) return save(picture.ref.id, picture.png)
        require(parts[0] == "preview-read" && parts.size == 3)
        val offset = parts[2].toInt()
        require(offset in picture.png.indices)
        val end = minOf(picture.png.size, offset + PictureRef.BLOCK)
        return Base64.getEncoder().encodeToString(picture.png.copyOfRange(offset, end))
    }

    companion object {
        private fun validPng(bytes: ByteArray): Boolean {
            if (bytes.size !in 33..PictureRef.LIMIT) return false
            val data = ByteBuffer.wrap(bytes)
            if (data.long != 0x89504E470D0A1A0AuL.toLong() || data.int != 13 || data.int != 0x49484452) return false
            val width = data.int
            val height = data.int
            return width in 1..8192 && height in 1..8192 && width.toLong() * height <= 8_388_608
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
            require(validPng(bytes))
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
