package app.ultima.platform.desktop

import app.ultima.domain.SyncFailure
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Chat attachments are pixel snapshots. Never send local paths, EXIF data or arbitrary URLs. */
object ChatImages {
    const val LIMIT = 4
    private const val MAX_BYTES = 384 * 1024
    private const val MAX_FILE = 24 * 1024 * 1024

    suspend fun fromFile(path: Path): ByteArray = withContext(Dispatchers.IO) {
        if (!Files.isRegularFile(path) || Files.size(path) > MAX_FILE)
            throw SyncFailure("Choose a PNG or JPEG up to 24 MB.")
        prepare(Files.newInputStream(path).use { it.readNBytes(MAX_FILE + 1) })
    }

    suspend fun prepare(bytes: ByteArray, maxBytes: Int = MAX_BYTES): ByteArray = withContext(Dispatchers.Default) {
        require(maxBytes in 1..MAX_BYTES)
        val original = read(bytes, 16384, 16_000_000)
        val initial = minOf(2048, maxOf(original.width, original.height))
        var edge = initial
        while (edge > 0) {
            val scale = edge.toDouble() / maxOf(original.width, original.height)
            val width = (original.width * scale).toInt().coerceAtLeast(1)
            val height = (original.height * scale).toInt().coerceAtLeast(1)
            fun encode(png: Boolean): ByteArray {
                val pixels = BufferedImage(width, height, if (png) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
                val g = pixels.createGraphics()
                try {
                    if (!png) {
                        g.color = Color.WHITE
                        g.fillRect(0, 0, width, height)
                    }
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g.drawImage(original, 0, 0, width, height, null)
                } finally { g.dispose() }
                val output = ByteArrayOutputStream()
                MemoryCacheImageOutputStream(output).use { check(ImageIO.write(pixels, if (png) "png" else "jpeg", it)) }
                return output.toByteArray()
            }
            if (edge == initial) {
                val png = encode(true)
                if (png.size <= maxBytes) return@withContext png
            }
            val jpeg = encode(false)
            if (jpeg.size <= maxBytes) return@withContext jpeg
            edge = edge * 3 / 4
        }
        throw SyncFailure("Image too large. Try a smaller screenshot.")
    }

    private fun read(bytes: ByteArray, edge: Int, pixels: Int): BufferedImage {
        require(bytes.size in 1..MAX_FILE)
        return MemoryCacheImageInputStream(bytes.inputStream()).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull()
                ?: throw SyncFailure("Choose a PNG or JPEG image.")
            try {
                if (reader.formatName.lowercase() !in setOf("png", "jpeg"))
                    throw SyncFailure("Choose a PNG or JPEG image.")
                reader.input = input
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width !in 1..edge || height !in 1..edge || width.toLong() * height > pixels)
                    throw SyncFailure("Image too large. Choose a smaller image.")
                reader.read(0)
            } finally { reader.dispose() }
        }
    }

    internal fun dataUrl(encoded: String): String {
        require(encoded.length in 1..MAX_BYTES * 4 / 3)
        val bytes = Base64.getDecoder().decode(encoded)
        read(bytes, 2048, 2048 * 2048)
        val type = if (bytes[0] == 0x89.toByte()) "png" else "jpeg"
        return "data:image/$type;base64,$encoded"
    }
}
