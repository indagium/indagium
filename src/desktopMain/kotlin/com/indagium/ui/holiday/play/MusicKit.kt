// The drums' sounds and the players' nods are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import org.jetbrains.skia.ColorFilter
import org.jetbrains.skia.ColorMatrix
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/** Calls [beat] with 0, 1, 2, ... in time: [div] times a beat, every second one late by [swing]. */
internal class PlayClock(
    private val play: PlayEngine, var bpm: Double, private val div: Int, private val swing: Double = 0.0, private val beat: (Int) -> Unit,
) {
    var on = false
        private set
    private var count = 0
    private var next = 0.0
    private var run = 0

    /** Starts; [over] from the first bar. */
    fun start(over: Boolean = false) {
        if (over) rewind()
        if (on) return
        on = true
        next = play.t
        val mine = ++run
        play.after(0.02) { go(mine) }
    }

    fun stop() {
        on = false
    }

    fun rewind() {
        count = 0
    }

    private fun go(mine: Int) {
        if (!on || mine != run) return
        // The player started it, so the frames that keep it in time go on also when everything else is calm.
        play.stayAwake()
        beat(count++)
        next += 60 / bpm / div * (if (count % 2 == 1) 1 + swing else 1 - swing)
        if (next < play.t - 0.2) next = play.t
        play.after(max(0.0, next - play.t)) { go(mine) }
    }
}

/** What the themes of the music page share: a drum kit, notes that float up, and players who nod along. */
@Suppress("TooManyFunctions")
internal class MusicKit(private val play: PlayEngine) {
    private val sound = play.sound

    fun kick(v: Double = 1.0) = sound.tone(150.0, 0.22, to = 42.0, vol = 0.3 * v)

    fun snare(v: Double = 1.0) {
        sound.noise(0.16, 1900.0, vol = 0.2 * v)
        sound.tone(190.0, 0.1, to = 130.0, wave = PlayWave.TRIANGLE, vol = 0.12 * v)
    }

    fun hat(v: Double = 1.0, seconds: Double = 0.05) = sound.noise(seconds, 7000.0, vol = 0.09 * v)

    fun tom(f: Double, v: Double = 1.0) = sound.tone(f, 0.3, to = f * 0.55, vol = 0.26 * v)

    fun crash(v: Double = 1.0) = sound.noise(1.3, 5200.0, vol = 0.16 * v)

    fun brush(v: Double = 1.0) = sound.noise(0.12, 3400.0, vol = 0.07 * v, attack = 0.03)

    /** [times] hands clapping within [seconds]. */
    fun applause(times: Int, seconds: Double, delay: Double = 0.0) = repeat(times) {
        sound.noise(0.03, play.rnd(1200.0, 2600.0), vol = 0.06, delay = delay + play.rnd(0.0, seconds))
    }

    /** The player [name] nods: its part `<name>h` dips by [by]. */
    fun nod(name: String, by: Double = 6.0) = play.part(name + "h").let { head -> play.tween(0.24) { u -> head.shiftTo(0.0, sin(u * PI) * by) } }

    /** The instrument of [name], its part `<name>i`, swings by [by] degrees. */
    fun jig(name: String, by: Double) = play.part(name + "i").let { horn -> play.tween(0.2) { u -> horn.turnTo(sin(u * PI) * by, 0.0, -30.0) } }

    fun quaver(x: Double, y: Double, color: String? = null) = play.fly(
        play.pick(listOf("♪", "♫", "♩")), x + play.rnd(-10.0, 10.0), y, size = play.rnd(16.0, 24.0),
        color = color ?: play.pick(listOf(PlayEngine.ACCENT, "two")), vx = play.rnd(-26.0, 26.0), vy = play.rnd(-70.0, -40.0), a = play.rnd(-14.0, 14.0),
        life = 1.5,
    )

    companion object {
        /** A player who sits this one out. */
        val RESTING: ColorFilter = ColorFilter.makeMatrix(
            ColorMatrix(
                0.35f, 0.42f, 0.05f, 0f, 0f,
                0.13f, 0.65f, 0.05f, 0f, 0f,
                0.13f, 0.42f, 0.28f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
    }
}
