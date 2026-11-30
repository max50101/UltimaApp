package app.ultima.desktop

import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EmulatorPictureTest {
    /** The emulator host writes pictures with the JDK; the pane reads them with Skia. */
    @Test
    fun aPictureWrittenByTheJdkIsReadForThePane() {
        val image = BufferedImage(576, 1280, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color.RED
            fillRect(0, 0, 576, 1280)
            dispose()
        }
        val jpeg = ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()

        val bitmap = org.jetbrains.skia.Image.makeFromEncoded(jpeg).use { it.toComposeImageBitmap() }
        assertEquals(576 to 1280, bitmap.width to bitmap.height)
        // What is not a picture fails in the way the pane expects and skips.
        assertFailsWith<RuntimeException> { org.jetbrains.skia.Image.makeFromEncoded(byteArrayOf(1, 2, 3)) }
    }
}
