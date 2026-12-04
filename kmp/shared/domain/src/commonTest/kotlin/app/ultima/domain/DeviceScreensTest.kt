package app.ultima.domain

import kotlin.test.*

class DeviceScreensTest {
    @Test
    fun aTouchIsAcceptableOnlyInsideTheScreen() {
        for (inside in listOf(0f to 0f, 1f to 1f, 0.5f to 0.25f))
            assertTrue(ScreenInput.Touch(TouchPhase.DOWN, inside.first, inside.second).acceptable)
        val outside =
            listOf(
                -0.01f to 0.5f,
                0.5f to 1.01f,
                Float.NaN to 0.5f,
                0.5f to Float.NaN,
                Float.POSITIVE_INFINITY to 0.5f,
                0.5f to Float.NEGATIVE_INFINITY,
            )
        for ((x, y) in outside)
            for (phase in TouchPhase.entries)
                assertFalse(ScreenInput.Touch(phase, x, y).acceptable, "$phase $x $y")
    }

    @Test
    fun aTextIsAcceptableOnlyWhenNotEmptyAndWithinTheLimit() {
        assertTrue(ScreenInput.Text("a").acceptable)
        assertTrue(ScreenInput.Text("x".repeat(SCREEN_TEXT_LIMIT)).acceptable)
        assertFalse(ScreenInput.Text("").acceptable)
        assertFalse(ScreenInput.Text("x".repeat(SCREEN_TEXT_LIMIT + 1)).acceptable)
    }

    @Test
    fun everyNamedKeyIsAcceptableAndNothingIsOnByDefault() {
        for (key in ScreenKey.entries) assertTrue(ScreenInput.Key(key).acceptable)
        val preferences = DeviceScreenPreferences()
        assertFalse(preferences.offer)
        assertFalse(preferences.control)
        assertNull(preferences.toolsPath)
    }

    @Test
    fun aTurnOfTheWheelIsAcceptableOnlyOnTheScreenAndWithinTheLimit() {
        assertTrue(ScreenInput.Scroll(0.5f, 0.5f, 0f, 1f).acceptable)
        assertTrue(ScreenInput.Scroll(0f, 1f, -SCREEN_SCROLL_LIMIT, SCREEN_SCROLL_LIMIT).acceptable)
        for (bad in
            listOf(
                ScreenInput.Scroll(0.5f, 0.5f, 0f, 0f),
                ScreenInput.Scroll(1.1f, 0.5f, 0f, 1f),
                ScreenInput.Scroll(0.5f, Float.NaN, 0f, 1f),
                ScreenInput.Scroll(0.5f, 0.5f, Float.NaN, 1f),
                ScreenInput.Scroll(0.5f, 0.5f, 0f, Float.POSITIVE_INFINITY),
                ScreenInput.Scroll(0.5f, 0.5f, 0f, SCREEN_SCROLL_LIMIT + 1),
            ))
            assertFalse(bad.acceptable, bad.toString())
    }
}
