package app.ultima.desktop

import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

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

    @Test
    fun aDecodedVideoPictureBecomesABitmapWithItsColoursInPlace() {
        // Blue, green, red, unused: one orange pixel row above one blue row.
        val bgra = ByteArray(4 * 2 * 2)
        for (x in 0 until 2) {
            bgra[x * 4] = 0; bgra[x * 4 + 1] = 128.toByte(); bgra[x * 4 + 2] = 255.toByte(); bgra[x * 4 + 3] = 255.toByte()
            bgra[8 + x * 4] = 255.toByte(); bgra[8 + x * 4 + 3] = 255.toByte()
        }
        val bitmap = app.ultima.platform.desktop.DecodedPicture(2, 2, bgra).toBitmap()
        assertEquals(2 to 2, bitmap.width to bitmap.height)
        val pixels = IntArray(4)
        bitmap.readPixels(pixels)
        assertEquals(listOf(0xFFFF8000.toInt(), 0xFFFF8000.toInt(), 0xFF0000FF.toInt(), 0xFF0000FF.toInt()), pixels.toList())
    }

    @Test
    fun withoutVideoThePaneShowsStillPictures() = kotlinx.coroutines.runBlocking {
        val image = BufferedImage(64, 128, BufferedImage.TYPE_INT_RGB)
        val jpeg = ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
        val still = app.ultima.domain.ScreenPicture(1, app.ultima.domain.ScreenPictureFormat.JPEG, 64, 128, jpeg)
        var asked = 0
        val source =
            EmulatorSource(
                // An emulator that records nothing, as one without the recording tool would.
                video = kotlinx.coroutines.flow.flow { kotlinx.coroutines.awaitCancellation() },
                stills = kotlinx.coroutines.flow.flowOf(still),
                requestKeyFrame = { asked++ },
            )
        val shown = withTimeout(20_000) { emulatorPictures(source).first() }
        assertEquals(64 to 128, shown.width to shown.height)
        assertEquals(0, asked)
        Unit
    }

    @Test
    fun videoThatCannotBeDecodedIsGivenUpForStillPicturesAfterAskingForKeyFrames() = kotlinx.coroutines.runBlocking {
        val image = BufferedImage(64, 128, BufferedImage.TYPE_INT_RGB)
        val jpeg = ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
        var asked = 0
        val source =
            EmulatorSource(
                // Frames no decoder can read, one after another.
                video = kotlinx.coroutines.flow.flow {
                    var n = 0L
                    while (true) {
                        emit(app.ultima.domain.ScreenVideoUnit(++n, false, ByteArray(200) { 9 }))
                        kotlinx.coroutines.delay(20)
                    }
                },
                stills = kotlinx.coroutines.flow.flowOf(
                    app.ultima.domain.ScreenPicture(1, app.ultima.domain.ScreenPictureFormat.JPEG, 64, 128, jpeg)
                ),
                requestKeyFrame = { asked++ },
            )
        // Well before the time still pictures would fill in by themselves.
        val shown = withTimeout(2_500) { emulatorPictures(source).first() }
        assertEquals(64 to 128, shown.width to shown.height)
        assertEquals(4, asked)
        Unit
    }

    @Test
    fun anEmulatorOfAnotherDeviceSaysWhyThereIsNoPictureAndTriesAgain() = kotlinx.coroutines.runBlocking {
        var asked = 0
        var collections = 0
        val source =
            EmulatorSource(
                // Frames no decoder can read, as long as anybody listens.
                video = kotlinx.coroutines.flow.flow {
                    collections++
                    var n = 0L
                    while (true) {
                        emit(app.ultima.domain.ScreenVideoUnit(++n, false, ByteArray(200) { 9 }))
                        kotlinx.coroutines.delay(20)
                    }
                },
                stills = kotlinx.coroutines.flow.emptyFlow(),
                requestKeyFrame = { asked++ },
                hasStills = false,
            )
        // No still pictures to fall back on: the pane is told, and video is begun again.
        val views = mutableListOf<EmulatorView>()
        val watching = launch { emulatorViews(source).collect { views += it } }
        withTimeout(20_000) { while (collections < 2) kotlinx.coroutines.delay(50) }
        watching.cancel()
        assertEquals("The video could not be read. Trying again…", views.first().note)
        assertTrue(views.all { it.picture == null })
        assertTrue(asked >= 4)
        Unit
    }
}
