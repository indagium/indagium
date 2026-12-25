// Alphas and stroke sizes of the design canvas' own drawing, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import com.indagium.model.PlayRecord
import com.indagium.ui.holiday.HOLIDAY_PICTURE_UNDER_CARD_ALPHA_DARK
import com.indagium.ui.holiday.HOLIDAY_PICTURE_UNDER_CARD_ALPHA_LIGHT
import com.indagium.ui.holiday.HolidayArtFrame
import com.indagium.ui.holiday.HolidayLandingAreas
import com.indagium.ui.holiday.HolidayLook
import com.indagium.ui.holiday.LocalHolidayExclusions
import com.indagium.ui.isActionKey
import kotlinx.coroutines.delay
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Shader

// The play theme in the window: it is made here ([rememberPlayStage]), drawn in two passes (behind the tiles, and over them: the faint wash, the
// toys in flight and, while playing, everything) and given the pointer. App.kt hosts all of it at the window's root.

internal const val PLAY_BEHIND_TAG = "play-behind"
internal const val PLAY_FRONT_TAG = "play-front"

/** The active play theme's stage, or null. Provided by App.kt. */
internal val LocalPlayStage = staticCompositionLocalOf<PlayStage?> { null }

private const val AMBIENT_PAUSE_MS = 22L
private const val NANOS = 1e9

/** The hours at which morning, day, evening and night begin. */
private const val MORNING = 6
private const val DAY = 12
private const val EVENING = 17
private const val NIGHT = 21

/** The scene of [hour] (0..23). */
internal fun playSceneAt(hour: Int): Int = when (hour) {
    in MORNING until DAY -> 0
    in DAY until EVENING -> 1
    in EVENING until NIGHT -> 2
    else -> 3
}

/** The stage of [look]'s theme, or null when it is no play theme. [paused] is true while a capture or a video runs: then nothing moves or sounds. */
@Composable
internal fun rememberPlayStage(
    look: HolidayLook?, hour: Int, density: Float, soundOn: Boolean, paused: Boolean, artFrame: HolidayArtFrame, areas: HolidayLandingAreas,
    records: List<PlayRecord> = emptyList(), onRecord: (PlayRecord) -> Unit = {},
): PlayStage? {
    val kit = look?.theme?.play ?: return null
    val sounds = rememberUpdatedState(soundOn && !paused)
    val stage = remember(kit) { PlayStage(kit, PlaySynth { sounds.value }, artFrame, areas) }
    val moves = look.effects.animatePicture && !paused
    val active = look.effects.activeEffects.map { it.id }
    SideEffect {
        stage.density = density
        stage.options = PlayOptions(
            dark = look.isDark,
            left = look.effects.filterPicture,
            right = look.effects.notesCompanion,
            weather = active.any { it.endsWith(PLAY_WEATHER) },
            guests = active.any { it.endsWith(PLAY_GUESTS) },
            overLog = look.effects.overLog,
        )
        stage.engine.calm = !moves
        stage.engine.match?.let {
            it.onRecord = onRecord
            if (it.records != records) {
                it.records = records
                stage.wake()
            }
        }
        stage.engine.guestsOn = stage.options.guests
    }
    LaunchedEffect(stage, hour) {
        stage.engine.showScene(playSceneAt(hour))
        stage.wake()
    }
    val ambient = moves && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(stage, ambient, stage.awake) {
        var last = -1L
        while (ambient || stage.engine.lively || stage.gripping) {
            withFrameNanos { now ->
                if (last >= 0) stage.step((now - last) / NANOS)
                last = now
            }
            // Every frame while someone plays, about 30 a second for what moves by itself.
            if (!stage.engine.lively) delay(AMBIENT_PAUSE_MS)
        }
        stage.awake = false
    }
    return stage
}

/** The scenery and the toys behind everything, above the window background. */
@Composable
internal fun PlayBehind(stage: PlayStage?) {
    if (stage == null) return
    Canvas(Modifier.fillMaxSize().graphicsLayer().testTag(PLAY_BEHIND_TAG)) {
        val time = stage.watchTime()
        if (!stage.playing) {
            paintStage(stage, time) { frame, brush ->
                drawAll(stage, frame, brush)
                drawSigns(stage, frame) { it.quiet }
            }
        }
    }
}

/** What shows over the tiles: the faint wash of the scenery and the toys in flight, or, while playing, all of it at full strength. */
@Composable
internal fun PlayFront(stage: PlayStage?) {
    if (stage == null) return
    val exclusions = LocalHolidayExclusions.current
    Canvas(Modifier.fillMaxSize().graphicsLayer().testTag(PLAY_FRONT_TAG)) {
        val time = stage.watchTime()
        if (stage.playing) {
            paintStage(stage, time) { frame, brush ->
                drawAll(stage, frame, brush)
                drawSigns(stage, frame) { true }
            }
            return@Canvas
        }
        val clear = exclusions?.let { holder ->
            holder.version
            holder.path()
        }
        val wash: DrawScope.() -> Unit = { paintStage(stage, time) { frame, brush -> drawWash(stage, frame, brush) } }
        if (clear == null) wash() else clipPath(clear, ClipOp.Difference) { wash() }
        paintStage(stage, time) { frame, brush ->
            stage.engine.art.items.forEach { item ->
                val front = stage.engine.frontOf(item)
                if (front <= 0.0 || !stage.shows(item)) return@forEach
                val place = item.toy?.let(stage.engine::toyNamed)?.let(frame::place) ?: frame.place(item)
                place?.let { drawPlayItem(item, it, brush, front.toFloat()) }
            }
            drawSigns(stage, frame) { !it.quiet }
        }
    }
}

internal fun DrawScope.paintStage(stage: PlayStage, time: Float?, paint: org.jetbrains.skia.Canvas.(PlayFrame, PlayBrush) -> Unit) {
    val frame = stage.frame() ?: return
    drawIntoCanvas {
        val canvas = it.nativeCanvas
        val c = frame.content
        canvas.save()
        canvas.clipRect(Rect.makeLTRB(c.left, c.top, c.right, c.bottom))
        canvas.paint(frame, PlayBrush(stage.colors, time, frame.unit))
        canvas.restore()
    }
}

internal fun org.jetbrains.skia.Canvas.drawAll(stage: PlayStage, frame: PlayFrame, brush: PlayBrush, score: Boolean = true) {
    for (item in stage.engine.art.items) {
        val toy = item.toy?.let(stage.engine::toyNamed)
        if (toy?.inTopBar ?: (item.zone == PlayZone.TOP) || !stage.shows(item)) continue
        if (toy != null) frame.place(toy)?.let { drawPlayItem(item, it, brush) } else drawScenery(item, frame, brush)
    }
    if (stage.options.weather) drawWeather(stage, frame)
    if (score && stage.options.right && stage.engine.match == null) drawPlaque(stage, frame)
}

private fun org.jetbrains.skia.Canvas.drawScenery(item: PlayItem, frame: PlayFrame, brush: PlayBrush) = when {
    item.zone == PlayZone.STRETCH -> drawStretched(item, frame, brush)
    item.zone == PlayZone.SPAN && item.area.top < GROUND -> drawBothCorners(item, frame, brush)
    item.zone == PlayZone.SPAN -> drawSpan(item, frame, brush)
    item.area.width >= BACKDROP_WIDTH && (item.zone == PlayZone.LEFT || item.zone == PlayZone.RIGHT) ->
        frame.place(item)?.let { drawBackdrop(item, it, item.zone == PlayZone.LEFT, brush) }
    else -> frame.place(item)?.let { drawPlayItem(item, it, brush) }
}

private const val PLAQUE_X = 1430.0
private const val PLAQUE_Y = 600.0

// What was counted so far, on a plaque above the right corner. A theme with a match has a scoreboard of its own instead.
private fun org.jetbrains.skia.Canvas.drawPlaque(stage: PlayStage, frame: PlayFrame) {
    val (value, caption) = stage.engine.score
    if (caption.isEmpty()) return
    val place = frame.around(PLAQUE_X, PLAQUE_Y)
    save()
    translate(place.originX + PLAQUE_X.toFloat() * place.unit, place.originY + PLAQUE_Y.toFloat() * place.unit)
    scale(place.unit, place.unit)
    drawScore(value, caption, stage.colors)
    restore()
}

private const val BACKDROP_WIDTH = 200f

/** A corner's backdrop ends here on the canvas, beside a tile that is not there in the app: over the last stretch it fades away instead. */
private const val LEFT_BACKDROP_END = 306f
private const val RIGHT_BACKDROP_END = 1264f
private const val BACKDROP_FADE = 70f

// The sky, the stands and the grass of a corner. They reach the window's edge (the canvas had a small margin there) and fade towards the middle.
private fun org.jetbrains.skia.Canvas.drawBackdrop(item: PlayItem, place: PlayPlace, left: Boolean, brush: PlayBrush) {
    val end = if (left) LEFT_BACKDROP_END else RIGHT_BACKDROP_END
    val width = if (left) LEFT_BACKDROP_END else STAGE_WIDTH.toFloat() - RIGHT_BACKDROP_END
    save()
    translate(place.originX, place.originY)
    scale(place.unit, place.unit)
    translate(end, 0f)
    scale(width / (width - CANVAS_MARGIN), 1f)
    translate(-end, 0f)
    // Only up to where it has faded away: an edge further out would show as a hairline.
    val area = item.area.run { if (left) Rect.makeLTRB(this.left, top, end, bottom) else Rect.makeLTRB(end, top, right, bottom) }
    clipRect(area)
    saveLayer(area, null)
    item.node.draw(this, brush, item.alpha())
    Paint().use { mask ->
        mask.blendMode = BlendMode.DST_IN
        val solid = if (left) end - BACKDROP_FADE else end + BACKDROP_FADE
        mask.shader = Shader.makeLinearGradient(solid, 0f, end, 0f, intArrayOf(0xFF000000.toInt(), 0))
        drawRect(area, mask)
    }
    restore()
    restore()
}

private const val CANVAS_MARGIN = 7f

/** Below this height on the canvas the ground runs the whole width; above it, art that wide is two backdrops drawn as one piece. */
private const val GROUND = 880f

private fun org.jetbrains.skia.Canvas.drawBothCorners(item: PlayItem, frame: PlayFrame, brush: PlayBrush) {
    val c = frame.content
    val ground = frame.y(GROUND.toDouble())
    for (left in listOf(true, false)) {
        save()
        clipRect(Rect.makeLTRB(c.left, c.top, c.right, ground))
        drawBackdrop(item, frame.around(if (left) 0.0 else STAGE_WIDTH, STAGE_HEIGHT), left, brush)
        restore()
    }
    save()
    clipRect(Rect.makeLTRB(c.left, ground, c.right, c.bottom))
    drawSpan(item, frame, brush)
    restore()
}

// A piece as wide as the canvas: its two halves stay with their corners, and a wider window stretches a sliver from its middle over the gap.
private fun org.jetbrains.skia.Canvas.drawSpan(item: PlayItem, frame: PlayFrame, brush: PlayBrush) {
    val c = frame.content
    val left = frame.around(0.0, STAGE_HEIGHT)
    val right = frame.around(STAGE_WIDTH, STAGE_HEIGHT)
    val half = frame.half * frame.unit

    fun slice(from: Float, to: Float, draw: () -> Unit) {
        save()
        clipRect(Rect.makeLTRB(from, c.top, to, c.bottom))
        draw()
        restore()
    }
    slice(c.left, c.left + half) { drawPlayItem(item, left, brush) }
    slice(c.right - half, c.right) { drawPlayItem(item, right, brush) }
    if (frame.gap <= 0f) return
    slice(c.left + half - 1, c.right - half + 1) {
        val stretch = (frame.gap + 2) / SLIVER
        translate(c.left + half, 0f)
        scale(stretch, 1f)
        translate(-(c.left + half), 0f)
        drawPlayItem(item, left, brush)
    }
}

private const val SLIVER = 4f

// A piece between two toys that move about the stage: every part of it goes where a toy at its place would.
private fun org.jetbrains.skia.Canvas.drawStretched(item: PlayItem, frame: PlayFrame, brush: PlayBrush) {
    val c = frame.content
    val y = frame.around(0.0, STAGE_HEIGHT).originY
    for ((from, to) in listOf(0.0, PlayArt.LEFT_END.toDouble(), PlayArt.RIGHT_START.toDouble(), STAGE_WIDTH).zipWithNext()) {
        save()
        clipRect(Rect.makeLTRB(frame.x(from), c.top, frame.x(to), c.bottom))
        translate(frame.x(from), y)
        scale((frame.x(to) - frame.x(from)) / (to - from).toFloat(), frame.unit)
        translate(-from.toFloat(), 0f)
        item.node.draw(this, brush, item.alpha())
        restore()
    }
}

private fun org.jetbrains.skia.Canvas.drawWash(stage: PlayStage, frame: PlayFrame, brush: PlayBrush) {
    val c = frame.content
    val dark = stage.options.dark
    Paint().use { layer ->
        layer.setAlphaf(if (dark) HOLIDAY_PICTURE_UNDER_CARD_ALPHA_DARK else HOLIDAY_PICTURE_UNDER_CARD_ALPHA_LIGHT)
        layer.blendMode = if (dark) BlendMode.SRC_OVER else BlendMode.MULTIPLY
        saveLayer(Rect.makeLTRB(c.left, frame.y(WASH_TOP), c.right, c.bottom), layer)
    }
    drawAll(stage, frame, if (stage.options.overLog) brush else PlayBrush(brush.colors, null, brush.pixels), score = false)
    restore()
}

private const val WASH_TOP = 440.0

private fun org.jetbrains.skia.Canvas.drawSigns(stage: PlayStage, frame: PlayFrame, which: (PlaySign) -> Boolean) {
    for (sign in stage.engine.signs) if (which(sign)) drawSign(sign, stage, frame)
}

private fun org.jetbrains.skia.Canvas.drawSign(sign: PlaySign, stage: PlayStage, frame: PlayFrame) {
    val u = sign.age / sign.life
    val alpha = if (u > 0.6) (1 - u) / 0.4 else 1.0
    save()
    translate(frame.x(sign.x), frame.y(sign.y))
    rotate(sign.a.toFloat())
    val size = frame.unit * (1 + sign.grow * u).toFloat()
    scale(size, size)
    drawSign(sign, stage.colors, alpha.toFloat())
    restore()
}

/** The pointer for the toys: this node sees every press first and keeps the ones that hit a toy. [enabled] is false while a dialog or menu is open. */
internal fun Modifier.playInput(stage: PlayStage?, enabled: () -> Boolean): Modifier = if (stage == null) this else composed {
    val isEnabled = rememberUpdatedState(enabled)
    val cursor = if (stage.hovering) Modifier.pointerHoverIcon(PointerIcon.Hand, overrideDescendants = true) else Modifier
    cursor.pointerInput(stage) {
        awaitPointerEventScope {
            try {
                while (true) stage.follow(awaitPointerEvent(PointerEventPass.Initial)) { isEnabled.value() }
            } finally {
                stage.cancel()
            }
        }
    }
}

private fun PlayStage.follow(event: PointerEvent, enabled: () -> Boolean) {
    val change = event.changes.firstOrNull() ?: return
    val at: Offset = change.position
    when {
        gripping && !event.buttons.isPrimaryPressed -> release(change.uptimeMillis)
        gripping -> drag(at, change.uptimeMillis)
        event.type == PointerEventType.Press && event.buttons.isPrimaryPressed && !change.isConsumed && enabled() && press(at, change.uptimeMillis) -> Unit
        event.type == PointerEventType.Move || event.type == PointerEventType.Enter -> return hover(at, enabled())
        event.type == PointerEventType.Exit -> return hover(null, false)
        else -> return
    }
    event.changes.forEach { it.consume() }
}

/** Cmd/Ctrl+Shift+Y starts and ends playing, Esc ends it. */
internal fun PlayStage?.handleKey(event: KeyEvent): Boolean {
    if (this == null || event.type != KeyEventType.KeyDown) return false
    val toggles = event.isActionKey && event.isShiftPressed && event.key == Key.Y
    if (!toggles && !(playing && event.key == Key.Escape)) return false
    play(toggles && !playing)
    return true
}
