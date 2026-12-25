// The strings' places, the chords and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A guitar to strum, six chords, a songbook that plays by itself, birds on a wire that sing the chord and a fox who listens. */
internal class GuitarPlay(private val play: PlayEngine) {
    /** A chord: the key of each string, 0 for one that is not played. */
    private class Chord(val name: String, vararg val keys: Int)

    private val sound = play.sound
    private val kit = MusicKit(play)
    private val strings = play.art.parts("str")
    private val swing = DoubleArray(6)
    private var chord = CHORDS[0]

    /** How far the pegs have put it out of tune, in semitones. */
    private var detuned = 0.0
    private var charmed = 0.0
    private var handX = 0.0
    private val birds = List(6) { i -> play.toy("bird$i", "Bird") { press = { sing(this, i) } } }
    private val book = PlayClock(play, 92.0, 2, 0.06, ::pick)
    private val fox = play.walker("fox", "Fox", PlayWalkerRules(walk = 30.0, from = 1430.0, to = 1550.0, think = ::foxThinks)) { walker ->
        tap = {
            walker.stay("sit", 3.0)
            listOf(600.0, 800.0, 700.0).forEachIndexed { i, f ->
                sound.tone(f, 0.16, to = f * 1.4, wave = PlayWave.TRIANGLE, vol = 0.08, delay = i * 0.16)
            }
            play.fly("♥", x, y - 100, size = 20.0, color = "#e0563c")
        }
    }

    init {
        name("strum the strings")
        play.toy("strings", "Guitar strings: click one or strum") {
            drag = ToyDrag.OWN
            press = { at ->
                handX = at.x
                PLACES.indexOfFirst { abs(it - at.x) < 6 }.takeIf { it >= 0 }?.let { ring(it) }
            }
            move = { at ->
                cross(handX, at.x)
                handX = at.x
            }
        }
        CHORDS.forEachIndexed { i, chord ->
            play.toy("ch$i", "${chord.name} chord") {
                press = {
                    this@GuitarPlay.chord = chord
                    name(if (book.on) "songbook playing" else "strum the strings")
                    play.wobble(this, A to 160.0, SY to 2.0, k = 260.0)
                    if (!book.on) strum()
                }
            }
        }
        play.toy("wood", "Guitar body: knock") {
            press = {
                sound.tone(120.0, 0.12, to = 70.0, vol = 0.28)
                sound.noise(0.04, 700.0, vol = 0.12)
                play.fly("tok", 78.0, 800.0, size = 18.0, bold = true, color = "two")
            }
        }
        repeat(3, ::peg)
        play.toy("book", "Songbook") {
            tap = {
                sound.noise(0.2, 3000.0, vol = 0.1)
                play.wobble(this, A to 50.0, k = 240.0)
                if (book.on) book.stop() else book.start()
                name(if (book.on) "songbook playing" else "strum the strings")
            }
        }
        play.tick { dt, t ->
            strings.forEachIndexed { i, string ->
                swing[i] *= exp(-dt * 3.2)
                val x = PLACES[i]
                val by = if (swing[i] > 0.05) swing[i] * sin(t * (70 + i * 9)) * 2 else 0.0
                string.outline("M$x 463Q${x + by} 650 $x 831")
            }
            if (charmed > t && fox.pose == "sleep") fox.stay("sit", 3.0)
            fox.toy.a = if (charmed > t && fox.pose == "sit") sin(t * 5) * 4 else fox.toy.a * exp(-dt * 6)
        }
    }

    private fun name(what: String) = play.score(chord.name, what)

    private fun foxThinks(fox: PlayWalker) = when {
        charmed > play.t -> fox.stay("sit", 1.0)
        play.chance(0.6) -> fox.stay("sleep", 6.0)
        else -> fox.go(play.rnd(1430.0, 1540.0))
    }

    private fun ring(i: Int, v: Double = 0.2) {
        swing[i] = 6.5 - i * 0.5
        val key = chord.keys[i]
        if (key == 0) sound.noise(0.04, 500.0, vol = 0.06) else sound.pluck(note(key) * exp(detuned * 0.05776), vol = v, soft = 0.55, seconds = 2.0)
    }

    private fun strum() {
        play.series(6, 0.026) { ring(it, 0.17) }
        play.after(0.1) {
            kit.quaver(156.0, 640.0)
            birds.filterIndexed { i, _ -> i % 2 == CHORDS.indexOf(chord) % 2 }.forEach { play.hop(it, it.home.x, it.home.y, 7.0, 0.25) }
        }
        charmed = play.t + 3
    }

    // Every string between where the hand was and where it is now, in the order it met them.
    private fun cross(from: Double, to: Double) {
        val met = PLACES.indices.filter { PLACES[it] > min(from, to) && PLACES[it] <= max(from, to) }.let { if (to < from) it.reversed() else it }
        if (met.isEmpty()) return
        play.series(met.size, 0.012) { ring(met[it]) }
        charmed = play.t + 3
        if (met.size > 2) kit.quaver(156.0, 660.0)
    }

    private fun sing(bird: Toy, i: Int) {
        val key = chord.keys[i].takeIf { it > 0 } ?: chord.keys[3]
        sound.tone(note(key + 24), 0.22, to = note(key + 26), vol = 0.07)
        sound.tone(note(key + 24), 0.18, vol = 0.06, delay = 0.2)
        play.hop(bird, bird.home.x, bird.home.y, 9.0, 0.3)
        play.fly("♪", bird.x, 84.0, size = 16.0, vy = 20.0)
    }

    private fun peg(i: Int) = play.toy("peg$i", "Tuning peg") {
        tap = {
            play.spring(this, A to (springs[A.ordinal]?.to ?: a) + 90, k = 120.0, c = 10.0)
            detuned = listOf(0.45, -0.5, 0.0)[i]
            sound.tone(note(55), 0.4, to = note(55 + listOf(1, -1, 0)[i]), wave = PlayWave.TRIANGLE, vol = 0.12)
            play.fly(listOf("a bit sharp", "a bit flat", "in tune")[i], 60.0, 480.0 + i * 44, size = 15.0, bold = true, vx = 30.0, vy = -46.0, life = 1.5)
        }
    }

    // The songbook picks its strings one by one and goes on to the next chord every second bar.
    private fun pick(i: Int) {
        val step = i % 8
        ring(PATTERN[step].takeIf { chord.keys[it] > 0 } ?: chord.keys.indexOfFirst { it > 0 }, 0.19)
        if (step == 0) {
            kit.quaver(156.0, 640.0)
            charmed = play.t + 4
        }
        if (i % 16 == 15) {
            chord = CHORDS[(CHORDS.indexOf(chord) + 1) % 4]
            name("songbook playing")
        }
    }

    private companion object {
        val PLACES = listOf(126.0, 138.0, 150.0, 162.0, 174.0, 186.0)
        val CHORDS = listOf(
            Chord("G", 43, 47, 50, 55, 59, 67), Chord("D", 0, 0, 50, 57, 62, 66), Chord("Em", 40, 47, 52, 55, 59, 64), Chord("C", 0, 48, 52, 55, 60, 64),
            Chord("Am", 0, 45, 52, 57, 60, 64), Chord("F", 41, 48, 53, 57, 60, 65),
        )
        val PATTERN = listOf(0, 3, 4, 5, 4, 3, 1, 4)
    }
}
