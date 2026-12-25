// The score, the bows' ways and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min

/** Six players and a baton: they join one by one, and follow how fast and how high it is waved. */
@Suppress("TooManyFunctions")
internal class OrchestraPlay(private val play: PlayEngine) {
    private inner class Musician(val name: String, label: String) {
        val toy = play.toy(name, label) { tap = { switch(this@Musician) } }
        var plays = false
        val top get() = ToyPoint(toy.x, toy.y - 118 * toy.home.sy)
    }

    private val sound = play.sound
    private val kit = MusicKit(play)
    private val violin = Musician("violin", "Violin")
    private val cello = Musician("cello", "Cello")
    private val flute = Musician("flute", "Flute")
    private val trumpet = Musician("trumpet", "Trumpet")
    private val harp = Musician("harp", "Harp")
    private val timpani = Musician("timp", "Timpani")
    private val all = listOf(violin, cello, flute, trumpet, harp, timpani)
    private val playing get() = all.count { it.plays }
    private var loud = 0.7
    private var resting = false
    private val music = PlayClock(play, 108.0, 2, beat = ::perform)
    private val violinBow = play.part("vbow")
    private val celloBow = play.part("cbow")
    private val harpStrings = play.part("hstr")
    private val sticks = play.part("sticks")
    private val swirl = play.part("swirl")
    private val trail = ArrayDeque<ToyPoint>()

    /** How fast the baton is waved, and for how long it has been held still. */
    private var waved = 0.0
    private var still = 0.0
    private val baton = play.toy("baton", "Baton: hold it and wave") {
        drag = ToyDrag.FREE
        tap = { if (playing == 0) tutti() else repeat(2) { sound.tone(1300.0, 0.04, wave = PlayWave.SQUARE, vol = 0.06, delay = it * 0.15) } }
        grab = {
            trail.clear()
            waved = 300.0
            still = 0.0
        }
        move = { wave() }
        drop = {
            play.home(this, 0.7)
            goOn()
        }
    }

    init {
        label()
        play.inFront(swirl) { baton.front }
        all.forEach { it.toy.node.tint = MusicKit.RESTING }
        play.toy("stand", "Music stand: from the top") {
            tap = {
                sound.noise(0.2, 3000.0, vol = 0.1)
                play.wobble(this, A to 40.0)
                music.rewind()
                play.say("From the top", 170.0, 780.0, size = 17.0)
            }
        }
        play.toy("house", "Audience") { tap = { applaud() } }
        play.tick { dt, _ ->
            swirl.outline(if (trail.size > 2) trail.joinToString("L", "M") { "${it.x.toInt()} ${it.y.toInt()}" } else "")
            if (baton.held) lead(dt) else calmDown(dt)
        }
    }

    private fun label() = play.score("$playing of 6", if (resting) "a rest" else if (playing == 6) "tutti!" else "players in")

    private fun switch(musician: Musician) {
        musician.plays = !musician.plays
        musician.toy.node.tint = if (musician.plays) null else MusicKit.RESTING
        play.wobble(musician.toy, SY to if (musician.plays) 2.4 else -1.6, k = 220.0, c = 8.0)
        resting = false
        if (playing > 0) music.start() else music.stop()
        label()
        val at = musician.top
        if (musician.plays) play.fly("♫", at.x, at.y, size = 26.0) else play.fly("z", at.x, at.y, size = 18.0, color = "dim")
    }

    private fun tutti() {
        play.series(all.size, 0.25) { if (!all[it].plays) switch(all[it]) }
        play.say("Tutti!", 200.0, 700.0, size = 30.0)
    }

    private fun goOn() {
        if (!resting) return
        resting = false
        if (playing > 0) music.start()
        label()
    }

    private fun wave() {
        trail.lastOrNull()?.let { waved += (hypot(baton.x + 57 - it.x, baton.y - 48 - it.y) * 9 - waved) * 0.12 }
        trail += ToyPoint(baton.x + 57, baton.y - 48)
        if (trail.size > 22) trail.removeFirst()
        still = 0.0
        loud = (1.25 - (baton.y - 120) / 900).coerceIn(0.3, 1.2)
        goOn()
    }

    private fun lead(dt: Double) {
        still += dt
        if (still > 0.1) waved *= exp(-dt * 1.2)
        music.bpm += ((66 + waved * 0.24).coerceIn(60.0, 208.0) - music.bpm) * dt * 1.6
        if (still <= 1.4 || resting || !music.on) return
        resting = true
        music.stop()
        label()
        play.say("...", baton.x, baton.y - 40, size = 30.0)
    }

    private fun calmDown(dt: Double) {
        music.bpm += (108 - music.bpm) * dt * 0.3
        loud += (0.7 - loud) * dt * 0.4
        trail.removeFirstOrNull()
    }

    private fun applaud() {
        play.crowd()
        kit.applause(40, 1.8)
        val whole = playing == 6
        play.fly(if (whole) "Bravo! Encore!" else "clap clap", 420.0, 90.0, size = if (whole) 34.0 else 20.0, bold = true, vy = 24.0, life = 1.5)
        if (!whole) return
        play.series(all.size, 0.1) { play.wobble(all[it].toy, SY to -3.0, k = 90.0, c = 6.0) }
        play.series(14, 0.08) {
            play.fly(
                "✿", play.rnd(100.0, 1500.0), 72.0, size = play.rnd(14.0, 24.0), color = play.pick(listOf("#e0606a", "#f0c060", "#ffffff")),
                vy = 160.0, gravity = 200.0, va = 120.0, life = 2.0,
            )
        }
    }

    private fun puff(musician: Musician) {
        kit.nod(musician.name, 4.0)
        if (play.chance(0.5)) kit.quaver(musician.top.x, musician.top.y)
    }

    // Eight bars of eight; the melody is written as step to key and length.
    private fun perform(i: Int) {
        val step = i % 64
        val beat = 60 / music.bpm / 2
        val root = BASS[step / 8]
        val melody = MELODY[step]
        if (violin.plays && melody != null) bow(melody, step, beat)
        if (cello.plays && step % 4 == 0) hum(root, step, beat)
        if (flute.plays && step % 2 == 0) {
            val key = TRIADS.getValue(root)[step / 2 % 3] + 24
            sound.tone(note(key), beat * 1.4, vol = 0.045 * loud, vibrato = 6.0, attack = 0.03)
            if (step % 4 == 0) puff(flute)
        }
        if (trumpet.plays && melody != null && (step >= 32 || step % 16 < 8)) {
            sound.tone(note(melody.first), melody.second * beat * 0.85, wave = PlayWave.SQUARE, vol = 0.055 * loud, cut = 1700.0, attack = 0.02)
            puff(trumpet)
            kit.jig("trumpet", -7.0)
        }
        if (harp.plays) {
            sound.pluck(note(TRIADS.getValue(root)[step % 3] + 12 * (step / 3 % 2)), vol = 0.11 * loud, soft = 0.8, seconds = 1.2)
            if (step % 4 == 0) {
                puff(harp)
                harpStrings.shiftTo(play.rnd(-1.5, 1.5), 0.0)
            }
        }
        if (timpani.plays && (step % 8 == 0 || step % 16 == 12 || step > 59)) roll(root)
    }

    private fun bow(melody: Pair<Int, Int>, step: Int, beat: Double) {
        val (key, length) = melody
        sound.tone(note(key + 12), length * beat * 1.05, wave = PlayWave.SAW, vol = 0.075 * loud, cut = 2300.0, vibrato = 5.0, attack = 0.05)
        puff(violin)
        val down = step % 4 != 0
        play.tween(beat * length * 0.9) { u ->
            val v = if (down) u else 1 - u
            violinBow.shiftTo(v * 24 - 12, 4 - v * 9)
        }
    }

    private fun hum(root: Int, step: Int, beat: Double) {
        val down = step % 8 != 0
        sound.tone(note(if (down) root - 5 else root), beat * 4, wave = PlayWave.SAW, vol = 0.13 * loud, cut = 700.0, vibrato = 2.0, attack = 0.06)
        puff(cello)
        play.tween(beat * 3.6) { u -> celloBow.shiftTo((if (down) u else 1 - u) * 26 - 13, 0.0) }
    }

    private fun roll(root: Int) {
        sound.tone(note(root - 5), 0.5, to = note(root - 7), vol = min(0.3, 0.3 * loud))
        sound.noise(0.05, 300.0, vol = 0.12 * loud)
        kit.nod("timp", 5.0)
        play.tween(0.14) { u -> sticks.shiftTo(0.0, -12 * (1 - u)) }
    }

    private companion object {
        /** The Ode to Joy, long out of copyright: keys and lengths. */
        val MELODY: Map<Int, Pair<Int, Int>> = buildMap {
            var at = 0
            listOf(
                64 to 2, 64 to 2, 65 to 2, 67 to 2, 67 to 2, 65 to 2, 64 to 2, 62 to 2, 60 to 2, 60 to 2, 62 to 2, 64 to 2, 64 to 3, 62 to 1, 62 to 4,
                64 to 2, 64 to 2, 65 to 2, 67 to 2, 67 to 2, 65 to 2, 64 to 2, 62 to 2, 60 to 2, 60 to 2, 62 to 2, 64 to 2, 62 to 3, 60 to 1, 60 to 4,
            ).forEach {
                put(at, it)
                at += it.second
            }
        }
        val BASS = listOf(48, 43, 45, 43, 48, 43, 45, 48)
        val TRIADS = mapOf(48 to listOf(60, 64, 67), 43 to listOf(59, 62, 67), 45 to listOf(57, 60, 64))
    }
}
