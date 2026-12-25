package com.indagium.ui.holiday.play

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.indagium.ui.holiday.HolidayArtFrame
import com.indagium.ui.holiday.HolidayLandingAreas

/** What the user has switched on, for [PlayStage]. [overLog] is false under Calm: nothing is drawn over the log's own tiles. */
internal data class PlayOptions(
    val dark: Boolean = true, val left: Boolean = true, val right: Boolean = true, val weather: Boolean = true, val guests: Boolean = true,
    val overLog: Boolean = true,
)

/**
 * A play theme in the app's window: its [engine], where things are ([artFrame] and the tiles in [areas], both in root pixels) and the pointer.
 *
 * Working comes first. A press goes to a toy only where the window is empty (between and beside the tiles, or in the free part of the tab bar);
 * everywhere else the app gets it, as if the toys were not there. While [playing] (the toolbar's Play button) the toys stand in front of the
 * tiles and take the presses that hit them; everything beside them still belongs to the app.
 */
@Stable
internal class PlayStage(val kit: PlayKit, sound: PlaySound, private val artFrame: HolidayArtFrame, private val areas: HolidayLandingAreas) {
    val engine: PlayEngine = kit.engine(sound)
    val tabScene = PlayTabScene(kit, this)
    val colors: PlayColors get() = kit.colors(options.dark)
    var options by mutableStateOf(PlayOptions())

    /** Window pixels per dp, as the window's content is laid out. */
    var density by mutableStateOf(1f)

    /** The toys are in front of the tiles. */
    var playing by mutableStateOf(false)
        private set

    /** The pointer is over a toy it could play with. */
    var hovering by mutableStateOf(false)
        private set

    /** Something was set going, so frames are needed; the frame loop clears it when all is quiet again. */
    var awake by mutableStateOf(false)
    private var frames by mutableIntStateOf(0)
    private var grip: PlayEngine.Grip? = null
    private var lastFrame: PlayFrame? = null
    private var ledgeKey: Any? = null

    val gripping: Boolean get() = grip != null

    fun play(on: Boolean) {
        playing = on
        engine.onPlay?.invoke(on)
        hovering = false
        wake()
    }

    fun nextScene() {
        engine.showScene(engine.scene + 1, byUser = true)
        wake()
    }

    fun wake() {
        awake = true
        frames++
    }

    /** Where the stage is now, or null while the window has no room for it. */
    fun frame(): PlayFrame? {
        val content = artFrame.rootRect ?: return null
        val frame = PlayFrame(content, artFrame.tabBand(), density)
        if (frame != lastFrame) lastFrame = frame
        return lastFrame?.takeIf { it.playable }
    }

    /** The art's clock (null while it stands still); a draw lambda that reads it is redrawn on every frame. */
    fun watchTime(): Float? {
        frames
        return if (engine.calm) null else engine.t.toFloat()
    }

    fun step(seconds: Double) {
        frame()?.let(::placeLedges)
        engine.step(seconds)
        frames++
    }

    private fun tiles(content: Rect): List<Rect> = areas.bounds().filter { it.overlaps(content) }

    // The tiles' top edges, in stage units, whenever the tiles or the window moved.
    private fun placeLedges(frame: PlayFrame) {
        val key = frame to areas.version
        if (key == ledgeKey) return
        ledgeKey = key
        engine.ledges = tiles(frame.content).map { PlayLedge(frame.stageX(it.left), frame.stageX(it.right), frame.stageY(it.top)) }
    }

    /** Whether nothing of the app is at [point], so a toy there may take the press. */
    private fun isFree(point: Offset, frame: PlayFrame): Boolean {
        if (frame.band?.contains(point) == true) return areas.bounds().none { it.contains(point) } && areas.blocked().none { it.contains(point) }
        if (!frame.content.contains(point)) return false
        // A surface without tiles (a diagram, the tests) is the app's all over. The strips along a tile's edges belong to its splitters.
        val tiles = tiles(frame.content)
        return tiles.isNotEmpty() && tiles.none { it.inflate(SPLITTER_DP * density).contains(point) }
    }

    fun shows(item: PlayItem): Boolean {
        val name = item.toy
        return when {
            name != null && name.startsWith(GUEST) -> options.guests
            item.zone == PlayZone.LEFT -> options.left
            item.zone == PlayZone.RIGHT -> options.right
            else -> options.left || options.right
        }
    }

    /** The toy a press at [point] would take. */
    fun toyAt(point: Offset): Toy? {
        val frame = frame() ?: return null
        val inBand = frame.band?.contains(point) == true
        if (!(playing && frame.content.contains(point)) && !isFree(point, frame)) return null
        return engine.art.items.asReversed().firstNotNullOfOrNull { item ->
            val own = item.toy?.let(engine::toyNamed)
            val top = own?.inTopBar ?: (item.zone == PlayZone.TOP)
            if (top != inBand || (!top && !shows(item)) || item.alpha() <= 0f) return@firstNotNullOfOrNull null
            val place = (if (own != null) frame.place(own) else frame.place(item)) ?: return@firstNotNullOfOrNull null
            item.node.toyAt(place.localX(point.x), place.localY(point.y))?.let(engine::toyNamed)?.takeIf { it.playable }
        }
    }

    private fun stagePoint(point: Offset): ToyPoint? = frame()?.let { frame ->
        val band = frame.band
        if (band != null && point.y < frame.content.top) {
            ToyPoint((point.x - band.left) / band.width * STAGE_WIDTH, ((point.y - band.top) / aroundTop(band, 0.0).unit).toDouble())
        } else {
            ToyPoint(frame.stageX(point.x), frame.stageY(point.y))
        }
    }

    /** Takes a press at [point] if a toy is there; whether it did. */
    fun press(point: Offset, millis: Long): Boolean {
        val toy = toyAt(point) ?: return false
        grip = engine.grip(toy, stagePoint(point) ?: return false, millis)
        wake()
        return true
    }

    fun drag(point: Offset, millis: Long) {
        stagePoint(point)?.let {
            engine.pointer = it
            grip?.move(it, millis)
        }
        wake()
    }

    fun release(millis: Long) {
        grip?.release(millis)
        grip = null
        wake()
    }

    fun cancel() {
        grip?.cancel()
        grip = null
    }

    /** Follows a pointer that holds nothing; [free] is false while something covers the window. */
    fun hover(point: Offset?, free: Boolean) {
        engine.pointer = point?.takeIf { free }?.let(::stagePoint)
        val over = point != null && free && toyAt(point) != null
        if (over != hovering) hovering = over
    }

    companion object {
        const val GUEST = "guest"
        private const val SPLITTER_DP = 8f
    }
}
