package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import com.indagium.ui.holiday.muertos.MuertosTheme
import com.indagium.ui.holiday.muertos.muertosLidsClosed
import com.indagium.ui.holiday.muertos.wingFlap
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MuertosVisualTest {
    private val theme = MuertosTheme

    private fun companion(t: Float) = theme.companionFrame(t, true)

    private fun scene(t: Float) = theme.sceneFrame(t, true)

    @Test fun theStillFrameIsCalm() {
        // Flags at rest: no sway, so the still scene is the unrotated flags (the first flag's top-left corner is solid).
        val corner = scene(HOLIDAY_STILL_TIME).toPixelMap()[97, 6]
        assertEquals(0xFFe6007e.toInt(), corner.toArgb(), "the first flag hangs straight")
        // Smoke is visible and eyes open in the still frame.
        assertTrue(steamOpacity(.35f) > .7f)
        assertFalse(muertosLidsClosed(HOLIDAY_STILL_TIME))
    }

    @Test fun theLidsCloseOnlyDuringTheBlinkWindow() {
        assertTrue(muertosLidsClosed(4.95f))
        assertFalse(muertosLidsClosed(1f))
        assertFalse(muertosLidsClosed(5.1f))
        // 4.95 s and 12.55 s are at the same point of the 7.6 s sway; only the first has the eyelids drawn over the eyes.
        val eyes = Rect(80f, 105f, 160f, 150f)
        assertTrue(differsIn(companion(4.95f), companion(12.55f), eyes), "closed eyelids cover the eyes at 4.95 s")
        assertFalse(differsIn(companion(1f), companion(1f + 7.6f), eyes), "no blink away from the window")
    }

    @Test fun animationCurvesFollowTheKeyframes() {
        assertEquals(.5f, easeInOut(.5f), .001f)
        assertEquals(1f, glowFlicker(0f), .001f)
        assertEquals(.78f, glowFlicker(.07f * 2.6f), .001f)
        assertEquals(.58f, wingFlap(.75f), .001f)
        assertEquals(1f, wingFlap(0f), .001f)
        assertEquals(1f, wingFlap(1.5f), .001f)
        assertTrue(abs(flameShape(1.1f * .25f, 1).first - 1.14f) < .001f)
    }

    @Test fun everySvgLayerLoadsAndRendersSomething() {
        for ((name, w, h) in listOf(
            Triple("picture-back", 300, 420), Triple("picture-front", 300, 420), Triple("companion", 240, 240),
            Triple("companion-lids", 240, 240), Triple("monarch-wings", 64, 48),
        )) {
            val svg = holidaySvg("muertos", name)
            val pixels = renderBitmap(w, h) { drawSvg(svg) }.toPixelMap()
            val painted = (0 until h step 2).sumOf { y -> (0 until w step 2).count { x -> pixels[x, y].alpha > 0f } }
            assertTrue(painted > 20, "$name renders (painted $painted)")
        }
    }

    @Test fun sceneKeepsTheGapOverTheAppNameAndDropsGroupsInANarrowBand() {
        val painter = theme.tabScene
        val wide = painter.layout(Rect(0f, 0f, 1600f, 30f)).elementBounds.size
        val narrow = painter.layout(Rect(0f, 0f, 700f, 30f)).elementBounds.size
        assertEquals(8, wide, "two sides of four groups")
        assertTrue(narrow in 1 until wide, "a narrower band drops whole groups ($narrow of $wide)")
        val pixels = scene(HOLIDAY_STILL_TIME).toPixelMap()
        // Over the app name (690..910) only the wire is drawn, at the top.
        assertTrue((10 until 30).all { y -> (700 until 900).all { x -> pixels[x, y].alpha == 0f } }, "no flag over the app name")
    }
}
