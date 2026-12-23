package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.indagium.model.HolidayIntensity
import com.indagium.model.HolidayMode
import com.indagium.model.HolidayPack
import com.indagium.model.HolidaySettings
import org.junit.Test
import kotlin.test.*

class CoffeeBearThemeTest {
    private val theme get() = HOLIDAY_THEMES.getValue(HolidayPack.COFFEE_BEAR)

    @Test fun usesItsOwnPalettes() {
        assertEquals(Color(0xFF0f1b2b), theme.palette(true).bg)
        assertEquals(Color(0xFFf6f3ea), theme.palette(false).bg)
        assertEquals(Color(0xFFff7466), theme.palette(true).ac)
        assertEquals(Color(0xFFc8322b), theme.palette(false).ac)
    }

    @Test fun northernLightsCanBeSwitchedOffIndependentlyAndRemainStillAtOffIntensity() {
        val lights = theme.effects.filterIsInstance<HolidaySceneEffect>().single()
        val settings = HolidaySettings(mode = HolidayMode.ALWAYS, pack = HolidayPack.COFFEE_BEAR, intensity = HolidayIntensity.OFF)
        assertTrue(resolveHolidayEffects(settings, theme).activeEffects.any { it.id == lights.id })
        assertFalse(resolveHolidayEffects(settings.copy(effectToggles = mapOf(lights.id to false)), theme).activeEffects.any { it.id == lights.id })
        val scene = assertNotNull(theme.tabScene)
        val layout = scene.layout(Rect(0f, 0f, 1600f, 30f))

        fun frame(on: Boolean): ImageBitmap = ImageBitmap(1600, 30).also { bitmap ->
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(1600f, 30f)) {
                scene.drawFrame(this, layout, true, HOLIDAY_STILL_TIME, if (on) setOf(lights.id) else emptySet())
            }
        }
        val on = frame(true).toPixelMap(); val off = frame(false).toPixelMap()
        assertTrue((0 until 1600).any { x -> (0 until 30).any { y -> on[x, y].toArgb() != off[x, y].toArgb() } }, "the scene honors the northern-lights switch")
    }
}
