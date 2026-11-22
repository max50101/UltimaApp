package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.TaskOperation
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class SqlTaskRepository(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    TaskRepository {
    private val database = UltimaDatabase(driver)
    private val queries = database.tasksQueries
    private val mutex = Mutex()

    private suspend fun <T> transaction(block: () -> T): T =
        withContext(dispatcher) {
            mutex.withLock { database.transactionWithResult { block() } }
        }

    private fun owner(): String {
        return database.localOwner()
    }

    private fun app.ultima.data.db.Task.domain() =
        Task(
            id,
            owner_id,
            TaskDraft(
                title,
                notes,
                TaskStatus.valueOf(status),
                area,
                planned_date.orEmpty(),
                estimate_minutes?.toString().orEmpty(),
            ),
            sort_order,
            revision,
            deleted != 0L,
        )

    override suspend fun tasks(): List<Task> = transaction {
        queries.allTasks(owner()).executeAsList().map { it.domain() }
    }

    private fun current(owner: String, id: String, revision: Long): Task {
        val task =
            queries.findTask(owner, id).executeAsOneOrNull()?.domain()
                ?: throw TaskFailure.Conflict()
        if (task.deleted || task.revision != revision) throw TaskFailure.Conflict()
        return task
    }

    private fun snapshot(task: Task): UndoTask {
        val column =
            queries
                .allTasks(task.ownerId)
                .executeAsList()
                .map { it.domain() }
                .filter { it.draft.status == task.draft.status }
        val next = column.getOrNull(column.indexOfFirst { it.id == task.id } + 1)?.id
        return UndoTask(task.id, task.revision, task, next)
    }

    private fun queue(
        task: Task,
        expected: Long,
        placement: Boolean = false,
        beforeId: String? = null,
    ) {
        val draft = task.draft
        val payload =
            TaskOperation(
                task.id,
                task.ownerId,
                draft.title,
                draft.notes,
                draft.status.name,
                task.order,
                draft.area,
                draft.plannedDate.ifBlank { null },
                draft.estimateMinutes.toIntOrNull(),
                task.revision,
                task.deleted,
                placement,
                beforeId,
            )
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            task.ownerId,
            task.id,
            "task",
            expected,
            Json.encodeToString(payload),
        )
    }

    private fun update(
        before: Task,
        after: Task,
        queueChange: Boolean = true,
        placement: Boolean = false,
        anchor: String? = null,
    ) {
        val draft = after.draft
        queries.updateTask(
            draft.title,
            draft.notes,
            draft.status.name,
            after.order,
            draft.area,
            draft.plannedDate.ifBlank { null },
            draft.estimateMinutes.toLongOrNull(),
            after.revision,
            if (after.deleted) 1 else 0,
            before.ownerId,
            before.id,
            before.revision,
        )
        if (queries.changedRows().executeAsOne() != 1L) throw TaskFailure.Conflict()
        if (queueChange) queue(after, before.revision, placement, anchor)
    }

    override suspend fun create(draft: TaskDraft): TaskMutation = transaction {
        val valid = draft.validated()
        val owner = owner()
        val end =
            queries
                .allTasks(owner)
                .executeAsList()
                .filter { it.status == valid.status.name }
                .maxOfOrNull { it.sort_order } ?: 0
        val task = Task(Uuid.random().toString(), owner, valid, end + 1, 1)
        queries.insertTask(
            task.id,
            owner,
            valid.title,
            valid.notes,
            valid.status.name,
            task.order,
            valid.area,
            valid.plannedDate.ifBlank { null },
            valid.estimateMinutes.toLongOrNull(),
            1,
            0,
        )
        queue(task, 0, placement = true)
        TaskMutation(task, UndoTask(task.id, task.revision, null, null))
    }

    /** Dense rank rebalancing is local metadata. Only the user mutation is transmitted. */
    private fun place(
        before: Task,
        draft: TaskDraft,
        anchorId: String?,
        placement: Boolean = true,
    ): TaskMutation {
        val undo = snapshot(before)
        val column =
            queries
                .allTasks(before.ownerId)
                .executeAsList()
                .map { it.domain() }
                .filter { it.draft.status == draft.status && it.id != before.id }
                .toMutableList()
        val index = if (anchorId == null) column.size else column.indexOfFirst { it.id == anchorId }
        if (index < 0) throw TaskFailure.Conflict()
        column.add(index, before.copy(draft = draft))
        var moved = before
        column.forEachIndexed { position, task ->
            val candidate = task.copy(order = position.toLong() + 1)
            val original = if (task.id == before.id) before else task
            if (candidate != original) {
                val changed = candidate.copy(revision = original.revision + 1)
                update(
                    original,
                    changed,
                    queueChange = task.id == before.id,
                    placement = placement,
                    anchor = anchorId,
                )
                if (task.id == before.id) moved = changed
            }
        }
        return TaskMutation(
            moved,
            if (moved == before) null else undo.copy(expectedRevision = moved.revision),
        )
    }

    override suspend fun edit(id: String, expectedRevision: Long, draft: TaskDraft): TaskMutation =
        transaction {
            val before = current(owner(), id, expectedRevision)
            val valid = draft.validated()
            val anchor =
                if (valid.status == before.draft.status) snapshot(before).beforeAnchorId else null
            place(before, valid, anchor, placement = valid.status != before.draft.status)
        }

    override suspend fun move(
        id: String,
        expectedRevision: Long,
        status: TaskStatus,
        beforeId: String?,
    ): TaskMutation = transaction {
        val before = current(owner(), id, expectedRevision)
        if (beforeId == id) return@transaction TaskMutation(before, null)
        place(before, before.draft.copy(status = status), beforeId)
    }

    override suspend fun undo(change: UndoTask): TaskMutation = transaction {
        val current = current(owner(), change.taskId, change.expectedRevision)
        val previous = change.before
        if (previous == null) {
            val deleted = current.copy(deleted = true, revision = current.revision + 1)
            update(current, deleted)
            TaskMutation(deleted, null)
        } else place(current, previous.draft, change.beforeAnchorId).copy(undo = null)
    }
}
