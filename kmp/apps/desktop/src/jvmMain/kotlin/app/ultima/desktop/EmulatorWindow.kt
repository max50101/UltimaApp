package app.ultima.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import java.awt.Frame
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

/** Native frames of one workspace, accessed only on the Swing event thread. */
internal class EmulatorWindows {
    private val frames = mutableMapOf<String, Frame>()

    fun register(key: String, frame: Frame) {
        frames[key] = frame
    }

    fun unregister(key: String, frame: Frame) {
        frames.remove(key, frame)
    }

    fun show(key: String) {
        val frame = frames[key] ?: return
        frame.extendedState = frame.extendedState and Frame.ICONIFIED.inv()
        frame.toFront()
        frame.requestFocus()
    }

    // Clicking the main window to detach another emulator can bury all the earlier ones.
    // Bring them forward together, leaving deliberately minimized windows alone.
    fun opened(key: String, frame: Frame) {
        if (frames[key] !== frame || frames.size < 2) return
        for (other in frames.values) {
            if (other !== frame && other.isShowing && other.extendedState and Frame.ICONIFIED == 0)
                other.toFront()
        }
        frame.toFront()
    }
}

/**
 * An emulator in a window of its own (ADR-040). The operating system moves and resizes it; the
 * close button dismisses the window. Only “Back to the pane” explicitly opens the pane.
 */
@Composable
internal fun EmulatorWindow(
    screen: PaneScreen,
    place: EmulatorWindowPlace,
    icon: Painter?,
    windows: EmulatorWindows,
    mainOverlay: Boolean,
    onBounds: (EmulatorWindowBounds) -> Unit,
    picture: EmulatorPicture,
    onEvent: (ScreenInput) -> Unit,
    onStop: () -> Unit,
    stopError: String?,
    onAttach: () -> Unit,
    onClose: () -> Unit,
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
        onCloseRequest = onClose,
        state = place.window,
        // Another device's emulator is named with its device.
        title = screen.owner?.let { "${screen.title} · $it" } ?: screen.title,
        icon = icon,
        alwaysOnTop = place.aboveMain(mainOverlay),
    ) {
        DisposableEffect(windows, screen.key, window) {
            val frame = window
            windows.register(screen.key, frame)
            onDispose { windows.unregister(screen.key, frame) }
        }
        LaunchedEffect(window) {
            if (!mainOverlay) windows.opened(screen.key, window)
        }
        SideEffect { window.minimumSize = Dimension(EMULATOR_WINDOW_MIN_WIDTH, EMULATOR_WINDOW_MIN_HEIGHT) }
        WorkspaceTheme {
            EmulatorWindowContent(screen, picture, place.top, onEvent, { place.top = it }, onAttach, onStop, stopError)
        }
    }
}

/** Restore placement when possible, otherwise start beside the main window. */
internal fun emulatorWindowPlace(
    screen: PaneScreen,
    main: WindowState,
    saved: EmulatorWindowBounds?,
    occupied: List<EmulatorWindowBounds>,
    keepRightClear: Boolean,
): EmulatorWindowPlace {
    val position = main.position
    val environment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val displays = environment.screenDevices.map { usableDisplay(it.defaultConfiguration) }
    val usable = displays.find { position.isSpecified && it.contains(position.x.value.toInt(), position.y.value.toInt()) }
        ?: usableDisplay(environment.defaultScreenDevice.defaultConfiguration)
    val preferred = saved ?: run {
        val (width, height) = emulatorWindowSize(screen.width, screen.height, usable.width, usable.height)
        val right = if (position.isSpecified) position.x.value.toInt() + main.size.width.value.toInt()
            else usable.x + usable.width - width
        EmulatorWindowBounds(
            // A maximized main window leaves no space on its right. Keep the second
            // emulator and its detach button accessible in the side pane.
            if (keepRightClear && right + width > usable.x + usable.width) usable.x
            else right.coerceAtMost(usable.x + usable.width - width),
            usable.y + (usable.height - height) / 2, width, height, false,
        )
    }
    val bounds = fitEmulatorWindow(preferred, displays, usable, occupied)
    return EmulatorWindowPlace(
        WindowState(position = WindowPosition(bounds.x.dp, bounds.y.dp), size = DpSize(bounds.width.dp, bounds.height.dp)),
        bounds.onTop,
    )
}

/** Prefer the screen containing most of the window, or the main window's display if it disappeared. */
internal fun fitEmulatorWindow(
    saved: EmulatorWindowBounds,
    displays: List<Rectangle>,
    fallback: Rectangle,
    occupied: List<EmulatorWindowBounds> = emptyList(),
): EmulatorWindowBounds {
    val frame = Rectangle(saved.x, saved.y, saved.width, saved.height)
    val display = displays.filter { it.intersects(frame) }
        .maxByOrNull { it.intersection(frame).let { part -> part.width.toLong() * part.height } }
        ?: fallback
    val width = saved.width.coerceAtLeast(EMULATOR_WINDOW_MIN_WIDTH).coerceAtMost(display.width)
    val height = saved.height.coerceAtLeast(EMULATOR_WINDOW_MIN_HEIGHT).coerceAtMost(display.height)
    val fitted = saved.copy(
        x = saved.x.coerceIn(display.x, display.x + display.width - width),
        y = saved.y.coerceIn(display.y, display.y + display.height - height),
        width = width,
        height = height,
    )
    val others = occupied.map { Rectangle(it.x, it.y, it.width, it.height) }.filter { display.intersects(it) }
    if (others.isEmpty()) return fitted

    // Clamping two staggered windows against the right edge used to stack them almost exactly.
    // Consider both sides of each sibling and the display edges, including negative monitor origins.
    val right = display.x + display.width - width
    val bottom = display.y + display.height - height
    val xs = mutableSetOf(fitted.x, display.x, right)
    val ys = mutableSetOf(fitted.y, display.y, bottom)
    for (other in others) {
        xs += (other.x - width).coerceIn(display.x, right)
        xs += (other.x + other.width).coerceIn(display.x, right)
        ys += (other.y - height).coerceIn(display.y, bottom)
        ys += (other.y + other.height).coerceIn(display.y, bottom)
    }
    val candidates = xs.flatMap { x -> ys.map { y -> Rectangle(x, y, width, height) } }
    val best = candidates.minWith(
        compareBy<Rectangle> { candidate ->
            others.sumOf { other ->
                val part = candidate.intersection(other)
                if (part.isEmpty) 0L else part.width.toLong() * part.height
            }
        }.thenBy { it.location.distance(fitted.x.toDouble(), fitted.y.toDouble()) }
    )
    return fitted.copy(x = best.x, y = best.y)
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
