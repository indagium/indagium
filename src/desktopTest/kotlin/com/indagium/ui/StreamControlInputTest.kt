@file:Suppress("MagicNumber")

package com.indagium.ui

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamControlInputTest {
    // A 160x90 picture in a 400x400 box is drawn 400x225, centred: rows 87.5..312.5 are the picture. The screen is 1280x720.
    private fun map(x: Float, y: Float, clamp: Boolean = false) = mapViewportToControl(400f, 400f, 160, 90, 1280, 720, x, y, clamp)

    @Test
    fun theViewportPositionMapsThroughTheLetterboxToTheControlScreen() {
        assertEquals(ControlPoint(640, 360), map(200f, 200f))
        assertEquals(ControlPoint(0, 0), map(0f, 87.5f))
        assertEquals(ControlPoint(1279, 719), map(399.99f, 312.4f))
        assertEquals(ControlPoint(320, 180), map(100f, 143.75f))
    }

    @Test
    fun aPositionInTheLetterboxIsIgnoredUnlessClamped() {
        assertNull(map(200f, 80f))
        assertNull(map(200f, 313f))
        assertNull(map(-1f, 200f))
        assertNull(map(400f, 200f))
        assertEquals(ControlPoint(640, 0), map(200f, 10f, clamp = true))
        assertEquals(ControlPoint(1279, 719), map(900f, 900f, clamp = true))
        assertEquals(ControlPoint(0, 360), map(-50f, 200f, clamp = true))
    }

    @Test
    fun aTallPictureIsLetterboxedLeftAndRightAndAScreenOfAnotherSizeScales() {
        // 90x160 portrait frame in 400x400: drawn 225x400, left 87.5. The control screen is half the frame's pixel size.
        fun portrait(x: Float, y: Float) = mapViewportToControl(400f, 400f, 90, 160, 45, 80, x, y)
        assertEquals(ControlPoint(23, 40), portrait(200f, 200f))
        assertNull(portrait(80f, 200f))
        assertEquals(ControlPoint(0, 0), portrait(87.5f, 0f))
    }

    @Test
    fun degenerateSizesMapToNothing() {
        assertNull(mapViewportToControl(0f, 400f, 160, 90, 1280, 720, 1f, 1f))
        assertNull(mapViewportToControl(400f, 400f, 0, 90, 1280, 720, 1f, 1f))
        assertNull(mapViewportToControl(400f, 400f, 160, 90, 0, 720, 1f, 1f))
    }

    @Test
    fun aShortQuickPressIsATapAndAnythingElseASwipeWithAClampedDuration() {
        assertEquals(ControlGesture.Tap, classifyControlGesture(10f, 10f, 15f, 14f, 120))
        assertEquals(ControlGesture.Tap, classifyControlGesture(10f, 10f, 10f, 10f, 499))
        assertEquals(ControlGesture.Swipe(500), classifyControlGesture(10f, 10f, 10f, 10f, 500))
        assertEquals(ControlGesture.Swipe(100), classifyControlGesture(10f, 10f, 30f, 10f, 30))
        assertEquals(ControlGesture.Swipe(800), classifyControlGesture(10f, 10f, 200f, 10f, 800))
        assertEquals(ControlGesture.Swipe(3_000), classifyControlGesture(10f, 10f, 200f, 10f, 9_000))
        assertIs<ControlGesture.Swipe>(classifyControlGesture(0f, 0f, 10f, 0f, 50), "10 px is not under 10 px")
    }

    @Test
    fun keysThatDoNotFitMoveIntoTheMenuInOrder() {
        val keys = listOf("HOME", "BACK", "POWER", "ENTER", "MENU", "ESCAPE", "VOLUME_UP")
        assertEquals(keys.size, visibleControlKeyCount(keys, 1_000f))
        val few = visibleControlKeyCount(keys, 150f)
        assertTrue(few in 1 until keys.size, "some fit, the rest overflow: $few")
        assertEquals(0, visibleControlKeyCount(keys, 10f))
        assertEquals(0, visibleControlKeyCount(emptyList(), 0f))
    }
}
