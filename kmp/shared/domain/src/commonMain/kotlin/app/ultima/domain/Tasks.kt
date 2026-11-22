package app.ultima.domain

enum class TaskStatus(val label: String) {
    TODO("To do"), IN_PROGRESS("In progress"), REVIEW("Review"), DONE("Done")
}

data class TaskDraft(
    val title: String = "",
    val notes: String = "",
    val status: TaskStatus = TaskStatus.TODO,
    val area: String = "",
    val plannedDate: String = "",
    val estimateMinutes: String = "",
) {
    fun validated(): TaskDraft {
        if (title.isBlank() || title.trim().length > 200) throw TaskFailure.Invalid("Enter a title of 1–200 characters.")
        if (notes.length > 10000) throw TaskFailure.Invalid("Notes must be at most 10,000 characters.")
        if (area.trim().length > 60) throw TaskFailure.Invalid("Area must be at most 60 characters.")
        if (plannedDate.isNotBlank() && !validDate(plannedDate)) throw TaskFailure.Invalid("Use a valid date in YYYY-MM-DD format.")
        if (estimateMinutes.isNotBlank() && (estimateMinutes.toIntOrNull() ?: 0) !in 1..10080) {
            throw TaskFailure.Invalid("Estimate must be 1–10,080 minutes.")
        }
        return copy(title = title.trim(), area = area.trim(), plannedDate = plannedDate.trim())
    }
}

private fun validDate(value: String): Boolean {
    if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(value)) return false
    val year = value.take(4).toInt()
    val month = value.substring(5, 7).toInt()
    val day = value.takeLast(2).toInt()
    if (year < 1 || month !in 1..12) return false
    val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
    val days = listOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
    return day in 1..days[month - 1]
}

data class Task(
    val id: String,
    val ownerId: String,
    val draft: TaskDraft,
    val order: Long,
    val revision: Long,
    val deleted: Boolean = false,
) {
    val completed: Boolean get() = !deleted && draft.status == TaskStatus.DONE
}

/** Missing/deleted tasks and an empty selection never satisfy a focus task condition. */
fun selectedTasksComplete(selectedIds: Set<String>, tasks: List<Task>): Boolean {
    val selected = tasks.associateBy(Task::id)
    return selectedIds.isNotEmpty() && selectedIds.all { selected[it]?.completed == true }
}

sealed class TaskFailure(message: String) : Exception(message) {
    class Invalid(message: String) : TaskFailure(message)
    class Conflict : TaskFailure("This task or its destination changed. Reload the board and try again; your draft is preserved.")
}

data class UndoTask(val taskId: String, val expectedRevision: Long, val before: Task?, val beforeAnchorId: String?)
data class TaskMutation(val task: Task, val undo: UndoTask?)

interface TaskRepository {
    suspend fun tasks(): List<Task>
    suspend fun create(draft: TaskDraft): TaskMutation
    suspend fun edit(id: String, expectedRevision: Long, draft: TaskDraft): TaskMutation
    suspend fun move(id: String, expectedRevision: Long, status: TaskStatus, beforeId: String?): TaskMutation
    suspend fun undo(change: UndoTask): TaskMutation
}

/** Presentation calls operations here; persistence remains behind the repository port. */
class TaskBoard(private val repository: TaskRepository) {
    suspend fun load() = repository.tasks()
    suspend fun create(draft: TaskDraft) = repository.create(draft.validated())
    suspend fun edit(task: Task, draft: TaskDraft) = repository.edit(task.id, task.revision, draft.validated())
    suspend fun move(task: Task, status: TaskStatus, beforeId: String?) = repository.move(task.id, task.revision, status, beforeId)
    suspend fun undo(change: UndoTask) = repository.undo(change)
}
