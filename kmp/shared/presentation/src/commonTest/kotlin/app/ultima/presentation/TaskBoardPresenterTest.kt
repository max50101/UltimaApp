package app.ultima.presentation

import app.ultima.domain.*
import kotlinx.coroutines.*
import kotlin.test.*

class TaskBoardPresenterTest {
    private class Repository : TaskRepository {
        var records = listOf(Task("a", "owner", TaskDraft("Visible A", area = "Work"), 1, 1),
            Task("hidden", "owner", TaskDraft("Hidden", area = "Home"), 2, 1),
            Task("b", "owner", TaskDraft("Visible B", area = "Work"), 3, 1))
        var failure: Exception? = null
        var lastMove: Pair<String, String?>? = null
        /** Runs while a move is being saved. */
        var whileMoving: () -> Unit = {}
        override suspend fun tasks(): List<Task> { failure?.let { throw it }; return records }
        override suspend fun create(draft: TaskDraft): TaskMutation { failure?.let { throw it }; return TaskMutation(Task("new", "owner", draft, 4, 1), null) }
        override suspend fun edit(id: String, expectedRevision: Long, draft: TaskDraft) = create(draft)
        override suspend fun move(id: String, expectedRevision: Long, status: TaskStatus, beforeId: String?): TaskMutation {
            whileMoving()
            failure?.let { throw it }
            lastMove = id to beforeId
            return TaskMutation(records.first { it.id == id }, null)
        }
        override suspend fun undo(change: UndoTask): TaskMutation = error("unused")
    }

    @Test fun failedSaveRetainsDraftAndExistingCards() = runBlocking {
        val repository = Repository()
        val presenter = TaskBoardPresenter(TaskBoard(repository))
        presenter.start()
        presenter.handle(BoardIntent.Create())
        val draft = TaskDraft("Unsaved title", "Important notes")
        presenter.handle(BoardIntent.Draft(draft))
        repository.failure = TaskFailure.Invalid("Local save failed")
        presenter.handle(BoardIntent.Save)
        assertEquals(draft, presenter.state.value.editor?.draft)
        assertEquals(repository.records, presenter.state.value.tasks)
        assertEquals("Local save failed", presenter.state.value.error)
        assertFalse(presenter.state.value.busy)
    }

    @Test fun aDroppedCardKeepsItsPreviewUntilTheMoveIsSaved() = runBlocking {
        val repository = Repository()
        val presenter = TaskBoardPresenter(TaskBoard(repository))
        presenter.start()
        var during: TaskBoardState? = null
        repository.whileMoving = { during = presenter.state.value }
        presenter.handle(BoardIntent.BeginDrag("a"))
        presenter.handle(BoardIntent.PreviewDrop(TaskStatus.DONE, null))
        presenter.handle(BoardIntent.Drop)
        // While the move is written the card stays where it was dropped, not where it was.
        assertEquals(DragPreview("a", TaskStatus.DONE, null), during?.drag)
        assertTrue(during?.busy == true)
        assertNull(presenter.state.value.drag)
        assertEquals("a" to null, repository.lastMove)

        // A refused move ends the preview too, so the card goes back.
        repository.failure = TaskFailure.Invalid("Changed elsewhere")
        presenter.handle(BoardIntent.BeginDrag("b"))
        presenter.handle(BoardIntent.PreviewDrop(TaskStatus.REVIEW, null))
        presenter.handle(BoardIntent.Drop)
        assertNull(presenter.state.value.drag)
        assertEquals("Changed elsewhere", presenter.state.value.error)
        assertFalse(presenter.state.value.busy)
    }

    @Test fun cancelledDragNeverMutatesRepository() = runBlocking {
        val repository = Repository()
        val presenter = TaskBoardPresenter(TaskBoard(repository))
        presenter.start()
        presenter.handle(BoardIntent.BeginDrag("a"))
        presenter.handle(BoardIntent.PreviewDrop(TaskStatus.DONE, null))
        presenter.handle(BoardIntent.CancelDrag)
        assertNull(presenter.state.value.drag)
        assertNull(repository.lastMove)
        assertEquals(repository.records, presenter.state.value.tasks)
        presenter.handle(BoardIntent.BeginDrag("a"))
        presenter.handle(BoardIntent.PreviewDrop(null, null))
        presenter.handle(BoardIntent.Drop)
        assertNull(repository.lastMove)
    }

    @Test fun filtersRetainAllCardsAndKeyboardStepUsesVisibleAnchor() = runBlocking {
        val repository = Repository()
        val presenter = TaskBoardPresenter(TaskBoard(repository))
        presenter.start()
        presenter.handle(BoardIntent.FilterArea("Work"))
        assertEquals(listOf("a", "b"), presenter.state.value.visibleTasks.map { it.id })
        presenter.handle(BoardIntent.Step("a", false))
        assertEquals("a" to null, repository.lastMove)
        presenter.handle(BoardIntent.Step("b", true))
        assertEquals("b" to "a", repository.lastMove)
        presenter.handle(BoardIntent.Search("Visible B"))
        assertEquals(listOf("b"), presenter.state.value.visibleTasks.map { it.id })
        assertEquals(3, presenter.state.value.tasks.size)
    }

    @Test fun cancellationPropagatesAndDoesNotBecomeStorageError() = runBlocking {
        val repository = Repository().apply { failure = CancellationException("stopped") }
        val presenter = TaskBoardPresenter(TaskBoard(repository))
        assertFailsWith<CancellationException> { presenter.start() }
        assertNull(presenter.state.value.error)
    }
    @Test fun rejectedMoveIntentSurvivesReloadUntilExplicitRetry() = runBlocking {
        val repository = Repository()
        val presenter = TaskBoardPresenter(TaskBoard(repository))
        presenter.start()
        val intent = BoardIntent.Move("a", TaskStatus.REVIEW)
        repository.failure = TaskFailure.Conflict()
        presenter.handle(intent)
        assertEquals(intent, presenter.state.value.rejectedMove)
        repository.failure = null
        presenter.handle(BoardIntent.Reload)
        assertEquals(intent, presenter.state.value.rejectedMove)
        assertNull(repository.lastMove)
        presenter.handle(intent)
        assertNull(presenter.state.value.rejectedMove)
        assertEquals("a" to null, repository.lastMove)
    }

}
