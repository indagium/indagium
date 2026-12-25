// The toys' places, the tunes and the odds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

/** A shelf of toys that only move while nobody is near: a bear, a duck on wheels, nesting dolls, a box with a handle, blocks and a wind-up mouse. */
internal class ToyShelfPlay(private val play: PlayEngine) {
    private val sound = play.sound
    private var alone = 0.0
    private var awake = false
    private var caught = 0
    private val bear = play.toy("bear", "Teddy bear") {
        drag = ToyDrag.FREE
        springy = true
        tap = {
            sound.tone(196.0, 0.3, to = 262.0, wave = PlayWave.TRIANGLE, vol = 0.1)
            play.wobble(this, SY to -3.0, SX to 3.0)
            play.say("...squeak", 90.0, 520.0, size = 16.0)
        }
    }
    private val duck = play.toy("duck", "Duck on wheels") {
        drag = ToyDrag.ACROSS
        dragX = 60.0..260.0
        tap = {
            listOf(520.0, 440.0).forEachIndexed { i, f -> sound.tone(f, 0.12, wave = PlayWave.SAW, vol = 0.08, cut = 1500.0, delay = i * 0.13) }
            play.wobble(this, A to 60.0)
        }
        move = { if (play.chance(0.2)) sound.tone(play.rnd(300.0, 420.0), 0.05, wave = PlayWave.SQUARE, vol = 0.03) }
    }
    private var winds = 0
    private var release: () -> Unit = {}
    private val key = play.part("key")
    private var lit = false
    private val panes = play.art.parts("hw")

    /** From the smallest to the largest is from last to first; [out] of them stand beside the first. */
    private var out = 0
    private val dolls = List(4) { i -> play.toy("d$i", "Nesting doll") { tap = { open(i) } } }
    private val train = play.toy("train", "Wooden train") {
        drag = ToyDrag.ACROSS
        wanders = true
        tap = {
            sound.tone(700.0, 0.35, wave = PlayWave.TRIANGLE, vol = 0.1)
            sound.tone(880.0, 0.35, wave = PlayWave.TRIANGLE, vol = 0.08)
            play.say("Choo-choo", x.coerceIn(160.0, 1400.0), 56.0, size = 16.0)
        }
    }
    private val arms = listOf(play.part("armL"), play.part("armR"))
    private val head = play.part("bearh")

    init {
        play.boards += listOf(PlayLedge(16.0, 298.0, 758.0), PlayLedge(16.0, 298.0, 628.0))
        play.score("Shh", "they move when you look away")
        play.toy("tin", "Tin mouse: click to wind it up") {
            drag = ToyDrag.ACROSS
            dragX = 1300.0..1420.0
            tap = { wind(this) }
        }
        play.toy("house", "Doll house") {
            tap = {
                light(!lit)
                sound.tone(if (lit) 700.0 else 480.0, 0.1, wave = PlayWave.TRIANGLE, vol = 0.08)
                if (lit) sound.tune(784.0, 988.0, 1175.0, gap = 0.12, seconds = 0.5, wave = PlayWave.SINE, vol = 0.05, delay = 0.1)
            }
        }
        jack()
        listOf("bA", "bB", "bC").forEach(::block)
        play.tick { dt, t ->
            watch(dt)
            if (awake) live(dt, t)
        }
        storm()
    }

    private fun block(name: String) = play.toy(name, "Letter block") {
        drag = ToyDrag.FREE
        phys = true
        r = 22.0
        bounce = 0.3
        fric = 5.0
        rolls = false
        group = "blocks"
        comeback = 9.0
        tap = { play.hop(this, x, y, 30.0, 0.3) { play.thud(500.0) } }
        bump = { on, v ->
            if (on == ToyBump.FLOOR && v > 140) sound.tone(play.rnd(320.0, 420.0), 0.05, wave = PlayWave.SQUARE, vol = 0.09, cut = 1400.0)
        }
        step = { a += (round(a / 90) * 90 - a) * 0.2 }
    }

    private fun light(on: Boolean) {
        lit = on
        panes.forEach { play.fill(it, if (on) "#ffe08a" else "#4a5a84") }
    }

    // ---- The mouse: every click is a turn of the key, and a moment after the last it runs ----------------------------------------------------

    private fun wind(mouse: Toy) {
        winds = min(5, winds + 1)
        play.tween(0.3) { u -> key.scaleTo(cos(u * 2 * PI), 1.0, -10.0, 0.0) }
        repeat(4) { sound.tone(1700.0 + winds * 120, 0.02, wave = PlayWave.SQUARE, vol = 0.06, delay = it * 0.06) }
        play.say("x$winds", mouse.x, 830.0, size = 17.0)
        release()
        release = play.after(0.9) { run(mouse) }
    }

    private fun run(mouse: Toy) {
        val turns = winds
        winds = 0
        val from = mouse.x
        val far = 220.0 * turns
        mouse.locked = true
        mouse.flies = true
        var clack = 0
        play.tween(0.6 + turns * 0.9, {
            mouse.locked = false
            mouse.flies = false
            mouse.sx = 1.0
            mouse.x = from
            mouse.y = mouse.home.y
        }) { u ->
            val way = play.ease(u) * far * 2
            mouse.x = from - if (way < far) way else 2 * far - way
            mouse.sx = if (way < far) -1.0 else 1.0
            mouse.y = mouse.home.y - abs(sin(u * turns * 40)) * 2
            val k = (u * turns * 26).toInt()
            if (k != clack) sound.tone(if (k % 2 == 0) 1300.0 else 1500.0, 0.015, wave = PlayWave.SQUARE, vol = 0.035)
            clack = k
        }
    }

    // ---- The dolls ---------------------------------------------------------------------------------------------------------------------------

    private fun open(i: Int) {
        if (i == 3 || out > i) {
            if (out > 0) close()
            return
        }
        out = i + 1
        sound.tone(520.0 + i * 160, 0.14, wave = PlayWave.TRIANGLE, vol = 0.12)
        sound.noise(0.05, 1200.0, vol = 0.12)
        play.wobble(dolls[i], SY to 3.0)
        val next = dolls[i + 1]
        play.hop(next, SPOTS[i + 1], 628.0, 80.0, 0.45) {
            sound.tone(880.0 + i * 200, 0.1, vol = 0.08)
            play.wobble(next, SY to -3.0)
            if (i == 2) {
                play.say("And that is all of us!", 200.0, 500.0, size = 17.0)
                play.burst(SPOTS[3], 600.0, n = 10, signs = listOf("✦"), speed = 130.0)
            }
        }
    }

    private fun close() {
        out = 0
        dolls.forEachIndexed { k, doll -> play.hop(doll, SPOTS[0], 628.0, 30.0, 0.35 + k * 0.05) { if (k == 3) play.thud(500.0) } }
        play.say("All back in", SPOTS[0], 510.0, size = 16.0)
    }

    // ---- The box with a handle ---------------------------------------------------------------------------------------------------------------

    private fun jack() {
        val clown = play.part("jk")
        val crank = play.part("crank")
        val lid = play.part("lid")
        var turns = 0
        var up = false
        play.toy("jack", "Box with a handle") {
            tap = {
                if (up) {
                    up = false
                    play.tween(0.3, {
                        clown.visible = false
                        lid.turnTo(0.0)
                        play.thud(900.0)
                    }) { u -> clown.shiftTo(0.0, 40 * u) }
                } else {
                    val f = TUNE[turns++ % TUNE.size]
                    sound.tone(f, 0.22, wave = PlayWave.TRIANGLE, vol = 0.12)
                    sound.tone(f * 2, 0.18, vol = 0.05)
                    play.tween(0.25) { u -> crank.turnTo(360 * u, 38.0, -26.0) }
                    if (turns % 8 == 0 || (turns > 3 && play.chance(0.22))) {
                        turns = 0
                        up = true
                        play.after(0.3) { pop(clown, lid) }
                    }
                }
            }
        }
    }

    private fun pop(clown: PlayNode, lid: PlayNode) {
        clown.visible = true
        lid.turnTo(-110.0, -35.0, -50.0)
        play.tween(0.9) { u -> clown.shiftTo(0.0, 40 * cos(u * 14) * exp(-u * 4)) }
        sound.tone(300.0, 0.5, to = 900.0, wave = PlayWave.SQUARE, vol = 0.09, cut = 1800.0)
        play.say("BOING!", 130.0, 640.0, size = 30.0)
        play.burst(80.0, 640.0, n = 18)
    }

    // ---- They only move while you are not near -----------------------------------------------------------------------------------------------

    private fun watch(dt: Double) {
        val near = play.pointer?.let { (it.x < 420 && it.y > 440) || (it.x > 1180 && it.y > 560) } == true
        alone = if (near) 0.0 else alone + dt
        val before = awake
        awake = alone > 1.6
        if (before && !awake) {
            caught++
            play.score("Hm?", if (caught < 3) "nothing moved. Really" else "caught them $caught times")
        }
        if (!before && awake) play.score("Shh", "they think you left")
    }

    private fun live(dt: Double, t: Double) {
        val s = t * 5
        arms[0].turnTo(40 + sin(s) * 34, -20.0, -46.0)
        arms[1].turnTo(-40 - sin(s + 1) * 34, 20.0, -46.0)
        head.turnTo(sin(s / 2) * 9, 0.0, -50.0)
        val k = min(1.0, dt * 4)
        if (!bear.moving) {
            bear.x += (76 + sin(t * 0.8) * 26 - bear.x) * k
            bear.y = bear.home.y - abs(sin(s)) * 5
            bear.a = sin(s) * 4
        }
        if (!duck.moving) {
            duck.x += (200 + sin(t * 0.6) * 52 - duck.x) * k
            duck.sx = if (cos(t * 0.6) > 0) 1.0 else -1.0
        }
        dolls.forEachIndexed { i, doll -> if (!doll.moving) doll.a = sin(s + i) * 5 }
        if (!train.held) {
            train.x = if (train.x > 1660) -80.0 else train.x + 60 * dt
            train.locked = train.x !in 0.0..STAGE_WIDTH
        }
        if (play.chance(dt * 0.3)) light(!lit)
    }

    private fun storm() {
        val flash = play.part("flash")
        var next = 4.0
        play.tick { dt, _ ->
            if (play.scene != 1) return@tick
            next -= dt
            if (next > 0) return@tick
            next = play.rnd(6.0, 11.0)
            play.tween(0.5) { u -> flash.opacity = if (u < 0.12 || u in 0.28..0.4) 0.4f else 0f }
        }
    }

    private companion object {
        /** Where the dolls stand once they are out, the largest first. */
        val SPOTS = listOf(214.0, 268.0, 172.0, 146.0)
        val TUNE = listOf(392.0, 392.0, 440.0, 440.0, 494.0, 587.0, 494.0, 392.0)
    }
}
