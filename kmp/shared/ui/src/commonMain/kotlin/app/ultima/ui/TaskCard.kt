package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@Composable
internal fun TaskCard(
    task: Task,
    busy: Boolean,
    dragging: Boolean,
    focused: Boolean,
    first: Boolean,
    last: Boolean,
    onIntent: (BoardIntent) -> Unit,
    actions: TaskBoardActions?,
    onBounds: (Rect) -> Unit,
    onDragStart: (Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var handleOrigin by remember { mutableStateOf(Offset.Zero) }
    val container = LocalPinnableContainer.current
    var pin by remember { mutableStateOf<PinnableContainer.PinnedHandle?>(null) }
    var gestureActive by remember { mutableStateOf(false) }
    fun releasePin() {
        val held = pin
        pin = null
        held?.release()
    }
    val start by rememberUpdatedState(onDragStart)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onDragEnd)
    val cancel by rememberUpdatedState(onDragCancel)
    DisposableEffect(Unit) { onDispose { releasePin() } }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(focused, busy) { if (focused && !busy) focusRequester.requestFocus() }
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier =
            Modifier.fillMaxWidth()
                .testTag("task-${task.id}")
                .onGloballyPositioned { onBounds(it.boundsInRoot()) }
                .alpha(if (dragging) 0.4f else 1f)
                .softShadow(shape, 5),
        shape = shape,
        border = BorderStroke(1.dp, Color(0xFFE5E6ED)),
        color = Color.White,
    ) {
        Column(Modifier.padding(15.dp)) {
            val area = task.draft.area.ifBlank { "Task" }
            val (tagBack, tagText) =
                when (area.lowercase()) {
                    "personal" -> Color(0xFFF2EDFA) to Color(0xFF77539B)
                    "home" -> Color(0xFFEDF5EF) to Color(0xFF4C7154)
                    else -> Color(0xFFEDF2FF) to Color(0xFF4263A3)
                }
            // Compact controls as in the design; the pointer targets stay 28 dp for the desktop.
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 28.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(color = tagBack, shape = RoundedCornerShape(5.dp)) {
                        Text(
                            area,
                            Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            color = tagText,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        "⠿",
                        color = Color(0xFF8B95A4),
                        style = MaterialTheme.typography.labelLarge,
                        modifier =
                            Modifier.testTag("drag-${task.id}")
                                .onGloballyPositioned { handleOrigin = it.boundsInRoot().topLeft }
                                .pointerInput(task.id, busy) {
                                    if (!busy)
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = {
                                                // Keep this lazy item composed until the pointer
                                                // gesture completes.
                                                gestureActive = true
                                                pin = container?.pin()
                                                start(handleOrigin + it)
                                            },
                                            onDragEnd = {
                                                gestureActive = false
                                                end()
                                                releasePin()
                                            },
                                            onDragCancel = {
                                                if (gestureActive) {
                                                    gestureActive = false
                                                    cancel()
                                                }
                                                releasePin()
                                            },
                                            onDrag = { change, delta ->
                                                change.consume()
                                                drag(delta)
                                            },
                                        )
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                                .semantics {
                                    contentDescription =
                                        "Hold to drag ${task.draft.title}. Move controls are in Actions."
                                },
                    )
                    Box {
                        Box(
                            Modifier.size(28.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .clickable(enabled = !busy, role = Role.Button) { menu = true }
                                .semantics {
                                    contentDescription = "Actions for ${task.draft.title}"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "···",
                                color = Color(0xFF8B95A4),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    DropdownMenu(menu, { menu = false }) {
                        if (actions != null) {
                            DropdownMenuItem(
                                text = { Text("Start timer") },
                                enabled = actions.enabled,
                                onClick = {
                                    menu = false
                                    actions.startTimer(task)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Set reminder") },
                                enabled = actions.enabled,
                                onClick = {
                                    menu = false
                                    actions.reminder(task)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Edit details") },
                            onClick = {
                                menu = false
                                onIntent(BoardIntent.Edit(task.id))
                            },
                        )
                        TaskStatus.entries.forEach { status ->
                            DropdownMenuItem(
                                text = { Text("Move to ${status.label}") },
                                enabled = status != task.draft.status,
                                onClick = {
                                    menu = false
                                    onIntent(BoardIntent.Move(task.id, status))
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Move up") },
                            enabled = !first,
                            onClick = {
                                menu = false
                                onIntent(BoardIntent.Step(task.id, true))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Move down") },
                            enabled = !last,
                            onClick = {
                                menu = false
                                onIntent(BoardIntent.Step(task.id, false))
                            },
                        )
                    }
                    }
                }
                Text(
                    task.draft.title,
                    modifier =
                        Modifier.fillMaxWidth()
                            .focusRequester(focusRequester)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(enabled = !busy, role = Role.Button) {
                                onIntent(BoardIntent.Edit(task.id))
                            }
                            .padding(vertical = 2.dp),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    color = Ink,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (task.draft.notes.isNotBlank())
                    Text(
                        task.draft.notes,
                        Modifier.padding(top = 4.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = WorkspaceStyle.muted,
                    )
                HorizontalDivider(
                    Modifier.padding(top = 14.dp, bottom = 6.dp),
                    color = Color(0xFFF0F0F5),
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Checkbox(
                        checked = task.completed,
                        enabled = !busy,
                        onCheckedChange = {
                            onIntent(
                                BoardIntent.Move(task.id, if (it) TaskStatus.DONE else TaskStatus.TODO)
                            )
                        },
                        modifier =
                            Modifier.scale(0.8f).semantics {
                                contentDescription = "Complete ${task.draft.title}"
                            },
                    )
                    Text(
                        task.draft.plannedDate.ifBlank { "No date" },
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = WorkspaceStyle.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    task.draft.estimateMinutes.takeIf(String::isNotBlank)?.let { minutes ->
                        Box(
                            Modifier.size(5.dp)
                                .background(
                                    if (task.completed) WorkspaceStyle.green else Color(0xFFC88426),
                                    CircleShape,
                                )
                        )
                        Text(
                            "$minutes min",
                            style = MaterialTheme.typography.labelSmall,
                            color = WorkspaceStyle.muted,
                        )
                    }
                }
            }
            if (actions?.runningTaskId == task.id) {
                Surface(
                    Modifier.padding(top = 8.dp),
                    color = Color(0xFFEDF4FF),
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        "Timer running on this device",
                        Modifier.fillMaxWidth().padding(7.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF245FBA),
                    )
                }
            }
        }
    }
}
