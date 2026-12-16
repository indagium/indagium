// The slant, corner radius and line sizes are the design canvas' values (polygon(7px 0, ...), 3 px lines), not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.indagium.model.TabStripPosition
import com.indagium.ui.holiday.HolidayTabOrnament
import com.indagium.ui.holiday.HolidayTabShape
import com.indagium.ui.holiday.snow.withTabFrame

// The Grand Trace tabs' own pieces: the sunset coast's slanted tab, and the coloured lines on the active tab's content edge of the coast, bayside
// and the park.

/**
 * The sunset coast's tab: the design's `clip-path: polygon(7px 0, 100% 0, 100% 100%, 0 100%)` on a tab whose outer corners are 3 px round. The
 * slant is the whole of the leading end: 7 dp in from the end at the outer edge, none at the edge against the content. The other outer corner
 * is rounded by [CORNER_DP]; the edge against the content stays square. On a strip along any edge the tab leads from its top or left.
 */
internal object CoastTabShape : HolidayTabShape {
    /** How far in from the leading end the slant starts at the outer edge. */
    const val CUT_DP = 7f

    /** The radius of the outer corner away from the slant. */
    const val CORNER_DP = 3f

    /** The tab's outline in [size] pixels at [density] pixels per dp for a strip at [position]. */
    fun path(size: Size, density: Float, position: TabStripPosition): Path {
        val w = size.width
        val h = size.height
        val r = (CORNER_DP * density).coerceAtMost(minOf(w, h) / 2f)
        val horizontal = position == TabStripPosition.TOP || position == TabStripPosition.BOTTOM
        val cut = (CUT_DP * density).coerceAtMost(if (horizontal) w else h)
        return Path().apply {
            when (position) {
                TabStripPosition.TOP -> {
                    moveTo(cut, 0f)
                    lineTo(w - r, 0f)
                    arcTo(Rect(w - 2f * r, 0f, w, 2f * r), -90f, 90f, false)
                    lineTo(w, h)
                    lineTo(0f, h)
                }
                TabStripPosition.BOTTOM -> {
                    moveTo(0f, 0f)
                    lineTo(w, 0f)
                    lineTo(w, h - r)
                    arcTo(Rect(w - 2f * r, h - 2f * r, w, h), 0f, 90f, false)
                    lineTo(cut, h)
                }
                TabStripPosition.LEFT -> {
                    moveTo(0f, cut)
                    lineTo(w, 0f)
                    lineTo(w, h)
                    lineTo(r, h)
                    arcTo(Rect(0f, h - 2f * r, 2f * r, h), 90f, 90f, false)
                }
                TabStripPosition.RIGHT -> {
                    moveTo(0f, 0f)
                    lineTo(w, cut)
                    lineTo(w, h - r)
                    arcTo(Rect(w - 2f * r, h - 2f * r, w, h), 0f, 90f, false)
                    lineTo(0f, h)
                }
            }
            close()
        }
    }

    override fun shape(position: TabStripPosition): Shape = object : Shape {
        override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
            Outline.Generic(path(size, density.density, position))
    }
}

/**
 * One coloured line of [TraceEdgeLines]: [thicknessDp] thick, painted by [ink], which gets the palette and the x range of the line (pixels, in the
 * tab frame) so a gradient can run along exactly the line.
 */
internal class TraceLine(val thicknessDp: Float, val ink: (dark: Boolean, from: Float, to: Float) -> Brush)

/**
 * Coloured lines along the active tab's content edge, inside its outline, the first against the edge and each next one just inside the one
 * before (the park's accent line with a moss line inside it): the design's `box-shadow: inset 0 -3px ...`. Drawn in the tab frame like
 * [com.indagium.ui.holiday.retro.NeonGlow]'s bar, so it serves a strip on any edge, and with the tab's own 1 dp gap to its cell's ends.
 * With a [slantDp] (the coast's tab) every line starts where the slanted end is at its height, so none sticks out of the outline.
 */
internal class TraceEdgeLines(private val lines: List<TraceLine>, private val slantDp: Float = 0f) : HolidayTabOrnament {
    override fun draw(scope: DrawScope, position: TabStripPosition, outerEdgePx: Float, dark: Boolean) = with(scope) {
        val dp = 1.dp.toPx()
        val across = if (position == TabStripPosition.TOP || position == TabStripPosition.BOTTOM) size.height else size.width
        val depth = across - outerEdgePx
        withTabFrame(position, outerEdgePx) { length ->
            val left = 1f * dp
            val right = length - 1f * dp
            var inside = 0f
            lines.forEach { line ->
                val thickness = line.thicknessDp * dp
                // The slanted end runs from slantDp in at the outer edge to nothing at the content edge: it is furthest in at the top of this line.
                val start = left + slantDp * dp * ((inside + thickness) / depth).coerceIn(0f, 1f)
                drawRect(line.ink(dark, start, right), Offset(start, depth - inside - thickness), Size(right - start, thickness))
                inside += thickness
            }
        }
    }
}
