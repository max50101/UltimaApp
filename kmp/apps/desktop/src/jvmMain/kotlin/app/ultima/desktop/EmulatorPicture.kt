package app.ultima.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import app.ultima.domain.ScreenQuality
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
    /** False for an emulator of another device, which is shown as video or not at all. */
    val hasStills: Boolean = true,
    val hdVideo: Flow<ScreenVideoUnit> = video,
    val performanceVideo: Flow<ScreenVideoUnit> = video,
    val requestKeyFrame: () -> Unit,
)

/** What the pane shows of an emulator: its latest picture, and a word when there is something to say. */
internal class EmulatorView(val picture: ImageBitmap? = null, val note: String? = null)

/**
 * The emulator's screen as it changes (ADR-039), decoded off the UI thread. Video is shown when
 * the decoder is there and the emulator records; otherwise still pictures, about two a second,
 * where the emulator has them. While there is no picture, or the one shown is no longer the
 * current one, the pane says why instead of looking alive.
 */
@Composable
internal fun EmulatorPicture(
    source: EmulatorSource, modifier: Modifier, onSize: (Int, Int) -> Unit, allowHd: Boolean,
    appQuality: ScreenQuality? = null,
) {
    var large by remember { mutableStateOf(false) }
    var hd by remember(source) { mutableStateOf(false) }
    // A resize should not restart the encoder on every pointer movement.
    LaunchedEffect(allowHd, large, source) {
        if (allowHd) delay(600)
        hd = allowHd && large
    }
    val size by rememberUpdatedState(onSize)
    val view =
        produceState(EmulatorView(note = WAITING), source, appQuality, hd && appQuality == null) {
            emulatorViews(source, hd, appQuality).collect {
                it.picture?.let { picture -> size(picture.width, picture.height) }
                value = it
            }
        }
    // The pane names the emulator and gives the picture its shape; here it only fills that shape.
    Box(modifier.onSizeChanged { large = minOf(it.width, it.height) > 720 }, contentAlignment = Alignment.Center) {
        view.value.picture?.let {
            Image(it, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
        view.value.note?.let {
            Text(
                it,
                Modifier.background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 10.dp, vertical = 6.dp),
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private const val WAITING = "Waiting for the picture…"
private const val NO_DECODER = "Video cannot be shown on this computer: its video decoder did not load."
private const val UNREADABLE = "The video could not be read. Trying again…"

/** How long video may take to show its first picture before still pictures fill in. */
private const val VIDEO_START_MILLIS = 3_000L

/** After this many frames in a row that cannot be decoded, the decoder is given up and a new one started. */
private const val VIDEO_FAILURES = 5

/** How long before video is tried again after it could not be read. */
private const val VIDEO_RETRY_MILLIS = 3_000L

internal fun emulatorPictures(source: EmulatorSource): Flow<ImageBitmap> = emulatorViews(source).mapNotNull { it.picture }

internal fun emulatorViews(source: EmulatorSource, hd: Boolean = false, appQuality: ScreenQuality? = null): Flow<EmulatorView> =
    channelFlow {
            var last: ImageBitmap? = null
            suspend fun show(picture: ImageBitmap) {
                last = picture
                send(EmulatorView(picture))
            }
            suspend fun say(note: String) = send(EmulatorView(last, note))
            while (true) {
                val decoder = H264Decoder.open()
                if (decoder == null) {
                    // No decoder on this computer: the slower pictures where there are any.
                    if (!source.hasStills) return@channelFlow say(NO_DECODER)
                    stills(source.stills).collect { show(it) }
                    return@channelFlow
                }
                // Still pictures fill in while video has shown nothing, and stop at its first
                // picture; video that is merely late therefore still takes over.
                var filling: Job? =
                    if (source.hasStills)
                        launch {
                            delay(VIDEO_START_MILLIS)
                            stills(source.stills).collect { show(it) }
                        }
                    else null
                var failures = 0
                try {
                    // A short queue: a decoder that cannot keep up is told so by the source's own rule.
                    val video = when (appQuality) {
                        ScreenQuality.PERFORMANCE -> source.performanceVideo
                        ScreenQuality.BALANCED -> source.video
                        ScreenQuality.QUALITY -> source.hdVideo
                        null -> if (hd) source.hdVideo else source.video
                    }
                    video.buffer(if (appQuality == null) VIDEO_BUFFER else 1).takeWhile { unit ->
                        val picture = decoder.decode(unit.bytes)
                        if (picture == null) {
                            // Every later frame builds on this one, so only a key frame helps.
                            if (++failures < VIDEO_FAILURES) source.requestKeyFrame()
                        } else {
                            failures = 0
                            filling?.cancel()
                            filling = null
                            show(picture.toBitmap())
                        }
                        failures < VIDEO_FAILURES
                    }.collect {}
                } finally {
                    decoder.close()
                }
                filling?.cancel()
                // Video this decoder could not read. With still pictures those take over for
                // good; without them the picture shown is marked as stale and video is tried
                // again from the start, with a new decoder and so a new key frame.
                if (source.hasStills) {
                    stills(source.stills).collect { show(it) }
                    return@channelFlow
                }
                say(UNREADABLE)
                delay(VIDEO_RETRY_MILLIS)
            }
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
