package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toPixelMap
import com.indagium.ui.holiday.thanksgiving.ThanksTheme
import com.indagium.ui.holiday.thanksgiving.geeseTravel
import com.indagium.ui.holiday.thanksgiving.gooseFlap
import com.indagium.ui.holiday.thanksgiving.thanksLidsClosed
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThanksVisualTest {
    private val theme = ThanksTheme

    private fun companion(t: Float) = theme.companionFrame(t, true)

    @Test fun theStillFrameHasOpenEyes() {
        assertFalse(thanksLidsClosed(HOLIDAY_STILL_TIME))
    }

    @Test fun theLidsCloseOnlyDuringTheBlinkWindow() {
        assertTrue(thanksLidsClosed(4.95f))
        assertFalse(thanksLidsClosed(1f))
        assertFalse(thanksLidsClosed(5.1f))
        // 4.95 s and 12.75 s are at the same point of the 2.6 s head bob (7.8 s is three of them); only the first has the lids drawn.
        // The region is the left eye itself, which only the head (not the fanning tail behind it) paints.
        val eyes = Rect(104f, 89f, 116f, 101f)
        assertTrue(differsIn(companion(4.95f), companion(12.75f), eyes), "closed eyelids cover the eyes at 4.95 s")
        assertFalse(differsIn(companion(1f), companion(1f + 7.8f), eyes), "no blink away from the window")
    }

    @Test fun animationCurvesFollowTheKeyframes() {
        assertEquals(1f, gooseFlap(0f), .001f)
        assertEquals(.45f, gooseFlap(.45f), .001f)
        assertEquals(1f, gooseFlap(.9f), .001f)
        assertEquals(-120f, geeseTravel(0f), .001f)
        assertEquals(55f, geeseTravel(8f), .001f)
        assertEquals(-120f, geeseTravel(16f), .01f)
    }

    @Test fun everySvgLayerLoadsAndRendersSomething() {
        val layers = listOf(
            Triple("picture-back", 300, 420), Triple("picture-window", 300, 420), Triple("picture-room", 300, 420),
            Triple("companion-tail", 240, 240), Triple("companion-body", 240, 240), Triple("companion-head", 240, 240),
            Triple("companion-lids", 240, 240),
        ) + listOf(
            "scene-far-dark", "scene-far-light", "scene-near-dark", "scene-near-light", "scene-bales", "scene-shocks", "scene-barn",
        ).map { Triple(it, 1600, 30) } + (0..5).map { Triple("scene-wheat-$it", 1600, 30) }
        for ((name, w, h) in layers) {
            val svg = holidaySvg("thanksgiving", name)
            val pixels = renderBitmap(w, h) { drawSvg(svg) }.toPixelMap()
            val painted = (0 until h).sumOf { y -> (0 until w step 2).count { x -> pixels[x, y].alpha > 0f } }
            assertTrue(painted > 20, "$name renders (painted $painted)")
        }
    }

    @Test fun sceneSunStaysRoundBesideTheBarnInANarrowBand() {
        val painter = theme.tabScene
        val layout = painter.layout(Rect(0f, 0f, 700f, 30f))
        val sun = layout.elementBounds.first()
        assertEquals(sun.width, 48f, .01f, "the sun's box keeps its design width (it is not stretched with the fields)")
        assertTrue(sun.right <= 700f && sun.left > 0f, "the sun is placed right-aligned with the barn")
    }

    @Test fun sceneDropsWholeElementsInANarrowBand() {
        val painter = theme.tabScene
        assertEquals(5, painter.layout(Rect(0f, 0f, 1600f, 30f)).elementBounds.size, "the sun, bales, shocks, barn and wheat")
        val narrow = painter.layout(Rect(0f, 0f, 400f, 30f)).elementBounds.size
        assertTrue(narrow in 1 until 5, "a narrower band drops the leftmost whole elements ($narrow of 5)")
        // The fields are a backdrop: they are drawn whatever the band, even with every element dropped.
        val tiny = Rect(0f, 0f, 100f, 30f)
        assertEquals(0, painter.layout(tiny).elementBounds.size)
        val pixels = renderBitmap(100, 30) { painter.drawFrame(this, painter.layout(tiny), true, 2.4f) }.toPixelMap()
        assertTrue((0 until 100).any { x -> pixels[x, 29].alpha > 0f }, "the near field still runs along the bottom")
    }
}
