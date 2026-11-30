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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull

/**
 * The latest picture of an emulator's screen (ADR-039), decoded off the UI thread. The screen is
 * read only while this is shown, because that is when [frames] is collected. A picture that
 * cannot be decoded is skipped and the last good one stays.
 */
@Composable
internal fun EmulatorPicture(frames: Flow<ScreenPicture>, modifier: Modifier, onSize: (Int, Int) -> Unit) {
    val size by rememberUpdatedState(onSize)
    val bitmap =
        produceState<ImageBitmap?>(null, frames) {
            frames
                .conflate()
                .mapNotNull { picture ->
                    try {
                        org.jetbrains.skia.Image.makeFromEncoded(picture.bytes).use { it.toComposeImageBitmap() }
                    } catch (_: RuntimeException) {
                        null
                    }
                }
                .flowOn(Dispatchers.Default)
                .collect {
                    size(it.width, it.height)
                    value = it
                }
        }
    // The pane names the emulator and gives the picture its shape; here it only fills that shape.
    bitmap.value?.let { Image(it, contentDescription = null, modifier, contentScale = ContentScale.FillBounds) }
}
