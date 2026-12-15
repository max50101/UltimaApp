package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.SCREEN_SCROLL_LIMIT
import app.ultima.domain.ScreenInput
import app.ultima.domain.ScreenKey
import app.ultima.domain.TouchPhase
import app.ultima.presentation.EmulatorPaneState
import app.ultima.presentation.PaneScreen
import app.ultima.presentation.PaneLayout
import app.ultima.presentation.TerminalsIntent

/**
 * Draws the latest picture of an emulator's screen into the given space and reports the size of
 * each picture, which follows a rotated screen when the emulator's listed size does not.
 */
typealias EmulatorPicture = @Composable (PaneScreen, Modifier, onSize: (Int, Int) -> Unit) -> Unit

/**
 * A running Android emulator beside the terminal (ADR-039): one of this computer, or one another
 * device of the account offers, which may be view-only. Ordinary Compose
 * content: [picture] draws the latest picture of the screen and is supplied by the application,
 * which keeps picture decoding out of this module; everything else, including turning the pointer
 * and the keyboard into input, is here.
 */
@Composable
internal fun EmulatorPane(
    pane: EmulatorPaneState,
    onIntent: (TerminalsIntent) -> Unit,
    picture: EmulatorPicture,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier.softShadow(shape).testTag("emulator-pane"),
        color = MaterialTheme.colorScheme.surface,
        shape = shape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val shown = pane.shown
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (shown == null) "Android emulator" else "${shown.owner ?: "This computer"} · ${shown.title}",
                    Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (shown != null && !shown.control) ScreenBadge("View only")
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                itemVerticalAlignment = Alignment.CenterVertically,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                pane.inPane.filter { it != shown }.forEach { other ->
                    AppOutlinedButton(
                        onClick = { onIntent(TerminalsIntent.ChooseScreen(other.key)) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        // With emulators of other devices in the list, this computer's own is named too.
                        val whose = other.owner ?: "This computer".takeIf { pane.remote.isNotEmpty() }
                        Text("Show ${whose?.let { "$it: " }.orEmpty()}${other.title}")
                    }
                }
                // The emulator leaves the pane for a window of its own (ADR-040).
                if (shown != null)
                    AppOutlinedButton(
                        onClick = { onIntent(TerminalsIntent.DetachScreen(shown.key)) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        Text("Open in a window")
                    }
                AppOutlinedButton(
                    onClick = {
                        onIntent(
                            TerminalsIntent.ArrangePane(
                                if (pane.layout == PaneLayout.SIDE) PaneLayout.STACKED else PaneLayout.SIDE
                            )
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                ) {
                    Text(if (pane.layout == PaneLayout.SIDE) "Stack" else "Side by side")
                }
            }
            // Somebody else is looking at this computer's emulator right now.
            shown?.takeIf { it.owner == null }?.let { pane.watched[it.key] }?.takeIf { it.isNotEmpty() }?.let { names ->
                Text(
                    "Shown to ${names.joinToString()} now" + if (pane.control) ", which can control it." else ", view only.",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val tools = pane.tools
            when {
                shown != null ->
                    EmulatorScreen(
                        shown,
                        { onIntent(TerminalsIntent.ScreenEvent(it)) },
                        picture,
                        Modifier.weight(1f).fillMaxWidth(),
                    )
                pane.windows.isNotEmpty() && pane.inPane.isEmpty() ->
                    Text(
                        "Every emulator is in its own window. Choose “Back to the pane” in a window to show it here.",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                tools == null || (tools.available && pane.looking) ->
                    Text("Looking for Android emulators…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                !tools.available ->
                    Text(
                        tools.message,
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                else ->
                    Text(
                        "No Android emulator is running on this computer. Start one, for example " +
                            "in a terminal: emulator -avd <name>. A phone attached to the computer is never shown.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
            }
            if (shown?.application == true) {
                if (shown.control) Text("Click to type. Basic input depends on the application.", style = MaterialTheme.typography.bodySmall)
            } else if (shown != null)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Says once what the keyboard can do, since nothing else on the screen does.
                    Text(
                        if (shown.control) "Drag and scroll as on a phone. Click the screen to type: Latin letters, digits and signs only."
                        else "View only: ${shown.owner ?: "its computer"} does not let other devices control this emulator.",
                        Modifier.weight(1f).align(Alignment.CenterVertically),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    listOf("Back" to ScreenKey.BACK, "Home" to ScreenKey.HOME, "Recents" to ScreenKey.RECENTS)
                        .forEach { (name, key) ->
                            AppOutlinedButton(
                                onClick = { onIntent(TerminalsIntent.ScreenEvent(ScreenInput.Key(key))) },
                                enabled = shown.control,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Text(name)
                            }
                        }
                }
        }
    }
}

/**
 * What a window of one emulator shows (ADR-040): the picture at the emulator's shape, as large as
 * the window lets it be, the pane's keys and the window's own two buttons. The window itself
 * belongs to the application; [onEvent] is the input for this [screen], [top] whether the window
 * is kept above the others, and [onAttach] puts the emulator back into the pane.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EmulatorWindowContent(
    screen: PaneScreen,
    picture: EmulatorPicture,
    top: Boolean,
    onEvent: (ScreenInput) -> Unit,
    onTop: (Boolean) -> Unit,
    onAttach: () -> Unit,
) {
    TerminalTheme {
        Surface(Modifier.fillMaxSize().testTag("emulator-window"), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AppOutlinedButton(
                        onClick = { onTop(!top) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        Text(if (top) "Kept on top: stop" else "Keep on top")
                    }
                    AppOutlinedButton(
                        onClick = onAttach,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        Text("Back to the pane")
                    }
                    if (!screen.control) ScreenBadge("View only")
                }
                EmulatorScreen(screen, onEvent, picture, Modifier.weight(1f).fillMaxWidth())
                if (!screen.application) FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                            "Back" to ScreenKey.BACK,
                            "Home" to ScreenKey.HOME,
                            "Recents" to ScreenKey.RECENTS,
                            "Power" to ScreenKey.POWER,
                            "Volume −" to ScreenKey.VOLUME_DOWN,
                            "Volume +" to ScreenKey.VOLUME_UP,
                        )
                        .forEach { (name, key) ->
                            AppOutlinedButton(
                                onClick = { onEvent(ScreenInput.Key(key)) },
                                enabled = screen.control,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Text(name)
                            }
                        }
                }
            }
        }
    }
}

/**
 * The picture, kept at the emulator's shape, with the pointer and the keyboard turned into input.
 * Keys are taken only while the picture has the focus, which a ring shows, so typing never lands
 * in the wrong side of the split.
 */
@Composable
internal fun EmulatorScreen(
    screen: PaneScreen,
    onEvent: (ScreenInput) -> Unit,
    picture: EmulatorPicture,
    modifier: Modifier,
) {
    // The shape of the latest picture; the listed size stands in until one has arrived.
    var shape by remember(screen.key) { mutableStateOf(screen.width to screen.height) }
    // A view-only screen takes neither the pointer nor the keyboard, and so never the focus.
    val interactive = screen.control
    val send by rememberUpdatedState(onEvent)
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            Modifier.aspectRatio(shape.first.coerceAtLeast(1).toFloat() / shape.second.coerceAtLeast(1))
                .border(
                    2.dp,
                    if (focused) MaterialTheme.colorScheme.primary else Color.Transparent,
                    RoundedCornerShape(6.dp),
                )
                .padding(2.dp)
                .background(Color.Black)
                .testTag("emulator-screen")
                .semantics {
                    contentDescription =
                        "${screen.title} on ${screen.owner ?: "this computer"}${if (interactive) "" else ", view only"}. " +
                            "The picture cannot be described" +
                            if (interactive) "; Back, Home and Recents are buttons below." else "."
                }
                .focusRequester(focus)
                .onFocusChanged { focused = it.isFocused }
                .onKeyEvent { event ->
                    if (!interactive || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val input = keyInput(event.key, event.utf16CodePoint, event.isCtrlPressed || event.isAltPressed || event.isMetaPressed)
                    if (input != null) send(input)
                    input != null
                }
                .focusable(interactive)
                .pointerInput(screen.key, interactive) {
                    if (!interactive) return@pointerInput
                    awaitEachGesture {
                        fun fraction(value: Float, size: Int) = (value / size.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val down = awaitFirstDown()
                        focus.requestFocus()
                        var last = down.position
                        var told = down.uptimeMillis
                        send(ScreenInput.Touch(TouchPhase.DOWN, fraction(last.x, size.width), fraction(last.y, size.height)))
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                send(ScreenInput.Touch(TouchPhase.CANCEL, fraction(last.x, size.width), fraction(last.y, size.height)))
                                break
                            }
                            val moved = change.position != last
                            last = change.position
                            change.consume()
                            if (!change.pressed) {
                                send(ScreenInput.Touch(TouchPhase.UP, fraction(last.x, size.width), fraction(last.y, size.height)))
                                break
                            }
                            // The finger is followed as it moves, but not more often than the
                            // emulator can use: a position is replaced by the next one anyway.
                            if (moved && change.uptimeMillis - told >= MOVE_MILLIS) {
                                told = change.uptimeMillis
                                send(ScreenInput.Touch(TouchPhase.MOVE, fraction(last.x, size.width), fraction(last.y, size.height)))
                            }
                        }
                    }
                }
                // The wheel is passed on as a wheel, with where the pointer is.
                .pointerInput(screen.key, interactive) {
                    if (!interactive) return@pointerInput
                    awaitPointerEventScope {
                        // A wheel or a trackpad sends many small turns: they are added up and
                        // sent a few times a second, or the emulator would still be scrolling
                        // long after the hand has stopped.
                        var turnedX = 0f
                        var turnedY = 0f
                        var x = 0.5f
                        var y = 0.5f
                        var sent = 0L
                        fun flush(now: Long) {
                            if (turnedX == 0f && turnedY == 0f) return
                            send(
                                ScreenInput.Scroll(
                                    x, y,
                                    turnedX.coerceIn(-SCREEN_SCROLL_LIMIT, SCREEN_SCROLL_LIMIT),
                                    turnedY.coerceIn(-SCREEN_SCROLL_LIMIT, SCREEN_SCROLL_LIMIT),
                                )
                            )
                            turnedX = 0f
                            turnedY = 0f
                            sent = now
                        }
                        while (true) {
                            val waitingTurn = turnedX != 0f || turnedY != 0f
                            val event =
                                if (waitingTurn) withTimeoutOrNull(WHEEL_MILLIS) { awaitPointerEvent() } else awaitPointerEvent()
                            if (event == null) {
                                flush(sent + WHEEL_MILLIS)
                                continue
                            }
                            if (event.type != PointerEventType.Scroll) continue
                            val change = event.changes.firstOrNull() ?: continue
                            // Not while a button is down: that touch is a drag of its own.
                            if (change.pressed) continue
                            val turned = change.scrollDelta
                            if (turned.x == 0f && turned.y == 0f) continue
                            change.consume()
                            x = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            y = (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            turnedX += turned.x
                            turnedY += turned.y
                            if (change.uptimeMillis - sent >= WHEEL_MILLIS) flush(change.uptimeMillis)
                        }
                    }
                }
        ) {
            // Another emulator starts from an empty picture, never from the previous one's.
            androidx.compose.runtime.key(screen.key) {
                picture(screen, Modifier.fillMaxSize()) { width, height -> shape = width to height }
            }
        }
    }
}

/** At most this often is a moving finger's position passed on. */
private const val MOVE_MILLIS = 30L

/** At most this often is the wheel passed on. */
private const val WHEEL_MILLIS = 120L

/**
 * What a pressed key means for the emulator: one of the named keys, or the character it types.
 * Null for a key with Ctrl, Alt or Meta, which stays a shortcut of the application.
 */
internal fun keyInput(key: Key, codePoint: Int, modified: Boolean): ScreenInput? {
    if (modified) return null
    val named =
        when (key) {
            Key.Enter, Key.NumPadEnter -> ScreenKey.ENTER
            Key.Backspace -> ScreenKey.DELETE
            Key.Escape -> ScreenKey.BACK
            Key.DirectionUp -> ScreenKey.UP
            Key.DirectionDown -> ScreenKey.DOWN
            Key.DirectionLeft -> ScreenKey.LEFT
            Key.DirectionRight -> ScreenKey.RIGHT
            else -> null
        }
    if (named != null) return ScreenInput.Key(named)
    // Only what the emulator can type; anything else would be dropped on the way.
    return if (codePoint in 0x20..0x7E) ScreenInput.Text(codePoint.toChar().toString()) else null
}
