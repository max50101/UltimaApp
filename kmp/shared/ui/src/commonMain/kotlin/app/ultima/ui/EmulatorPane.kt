package app.ultima.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import app.ultima.presentation.AvdCatalog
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.clip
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
import app.ultima.domain.ScreenQuality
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

@Composable
private fun AppQualityMenu(selected: ScreenQuality, choose: (ScreenQuality) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    fun label(mode: ScreenQuality) = when (mode) {
        ScreenQuality.PERFORMANCE -> "Performance"
        ScreenQuality.BALANCED -> "Balanced"
        ScreenQuality.QUALITY -> "Quality"
    }
    Box {
        AppOutlinedButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp)) {
            Text("${label(selected)} ▾")
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (mode in ScreenQuality.entries) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(label(mode))
                            Text(when (mode) {
                                ScreenQuality.PERFORMANCE -> "Use less bandwidth"
                                ScreenQuality.BALANCED -> "Adapt to the connection"
                                ScreenQuality.QUALITY -> "Sharper text and detail"
                            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    trailingIcon = { if (selected == mode) Text("✓") },
                    onClick = { expanded = false; choose(mode) },
                )
            }
        }
    }
}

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
    hosts: Map<String, String> = emptyMap(),
    viewingHost: String? = null,
) {
    val preferred = viewingHost?.takeIf { it in hosts }
    val empty = pane.items.isEmpty() && !pane.looking && pane.tools != null
    LaunchedEffect(empty, preferred) {
        if (empty && pane.catalog == null) onIntent(TerminalsIntent.ListAvds(preferred))
    }
    Surface(modifier.testTag("emulator-pane"), color = ShellSurface) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val shown = pane.shown
            var quality by remember(shown?.key) { mutableStateOf(ScreenQuality.BALANCED) }
            val catalog = pane.catalog
            if (catalog != null) {
                SavedEmulators(catalog, hosts, shown != null, onIntent)
                return@Column
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (shown != null && !shown.application) DeviceGlyph()
                Text(
                    if (shown == null) "Android emulator" else "${shown.owner ?: "This computer"} · ${shown.title}",
                    Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (shown != null && !shown.control) ScreenBadge("View only")
                TextButton(onClick = { onIntent(TerminalsIntent.ListAvds(preferred)) }) { Text("Saved devices") }
            }
            HorizontalDivider()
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
                if (shown?.application == true) AppQualityMenu(quality) { quality = it }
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
                        shown.copy(appQuality = quality),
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
                        "No Android emulator is running. Choose Saved devices to start one. A phone attached to the computer is never shown.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
            }
            if (shown?.application == true) {
                if (shown.control) Text("Click to type. Basic input depends on the application.", style = MaterialTheme.typography.bodySmall)
            } else if (shown != null) {
                DeviceNavigation(shown) { onIntent(TerminalsIntent.ScreenEvent(it)) }
                if (!shown.control) Text(
                    "View only: ${shown.owner ?: "its computer"} does not let other devices control this emulator.",
                    color = ShellMuted, style = MaterialTheme.typography.bodySmall,
                )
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
    onStop: () -> Unit,
    stopError: String? = null,
) {
    WorkspaceTheme {
        var quality by remember(screen.key) { mutableStateOf(ScreenQuality.BALANCED) }
        var confirmStop by remember(screen.key, screen.title) { mutableStateOf(false) }
        if (confirmStop && screen.control) StopEmulatorDialog(screen, { confirmStop = false }, onStop)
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
                    if (screen.application) AppQualityMenu(quality) { quality = it }
                    if (!screen.control) ScreenBadge("View only")
                }
                if (stopError != null) Text(stopError, color = MaterialTheme.colorScheme.error)
                EmulatorScreen(screen.copy(appQuality = quality), onEvent, picture, Modifier.weight(1f).fillMaxWidth())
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
                    if (screen.control) TextButton(onClick = { confirmStop = true }) {
                        Text("Stop emulator", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
fun StopEmulatorDialog(screen: PaneScreen, dismiss: () -> Unit, stop: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Stop ${screen.title}?") },
        text = { Text("This shuts down ${screen.key.substringAfterLast(':')} on ${screen.owner ?: "this computer"} for everyone. Unsaved work may be lost.") },
        confirmButton = {
            TextButton(onClick = { dismiss(); stop() }, modifier = Modifier.testTag("confirm-stop-emulator")) { Text("Stop emulator", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
fun DeviceNavigation(screen: PaneScreen, input: (ScreenInput) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        listOf("Back" to ScreenKey.BACK, "Home" to ScreenKey.HOME, "Recents" to ScreenKey.RECENTS)
            .forEach { (title, button) ->
                TextButton(enabled = screen.control, onClick = { input(ScreenInput.Key(button)) }) { Text(title) }
            }
    }
}

@Composable
internal fun DeviceGlyph() {
    val accent = ShellAccent
    Canvas(Modifier.padding(horizontal = 10.dp).size(12.dp, 20.dp)) {
        drawRoundRect(accent, cornerRadius = CornerRadius(3.dp.toPx()), style = Stroke(1.5.dp.toPx()))
        drawCircle(accent, 1.dp.toPx(), center.copy(y = size.height - 3.dp.toPx()))
    }
}

/**
 * The picture, kept at the emulator's shape, with the pointer and the keyboard turned into input.
 * Keys are taken only while the picture has the focus, which a ring shows, so typing never lands
 * in the wrong side of the split.
 */
@Composable
fun EmulatorScreen(
    screen: PaneScreen,
    onEvent: (ScreenInput) -> Unit,
    picture: EmulatorPicture,
    modifier: Modifier,
    framed: Boolean = false,
) {
    // The shape of the latest picture; the listed size stands in until one has arrived.
    var shape by remember(screen.key) { mutableStateOf(screen.width to screen.height) }
    // A view-only screen takes neither the pointer nor the keyboard, and so never the focus.
    val interactive = screen.control
    val send by rememberUpdatedState(onEvent)
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val frame = RoundedCornerShape(if (screen.application) 5.dp else if (framed) 32.dp else 18.dp)
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            Modifier.aspectRatio(shape.first.coerceAtLeast(1).toFloat() / shape.second.coerceAtLeast(1))
                .border(
                    if (framed && !focused) 1.dp else 2.dp,
                    if (focused) ShellAccent else if (framed) ShellMuted else MaterialTheme.colorScheme.outlineVariant,
                    frame,
                )
                .clip(frame)
                .background(Color.Black)
                .padding(if (framed) 6.dp else 2.dp)
                .clip(if (framed) RoundedCornerShape(26.dp) else frame)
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

@Composable
internal fun SavedEmulators(
    catalog: AvdCatalog,
    hosts: Map<String, String>,
    canReturn: Boolean,
    send: (TerminalsIntent) -> Unit,
) {
    val busy = catalog.loading || catalog.starting != null
    var choose by remember { mutableStateOf(false) }
    val host = catalog.hostId
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Saved devices", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (canReturn && !busy) TextButton(onClick = { send(TerminalsIntent.CloseAvds) }) { Text("Back") }
            TextButton(enabled = !busy, onClick = { send(TerminalsIntent.ListAvds(host)) }) { Text("Refresh") }
        }
        Box {
            FilledTonalButton(enabled = !busy, onClick = { choose = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Run on ${hosts[host] ?: "This computer"}   ▾")
            }
            DropdownMenu(expanded = choose, onDismissRequest = { choose = false }) {
                DropdownMenuItem(text = { Text("This computer") }, onClick = {
                    choose = false
                    send(TerminalsIntent.ListAvds(null))
                })
                hosts.forEach { (id, name) ->
                    DropdownMenuItem(text = { Text(name) }, onClick = {
                        choose = false
                        send(TerminalsIntent.ListAvds(id))
                    })
                }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val status = when {
            catalog.loading -> "Looking for saved Android devices…"
            catalog.starting != null -> "Starting ${catalog.starting}… The display opens when Android is ready."
            catalog.message != null -> catalog.message.orEmpty()
            catalog.ids.isEmpty() -> "No stopped virtual devices found on this computer."
            else -> "Start opens a window on the host. Choose ••• for headless mode."
        }
        Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = ShellMuted,
            style = MaterialTheme.typography.bodySmall)
        catalog.ids.forEach { id ->
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DeviceGlyph()
                Text(id, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { send(TerminalsIntent.StartAvd(host, id, false)) }) { Text("Start") }
                Box {
                    var more by remember(id, host) { mutableStateOf(false) }
                    IconButton(onClick = { more = true }, modifier = Modifier.semantics {
                        contentDescription = "Start options for $id"
                    }) { Text("•••") }
                    DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                        DropdownMenuItem(text = { Text("Start headless") }, onClick = {
                            more = false
                            send(TerminalsIntent.StartAvd(host, id, true))
                        })
                    }
                }
            }
        }
        if (!busy) Text("A phone attached to the computer is never shown.", color = ShellMuted,
            style = MaterialTheme.typography.bodySmall)
        if (hosts.isEmpty() && !busy) Text(
            "For remote starts, enable emulator sharing and Allow remote emulator starts in Privacy on the other computer.",
            color = ShellMuted, style = MaterialTheme.typography.bodySmall,
        )
    }
}
