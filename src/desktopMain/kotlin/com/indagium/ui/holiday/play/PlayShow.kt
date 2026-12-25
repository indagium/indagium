@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** What the air is full of in a scene. */
internal enum class PlayAir { RAIN, SNOW, DUST, STARS, FIREFLIES, EMBERS, LEAVES, PETALS, CONFETTI, BUBBLES, SAND, FEATHERS, MIST, GOLD }

/** How a visitor comes: across the window, up from below its edge, or down on a thread. */
internal enum class GuestWay { CROSS, PEEK, DROP }

/**
 * A visitor (the art's `guest0`, `guest1`, ...) that drops by now and then and says [say] when clicked. A [GuestWay.CROSS] one goes from [x0] to [x1] at
 * height [y] in [seconds], bobbing or, for a [walks]er, stepping; the others appear at [x] for [seconds].
 */
internal data class PlayGuest(
    val label: String,
    val say: String,
    val notes: List<Double>,
    val way: GuestWay = GuestWay.CROSS,
    val wave: PlayWave = PlayWave.TRIANGLE,
    val x: Double = 0.0,
    val y: Double = 895.0,
    val x0: Double = -120.0,
    val x1: Double = 1700.0,
    val top: Double = 480.0,
    val height: Double = 60.0,
    val seconds: Double = 9.0,
    val bob: Double = 4.0,
    val beat: Double = 3.0,
    val walks: Boolean = false,
    val fades: Boolean = false,
    /** The scenes it comes in; null for all. */
    val scenes: Set<Int>? = null,
)

/** Everything that makes up a theme's play besides its art: the names and air of its four scenes, its visitors and what its toys do. */
internal class PlayShow(
    val sceneNames: List<String>,
    val airs: List<PlayAir?>,
    val guests: List<PlayGuest>,
    val script: PlayScript,
    /** The score and its caption before anything was played; a theme with a [match] needs none. */
    val score: String = "0",
    val hint: String = "",
    /** The two corners (left, top, right, bottom) where it rains or snows, in stage units. */
    val airBoxes: List<PlayAirBox> = listOf(PlayAirBox(7.0, 478.0, 305.0, 894.0), PlayAirBox(1265.0, 622.0, 1593.0, 894.0)),
    /** The same for the scenes that have their own: rain that falls behind a window. */
    val sceneBoxes: Map<Int, List<PlayAirBox>> = emptyMap(),
    /** The match its games count in; null for a theme that only plays about. */
    val match: PlayMatchRules? = null,
) {
    init {
        require(sceneNames.size == PLAY_SCENES && airs.size == PLAY_SCENES) { "a play theme has $PLAY_SCENES scenes" }
    }
}

/** Brings the visitors in, one at a time. */
internal class PlayGuests(private val engine: PlayEngine, private val guests: List<PlayGuest>, private val random: Random) {
    private val toys = mutableListOf<Toy>()
    private var last = -1
    private var visiting = false
    private var bowUntil = 0.0

    fun start() {
        guests.forEachIndexed { i, guest ->
            toys += engine.toy("guest$i", guest.label) {
                tap = { greet(guest, this) }
                node.visible = false
            }
        }
        if (guests.isNotEmpty()) engine.after(engine.rnd(6.0, 9.0), ::knock)
    }

    private fun knock() {
        if (engine.guestsOn && !engine.calm && !visiting) {
            val ready = guests.indices.filter { i -> guests[i].scenes?.contains(engine.scene) != false && (i != last || guests.size == 1) }
            if (ready.isNotEmpty()) visit(ready[random.nextInt(ready.size)])
        }
        engine.after(engine.rnd(16.0, 26.0), ::knock)
    }

    private fun greet(guest: PlayGuest, toy: Toy) {
        engine.say(guest.say, toy.x, toy.y - guest.height, size = 18.0)
        guest.notes.forEachIndexed { k, f -> engine.sound.tone(f, 0.16, wave = guest.wave, vol = 0.09, delay = k * 0.1) }
        engine.burst(toy.x, toy.y - guest.height * 0.6, n = 8, signs = listOf("✦", "♥"), sizes = 9.0..15.0, speed = 150.0)
        bowUntil = engine.t + 0.5
    }

    private fun bow(): Double = if (bowUntil > engine.t) abs(sin((bowUntil - engine.t) * 12)) * 16 else 0.0

    fun visit(index: Int) {
        if (visiting) return
        val guest = guests[index]
        val toy = toys[index]
        visiting = true
        last = index
        toy.node.visible = true
        toy.node.opacity = 1f
        val leave = {
            visiting = false
            toy.node.visible = false
        }
        when (guest.way) {
            GuestWay.CROSS -> cross(guest, toy, leave)
            GuestWay.PEEK -> engine.tween(guest.seconds, leave) { u ->
                val k = engine.ease(minOf(1.0, u * guest.seconds / 0.7, (1 - u) * guest.seconds / 0.6))
                toy.x = guest.x
                toy.y = guest.y + 1 + (guest.height + 20) * (1 - k) - bow()
                toy.a = sin(engine.t * 2) * 3
            }
            GuestWay.DROP -> engine.tween(guest.seconds, leave) { u ->
                val k = engine.ease(minOf(1.0, u * guest.seconds / 1.1, (1 - u) * guest.seconds / 0.9))
                toy.x = guest.x + sin(engine.t * 1.6) * 5
                toy.y = guest.top + (guest.y - guest.top) * k + bow()
                toy.a = sin(engine.t * 1.6) * 4
                toy.node.opacity = min(1.0, k * 3).toFloat()
            }
        }
    }

    private fun cross(guest: PlayGuest, toy: Toy, leave: () -> Unit) {
        toy.sx = (if (guest.x1 < guest.x0) -1 else 1) * abs(toy.home.sx)
        engine.tween(guest.seconds, leave) { u ->
            val beat = sin(engine.t * guest.beat)
            toy.x = guest.x0 + (guest.x1 - guest.x0) * u
            toy.y = guest.y + guest.bob * (if (guest.walks) -abs(beat) else beat) - bow()
            if (guest.fades) toy.node.opacity = minOf(1.0, u * 10, (1 - u) * 10).toFloat()
        }
    }
}

/** A corner where it rains or snows. */
internal class PlayAirBox(val x0: Double, val y0: Double, val x1: Double, val y1: Double)

/** One drop, flake or leaf: its [box] on the stage, place, size [s] and phase. */
internal class PlayFleck(val box: PlayAirBox, var x: Double, var y: Double, val s: Double, val phase: Double) {
    var push = 0.0
    var drawnX = x
    var shown = true
}

/** How a [PlayAir] moves and looks. [fill] ones are little shapes, the others strokes [width] wide. */
@Suppress("LongParameterList")
internal class PlayAirKind(
    val count: Int, val vy: Double, val vx: Double = 0.0, val sway: Double = 0.0, val colors: Pair<String, String>, val width: Double = 1.0,
    val width2: Double = width, val fill: Double = 0.0, val opacity: Double = 0.85, val twinkles: Boolean = false, val glows: Boolean = false,
    val soft: Boolean = false,
)

/** The weather of the current scene in the two play corners; the flecks give way to the pointer. */
internal class PlayWeather(private val show: PlayShow, private val random: Random) {
    var air: PlayAir? = null
        private set
    var flecks: List<PlayFleck> = emptyList()
        private set
    val kind: PlayAirKind? get() = air?.let(KINDS::getValue)
    var time = 0.0
        private set

    fun show(scene: Int) {
        air = show.airs[scene]
        val count = kind?.count ?: 0
        flecks = (show.sceneBoxes[scene] ?: show.airBoxes).flatMap { box ->
            List((count * (box.x1 - box.x0) * (box.y1 - box.y0) / 208_000 * 1.9).toInt()) {
                PlayFleck(box, between(box.x0, box.x1), between(box.y0, box.y1), random.nextDouble(), between(0.0, 2 * PI))
            }
        }
    }

    private fun between(a: Double, b: Double) = a + random.nextDouble() * (b - a)

    fun step(dt: Double, t: Double, pointer: ToyPoint?) {
        val kind = kind ?: return
        time = t
        for (f in flecks) {
            val box = f.box
            val v = 0.6 + f.s * 0.8
            f.y += kind.vy * v * dt
            f.x += kind.vx * v * dt
            if (f.y > box.y1) { f.y = box.y0; f.x = between(box.x0, box.x1) }
            if (f.y < box.y0) { f.y = box.y1; f.x = between(box.x0, box.x1) }
            if (f.x > box.x1) f.x = box.x0
            if (f.x < box.x0) f.x = box.x1
            val x = f.x + sin(t * v + f.phase) * kind.sway
            val away = pointer?.let {
                val d = kotlin.math.hypot(x - it.x, f.y - it.y)
                if (d < 70) (70 - d) * (if (x < it.x) -1 else 1) else 0.0
            } ?: 0.0
            f.push += (away - f.push) * min(1.0, dt * 7)
            f.drawnX = min(box.x1, max(box.x0, x + f.push))
            f.shown = !kind.twinkles || sin(t * (1 + f.s * 2) + f.phase * 3) >= -0.45
        }
    }

    companion object {
        val KINDS: Map<PlayAir, PlayAirKind> = mapOf(
            PlayAir.RAIN to PlayAirKind(60, 620.0, -90.0, colors = "#9cc4e8" to "#5d8fc0", width = 1.4),
            PlayAir.SNOW to PlayAirKind(60, 34.0, sway = 16.0, colors = "#ffffff" to "#dfeaf8", width = 4.2, width2 = 2.6),
            PlayAir.DUST to PlayAirKind(34, -7.0, sway = 14.0, colors = "#ffe9b8" to "#ffd68a", width = 2.2, opacity = 0.55, twinkles = true),
            PlayAir.STARS to PlayAirKind(34, 0.0, colors = "#fff6d8" to "#cfe0ff", width = 1.3, twinkles = true),
            PlayAir.FIREFLIES to PlayAirKind(24, -5.0, sway = 34.0, colors = "#e8ff8a" to "#ffe066", width = 4.4, twinkles = true, glows = true),
            PlayAir.EMBERS to PlayAirKind(26, -58.0, sway = 20.0, colors = "#ffb347" to "#ff6a3c", width = 2.8, twinkles = true, glows = true),
            PlayAir.LEAVES to PlayAirKind(20, 46.0, 16.0, 40.0, "#e08a2c" to "#c0502c", fill = 6.0),
            PlayAir.PETALS to PlayAirKind(24, 34.0, 12.0, 34.0, "#ffb7cf" to "#ff8fb4", fill = 4.6),
            PlayAir.CONFETTI to PlayAirKind(38, 70.0, sway = 24.0, colors = "accent" to "two", fill = 4.0),
            PlayAir.BUBBLES to PlayAirKind(22, -44.0, sway = 14.0, colors = "#cdf3ff" to "#8fd6f0", width = 1.4),
            PlayAir.SAND to PlayAirKind(34, 6.0, 190.0, colors = "#f0cf90" to "#d8a860", width = 1.6, opacity = 0.7),
            PlayAir.FEATHERS to PlayAirKind(12, 26.0, sway = 46.0, colors = "#ffffff" to "#e8e0f0", fill = 7.0),
            PlayAir.MIST to PlayAirKind(9, 0.0, 14.0, colors = "#ffffff" to "#ffffff", width = 30.0, width2 = 44.0, opacity = 0.13, soft = true),
            PlayAir.GOLD to PlayAirKind(26, 22.0, sway = 20.0, colors = "#ffd23f" to "#fff0b0", width = 1.6, twinkles = true),
        )
    }
}
