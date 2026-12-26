package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

internal val Canvas @Composable get() = WorkspaceStyle.canvas
internal val Ink @Composable get() = WorkspaceStyle.ink
internal val Indigo @Composable get() = WorkspaceStyle.accent
internal val Sidebar @Composable get() = WorkspaceStyle.sidebar

data class TaskBoardActions(
    val startTimer: (Task) -> Unit,
    val reminder: (Task) -> Unit,
    val ownsNavigation: Boolean = false,
    val enabled: Boolean = true,
    val runningTaskId: String? = null,
)

@Composable
fun TaskBoardScreen(state: TaskBoardState, onIntent: (BoardIntent) -> Unit) =
    TaskBoardScreen(state, null, onIntent)

@Composable
fun TaskBoardScreen(
    state: TaskBoardState,
    actions: TaskBoardActions?,
    onIntent: (BoardIntent) -> Unit,
) {
    val addFocus = remember { FocusRequester() }
    LaunchedEffect(state.focusTaskId, state.busy) {
        if (
            !state.busy &&
                state.editor == null &&
                state.focusTaskId != null &&
                state.visibleTasks.none { it.id == state.focusTaskId }
        )
            addFocus.requestFocus()
    }
    WorkspaceTheme {
        Surface(Modifier.fillMaxSize(), color = Canvas) {
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
                val wide = maxWidth >= 900.dp
                Row(Modifier.fillMaxSize()) {
                    if (wide && actions?.ownsNavigation != true) BoardSidebar()
                    Column(
                        Modifier.weight(1f).fillMaxHeight().padding(if (wide) 24.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "MAKE ROOM FOR WHAT MATTERS",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WorkspaceStyle.muted,
                                    modifier = Modifier.padding(bottom = 10.dp),
                                )
                                Text(
                                    "My tasks",
                                    style = MaterialTheme.typography.headlineLarge,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    "A little structure. A lot more headspace.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            AppButton(
                                onClick = { onIntent(BoardIntent.Create()) },
                                modifier = Modifier.focusRequester(addFocus),
                                enabled = !state.loading && !state.busy,
                            ) {
                                Text("New task")
                            }
                        }
                        TaskOverview(state)
                        BoardFilters(state, onIntent)
                        if (
                            state.editor == null &&
                                (state.message != null ||
                                    state.error != null ||
                                    state.rejectedMove != null)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().semantics {
                                    liveRegion = LiveRegionMode.Polite
                                }
                            ) {
                                Text(
                                    state.error
                                        ?: state.rejectedMove?.let {
                                            "Move to ${it.status.label} has not been applied."
                                        }
                                        ?: state.message.orEmpty(),
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    color =
                                        if (state.error != null) MaterialTheme.colorScheme.error
                                        else Ink,
                                )
                                Row {
                                    if (state.error != null)
                                        TextButton(
                                            onClick = { onIntent(BoardIntent.Reload) },
                                            enabled = !state.busy,
                                        ) {
                                            Text("Reload")
                                        }
                                    state.rejectedMove?.let { move ->
                                        TextButton(
                                            onClick = { onIntent(move) },
                                            enabled =
                                                !state.busy && state.tasks.any { it.id == move.id },
                                        ) {
                                            Text("Retry move to ${move.status.label}")
                                        }
                                    }
                                    if (state.undo != null)
                                        TextButton(
                                            onClick = { onIntent(BoardIntent.Undo) },
                                            enabled = !state.busy,
                                        ) {
                                            Text("Undo")
                                        }
                                }
                            }
                        }
                        if (state.loading) CircularProgressIndicator()
                        else BoardColumns(state, wide, onIntent, Modifier.weight(1f), actions)
                    }
                }
            }
            state.editor?.let { TaskEditorDialog(it, state.busy, state.error, onIntent) }
        }
    }
}

@Composable
private fun BoardSidebar() {
    Column(
        Modifier.width(180.dp).fillMaxHeight().background(Sidebar).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "Ultima",
            color = WorkspaceStyle.ink,
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.padding(vertical = 16.dp),
        )
        FilledTonalButton(
            onClick = {},
            modifier = Modifier.fillMaxWidth().semantics { selected = true },
        ) {
            Text("Tasks")
        }
        Spacer(Modifier.weight(1f))
        Text(
            "Your local workspace",
            color = WorkspaceStyle.muted,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun BoardFilters(state: TaskBoardState, onIntent: (BoardIntent) -> Unit) {
    var areasOpen by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        // The compact search field of the design: a tinted box with a magnifier, no floating label.
        Surface(
            Modifier.weight(1f, fill = false).widthIn(max = 240.dp).heightIn(min = 38.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(9.dp),
            border = BorderStroke(1.dp, WorkspaceStyle.line),
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val searchInk = WorkspaceStyle.muted
                androidx.compose.foundation.Canvas(Modifier.size(15.dp).clearAndSetSemantics {}) {
                    val stroke = 1.6.dp.toPx()
                    drawCircle(
                        searchInk,
                        size.minDimension * .34f,
                        Offset(size.width * .42f, size.height * .42f),
                        style = Stroke(stroke),
                    )
                    drawLine(
                        searchInk,
                        Offset(size.width * .68f, size.height * .68f),
                        Offset(size.width * .95f, size.height * .95f),
                        stroke,
                        StrokeCap.Round,
                    )
                }
                Box(Modifier.weight(1f), contentAlignment = androidx.compose.ui.Alignment.CenterStart) {
                    if (state.query.isEmpty())
                        Text(
                            "Search your tasks",
                            Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.labelLarge,
                            color = WorkspaceStyle.muted,
                        )
                    BasicTextField(
                        state.query,
                        { onIntent(BoardIntent.Search(it)) },
                        Modifier.fillMaxWidth().testTag("task-search").semantics {
                            contentDescription = "Search tasks"
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.labelLarge.copy(color = Ink),
                        cursorBrush = SolidColor(WorkspaceStyle.accent),
                    )
                }
            }
        }
        Box {
            AppOutlinedButton(
                onClick = { areasOpen = true },
                modifier = Modifier.widthIn(max = 150.dp),
                contentPadding = PaddingValues(horizontal = 13.dp, vertical = 8.dp),
            ) {
                Text(
                    (state.area ?: "All areas") + "  ⌄",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            DropdownMenu(areasOpen, { areasOpen = false }) {
                DropdownMenuItem(
                    text = { Text("All areas") },
                    onClick = {
                        onIntent(BoardIntent.FilterArea(null))
                        areasOpen = false
                    },
                )
                state.areas.forEach { area ->
                    DropdownMenuItem(
                        text = { Text(area) },
                        onClick = {
                            onIntent(BoardIntent.FilterArea(area))
                            areasOpen = false
                        },
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(6.dp)) {
            Text(
                "${state.visibleTasks.size} tasks",
                Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                color = WorkspaceStyle.muted,
                maxLines = 1,
            )
        }
        Text(
            "Grouped by status",
            style = MaterialTheme.typography.labelMedium,
            color = WorkspaceStyle.muted,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskOverview(state: TaskBoardState) {
    val done = state.tasks.count { it.completed }
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(22.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text(
            "${state.tasks.size-done} to move forward",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
        Text(
            "${state.tasks.count {it.draft.status==TaskStatus.IN_PROGRESS}} in progress",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
        )
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LinearProgressIndicator(
                progress = { if (state.tasks.isEmpty()) 0f else done.toFloat() / state.tasks.size },
                modifier =
                    Modifier.width(90.dp).height(5.dp).semantics {
                        contentDescription = "Task completion"
                    },
                color = WorkspaceStyle.green,
                trackColor = WorkspaceStyle.line,
            )
            Text(
                "$done of ${state.tasks.size} complete",
                style = MaterialTheme.typography.bodySmall,
                color = WorkspaceStyle.muted,
            )
        }
    }
    HorizontalDivider(color = WorkspaceStyle.line)
}
