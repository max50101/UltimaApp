package app.ultima.presentation

import app.ultima.domain.*

data class TaskEditor(val original: Task?, val draft: TaskDraft)

data class DragPreview(
    val taskId: String,
    val status: TaskStatus? = null,
    val beforeId: String? = null,
)

data class TaskBoardState(
    val tasks: List<Task> = emptyList(),
    val loading: Boolean = true,
    val busy: Boolean = false,
    val query: String = "",
    val area: String? = null,
    val selectedStatus: TaskStatus = TaskStatus.TODO,
    val editor: TaskEditor? = null,
    val undo: UndoTask? = null,
    val drag: DragPreview? = null,
    val message: String? = null,
    val error: String? = null,
    val focusTaskId: String? = null,
    val rejectedMove: BoardIntent.Move? = null,
) {
    val visibleTasks: List<Task>
        get() = tasks.filter { task ->
            (area == null || task.draft.area == area) &&
                (query.isBlank() ||
                    listOf(task.draft.title, task.draft.notes, task.draft.area).any {
                        it.contains(query, ignoreCase = true)
                    })
        }

    val areas: List<String>
        get() = tasks.map { it.draft.area }.filter(String::isNotBlank).distinct().sorted()
}

sealed interface BoardIntent {
    data object Reload : BoardIntent

    data class Search(val query: String) : BoardIntent

    data class FilterArea(val area: String?) : BoardIntent

    data class SelectStatus(val status: TaskStatus) : BoardIntent

    data class Create(val status: TaskStatus = TaskStatus.TODO) : BoardIntent

    data class Edit(val id: String) : BoardIntent

    data class Draft(val draft: TaskDraft) : BoardIntent

    data object Save : BoardIntent

    data object DismissEditor : BoardIntent

    data class Move(val id: String, val status: TaskStatus, val beforeId: String? = null) :
        BoardIntent

    data class Step(val id: String, val up: Boolean) : BoardIntent

    data object Undo : BoardIntent

    data class BeginDrag(val id: String) : BoardIntent

    data class PreviewDrop(val status: TaskStatus?, val beforeId: String?) : BoardIntent

    data object Drop : BoardIntent

    data object CancelDrag : BoardIntent
}
