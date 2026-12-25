// The twelve bars, the places and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/** A hound in a rocking chair who plays a twelve-bar shuffle, a frog on the beat, and a slide and a harmonica to join in with. */
@Suppress("TooManyFunctions")
internal class BluesPlay(private val play: PlayEngine) {
    private val sound = play.sound
    private val kit = MusicKit(play)
    private val shuffle = PlayClock(play, 84.0, 3, beat = ::perform)
    private val foot = play.part("foot")
    private val paw = play.part("paw")
    private val head = play.part("hnd")
    private val throat = play.part("thr")
    private val chair = play.toy("chair", "Hound with a guitar") { tap = { if (shuffle.on) finish() else begin() } }

    /** The pitch the slide sounded last and when, and how much its string shakes. */
    private var slid = 0.0
    private var slidAt = -1.0
    private var shake = 0.0
    private val slide = play.toy("slide", "Bottleneck: slide it along the string") {
        drag = ToyDrag.ACROSS
        dragX = 1284.0..1490.0
        press = { hit() }
        move = {
            glide()
            if (play.chance(0.15)) kit.quaver(x, 780.0, "two")
        }
        drop = { play.after(0.05) { sound.tone(slid, 0.6, wave = PlayWave.SAW, vol = 0.06, cut = 1500.0, vibrato = 7.0) } }
    }
    private val holes = play.art.parts("hole")
    private var hole = -1
    private var huffed = -1.0

    init {
        play.score("12 bars", "tap the hound")
        play.toy("frog", "Frog") {
            tap = {
                croak(1.4)
                play.hop(this, home.x, home.y, 30.0, 0.35)
            }
        }
        play.toy("box", "Cigar box guitar") {
            press = { at ->
                if (at.x > 1486) {
                    hit()
                    kit.quaver(at.x, 780.0)
                } else {
                    play.hop(slide, at.x.coerceIn(1284.0, 1490.0), slide.y, 0.0, 0.12, ::hit)
                }
            }
        }
        play.toy("harp", "Harmonica: hold it and move along") {
            drag = ToyDrag.OWN
            press = { at ->
                hole = -1
                huff(this, at)
            }
            move = { at -> huff(this, at) }
        }
        val sun = play.toy("sun", "Evening sun") {
            tap = {
                play.wobble(this, SX to 3.0, SY to 3.0, k = 120.0, c = 5.0)
                sound.tone(165.0, 1.6, vol = 0.08, attack = 0.3)
                sound.tone(208.0, 1.6, vol = 0.06, attack = 0.3)
            }
        }
        train()
        radio()
        val string = play.part("sl")
        play.tick { dt, t ->
            if (!chair.sprung) chair.a = sin(t * (if (shuffle.on) 2.73 else 1.43)) * (if (shuffle.on) 3.5 else 1.6)
            shake *= exp(-dt * 4)
            string.shiftTo(0.0, sin(t * 90) * shake * 0.4)
        }
        play.onScene { scene -> sun.node.visible = scene != 1 && scene != 2 }
    }

    private fun begin() {
        shuffle.start(over = true)
        val words = play.pick(listOf("Woke up this mornin...", "My stack trace left me...", "Lord, them null pointers..."))
        play.fly(words, 330.0, 660.0, size = 18.0, bold = true, vy = -12.0, life = 2.8)
    }

    private fun finish() {
        shuffle.stop()
        play.score("12 bars", "tap the hound")
        listOf(52, 50, 49, 47, 40).forEachIndexed { i, key -> sound.pluck(note(key), vol = 0.24, soft = 0.8, seconds = 1.4, delay = i * 0.16) }
        play.say("Mm-hm.", 160.0, 680.0, size = 20.0)
    }

    private fun croak(v: Double) {
        sound.tone(112.0, 0.12, to = 84.0, wave = PlayWave.SQUARE, vol = 0.09 * v, cut = 600.0)
        play.tween(0.2) { u -> (1 + sin(u * PI) * 0.7).let { throat.scaleTo(it, it, 0.0, -6.0) } }
    }

    // Three to the beat, the middle one left out: that is what makes it shuffle.
    private fun perform(i: Int) {
        val third = i % 3
        if (third == 1) return
        val beat = i / 3 % 4
        val bar = i / 12 % 12
        val root = ROOTS[bar]
        sound.pluck(note(root), vol = if (third == 0) 0.22 else 0.13, soft = 0.8, seconds = 0.5)
        sound.pluck(note(root + if (beat % 2 == 1) 9 else 7), vol = if (third == 0) 0.18 else 0.11, soft = 0.8, seconds = 0.45)
        if (third == 0) stomp(beat, bar)
        if (bar in LICKS && play.chance(0.8)) {
            val key = LICK[beat * 2 + if (third == 0) 0 else 1]
            sound.tone(note(key - 1), 0.3, to = note(key), wave = PlayWave.SAW, vol = 0.06, cut = 1500.0, vibrato = 4.0, attack = 0.02)
        }
    }

    private fun stomp(beat: Int, bar: Int) {
        val back = beat % 2 == 1
        play.thud(if (back) 420.0 else 760.0)
        foot.turnTo(-14.0, 38.0, -4.0)
        play.after(0.14) { foot.turnTo(0.0) }
        paw.shiftTo(0.0, if (back) 4.0 else -3.0)
        if (back) {
            kit.hat(0.8)
            croak(0.6)
        }
        if (beat == 0) {
            play.score("Bar ${bar + 1}", CHORDS[bar])
            kit.quaver(170.0, 700.0, PlayEngine.ACCENT)
        }
        play.tween(0.3) { u -> head.turnTo(sin(u * PI) * 5, 0.0, -100.0) }
    }

    /** A semitone for every 24 units along the string. */
    private fun pitch() = note(76) * exp((slide.x.coerceIn(1290.0, 1484.0) - 1484) / 24 * 0.05776)

    private fun hit() {
        slid = pitch()
        slidAt = play.t
        shake = 5.0
        sound.pluck(slid, vol = 0.26, soft = 0.4, seconds = 1.4, drive = 2.0)
    }

    private fun glide() {
        if (play.t - slidAt <= 0.06) return
        val f = pitch()
        sound.tone(slid, 0.17, to = f, wave = PlayWave.SAW, vol = 0.085, cut = 2100.0, vibrato = 5.0, attack = 0.02)
        slidAt = play.t
        slid = f
        shake = max(shake, 3.0)
    }

    // One note of the blues scale a hole.
    private fun huff(harp: Toy, at: ToyPoint) {
        val i = floor((at.x - harp.x + 78) / 15.6).toInt().coerceIn(0, 9)
        if (i == hole && play.t - huffed < 0.3) return
        hole = i
        huffed = play.t
        val key = HOLES[i]
        sound.tone(note(key) * 0.97, 0.42, to = note(key), wave = PlayWave.SQUARE, vol = 0.05, cut = 2400.0, vibrato = 9.0, attack = 0.04)
        sound.tone(note(key + 3), 0.4, wave = PlayWave.SAW, vol = 0.035, cut = 1800.0, vibrato = 9.0, attack = 0.04)
        play.fill(holes[i], "#ffab6b")
        play.after(0.2) { play.fill(holes[i], "#2c1a10") }
        kit.quaver(harp.x - 70 + i * 15.6, 660.0, PlayEngine.ACCENT)
    }

    private fun train() {
        var running = false
        play.toy("train", "Freight train") {
            tap = {
                if (!running) {
                    running = true
                    listOf(0.0, 0.7).forEach { at ->
                        listOf(1.0, 1.26, 1.5).forEach {
                            sound.tone(466 * it, 0.6, wave = PlayWave.TRIANGLE, vol = 0.06, delay = at, attack = 0.08, vibrato = 4.0)
                        }
                    }
                    var clack = -1
                    // Out to the left and in again from the right.
                    play.tween(6.0, {
                        running = false
                        x = home.x
                    }) { u ->
                        val at = home.x - u * 1850
                        x = if (at < -150) at + 1850 else at
                        val k = (u * 48).toInt()
                        if (k != clack) sound.noise(0.05, if (k % 2 == 0) 900.0 else 700.0, vol = 0.05)
                        clack = k
                    }
                }
            }
        }
    }

    private fun radio() {
        val needle = play.part("needle")
        var station = 0
        play.toy("radio", "Old radio") {
            tap = {
                station = (station + 1) % 3
                val tuned = station
                needle.shiftTo(tuned * 7.0, 0.0)
                sound.noise(0.5, 2600.0, vol = 0.08)
                play.wobble(this, A to 20.0, k = 300.0, c = 8.0)
                play.after(0.45) {
                    if (tuned == 0) {
                        play.say("...static...", 1500.0, 640.0, size = 15.0)
                    } else {
                        listOf(listOf(64, 67, 71, 67), listOf(76, 74, 71, 69))[tuned - 1].forEachIndexed { i, key ->
                            sound.tone(note(key), 0.2, wave = PlayWave.TRIANGLE, vol = 0.09, cut = 1300.0, delay = i * 0.18)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val ROOTS = listOf(40, 40, 40, 40, 45, 45, 40, 40, 47, 45, 40, 47)
        val CHORDS = listOf("E", "E", "E", "E7", "A7", "A7", "E", "E", "B7", "A7", "E", "B7")

        /** The bars with a lick over them, and its notes. */
        val LICKS = setOf(1, 3, 6, 10)
        val LICK = listOf(76, 79, 81, 82, 81, 79, 76, 74)
        val HOLES = listOf(64, 67, 69, 70, 71, 74, 76, 79, 81, 83)
    }
}
