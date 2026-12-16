// Counts, sizes, periods and colours are the design canvas' values (HolidayApp effect schedule, holiday.css), not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import com.indagium.ui.holiday.HolidayParticleEffect
import com.indagium.ui.holiday.HolidayParticleField
import com.indagium.ui.holiday.alternateEase
import com.indagium.ui.holiday.cycle
import com.indagium.ui.holiday.drawUnitEllipse
import com.indagium.ui.holiday.easeOut
import com.indagium.ui.holiday.hex
import com.indagium.ui.holiday.keyframes
import com.indagium.ui.holiday.snow.span
import com.indagium.ui.holiday.unitRadial
import kotlin.math.roundToInt
import kotlin.random.Random

// The Grand Trace packs' window-wide effects that are not sprites crossing the window (TraceFlights.kt): banknotes drifting down, fireflies, haze
// and mist, searchlights and the siren glow. Every field is seeded and a pure function of the clock; the positions are fractions of the real window
// (the design's is 1600 x 900), the speeds scale with the intensity, and all of them are none at speed 0.

/** The width and height of the design's window, which its offsets and fractions are in. */
private const val DESIGN_WIDTH = 1600f
private const val DESIGN_HEIGHT = 900f

private fun scaledCount(base: Int, countScale: Float, speedScale: Float): Int = if (speedScale <= 0f) 0 else (base * countScale).roundToInt().coerceAtLeast(0)

private class Bill(val x: Float, val width: Float, val period: Float, val phase: Float, val angle: Float)

private val BILL_FILL = hex(0x86cf95)
private val BILL_EDGE = hex(0x3f8a55)
private val BILL_CENTRE = hex(0xd6f1dc)

// hol-petal: a petal's sway across its fall and its turn, a full one overall (25 % and every quarter on: 22, -10, 18 right and 100, 190, 280 degrees).
private val PETAL_STOPS = floatArrayOf(0f, .25f, .5f, .75f, 1f)
private val PETAL_SWAY = floatArrayOf(0f, 22f, -10f, 18f, 0f)
private val PETAL_TURN = floatArrayOf(0f, 100f, 190f, 280f, 360f)

/** A generic banknote (24 x 12 units, no currency sign or text) centred on the origin: a green rounded note, an inner outline and a centre disc. */
internal fun DrawScope.drawBill() {
    val corner = CornerRadius(1.5f)
    drawRoundRect(BILL_FILL, Offset(-11.5f, -5.5f), Size(23f, 11f), corner)
    drawRoundRect(BILL_EDGE, Offset(-11.5f, -5.5f), Size(23f, 11f), corner, Stroke(1f))
    drawRoundRect(BILL_EDGE, Offset(-9f, -3.5f), Size(18f, 7f), CornerRadius(1f), Stroke(.7f))
    drawCircle(BILL_CENTRE, 2.4f, Offset.Zero)
}

/**
 * Banknotes of 18 to 26 dp falling and turning over the window like petals (`hol-petal`, linear): [base] of them on Full, each swaying 22 dp
 * and turning once on its way down in 12 to 19 s, on top of an angle of its own between -30 and 30 degrees.
 */
internal class TraceCash(override val id: String, private val base: Int = 18) : HolidayParticleEffect {
    override val label = "Cash floating down"
    override val noun = "cash"
    override val defaultOn = true

    override fun spawn(seed: Int, countScale: Float, speedScale: Float): HolidayParticleField {
        val rng = Random(seed)
        val bills = List(scaledCount(base, countScale, speedScale)) {
            Bill(rng.nextFloat(), span(18f, 26f).pick(rng), span(12f, 19f).pick(rng) / speedScale, rng.nextFloat(), span(-30f, 30f).pick(rng))
        }
        return object : HolidayParticleField {
            override val count = bills.size

            override fun draw(scope: DrawScope, t: Float, widthDp: Float, heightDp: Float, dark: Boolean) = with(scope) {
                bills.forEach { b ->
                    val u = cycle(t, b.period, b.phase * b.period)
                    val x = b.x * widthDp + keyframes(u, PETAL_STOPS, PETAL_SWAY, eased = false)
                    val y = -b.width + u * (heightDp + 2f * b.width)
                    withTransform({
                        translate(x, y)
                        rotate(keyframes(u, PETAL_STOPS, PETAL_TURN, eased = false) + b.angle, Offset.Zero)
                        scale(b.width / 24f, b.width / 24f, Offset.Zero)
                    }) { drawBill() }
                }
            }
        }
    }
}

// hol-rise: from where it starts a firefly climbs 320 dp and drifts 18 right, ease-out, fading in to .85 by 15 % and out to nothing.
private const val FIREFLY_RISE = 320f
private const val FIREFLY_DRIFT = 18f
private const val FIREFLY_PEAK = .85f
private const val FIREFLY_PEAK_AT = .15f
private val FIREFLY_CORE = hex(0xe9ff8a)
private val FIREFLY_HALO = unitRadial(arrayOf(0f to hex(0xd6ff6e, .7f), .3f to hex(0xd6ff6e, .5f), 1f to hex(0xd6ff6e, 0f)))

private class Firefly(val x: Float, val fromBottom: Float, val size: Float, val period: Float, val phase: Float)

/** A firefly's opacity at [u] of its rise: up to .85 by 15 %, then down to nothing, each leg eased out. */
internal fun fireflyOpacity(u: Float): Float =
    if (u < FIREFLY_PEAK_AT) FIREFLY_PEAK * easeOut(u / FIREFLY_PEAK_AT) else FIREFLY_PEAK * (1f - easeOut((u - FIREFLY_PEAK_AT) / (1f - FIREFLY_PEAK_AT)))

/**
 * Fireflies of 3 to 5 dp, a glowing dot in a soft halo: [base] of them on Full, each starting 20 to 340 dp above the window's bottom and rising for
 * 5 to 9 s. The rng is the caller's, so the biplane's flight and the fireflies come from one seed.
 */
internal fun spawnFireflies(rng: Random, base: Int, countScale: Float, speedScale: Float): HolidayParticleField {
    val flies = List(scaledCount(base, countScale, speedScale)) {
        Firefly(rng.nextFloat(), span(20f, 340f).pick(rng), span(3f, 5f).pick(rng), span(5f, 9f).pick(rng) / speedScale, rng.nextFloat())
    }
    return object : HolidayParticleField {
        override val count = flies.size

        override fun draw(scope: DrawScope, t: Float, widthDp: Float, heightDp: Float, dark: Boolean) = with(scope) {
            flies.forEach { f ->
                val u = cycle(t, f.period, f.phase * f.period)
                val alpha = fireflyOpacity(u)
                if (alpha <= 0f) return@forEach
                val rise = easeOut(u)
                val x = f.x * widthDp + FIREFLY_DRIFT * rise
                val y = heightDp - f.fromBottom - FIREFLY_RISE * rise
                val halo = f.size / 2f + 9f
                drawUnitEllipse(FIREFLY_HALO, x, y, halo, halo, alpha / FIREFLY_PEAK)
                drawCircle(FIREFLY_CORE.copy(alpha = alpha), f.size / 2f, Offset(x, y))
            }
        }
    }
}

/**
 * A soft bank of fog: where its box sits in the design's window (x, y of its top, [w], [h]) and how it drifts (a [periodSec] one way, started [delaySec]
 * ago).
 */
internal class FogBank(val x: Float, val y: Float, val w: Float, val h: Float, val periodSec: Float, val delaySec: Float)

/** The fog colour of each palette (the design's `--fog`, an alpha included). */
internal class FogInk(val dark: Color, val light: Color) {
    fun of(isDark: Boolean) = if (isDark) dark else light
}

private const val FOG_DRIFT_FROM = -140f
private const val FOG_DRIFT_TO = 160f

/**
 * Low banks of haze or mist along the window's bottom edge, drifting 300 dp to and fro (`hol-drift`, ease in and out). A bank is the design's soft
 * blurred ellipse: its box scales with the window's width and it sits where the design's does in relation to the bottom edge. Up to [banks].size
 * on Full, fewer on Calm, none at speed 0.
 */
internal class TraceFog(
    override val id: String,
    override val label: String,
    override val noun: String,
    private val banks: List<FogBank>,
    private val ink: FogInk,
) : HolidayParticleEffect {
    override val defaultOn = true

    private fun brush(color: Color) = unitRadial(arrayOf(0f to color, .55f to color.copy(alpha = color.alpha * .5f), 1f to color.copy(alpha = 0f)))

    private val darkBrush by lazy { brush(ink.dark) }
    private val lightBrush by lazy { brush(ink.light) }

    override fun spawn(seed: Int, countScale: Float, speedScale: Float): HolidayParticleField {
        val shown = if (speedScale <= 0f) emptyList() else banks.take((banks.size * countScale).roundToInt().coerceIn(0, banks.size))
        return object : HolidayParticleField {
            override val count = shown.size

            override fun draw(scope: DrawScope, t: Float, widthDp: Float, heightDp: Float, dark: Boolean) = with(scope) {
                val across = widthDp / DESIGN_WIDTH
                shown.forEach { bank ->
                    val drift = FOG_DRIFT_FROM + (FOG_DRIFT_TO - FOG_DRIFT_FROM) * alternateEase(t * speedScale, bank.periodSec, bank.delaySec)
                    val cx = (bank.x + bank.w / 2f) * across + drift
                    val cy = heightDp - (DESIGN_HEIGHT - bank.y) + bank.h / 2f
                    drawUnitEllipse(if (dark) darkBrush else lightBrush, cx, cy, bank.w * across / 2f, bank.h / 2f)
                }
            }
        }
    }
}

private const val BEAM_BASE_WIDTH = 10.8f
private const val BEAM_TOP_WIDTH = 180f
private const val BEAM_SWEEP_DEG = 26f
private const val BEAM_FADE_AT = .9f

/** A searchlight: where its base is across the design's window (x of 1600) and how it sweeps (a [periodSec] each way, started [delaySec] ago). */
internal class Beam(val x: Float, val periodSec: Float, val delaySec: Float)

/** A beam's angle in degrees at [t] seconds: -26 to 26 and back, eased in and out (the design's sweep). */
internal fun beamAngle(t: Float, beam: Beam): Float = -BEAM_SWEEP_DEG + 2f * BEAM_SWEEP_DEG * alternateEase(t, beam.periodSec, beam.delaySec)

/**
 * Searchlights sweeping the sky: two wedges of light from the window's bottom edge, as tall as the window, 10.8 dp wide at the base and 180 dp at the
 * top for a 900 dp window (both scale with its height), rotating about their base between -26 and 26 degrees. The light is [lightDark] or
 * [lightLight] at the base, fading out by 90 % of the way up. It is faint enough to read a log through, so it sweeps over the window as the design's does.
 */
internal class TraceSearchlights(
    override val id: String,
    private val beams: List<Beam>,
    private val lightDark: Color,
    private val lightLight: Color,
) : HolidayParticleEffect {
    override val label = "Searchlights sweeping the sky"
    override val noun = "searchlights"
    override val defaultOn = true

    override fun spawn(seed: Int, countScale: Float, speedScale: Float): HolidayParticleField {
        val shown = if (speedScale <= 0f) emptyList() else beams.take((beams.size * countScale).roundToInt().coerceIn(0, beams.size))
        return object : HolidayParticleField {
            override val count = shown.size

            override fun draw(scope: DrawScope, t: Float, widthDp: Float, heightDp: Float, dark: Boolean) = with(scope) {
                val scale = heightDp / DESIGN_HEIGHT
                val light = if (dark) lightDark else lightLight
                val wedge = Path().apply {
                    moveTo(-BEAM_BASE_WIDTH * scale / 2f, 0f)
                    lineTo(BEAM_BASE_WIDTH * scale / 2f, 0f)
                    lineTo(BEAM_TOP_WIDTH * scale / 2f, -heightDp)
                    lineTo(-BEAM_TOP_WIDTH * scale / 2f, -heightDp)
                    close()
                }
                val brush = Brush.linearGradient(listOf(light, light.copy(alpha = 0f)), start = Offset.Zero, end = Offset(0f, -heightDp * BEAM_FADE_AT))
                shown.forEach { beam ->
                    withTransform({
                        translate(beam.x / DESIGN_WIDTH * widthDp, heightDp)
                        rotate(beamAngle(t * speedScale, beam), Offset.Zero)
                    }) { drawPath(wedge, brush) }
                }
            }
        }
    }
}

private const val SIREN_PERIOD_SEC = 1.6f
private const val SIREN_EDGE_DP = 26f
private val SIREN_STOPS = floatArrayOf(0f, .5f, 1f)
private val SIREN_OPACITY = floatArrayOf(.15f, 1f, .15f)

/**
 * The seconds one pulse of the siren glow takes at [speedScale]: the design's 1.6 s, never less. The glow is a slow colour pulse of two thin window
 * edges, and a slower intensity only lengthens it; a faster scale must not turn it into a flicker (photosensitivity), so the period never goes
 * under 1.6 s, which is under 0.7 pulses a second.
 */
internal fun sirenPeriodSec(speedScale: Float): Float = (SIREN_PERIOD_SEC / speedScale.coerceAtLeast(MIN_SIREN_SPEED)).coerceAtLeast(SIREN_PERIOD_SEC)

private const val MIN_SIREN_SPEED = .01f

/** The siren edge's opacity at [t] with pulses of [periodSec], started [delaySec] ago: .15 up to 1 and back, eased (the design's siren pulse). */
internal fun sirenOpacity(t: Float, periodSec: Float, delaySec: Float = 0f): Float =
    keyframes(cycle(t, periodSec, delaySec), SIREN_STOPS, SIREN_OPACITY, eased = true)

/** The siren's red (left) and blue (right) edge glow in one palette: the design's `--siren-a` and `--siren-b`, alpha included. */
internal class SirenInk(val darkLeft: Color, val darkRight: Color, val lightLeft: Color, val lightRight: Color)

/**
 * A police-light glow on the window's left and right edges: a 26 dp wide wash of red on the left and blue on the right fading to nothing inwards,
 * each pulsing between .15 and full opacity every [sirenPeriodSec] (the right one half a pulse behind). It is off until the user switches it on and
 * is a pulse of colour on the edge only, never a flash: the pulses are eased and no faster than 1.6 s whatever the intensity.
 */
internal class TraceSiren(override val id: String) : HolidayParticleEffect {
    override val label = "Siren glow on the window edges"
    override val noun = "siren"
    override val defaultOn = false

    override fun spawn(seed: Int, countScale: Float, speedScale: Float): HolidayParticleField {
        val edges = if (speedScale <= 0f) 0 else 2
        val period = sirenPeriodSec(speedScale)
        return object : HolidayParticleField {
            override val count = edges

            override fun draw(scope: DrawScope, t: Float, widthDp: Float, heightDp: Float, dark: Boolean) = with(scope) {
                if (edges == 0) return@with
                val left = if (dark) SIREN.darkLeft else SIREN.lightLeft
                val right = if (dark) SIREN.darkRight else SIREN.lightRight
                val edge = minOf(SIREN_EDGE_DP, widthDp / 2f)
                drawRect(
                    Brush.horizontalGradient(listOf(left, left.copy(alpha = 0f)), startX = 0f, endX = edge),
                    Offset.Zero, Size(edge, heightDp), sirenOpacity(t, period),
                )
                drawRect(
                    Brush.horizontalGradient(listOf(right, right.copy(alpha = 0f)), startX = widthDp, endX = widthDp - edge),
                    Offset(widthDp - edge, 0f), Size(edge, heightDp), sirenOpacity(t, period, period / 2f),
                )
            }
        }
    }

    private companion object {
        val SIREN = SirenInk(hex(0xff3b5c, .38f), hex(0x408cff, .38f), hex(0xe61e46, .22f), hex(0x1e6ef0, .22f))
    }
}
