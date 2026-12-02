package com.indagium.ui

import kotlin.math.hypot
import kotlin.math.roundToInt

// The pure parts of controlling a capture's target from a picture: where a click lands on the target's screen, and whether a press is a
// tap or a swipe. No Compose here, so both are tested with plain numbers; the tile and the AI tools use the same mapping.

/** A point in the control script's screen coordinates. */
internal data class ControlPoint(val x: Int, val y: Int)

/**
 * Maps a position in a [viewportWidth] x [viewportHeight] box showing an image of [imageWidth] x [imageHeight] pixels, scaled to fit and
 * centred (letterboxed), to the control script's [screenWidth] x [screenHeight] space: first to image pixels, then scaled by
 * screen / image. Returns null outside the drawn image unless [clamp] pins the point to the nearest image edge (used for the end of a
 * swipe that is released over the bars).
 */
internal fun mapViewportToControl(
    viewportWidth: Float,
    viewportHeight: Float,
    imageWidth: Int,
    imageHeight: Int,
    screenWidth: Int,
    screenHeight: Int,
    x: Float,
    y: Float,
    clamp: Boolean = false,
): ControlPoint? {
    if (viewportWidth <= 0f || viewportHeight <= 0f || minOf(imageWidth, imageHeight, screenWidth, screenHeight) <= 0) return null
    val scale = minOf(viewportWidth / imageWidth, viewportHeight / imageHeight)
    val drawnWidth = imageWidth * scale
    val drawnHeight = imageHeight * scale
    val left = (viewportWidth - drawnWidth) / 2f
    val top = (viewportHeight - drawnHeight) / 2f
    val outside = x < left || x >= left + drawnWidth || y < top || y >= top + drawnHeight
    if (outside && !clamp) return null
    val imageX = (x.coerceIn(left, left + drawnWidth) - left) / scale
    val imageY = (y.coerceIn(top, top + drawnHeight) - top) / scale
    return ControlPoint(
        (imageX * screenWidth / imageWidth).roundToInt().coerceIn(0, screenWidth - 1),
        (imageY * screenHeight / imageHeight).roundToInt().coerceIn(0, screenHeight - 1),
    )
}

internal const val CONTROL_TAP_MAX_MOVE_PX = 10f
internal const val CONTROL_TAP_MAX_MS = 500L
internal const val CONTROL_SWIPE_MIN_MS = 100
internal const val CONTROL_SWIPE_MAX_MS = 3_000

/** What a press on the picture means. */
internal sealed interface ControlGesture {
    data object Tap : ControlGesture

    data class Swipe(val durationMs: Int) : ControlGesture
}

/**
 * A press that moved less than 10 px and lasted less than 500 ms is a tap; anything else is a swipe from the press point to the release
 * point lasting as long as the press, kept between 100 ms and 3 s.
 */
internal fun classifyControlGesture(downX: Float, downY: Float, upX: Float, upY: Float, pressMs: Long): ControlGesture =
    if (hypot(upX - downX, upY - downY) < CONTROL_TAP_MAX_MOVE_PX && pressMs < CONTROL_TAP_MAX_MS) {
        ControlGesture.Tap
    } else {
        ControlGesture.Swipe(pressMs.coerceIn(CONTROL_SWIPE_MIN_MS.toLong(), CONTROL_SWIPE_MAX_MS.toLong()).toInt())
    }

/**
 * How many of [keys] to show as buttons in [availableDp], the rest going into the "⋯" menu. A named icon is 30 dp (button plus gap), a
 * text chip grows with its name; when some keys overflow, room for the menu button is kept.
 */
internal fun visibleControlKeyCount(keys: List<String>, availableDp: Float): Int {
    fun width(key: String) = if (key in CONTROL_KEY_ICON_NAMES) CONTROL_KEY_ICON_DP else CONTROL_KEY_CHIP_BASE_DP + key.length * CONTROL_KEY_CHIP_CHAR_DP
    val total = keys.sumOf { width(it).toDouble() }.toFloat()
    if (total <= availableDp) return keys.size
    var used = CONTROL_KEY_ICON_DP
    var count = 0
    for (key in keys) {
        used += width(key)
        if (used > availableDp) break
        count++
    }
    return count
}

internal val CONTROL_KEY_ICON_NAMES = setOf("HOME", "BACK", "POWER", "VOLUME_UP", "VOLUME_DOWN")
private const val CONTROL_KEY_ICON_DP = 30f
private const val CONTROL_KEY_CHIP_BASE_DP = 16f
private const val CONTROL_KEY_CHIP_CHAR_DP = 6.5f
