// The numbers are the design canvas' own layout (1600 x 900, its tile columns and title bar), not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min

/** The canvas the themes were drawn and scripted on. */
internal const val STAGE_WIDTH = 1600.0
internal const val STAGE_HEIGHT = 900.0

private const val LEFT = 310.0
private const val RIGHT = 1258.0
private const val TOP = 68.0
private const val BOTTOM = 470.0
private const val BAND_HEIGHT = 30.0

/** A smaller content area than this shrinks everything instead of pushing the two corners into each other. */
private const val MIN_WIDTH_DP = 900.0
private const val MIN_HEIGHT_DP = 560.0

/** Below this there is no room to play at all. */
private const val PLAYABLE_WIDTH_DP = 480f
private const val PLAYABLE_HEIGHT_DP = 360f

/** How a stage point lands in the window: `window = origin + unit * stage`. */
internal class PlayPlace(val originX: Float, val originY: Float, val unit: Float) {
    fun localX(px: Float): Float = (px - originX) / unit

    fun localY(py: Float): Float = (py - originY) / unit
}

/** Where the surroundings of x = [x] of the canvas' title bar go in [band]: at the bar's own height, spread over its whole width. */
internal fun aroundTop(band: Rect, x: Double): PlayPlace {
    val size = (band.height / BAND_HEIGHT).toFloat()
    return PlayPlace(band.left + (x / STAGE_WIDTH * band.width).toFloat() - size * x.toFloat(), band.top, size)
}

/**
 * Maps the 1600 x 900 stage onto the real window. The two bottom corners, where the toys live, keep their size and stick to the window's corners;
 * only the empty middle a ball flies through is stretched or squeezed. So a theme's script works in the canvas' coordinates at any window size, and
 * resizing the window never disturbs a game. [content] is the content area and [band] the free part of a top tab bar, both in root pixels.
 */
internal data class PlayFrame(val content: Rect, val band: Rect?, val density: Float) {
    private val shrink = min(1.0, min(content.width / density / MIN_WIDTH_DP, content.height / density / MIN_HEIGHT_DP))

    /** Window pixels per stage unit. */
    val unit: Float = (density * shrink).toFloat()
    private val width: Double = (content.width / unit).toDouble()
    private val height: Double = (content.height / unit).toDouble()
    private val stretchX = (width - (STAGE_WIDTH - RIGHT) - LEFT) / (RIGHT - LEFT)
    private val stretchY = (height - (STAGE_HEIGHT - BOTTOM)) / (BOTTOM - TOP)

    val playable: Boolean get() = content.width / density >= PLAYABLE_WIDTH_DP && content.height / density >= PLAYABLE_HEIGHT_DP

    fun x(v: Double): Float = content.left + unit * when {
        v <= LEFT -> v
        v >= RIGHT -> width - (STAGE_WIDTH - v)
        else -> LEFT + (v - LEFT) * stretchX
    }.toFloat()

    fun y(v: Double): Float = content.top + unit * when {
        v >= BOTTOM -> height - (STAGE_HEIGHT - v)
        else -> (v - TOP) * stretchY
    }.toFloat()

    fun stageX(px: Float): Double {
        val v = ((px - content.left) / unit).toDouble()
        val right = width - (STAGE_WIDTH - RIGHT)
        return when {
            v <= LEFT -> v
            v >= right -> STAGE_WIDTH - (width - v)
            else -> LEFT + (v - LEFT) / stretchX
        }
    }

    fun stageY(py: Float): Double {
        val v = ((py - content.top) / unit).toDouble()
        return if (v >= height - (STAGE_HEIGHT - BOTTOM)) STAGE_HEIGHT - (height - v) else TOP + v / stretchY
    }

    fun stage(point: Offset) = Offset(stageX(point.x).toFloat(), stageY(point.y).toFloat())

    /** Where the surroundings of the stage point ([x], [y]) go: at their own size, the point itself mapped. */
    fun around(x: Double, y: Double) = PlayPlace(x(x) - unit * x.toFloat(), y(y) - unit * y.toFloat(), unit)

    /** The same for a point of the canvas' title bar, which is the tab bar here; null when there is none along the top. */
    fun aroundTop(x: Double): PlayPlace? = band?.let { aroundTop(it, x) }

    /** The place of the scenery [item]. */
    fun place(item: PlayItem): PlayPlace? {
        val area = item.area
        val cx = (area.left + area.right) / 2.0
        val low = max((area.top + area.bottom) / 2.0, BOTTOM)
        return when (item.zone) {
            PlayZone.TOP -> aroundTop(cx)
            PlayZone.POINT -> around(item.node.matrix.mat[2].toDouble(), item.node.matrix.mat[5].toDouble())
            PlayZone.LEFT -> around(0.0, low)
            PlayZone.RIGHT, PlayZone.SPAN, PlayZone.STRETCH -> around(STAGE_WIDTH, low)
            PlayZone.MIDDLE -> around(cx, low)
        }
    }

    /** The window's left and right half and, in a window wider than the canvas, the gap between them: how a piece that runs the whole width is drawn. */
    val half: Float = (min(width, STAGE_WIDTH) / 2).toFloat()
    val gap: Float = (width - STAGE_WIDTH).coerceAtLeast(0.0).toFloat()

    /** Where [toy] is drawn. A toy of the title bar stays in it wherever its script moves it. */
    fun place(toy: Toy): PlayPlace? = if (toy.inTopBar) aroundTop(toy.x) else around(toy.x, toy.y)
}
