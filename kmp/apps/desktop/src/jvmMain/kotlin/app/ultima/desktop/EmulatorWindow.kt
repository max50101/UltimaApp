package app.ultima.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import app.ultima.domain.EmulatorWindowBounds
import app.ultima.domain.ScreenInput
import app.ultima.presentation.PaneScreen
import app.ultima.ui.EmulatorPicture
import app.ultima.ui.EmulatorWindowContent
import app.ultima.ui.WorkspaceTheme
import java.awt.Dimension
import java.awt.GraphicsConfiguration
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit

/** Minimized and maximized bounds must never replace the normal window rectangle. */
internal class EmulatorWindowPlace(val window: WindowState, onTop: Boolean = false) {
    var top by mutableStateOf(onTop)

    fun bounds(previous: EmulatorWindowBounds?): EmulatorWindowBounds? {
        val position = window.position
        if (window.isMinimized || window.placement != WindowPlacement.Floating || !position.isSpecified)
            return previous?.copy(onTop = top)
        return EmulatorWindowBounds(
            position.x.value.toInt(), position.y.value.toInt(),
            window.size.width.value.toInt(), window.size.height.value.toInt(), top,
        )
    }

    fun aboveMain(mainOverlay: Boolean) = top && !mainOverlay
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
    mainOverlay: Boolean,
    onBounds: (EmulatorWindowBounds) -> Unit,
    picture: EmulatorPicture,
    onEvent: (ScreenInput) -> Unit,
    onAttach: () -> Unit,
) {
    LaunchedEffect(place) {
        var last: EmulatorWindowBounds? = null
        snapshotFlow { place.bounds(last) }.collect { bounds ->
            if (bounds != null) {
                last = bounds
                onBounds(bounds)
            }
        }
    }
    Window(
        onCloseRequest = onAttach,
        state = place.window,
        // Another device's emulator is named with its device.
        title = screen.owner?.let { "${screen.title} · $it" } ?: screen.title,
        icon = icon,
        alwaysOnTop = place.aboveMain(mainOverlay),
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
internal fun emulatorWindowPlace(
    screen: PaneScreen,
    main: WindowState,
    index: Int,
    saved: EmulatorWindowBounds?,
): EmulatorWindowPlace {
    val position = main.position
    val environment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val displays = environment.screenDevices.map { usableDisplay(it.defaultConfiguration) }
    val usable = displays.find { position.isSpecified && it.contains(position.x.value.toInt(), position.y.value.toInt()) }
        ?: usableDisplay(environment.defaultScreenDevice.defaultConfiguration)
    if (saved != null) {
        val bounds = fitEmulatorWindow(saved, displays, usable)
        return EmulatorWindowPlace(
            WindowState(position = WindowPosition(bounds.x.dp, bounds.y.dp), size = DpSize(bounds.width.dp, bounds.height.dp)),
            bounds.onTop,
        )
    }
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

/** Prefer the screen containing most of the window, or the main window's display if it disappeared. */
internal fun fitEmulatorWindow(
    saved: EmulatorWindowBounds,
    displays: List<Rectangle>,
    fallback: Rectangle,
): EmulatorWindowBounds {
    val frame = Rectangle(saved.x, saved.y, saved.width, saved.height)
    val display = displays.filter { it.intersects(frame) }
        .maxByOrNull { it.intersection(frame).let { part -> part.width.toLong() * part.height } }
        ?: fallback
    val width = saved.width.coerceAtLeast(EMULATOR_WINDOW_MIN_WIDTH).coerceAtMost(display.width)
    val height = saved.height.coerceAtLeast(EMULATOR_WINDOW_MIN_HEIGHT).coerceAtMost(display.height)
    return saved.copy(
        x = saved.x.coerceIn(display.x, display.x + display.width - width),
        y = saved.y.coerceIn(display.y, display.y + display.height - height),
        width = width,
        height = height,
    )
}

private fun usableDisplay(configuration: GraphicsConfiguration): Rectangle {
    val bounds = configuration.bounds
    val insets = Toolkit.getDefaultToolkit().getScreenInsets(configuration)
    return Rectangle(
        bounds.x + insets.left,
        bounds.y + insets.top,
        bounds.width - insets.left - insets.right,
        bounds.height - insets.top - insets.bottom,
    )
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
