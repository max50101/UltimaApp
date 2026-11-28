package app.ultima.presentation

import app.ultima.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TaskBoardPresenter(private val board: TaskBoard) {
    private val mutableState = MutableStateFlow(TaskBoardState())
    val state = mutableState.asStateFlow()
    private val mutations = Mutex()
    // Retained for platform diagnostics; user-facing messages never expose database details.
    var lastFailure: Throwable? = null
        private set

    suspend fun start() = reload()

    private suspend fun reload() {
        try {
            val tasks = board.load()
            mutableState.update { it.copy(tasks = tasks, loading = false, error = null) }
            lastFailure = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            lastFailure = failure
            mutableState.update {
                it.copy(
                    loading = false,
                    error = "Could not read local tasks. Your data is preserved. Retry to reload.",
                )
            }
        }
    }

    private suspend fun mutate(
        message: String,
        rejectedMove: BoardIntent.Move? = null,
        operation: suspend () -> TaskMutation,
    ) = mutations.withLock {
        // A drag preview stays until the change is saved, so a dropped card does not jump back
        // to where it was while the move is written.
        mutableState.update { it.copy(busy = true, error = null) }
        try {
            val changed = operation()
            mutableState.update {
                it.copy(
                    undo = changed.undo ?: it.undo,
                    editor = null,
                    message = message,
                    rejectedMove = null,
                    focusTaskId = changed.task.id.takeUnless { changed.task.deleted },
                    selectedStatus = changed.task.draft.status,
                )
            }
            reload()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            lastFailure = failure
            mutableState.update {
                it.copy(
                    rejectedMove = rejectedMove ?: it.rejectedMove,
                    error =
                        if (failure is TaskFailure) failure.message
                        else "Could not save this change. Your draft is preserved. Try again.",
                )
            }
        } finally {
            mutableState.update { it.copy(busy = false, drag = null) }
        }
    }

    suspend fun handle(intent: BoardIntent) {
        if (
            state.value.busy &&
                intent !is BoardIntent.Search &&
                intent !is BoardIntent.FilterArea &&
                intent !is BoardIntent.PreviewDrop &&
                intent != BoardIntent.CancelDrag &&
                intent != BoardIntent.Drop
        )
            return
        when (intent) {
            BoardIntent.Reload -> mutations.withLock { reload() }
            is BoardIntent.Search ->
                mutableState.update { it.copy(query = intent.query, focusTaskId = null) }
            is BoardIntent.FilterArea ->
                mutableState.update { it.copy(area = intent.area, focusTaskId = null) }
            is BoardIntent.SelectStatus ->
                mutableState.update { it.copy(selectedStatus = intent.status) }
            is BoardIntent.Create ->
                mutableState.update {
                    it.copy(
                        editor = TaskEditor(null, TaskDraft(status = intent.status)),
                        error = null,
                    )
                }
            is BoardIntent.Edit ->
                mutableState.update { state ->
                    state.copy(
                        editor =
                            state.tasks
                                .find { it.id == intent.id }
                                ?.let { TaskEditor(it, it.draft) },
                        error = null,
                    )
                }
            is BoardIntent.Draft ->
                mutableState.update { state ->
                    state.copy(editor = state.editor?.copy(draft = intent.draft))
                }
            BoardIntent.DismissEditor ->
                if (!state.value.busy) mutableState.update { it.copy(editor = null, error = null) }
            BoardIntent.Save -> {
                val editor = state.value.editor ?: return
                mutate("Task saved locally.") {
                    editor.original?.let { board.edit(it, editor.draft) }
                        ?: board.create(editor.draft)
                }
            }
            is BoardIntent.Move -> {
                val task = state.value.tasks.find { it.id == intent.id } ?: return
                mutate("${task.draft.title} moved to ${intent.status.label}.", intent) {
                    board.move(task, intent.status, intent.beforeId)
                }
            }
            is BoardIntent.Step -> {
                val task = state.value.tasks.find { it.id == intent.id } ?: return
                val full =
                    state.value.tasks.filter {
                        it.draft.status == task.draft.status && it.id != task.id
                    }
                val visible =
                    state.value.visibleTasks.filter { it.draft.status == task.draft.status }
                val index = visible.indexOfFirst { it.id == task.id }
                val neighbor = visible.getOrNull(index + if (intent.up) -1 else 1) ?: return
                val anchor =
                    if (intent.up) neighbor.id
                    else full.getOrNull(full.indexOfFirst { it.id == neighbor.id } + 1)?.id
                mutate(
                    "${task.draft.title} moved ${if (intent.up) "up" else "down"}.",
                    BoardIntent.Move(task.id, task.draft.status, anchor),
                ) {
                    board.move(task, task.draft.status, anchor)
                }
            }
            BoardIntent.Undo -> {
                val undo = state.value.undo ?: return
                mutate("Change undone locally.") { board.undo(undo) }
                if (state.value.error == null) mutableState.update { it.copy(undo = null) }
            }
            is BoardIntent.BeginDrag ->
                if (!state.value.busy)
                    mutableState.update { it.copy(drag = DragPreview(intent.id)) }
            is BoardIntent.PreviewDrop ->
                mutableState.update {
                    it.copy(
                        drag = it.drag?.copy(status = intent.status, beforeId = intent.beforeId)
                    )
                }
            BoardIntent.CancelDrag -> mutableState.update { it.copy(drag = null) }
            BoardIntent.Drop -> {
                val preview = state.value.drag
                val status = preview?.status
                val task = preview?.let { p -> state.value.tasks.find { it.id == p.taskId } }
                if (status == null || task == null || state.value.busy) {
                    mutableState.update { it.copy(drag = null) }
                    return
                }
                val move = BoardIntent.Move(task.id, status, preview.beforeId)
                mutate("${task.draft.title} moved to ${status.label}.", move) {
                    board.move(task, status, preview.beforeId)
                }
            }
        }
    }
}
