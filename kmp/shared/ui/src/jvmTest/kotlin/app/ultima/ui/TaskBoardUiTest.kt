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

    @org.junit.Test(timeout = 30000) fun dragPreviewCancelDoesNotCommitAndDropUsesDestination() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val first = task("first")
        var state by mutableStateOf(TaskBoardState(tasks = listOf(first), loading = false))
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
        val source = onNodeWithTag("drag-first").fetchSemanticsNode().boundsInRoot.center
        val destination = onNodeWithTag("column-DONE").fetchSemanticsNode().boundsInRoot.center
        onRoot().performTouchInput {
            down(source)
            advanceEventTime(700)
            moveTo(destination, delayMillis = 100)
            cancel()
        }
        waitForIdle()
        assertTrue(events.any { it is BoardIntent.BeginDrag })
        assertFalse(events.contains(BoardIntent.Drop))
        onRoot().performTouchInput {
            down(source)
            advanceEventTime(700)
            moveTo(destination, delayMillis = 100)
            up()
        }
        waitForIdle()
        assertTrue(events.any { it is BoardIntent.PreviewDrop && it.status == TaskStatus.DONE }, events.toString())
        assertTrue(events.contains(BoardIntent.Drop))
        events.clear()
        onRoot().performTouchInput {
            down(source)
            advanceEventTime(700)
            moveTo(androidx.compose.ui.geometry.Offset(100f, 100f), delayMillis = 100)
            up()
        }
        waitForIdle()
        assertNull(events.filterIsInstance<BoardIntent.PreviewDrop>().lastOrNull()?.status)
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
            advanceEventTime(700)
            moveTo(androidx.compose.ui.geometry.Offset(column.center.x, column.bottom - 12f), delayMillis = 100)
        }
        mainClock.advanceTimeBy(1600)
        onRoot().performTouchInput { up() }
        mainClock.autoAdvance = true
        waitForIdle()
        assertTrue(events.contains(BoardIntent.Drop))
        assertFalse(events.contains(BoardIntent.CancelDrag))
        assertTrue(events.filterIsInstance<BoardIntent.PreviewDrop>().any { it.beforeId?.toIntOrNull()?.let { id -> id > 5 } == true })
    }

}
