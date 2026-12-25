// The lane's coordinates are the art's; speeds and chances were tuned by playing and by simulated matches.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Ten frames of bowling. The pins fall best for a level throw at a good pace: too slow and it dies among them, too wild and it splits them. */
internal class BowlingGame(play: PlayEngine) : SportGame(play, listOf(PlayHint("Roll me level, not too hard", 190.0, 812.0))) {
    private class Pin(val toy: Toy) {
        var down = false

        /** This roll has already gone past it. */
        var passed = false
    }

    private val sign = play.part("sign")
    private val pins = List(PINS) { i ->
        Pin(play.toy("pin$i", "Bowling pin"))
    }
    private val sweeper = play.toy("sweep")
    private var rolls = 0
    private var busy = false
    private var rolling = false

    /** How well the ball was rolled, 0..1. */
    private var quality = 0.0
    private var party = 0.0
    private val ball: Toy = play.toy("ball", "Bowling ball: roll it at the pins") {
        phys = true
        drag = ToyDrag.FREE
        r = 24.0
        bounce = 0.2
        fric = 0.12
        air = 0.02
        noLedge = true
        cap = 2400.0
        tap = {
            if (!hopping && !rolling && !busy) {
                play.launch(this, play.rnd(820.0, 1500.0), 0.0, 0.0)
                roll(play.rnd(-260.0, 260.0))
            }
        }
        drop = { thrown ->
            if (thrown.vx > 250 && !rolling && !busy) roll(thrown.vy) else if (!rolling) play.after(0.7) { if (!held && !rolling) play.home(this) }
        }
        bump = { what, v -> if (v > 100 && what != ToyBump.TOP) play.thud(1000.0) }
        step = { knockPins() }
    }

    init {
        pins.forEach { pin ->
            pin.toy.tap = {
                if (!pin.down && !busy) {
                    play.wobble(pin.toy, ToyValue.A to play.rnd(-160.0, 160.0), k = 110.0, c = 4.0)
                    play.sound.tone(1500.0, 0.05, wave = PlayWave.TRIANGLE, vol = 0.09)
                    play.fly("!", pin.toy.x, pin.toy.y - 90, size = 18.0, bold = true)
                }
            }
        }
        play.tick { _, t -> tremble(t) }
        rack()
        props()
    }

    override fun ready() = true

    override fun takePlaces() {
        if (rolls == 0 && !rolling || busy) return
        rolling = false
        returnBall()
        busy = true
        play.after(0.4, ::setUp)
    }

    private fun roll(sideways: Double) {
        board.understood()
        rolling = true
        ball.restId++
        ball.locked = true
        pins.forEach { it.passed = false }
        // Too slow is worse than too fast.
        val pace = 1 - abs(ball.vx - BEST_PACE) / (if (ball.vx < BEST_PACE) 1150 else 3800)
        quality = (pace - abs(sideways) / ball.vx.coerceAtLeast(300.0) * 0.8).coerceIn(0.05, 1.0)
        for (i in 0 until 6) play.sound.noise(0.3, 160.0, vol = 0.16, delay = i * 0.14)
        later(5.0) { if (rolling) endRoll() }
    }

    private fun knockPins() {
        if (!rolling) return
        for (pin in pins) {
            if (pin.down || pin.passed || ball.x + 18 <= pin.toy.x) continue
            pin.passed = true
            // The head pin is always hit; the others fall the better the ball came, and a second roll finds the last ones more easily.
            val falls = pin === pins.first() || play.rnd(0.0, 1.0) < min(0.98, 0.42 + 0.5 * quality + (if (rolls > 0) 0.08 else 0.0))
            if (falls) knock(pin.toy.also { pin.down = true })
            ball.vx *= 0.975
        }
        if (ball.x > 1540 || abs(ball.vx) < 20 && ball.x > 1200) endRoll()
    }

    private fun knock(pin: Toy) {
        play.sound.tone(play.rnd(900.0, 1500.0), 0.06, wave = PlayWave.TRIANGLE, vol = 0.12)
        play.sound.noise(0.05, 2600.0, vol = 0.12)
        val force = ball.vx / 900
        val far = play.rnd(10.0, 90.0) * force.coerceIn(0.4, 1.5)
        val high = play.rnd(10.0, 70.0) * force.coerceIn(0.3, 1.6)
        val way = if (play.rnd(0.0, 1.0) < 0.8) 1 else -1
        val turn = way * (play.rnd(82.0, 98.0) + if (force > 1 && play.rnd(0.0, 1.0) < 0.5) 360 else 0)
        val x = pin.x
        val y = pin.y
        play.tween(play.rnd(0.45, 0.75), { play.thud(160.0) }) { u ->
            pin.x = min(1578.0, x + far * u)
            pin.y = y - high * 4 * u * (1 - u) - 9 * u
            pin.a = turn * u
        }
    }

    private fun endRoll() {
        if (!rolling) return
        rolling = false
        play.tween(0.35, ::returnBall) { u ->
            ball.sx = 1 - u
            ball.sy = 1 - u
        }
        later(0.55, ::countPins)
    }

    /** The ball comes back from the left, as from under the floor. */
    private fun returnBall() {
        play.launch(ball, 0.0, 0.0, 0.0)
        ball.asleep = true
        ball.sx = 1.0
        ball.sy = 1.0
        ball.x = -30.0
        ball.y = ball.home.y
        play.after(0.5) {
            play.hop(ball, ball.home.x, ball.home.y, 0.0, 0.5) { ball.locked = false }
        }
    }

    private fun countPins() {
        rolls++
        val down = pins.count { it.down }
        val clean = down == PINS
        val word = when {
            clean && rolls == 1 -> "STRIKE!"
            clean -> "SPARE!"
            else -> "$down down"
        }
        sign.write(word)
        play.say(word, 1440.0, 760.0, size = if (clean) 42.0 else 26.0)
        if (clean) {
            play.burst(1440.0, 760.0, n = 30)
            listOf(523.0, 659.0, 784.0, 1047.0).forEachIndexed { i, f -> play.sound.tone(f, 0.25, wave = PlayWave.TRIANGLE, vol = 0.1, delay = i * 0.09) }
        }
        if (!clean && rolls < 2) return
        board.count(if (!clean) PlayRound.LOST else if (rolls == 1) PlayRound.SCORED else PlayRound.SAVED)
        busy = true
        play.after(1.2, ::setUp)
    }

    /** The bar sweeps the pins away and new ones come down. */
    private fun setUp() {
        play.tween(0.4, {
            pins.forEach { if (it.down) it.toy.node.opacity = 0f }
            play.tween(0.4, ::lowerPins) { u ->
                sweeper.y = 810 - 210 * u
                sweeper.node.opacity = (1 - u).toFloat()
            }
        }) { u ->
            sweeper.y = 600 + 210 * u
            sweeper.node.opacity = min(1.0, u * 3).toFloat()
        }
    }

    private fun lowerPins() {
        pins.forEachIndexed { i, pin ->
            val toy = pin.toy
            toy.springs.fill(null)
            toy.a = 0.0
            toy.x = toy.home.x
            toy.y = toy.home.y - DROP
            pin.down = false
            toy.node.opacity = 1f
            play.after(i * 0.04) {
                play.tween(0.3, { play.sound.tone(1200.0 + i * 60, 0.04, wave = PlayWave.TRIANGLE, vol = 0.06) }) { u ->
                    toy.y = toy.home.y - DROP * (1 - u * u)
                }
            }
        }
        rolls = 0
        sign.write("ROLL!")
        play.after(0.8) { busy = false }
    }

    private fun tremble(t: Double) {
        if (busy) return
        val near = if (rolling && ball.vx > 100) ((ball.x - 700) / 600).coerceIn(0.0, 1.0) else 0.0
        pins.forEachIndexed { i, pin ->
            if (pin.down || pin.toy.sprung) return@forEachIndexed
            pin.toy.a = near * 6 + sin(t * (if (near > 0) 40 else 2) + i) * (if (near > 0) 2.4 else 0.5)
        }
        if (t < party && play.rnd(0.0, 1.0) < 0.4) {
            val color = play.pick(listOf("#ff7ac8", "#5ce1e6", "#ffd23f"))
            play.fly("●", play.rnd(20.0, 1580.0), play.rnd(80.0, 880.0), size = play.rnd(14.0, 40.0), color = color, vx = 60.0, vy = 0.0, life = 0.7)
        }
    }

    /** The balls on the rack: pressing one swaps its colour with the ball's. */
    private fun rack() {
        val skin = play.part("skin")
        for (i in 0 until 3) play.toy("rack$i", "Ball on the rack: press to play with it") {
            val own = play.part("rackSkin$i")
            tap = {
                own.swapInk(skin)
                play.wobble(this, ToyValue.SY to -3.0)
                play.wobble(ball, ToyValue.SY to -3.0)
                play.sound.tone(500.0 + i * 120, 0.1, vol = 0.08)
            }
        }
    }

    private fun props() {
        play.toy("shoes", "Bowling shoes") {
            tap = {
                play.wobble(this, ToyValue.A to 180.0, k = 120.0, c = 4.0)
                play.sound.tone(1700.0, 0.08, to = 2400.0, wave = PlayWave.TRIANGLE, vol = 0.05)
            }
        }
        play.toy("disco", "Disco ball") {
            tap = {
                party = max(party, play.t) + 4
                listOf(262.0, 330.0, 392.0, 523.0, 392.0, 330.0).forEachIndexed { i, f ->
                    play.sound.tone(f, 0.16, wave = PlayWave.SQUARE, vol = 0.03, delay = i * 0.14)
                }
            }
        }
    }

    private companion object {
        const val PINS = 10
        const val DROP = 220.0

        /** The pace a strike is made with, stage units a second. */
        const val BEST_PACE = 1450.0
    }
}
