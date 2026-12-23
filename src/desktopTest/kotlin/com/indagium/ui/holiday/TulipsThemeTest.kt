package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.indagium.model.HolidayPack
import org.junit.Test
import kotlin.test.*

class TulipsThemeTest {
    private val theme get() = HOLIDAY_THEMES.getValue(HolidayPack.TULIPS)

    @Test fun usesItsOwnPalettes() {
        assertEquals(Color(0xFF283027), theme.palette(true).bg)
        assertEquals(Color(0xFFe1e6d9), theme.palette(false).bg)
        assertEquals(Color(0xFFb48cf0), theme.palette(true).ac)
        assertEquals(Color(0xFF7a2fbf), theme.palette(false).ac)
    }

    @Test fun bouquetDividerUsesAllFiveReferenceColors() {
        val expected = listOf(0xFF7b2fbf, 0xFFd4252e, 0xFFf2d21c, 0xFFe46a9a, 0xFF6fb33f).map { Color(it) }
        for (dark in listOf(true, false)) assertEquals(expected, theme.tileDividerGradient(dark))
        assertNull(theme.tileDividerColors(true), "the bouquet uses a smooth gradient rather than three hard segments")
    }

    @Test fun paintingGroundDoesNotChangeWithTheApplicationBackground() {
        val picture = assertNotNull(theme.picture)
        val companion = assertNotNull(theme.companion)

        fun render(background: Color, companionArt: Boolean): ImageBitmap {
            val bitmap = ImageBitmap(300, 420)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(300f, 420f)) {
                drawRect(background)
                if (companionArt) companion.draw(this, 0f, true) else picture.draw(this, 0f, true)
            }
            return bitmap
        }
        for (companionArt in listOf(false, true)) {
            val black = render(Color.Black, companionArt).toPixelMap()
            val white = render(Color.White, companionArt).toPixelMap()
            // The picture's outer 48 units fade into the window on purpose (feathered edges), so its samples sit inside them.
            val samples = if (companionArt) listOf(80 to 100, 120 to 60, 180 to 120)
            else listOf(70 to 70, 150 to 70, 230 to 200)
            for ((x, y) in samples) assertEquals(black[x, y].toArgb(), white[x, y].toArgb(),
                "the painting's sage ground must cover the application background")
        }
    }
}
