// Default ink values and geometry constants of SVG, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.indagium.ui.holiday.holidayTypeface
import org.jetbrains.skia.Font
import org.jetbrains.skia.GradientStyle
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.PaintStrokeCap
import org.jetbrains.skia.PaintStrokeJoin
import org.jetbrains.skia.Path
import org.jetbrains.skia.PathEffect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Shader
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// The reader of a play theme's art (resources/holiday/play/<theme>.svg). The files are written by our own exporter from the design canvas, so this
// covers the small, regular part of SVG they use and fails on anything else instead of drawing it wrong. Skia's SVGDOM is not enough here: it draws
// no text and its elements cannot be moved, hidden or recoloured one by one, which is all a toy does.

/** One element of the file: its [name], attributes, children and (for `<text>`) its characters. */
internal class PlayTag(val name: String, val attrs: Map<String, String>) {
    val children = mutableListOf<PlayTag>()
    var text = ""

    fun num(key: String, default: Double = 0.0): Double = attrs[key]?.toDoubleOrNull() ?: default

    /** Every element of this tree, this one included. */
    fun walk(): Sequence<PlayTag> = sequence {
        yield(this@PlayTag)
        children.forEach { yieldAll(it.walk()) }
    }
}

private fun String.unescaped() = replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

private val ATTRIBUTE = Regex("""([A-Za-z][\w:-]*)\s*=\s*"([^"]*)"""")

/** Parses the art file [source] into its root element. */
@Suppress("LoopWithTooManyJumpStatements")
internal fun parsePlaySvg(source: String): PlayTag {
    val root = PlayTag("root", emptyMap())
    val open = ArrayDeque(listOf(root))
    var at = 0
    while (true) {
        val start = source.indexOf('<', at)
        if (start < 0) break
        if (open.last().name == "text") open.last().text += source.substring(at, start).unescaped()
        if (source.startsWith("<!--", start)) {
            at = source.indexOf("-->", start) + 3
            continue
        }
        val end = source.indexOf('>', start)
        require(end > start) { "unclosed tag at $start" }
        val body = source.substring(start + 1, end)
        at = end + 1
        if (body.startsWith("/")) {
            val closed = open.removeLast()
            require(closed.name == body.drop(1).trim()) { "</${body.drop(1)}> closes <${closed.name}>" }
            continue
        }
        val name = body.takeWhile { !it.isWhitespace() && it != '/' }
        val tag = PlayTag(name, ATTRIBUTE.findAll(body).associate { it.groupValues[1] to it.groupValues[2].unescaped() })
        open.last().children += tag
        if (!body.endsWith("/")) open.addLast(tag)
    }
    require(open.size == 1) { "<${open.last().name}> is never closed" }
    return root.children.single()
}

/** The colours of one look (dark or light) that the art names as `var(--accent)` and so on. */
internal class PlayColors(val dark: Boolean, val tokens: Map<String, Color>) {
    fun argb(token: String): Int = requireNotNull(tokens[token]) { "unknown colour --$token" }.toArgb()
}

/** What a shape is filled or stroked with. */
internal sealed interface PlayInkColor {
    data object None : PlayInkColor

    data class Solid(val argb: Int) : PlayInkColor

    data class Token(val name: String) : PlayInkColor

    data class Gradient(val gradient: PlayGradient) : PlayInkColor
}

/**
 * A gradient over a shape's own bounding box, or, when it is [onStage], in the drawing's coordinates: linear along [line], or radial when [radius] is above
 * zero (its centre and focus are in [line]).
 */
internal class PlayGradient(val line: FloatArray, val radius: Float, val offsets: FloatArray, val colors: IntArray, private val onStage: Boolean) {
    fun shader(box: Rect): Shader {
        val inBox = Matrix33(max(box.width, 0.01f), 0f, box.left, 0f, max(box.height, 0.01f), box.top, 0f, 0f, 1f)
        val style = GradientStyle.DEFAULT.withLocalMatrix(if (onStage) Matrix33.IDENTITY else inBox)
        return if (radius > 0f) {
            Shader.makeTwoPointConicalGradient(line[2], line[3], 0f, line[0], line[1], radius, colors, offsets, style)
        } else {
            Shader.makeLinearGradient(line[0], line[1], line[2], line[3], colors, offsets, style)
        }
    }
}

/** The inherited paint attributes of an element. */
internal data class PlayInk(
    val fill: PlayInkColor = PlayInkColor.Solid(0xFF000000.toInt()),
    val stroke: PlayInkColor = PlayInkColor.None,
    val strokeWidth: Float = 1f,
    val cap: PaintStrokeCap = PaintStrokeCap.BUTT,
    val join: PaintStrokeJoin = PaintStrokeJoin.MITER,
    val dash: List<Float> = emptyList(),
    val dashFrom: Float = 0f,
)

/** A run of text at ([x], [y]), the baseline; [middle] centres it on x. */
internal class PlayText(val text: String, val x: Float, val y: Float, val size: Float, val weight: Int, val middle: Boolean) {
    private val font = Font(holidayTypeface(listOf("system-ui"), weight, italic = false), size).apply { isSubpixel = true }
    private val width = font.measureTextWidth(text)
    private val left = if (middle) x - width / 2f else x
    val bounds: Rect = Rect.makeLTRB(left, y + font.metrics.ascent, left + width, y + font.metrics.descent)

    fun draw(canvas: org.jetbrains.skia.Canvas, paint: Paint) {
        canvas.drawString(text, left, y, font, paint)
    }
}

/** One drawn element: a [path] or a [text] in its own coordinates, painted with [ink]. */
internal class PlayShape(val path: Path?, val text: PlayText?, val ink: PlayInk) {
    /** The geometry's box (SVG's bounding box: without the stroke). */
    val box: Rect = text?.bounds ?: path?.takeUnless { it.isEmpty }?.bounds ?: Rect.makeWH(0f, 0f)
    val empty: Boolean = text == null && (path == null || path.isEmpty)

    /** What it paints, the stroke included. */
    val painted: Rect = if (ink.stroke == PlayInkColor.None) box else box.inflate(ink.strokeWidth * 0.75f)

    fun draw(canvas: org.jetbrains.skia.Canvas, colors: PlayColors, alpha: Float) {
        if (empty || alpha <= 0f) return
        paint(ink.fill, colors, alpha)?.use { draw(canvas, it) }
        if (ink.strokeWidth > 0f) {
            paint(ink.stroke, colors, alpha)?.use { paint ->
                paint.mode = PaintMode.STROKE
                paint.strokeWidth = ink.strokeWidth
                paint.strokeCap = ink.cap
                paint.strokeJoin = ink.join
                if (ink.dash.isNotEmpty()) paint.pathEffect = PathEffect.makeDash(ink.dash.toFloatArray(), ink.dashFrom)
                draw(canvas, paint)
            }
        }
    }

    private fun draw(canvas: org.jetbrains.skia.Canvas, paint: Paint) {
        if (text != null) text.draw(canvas, paint) else if (path != null) canvas.drawPath(path, paint)
    }

    private fun paint(color: PlayInkColor, colors: PlayColors, alpha: Float): Paint? {
        val argb = when (color) {
            PlayInkColor.None -> return null
            is PlayInkColor.Solid -> color.argb
            is PlayInkColor.Token -> colors.argb(color.name)
            is PlayInkColor.Gradient -> 0xFF000000.toInt()
        }
        val opacity = (argb ushr 24) / 255f * alpha
        if (opacity <= 0f) return null
        return Paint().apply {
            isAntiAlias = true
            this.color = argb
            if (color is PlayInkColor.Gradient) shader = color.gradient.shader(box)
            setAlphaf(opacity.coerceAtMost(1f))
        }
    }

    /** Whether the filled area (a transparent fill counts, it is how a toy's touch area is drawn) or a thick stroke's box holds the point. */
    fun contains(x: Float, y: Float): Boolean = when {
        empty -> false
        ink.fill != PlayInkColor.None && path != null && path.contains(x, y) -> true
        text != null || ink.stroke != PlayInkColor.None && min(painted.width, painted.height) < STROKE_TOUCH -> painted.holds(x, y)
        else -> false
    }

    private companion object {
        // A line as thin as this is touched through its whole box; a big outline only through its fill.
        const val STROKE_TOUCH = 26f
    }
}

internal fun Rect.holds(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom

/** The smallest box around both. */
internal fun Rect.joined(o: Rect): Rect = Rect.makeLTRB(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))

/** The colours, gradients and clips of a file: `<defs>` by id. */
internal class PlayDefs(root: PlayTag) {
    private val gradients: Map<String, PlayGradient> = root.walk().filter { it.name == "linearGradient" || it.name == "radialGradient" }
        .associate { it.attrs.getValue("id") to gradientOf(it) }
    private val clips: Map<String, Path> = root.walk().filter { it.name == "clipPath" }
        .associate { it.attrs.getValue("id") to requireNotNull(pathOf(it.children.single())) }

    /** The outline named by a `clip-path` value. */
    fun clip(value: String): Path = requireNotNull(clips[value.removePrefix("url(#").removeSuffix(")")]) { "unknown clip $value" }

    private fun gradientOf(tag: PlayTag): PlayGradient {
        val radial = tag.name == "radialGradient"
        val line = if (radial) {
            val cx = tag.num("cx", 0.5)
            val cy = tag.num("cy", 0.5)
            floatArrayOf(cx.toFloat(), cy.toFloat(), tag.num("fx", cx).toFloat(), tag.num("fy", cy).toFloat())
        } else {
            floatArrayOf(tag.num("x1").toFloat(), tag.num("y1").toFloat(), tag.num("x2", 1.0).toFloat(), tag.num("y2").toFloat())
        }
        val stops = tag.children.filter { it.name == "stop" }
        val offsets = FloatArray(stops.size) { stops[it].num("offset").toFloat() }
        val colors = IntArray(stops.size) {
            val argb = (color(stops[it].attrs.getValue("stop-color")) as PlayInkColor.Solid).argb
            withOpacity(argb, stops[it].num("stop-opacity", 1.0))
        }
        return PlayGradient(line, if (radial) tag.num("r", 0.5).toFloat() else 0f, offsets, colors, tag.attrs["gradientUnits"] == "userSpaceOnUse")
    }

    fun color(value: String): PlayInkColor = when {
        value == "none" -> PlayInkColor.None
        value.startsWith("var(--") -> PlayInkColor.Token(value.substring(6, value.indexOfAny(charArrayOf(',', ')'))))
        value.startsWith("url(#") -> PlayInkColor.Gradient(requireNotNull(gradients[value.substring(5, value.length - 1)]) { "unknown gradient $value" })
        value.startsWith("rgba(") -> value.substring(5, value.length - 1).split(',').map { it.trim() }.let { part ->
            PlayInkColor.Solid(withOpacity(argb(part[0].toInt(), part[1].toInt(), part[2].toInt()), part[3].toDouble()))
        }
        value.startsWith("#") -> PlayInkColor.Solid(hexColor(value))
        else -> error("unsupported colour $value")
    }

    /** [ink] with the attributes [tag] sets itself. */
    fun ink(tag: PlayTag, ink: PlayInk): PlayInk {
        val a = tag.attrs
        return ink.copy(
            fill = a["fill"]?.let(::color) ?: ink.fill,
            stroke = a["stroke"]?.let(::color) ?: ink.stroke,
            strokeWidth = a["stroke-width"]?.toFloat() ?: ink.strokeWidth,
            cap = a["stroke-linecap"]?.let { if (it == "round") PaintStrokeCap.ROUND else PaintStrokeCap.BUTT } ?: ink.cap,
            join = a["stroke-linejoin"]?.let { if (it == "round") PaintStrokeJoin.ROUND else PaintStrokeJoin.MITER } ?: ink.join,
            dash = a["stroke-dasharray"]?.let(::numbers)?.map { it.toFloat() } ?: ink.dash,
            dashFrom = a["stroke-dashoffset"]?.toFloat() ?: ink.dashFrom,
        )
    }

    companion object {
        private fun argb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

        private fun withOpacity(argb: Int, opacity: Double): Int = ((255 * opacity).toInt().coerceIn(0, 255) shl 24) or (argb and 0xFFFFFF)

        private fun hexColor(value: String): Int {
            val hex = value.drop(1).let { h -> if (h.length == 3) h.map { "$it$it" }.joinToString("") else h }
            require(hex.length == 6) { "unsupported colour $value" }
            return hex.toInt(16) or (0xFF shl 24)
        }
    }
}

private val NUMBER = Regex("""-?(?:\d*\.\d+|\d+\.?)(?:e-?\d+)?""")

/** The numbers of an SVG list ("0 -4.5,12"). */
internal fun numbers(text: String): List<Double> = NUMBER.findAll(text).map { it.value.toDouble() }.toList()

private const val ELLIPSE_ARC = "0 1 0"

/** The path of a drawn element, or null for one that draws none (a group, a text). */
internal fun pathOf(tag: PlayTag): Path? {
    val d = when (tag.name) {
        "path" -> tag.attrs["d"].orEmpty()
        "circle" -> ellipse(tag.num("cx"), tag.num("cy"), tag.num("r"), tag.num("r"))
        "ellipse" -> ellipse(tag.num("cx"), tag.num("cy"), tag.num("rx"), tag.num("ry"))
        "rect" -> roundedRect(tag)
        "polygon" -> numbers(tag.attrs["points"].orEmpty()).chunked(2).joinToString("L", "M", "Z") { (x, y) -> "$x $y" }
        else -> return null
    }
    return Path.makeFromSVGString(d)
}

private fun ellipse(cx: Double, cy: Double, rx: Double, ry: Double): String =
    if (rx <= 0.0 || ry <= 0.0) "" else "M${cx - rx} ${cy}A$rx $ry $ELLIPSE_ARC ${cx + rx} ${cy}A$rx $ry $ELLIPSE_ARC ${cx - rx} ${cy}Z"

/** The outline of a circle as path data. */
internal fun circlePath(x: Double, y: Double, r: Double): String = ellipse(x, y, r, r)

private fun roundedRect(tag: PlayTag): String {
    val x = tag.num("x")
    val y = tag.num("y")
    val w = tag.num("width")
    val h = tag.num("height")
    val r = min(tag.num("rx"), min(w, h) / 2)
    if (r <= 0.0) return "M$x ${y}h${w}v${h}h${-w}Z"
    val arc = { dx: Double, dy: Double -> "a$r $r 0 0 1 $dx $dy" }
    return "M${x + r} ${y}h${w - 2 * r}${arc(r, r)}v${h - 2 * r}${arc(-r, r)}h${2 * r - w}${arc(-r, -r)}v${2 * r - h}${arc(r, -r)}Z"
}

private val TRANSFORM = Regex("""(\w+)\(([^)]*)\)""")

/** The matrix of an SVG `transform` value. */
internal fun transformOf(value: String): Matrix33 = TRANSFORM.findAll(value).fold(Matrix33.IDENTITY) { matrix, match ->
    val v = numbers(match.groupValues[2])
    val step = when (val kind = match.groupValues[1]) {
        "translate" -> affine(1.0, 0.0, 0.0, 1.0, v[0], v.getOrElse(1) { 0.0 })
        "scale" -> affine(v[0], 0.0, 0.0, v.getOrElse(1) { v[0] }, 0.0, 0.0)
        "rotate" -> turn(v[0], v.getOrElse(1) { 0.0 }, v.getOrElse(2) { 0.0 })
        "skewX" -> affine(1.0, 0.0, kotlin.math.tan(Math.toRadians(v[0])), 1.0, 0.0, 0.0)
        else -> error("unsupported transform $kind")
    }
    matrix * step
}

/** The matrix `a b c d e f` in SVG's order. */
internal fun affine(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double): Matrix33 =
    Matrix33(a.toFloat(), c.toFloat(), e.toFloat(), b.toFloat(), d.toFloat(), f.toFloat(), 0f, 0f, 1f)

/** A turn by [degrees] about ([x], [y]). */
internal fun turn(degrees: Double, x: Double = 0.0, y: Double = 0.0): Matrix33 {
    val r = Math.toRadians(degrees)
    val c = cos(r)
    val s = sin(r)
    return affine(c, s, -s, c, x - c * x + s * y, y - s * x - c * y)
}

@Suppress("SpreadOperator")
internal operator fun Matrix33.times(o: Matrix33): Matrix33 {
    val out = FloatArray(9)
    for (row in 0..2) for (col in 0..2) out[row * 3 + col] = (0..2).sumOf { (mat[row * 3 + it] * o.mat[it * 3 + col]).toDouble() }.toFloat()
    return Matrix33(*out)
}

/** The point ([x], [y]) seen from inside this matrix's space, or null when it squeezes everything flat. */
internal fun Matrix33.inverseMap(x: Float, y: Float): Pair<Float, Float>? {
    val (a, c, e) = mat
    val b = mat[3]
    val d = mat[4]
    val f = mat[5]
    val det = a * d - b * c
    if (kotlin.math.abs(det) < 1e-7f) return null
    val dx = x - e
    val dy = y - f
    return (d * dx - c * dy) / det to (a * dy - b * dx) / det
}

/** The box around [box] after this matrix. */
internal fun Matrix33.mapBox(box: Rect): Rect {
    val xs = FloatArray(4)
    val ys = FloatArray(4)
    listOf(box.left to box.top, box.right to box.top, box.left to box.bottom, box.right to box.bottom).forEachIndexed { i, (x, y) ->
        xs[i] = mat[0] * x + mat[1] * y + mat[2]
        ys[i] = mat[3] * x + mat[4] * y + mat[5]
    }
    return Rect.makeLTRB(xs.min(), ys.min(), xs.max(), ys.max())
}
