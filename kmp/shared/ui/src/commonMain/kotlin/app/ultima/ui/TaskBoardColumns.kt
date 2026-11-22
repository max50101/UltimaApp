package app.ultima.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

/** Geometry stays in UI. Only the preview/committed move crosses the presentation boundary. */
@Composable
internal fun BoardColumns(
    state: TaskBoardState,
    wide: Boolean,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier,
    actions: TaskBoardActions?,
) {
    val columns = remember { mutableMapOf<TaskStatus, Rect>() }
    val cards = remember { mutableMapOf<String, Rect>() }
    val listStates = TaskStatus.entries.associateWith { rememberLazyListState() }
    var pointer by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(state.focusTaskId, state.busy) {
        if (!state.busy && state.editor == null)
            state.visibleTasks
                .firstOrNull { it.id == state.focusTaskId }
                ?.let { task ->
                    val column = state.visibleTasks.filter { it.draft.status == task.draft.status }
                    val list = listStates.getValue(task.draft.status)
                    if (list.layoutInfo.visibleItemsInfo.none { it.key == task.id })
                        list.scrollToItem(column.indexOf(task))
                }
    }
    val currentState by rememberUpdatedState(state)
    val emit by rememberUpdatedState(onIntent)
    fun target(point: Offset) {
        val status = columns.entries.firstOrNull { it.value.contains(point) }?.key
        val anchor =
            if (status == null) null
            else
                currentState.visibleTasks
                    .filter { it.draft.status == status && it.id != currentState.drag?.taskId }
                    .firstOrNull { task ->
                        cards[task.id]?.let {
                            it.overlaps(columns.getValue(status)) && point.y < it.center.y
                        } == true
                    }
                    ?.id
        val preview = currentState.drag
        if (preview != null && (preview.status != status || preview.beforeId != anchor))
            emit(BoardIntent.PreviewDrop(status, anchor))
    }
    LaunchedEffect(state.drag?.taskId, pointer) {
        while (currentState.drag != null && pointer != null) {
            val point = pointer ?: break
            val status = columns.entries.firstOrNull { it.value.contains(point) }?.key ?: break
            val bounds = columns.getValue(status)
            val delta =
                when {
                    point.y < bounds.top + 64 -> -14f
                    point.y > bounds.bottom - 64 -> 14f
                    else -> 0f
                }
            target(point)
            if (delta == 0f) break
            withFrameNanos {}
            if (listStates.getValue(status).scrollBy(delta) == 0f) break
        }
    }
    Column(
        modifier.onPreviewKeyEvent { event ->
            if (
                event.key == Key.Escape && event.type == KeyEventType.KeyDown && state.drag != null
            ) {
                pointer = null
                onIntent(BoardIntent.CancelDrag)
                true
            } else false
        }
    ) {
        if (!wide) {
            ScrollableTabRow(selectedTabIndex = state.selectedStatus.ordinal, edgePadding = 0.dp) {
                TaskStatus.entries.forEach { status ->
                    Tab(
                        selected = state.selectedStatus == status,
                        onClick = { onIntent(BoardIntent.SelectStatus(status)) },
                        text = {
                            Text(
                                "${status.label} (${state.visibleTasks.count { it.draft.status == status }})"
                            )
                        },
                    )
                }
            }
        }
        val displayed = if (wide) TaskStatus.entries else listOf(state.selectedStatus)
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            displayed.forEach { status ->
                key(status) {
                    DisposableEffect(status) { onDispose { columns.remove(status) } }
                    val tasks = state.visibleTasks.filter { it.draft.status == status }
                    val preview = state.drag
                    Column(
                        Modifier.weight(1f)
                            .fillMaxHeight()
                            .background(
                                if (preview?.status == status) Color(0xFFE0E7FF)
                                else Color(0x80ECEEF4),
                                RoundedCornerShape(16.dp),
                            )
                            .border(
                                1.dp,
                                if (preview?.status == status) Indigo else Color(0xFFE7E8EE),
                                RoundedCornerShape(16.dp),
                            )
                            .padding(10.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Row(
                                Modifier.weight(1f).padding(start = 3.dp, top = 9.dp, bottom = 11.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                val statusColor =
                                    when (status) {
                                        TaskStatus.TODO -> Color(0xFF858B9B)
                                        TaskStatus.IN_PROGRESS -> Color(0xFF397CE8)
                                        TaskStatus.REVIEW -> Color(0xFFB8872D)
                                        TaskStatus.DONE -> Color(0xFF43845E)
                                    }
                                Box(
                                    Modifier.size(8.dp)
                                        .background(
                                            statusColor,
                                            androidx.compose.foundation.shape.CircleShape,
                                        )
                                )
                                Text(
                                    status.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                )
                                Surface(
                                    color = Color(0xFFE1E4ED),
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        tasks.size.toString(),
                                        Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF5E6475),
                                    )
                                }
                            }
                            TextButton(
                                onClick = { onIntent(BoardIntent.Create(status)) },
                                modifier =
                                    Modifier.size(32.dp).semantics {
                                        contentDescription = "Add task to ${status.label}"
                                    },
                                enabled = !state.busy,
                                contentPadding = PaddingValues(0.dp),
                                colors =
                                    ButtonDefaults.textButtonColors(contentColor = Color(0xFF5E6475)),
                            ) {
                                Text("+", style = MaterialTheme.typography.titleLarge)
                            }
                        }
                        LazyColumn(
                            state = listStates.getValue(status),
                            modifier =
                                Modifier.weight(1f)
                                    .testTag("column-${status.name}")
                                    .onGloballyPositioned { columns[status] = it.boundsInRoot() },
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(bottom = 2.dp),
                        ) {
                            if (tasks.isEmpty())
                                item {
                                    Text(
                                        if (state.query.isNotBlank() || state.area != null)
                                            "No matching tasks"
                                        else "No tasks yet. Add one to get started.",
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 20.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = WorkspaceStyle.muted,
                                    )
                                }
                            items(tasks, key = Task::id) { task ->
                                DisposableEffect(task.id) { onDispose { cards.remove(task.id) } }
                                Column {
                                    if (preview?.status == status && preview.beforeId == task.id)
                                        DropIndicator()
                                    TaskCard(
                                        task,
                                        state.busy,
                                        preview?.taskId == task.id,
                                        state.editor == null && state.focusTaskId == task.id,
                                        tasks.firstOrNull()?.id == task.id,
                                        tasks.lastOrNull()?.id == task.id,
                                        onIntent,
                                        actions = actions,
                                        onBounds = { cards[task.id] = it },
                                        onDragStart = { point ->
                                            pointer = point
                                            onIntent(BoardIntent.BeginDrag(task.id))
                                            target(point)
                                        },
                                        onDrag = { delta ->
                                            pointer = pointer?.plus(delta)
                                            pointer?.let(::target)
                                        },
                                        onDragEnd = {
                                            pointer?.let(::target)
                                            pointer = null
                                            onIntent(BoardIntent.Drop)
                                        },
                                        onDragCancel = {
                                            pointer = null
                                            onIntent(BoardIntent.CancelDrag)
                                        },
                                    )
                                }
                            }
                            if (preview?.status == status && preview.beforeId == null)
                                item { DropIndicator() }
                            item {
                                // The quiet "Add task" row that ends every column in the design.
                                TextButton(
                                    onClick = { onIntent(BoardIntent.Create(status)) },
                                    enabled = !state.busy,
                                    modifier =
                                        Modifier.fillMaxWidth().testTag("column-add-${status.name}"),
                                    contentPadding = PaddingValues(horizontal = 6.dp),
                                    colors =
                                        ButtonDefaults.textButtonColors(
                                            contentColor = Color(0xFF68768A)
                                        ),
                                ) {
                                    Text(
                                        "+   Add task",
                                        Modifier.fillMaxWidth(),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                            item { Spacer(Modifier.height(40.dp)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DropIndicator() {
    Box(Modifier.fillMaxWidth().height(4.dp).background(Indigo))
}
