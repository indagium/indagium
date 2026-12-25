// The beat, the places and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** A stage with a drum kit, an octopus who can play all of it, a guitar, an amplifier that goes to ten and a hedgehog for the crowd. */
@Suppress("TooManyFunctions")
internal class RockPlay(private val play: PlayEngine) {
    private class Drum(val toy: Toy, val cymbal: Boolean, val sound: () -> Unit)

    private class Wave(val node: PlayNode) {
        var age = 9.0
    }

    private val sound = play.sound
    private val kit = MusicKit(play)
    private var volume = 5
    private var hum = 0.0
    private val lamps = play.art.parts("led")
    private val waves = play.art.parts("wave").map(::Wave)
    private var nextWave = 0
    private val fans = play.art.parts("fan")
    private val armL = play.part("aL")
    private val armR = play.part("aR")
    private val drums: Map<String, Drum> = mapOf(
        drum("kick", "Bass drum") { kit.kick(1.1) }, drum("snare", "Snare") { kit.snare(1.2) }, drum("tom1", "High tom") { kit.tom(190.0) },
        drum("tom2", "Low tom") { kit.tom(150.0) }, drum("floor", "Floor tom") { kit.tom(100.0, 1.2) }, drum("hat", "Hi-hat") { kit.hat(1.6, 0.08) },
        drum("crash", "Crash cymbal") { kit.crash(1.2) },
    )
    private val beat = PlayClock(play, 128.0, 2, beat = ::perform)
    private var counting = false
    private val dial = PlayDial()
    private val knob = play.toy("knob", "Volume knob: turn it") {
        drag = ToyDrag.OWN
        a = -2.0
        grab = {
            dial.release()
            springs.fill(null)
        }
        move = { at -> turnKnob(this, at) }
    }
    private var riff = 0
    private var bent: Double? = null
    private var bentAt = 0.0
    private val spots = List(3, ::spot)
    private var surfing = false

    init {
        knob.tap = {
            val v = if (volume >= 10) 1 else volume + 1
            play.spring(knob, A to -150 + v * 29.7, k = 260.0, c = 16.0)
            turnUp(v)
            chord(40, 0.6)
        }
        // Where it was turned to is where it stays.
        knob.drop = {
            play.spring(knob, A to -150 + volume * 29.7, k = 260.0, c = 16.0)
            chord(40, 1.2)
            if (volume > 9) {
                play.say("LOUDER!", 800.0, 320.0, size = 64.0, life = 1.8)
                flames()
            }
        }
        turnUp(5)
        play.toy("axe", "Electric guitar: play it, drag it to bend") {
            drag = ToyDrag.FREE
            press = { chord(RIFF[riff++ % RIFF.size]) }
            tap = {
                play.wobble(this, A to -120.0, k = 220.0)
                kit.quaver(x, y - 90)
            }
            move = { bend(this) }
            drop = {
                bent = null
                play.home(this, 0.6)
                play.after(0.6) { chord(40, 1.6) }
            }
        }
        play.toy("octo", "Octopus drummer") { tap = { if (beat.on || counting) finish() else countIn() } }
        play.toy("amp", "Amplifier") {
            tap = {
                sound.tone(60.0, 1.2, wave = PlayWave.SAW, vol = 0.12, cut = 300.0)
                sound.tone(1800.0, 1.4, to = 2600.0, vol = 0.03 + volume * 0.004, attack = 0.5)
                hum = 10.0
            }
        }
        play.toy("fireA", "Flames") { tap = { flames() } }
        play.toy("crowdz", "Crowd") {
            tap = {
                play.crowd()
                sound.noise(1.8, 900.0, vol = 0.12, attack = 0.4)
                play.fly("WOOO", 420.0, 90.0, size = 28.0, bold = true, vy = 24.0, life = 1.5)
            }
        }
        hedgehog()
        val cones = play.part("cones")
        val strings = play.part("axs")
        play.tick { dt, t ->
            hum *= exp(-dt * 3)
            cones.shiftTo(0.0, sin(t * 80) * hum * 0.16)
            strings.shiftTo(0.0, sin(t * 95) * hum * 0.14)
            spots.forEachIndexed { i, spot -> spot.a = sin(t * (if (beat.on) 2.2 else 0.6) + i * 2) * 16 }
            waves.filter { it.age < 0.7 }.forEach { spread(it, dt) }
        }
    }

    private fun drum(name: String, label: String, sound: () -> Unit): Pair<String, Drum> {
        val toy = play.toy(name, label) {
            press = {
                strike(name)
                reach(name)
                if (name == "crash") jump()
            }
        }
        return name to Drum(toy, name == "hat" || name == "crash", sound)
    }

    private fun strike(name: String) {
        val drum = drums.getValue(name)
        drum.sound()
        if (drum.cymbal) {
            play.wobble(drum.toy, A to if (name == "crash") 260.0 else 120.0, k = 220.0, c = 5.0)
        } else {
            play.wobble(drum.toy, SX to 1.6, SY to if (name == "kick") 1.6 else -2.0, k = 420.0, c = 12.0)
        }
    }

    // The arm on the drum's side goes to it and a little up again.
    private fun reach(name: String) {
        val at = drums.getValue(name).toy
        val side = if (at.x < 156) -1 else 1
        val arm = if (side < 0) armL else armR
        val x = at.x - 156
        val y = at.y - 808
        arm.outline("M${30 * side} -56C${60 * side} ${y - 40} ${x - 6 * side} ${y - 50} $x $y")
        play.after(0.13) { arm.outline("M${30 * side} -56C${70 * side} -66 ${72 * side} ${y - 44} $x ${y - 30}") }
    }

    private fun turnUp(to: Int) {
        volume = to
        val words = if (to > 9) "the window rattles" else if (to > 7) "loud" else if (to < 3) "the neighbours thank you" else "turn it up"
        play.score("Vol $to", words)
        lamps.forEachIndexed { i, lamp -> lamp.opacity = if (i < ceil(to * 0.6)) 1f else 0.18f }
    }

    private fun turnKnob(knob: Toy, at: ToyPoint) {
        knob.a = dial.turn(knob, at).coerceIn(-150.0, 147.0)
        val v = ((knob.a + 150) / 29.7).roundToInt().coerceIn(0, 10)
        if (v == volume) return
        turnUp(v)
        sound.tone(800.0, 0.02, wave = PlayWave.SQUARE, vol = 0.03)
    }

    private fun chord(root: Int, seconds: Double = 1.1) {
        val k = 0.35 + volume * 0.07
        listOf(0, 7, 12).forEach { sound.pluck(note(root + it), vol = 0.13 * k, soft = 0.15, seconds = seconds, drive = 3 + volume * 1.6) }
        hum = 6.0 + volume
        waves[nextWave++ % waves.size].age = 0.0
        jump()
        if (volume > 9) drums.values.forEach { play.wobble(it.toy, A to play.rnd(-60.0, 60.0), k = 300.0, c = 9.0) }
    }

    private fun bend(axe: Toy) {
        if (play.t - bentAt <= 0.08) return
        bentAt = play.t
        val key = 52 + (770 - axe.y) / 28

        fun f(k: Double) = note(40) * exp((k - 40) * 0.05776)
        sound.tone(f(bent ?: key), 0.16, to = f(key), wave = PlayWave.SAW, vol = 0.05 + volume * 0.006, cut = 1400.0 + volume * 220, attack = 0.01)
        bent = key
        hum = 8.0
    }

    private fun spread(wave: Wave, dt: Double) {
        wave.age += dt
        val r = 60 + wave.age * (260 + volume * 60)
        wave.node.outline("M${1450 - r * 0.62} ${800 - r * 0.6}Q${1450 - r * 1.2} 800 ${1450 - r * 0.62} ${min(890.0, 800 + r * 0.6)}")
        wave.node.opacity = max(0.0, 0.5 * (1 - wave.age / 0.7)).toFloat()
    }

    /** The front rows jump. */
    private fun jump() = play.tween(0.34) { u ->
        fans.forEachIndexed { i, fan -> fan.shiftTo(0.0, -sin(u * PI) * (3 + i * 7 % 5) * (0.5 + volume / 14.0)) }
    }

    private fun countIn() {
        counting = true
        repeat(4) { sound.tone(1500.0, 0.04, wave = PlayWave.SQUARE, vol = 0.07, delay = it * 0.234) }
        play.say("1, 2, 3, 4!", 170.0, 630.0, size = 24.0)
        play.after(0.94) {
            if (counting) beat.start(over = true)
            counting = false
        }
    }

    private fun finish() {
        counting = false
        beat.stop()
        strike("crash")
        play.say("Ba dum tss", 170.0, 630.0, size = 22.0)
    }

    private fun perform(i: Int) {
        val step = i % 8
        val bar = i / 8 % 4
        (if (bar == 3) FILL else BEAT)[step].forEach {
            strike(it)
            reach(it)
        }
        if (i % 32 == 0 && i > 0) strike("crash")
        if (step % 2 == 0) kit.nod("octo", 7.0)
        val root = listOf(40, 40, 43, 45)[bar]
        sound.pluck(note(root), vol = 0.13 + volume * 0.008, soft = 0.25, seconds = 0.24, drive = 3.0 + volume)
        sound.pluck(note(root + 7), vol = 0.1, soft = 0.25, seconds = 0.24, drive = 3.0 + volume)
        hum = max(hum, 4.0)
        if (step % 4 == 0) {
            waves[nextWave++ % waves.size].age = 0.0
            jump()
        }
    }

    private fun flames() {
        sound.noise(0.9, 380.0, vol = 0.28, attack = 0.04)
        play.series(34, 0.016) {
            play.fly(
                "●", 1276 + play.rnd(-8.0, 8.0), 846.0, size = play.rnd(16.0, 34.0), color = play.pick(listOf("#ffd23f", "#ff8a2c", "#ff4d5e")),
                vx = play.rnd(-46.0, 46.0), vy = play.rnd(-900.0, -500.0), gravity = 500.0, life = play.rnd(0.4, 0.8), grow = 0.9,
            )
        }
        jump()
    }

    private fun spot(i: Int): Toy {
        var lit = true
        return play.toy("spot$i", "Spotlight") {
            val beam = part("sb")
            tap = {
                lit = !lit
                beam.opacity = if (lit) 0.16f else 0f
                sound.noise(0.05, 1500.0, vol = 0.12)
            }
        }
    }

    private fun hedgehog() = play.toy("hog", "Hedgehog: throw it into the crowd") {
        phys = true
        drag = ToyDrag.FREE
        r = 30.0
        bounce = 0.35
        fric = 3.0
        rolls = false
        comeback = 3.0
        tap = {
            play.hop(this, home.x, home.y, 90.0, 0.6) { play.thud(700.0) }
            play.say("Yeah!", 1340.0, 760.0, size = 24.0)
            sound.tone(300.0, 0.4, to = 520.0, wave = PlayWave.SAW, vol = 0.09, cut = 1400.0, vibrato = 20.0)
        }
        bump = { what, v -> if (what == ToyBump.TOP) surf(this) else if (v > 200) play.thud(v) }
        step = { if (y < 122) surf(this) }
    }

    // On the hands of the crowd in the tab bar to its other end, and home from there.
    private fun surf(hog: Toy) {
        if (surfing) return
        surfing = true
        hog.asleep = true
        hog.hopping = true
        hog.vx = 0.0
        hog.vy = 0.0
        val from = hog.x.coerceIn(160.0, 1450.0)
        val to = if (from < 800) 1380.0 else 220.0
        play.say("Stage dive!", from, 170.0, size = 30.0)
        repeat(30) { sound.noise(0.05, play.rnd(700.0, 1600.0), vol = 0.05, delay = play.rnd(0.0, 2.0)) }
        play.tween(2.6, {
            surfing = false
            hog.hopping = false
            if (!hog.held) play.home(hog, 0.8)
        }) { u ->
            if (hog.held) return@tween
            hog.x = from + (to - from) * u
            hog.y = 104 - abs(sin(u * 19)) * 12
            hog.a = -90 + sin(u * 19) * 14
            if (play.chance(0.2)) jump()
        }
    }

    private companion object {
        val RIFF = listOf(40, 40, 43, 40, 45, 43, 40, 38)
        val BEAT = listOf(
            listOf("kick", "hat"), listOf("hat"), listOf("snare", "hat"), listOf("hat"), listOf("kick", "hat"), listOf("kick", "hat"), listOf("snare", "hat"),
            listOf("hat"),
        )
        val FILL = listOf(
            listOf("snare"), listOf("snare"), listOf("tom1"), listOf("tom1"), listOf("tom2"), listOf("tom2"), listOf("floor"), listOf("floor", "crash"),
        )
    }
}
