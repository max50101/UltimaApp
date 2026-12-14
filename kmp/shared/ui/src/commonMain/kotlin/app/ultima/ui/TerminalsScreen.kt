package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.RelayState
import app.ultima.domain.SCREEN_PANE_SHARE_MAX
import app.ultima.domain.SCREEN_PANE_SHARE_MIN
import app.ultima.domain.RemoteStarter
import app.ultima.domain.RemoteTerminal
import app.ultima.domain.TERMINAL_SESSION_LIMIT
import app.ultima.domain.TERMINAL_TITLE_LIMIT
import app.ultima.domain.TerminalSession
import app.ultima.presentation.PaneLayout
import app.ultima.presentation.TerminalsIntent
import app.ultima.presentation.TerminalsState
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Local shell sessions and the ones other devices share. The screen is kept to one row of controls
 * and, only when there is something to say, one status line, so the terminal gets the space. One
 * terminal is shown at a time and nothing here scrolls, because the terminal is a native widget
 * that other content cannot be drawn over. [surface] is supplied by the application, which keeps
 * this module free of the widget toolkit.
 *
 * The emulator pane (ADR-039) takes its own part of the space beside or below the terminal and
 * never overlaps it; in a narrow window the two take turns instead. [emulatorPicture] draws the
 * latest picture of an emulator and is supplied by the application as well.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalsScreen(
    state: TerminalsState,
    onIntent: (TerminalsIntent) -> Unit,
    surface: @Composable (TerminalSession, Modifier) -> Unit,
    remoteSurface: @Composable (RemoteTerminal, Modifier) -> Unit = { _, _ -> },
    emulatorPicture: EmulatorPicture = { _, _, _ -> },
) {
    ScreenSurface {
        var prompt by remember(state.sharing.starters) { mutableStateOf<RemoteStarter?>(null) }
        prompt?.let { target ->
            StartPasswordDialog(target, onDismiss = { prompt = null }) { password ->
                prompt = null
                onIntent(TerminalsIntent.StartRemote(target.deviceId, password))
            }
        }
        val viewing = state.viewing
        val current = state.sessions.find { it.id == state.selected }.takeIf { viewing == null }
        // A second click on a tab soon after the first starts renaming it.
        var renaming by remember { mutableStateOf<String?>(null) }
        var lastClick by remember { mutableStateOf<Pair<String, TimeMark>?>(null) }
        Column(
            Modifier.fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("terminals-screen"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    state.sessions.forEach { session ->
                        if (session.id == renaming)
                            TerminalNameField(session.title) { name ->
                                renaming = null
                                if (name != null) onIntent(TerminalsIntent.Rename(session.id, name))
                            }
                        else
                            FilterChip(
                                selected = session == current,
                                onClick = {
                                    val last = lastClick
                                    if (last?.first == session.id && last.second.elapsedNow() < 500.milliseconds)
                                        renaming = session.id
                                    else onIntent(TerminalsIntent.Select(session.id))
                                    lastClick = session.id to TimeSource.Monotonic.markNow()
                                },
                                label = {
                                    val title = session.title.shortened()
                                    val origin = state.sharing.startedFrom[session.id]
                                    val label = when {
                                        !session.running -> "$title (ended)"
                                        session.id in state.sharing.shares -> "$title · shared"
                                        else -> title
                                    }
                                    Text(if (origin == null) label else "$label · started from ${origin.shortened()}")
                                },
                                modifier =
                                    Modifier.semantics {
                                        role = Role.Tab
                                        stateDescription = "Click twice to rename"
                                    },
                            )
                    }
                    state.sharing.remote.forEach { remote ->
                        FilterChip(
                            selected = remote == viewing,
                            onClick = {
                                onIntent(TerminalsIntent.View(remote.sourceDeviceId, remote.id))
                            },
                            label = { Text("${remote.sourceName}: ${remote.title.shortened()}") },
                            modifier = Modifier.semantics { role = Role.Tab },
                        )
                    }
                    AppButton(
                        onClick = { onIntent(TerminalsIntent.New) },
                        enabled = !state.busy && state.canStart,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text("New terminal")
                    }
                    state.sharing.starters.forEach { target ->
                        AppOutlinedButton(
                            onClick = {
                                if (target.password) prompt = target
                                else onIntent(TerminalsIntent.StartRemote(target.deviceId))
                            },
                            enabled = !state.busy && state.sharing.relay == RelayState.ONLINE,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                        ) {
                            Text("New terminal on ${target.name.shortened()}")
                        }
                    }
                }
                if (state.pane.offered)
                    FilterChip(
                        selected = state.pane.open,
                        onClick = { onIntent(TerminalsIntent.Pane(!state.pane.open)) },
                        label = { Text("Emulator") },
                        modifier =
                            Modifier.testTag("emulator-toggle").semantics {
                                contentDescription = "Show an Android emulator of this computer beside the terminal"
                            },
                    )
                // The design's state label of a session tile, kept in the one row of controls.
                when {
                    viewing?.input == true -> ScreenBadge("You can type", BadgeTone.AMBER)
                    viewing != null -> ScreenBadge("View only")
                    current == null -> Unit
                    !current.running -> ScreenBadge("Ended")
                    state.sharing.shares[current.id]?.typing == true -> ScreenBadge("Typing allowed", BadgeTone.AMBER)
                    current.id in state.sharing.shares -> ScreenBadge("Shared", BadgeTone.GREEN)
                    else -> ScreenBadge("Private")
                }
                if (current != null) {
                    if (current.running) {
                        val shared = current.id in state.sharing.shares
                        // Always enabled: when sharing is not possible the reason is shown below.
                        FilledTonalIconToggleButton(
                            checked = shared,
                            onCheckedChange = { onIntent(TerminalsIntent.Share(current.id, it)) },
                            enabled = !state.busy,
                            modifier =
                                Modifier.size(34.dp).semantics {
                                    contentDescription = "Show ${current.title} on my devices"
                                },
                        ) {
                            TerminalControlIcon(ControlIcon.SHARE, LocalContentColor.current)
                        }
                        // Shown only while shared: typing needs a share, and starts off.
                        state.sharing.shares[current.id]?.let { share ->
                            FilledTonalIconToggleButton(
                                checked = share.typing,
                                onCheckedChange = { onIntent(TerminalsIntent.AllowTyping(current.id, it)) },
                                enabled = !state.busy,
                                modifier =
                                    Modifier.size(34.dp).testTag("terminal-allow-typing").semantics {
                                        contentDescription = "Allow typing into ${current.title} from my devices"
                                    },
                            ) {
                                TerminalControlIcon(ControlIcon.KEYBOARD, LocalContentColor.current)
                            }
                        }
                    }
                    IconButton(
                        onClick = { onIntent(TerminalsIntent.Close(current.id)) },
                        enabled = !state.busy,
                        modifier =
                            Modifier.size(34.dp).semantics {
                                contentDescription = "Close ${current.title}"
                            },
                    ) {
                        TerminalControlIcon(ControlIcon.CLOSE, LocalContentColor.current)
                    }
                }
            }
            state.error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            TerminalStatusLine(state, current, onIntent)
            // Shown whichever terminal is open and whether or not the pane is: somebody else
            // looking at this computer's emulator is never something to find out later.
            if (state.pane.watched.isNotEmpty())
                Text(
                    "An Android emulator of this computer is shown to " +
                        state.pane.watched.values.flatten().distinct().joinToString() +
                        (if (state.pane.control) ", which can control it." else ", view only.") +
                        " Switch it off in Settings, Features.",
                    Modifier.testTag("emulator-watched").semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            val terminal: @Composable (Modifier) -> Unit = { modifier ->
                // Keep the native terminal widget out of the password dialog's focus path.
                if (prompt != null) Box(modifier)
                else if (viewing != null)
                    TerminalFrame(modifier) {
                        androidx.compose.runtime.key(viewing.sourceDeviceId, viewing.id) {
                            remoteSurface(viewing, Modifier.fillMaxSize().padding(1.dp))
                        }
                    }
                else if (current == null)
                    Text(
                        "No terminal is open. Start one with New terminal.",
                        modifier,
                        color = WorkspaceStyle.muted,
                    )
                else
                    TerminalFrame(modifier) {
                        androidx.compose.runtime.key(current.id) {
                            surface(current, Modifier.fillMaxSize().padding(1.dp))
                        }
                    }
            }
            // Kept outside the branches below, so a change of layout does not reset them.
            // Follows the remembered border; while it is dragged the pointer decides.
            var share by remember(state.pane.share) { mutableStateOf(state.pane.share) }
            val keepShare = { onIntent(TerminalsIntent.ResizePane(share)) }
            var showEmulator by remember { mutableStateOf(true) }
            LaunchedEffect(viewing?.sourceDeviceId, viewing?.id) {
                if (viewing != null) showEmulator = false
            }
            if (!state.pane.open) terminal(Modifier.fillMaxWidth().weight(1f))
            else
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                    val emulator: @Composable (Modifier) -> Unit = { modifier ->
                        EmulatorPane(state.pane, onIntent, emulatorPicture, modifier)
                    }
                    // Too narrow for two: one at a time, chosen by two tabs.
                    if (maxWidth < 620.dp) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("Terminal" to false, "Emulator screen" to true).forEach { (name, value) ->
                                    FilterChip(
                                        selected = showEmulator == value,
                                        onClick = { showEmulator = value },
                                        label = { Text(name) },
                                        modifier = Modifier.semantics { role = Role.Tab },
                                    )
                                }
                            }
                            if (showEmulator) emulator(Modifier.fillMaxWidth().weight(1f))
                            else terminal(Modifier.fillMaxWidth().weight(1f))
                        }
                    } else {
                        if (state.pane.layout == PaneLayout.SIDE) {
                            val total = constraints.maxWidth.coerceAtLeast(1)
                            Row(Modifier.fillMaxSize()) {
                                terminal(Modifier.fillMaxHeight().weight(share))
                                SplitDivider(vertical = true, keepShare) { share = (share + it / total).coerceIn(SCREEN_PANE_SHARE_MIN, SCREEN_PANE_SHARE_MAX) }
                                emulator(Modifier.fillMaxHeight().weight(1f - share))
                            }
                        } else {
                            val total = constraints.maxHeight.coerceAtLeast(1)
                            Column(Modifier.fillMaxSize()) {
                                terminal(Modifier.fillMaxWidth().weight(share))
                                SplitDivider(vertical = false, keepShare) { share = (share + it / total).coerceIn(SCREEN_PANE_SHARE_MIN, SCREEN_PANE_SHARE_MAX) }
                                emulator(Modifier.fillMaxWidth().weight(1f - share))
                            }
                        }
                    }
                }
        }
    }
}

/** The bar between the two parts of the split; dragging it moves the border. */
@Composable
private fun SplitDivider(vertical: Boolean, onDone: () -> Unit, onDrag: (Float) -> Unit) {
    val drag by rememberUpdatedState(onDrag)
    val done by rememberUpdatedState(onDone)
    Box(
        (if (vertical) Modifier.fillMaxHeight().width(12.dp) else Modifier.fillMaxWidth().height(12.dp))
            .testTag("split-divider")
            .semantics { contentDescription = "Border between the terminal and the emulator. Drag to move it." }
            .pointerInput(vertical) {
                detectDragGestures(onDragEnd = { done() }) { change, amount ->
                    change.consume()
                    drag(if (vertical) amount.x else amount.y)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            (if (vertical) Modifier.width(3.dp).height(36.dp) else Modifier.height(3.dp).width(36.dp))
                .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp))
        )
    }
}

/** Local composition state only. The value is discarded on dismissal or submission. */
@Composable
internal fun StartPasswordDialog(
    target: RemoteStarter?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var password by remember(target) { mutableStateOf("") }
    val valid = password.isNotBlank() && password.length <= 256
    val submit = {
        if (valid) {
            onSubmit(password)
            password = ""
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (target == null) "Set remote start password" else "New terminal on ${target.name.shortened()}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (target == null) {
                    Text("Use a unique password. Each remote start will require it. This computer stores a verifier in its system key store.")
                } else {
                    Text("Check the device ID before entering the password set on that computer.")
                    Text(target.deviceId, style = MaterialTheme.typography.labelMedium)
                }
                val focus = remember { FocusRequester() }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    label = { Text("Remote start password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    isError = password.length > 256,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("start-password"),
                )
                if (password.length > 256) Text("Use at most 256 characters.")
                LaunchedEffect(focus) { focus.requestFocus() }
            }
        },
        confirmButton = {
            AppButton(onClick = submit, enabled = valid) {
                Text(if (target == null) "Set password" else "Start terminal")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun String.shortened() = if (length > 30) take(29) + "…" else this

/**
 * Edits a tab name in place. Enter keeps it, Escape or clicking elsewhere leaves it unchanged, and
 * an empty name returns to the title the shell sets. [done] receives null when nothing changes.
 */
@Composable
private fun TerminalNameField(title: String, done: (String?) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(title, TextRange(0, title.length))) }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
    ) {
        BasicTextField(
            value,
            { if (it.text.length <= TERMINAL_TITLE_LIMIT) value = it },
            Modifier.width(220.dp)
                .padding(horizontal = 10.dp, vertical = 7.dp)
                .focusRequester(focus)
                .onFocusChanged {
                    if (it.isFocused) focused = true else if (focused) done(null)
                }
                .onPreviewKeyEvent {
                    if (it.key == Key.Escape) {
                        done(null)
                        true
                    } else false
                }
                .semantics { contentDescription = "Terminal name" },
            singleLine = true,
            textStyle = MaterialTheme.typography.labelLarge.copy(color = WorkspaceStyle.ink),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { done(value.text) }),
        )
    }
}

@Composable
private fun TerminalFrame(modifier: Modifier, content: @Composable () -> Unit) {
    // The design's session tile: a white rounded card around the dark screen. The terminal is a
    // native rectangle, so the margin is what keeps its corners inside the rounded card.
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier.softShadow(shape),
        color = MaterialTheme.colorScheme.surface,
        shape = shape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Box(Modifier.padding(6.dp)) { content() }
    }
}

private enum class ControlIcon { SHARE, KEYBOARD, CLOSE }

/**
 * Stroke icons: a screen sending out (share), a keyboard (allow typing) and a cross (close). Names
 * come from the button.
 */
@Composable
private fun TerminalControlIcon(icon: ControlIcon, color: Color) {
    Canvas(Modifier.size(18.dp).clearAndSetSemantics {}) {
        val unit = size.width / 18f
        fun line(x: Float, y: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(x * unit, y * unit), Offset(x2 * unit, y2 * unit), 1.6f * unit, StrokeCap.Round)
        when (icon) {
            ControlIcon.SHARE -> {
                drawRect(color, Offset(2f * unit, 6f * unit), Size(10f * unit, 8f * unit), style = Stroke(1.6f * unit))
                line(9f, 9f, 16f, 2f)
                line(11.5f, 2f, 16f, 2f)
                line(16f, 2f, 16f, 6.5f)
            }
            ControlIcon.KEYBOARD -> {
                drawRect(color, Offset(1.5f * unit, 4.5f * unit), Size(15f * unit, 9f * unit), style = Stroke(1.6f * unit))
                listOf(4.5f, 7.5f, 10.5f, 13.5f).forEach { x -> line(x, 7.5f, x, 7.6f) }
                line(5.5f, 10.8f, 12.5f, 10.8f)
            }
            ControlIcon.CLOSE -> {
                line(4f, 4f, 14f, 14f)
                line(14f, 4f, 4f, 14f)
            }
        }
    }
}

/**
 * At most one line, in order of importance: the server connection, the watched remote terminal,
 * the share of the selected terminal, the limit, an ended shell. Nothing otherwise.
 */
@Composable
private fun TerminalStatusLine(
    state: TerminalsState,
    current: TerminalSession?,
    onIntent: (TerminalsIntent) -> Unit,
) {
    val sharing = state.sharing
    val viewing = state.viewing
    val share = current?.let { sharing.shares[it.id] }
    val involved = sharing.shares.isNotEmpty() || sharing.remote.isNotEmpty()
    val kept = if (viewing != null) " The terminal below shows the last content received." else ""
    val connection =
        when {
            !sharing.linked || !involved || sharing.relay == RelayState.ONLINE -> null
            sharing.relay == RelayState.UNSUPPORTED ->
                sharing.notice ?: "This server does not support terminal sharing. Update it."
            sharing.relay == RelayState.CONNECTING -> "Connecting to the server…$kept"
            else -> "Not connected to the server. Trying again by itself.$kept"
        }
    val text =
        connection
            ?: when {
                viewing?.input == true ->
                    "You can type · ${viewing.title} on ${viewing.sourceName}, ${viewing.cols}×${viewing.rows} there. What you type runs on ${viewing.sourceName}." +
                        (sharing.typingNotice?.let { " $it" } ?: "")
                viewing != null ->
                    "View only · ${viewing.title} on ${viewing.sourceName}, ${viewing.cols}×${viewing.rows} there. You cannot type here."
                share != null -> {
                    val names = sharing.devices.associate { it.id to it.name }
                    fun named(ids: Collection<String>) = ids.joinToString { names[it] ?: "a paired device" }
                    (if (share.typing) "Typing allowed for " else "View-only for ") + named(share.recipients) + " · " +
                        (if (share.typingNow.isNotEmpty()) "${named(share.typingNow)} typed just now · " else "") +
                        (if (share.viewers == 0) "nobody is watching" else "${share.viewers} watching") +
                        ". Encrypted between confirmed devices." +
                        (sharing.notice?.let { " $it" } ?: "")
                }
                !state.canStart -> "$TERMINAL_SESSION_LIMIT of $TERMINAL_SESSION_LIMIT terminals are open."
                current?.running == false -> "The shell has ended."
                else -> return
            }
    Row(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text,
            Modifier.weight(1f, fill = false),
            color = if (connection != null) MaterialTheme.colorScheme.error else WorkspaceStyle.muted,
            style = MaterialTheme.typography.bodySmall,
        )
        if (connection != null)
            AppOutlinedButton(
                onClick = { onIntent(TerminalsIntent.Reconnect) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
            ) {
                Text("Reconnect")
            }
    }
}
