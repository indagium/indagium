package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.indagium.ui.holiday.cozy.COZY_COMPANION
import com.indagium.ui.holiday.cozy.COZY_PICTURE
import com.indagium.ui.holiday.cozy.COZY_TITLE
import com.indagium.ui.holiday.devday.DEV_DAY_COMPANION
import com.indagium.ui.holiday.devday.DEV_DAY_PICTURE
import com.indagium.ui.holiday.devday.DEV_DAY_TITLE
import com.indagium.ui.holiday.newyear.NEW_YEAR_COMPANION
import com.indagium.ui.holiday.newyear.NEW_YEAR_PICTURE
import com.indagium.ui.holiday.newyear.NEW_YEAR_TITLE
import com.indagium.ui.holiday.retro.RETRO_COMPANION
import com.indagium.ui.holiday.retro.RETRO_PICTURE
import com.indagium.ui.holiday.retro.RETRO_TITLE
import com.indagium.ui.holiday.snow.FIRST_SNOW_COMPANION
import com.indagium.ui.holiday.snow.FIRST_SNOW_PICTURE
import com.indagium.ui.holiday.snow.FIRST_SNOW_TITLE
import com.indagium.ui.holiday.trace.TRACE_BAY_COMPANION
import com.indagium.ui.holiday.trace.TRACE_BAY_PICTURE
import com.indagium.ui.holiday.trace.TRACE_BAY_TITLE
import com.indagium.ui.holiday.trace.TRACE_COAST_COMPANION
import com.indagium.ui.holiday.trace.TRACE_COAST_PICTURE
import com.indagium.ui.holiday.trace.TRACE_COAST_TITLE
import com.indagium.ui.holiday.trace.TRACE_DUSK_COMPANION
import com.indagium.ui.holiday.trace.TRACE_DUSK_PICTURE
import com.indagium.ui.holiday.trace.TRACE_DUSK_TITLE
import com.indagium.ui.holiday.trace.TRACE_KEYS_COMPANION
import com.indagium.ui.holiday.trace.TRACE_KEYS_PICTURE
import com.indagium.ui.holiday.trace.TRACE_KEYS_TITLE
import com.indagium.ui.holiday.trace.TRACE_PARK_COMPANION
import com.indagium.ui.holiday.trace.TRACE_PARK_PICTURE
import com.indagium.ui.holiday.trace.TRACE_PARK_TITLE
import com.indagium.ui.holiday.xmas.XMAS_COMPANION
import com.indagium.ui.holiday.xmas.XMAS_PICTURE
import com.indagium.ui.holiday.xmas.XMAS_TITLE

/** Draws [draw] into a fresh transparent [w] x [h] bitmap at [density] (1 design unit = [density] pixels is the caller's business). */
internal fun renderBitmap(w: Int, h: Int, density: Float = 1f, draw: DrawScope.() -> Unit): ImageBitmap = ImageBitmap(w, h).also {
    CanvasDrawScope().draw(Density(density), LayoutDirection.Ltr, Canvas(it), Size(w.toFloat(), h.toFloat()), draw)
}

/** The bounding box of the pixels that differ between [a] and [b] (same size), or null when they are identical. */
internal fun differingBounds(a: ImageBitmap, b: ImageBitmap): Rect? {
    val pa = a.toPixelMap()
    val pb = b.toPixelMap()
    var left = a.width
    var top = a.height
    var right = -1
    var bottom = -1
    for (y in 0 until a.height) {
        for (x in 0 until a.width) {
            if (pa[x, y].toArgb() != pb[x, y].toArgb()) {
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
        }
    }
    return if (right < 0) null else Rect(left.toFloat(), top.toFloat(), right + 1f, bottom + 1f)
}

/** How many pixels of [image] are not fully transparent. */
internal fun paintedPixels(image: ImageBitmap): Int {
    val pixels = image.toPixelMap()
    var n = 0
    for (y in 0 until image.height) for (x in 0 until image.width) if (pixels[x, y].alpha > 0f) n++
    return n
}

/** The generated art of one of the packs the layered painter serves. */
internal class GeneratedArt(
    val folder: String,
    val picture: List<HolidayArtLayer>,
    val companion: List<HolidayArtLayer>,
    val title: List<HolidayBandItem>,
)

internal val GENERATED_ARTS: List<GeneratedArt> = listOf(
    GeneratedArt("snow", FIRST_SNOW_PICTURE, FIRST_SNOW_COMPANION, FIRST_SNOW_TITLE),
    GeneratedArt("cozy", COZY_PICTURE, COZY_COMPANION, COZY_TITLE),
    GeneratedArt("xmas", XMAS_PICTURE, XMAS_COMPANION, XMAS_TITLE),
    GeneratedArt("newyear", NEW_YEAR_PICTURE, NEW_YEAR_COMPANION, NEW_YEAR_TITLE),
    GeneratedArt("retro", RETRO_PICTURE, RETRO_COMPANION, RETRO_TITLE),
    GeneratedArt("devday", DEV_DAY_PICTURE, DEV_DAY_COMPANION, DEV_DAY_TITLE),
    GeneratedArt("trace/coast", TRACE_COAST_PICTURE, TRACE_COAST_COMPANION, TRACE_COAST_TITLE),
    GeneratedArt("trace/bay", TRACE_BAY_PICTURE, TRACE_BAY_COMPANION, TRACE_BAY_TITLE),
    GeneratedArt("trace/keys", TRACE_KEYS_PICTURE, TRACE_KEYS_COMPANION, TRACE_KEYS_TITLE),
    GeneratedArt("trace/park", TRACE_PARK_PICTURE, TRACE_PARK_COMPANION, TRACE_PARK_TITLE),
    GeneratedArt("trace/dusk", TRACE_DUSK_PICTURE, TRACE_DUSK_COMPANION, TRACE_DUSK_TITLE),
)

/** Every layer of [this] art: picture, companion and both palettes of every title item. */
internal fun GeneratedArt.allLayers(): List<HolidayArtLayer> = picture + companion + title.flatMap { listOf(it.dark, it.light) }

/** [this] theme's filter picture at [t] seconds, in its design size. */
internal fun HolidayTheme.pictureFrame(t: Float, dark: Boolean): ImageBitmap {
    val painter = checkNotNull(picture) { "$pack has no picture" }
    return renderBitmap(painter.designWidthDp.toInt(), painter.designHeightDp.toInt()) { painter.draw(this, t, dark) }
}

/** [this] theme's Notes-corner figure at [t] seconds, in its design size. */
internal fun HolidayTheme.companionFrame(t: Float, dark: Boolean): ImageBitmap {
    val painter = checkNotNull(companion) { "$pack has no companion" }
    return renderBitmap(painter.designWidthDp.toInt(), painter.designHeightDp.toInt()) { painter.draw(this, t, dark) }
}

/** [this] theme's title-bar scene at [t] seconds on a transparent [width] x 30 band. */
internal fun HolidayTheme.sceneFrame(t: Float, dark: Boolean, width: Int = 1600): ImageBitmap {
    val painter = checkNotNull(tabScene) { "$pack has no title-bar scene" }
    val layout = painter.layout(Rect(0f, 0f, width.toFloat(), 30f))
    return renderBitmap(width, 30) { painter.drawFrame(this, layout, dark, t) }
}

/** Whether any pixel inside [region] differs between [a] and [b]. */
internal fun differsIn(a: ImageBitmap, b: ImageBitmap, region: Rect): Boolean {
    val pa = a.toPixelMap()
    val pb = b.toPixelMap()
    return (region.top.toInt() until region.bottom.toInt()).any { y ->
        (region.left.toInt() until region.right.toInt()).any { x -> pa[x, y].toArgb() != pb[x, y].toArgb() }
    }
}

/** The kinds of tile rule [this] theme provides in a palette; empty means the plain divider. */
internal fun HolidayTheme.tileRuleKinds(dark: Boolean): List<String> = listOfNotNull(
    "colors".takeIf { tileDividerColors(dark) != null },
    "gradient".takeIf { tileDividerGradient(dark) != null },
    "dashes".takeIf { tileDividerDashes(dark) != null },
    "blocks".takeIf { tileDividerBlocks(dark) != null },
    "bands".takeIf { tileDividerBands(dark) != null },
)
