package app.ultima.server.sync

import app.ultima.domain.TaskDraft
import app.ultima.domain.TaskFailure
import app.ultima.domain.TaskStatus
import app.ultima.protocol.EntityRecord
import app.ultima.protocol.SyncOperation
import app.ultima.protocol.TaskOperation
import app.ultima.server.ApiFailure
import app.ultima.server.Principal
import app.ultima.server.persistence.SyncRepository
import app.ultima.server.syncJson
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

internal class SyncConflict(val reason: String) : RuntimeException(reason)

/** Validates task mutations and allocates authoritative anchor-relative column order. */
internal class TaskSyncHandler {
    fun apply(repository: SyncRepository, principal: Principal, operation: SyncOperation): EntityRecord {
        val input = syncJson.decodeFromJsonElement<TaskOperation>(operation.payload)
        validate(input, operation.entityId)
        val before = repository.entity(principal.accountId, "task", input.taskId)
        val previous = before?.let { syncJson.decodeFromJsonElement<TaskOperation>(it.payload) }
        val needsPlacement = !input.deleted && (before == null || input.placement || previous?.status != input.status)
        val order = if (needsPlacement) allocateOrder(repository, principal, operation, input) else previous?.order ?: 0
        val task = input.copy(ownerId = principal.accountId.toString(), order = order, placement = false, beforeId = null)
        return repository.save(principal, "task", input.taskId, syncJson.encodeToJsonElement(task), task.deleted, operation.operationId)
    }

    private fun validate(input: TaskOperation, entityId: String) {
        if (input.taskId != entityId) {
            throw ApiFailure(400, "invalid_task", "Task identifier does not match the operation.")
        }
        val status = try {
            TaskStatus.valueOf(input.status)
        } catch (_: IllegalArgumentException) {
            throw ApiFailure(400, "invalid_task", "Unknown task status.")
        }
        try {
            TaskDraft(input.title, input.notes, status, input.area, input.plannedDate.orEmpty(),
                input.estimateMinutes?.toString().orEmpty()).validated()
        } catch (failure: TaskFailure) {
            throw ApiFailure(400, "invalid_task", failure.message.orEmpty())
        }
    }

    private fun allocateOrder(
        repository: SyncRepository,
        principal: Principal,
        operation: SyncOperation,
        input: TaskOperation,
    ): Long {
        var column = repository.tasks(principal.accountId)
            .filter { it.id != input.taskId }
            .map { it to syncJson.decodeFromJsonElement<TaskOperation>(it.payload) }
            .filter { it.second.status == input.status }
            .sortedWith(compareBy({ it.second.order }, { it.first.id }))
        val index = if (input.beforeId == null) column.size else column.indexOfFirst { it.first.id == input.beforeId }
        if (index < 0) throw SyncConflict("anchor_conflict")
        rank(column, index)?.let { return it }

        column = column.mapIndexed { position, pair ->
            val changed = pair.second.copy(order = (position.toLong() + 1) * 1024)
            val record = repository.save(principal, "task", pair.first.id,
                syncJson.encodeToJsonElement(changed), false, operation.operationId)
            record to changed
        }
        return rank(column, index) ?: throw ApiFailure(409, "ordering_unavailable", "The column order could not be allocated.")
    }

    private fun rank(column: List<Pair<EntityRecord, TaskOperation>>, index: Int): Long? {
        val left = column.getOrNull(index - 1)?.second?.order ?: 0
        val right = column.getOrNull(index)?.second?.order
        return if (right == null) {
            (left + 1024).takeIf { it > left }
        } else {
            (left + (right - left) / 2).takeIf { it > left && it < right }
        }
    }
}
