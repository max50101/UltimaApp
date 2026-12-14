package app.ultima.desktop

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import app.ultima.domain.EmulatorWindowBounds
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmulatorWindowTest {
    /** The first size of an emulator's window (ADR-040) follows the screen's shape and fits the display. */
    @Test
    fun theFirstSizeOfAWindowTakesMostOfTheHeightAndKeepsTheScreensShape() {
        // A phone on an ordinary display: four fifths of the height, as narrow as the phone is.
        val (width, height) = emulatorWindowSize(1080, 2400, 1920, 1040)
        assertEquals(832, height)
        assertTrue(width in 300..360, "$width")

        // A tablet on its side would be wider than a narrow display: the width decides instead.
        val (wide, low) = emulatorWindowSize(2560, 1600, 1000, 1040)
        assertEquals(800, wide)
        assertTrue(low in 600..700, "$low")

        // A size that says nothing still gives a window that can be used.
        val (least, lowest) = emulatorWindowSize(0, 0, 0, 0)
        assertTrue(least >= 300 && lowest >= 360, "$least $lowest")
    }

    @Test
    fun restoredWindowsFollowTheirDisplayOrMoveBackToTheMainOneWhenUnplugged() {
        val main = Rectangle(0, 30, 1440, 840)
        val left = Rectangle(-1920, 0, 1920, 1080)
        val saved = EmulatorWindowBounds(-1300, 140, 400, 900, true)
        assertEquals(saved, fitEmulatorWindow(saved, listOf(main, left), main))
        assertEquals(saved.copy(x = 0, y = 30, height = 840), fitEmulatorWindow(saved, listOf(main), main))
        val straddling = saved.copy(x = -60, y = -100, height = 720)
        assertEquals(straddling.copy(x = 0, y = 30), fitEmulatorWindow(straddling, listOf(left, main), main))
    }

    @Test
    fun twoEmulatorsAtTheSameEdgeGetSeparateWindowsEvenAfterRestore() {
        val display = Rectangle(0, 25, 1440, 850)
        val first = EmulatorWindowBounds(1090, 80, 350, 720, true)
        val second = fitEmulatorWindow(first.copy(y = 112), listOf(display), display, listOf(first))
        assertEquals(first.copy(x = 740, y = 112), second)
        assertEquals(second, fitEmulatorWindow(second, listOf(display), display, listOf(first)))
        val left = Rectangle(-1440, 0, 1440, 900)
        val saved = first.copy(x = -350)
        assertEquals(saved.copy(x = -700), fitEmulatorWindow(saved, listOf(left, display), display, listOf(saved)))
        // Two landscape windows can fit above one another instead.
        val wide = first.copy(x = 0, y = 25, width = 900, height = 400)
        assertEquals(wide.copy(y = 425), fitEmulatorWindow(wide, listOf(display), display, listOf(wide)))
    }

    @Test
    fun openingASecondWindowRaisesTheFirstAndShowRestoresOnlyTheRequestedWindow() {
        org.junit.Assume.assumeFalse(GraphicsEnvironment.isHeadless())
        SwingUtilities.invokeAndWait {
            val raised = mutableListOf<String>()
            class TestFrame(val label: String) : Frame() {
                var flags = NORMAL
                override fun isShowing() = true
                override fun getExtendedState() = flags
                override fun setExtendedState(state: Int) { flags = state }
                override fun toFront() { raised += label }
                override fun requestFocus() = Unit
            }
            val first = TestFrame("first")
            val second = TestFrame("second")
            val windows = EmulatorWindows()
            windows.register("one", first)
            windows.register("two", second)
            windows.opened("two", second)
            assertEquals(listOf("first", "second"), raised)
            raised.clear()
            first.flags = Frame.ICONIFIED or Frame.MAXIMIZED_BOTH
            windows.opened("two", second)
            assertEquals(listOf("second"), raised)
            windows.show("one")
            assertEquals(Frame.MAXIMIZED_BOTH, first.flags)
            assertEquals(listOf("second", "first"), raised)
            windows.unregister("one", first)
            windows.show("one")
            assertEquals(2, raised.size)
        }
    }

    @Test
    fun temporaryPlacementAndDialogsPreserveNormalBoundsAndTheUsersChoice() {
        val window = WindowState(size = DpSize(410.dp, 810.dp))
        val place = EmulatorWindowPlace(window, onTop = true)
        assertNull(place.bounds(null))
        window.position = WindowPosition(30.dp, 60.dp)
        val normal = EmulatorWindowBounds(30, 60, 410, 810, true)
        assertEquals(normal, place.bounds(null))
        assertFalse(place.aboveMain(mainOverlay = true))
        assertTrue(place.aboveMain(mainOverlay = false))
        window.isMinimized = true
        window.position = WindowPosition((-32000).dp, (-32000).dp)
        assertEquals(normal, place.bounds(normal))
        window.isMinimized = false
        window.placement = WindowPlacement.Maximized
        window.size = DpSize(1920.dp, 1080.dp)
        place.top = false
        assertEquals(normal.copy(onTop = false), place.bounds(normal))
        assertFalse(place.aboveMain(mainOverlay = false))
    }
}
