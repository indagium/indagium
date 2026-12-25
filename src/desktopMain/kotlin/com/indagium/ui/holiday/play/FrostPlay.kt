// The mirror's six turns, the icicles' notes and the hill are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** An ice palace: a mirror that turns every stroke into a snowflake, icicles to play on, a sledge, a hare and northern lights to draw. */
@Suppress("TooManyFunctions")
internal class FrostPlay(private val play: PlayEngine) {
    private val sound = play.sound

    /** The toys are out in front, so a pointer that brushes past an icicle may ring it aloud. */
    private var playing = false
    private var was: ToyPoint? = null

    private val rays = play.art.parts("ray")
    private val ink = play.part("ink")
    private val flake = play.toy("flake")
    private var drawing = SAMPLE
    private var sample = true
    private var last = ToyPoint(0.0, 0.0)
    private var length = 0.0
    private var rang = 0.0
    private var made = 0
    private var finish: () -> Unit = {}
    private var flight: PlayTween? = null

    private val icicles = List(8) { i -> play.toy("ic$i", "Icicle") { press = { chime(this, i, aloud = true) } } }
    private val chimed = DoubleArray(8) { -9.0 }

    private val panes = play.art.parts("pw")
    private var glowing = true
    private val veils = play.art.parts("veil")
    private val folds = DoubleArray(9)
    private var stroked = -1.0

    init {
        play.onPlay = { playing = it }
        play.score("0", "snowflakes made")
        show()
        play.toy("mirror", "Ice mirror: draw a snowflake") {
            drag = ToyDrag.OWN
            press = ::begin
            move = ::draw
            tap = { finishLater() }
            drop = { finishLater() }
        }
        play.toy("hare", "Arctic hare") {
            tap = {
                play.hop(this, home.x, home.y, 70.0, 0.5) { play.thud(300.0) }
                sound.tone(700.0, 0.12, to = 1100.0, vol = 0.08)
                play.say(play.pick(listOf("Cold feet, warm scarf", "Hop!", "Draw one for me")), 230.0, 740.0, size = 16.0)
            }
        }
        play.toy("palace", "Ice palace") {
            tap = {
                glow(!glowing)
                listOf(60, 67, 72, 76).forEachIndexed { i, key -> sound.tone(note(key), 1.6, vol = 0.05, delay = i * 0.07, attack = 0.1) }
            }
        }
        play.toy("sky", "Northern lights: draw across them") {
            drag = ToyDrag.OWN
            tap = ::stroke
            move = ::stroke
        }
        sledge()
        wave(0.0)
        glow(true)
        play.onScene { scene -> glow(scene == 0 || scene == 3) }
        play.tick { dt, t ->
            folds.indices.forEach { folds[it] *= exp(-dt * 0.5) }
            wave(t)
            brush()
        }
    }

    private fun bell(key: Int, vol: Double = 0.12) {
        sound.tone(note(key), 1.1, vol = vol)
        sound.tone(note(key) * 3.01, 0.3, vol = vol * 0.3)
    }

    // ---- The mirror: what is drawn once is drawn six times -----------------------------------------------------------------------------------

    private fun show() = rays.forEach { it.outline(drawing) }

    /** [p] as seen from the middle of the mirror, no further out than its rim. */
    private fun inside(p: ToyPoint): ToyPoint {
        val x = p.x - flake.home.x
        val y = p.y - flake.home.y
        val k = min(1.0, 106 / hypot(x, y).coerceAtLeast(1.0))
        return ToyPoint(x * k, y * k)
    }

    private fun begin(at: ToyPoint) {
        finish()
        if (sample || flight != null) {
            sample = false
            flight?.cancel()
            land()
        }
        last = inside(at)
        drawing += "M${last.x} ${last.y}l0.01 0"
        show()
        bell(79, 0.06)
    }

    private fun draw(at: ToyPoint) {
        val to = inside(at)
        val way = hypot(to.x - last.x, to.y - last.y)
        if (way < 4) return
        drawing += "L${to.x} ${to.y}"
        length += way
        last = to
        show()
        if (length - rang < 40) return
        rang = length
        bell(SCALE[floor(hypot(to.x, to.y) / 14).toInt().coerceIn(0, 7)], 0.06)
    }

    private fun finishLater() {
        finish()
        finish = play.after(1.1) {
            if (length < 40) {
                play.say("Draw a line", 156.0, 600.0, size = 18.0)
                land()
            } else {
                letFly()
            }
        }
    }

    /** The mirror is empty again. */
    private fun land() {
        flight = null
        drawing = ""
        length = 0.0
        rang = 0.0
        show()
        ink.opacity = 1f
        flake.flies = false
        flake.x = flake.home.x
        flake.y = flake.home.y
        flake.a = 0.0
        flake.sx = 1.0
        flake.sy = 1.0
    }

    private fun letFly() {
        made++
        play.score("$made", if (made == 1) "snowflake made, no two alike" else "snowflakes made, no two alike")
        listOf(84, 88, 91, 96).forEachIndexed { i, key -> play.after(i * 0.09) { bell(key, 0.08) } }
        play.burst(
            flake.home.x, flake.home.y, n = 16, signs = listOf("❄", "✦"), colors = listOf("#ffffff", "#9fd8ff", "#c8a8ff"), speed = 200.0, gravity = 120.0,
        )
        val far = play.rnd(300.0, 1250.0)
        flake.flies = true
        flight = play.tween(3.4, ::land) { u ->
            val e = play.ease(u)
            flake.x = flake.home.x + far * e
            flake.y = flake.home.y - 260 * sin(u * 2.2) + 240 * u * u
            flake.a = u * 200
            flake.sx = 1 - 0.72 * e
            flake.sy = flake.sx
            ink.opacity = min(1.0, (1 - u) * 4).toFloat()
        }
    }

    // ---- Icicles, windows and lights ---------------------------------------------------------------------------------------------------------

    private fun chime(icicle: Toy, i: Int, aloud: Boolean) {
        chimed[i] = play.t
        play.wobble(icicle, A to 90.0, k = 200.0, c = 6.0)
        if (!aloud) return
        bell(ICICLES[i])
        play.fly("✦", icicle.x, icicle.y + 60, size = 14.0, vy = 60.0)
    }

    private fun brush() {
        val at = play.pointer
        val before = was
        was = at
        if (at == null || before == null || at.y !in 740.0..800.0 || abs(at.x - before.x) <= 3) return
        icicles.forEachIndexed { i, icicle -> if (abs(at.x - icicle.x) < 9 && play.t - chimed[i] > 0.35) chime(icicle, i, aloud = playing) }
    }

    private fun glow(on: Boolean) {
        glowing = on
        panes.forEachIndexed { i, pane -> play.after(i * 0.06) { play.fill(pane, if (on) "#ffe08a" else "#3a6aa8") } }
    }

    private fun stroke(at: ToyPoint) {
        val i = Math.round((at.x - 1270) / 40).toInt().coerceIn(0, 8)
        folds[i] = (at.y - 680).coerceIn(-46.0, 20.0)
        if (play.t - stroked <= 0.12) return
        stroked = play.t
        sound.tone(note(LIGHTS[i]), 1.2, wave = PlayWave.TRIANGLE, vol = 0.07, cut = 900.0, attack = 0.2)
    }

    private fun wave(t: Double) = veils.forEachIndexed { k, veil ->
        val d = StringBuilder()
        for (i in 0..8) {
            val x = -160 + i * 40
            val y = folds[i] - 12 + sin(t * 0.7 + i * 0.8 + k * 0.5) * 12
            if (i == 0) d.append("M$x $y") else d.append("S${x - 20} $y $x $y")
        }
        veil.outline(d.toString())
    }

    // ---- The sledge --------------------------------------------------------------------------------------------------------------------------

    private fun hill(x: Double) = if (x > FOOT) 866 - sin((x - FOOT) / HILL * PI / 2) * 26 else 866 + min(26.0, (FOOT - x) * 0.3)

    private fun sledge() = play.toy("sled", "Sledge: pull it up the hill") {
        drag = ToyDrag.ACROSS
        dragX = FOOT..FOOT + HILL
        move = {
            y = hill(x)
            a = -9.0
        }
        tap = {
            play.say("Pull me up!", 1340.0, 780.0, size = 16.0)
            play.wobble(this, A to 30.0)
        }
        drop = {
            val up = (x - FOOT) / HILL
            if (up < 0.15) play.home(this, 0.3) else slide(this, up)
        }
    }

    private fun slide(sled: Toy, up: Double) {
        val from = sled.x
        val way = from - FOOT + up * 760
        sled.locked = true
        sled.flies = true
        play.say("Wheee!", from, 770.0, size = 18 + up * 14)
        sound.noise(1.2 * up + 0.5, 2400.0, vol = 0.1, attack = 0.2)
        play.tween(1 + up, { play.after(1.0) { walkBack(sled) } }) { u ->
            sled.x = from - way * play.ease(u)
            sled.y = hill(sled.x)
            sled.a = if (sled.x > FOOT) -9.0 else 0.0
            if (play.chance(0.5)) play.fly("●", sled.x + 26, sled.y - 2, size = 8.0, color = "#ffffff", vx = 60.0, vy = -60.0, gravity = 300.0, life = 0.5)
        }
    }

    private fun walkBack(sled: Toy) {
        val from = sled.x
        play.tween(2.0, {
            sled.locked = false
            sled.flies = false
            sled.y = sled.home.y
            sled.a = 0.0
        }) { u ->
            sled.x = from + (sled.home.x - from) * u
            sled.y = hill(sled.x)
        }
    }

    private companion object {
        /** What the mirror shows before anybody drew on it. */
        const val SAMPLE = "M0 0L78 0M30 0L48 18M30 0L48 -18M52 0L66 14M52 0L66 -14M14 0L22 12M78 0L88 8M78 0L88 -8"
        val SCALE = listOf(72, 74, 76, 79, 81, 84, 86, 88)
        val ICICLES = listOf(84, 83, 81, 79, 76, 74, 72, 67)
        val LIGHTS = listOf(48, 55, 60, 62, 64, 67, 69, 72, 74)

        /** Where the sledge's hill starts and how long it is. */
        const val FOOT = 1296.0
        const val HILL = 154.0
    }
}
