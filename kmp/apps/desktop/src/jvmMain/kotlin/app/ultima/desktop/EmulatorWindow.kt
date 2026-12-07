package app.ultima.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import app.ultima.domain.ScreenInput
import app.ultima.presentation.PaneScreen
import app.ultima.ui.EmulatorPicture
import app.ultima.ui.EmulatorWindowContent
import app.ultima.ui.WorkspaceTheme
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit

/**
 * Where one emulator's window is, how large, and whether it stays above the others (ADR-040).
 * Kept per screen key for as long as the application runs, so a window that is closed and
 * opened again comes back as it was.
 */
internal class EmulatorWindowPlace(val window: WindowState) {
    var top by mutableStateOf(false)
}

/**
 * An emulator in a window of its own (ADR-040). The operating system moves and resizes it; the
 * content is the shared one, and closing the window puts the emulator back into the pane.
 */
@Composable
internal fun EmulatorWindow(
    screen: PaneScreen,
    place: EmulatorWindowPlace,
    icon: Painter?,
    picture: EmulatorPicture,
    onEvent: (ScreenInput) -> Unit,
    onAttach: () -> Unit,
) {
    Window(
        onCloseRequest = onAttach,
        state = place.window,
        // Another device's emulator is named with its device.
        title = screen.owner?.let { "${screen.title} · $it" } ?: screen.title,
        icon = icon,
        alwaysOnTop = place.top,
    ) {
        SideEffect { window.minimumSize = Dimension(EMULATOR_WINDOW_MIN_WIDTH, EMULATOR_WINDOW_MIN_HEIGHT) }
        WorkspaceTheme {
            EmulatorWindowContent(screen, picture, place.top, onEvent, { place.top = it }, onAttach)
        }
    }
}

/**
 * The first place of a window: the emulator's shape at about four fifths of the usable height of
 * the display the main window is on, beside the main window where there is room. [index] moves
 * each further window a little, so two never open exactly on top of each other.
 */
internal fun firstEmulatorWindowPlace(screen: PaneScreen, main: WindowState, index: Int): EmulatorWindowPlace {
    val position = main.position
    val usable = usableDisplay(position)
    val (width, height) = emulatorWindowSize(screen.width, screen.height, usable.width, usable.height)
    val place =
        if (!position.isSpecified) WindowPosition.PlatformDefault
        else {
            val step = index * 32
            val right = position.x.value.toInt() + main.size.width.value.toInt()
            WindowPosition(
                (right + step).coerceAtMost(usable.x + usable.width - width).coerceAtLeast(usable.x).dp,
                (usable.y + (usable.height - height) / 2 + step).coerceAtMost(usable.y + usable.height - height).coerceAtLeast(usable.y).dp,
            )
        }
    return EmulatorWindowPlace(WindowState(position = place, size = DpSize(width.dp, height.dp)))
}

/** The part of a display windows may use, of the display [position] is on or else the main one. */
private fun usableDisplay(position: WindowPosition): Rectangle {
    val environment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    if (position.isSpecified) {
        val configuration =
            environment.screenDevices
                .map { it.defaultConfiguration }
                .find { it.bounds.contains(position.x.value.toInt(), position.y.value.toInt()) }
        if (configuration != null) {
            val bounds = configuration.bounds
            val insets = Toolkit.getDefaultToolkit().getScreenInsets(configuration)
            return Rectangle(
                bounds.x + insets.left,
                bounds.y + insets.top,
                bounds.width - insets.left - insets.right,
                bounds.height - insets.top - insets.bottom,
            )
        }
    }
    return environment.maximumWindowBounds
}

/**
 * The first size of an emulator's window for a screen of [screenWidth] by [screenHeight] on a
 * display with [usableWidth] by [usableHeight] to give: the window takes about four fifths of the
 * height, and the picture inside keeps the screen's shape. A wide screen is held to the width
 * there is instead.
 */
internal fun emulatorWindowSize(screenWidth: Int, screenHeight: Int, usableWidth: Int, usableHeight: Int): Pair<Int, Int> {
    val shape = screenWidth.coerceAtLeast(1).toFloat() / screenHeight.coerceAtLeast(1)
    val widest = (usableWidth * EMULATOR_WINDOW_SHARE).toInt()
    var height = (usableHeight * EMULATOR_WINDOW_SHARE).toInt()
    var width = ((height - EMULATOR_WINDOW_BUTTONS) * shape).toInt() + EMULATOR_WINDOW_EDGES
    if (width > widest) {
        width = widest
        height = ((width - EMULATOR_WINDOW_EDGES) / shape).toInt() + EMULATOR_WINDOW_BUTTONS
    }
    return width.coerceAtLeast(EMULATOR_WINDOW_MIN_WIDTH) to height.coerceAtLeast(EMULATOR_WINDOW_MIN_HEIGHT)
}

private const val EMULATOR_WINDOW_SHARE = 0.8f

/** About what the title bar, the two rows of buttons and the spaces take of the height. */
private const val EMULATOR_WINDOW_BUTTONS = 150

/** The spaces left and right of the picture. */
private const val EMULATOR_WINDOW_EDGES = 24

private const val EMULATOR_WINDOW_MIN_WIDTH = 300
private const val EMULATOR_WINDOW_MIN_HEIGHT = 360
