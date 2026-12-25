// Shapes of the weather and the flying signs, from the design canvas' engine; not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.ui.graphics.toArgb
import com.indagium.ui.holiday.holidayTypeface
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Font
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.PaintStrokeCap
import org.jetbrains.skia.PaintStrokeJoin
import org.jetbrains.skia.Path
import org.jetbrains.skia.RRect
import kotlin.math.cos
import kotlin.math.sin

/** The colour a script names: a palette token of the theme, or `#rrggbb`. */
private fun PlayColors.named(name: String): Int = if (name.startsWith("#")) name.drop(1).toInt(16) or (0xFF shl 24) else argb(name)

internal fun Canvas.drawWeather(stage: PlayStage, frame: PlayFrame) {
    val weather = stage.engine.weather
    val kind = weather.kind ?: return
    val air = weather.air ?: return
    Paint().use { paint ->
        paint.isAntiAlias = true
        paint.strokeCap = PaintStrokeCap.ROUND
        if (kind.fill == 0.0) paint.mode = PaintMode.STROKE
        listOf(kind.colors.first to kind.width, kind.colors.second to kind.width2).forEachIndexed { half, (color, width) ->
            val argb = stage.colors.named(color)
            paint.color = argb
            paint.setAlphaf(kind.opacity.toFloat())
            paint.strokeWidth = width.toFloat() * frame.unit
            paint.imageFilter = when {
                kind.soft -> ImageFilter.makeBlur(9f, 9f, FilterTileMode.DECAL)
                kind.glows -> ImageFilter.makeDropShadow(0f, 0f, 2f, 2f, argb)
                else -> null
            }
            weather.flecks.forEachIndexed { i, fleck ->
                if (i % 2 == half && fleck.shown && stage.showsWeatherAt(fleck.x)) {
                    drawFleck(air, kind, fleck, weather.time, frame.x(fleck.drawnX), frame.y(fleck.y), frame.unit, paint)
                }
            }
        }
    }
}

private fun PlayStage.showsWeatherAt(x: Double) = if (x < STAGE_WIDTH / 2) options.left else options.right

@Suppress("LongParameterList")
private fun Canvas.drawFleck(air: PlayAir, kind: PlayAirKind, fleck: PlayFleck, time: Double, x: Float, y: Float, unit: Float, paint: Paint) {
    fun line(dx: Double, dy: Double) = drawLine(x, y, x + (dx * unit).toFloat(), y + (dy * unit).toFloat(), paint)

    fun cross(r: Double) {
        val q = (r * unit).toFloat()
        drawLine(x, y - q, x, y + q, paint)
        drawLine(x - q, y, x + q, y, paint)
    }
    when (air) {
        PlayAir.RAIN -> line(-2.2, 15.0)
        PlayAir.SAND -> line(13.0, 1.5)
        PlayAir.MIST -> line(70.0, 2.0)
        PlayAir.STARS -> cross(1.5 + fleck.s * 3)
        PlayAir.GOLD -> cross(1.5 + fleck.s * 3.5)
        PlayAir.BUBBLES -> drawCircle(x, y, ((2 + fleck.s * 5) * unit).toFloat(), paint)
        PlayAir.SNOW, PlayAir.DUST, PlayAir.FIREFLIES, PlayAir.EMBERS -> line(0.01, 0.0)
        PlayAir.LEAVES, PlayAir.PETALS, PlayAir.FEATHERS, PlayAir.CONFETTI -> {
            val t = if (air == PlayAir.CONFETTI) time * 2 else time
            val angle = fleck.phase + t * (0.7 + fleck.s)
            val size = kind.fill * (0.7 + fleck.s * 0.6) * unit
            val c = (cos(angle) * size).toFloat()
            val s = (sin(angle) * size).toFloat()
            val bendX = c * 0.5f - s * 0.6f
            val bendY = s * 0.5f + c * 0.6f
            val leaf = "M$x ${y}q$bendX $bendY ${2 * c} ${2 * s}q${-bendX} ${-bendY} ${-2 * c} ${-2 * s}z"
            Path.makeFromSVGString(leaf).use { drawPath(it, paint) }
        }
    }
}

// The little signs, drawn as shapes of size 1 around the origin: a font that has them all is not installed everywhere.
private val SIGNS: Map<String, Path> by lazy {
    mapOf(
        "■" to "M-.3 -.3H.3V.3H-.3Z",
        "●" to "M-.32 0A.32 .32 0 1 0 .32 0A.32 .32 0 1 0 -.32 0Z",
        "▲" to "M0 -.36L.36 .28H-.36Z",
        "✦" to "M0 -.45Q.08 -.08 .45 0Q.08 .08 0 .45Q-.08 .08 -.45 0Q-.08 -.08 0 -.45Z",
        "♥" to "M0 .38C-.62 -.02 -.38 -.46 0 -.18C.38 -.46 .62 -.02 0 .38Z",
        "★" to "M0.00 -0.46L0.11 -0.15L0.44 -0.14L0.18 0.06L0.27 0.37L0.00 0.19L-0.27 0.37L-0.18 0.06L-0.44 -0.14L-0.11 -0.15Z",
        "◆" to "M0 -.42L.32 0L0 .42L-.32 0Z",
        "♦" to "M0 -.42L.28 0L0 .42L-.28 0Z",
        "▼" to "M0 .36L.36 -.28H-.36Z",
        "♣" to
            "M-.18 -.24a.18 .18 0 1 0 .36 0a.18 .18 0 1 0 -.36 0ZM-.4 .04a.18 .18 0 1 0 .36 0a.18 .18 0 1 0 -.36 0Z" +
            "M.04 .04a.18 .18 0 1 0 .36 0a.18 .18 0 1 0 -.36 0ZM-.05 -.1H.05L.12 .44H-.12Z",
        "❄" to
            "M-0.45 -0.04L0.45 -0.04L0.45 0.04L-0.45 0.04ZM-0.19 -0.41L0.26 0.37L0.19 0.41L-0.26 -0.37Z" +
            "M0.26 -0.37L-0.19 0.41L-0.26 0.37L0.19 -0.41Z",
        "✿" to
            "M-0.17 -0.24a.17 .17 0 1 0 .34 0a.17 .17 0 1 0 -.34 0ZM0.06 -0.07a.17 .17 0 1 0 .34 0a.17 .17 0 1 0 -.34 0Z" +
            "M-0.03 0.19a.17 .17 0 1 0 .34 0a.17 .17 0 1 0 -.34 0ZM-0.31 0.19a.17 .17 0 1 0 .34 0a.17 .17 0 1 0 -.34 0Z" +
            "M-0.40 -0.07a.17 .17 0 1 0 .34 0a.17 .17 0 1 0 -.34 0Z",
        "♩" to "M-.34 .3A.17 .13 0 1 0 0 .3A.17 .13 0 1 0 -.34 .3ZM-.08 .3V-.45H0V.3Z",
        "♪" to "M-.34 .3A.17 .13 0 1 0 0 .3A.17 .13 0 1 0 -.34 .3ZM-.08 .3V-.45H0V.3ZM-.08 -.45Q.3 -.32 .26 .02Q.18 -.16 -.02 -.2Z",
        "♫" to
            "M-.42 .32A.14 .11 0 1 0 -.14 .32A.14 .11 0 1 0 -.42 .32ZM.1 .22A.14 .11 0 1 0 .38 .22A.14 .11 0 1 0 .1 .22Z" +
            "M-.21 .32V-.36L.38 -.46V.22H.31V-.3L-.14 -.22V.32Z",
        "☂" to "M-.44 .02Q-.4 -.42 0 -.44Q.4 -.42 .44 .02ZM-.03 0V.34Q-.03 .4 -.1 .4T-.17 .34H-.23Q-.22 .46 -.1 .46T.03 .34V0Z",
        "✉" to "M-.46 -.3H.46L0 .04ZM-.46 -.2L0 .14L.46 -.2V.3H-.46Z",
        "❧" to "M-.4 .3Q-.3 -.4 .4 -.3Q.36 .34 -.24 .26L-.36 .42Z",
    ).mapValues { Path.makeFromSVGString(it.value) }
}

private val FONTS = HashMap<Pair<Int, Boolean>, Font>()

private fun signFont(size: Int, bold: Boolean): Font =
    FONTS.getOrPut(size to bold) {
        Font(holidayTypeface(listOf("system-ui"), if (bold) 800 else 400, italic = false), size.toFloat()).apply { isSubpixel = true }
    }

/** Draws [sign] about the origin; words get an outline in the panel colour so they read over anything. */
internal fun Canvas.drawSign(sign: PlaySign, colors: PlayColors, alpha: Float) = Paint().use { paint ->
    paint.isAntiAlias = true
    paint.color = colors.named(sign.color)
    paint.setAlphaf(alpha.coerceIn(0f, 1f))
    val shape = SIGNS[if (sign.text == "○") "●" else sign.text]
    if (shape != null) {
        scale(sign.size.toFloat(), sign.size.toFloat())
        if (sign.text == "○") {
            paint.mode = PaintMode.STROKE
            paint.strokeWidth = 0.09f
        }
        drawPath(shape, paint)
        return@use
    }
    val font = signFont(sign.size.toInt(), sign.bold)
    val x = -font.measureTextWidth(sign.text) / 2
    if (sign.bold) {
        Paint().use { outline ->
            outline.isAntiAlias = true
            outline.color = colors.tokens.getValue("panel").toArgb()
            outline.setAlphaf(alpha.coerceIn(0f, 1f))
            outline.mode = PaintMode.STROKE
            outline.strokeWidth = 4f
            outline.strokeJoin = PaintStrokeJoin.ROUND
            drawString(sign.text, x, 0f, font, outline)
        }
    }
    drawString(sign.text, x, 0f, font, paint)
}

/** The plaque with a score of [value] and what it counts, about the origin. */
internal fun Canvas.drawScore(value: String, caption: String, colors: PlayColors) {
    val large = signFont(20, bold = true)
    val small = signFont(12, bold = false)
    val first = large.measureTextWidth(value)
    val second = small.measureTextWidth(caption)
    val half = (first + second) / 2 + 20f
    val plate = RRect.makeLTRB(-half, -17f, half, 17f, 9f)
    Paint().use { paint ->
        paint.isAntiAlias = true
        paint.color = colors.tokens.getValue("panel").toArgb()
        paint.setAlphaf(0.94f)
        drawRRect(plate, paint)
        paint.mode = PaintMode.STROKE
        paint.strokeWidth = 1.5f
        paint.color = colors.tokens.getValue("two").toArgb()
        drawRRect(plate, paint)
        paint.mode = PaintMode.FILL
        paint.color = colors.tokens.getValue("accent").toArgb()
        drawString(value, 15f - half, 7f, large, paint)
        paint.color = colors.tokens.getValue("text2").toArgb()
        drawString(caption, 25f - half + first, 4.5f, small, paint)
    }
}
