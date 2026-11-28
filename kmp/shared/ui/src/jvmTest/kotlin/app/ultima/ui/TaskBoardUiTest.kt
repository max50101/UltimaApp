package app.ultima.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import app.ultima.domain.*
import app.ultima.presentation.*
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TaskBoardUiTest {
    private fun task(id: String, status: TaskStatus = TaskStatus.TODO) = Task(id, "owner", TaskDraft("Task $id", "A useful note", status, "Work"), 1, 1)

    @org.junit.Test(timeout = 30000) fun desktopBoardShowsAllColumnsAndKeyboardMoveControls() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val first = task("first")
        val second = task("second")
        val events = mutableListOf<BoardIntent>()
        setContent { TaskBoardScreen(TaskBoardState(tasks = listOf(first, second), loading = false), events::add) }
        TaskStatus.entries.forEach { onNodeWithTag("column-${it.name}").assertExists() }
        onNodeWithContentDescription("Actions for Task first").performClick()
        onNodeWithText("Move down").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus) { it() }
        onNodeWithText("Move down").performKeyInput { pressKey(Key.Enter) }
        assertTrue(events.contains(BoardIntent.Step(first.id, false)))
        onNodeWithContentDescription("Actions for Task first").performClick()
        onNodeWithText("Move to Done").performClick()
        assertTrue(events.contains(BoardIntent.Move(first.id, TaskStatus.DONE)))
        val report = File("build/reports/task-board-desktop.png").apply { parentFile.mkdirs() }
        report.writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
    }

    @org.junit.Test(timeout = 30000) fun aCardIsDraggedAfterAHoldOrAtOnceByItsHandleAndGlidesToItsPlace() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val first = task("first")
        val second = task("second")
        var state by mutableStateOf(TaskBoardState(tasks = listOf(first, second), loading = false))
        val events = mutableListOf<BoardIntent>()
        setContent { TaskBoardScreen(state) { event ->
            events.add(event)
            state = when (event) {
                is BoardIntent.BeginDrag -> state.copy(drag = DragPreview(event.id))
                is BoardIntent.PreviewDrop -> state.copy(drag = state.drag?.copy(status = event.status, beforeId = event.beforeId))
                BoardIntent.CancelDrag, BoardIntent.Drop -> state.copy(drag = null)
                else -> state
            }
        } }
        mainClock.autoAdvance = false
        fun settle() {
            mainClock.advanceTimeBy(1_000)
            waitForIdle()
        }
        // Taken by its title: the title opens the task on a click, never after a drag.
        val source = onNodeWithText("Task first").fetchSemanticsNode().boundsInRoot.center
        val destination = onNodeWithTag("column-DONE").fetchSemanticsNode().boundsInRoot.center

        // A short press, then a move: no drag, and nothing moves.
        onRoot().performTouchInput {
            down(source)
            advanceEventTime(500)
            moveTo(destination, delayMillis = 100)
            up()
        }
        settle()
        assertTrue(events.none { it is BoardIntent.BeginDrag }, events.toString())
        assertTrue(events.none { it is BoardIntent.Edit }, events.toString())

        // A click still opens the task.
        onNodeWithText("Task first").performClick()
        settle()
        assertEquals(listOf<BoardIntent>(BoardIntent.Edit("first")), events)
        events.clear()

        // Held for 0.7 s with the mouse, then dragged: the card floats, a gap opens in Done,
        // and on release the move goes to Done without opening the task.
        onRoot().performMouseInput {
            moveTo(source)
            press()
            advanceEventTime(800)
            moveTo(destination)
        }
        mainClock.advanceTimeBy(300)
        waitForIdle()
        assertEquals(BoardIntent.BeginDrag("first"), events.first { it is BoardIntent.BeginDrag })
        onNodeWithTag("dragged-card").assertExists()
        onNodeWithTag("drop-gap").assertExists()
        onNodeWithTag("column-DONE").onChildren().filter(hasTestTag("drop-gap")).assertCountEquals(1)
        File("build/reports/task-board-drag.png").apply { parentFile.mkdirs() }
            .writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
        onRoot().performMouseInput { release() }
        settle()
        assertTrue(events.any { it is BoardIntent.PreviewDrop && it.status == TaskStatus.DONE }, events.toString())
        assertTrue(events.contains(BoardIntent.Drop), events.toString())
        assertTrue(events.none { it is BoardIntent.Edit }, events.toString())
        onNodeWithTag("dragged-card").assertDoesNotExist()
        onNodeWithTag("drop-gap").assertDoesNotExist()
        events.clear()

        // With a finger the same; released outside every column the card goes back, not moved.
        onRoot().performTouchInput {
            down(source)
            advanceEventTime(800)
            moveTo(androidx.compose.ui.geometry.Offset(5f, 5f), delayMillis = 100)
            up()
        }
        settle()
        assertTrue(events.contains(BoardIntent.CancelDrag), events.toString())
        assertFalse(events.contains(BoardIntent.Drop))
        events.clear()

        // The handle starts a drag at once, with no hold; released in Done, the card moves there.
        val handle = onNodeWithTag("drag-first").fetchSemanticsNode().boundsInRoot.center
        onRoot().performMouseInput {
            moveTo(handle)
            press()
            moveTo(destination)
        }
        mainClock.advanceTimeBy(300)
        waitForIdle()
        assertEquals(BoardIntent.BeginDrag("first"), events.firstOrNull())
        onNodeWithTag("dragged-card").assertExists()
        onRoot().performMouseInput { release() }
        settle()
        assertTrue(events.any { it is BoardIntent.PreviewDrop && it.status == TaskStatus.DONE }, events.toString())
        assertTrue(events.contains(BoardIntent.Drop), events.toString())
        events.clear()
        // Pressed and released on the handle without moving: nothing is moved.
        onRoot().performMouseInput {
            moveTo(handle)
            press()
            release()
        }
        settle()
        assertTrue(events.contains(BoardIntent.CancelDrag), events.toString())
        assertFalse(events.contains(BoardIntent.Drop))
        events.clear()

        // Escape cancels a drag in progress; releasing afterwards changes nothing.
        onRoot().performTouchInput {
            down(source)
            advanceEventTime(800)
            moveTo(destination, delayMillis = 100)
        }
        mainClock.advanceTimeBy(300)
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.Escape) }
        settle()
        onRoot().performTouchInput { up() }
        settle()
        assertTrue(events.contains(BoardIntent.CancelDrag), events.toString())
        assertFalse(events.contains(BoardIntent.Drop))
        assertNull(state.drag)
    }

    @org.junit.Test(timeout = 30000) fun largeBoardUsesLazyCardsAndPhoneStatusNavigation() = runDesktopComposeUiTest(width = 390, height = 844) {
        val tasks = (1..1500).map { task(it.toString()) }
        var state by mutableStateOf(TaskBoardState(tasks = tasks, loading = false))
        setContent { TaskBoardScreen(state) { intent ->
            if (intent is BoardIntent.SelectStatus) state = state.copy(selectedStatus = intent.status)
        } }
        onNodeWithText("Task 1").assertExists()
        onNodeWithText("Task 1500").assertDoesNotExist()
        onNodeWithText("Done (0)").performClick()
        onNodeWithTag("column-DONE").assertExists()
        val report = File("build/reports/task-board-phone.png").apply { parentFile.mkdirs() }
        report.writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
    }
    @org.junit.Test(timeout = 30000) fun editorRemainsUsableWithLargeTextAndSaveFailure() = runDesktopComposeUiTest(width = 390, height = 844) {
        var state by mutableStateOf(TaskBoardState(loading = false, editor = TaskEditor(null, TaskDraft("Retained draft", notes = "Retained notes")), error = "Could not save. Try again."))
        val events = mutableListOf<BoardIntent>()
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, 1.8f)
            ) {
                TaskBoardScreen(state) { intent ->
                    events.add(intent)
                    if (intent is BoardIntent.Draft) state = state.copy(editor = state.editor?.copy(draft = intent.draft))
                }
            }
        }
        onNodeWithTag("task-title").assertTextContains("Retained draft")
        onNodeWithText("Save task").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(events.contains(BoardIntent.Save))
        onNodeWithText("Could not save. Try again.").assertExists()
    }

    @org.junit.Test(timeout = 30000) fun dragContinuesWhenSourceCardScrollsOffscreen() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val tasks = (1..40).map { task(it.toString()) }
        var state by mutableStateOf(TaskBoardState(tasks = tasks, loading = false))
        val events = mutableListOf<BoardIntent>()
        setContent { TaskBoardScreen(state) { event ->
            events.add(event)
            state = when (event) {
                is BoardIntent.BeginDrag -> state.copy(drag = DragPreview(event.id))
                is BoardIntent.PreviewDrop -> state.copy(drag = state.drag?.copy(status = event.status, beforeId = event.beforeId))
                BoardIntent.Drop, BoardIntent.CancelDrag -> state.copy(drag = null)
                else -> state
            }
        } }
        val source = onNodeWithTag("drag-1").fetchSemanticsNode().boundsInRoot.center
        val column = onNodeWithTag("column-TODO").fetchSemanticsNode().boundsInRoot
        mainClock.autoAdvance = false
        onRoot().performTouchInput {
            down(source)
            advanceEventTime(1_100)
            moveTo(androidx.compose.ui.geometry.Offset(column.center.x, column.bottom - 12f), delayMillis = 100)
        }
        mainClock.advanceTimeBy(1600)
        onRoot().performTouchInput { up() }
        mainClock.autoAdvance = true
        waitForIdle()
        assertTrue(events.contains(BoardIntent.Drop))
        assertFalse(events.contains(BoardIntent.CancelDrag))
        assertTrue(events.filterIsInstance<BoardIntent.PreviewDrop>().any { it.beforeId?.toIntOrNull()?.let { id -> id > 5 } == true }, events.toString())
    }

}
