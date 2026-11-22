package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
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
    Card(
        Modifier.fillMaxWidth()
            .testTag("task-${task.id}")
            .onGloballyPositioned { onBounds(it.boundsInRoot()) }
            .alpha(if (dragging) 0.55f else 1f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, WorkspaceStyle.line),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val area = task.draft.area.ifBlank { "Task" }
            val tagColor =
                when (area.lowercase()) {
                    "personal" -> Color(0xFF77539B)
                    "home" -> Color(0xFF4C7154)
                    else -> Color(0xFF4263A3)
                }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Surface(color = tagColor.copy(alpha = .1f), shape = RoundedCornerShape(5.dp)) {
                    Text(
                        area,
                        Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        color = tagColor,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            Row(Modifier.fillMaxWidth()) {
                TextButton(
                    onClick = { onIntent(BoardIntent.Edit(task.id)) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).focusRequester(focusRequester),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Text(
                        task.draft.title,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        color = Ink,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (task.draft.notes.isNotBlank())
                Text(
                    task.draft.notes,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = WorkspaceStyle.muted,
                )
            val details =
                listOfNotNull(
                    task.draft.plannedDate.takeIf(String::isNotBlank),
                    task.draft.estimateMinutes.takeIf(String::isNotBlank)?.let { "$it min" },
                )
            HorizontalDivider(color = WorkspaceStyle.line.copy(alpha = .6f))
            if (details.isNotEmpty())
                Text(
                    details.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = WorkspaceStyle.muted,
                )
            if (actions?.runningTaskId == task.id) {
                Surface(color = WorkspaceStyle.soft, shape = RoundedCornerShape(6.dp)) {
                    Text(
                        "Timer running on this device",
                        Modifier.fillMaxWidth().padding(8.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = WorkspaceStyle.accent,
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "⠿",
                    style = MaterialTheme.typography.labelSmall,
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
                            .padding(12.dp)
                            .semantics {
                                contentDescription =
                                    "Hold to drag ${task.draft.title}. Move controls are in Actions."
                            },
                )
                Checkbox(
                    checked = task.completed,
                    enabled = !busy,
                    onCheckedChange = {
                        onIntent(
                            BoardIntent.Move(task.id, if (it) TaskStatus.DONE else TaskStatus.TODO)
                        )
                    },
                    modifier =
                        Modifier.semantics { contentDescription = "Complete ${task.draft.title}" },
                )
                Box {
                    TextButton(
                        onClick = { menu = true },
                        enabled = !busy,
                        modifier =
                            Modifier.semantics {
                                contentDescription = "Actions for ${task.draft.title}"
                            },
                    ) {
                        Text("•••")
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
        }
    }
}
