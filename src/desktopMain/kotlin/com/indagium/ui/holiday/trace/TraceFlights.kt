// Sprite sizes, flight timings and offsets are the design canvas' values, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.indagium.ui.holiday.HolidayArtLayer
import com.indagium.ui.holiday.HolidayParticleEffect
import com.indagium.ui.holiday.HolidayParticleField
import com.indagium.ui.holiday.drawHolidayLayers
import com.indagium.ui.holiday.snow.flightPosition

// The things that cross the Grand Trace windows: a helicopter, a car, seaplanes, boats, a biplane and a gator. Each is a small generated sprite
// (`TraceSpriteData.kt`, resources/holiday/trace/sprites) that flies like Santa's sleigh (`flightPosition`: left to right, bobbing a few dp), so a
// pack only says which sprites, how long a crossing takes and where in the window it flies.

/** The folder of the sprites' SVG layers under `resources/holiday`. */
internal const val TRACE_SPRITE_FOLDER = "trace/sprites"

/**
 * A sprite of the design's [widthDp] x [heightDp] and its layers in each palette (line colours differ, so each palette has its own). Layers may
 * move on their own, as a rotor does: [draw] gives them the clock.
 */
internal class TraceSprite(val widthDp: Float, val heightDp: Float, val darkLayers: List<HolidayArtLayer>, val lightLayers: List<HolidayArtLayer>) {
    /** Draws the sprite with its top-left corner at the scope's origin, its own layers at [t] seconds. */
    fun draw(scope: DrawScope, t: Float, dark: Boolean) = with(scope) {
        drawHolidayLayers(TRACE_SPRITE_FOLDER, if (dark) darkLayers else lightLayers, t, still = false)
    }
}

/**
 * One sprite crossing the window every [periodSec] seconds (it started [startedSec] seconds ago). Its top is [topDp] below the window's top, or
 * with [fromBottom] [topDp] above the window's bottom edge (a boat on the water at any window height).
 */
internal class SpriteLane(
    val sprite: TraceSprite,
    val periodSec: Float,
    val startedSec: Float,
    val topDp: Float,
    val fromBottom: Boolean = false,
) {
    /** The sprite's top-left corner at [t] seconds in a [widthDp] x [heightDp] window. */
    fun position(t: Float, widthDp: Float, heightDp: Float): Offset =
        flightPosition(t, widthDp, periodSec, startedSec, if (fromBottom) heightDp - topDp else topDp)

    companion object {
        /** A lane whose sprite flies [topDp] below the window's top. */
        fun fromTop(sprite: TraceSprite, periodSec: Float, startedSec: Float, topDp: Float) = SpriteLane(sprite, periodSec, startedSec, topDp)

        /** A lane whose sprite's top is [aboveBottomDp] above the window's bottom edge. */
        fun fromBottom(sprite: TraceSprite, periodSec: Float, startedSec: Float, aboveBottomDp: Float) =
            SpriteLane(sprite, periodSec, startedSec, aboveBottomDp, fromBottom = true)
    }
}

/** Several fields drawn as one, in order; its [count] is theirs added up. */
internal class ParticleFields(private val fields: List<HolidayParticleField>) : HolidayParticleField {
    override val count: Int get() = fields.sumOf { it.count }

    override fun draw(scope: DrawScope, t: Float, widthDp: Float, heightDp: Float, dark: Boolean) =
        fields.forEach { it.draw(scope, t, widthDp, heightDp, dark) }
}

/**
 * The sprites of [lanes] crossing the window, each on its own cycle, and optionally [companions] drawn with them (flocks of geese, fireflies:
 * made from the same seed and scales). The sprites fly and animate at the intensity's speed, and there are none at speed 0.
 */
internal class SpriteFlights(
    override val id: String,
    override val label: String,
    override val noun: String,
    private val lanes: List<SpriteLane>,
    private val companions: ((seed: Int, countScale: Float, speedScale: Float) -> HolidayParticleField)? = null,
) : HolidayParticleEffect {
    override val defaultOn = true

    override fun spawn(seed: Int, countScale: Float, speedScale: Float): HolidayParticleField {
        val flights = if (speedScale <= 0f) emptyList() else lanes
        val flying = object : HolidayParticleField {
            override val count = flights.size

            override fun draw(scope: DrawScope, t: Float, widthDp: Float, heightDp: Float, dark: Boolean) {
                val time = t * speedScale
                flights.forEach { lane ->
                    val at = lane.position(time, widthDp, heightDp)
                    scope.withTransform({ translate(at.x, at.y) }) { lane.sprite.draw(this, time, dark) }
                }
            }
        }
        return companions?.let { ParticleFields(listOf(flying, it(seed, countScale, speedScale))) } ?: flying
    }
}
