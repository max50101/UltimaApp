package app.ultima.desktop

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import app.ultima.domain.ScreenPicture
import app.ultima.domain.ScreenVideoUnit
import app.ultima.platform.desktop.DecodedPicture
import app.ultima.platform.desktop.H264Decoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/** What the pane needs of one emulator's screen; each flow reads the screen only while collected. */
internal class EmulatorSource(
    val video: Flow<ScreenVideoUnit>,
    val stills: Flow<ScreenPicture>,
    val requestKeyFrame: () -> Unit,
)

/**
 * The emulator's screen as it changes (ADR-039), decoded off the UI thread. Video is shown when
 * the decoder is there and the emulator records; otherwise still pictures, about two a second.
 * A frame that cannot be decoded asks the source for a key frame and the last good picture stays.
 */
@Composable
internal fun EmulatorPicture(source: EmulatorSource, modifier: Modifier, onSize: (Int, Int) -> Unit) {
    val size by rememberUpdatedState(onSize)
    val bitmap =
        produceState<ImageBitmap?>(null, source) {
            emulatorPictures(source).collect {
                size(it.width, it.height)
                value = it
            }
        }
    // The pane names the emulator and gives the picture its shape; here it only fills that shape.
    bitmap.value?.let { Image(it, contentDescription = null, modifier, contentScale = ContentScale.FillBounds) }
}

/** How long video may take to show its first picture before still pictures fill in. */
private const val VIDEO_START_MILLIS = 3_000L

/** After this many frames in a row that cannot be decoded, video is given up for still pictures. */
private const val VIDEO_FAILURES = 5

internal fun emulatorPictures(source: EmulatorSource): Flow<ImageBitmap> =
    channelFlow {
            val decoder = H264Decoder.open()
            if (decoder != null) {
                // Still pictures fill in while video has shown nothing, and stop at its first
                // picture; video that is merely late therefore still takes over.
                var filling: Job? = launch {
                    delay(VIDEO_START_MILLIS)
                    stills(source.stills).collect { send(it) }
                }
                var failures = 0
                try {
                    // A short queue: a decoder that cannot keep up is told so by the source's own rule.
                    source.video.buffer(VIDEO_BUFFER).takeWhile { unit ->
                        val picture = decoder.decode(unit.bytes)
                        if (picture == null) {
                            // Every later frame builds on this one, so only a key frame helps.
                            if (++failures < VIDEO_FAILURES) source.requestKeyFrame()
                        } else {
                            failures = 0
                            filling?.cancel()
                            filling = null
                            send(picture.toBitmap())
                        }
                        failures < VIDEO_FAILURES
                    }.collect {}
                } finally {
                    decoder.close()
                }
                filling?.cancel()
            }
            // No decoder here, or video that this decoder cannot read: the slower pictures.
            stills(source.stills).collect { send(it) }
        }
        // Only the newest picture matters to the eye.
        .conflate()
        .flowOn(Dispatchers.Default)

private const val VIDEO_BUFFER = 4

private fun stills(pictures: Flow<ScreenPicture>): Flow<ImageBitmap> =
    pictures.conflate().mapNotNull { picture ->
        try {
            org.jetbrains.skia.Image.makeFromEncoded(picture.bytes).use { it.toComposeImageBitmap() }
        } catch (_: RuntimeException) {
            null
        }
    }

internal fun DecodedPicture.toBitmap(): ImageBitmap =
    org.jetbrains.skia.Image
        .makeRaster(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), bgra, width * 4)
        .use { it.toComposeImageBitmap() }
