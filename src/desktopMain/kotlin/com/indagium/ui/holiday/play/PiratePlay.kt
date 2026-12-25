// The cannon's strength, the sea and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import com.indagium.ui.holiday.play.ToyValue.X
import org.jetbrains.skia.ColorFilter
import org.jetbrains.skia.ColorMatrix
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** A bay with a cannon and a galleon to sink, a wheel that tilts the sea, a parrot that repeats errors, and something with tentacles. */
@Suppress("TooManyFunctions")
internal class PiratePlay(private val play: PlayEngine) {
    private class Ball(val toy: Toy) {
        var flying = false
    }

    private val sound = play.sound
    private var sunk = 0
    private var afloat = 3
    private var sinking = false

    /** How far the galleon is off its place: sinking, or sailing in. */
    private var foeX = 0.0
    private var foeY = 0.0
    private var tilt = 0.0
    private val dots = play.art.parts("dot")
    private val balls = List(3) { i -> Ball(play.toy("cb$i") { flies = true }) }
    private var next = 0
    private val barrel = play.toy("barrel")
    private var aimed: ToyPoint? = null
    private val cannon = play.toy("cannon", "Cannon: drag back to aim, let go to fire") {
        drag = ToyDrag.OWN
        tap = { fire(-32.0, 1290.0) }
        move = ::aim
        drop = {
            dots.forEach { it.opacity = 0f }
            aimed?.let { fire(it.x, it.y) }
            aimed = null
        }
    }
    private val foe = play.toy("foe", "Galleon: click to get shot at") {
        wanders = true
        tap = { if (!sinking) shootBack(this) }
    }
    private val dial = PlayDial()
    private val wheel = play.toy("wheel", "Ship's wheel: turn it") {
        drag = ToyDrag.OWN
        tap = {
            play.wobble(this, A to 260.0, k = 14.0, c = 2.4)
            sound.noise(0.3, 500.0, vol = 0.08)
        }
        move = { p -> steer(this, p) }
        drop = {
            dial.release()
            play.spring(this, A to 0.0, k = 12.0, c = 2.6)
        }
    }
    private val bottle = play.toy("bottle", "Message in a bottle") {
        drag = ToyDrag.ACROSS
        wanders = true
        tap = {
            sound.tone(500.0, 0.08, to = 900.0, vol = 0.12)
            play.fly(play.pick(LETTERS), x, 810.0, size = 18.0, bold = true, vy = -14.0, life = 2.8)
        }
    }
    private var hurry = 0.0
    private var way = 1.0
    private val crab = play.toy("crab", "Crab") {
        wanders = true
        tap = {
            hurry = play.t + 1.2
            way = -way
            repeat(3) { sound.noise(0.03, 2600.0, vol = 0.12, delay = it * 0.07) }
            play.say("Snip!", x, 846.0, size = 17.0)
        }
    }
    private var up = false
    private var turn = 9.0
    private val kraken = play.toy("kraken", "Tentacles") {
        wanders = true
        locked = true
        tap = {
            sound.tone(110.0, 0.8, to = 70.0, vol = 0.2, vibrato = 8.0)
            play.wobble(this, SY to -3.0, k = 160.0, c = 6.0)
            splash(x, 880.0, 16)
            play.after(0.5) { up = false }
        }
    }
    private val gull = play.toy("gull", "Gull") {
        tap = { repeat(3) { sound.tone(1300.0, 0.16, to = 900.0, wave = PlayWave.SAW, vol = 0.05, cut = 2400.0, delay = it * 0.2) } }
    }
    private var line = 0

    init {
        play.score("0", "ships sunk")
        play.toy("lantern", "Lantern") {
            tap = {
                play.wobble(this, A to 170.0, k = 60.0, c = 2.4)
                sound.noise(0.1, 1500.0, vol = 0.07)
            }
        }
        val head = play.part("phead")
        play.toy("parrot", "Parrot") {
            tap = {
                play.fly(ERRORS[line++ % ERRORS.size], 1390.0, 662.0, size = 17.0, bold = true, vy = -10.0, life = 2.6)
                repeat(6) { sound.tone(play.rnd(700.0, 1500.0), 0.07, wave = PlayWave.SAW, vol = 0.05, cut = 2600.0, delay = it * 0.09) }
                play.tween(0.8, { head.turnTo(0.0) }) { u -> head.turnTo(sin(u * 28) * 11, 0.0, -14.0) }
                play.wobble(this, SY to -2.0)
            }
        }
        chest()
        live()
        play.onScene { scene -> foe.node.tint = if (scene == 3) GHOST else null }
    }

    private fun live() {
        val near = play.part("w1")
        val far = play.part("w2")
        val wing = play.part("gw")
        val sails = play.part("sails")
        val arms = listOf(-62.0, -22.0, 24.0, 64.0).mapIndexed { i, x -> play.part("tent$i") to x }

        fun roll(t: Double) {
            near.outline(wave(868.0, 5.0, 70.0, t * 1.5))
            far.outline(wave(852.0, 6.0, 95.0, 2 + t * 1.1))
        }
        roll(0.0)
        play.tick { dt, t ->
            tilt += (wheel.a.coerceIn(-200.0, 200.0) - tilt) * min(1.0, dt * 3)
            roll(t)
            ride(dt, t)
            balls.filter { it.flying }.forEach { fly(it, dt) }
            rise(dt, t)
            arms.forEachIndexed { i, (arm, x) -> arm.turnTo(sin(t * 1.7 + i * 1.4) * 9, x, 10.0) }
            scuttle(dt, t)
            gull.x = 420 + cos(t * 0.2) * 290
            gull.sx = if (sin(t * 0.2) > 0) -1.0 else 1.0
            wing.scaleTo(1.0, 0.6 + 0.6 * sin(t * 6))
            sails.scaleTo(1 + sin(t * 1.4) * 0.02, 1.0)
        }
        val bolt = play.part("bolt")
        var strike = 4.0
        play.tick { dt, _ ->
            if (play.scene != 1) return@tick
            strike -= dt
            if (strike > 0) return@tick
            strike = play.rnd(5.0, 9.0)
            play.tween(0.5) { u -> bolt.opacity = if (u < 0.15 || u in 0.3..0.45) 0.95f else 0f }
        }
    }

    /** How much higher (or lower) the sea stands at [x] with the wheel turned. */
    private fun slope(x: Double) = (x - 800) * tilt.coerceIn(-30.0, 30.0) * 0.0011

    private fun wave(y: Double, height: Double, length: Double, phase: Double): String {
        val d = StringBuilder("M0 900V${y + sin(phase) * height}")
        for (x in 0..1600 step 80) d.append("L$x ${y + sin(x / length + phase) * height + slope(x.toDouble())}")
        return d.append("V900Z").toString()
    }

    private fun ride(dt: Double, t: Double) {
        foe.x = foe.home.x + foeX
        foe.y = foe.home.y + sin(t * 1.2) * 4 + foeY + slope(foe.home.x)
        if (!foe.sprung && !sinking) foe.a = sin(t * 0.9) * 2 + tilt * 0.06
        if (bottle.held) return
        bottle.x = (bottle.x + tilt * dt * 0.5).coerceIn(330.0, 1560.0)
        bottle.y = 872 + sin(t * 1.5 + bottle.x / 70) * 5 + slope(bottle.x)
        bottle.a = -24 + sin(t * 1.5) * 9
    }

    private fun boom() {
        sound.noise(0.5, 180.0, vol = 0.35)
        sound.tone(90.0, 0.4, to = 36.0, vol = 0.25)
    }

    // A shot is its angle and its speed: the further back the drag, the harder.
    private fun aim(at: ToyPoint) {
        val dx = 236 - at.x
        val dy = 838 - at.y
        val d = hypot(dx, dy)
        if (d < 14) return
        val angle = Math.toDegrees(atan2(dy, dx)).coerceIn(-82.0, 12.0)
        val v = (d * 9).coerceIn(500.0, 1750.0)
        aimed = ToyPoint(angle, v)
        barrel.a = angle
        val r = Math.toRadians(angle)
        dots.forEachIndexed { i, dot ->
            val t = 0.05 + (i + 1) * 0.08
            dot.circle(236 + cos(r) * (62 + v * t), 838 + sin(r) * (62 + v * t) + 550 * t * t, 4.5 - i * 0.3)
            dot.opacity = 0.85f
        }
    }

    private fun fire(angle: Double, v: Double) {
        val r = Math.toRadians(angle)
        barrel.a = angle
        val ball = balls[next++ % balls.size]
        ball.flying = true
        ball.toy.run {
            x = 236 + cos(r) * 62
            y = 838 + sin(r) * 62
            vx = cos(r) * v
            vy = sin(r) * v
        }
        boom()
        repeat(9) {
            play.fly(
                "●", ball.toy.x, ball.toy.y, size = play.rnd(14.0, 28.0), color = play.pick(listOf("#c8ccd4", "#8d94a0", "#ffb35c")),
                vx = cos(r) * play.rnd(60.0, 260.0), vy = sin(r) * play.rnd(60.0, 260.0) - 20, life = 0.8, grow = 1.0,
            )
        }
        play.wobble(cannon, X to -190.0, k = 200.0, c = 13.0)
        play.after(0.6) { if (!cannon.held) play.spring(barrel, A to -24.0, k = 40.0, c = 9.0) }
    }

    private fun fly(ball: Ball, dt: Double) {
        val toy = ball.toy
        repeat(4) {
            if (!ball.flying) return@repeat
            val h = dt / 4
            toy.vy += BALL_FALL * h
            toy.x += toy.vx * h
            toy.y += toy.vy * h
            when {
                !sinking && hits(toy) -> {
                    ball.flying = false
                    strike(toy)
                }
                toy.y > 866 -> {
                    ball.flying = false
                    splash(toy.x, 866.0, 16)
                    if (up && abs(toy.x - kraken.x) < 170) {
                        up = false
                        play.say("Ouch!", kraken.x, 780.0, size = 24.0)
                    }
                }
                toy.x > 1680 || toy.x < -40 -> ball.flying = false
            }
        }
        if (ball.flying) return
        toy.x = toy.home.x
        toy.y = toy.home.y
    }

    // The hull over its whole length, the masts in the middle.
    private fun hits(ball: Toy) =
        ball.x in 1330.0..1540.0 && ball.y > foe.y - 160 && ball.y < foe.y + 10 && (abs(ball.x - foe.x) < 78 || ball.y > foe.y - 50)

    private fun splash(x: Double, y: Double, drops: Int) {
        sound.noise(0.4, 1100.0, vol = 0.16)
        repeat(drops) {
            play.fly(
                "●", x + play.rnd(-10.0, 10.0), y, size = play.rnd(6.0, 14.0), color = play.pick(listOf("#c8f0f8", "#58c4d8", "#ffffff")),
                vx = play.rnd(-90.0, 90.0), vy = play.rnd(-330.0, -120.0), gravity = 760.0, life = 0.9,
            )
        }
    }

    private fun strike(ball: Toy) {
        afloat--
        play.burst(ball.x, ball.y, n = 18, signs = listOf("■", "▲"), colors = listOf("#8a5a38", "#7a4a2c", "#ffb35c"))
        sound.noise(0.35, 320.0, vol = 0.3)
        play.wobble(foe, A to 60.0, k = 60.0, c = 3.0)
        if (afloat > 0) {
            play.say(if (afloat == 2) "Hit!" else "One more!", 1420.0, 660.0, size = 28.0)
            return
        }
        sinking = true
        sunk++
        play.score("$sunk", if (sunk == 1) "ship sunk" else "ships sunk")
        play.say("Down she goes!", 1400.0, 650.0, size = 32.0, life = 2.2)
        sound.tune(523.0, 494.0, 440.0, 392.0, gap = 0.16, seconds = 0.24, vol = 0.1)
        play.tween(2.4, { play.after(1.6, ::sailIn) }) { u ->
            foe.springs.fill(null)
            foe.a = 22 * play.ease(u)
            foeY = 230 * u * u
            if (play.chance(0.3)) play.fly("●", 1430 + play.rnd(-70.0, 70.0), 850.0, size = 12.0, color = "#c8f0f8", vy = -60.0, life = 0.8)
        }
    }

    private fun sailIn() {
        afloat = 3
        foe.a = 0.0
        foeY = 0.0
        play.tween(2.6, {
            sinking = false
            play.say("Another one!", 1400.0, 650.0, size = 20.0)
        }) { u -> foeX = 320 * (1 - play.ease(u)) }
    }

    private fun shootBack(foe: Toy) {
        boom()
        play.wobble(foe, A to 34.0, k = 60.0, c = 3.0)
        play.say("Yarr!", 1380.0, 650.0)
        repeat(8) {
            play.fly(
                "●", 1330.0, 836.0, size = play.rnd(12.0, 24.0), color = "#c8ccd4", vx = play.rnd(-160.0, -40.0), vy = play.rnd(-60.0, 10.0), life = 0.8,
                grow = 1.0,
            )
        }
        val x = play.rnd(420.0, 1100.0)
        val y = play.rnd(140.0, 780.0)
        val time = 0.9
        val g = 1040 / (time * time)
        play.fly("●", 1330.0, 836.0, size = 30.0, color = "#59626e", vx = (x - 1330) / time, vy = (y - 836) / time - g * time / 2, gravity = g, life = time)
        play.after(time) {
            play.thud(900.0)
            play.burst(x, y, n = 14, colors = listOf("#8a5a38", "#c8ccd4"))
            play.say("Missed the bug!", x, y - 30, size = 20.0)
        }
    }

    private fun steer(wheel: Toy, at: ToyPoint) {
        val to = dial.turn(wheel, at)
        if (floor(to / 45) != floor(wheel.a / 45)) sound.noise(0.04, 1200.0, vol = 0.1)
        wheel.a = to.coerceIn(-200.0, 200.0)
    }

    private fun chest() {
        val lid = play.part("clid")
        val loot = play.part("loot")
        var open = false
        play.toy("chest", "Treasure chest") {
            tap = {
                open = !open
                val opens = open
                play.tween(0.25) { u ->
                    lid.turnTo(-58 * (if (opens) u else 1 - u), -34.0, -28.0)
                    loot.opacity = if (opens) 1f else (1 - u).toFloat()
                }
                sound.tone(if (opens) 300.0 else 200.0, 0.25, to = if (opens) 420.0 else 150.0, wave = PlayWave.SAW, vol = 0.07, cut = 700.0)
                if (opens) play.series(16, 0.04) { coin() }
            }
        }
    }

    private fun coin() {
        play.fly(
            "●", 52.0, 820.0, size = play.rnd(9.0, 15.0), color = play.pick(listOf("#f0bd4c", "#ffe08a")), vx = play.rnd(-60.0, 200.0),
            vy = play.rnd(-420.0, -200.0), gravity = 800.0, life = 1.1,
        )
        sound.tone(play.rnd(1800.0, 2600.0), 0.12, wave = PlayWave.TRIANGLE, vol = 0.04)
    }

    private fun rise(dt: Double, t: Double) {
        if (t > turn) {
            up = !up
            turn = t + if (up) 5.0 else play.rnd(22.0, 38.0)
            if (up) play.quietly { splash(kraken.x, 880.0, 10) }
        }
        kraken.locked = !up
        kraken.y += ((if (up) 896 else 1040) - kraken.y) * min(1.0, dt * 2.4)
    }

    private fun scuttle(dt: Double, t: Double) {
        val v = if (hurry > t) 120 else 10
        crab.x += way * v * dt
        if (crab.x > 196) way = -1.0
        if (crab.x < 96) way = 1.0
        crab.y = 886 + sin(t * (if (v > 50) 30 else 6)) * 1.5
    }

    private companion object {
        const val BALL_FALL = 1100.0

        /** Pale, green and half there. */
        val GHOST: ColorFilter = ColorFilter.makeMatrix(
            ColorMatrix(
                0.18f, 0.36f, 0.08f, 0f, 0.16f,
                0.30f, 0.60f, 0.14f, 0f, 0.26f,
                0.26f, 0.52f, 0.12f, 0f, 0.22f,
                0f, 0f, 0f, 0.82f, 0f,
            ),
        )
        val ERRORS = listOf(
            "FATAL EXCEPTION! Squawk!", "Null pointer! Null pointer!", "Who cleared the log?", "Works on my ship!", "Pieces of eight... of ten!",
            "Reproduces 3 of 3!",
        )
        val LETTERS = listOf("Send logs. And snacks.", "X marks line 1286.", "Marooned on API 21.", "Wish you were here. Regards, the bug.")
    }
}
