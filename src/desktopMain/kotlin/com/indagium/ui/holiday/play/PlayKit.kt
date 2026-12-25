// The corners' sizes are the design canvas' own layout, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.indagium.ui.ThemeColors
import com.indagium.ui.holiday.HolidayCompanionPainter
import com.indagium.ui.holiday.HolidayPicturePainter
import com.indagium.ui.holiday.HolidaySceneLayout
import com.indagium.ui.holiday.HolidayScenePainter
import org.jetbrains.skia.Canvas
import kotlin.random.Random

/** The second colour and the sky of a look, the two colours of the art the app's own palette does not have. */
internal class PlayExtraColors(val two: Color, val sky: Color)

/**
 * What a play theme gives the framework: the name of its [art] file, its colours and its [show]. The framework makes a new engine from it for the
 * window; [still] is the one the theme cards and other pictures draw, which nobody plays with.
 */
internal class PlayKit(private val art: String, palette: (Boolean) -> ThemeColors, extra: (Boolean) -> PlayExtraColors, private val show: () -> PlayShow) {
    private val looks = listOf(true, false).associateWith { dark ->
        val c = palette(dark)
        val e = extra(dark)
        PlayColors(
            dark,
            mapOf(
                "accent" to c.ac, "two" to e.two, "text" to c.tx, "text2" to c.ts, "dim" to c.td, "border" to c.br, "panel" to c.p, "panel2" to c.p2,
                "bg" to c.bg, "sky" to e.sky,
            ),
        )
    }

    fun colors(dark: Boolean): PlayColors = looks.getValue(dark)

    val sceneNames: List<String> get() = still.sceneNames

    fun engine(sound: PlaySound, random: Random = Random.Default): PlayEngine = PlayEngine(PlayArt.load(art), show(), sound, random)

    val still: PlayEngine by lazy { engine(PlaySound.Silent).also { it.calm = true } }
}

/** Draws [item] of [engine] at [place]. */
internal fun Canvas.drawPlayItem(item: PlayItem, place: PlayPlace, brush: PlayBrush, alpha: Float = 1f) {
    val shown = alpha * item.alpha()
    if (shown <= 0f) return
    save()
    translate(place.originX, place.originY)
    scale(place.unit, place.unit)
    item.node.draw(this, brush, shown)
    restore()
}

/** The part of the art that belongs into the tab bar, drawn over [band]. */
internal fun Canvas.drawPlayBand(engine: PlayEngine, band: Rect, colors: PlayColors, time: Float?) {
    val brush = PlayBrush(colors, time, aroundTop(band, 0.0).unit)
    for (item in engine.art.items) {
        val toy = item.toy?.let(engine::toyNamed)
        val inBar = if (toy != null) toy.inTopBar else item.zone == PlayZone.TOP
        if (inBar) drawPlayItem(item, aroundTop(band, toy?.x ?: item.middleX), brush)
    }
}

/** The picture behind the tabs: the one of the window's own [stage], or a still one. */
internal class PlayTabScene(private val kit: PlayKit, private val stage: PlayStage? = null) : HolidayScenePainter {
    private class Layout(override val band: Rect) : HolidaySceneLayout {
        override val elementBounds: List<Rect> get() = listOf(band)
    }

    override fun layout(band: Rect): HolidaySceneLayout = Layout(band)

    override fun draw(scope: DrawScope, layout: HolidaySceneLayout, dark: Boolean) = scope.drawIntoCanvas {
        it.nativeCanvas.drawPlayBand(stage?.engine ?: kit.still, layout.band, kit.colors(dark), stage?.watchTime())
    }
}

private fun DrawScope.drawCorner(kit: PlayKit, left: Float, widthDp: Float, heightDp: Float, dark: Boolean, time: Float) = clipRect(0f, 0f, widthDp, heightDp) {
    drawIntoCanvas {
        val brush = PlayBrush(kit.colors(dark), time, 1f)
        val place = PlayPlace(-left, heightDp - STAGE_HEIGHT.toFloat(), 1f)
        for (item in kit.still.art.items) if (item.zone != PlayZone.TOP) it.nativeCanvas.drawPlayItem(item, place, brush)
    }
}

/** The bottom left corner as a picture of its own. */
internal class PlayPicture(private val kit: PlayKit) : HolidayPicturePainter {
    override val designWidthDp = 300f
    override val designHeightDp = 420f

    override fun draw(scope: DrawScope, t: Float, dark: Boolean) = scope.drawCorner(kit, 6f, designWidthDp, designHeightDp, dark, t)
}

/** The bottom right corner as a picture of its own; [label] names what is in it for the menu. */
internal class PlayCompanion(private val kit: PlayKit, override val label: String) : HolidayCompanionPainter {
    override val designWidthDp = 330f
    override val designHeightDp = 420f

    override fun draw(scope: DrawScope, t: Float, dark: Boolean) = scope.drawCorner(kit, 1268f, designWidthDp, designHeightDp, dark, t)
}
