// The fire's ways, the places and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import com.indagium.ui.holiday.play.ToyValue.X
import com.indagium.ui.holiday.play.ToyValue.Y
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** A fire that burns down and has to be fed, a marshmallow to turn golden over it, and an old dog who lies where it is warm enough. */
@Suppress("TooManyFunctions")
internal class FiresidePlay(private val play: PlayEngine) {
    private class Tongue(val node: PlayNode, val size: Double, val phase: Double)

    private class Frost(val node: PlayNode) {
        val x = 1430 + (node.attrs["cx"]?.toDouble() ?: 0.0)
        val y = 726 + (node.attrs["cy"]?.toDouble() ?: 0.0)
        var thick = 0.75
        var most = 0.75
    }

    private val sound = play.sound
    private val pack = PlayPack(play)

    /** How well the fire burns: embers below 0.3, roaring above 1. */
    private var heat = 0.62
    private var pumped = 0.0
    private var golden = 0

    /** How far the marshmallow is: 1 golden, 2 burnt. */
    private var toast = 0.0
    private val tongues = listOf(Tongue(play.part("flameC"), 1.12, 0.0), Tongue(play.part("flameB"), 0.86, 1.3), Tongue(play.part("flameA"), 0.52, 2.6))
    private val glow = play.part("glow")
    private val ember = play.part("ember")
    private val sweet = play.part("mm")
    private val dog = pack.animal(
        "dog", "Old dog",
        PackRules(walk = 44.0, tap = ::pet, urge = { settle(it) }),
    )
    private val stick = play.toy("stick", "Marshmallow stick: hold it over the fire") {
        drag = ToyDrag.FREE
        tap = {
            play.say("Hold me over the fire", 210.0, 530.0, size = 16.0)
            play.wobble(this, A to 60.0)
        }
        drop = {
            if (toast > 0.12) judge()
            play.spring(this, X to home.x, Y to home.y, A to home.a, k = 90.0, c = 12.0)
        }
    }
    private val frost = play.art.parts("frost").map(::Frost)
    private val wicks = mutableListOf<Pair<PlayNode, () -> Boolean>>()

    /** The record on the gramophone; 0 when it stands still. */
    private var record = 0
    private var records = 0

    init {
        play.score("0", "perfect marshmallows")
        repeat(3) { i -> log(i) }
        val bellows = play.part("bel")
        play.toy("bell", "Bellows: click to pump") {
            tap = {
                play.tween(0.36) { u -> bellows.scaleTo(1.0, 1 - 0.55 * sin(u * PI)) }
                sound.noise(0.35, 700.0, vol = 0.16, attack = 0.08)
                pumped = play.t + 0.7
                heat = min(1.35, heat + 0.1)
                sparks(16)
                crackle(5)
            }
        }
        play.toy("pane", "Frosty window: wipe it") {
            drag = ToyDrag.OWN
            tap = { at ->
                play.thud(250.0)
                wipe(at)
            }
            move = ::wipe
        }
        repeat(2, ::candle)
        repeat(13, ::lamp)
        val disc = play.part("disc")
        play.toy("gram", "Gramophone") { tap = { if (record != 0) stopRecord(disc) else startRecord(disc) } }
        play.toy("mug", "Cocoa") {
            tap = {
                play.wobble(this, A to 70.0, k = 260.0, c = 6.0)
                repeat(3) { sound.noise(0.09, 1000.0, vol = 0.08, delay = it * 0.13) }
                play.say("Slurp", x, 840.0, size = 18.0)
            }
        }
        burn(0.0, 0.0)
        play.tick { dt, t ->
            burn(dt, t)
            if (stick.held) roast(dt)
            frost.forEach {
                it.thick = min(it.most, it.thick + 0.024 * dt)
                it.node.opacity = it.thick.toFloat()
            }
            wicks.forEachIndexed { i, (wick, lit) -> if (lit()) wick.turnTo(sin(t * 5 + i * 2) * 4, 0.0, -30.0) }
        }
        play.onScene(::freeze)
        freeze(0)
    }

    private fun crackle(times: Int = 3, vol: Double = 0.14) = repeat(times) {
        sound.noise(0.03, play.rnd(1500.0, 4200.0), vol = play.rnd(0.4, 1.0) * vol, delay = play.rnd(0.0, 0.4))
    }

    private fun sparks(times: Int) = repeat(times) {
        play.fly(
            "●", 156 + play.rnd(-60.0, 60.0), 850.0, size = play.rnd(4.0, 8.0), color = play.pick(listOf("#ffd05c", "#ff9d4f", "#ff7a2c")),
            vx = play.rnd(-70.0, 70.0), vy = play.rnd(-420.0, -160.0), gravity = 30.0, life = play.rnd(0.7, 1.5),
        )
    }

    private fun log(i: Int) = play.toy("log$i", "Log: drag it into the fire") {
        drag = ToyDrag.FREE
        tap = { feed(this) }
        drop = {
            if (x < 300 && y > 560) {
                feed(this)
            } else {
                play.hop(this, x, 880.0, 0.0, 0.35) {
                    play.thud(600.0)
                    play.homeLater(this, 4.0)
                }
            }
        }
    }

    private fun feed(log: Toy) {
        if (log.locked) return
        log.locked = true
        play.hop(log, 156 + play.rnd(-20.0, 20.0), 866.0, 50.0, 0.4) {
            heat = min(1.35, heat + 0.34)
            sparks(22)
            crackle(8, 0.2)
            play.thud(700.0)
            play.tween(1.2) { u ->
                log.sx = max(0.001, 1 - u)
                log.sy = log.sx
            }
            // A new one comes onto the pile.
            play.after(7.0) {
                log.x = log.home.x
                log.y = 700.0
                log.a = log.home.a
                log.sx = 1.0
                log.sy = 1.0
                log.locked = false
                play.hop(log, log.home.x, log.home.y, 0.0, 0.35) { play.thud(500.0) }
            }
        }
    }

    private fun burn(dt: Double, t: Double) {
        heat = max(0.14, heat - dt * 0.011)
        val h = heat + if (pumped > t) 0.3 else 0.0
        tongues.forEach { it.node.outline(flames(h, it, t)) }
        glow.opacity = (0.28 + 0.6 * min(1.1, h) + sin(t * 8) * 0.03 + sin(t * 13.7) * 0.02).toFloat()
        glow.circle(156.0, 820.0, 430 + 330 * h)
        ember.opacity = (0.6 + 0.4 * sin(t * 2.4)).toFloat()
        if (play.chance(dt * 3 * h)) play.quietly { sparks(1) }
    }

    // Five tongues side by side, the middle one the tallest.
    private fun flames(h: Double, tongue: Tongue, t: Double): String {
        val k = tongue.size
        val half = 76 * k * (0.62 + 0.38 * min(1.0, h))
        val step = 2 * half / 5
        val d = StringBuilder("M${156 - half} 872")
        for (i in 0 until 5) {
            val x0 = 156 - half + step * i
            val x1 = x0 + step
            val arch = 1 - (abs(i - 2) / 2.8).pow(2)
            val y = 868 - 190 * h * k * arch * (0.82 + 0.2 * sin(t * (6 + i * 1.3) + tongue.phase + i * 2) + 0.1 * sin(t * 13 + i))
            val tip = (x0 + x1) / 2 + sin(t * 3.2 + i + tongue.phase) * 7
            val mid = (872 + y) / 2
            d.append("C${x0 - 2} $mid ${tip - 7} ${y + 26} $tip ${y}C${tip + 7} ${y + 26} ${x1 + 2} $mid $x1 872")
        }
        return d.append("Z").toString()
    }

    private fun roast(dt: Double) {
        val h = heat + if (pumped > play.t) 0.3 else 0.0
        val near = (1 - hypot(stick.x - 156, stick.y - (850 - 105 * h)) / 150).coerceIn(0.0, 1.0)
        if (near <= 0.1) return
        toast += dt * near * 0.42 * h
        paint()
        if (play.chance(dt * 8)) {
            play.fly("~", stick.x, stick.y - 16, size = 14.0, color = if (toast > 1.3) "#777777" else "dim", vy = -40.0, life = 0.8)
            sound.noise(0.04, 3000.0, vol = 0.03)
        }
        if (toast > 1.9 && play.chance(dt * 10)) play.fly("●", stick.x, stick.y - 8, size = 12.0, color = "#ff7a2c", vy = -50.0, life = 0.5)
    }

    private fun paint() {
        fun mix(from: List<Int>, to: List<Int>, u: Double) =
            from.indices.joinToString("", "#") { i -> (from[i] + (to[i] - from[i]) * u).roundToInt().toString(16).padStart(2, '0') }
        play.fill(sweet, if (toast < 1) mix(WHITE, GOLD, toast) else mix(GOLD, BURNT, min(1.0, toast - 1)))
    }

    private fun judge() {
        val done = toast in 0.6..1.3
        play.say(if (done) "Golden!" else if (toast < 0.6) "Still pale" else "Burnt!", 170.0, 600.0, size = 30.0, life = 1.8)
        if (done) {
            golden++
            play.score("$golden", if (golden == 1) "perfect marshmallow" else "perfect marshmallows")
            sound.tune(523.0, 659.0, 784.0, gap = 0.09, seconds = 0.25, vol = 0.09)
            if (!dog.walker.away) dog.walker.stay("sit", 3.0)
            dog.love(1)
        } else {
            sound.tone(220.0, 0.3, to = 160.0, wave = PlayWave.TRIANGLE, vol = 0.09)
        }
        play.after(1.2) {
            toast = 0.0
            paint()
            play.wobble(stick, SX to 2.0, SY to 2.0)
        }
    }

    private fun pet(dog: PackAnimal) {
        dog.love(1)
        if (dog.sleeps) {
            sound.tone(130.0, 0.7, to = 90.0, vol = 0.12, attack = 0.2)
            play.wobble(dog.walker.toy, SY to -1.4, k = 120.0, c = 5.0)
        } else {
            sound.tone(240.0, 0.12, to = 140.0, wave = PlayWave.SAW, vol = 0.12, cut = 900.0)
            dog.walker.stay("sit", 3.0)
        }
    }

    // Close by a low fire, a little off a good one, at the other end of the room when it roars.
    private fun settle(dog: PackAnimal): Boolean {
        val place = if (heat > 0.98) 1290.0 else if (heat > 0.6) 350.0 else 270.0
        if (abs(dog.x - place) > 50) {
            dog.walker.go(place, if (heat > 0.98) 130.0 else 44.0) { dog.walker.stay("sleep", 9.0) }
        } else {
            dog.walker.stay(if (play.chance(0.75)) "sleep" else "sit", play.rnd(6.0, 12.0))
        }
        return true
    }

    private fun wipe(at: ToyPoint) {
        val near = frost.filter { hypot(it.x - at.x, it.y - at.y) < 34 && it.thick > 0.1 }
        near.forEach { it.thick = 0.0 }
        near.forEach { it.node.opacity = 0f }
        if (near.isNotEmpty()) sound.noise(0.08, 3000.0, vol = 0.05)
    }

    // The blizzard covers the whole pane, a snowy evening its corners.
    private fun freeze(scene: Int) = frost.forEachIndexed { i, f ->
        val column = i % 12
        val row = i / 12
        val edge = min(column, 11 - column) + min(row, 3 - row) * 1.5
        f.most = when (scene) {
            0 -> if (edge < 3) 0.75 else 0.12
            1 -> 0.75
            2 -> if (edge < 1) 0.25 else 0.0
            else -> 0.0
        }
        f.thick = f.most
        f.node.opacity = f.most.toFloat()
    }

    private fun candle(i: Int) {
        var lit = true
        val candle = play.toy("c$i", "Candle")
        val wick = candle.part("wick")
        wicks += wick to { lit }
        candle.tap = {
            lit = !lit
            wick.opacity = if (lit) 1f else 0f
            sound.noise(0.22, if (lit) 2400.0 else 900.0, vol = 0.09)
            if (!lit) play.fly("~", candle.x, candle.y - 46, size = 20.0, color = "dim", vy = -30.0, life = 1.6, a = 90.0)
        }
    }

    private fun lamp(i: Int) {
        var lit = true
        val lamp = play.toy("lt$i", "Light")
        val bulb = lamp.part("bulb")
        lamp.tap = {
            lit = !lit
            bulb.opacity = if (lit) 1f else 0.25f
            sound.tone(700.0 + i * 60, 0.15, wave = PlayWave.TRIANGLE, vol = 0.06)
        }
    }

    private fun stopRecord(disc: PlayNode) {
        record = 0
        disc.shiftTo(0.0, 0.0)
        play.stroke(disc, "none")
        sound.noise(0.2, 1500.0, vol = 0.08)
    }

    private fun startRecord(disc: PlayNode) {
        val mine = ++records
        record = mine
        play.stroke(disc, "#e0a83c")
        sound.noise(0.6, 3800.0, vol = 0.05)
        var at = 0.3
        for ((key, beats) in RECORDS[max(0, play.scene - 1)]) {
            play.after(at) {
                if (record != mine) return@after
                sound.tone(note(key), beats * 0.62, wave = PlayWave.TRIANGLE, vol = 0.09, vibrato = 3.0, attack = 0.02)
                sound.tone(note(key - 12), beats * 0.6, vol = 0.05)
                play.fly("♪", 1496.0, 800.0, size = 18.0, vx = -30.0, vy = -50.0, life = 1.6)
            }
            at += beats * 0.46
        }
        play.after(at + 0.4) { if (record == mine) stopRecord(disc) }
    }

    private companion object {
        val WHITE = listOf(255, 250, 240)
        val GOLD = listOf(226, 158, 74)
        val BURNT = listOf(52, 34, 28)

        /** The gramophone's tunes, one for the snowy scenes, one for the rain, one for the morning: keys and beats. */
        val RECORDS = listOf(
            listOf(
                67 to 1.0, 69 to 0.5, 67 to 0.5, 64 to 2.0, 67 to 1.0, 69 to 0.5, 67 to 0.5, 64 to 2.0, 74 to 1.5, 74 to 0.5, 71 to 2.0,
                72 to 1.5, 72 to 0.5, 67 to 2.0,
            ),
            listOf(57 to 1.0, 60 to 1.0, 64 to 1.0, 69 to 2.0, 67 to 0.5, 64 to 0.5, 65 to 2.0, 62 to 1.0, 65 to 1.0, 64 to 1.0, 60 to 2.0, 57 to 3.0),
            listOf(72 to 0.5, 74 to 0.5, 76 to 1.0, 79 to 1.0, 76 to 1.0, 74 to 0.5, 72 to 0.5, 74 to 2.0, 71 to 1.0, 74 to 1.0, 72 to 3.0),
        )
    }
}
