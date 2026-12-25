// Animation stops and periods are the design canvas' CSS keyframes (play.css), not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.HolidayTheme
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorFilter
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Path
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.math.ceil

// A play theme's art as a tree the engine can act on. Everything the design marks (a toy, a named part, a pose, a scene, something animated) is a
// node of its own; the unmarked art between them is merged into still pieces, each drawn once into an image and reused, so a frame costs a few dozen
// image draws whatever the art's detail.

/** The four scenes a theme goes through in a day, by index: morning, day, evening, night. */
internal const val PLAY_SCENES = 4

/** What a frame is drawn with: the look, the ambient clock ([time] null for a still frame) and how many pixels a stage unit takes. */
internal class PlayBrush(val colors: PlayColors, val time: Float?, val pixels: Float)

/** One of the canvas' four CSS animations on a node. */
internal class PlayAnim(private val kind: String, private val period: Float, private val delay: Float) {
    /** The opacity factor at [time]. */
    fun opacity(time: Float?): Float = if (kind != "glow" || time == null) 1f else 0.55f + 0.45f * swing(time, period / 2)

    /** The transform at [time] about [box]'s centre, or null when it does not move the node now. */
    fun matrix(time: Float?, box: Rect): Matrix33? {
        if (time == null) return null
        val cx = (box.left + box.right) / 2.0
        val cy = (box.top + box.bottom) / 2.0
        return when (kind) {
            "float" -> affine(1.0, 0.0, 0.0, 1.0, 0.0, -5.0 * swing(time, period))
            "spin" -> turn(360.0 * phase(time), cx, cy)
            "blink" -> {
                val u = phase(time)
                if (u < 0.94f) return null
                val open = 1.0 - 0.92 * (if (u < 0.97f) (u - 0.94f) / 0.03f else (1f - u) / 0.03f)
                affine(1.0, 0.0, 0.0, open, 0.0, cy - open * cy)
            }
            else -> null
        }
    }

    private fun phase(time: Float): Float = ((time - delay) / period).let { it - kotlin.math.floor(it) }

    // There and back, each way taking [half] seconds, eased at both ends.
    private fun swing(time: Float, half: Float): Float {
        val u = ((time - delay) / (2 * half)).let { it - kotlin.math.floor(it) } * 2
        val v = if (u < 1f) u else 2f - u
        return v * v * (3 - 2 * v)
    }

    companion object {
        private val PERIODS = mapOf("float" to 2.4f, "glow" to 2.6f, "blink" to 4.6f, "spin" to 6f)

        fun of(tag: PlayTag, style: Map<String, String>): PlayAnim? {
            val kind = tag.attrs["class"] ?: return null
            val period = PERIODS[kind] ?: return null
            return PlayAnim(kind, style["animation-duration"]?.seconds() ?: period, style["animation-delay"]?.seconds() ?: 0f)
        }

        private fun String.seconds(): Float = removeSuffix("s").toFloat()
    }
}

/** A limb that swings while its walker walks: `phase pivotX pivotY degrees when`, as the design writes it in `data-sw`. */
internal class PlaySwing(val phase: Double, val pivotX: Double, val pivotY: Double, val degrees: Double, val kind: String)

/** One element (or, for [still], a merged run of unmarked ones). Its parent places it with [matrix]; scripts change that, [opacity], [visible] and [shape]. */
internal class PlayNode(
    val attrs: Map<String, String>,
    base: Matrix33,
    baseOpacity: Float,
    val scenes: Set<Int>?,
    private val anim: PlayAnim?,
    private val filter: ImageFilter?,
    shape: PlayShape?,
    /** Nothing of it shows outside. */
    private val clip: Path? = null,
) {
    var matrix: Matrix33 = base
    var opacity: Float = baseOpacity
    var visible: Boolean = true
    var shape: PlayShape? = shape
        private set
    var children: List<PlayNode> = emptyList()
    private var still: StillPiece? = null

    /** Changes the colours of everything in it: daylight on a wall drawn for the night. */
    var tint: ColorFilter? = null

    val toy: String? get() = attrs["data-toy"]
    val part: String? get() = attrs["data-part"]
    val pose: String? get() = attrs["data-pose"]
    val swing: PlaySwing? = attrs["data-sw"]?.split(' ')?.let { v ->
        PlaySwing(v[0].toDouble(), v[1].toDouble(), v[2].toDouble(), v[3].toDouble(), v.getOrElse(4) { "w" })
    }
    private val sky = attrs["class"] == "sky"

    /** 0..1 while the node's scenes fade in or out; 1 for a node of every scene. */
    var sceneAlpha: Float = if (scenes == null || 0 in scenes) 1f else 0f

    private val marked = toy != null || part != null || pose != null || swing != null || scenes != null || anim != null || filter != null || sky

    /** Nothing in it ever changes, so it can become part of a [StillPiece]. */
    val isStill: Boolean get() = !marked && children.all { it.isStill }

    /** Only holds others together: its children can be placed one by one. */
    val isPlainGroup: Boolean
        get() = listOf(toy, part, anim, filter, clip, shape).all { it == null } && matrix === Matrix33.IDENTITY && children.isNotEmpty()

    /** The geometry's box in the node's own space, before [matrix]. */
    val box: Rect? by lazy {
        val own = shape?.takeUnless { it.empty }?.box
        (listOfNotNull(own) + children.mapNotNull { c -> c.box?.let(c.matrix::mapBox) }).reduceOrNull { a, b -> a.joined(b) }
    }
    val painted: Rect? by lazy {
        val own = shape?.takeUnless { it.empty }?.painted
        (listOfNotNull(own) + children.mapNotNull { c -> c.painted?.let(c.matrix::mapBox) }).reduceOrNull { a, b -> a.joined(b) }
    }

    fun walk(): Sequence<PlayNode> = sequence {
        yield(this@PlayNode)
        children.forEach { yieldAll(it.walk()) }
    }

    /** Replaces the outline with the SVG path data [d]. */
    fun outline(d: String) = reshape { PlayShape(org.jetbrains.skia.Path.makeFromSVGString(d), null, it.ink) }

    /** Replaces the words of a text. */
    fun write(words: String) = reshape { shape ->
        val old = checkNotNull(shape.text) { "$part is no text" }
        if (old.text == words) shape else PlayShape(null, PlayText(words, old.x, old.y, old.size, old.weight, old.middle), shape.ink)
    }

    /** Replaces the fill colour: an SVG colour as in the art (`#ffd23f`, `var(--two)`). */
    fun fill(color: String, defs: PlayDefs) = reshape { PlayShape(it.path, it.text, it.ink.copy(fill = defs.color(color))) }

    /** Replaces the colour of the outline. */
    fun stroke(color: String, defs: PlayDefs) = reshape { PlayShape(it.path, it.text, it.ink.copy(stroke = defs.color(color))) }

    /** Makes it the circle about ([x], [y]). */
    fun circle(x: Double, y: Double, r: Double) = outline(circlePath(x, y, r))

    /** Trades colours with [other]. */
    fun swapInk(other: PlayNode) {
        val mine = checkNotNull(shape).ink
        val theirs = checkNotNull(other.shape).ink
        reshape { PlayShape(it.path, it.text, theirs) }
        other.reshape { PlayShape(it.path, it.text, mine) }
    }

    private fun reshape(change: (PlayShape) -> PlayShape) {
        shape = change(checkNotNull(shape) { "$part draws nothing itself" })
    }

    fun draw(canvas: Canvas, brush: PlayBrush, alpha: Float) {
        if (!visible) return
        val skyAlpha = if (!sky) 1f else if (brush.colors.dark) SKY_ALPHA_DARK else SKY_ALPHA_LIGHT
        val a = alpha * sceneAlpha * opacity * skyAlpha * (anim?.opacity(brush.time) ?: 1f)
        if (a < MIN_ALPHA) return
        val saved = canvas.save()
        if (matrix !== Matrix33.IDENTITY) canvas.concat(matrix)
        anim?.matrix(brush.time, box ?: EMPTY)?.let(canvas::concat)
        clip?.let { canvas.clipPath(it, true) }
        val piece = still
        val drawn = shape
        when {
            piece != null -> piece.draw(canvas, brush, a)
            filter != null || tint != null -> layered(canvas, brush, a)
            drawn != null -> drawn.draw(canvas, brush.colors, a)
            a < 1f && children.size > 1 -> layered(canvas, brush, a)
            else -> children.forEach { it.draw(canvas, brush, a) }
        }
        canvas.restoreToCount(saved)
    }

    private fun layered(canvas: Canvas, brush: PlayBrush, alpha: Float) {
        val area = painted?.inflate(LAYER_MARGIN) ?: return
        Paint().use { paint ->
            paint.setAlphaf(alpha.coerceAtMost(1f))
            paint.imageFilter = filter
            paint.colorFilter = tint
            canvas.saveLayer(area, paint)
        }
        shape?.draw(canvas, brush.colors, 1f)
        children.forEach { it.draw(canvas, brush, 1f) }
        canvas.restore()
    }

    /** Whether the point (in the parent's space) is on this node. */
    fun isAt(x: Float, y: Float): Boolean {
        if (!visible || sceneAlpha < 0.5f || opacity <= 0f) return false
        val (px, py) = matrix.inverseMap(x, y) ?: return false
        return still?.isAt(px, py) == true || shape?.contains(px, py) == true || children.any { it.isAt(px, py) }
    }

    /** The innermost toy at the point (in the parent's space): this node or one inside it. */
    fun toyAt(x: Float, y: Float): String? {
        if (!visible || sceneAlpha < 0.5f || opacity <= 0f) return null
        val (px, py) = matrix.inverseMap(x, y) ?: return null
        return children.asReversed().firstNotNullOfOrNull { it.toyAt(px, py) } ?: toy?.takeIf { isAt(x, y) }
    }

    /** Merges the runs of still children, all the way down. */
    fun compile() {
        children = mergeStill(children)
        children.forEach { if (it.still == null) it.compile() }
    }

    companion object {
        private const val SKY_ALPHA_DARK = 0.62f
        private const val SKY_ALPHA_LIGHT = 0.85f
        private const val MIN_ALPHA = 0.004f

        // Room for the parts that move inside a faded group.
        private const val LAYER_MARGIN = 80f
        private val EMPTY = Rect.makeWH(0f, 0f)

        fun group(children: List<PlayNode>) =
            PlayNode(emptyMap(), Matrix33.IDENTITY, 1f, null, null, null, null).also { it.children = children }

        /** [nodes] in order with every run of still ones as one still node. */
        fun mergeStill(nodes: List<PlayNode>): List<PlayNode> {
            val out = mutableListOf<PlayNode>()
            var run = mutableListOf<PlayNode>()

            fun flush() {
                if (run.isNotEmpty()) out += group(run).also { it.still = StillPiece(run) }
                run = mutableListOf()
            }
            nodes.forEach { node ->
                if (node.isStill) {
                    run += node
                } else {
                    flush()
                    out += node
                }
            }
            flush()
            return out
        }
    }
}

/** Unmarked art drawn once into an image per look and pixel density, or straight to the canvas when it is only a shape or two. */
private class StillPiece(private val nodes: List<PlayNode>) {
    private val shapes = nodes.sumOf { node -> node.walk().count { it.shape != null } }
    private val area: Rect? = nodes.mapNotNull { n -> n.painted?.let(n.matrix::mapBox) }.reduceOrNull { a, b -> a.joined(b) }?.inflate(1f)
    private var image: Image? = null
    private var imageKey: Any? = null

    fun isAt(x: Float, y: Float): Boolean = nodes.any { it.isAt(x, y) }

    fun draw(canvas: Canvas, brush: PlayBrush, alpha: Float) {
        val area = area ?: return
        val width = ceil(area.width * brush.pixels).toInt()
        val height = ceil(area.height * brush.pixels).toInt()
        val cheap = shapes <= DIRECT_SHAPES && (alpha >= 1f || shapes == 1)
        val wrongSize = minOf(width, height) < 1 || width.toLong() * height > MAX_IMAGE_PIXELS
        if (cheap || wrongSize) {
            nodes.forEach { it.draw(canvas, brush, alpha) }
            return
        }
        Paint().use { paint ->
            paint.setAlphaf(alpha.coerceAtMost(1f))
            val source = Rect.makeWH(width.toFloat(), height.toFloat())
            val target = Rect.makeXYWH(area.left, area.top, width / brush.pixels, height / brush.pixels)
            canvas.drawImageRect(imageFor(brush, area, width, height), source, target, SAMPLING, paint, true)
        }
    }

    private fun imageFor(brush: PlayBrush, area: Rect, width: Int, height: Int): Image {
        val key = brush.colors to brush.pixels
        image?.takeIf { imageKey == key }?.let { return it }
        return Surface.makeRasterN32Premul(width, height).use { surface ->
            surface.canvas.scale(brush.pixels, brush.pixels)
            surface.canvas.translate(-area.left, -area.top)
            nodes.forEach { it.draw(surface.canvas, brush, 1f) }
            surface.makeImageSnapshot()
        }.also {
            image = it
            imageKey = key
        }
    }

    private companion object {
        const val DIRECT_SHAPES = 3
        const val MAX_IMAGE_PIXELS = 6_000_000L
        val SAMPLING = FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR)
    }
}

/**
 * Where a piece of the scenery belongs when the window is not the canvas' 1600 x 900. The art names the last two itself: a [STRETCH] piece reaches from
 * one place on the stage to another, a [POINT] is drawn about (0, 0) and put somewhere by its script.
 */
internal enum class PlayZone { LEFT, RIGHT, MIDDLE, SPAN, TOP, STRETCH, POINT }

/** One top-level piece of the picture in drawing order: a toy, or scenery with its [zone]. [gates] are the scene groups it was taken out of. */
internal class PlayItem(val node: PlayNode, private val gates: List<PlayNode>, val zone: PlayZone, val area: Rect) {
    val toy: String? get() = node.toy
    private val startX = node.matrix.mat[2]

    /** Its middle, wherever its script has moved it to. */
    val middleX: Double get() = (area.left + area.right) / 2.0 + node.matrix.mat[2] - startX

    fun alpha(): Float = gates.fold(1f) { a, g -> if (g.visible) a * g.sceneAlpha * g.opacity else 0f }

    fun sameGates(other: PlayItem) = gates.size == other.gates.size && gates.indices.all { gates[it] === other.gates[it] }

    /** This item and the [others] after it as one. */
    fun with(others: List<PlayItem>) =
        PlayItem(PlayNode.mergeStill((listOf(this) + others).map { it.node }).single(), gates, zone, others.fold(area) { a, o -> a.joined(o.area) })
}

/** The art of one theme: [items] in drawing order. Each instance has its own state, so a still preview never disturbs the one being played with. */
internal class PlayArt(source: String) {
    private val root = parsePlaySvg(source)
    val defs = PlayDefs(root)
    private val nodes: List<PlayNode> = root.children.filter { it.name !in DEFINITIONS }.map { build(it, PlayInk()) }
    val items: List<PlayItem>

    /** Every node by its toy name, and the first node of every part name. */
    val toys: Map<String, PlayNode>
    private val parts: Map<String, List<PlayNode>>

    /** The nodes that belong to some scenes only. */
    val staged: List<PlayNode>

    init {
        val all = nodes.flatMap { it.walk().toList() }
        toys = all.filter { it.toy != null }.associateBy { it.toy!! }
        parts = all.filter { it.part != null }.groupBy { it.part!! }
        staged = all.filter { it.scenes != null }
        val found = mutableListOf<PlayItem>()
        nodes.forEach { collect(it, emptyList(), found) }
        items = merge(found)
        items.forEach { it.node.compile() }
    }

    fun part(name: String): PlayNode = requireNotNull(parts[name]?.first()) { "no part $name" }

    fun parts(name: String): List<PlayNode> = parts[name].orEmpty()

    /** Shows scene [scene] at once (the engine fades instead). */
    fun showScene(scene: Int) = staged.forEach { it.sceneAlpha = if (scene in it.scenes!!) 1f else 0f }

    private fun build(tag: PlayTag, inherited: PlayInk): PlayNode {
        val unknown = tag.attrs.keys - KNOWN_ATTRIBUTES
        require(unknown.isEmpty()) { "unsupported attributes $unknown on <${tag.name}>" }
        val style = tag.attrs["style"].orEmpty().split(';').filter { ':' in it }.associate { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
        val unknownStyle = style.keys - KNOWN_STYLES
        require(unknownStyle.isEmpty()) { "unsupported styles $unknownStyle on <${tag.name}>" }
        val ink = defs.ink(tag, inherited)
        val anim = PlayAnim.of(tag, style)
        val scenes = tag.attrs["data-when"]?.split(' ')?.map(String::toInt)?.toSet()
        // A CSS transform replaces the attribute, so a turning or blinking element never had the attribute's place either.
        val moved = tag.attrs["transform"]?.takeUnless { anim != null && tag.attrs["class"] != "glow" }
        val shape = when (tag.name) {
            "g" -> null
            "text" -> PlayShape(null, textOf(tag), ink)
            else -> PlayShape(requireNotNull(pathOf(tag)) { "unsupported element <${tag.name}>" }, null, ink)
        }
        val opacity = (style["opacity"].takeIf { scenes == null } ?: tag.attrs["opacity"])?.toFloat() ?: 1f
        val matrix = moved?.let(::transformOf) ?: Matrix33.IDENTITY
        val filter = style["filter"]?.let(::filterOf)
        return PlayNode(tag.attrs, matrix, opacity, scenes, anim, filter, shape, tag.attrs["clip-path"]?.let(defs::clip)).also { node ->
            node.children = if (tag.name == "g") tag.children.filter { it.name !in DEFINITIONS }.map { build(it, ink) } else emptyList()
            if (style["display"] == "none") node.visible = false
        }
    }

    private fun textOf(tag: PlayTag) = PlayText(
        tag.text, tag.num("x").toFloat(), tag.num("y").toFloat(), tag.num("font-size", 16.0).toFloat(), tag.num("font-weight", 400.0).toInt(),
        tag.attrs["text-anchor"] == "middle",
    )

    private fun filterOf(value: String): ImageFilter = when {
        value.startsWith("blur(") -> numbers(value)[0].toFloat().let { ImageFilter.makeBlur(it, it, FilterTileMode.DECAL) }
        value.startsWith("drop-shadow(") -> {
            val color = (defs.color(value.substring(value.indexOf('#'), value.length - 1)) as PlayInkColor.Solid).argb
            // CSS gives the blur's diameter-like length, Skia its standard deviation.
            numbers(value.substringBefore('#')).last().toFloat().let { ImageFilter.makeDropShadow(0f, 0f, it / 2, it / 2, color) }
        }
        else -> error("unsupported filter $value")
    }

    // A group that only holds scenery together is taken apart when its pieces belong to different corners.
    private fun collect(node: PlayNode, gates: List<PlayNode>, into: MutableList<PlayItem>) {
        val area = node.painted?.let(node.matrix::mapBox)
        val zone = zoneOf(node, area)
        if (node.isPlainGroup && node.children.any { c -> zoneOf(c, c.painted?.let(c.matrix::mapBox)) != zone }) {
            node.children.forEach { collect(it, gates + node, into) }
        } else {
            into += PlayItem(node, gates, zone, area ?: Rect.makeWH(0f, 0f))
        }
    }

    private fun merge(found: List<PlayItem>): List<PlayItem> {
        val out = mutableListOf<PlayItem>()
        var run = mutableListOf<PlayItem>()

        fun flush() {
            if (run.isNotEmpty()) out += run.first().with(run.drop(1))
            run = mutableListOf()
        }
        found.forEach { item ->
            if (!item.node.isStill) { flush(); out += item; return@forEach }
            if (run.isNotEmpty() && !(run.last().zone == item.zone && run.last().sameGates(item))) flush()
            run += item
        }
        flush()
        return out
    }

    companion object {
        /** The canvas' title bar and tab strip end here, its tiles' columns there. */
        const val TOP_END = 68f
        const val LEFT_END = 310f
        const val RIGHT_START = 1258f

        private fun PlayNode.nameInside(): String? = part ?: toy ?: children.firstNotNullOfOrNull { it.nameInside() }

        private fun zoneOf(node: PlayNode, area: Rect?): PlayZone {
            node.attrs["data-zone"]?.let { return PlayZone.valueOf(it.uppercase()) }
            return when {
                area == null -> {
                    // What a script draws later could belong anywhere, so the art has to say.
                    check(node.nameInside() == null) { "${node.nameInside()} is empty and has no data-zone" }
                    PlayZone.LEFT
                }
                area.bottom <= TOP_END -> PlayZone.TOP
                area.left < LEFT_END && area.right > RIGHT_START -> PlayZone.SPAN
                area.right <= LEFT_END + 60f -> PlayZone.LEFT
                area.left >= RIGHT_START - 60f -> PlayZone.RIGHT
                else -> PlayZone.MIDDLE
            }
        }

        /** Elements that draw nothing where they stand; [PlayDefs] finds them. */
        private val DEFINITIONS = setOf("defs", "linearGradient", "radialGradient", "clipPath")

        private val KNOWN_ATTRIBUTES = setOf(
            "d", "cx", "cy", "r", "rx", "ry", "x", "y", "width", "height", "points", "fill", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin",
            "stroke-dasharray", "stroke-dashoffset", "clip-path", "opacity", "transform", "style", "class", "text-anchor", "font-size", "font-weight",
            "data-toy", "data-part", "data-pose", "data-sw", "data-when", "data-flat", "data-x", "data-y", "data-h", "data-s", "data-flap", "data-tongue",
            "data-zone",
        )
        private val KNOWN_STYLES = setOf("opacity", "visibility", "display", "filter", "animation-delay", "animation-duration", "--go")

        /** The art of the theme whose file is [name]. */
        fun load(name: String): PlayArt {
            val stream = requireNotNull(HolidayTheme::class.java.getResourceAsStream("/holiday/play/$name.svg")) { "missing play/$name.svg" }
            return PlayArt(stream.use { it.readBytes() }.toString(Charsets.UTF_8))
        }
    }
}
