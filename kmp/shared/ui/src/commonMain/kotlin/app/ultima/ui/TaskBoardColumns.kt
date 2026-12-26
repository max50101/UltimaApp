package app.ultima.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.toSize
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

/** How long a card is held down, with the mouse or a finger, before it can be dragged. */
internal const val DRAG_HOLD_MILLIS = 700L

/** One row of a column: a task, or the gap where the dragged card would land. */
private sealed interface BoardRow {
    data class Card(val task: Task) : BoardRow

    data object Gap : BoardRow
}

/**
 * Geometry stays in UI. Only the preview/committed move crosses the presentation boundary.
 *
 * A card is dragged after it has been held for [DRAG_HOLD_MILLIS] without moving, so clicks and
 * scrolling stay as they are; a press on its drag handle starts at once. While dragging, the card floats above the board under the pointer, a
 * gap opens where it would land and the other cards move aside. On release it glides into the gap;
 * on cancel it glides back. The gesture lives on the board, not on the card, so the card can leave
 * its list while it is dragged.
 */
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
    val handles = remember { mutableMapOf<String, Rect>() }
    val listStates = TaskStatus.entries.associateWith { rememberLazyListState() }
    var pointer by remember { mutableStateOf<Offset?>(null) }
    var boardOrigin by remember { mutableStateOf(Offset.Zero) }
    /** The card held down and not yet dragged. */
    var holding by remember { mutableStateOf<String?>(null) }
    /** Where in the card it was taken, and its size. */
    var grab by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(Size.Zero) }
    /** Released: the card glides into its gap and waits there until the move is saved. */
    var released by remember { mutableStateOf(false) }
    var gap by remember { mutableStateOf<Rect?>(null) }
    /**
     * The column and anchor under the pointer, as last computed here. The preview in [state]
     * may not have caught up yet when the pointer is released.
     */
    var aim by remember { mutableStateOf<Pair<TaskStatus?, String?>>(null to null) }
    /** The card being dragged, known here before [state] catches up. */
    var dragged by remember { mutableStateOf<String?>(null) }
    val floating = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val lift = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    // Escape reaches the board only while the focus is inside it; a drag takes it there.
    val keys = remember { androidx.compose.ui.focus.FocusRequester() }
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
    LaunchedEffect(state.drag == null) {
        if (state.drag == null) {
            dragged = null
            released = false
            lift.snapTo(0f)
        }
    }
    fun target(point: Offset) {
        val status = columns.entries.firstOrNull { it.value.contains(point) }?.key
        val anchor =
            if (status == null) null
            else {
                val others = currentState.visibleTasks.filter { it.draft.status == status && it.id != dragged }
                val shown = others.filter { task -> cards[task.id]?.overlaps(columns.getValue(status)) == true }
                // Before the first shown card below the pointer; below all of them, before the
                // first card not scrolled into view yet, so a long column is not jumped to its end.
                shown.firstOrNull { point.y < cards.getValue(it.id).center.y }?.id
                    ?: shown.lastOrNull()?.let { last -> others.getOrNull(others.indexOf(last) + 1)?.id }
            }
        aim = status to anchor
        val preview = currentState.drag
        if (preview != null && (preview.status != status || preview.beforeId != anchor))
            emit(BoardIntent.PreviewDrop(status, anchor))
    }
    /** The card under [point], only where its column shows it. */
    fun cardAt(point: Offset): String? =
        cards.entries
            .firstOrNull { (_, card) ->
                card.contains(point) && columns.values.any { it.contains(point) && it.overlaps(card) }
            }
            ?.key
    fun begin(id: String, point: Offset) {
        val card = cards[id] ?: return
        dragged = id
        grab = point - card.topLeft
        size = card.size
        released = false
        pointer = point
        runCatching { keys.requestFocus() }
        scope.launch { floating.snapTo(card.topLeft) }
        scope.launch { lift.animateTo(1f, tween(160)) }
        emit(BoardIntent.BeginDrag(id))
        target(point)
    }
    fun move(point: Offset) {
        if (released || dragged == null) return
        pointer = point
        target(point)
    }
    fun finish(cancel: Boolean) {
        // Asked of what this board started, not of [state]: a quick press and release ends
        // before the state has caught up.
        if (released || dragged == null) return
        released = true
        val from = (pointer ?: return) - grab
        pointer = null
        val (status, anchor) = aim
        val dropping = !cancel && status != null
        // The gap shows the last target; a cancel sends it back where the card came from.
        if (dropping) emit(BoardIntent.PreviewDrop(status, anchor)) else emit(BoardIntent.PreviewDrop(null, null))
        scope.launch {
            floating.snapTo(from)
            withFrameNanos {}
            launch { lift.animateTo(0f, tween(SETTLE_MILLIS)) }
            floating.animateTo(gap?.topLeft ?: from, tween(SETTLE_MILLIS))
            emit(if (dropping) BoardIntent.Drop else BoardIntent.CancelDrag)
            dragged = null
        }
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
    val density = LocalDensity.current
    Box(
        modifier
            .onGloballyPositioned { boardOrigin = it.positionInRoot() }
            .focusRequester(keys)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (
                    event.key == Key.Escape && event.type == KeyEventType.KeyDown && state.drag != null
                ) {
                    finish(cancel = true)
                    true
                } else false
            }
            .pointerInput(state.busy) {
                if (state.busy) return@pointerInput
                awaitEachGesture {
                    // Seen before the cards, so a drag can keep their clicks from firing.
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val id = cardAt(boardOrigin + down.position) ?: return@awaitEachGesture
                    // The handle starts a drag at once; anywhere else the card is held first.
                    val instant = handles[id]?.contains(boardOrigin + down.position) == true
                    if (!instant) holding = id
                    var stopped = false
                    val held =
                        instant || withTimeoutOrNull(DRAG_HOLD_MILLIS) {
                            while (!stopped) {
                                val change =
                                    awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull {
                                        it.id == down.id
                                    }
                                stopped =
                                    change == null ||
                                        !change.pressed ||
                                        (change.position - down.position).getDistance() >
                                            viewConfiguration.touchSlop
                            }
                        } == null
                    holding = null
                    if (!held) return@awaitEachGesture
                    begin(id, boardOrigin + down.position)
                    // Released where it was taken, the card goes back and nothing is moved.
                    var moved = false
                    while (true) {
                        val change =
                            awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                        if (change == null) {
                            finish(cancel = true)
                            break
                        }
                        change.consume()
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop)
                            moved = true
                        if (!change.pressed) {
                            finish(cancel = !moved)
                            break
                        }
                        move(boardOrigin + change.position)
                    }
                }
            }
    ) {
    Column {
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
                    val preview = state.drag
                    val column = state.visibleTasks.filter { it.draft.status == status }
                    val tasks = column.filter { it.id != preview?.taskId }
                    // Where the gap opens: at the target, or back where the card came from while
                    // the pointer is outside every column.
                    val gapAt =
                        when {
                            preview == null -> null
                            preview.status == status ->
                                tasks.indexOfFirst { it.id == preview.beforeId }.takeIf { it >= 0 } ?: tasks.size
                            preview.status == null -> column.indexOfFirst { it.id == preview.taskId }.takeIf { it >= 0 }
                            else -> null
                        }
                    val rows =
                        tasks.map<Task, BoardRow> { BoardRow.Card(it) }.toMutableList().apply { gapAt?.let { add(it, BoardRow.Gap) } }
                    Column(
                        Modifier.weight(1f)
                            .fillMaxHeight()
                            .background(
                                if (preview?.status == status) WorkspaceStyle.soft
                                else WorkspaceStyle.canvas,
                                RoundedCornerShape(16.dp),
                            )
                            .border(
                                1.dp,
                                if (preview?.status == status) Indigo else WorkspaceStyle.line,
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
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        tasks.size.toString(),
                                        Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WorkspaceStyle.muted,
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
                                    ButtonDefaults.textButtonColors(contentColor = WorkspaceStyle.muted),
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
                            if (rows.isEmpty())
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
                            items(rows, key = { if (it is BoardRow.Card) it.task.id else "gap" }) { row ->
                                when (row) {
                                    BoardRow.Gap ->
                                        Box(
                                            Modifier.animateItem()
                                                .fillMaxWidth()
                                                .height(with(density) { size.height.toDp() })
                                                .onGloballyPositioned { gap = Rect(it.positionInRoot(), it.size.toSize()) }
                                                .background(Color(0x1A4F46E5), RoundedCornerShape(12.dp))
                                                .border(1.dp, Color(0x664F46E5), RoundedCornerShape(12.dp))
                                                .testTag("drop-gap")
                                        )
                                    is BoardRow.Card -> {
                                        val task = row.task
                                        DisposableEffect(task.id) {
                                            onDispose {
                                                cards.remove(task.id)
                                                handles.remove(task.id)
                                            }
                                        }
                                        Box(Modifier.animateItem()) {
                                            TaskCard(
                                                task,
                                                state.busy,
                                                holding == task.id,
                                                state.editor == null && state.focusTaskId == task.id,
                                                tasks.firstOrNull()?.id == task.id,
                                                tasks.lastOrNull()?.id == task.id,
                                                onIntent,
                                                actions = actions,
                                                onBounds = { cards[task.id] = it },
                                                onHandle = { handles[task.id] = it },
                                            )
                                        }
                                    }
                                }
                            }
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
                                            contentColor = WorkspaceStyle.muted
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
    // The dragged card, above everything, following the pointer and then gliding into place.
    val floatingTask = state.drag?.let { preview -> state.visibleTasks.find { it.id == preview.taskId } }
    val at = if (released) floating.value else pointer?.let { it - grab }
    if (floatingTask != null && at != null)
        Box(
            Modifier.offset { (at - boardOrigin).let { IntOffset(it.x.roundToInt(), it.y.roundToInt()) } }
                .width(with(density) { size.width.toDp() })
                .graphicsLayer {
                    val up = lift.value
                    scaleX = 1f + 0.04f * up
                    scaleY = 1f + 0.04f * up
                    rotationZ = 2f * up
                    shadowElevation = 18f * up
                    shape = RoundedCornerShape(12.dp)
                    clip = false
                }
                .testTag("dragged-card")
                .clearAndSetSemantics {}
        ) {
            TaskCard(floatingTask, true, false, false, false, false, {}, null, {})
        }
    }
}

private const val SETTLE_MILLIS = 180
