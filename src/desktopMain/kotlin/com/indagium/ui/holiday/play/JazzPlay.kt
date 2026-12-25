// The walking bass, the riff, the places and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.floor
import kotlin.math.sin

/** A quartet that swings, whoever of it is in, and a golden horn for a solo that is always in key. */
@Suppress("TooManyFunctions")
internal class JazzPlay(private val play: PlayEngine) {
    private inner class Player(val name: String, label: String) {
        val toy = play.toy(name, label) { tap = { switch(this@Player) } }
        var plays = false
        val top get() = ToyPoint(toy.x, toy.y - 126)
    }

    private val sound = play.sound
    private val kit = MusicKit(play)
    private val bass = Player("bass", "Bass player")
    private val drums = Player("drums", "Drummer")
    private val keys = Player("keys", "Pianist")
    private val sax = Player("sax", "Frog with a saxophone")
    private val all = listOf(bass, drums, keys, sax)
    private val playing get() = all.count { it.plays }
    private val music = PlayClock(play, 132.0, 2, 0.32, ::perform)
    private val bassString = play.part("bstr")
    private val brushes = play.part("brsh")
    private val ride = play.toy("ride", "Ride cymbal") {
        press = {
            kit.hat(1.6, 0.5)
            play.wobble(this, A to 160.0, k = 180.0, c = 4.0)
        }
    }

    /** The last note of the solo, and when it was blown. */
    private var blown = -1
    private var blownAt = -9.0
    private val horn = play.toy("horn", "Golden horn: hold it and move for a solo") {
        drag = ToyDrag.FREE
        tap = {
            listOf(72, 75, 76, 79).forEachIndexed { i, key ->
                sound.tone(note(key), 0.22, wave = PlayWave.SAW, vol = 0.1, cut = 2200.0, delay = i * 0.11, attack = 0.02)
            }
            play.say("Hold me and move", 1400.0, 640.0, size = 16.0)
        }
        grab = {
            blown = -1
            if (playing == 0) listOf(bass, drums).forEach(::switch)
        }
        drop = {
            play.home(this, 0.6)
            if (play.t - blownAt < 3) {
                kit.applause(24, 1.2, delay = 0.2)
                play.say("Yeah, cat!", 800.0, 120.0, size = 24.0)
            }
        }
    }
    private var lit = true
    private var flickers = 0.0
    private var tips = 0

    init {
        play.score("0 of 4", "in the band")
        all.forEach { it.toy.node.tint = MusicKit.RESTING }
        play.toy("snr", "Snare") {
            press = {
                kit.snare(0.9)
                play.wobble(this, SY to -3.0, k = 300.0, c = 9.0)
            }
        }
        play.toy("upright", "Piano") {
            press = { at ->
                sound.pluck(note(SCALE[floor((at.x - 1430) / 11).toInt().coerceIn(0, 13)]), vol = 0.22, soft = 0.95)
                kit.nod("keys", 3.0)
                kit.quaver(at.x, 810.0)
            }
        }
        room()
        light()
    }

    private fun room() {
        play.toy("neon", "Neon sign") {
            tap = {
                lit = !lit
                sound.tone(120.0, 0.3, wave = PlayWave.SQUARE, vol = 0.05, cut = 800.0)
                flickers = play.t + 0.7
            }
        }
        repeat(2) { i ->
            var on = true
            play.toy("lamp$i", "Lamp") {
                val bulb = part("lb")
                tap = {
                    on = !on
                    play.fill(bulb, if (on) "#ffe9a8" else "#5a5478")
                    sound.tone(500.0, 0.04, wave = PlayWave.SQUARE, vol = 0.05)
                    play.wobble(this, A to 60.0, k = 60.0, c = 3.0)
                }
            }
        }
        play.toy("glass", "Glass") {
            tap = {
                sound.tune(2093.0, 2637.0, gap = 0.05, seconds = 0.9, wave = PlayWave.SINE, vol = 0.06)
                play.wobble(this, A to 70.0, k = 200.0, c = 5.0)
                play.say("Cheers", 1530.0, 640.0, size = 18.0)
            }
        }
        play.toy("tip", "Tip jar") {
            tap = {
                tips++
                val words = if (tips % 5 == 0) "Big spender!" else "Thank you!"
                play.wobble(this, SY to -3.0, k = 260.0)
                sound.tone(2100.0, 0.25, wave = PlayWave.TRIANGLE, vol = 0.07)
                play.fly("●", 1463.0, 800.0, size = 14.0, color = "#ffb84d", vy = 60.0, gravity = 600.0, life = 0.45)
                play.after(0.5) { play.say(words, 1430.0, 850.0, size = 15.0) }
            }
        }
    }

    private fun light() {
        val beam = play.part("beam")
        val tube = play.part("tube")
        var x = 230.0
        var y = 780.0

        fun shine() = beam.outline("M790 30L${x - 92} ${y}A92 34 0 0 0 ${x + 92} ${y}Z")
        shine()
        play.tick { dt, t ->
            val to = play.pointer ?: ToyPoint(230.0, 780.0)
            x += (to.x - x) * dt * 5
            y += (to.y - y) * dt * 5
            shine()
            tube.opacity = when {
                flickers > t -> if (play.chance(0.5)) 0.15f else 1f
                !lit -> 0.15f
                else -> if (play.chance(0.004)) 0.4f else 1f
            }
            if (horn.held) solo()
            if (horn.held) horn.a = sin(t * 7) * 6
        }
    }

    private fun switch(player: Player) {
        player.plays = !player.plays
        player.toy.node.tint = if (player.plays) null else MusicKit.RESTING
        play.wobble(player.toy, SY to if (player.plays) 2.0 else -1.6, k = 220.0, c = 8.0)
        if (playing > 0) music.start() else music.stop()
        play.score("$playing of 4", listOf("in the band", "solo", "a duo", "a trio", "the whole quartet")[playing])
        play.fly(if (player.plays) "♫" else "z", player.top.x, player.top.y, size = 24.0)
    }

    private fun perform(i: Int) {
        val step = i % 32
        if (bass.plays && step % 2 == 0) {
            val key = note(WALK[step / 2] - 12)
            sound.pluck(key, vol = 0.34, soft = 1.0, seconds = 0.6)
            sound.tone(key, 0.3, vol = 0.14)
            kit.nod("bass", 4.0)
            bassString.shiftTo(if (step % 4 == 0) -1.5 else 1.5, 0.0)
            if (step % 8 == 0) kit.quaver(bass.top.x, bass.top.y)
        }
        if (drums.plays) brush(step)
        if (keys.plays && step % 8 in COMPING && play.chance(0.75)) {
            val long = step % 8 == 4
            VOICES[step / 8].forEach { sound.pluck(note(it), vol = 0.09, soft = 0.95, seconds = if (long) 0.9 else 0.35) }
            kit.nod("keys", 3.0)
            if (long) kit.quaver(keys.top.x, keys.top.y)
        }
        // Two choruses of the riff, two of rest; the player's own solo goes before it.
        if (sax.plays && !horn.held && i / 64 % 2 == 0) RIFF[i % 64]?.let(::blow)
    }

    private fun brush(step: Int) {
        if (step % 2 == 0 || step % 4 == 3) {
            kit.hat(if (step % 4 == 2) 1.0 else 0.7, 0.12)
            play.wobble(ride, A to 60.0, k = 180.0, c = 6.0)
        }
        if (step % 4 == 2) {
            kit.brush(1.4)
            kit.nod("drums", 3.0)
        }
        if (step % 8 == 0) kit.kick(0.35)
        if (play.chance(0.12)) kit.snare(0.3)
        brushes.shiftTo(0.0, if (step % 2 == 0) 4.0 else 0.0)
    }

    private fun blow(key: Int) {
        sound.tone(note(key) * 0.97, 0.34, to = note(key), wave = PlayWave.SAW, vol = 0.09, cut = 1900.0, vibrato = 6.0, attack = 0.03)
        sound.tone(note(key), 0.34, wave = PlayWave.SQUARE, vol = 0.036, cut = 900.0, attack = 0.03)
        kit.nod("sax", 3.0)
        kit.jig("sax", -8.0)
        if (play.chance(0.5)) kit.quaver(sax.top.x, sax.top.y, "#ffb84d")
    }

    // The height of the horn picks the note; one that is held is blown again.
    private fun solo() {
        val i = floor((880 - horn.y) / 58).toInt().coerceIn(0, 13)
        val since = play.t - blownAt
        if (since < 0.07 || (i == blown && since <= 0.34)) return
        blown = i
        blownAt = play.t
        val f = note(SCALE[i])
        sound.tone(f * 0.96, 0.4, to = f, wave = PlayWave.SAW, vol = 0.13, cut = 2200.0, vibrato = 7.0, attack = 0.02)
        kit.quaver(horn.x, horn.y - 50, "#ffb84d")
    }

    private companion object {
        val WALK = listOf(50, 53, 57, 56, 55, 59, 62, 61, 60, 64, 67, 64, 57, 61, 64, 51)
        val VOICES = listOf(listOf(53, 57, 60, 64), listOf(53, 57, 59, 64), listOf(52, 55, 59, 62), listOf(55, 58, 61, 64))
        val COMPING = setOf(1, 4, 7)
        val SCALE = listOf(57, 60, 62, 63, 64, 67, 69, 72, 74, 75, 76, 79, 81, 84)
        val RIFF = mapOf(
            0 to 69, 3 to 72, 4 to 74, 7 to 76, 10 to 74, 11 to 72, 16 to 71, 19 to 74, 22 to 77, 23 to 76, 26 to 74, 32 to 76, 35 to 79, 36 to 76, 39 to 74,
            42 to 72, 48 to 73, 51 to 76, 52 to 79, 55 to 77, 58 to 76, 59 to 73,
        )
    }
}
