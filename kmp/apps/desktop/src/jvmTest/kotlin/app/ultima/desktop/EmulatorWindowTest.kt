package app.ultima.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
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
}
