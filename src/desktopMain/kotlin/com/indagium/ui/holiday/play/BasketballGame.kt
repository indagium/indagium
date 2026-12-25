// The court's coordinates are the art's; speeds and times were tuned by playing.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** Basketball: high throws get over the giraffe, who jumps; as the giraffe the player blocks a lion's jump shots. */
internal class BasketballGame(play: PlayEngine) : DuelGame(
    play, listOf(PlayHint("Throw me high", 150.0, 818.0), PlayHint("Press to block", 1340.0, 636.0, "two")),
    DuelRules(
        ball = "ball", guard = "giraffe", guardLabel = "Giraffe: press to defend the basket", guardLine = 1396.0, middle = 206.0, leap = 130.0,
        error = 90.0, spring = 80.0..220.0, asleep = 0.4, drowsy = 40.0, defendWord = "You block!",
    ),
) {
    private val net = play.part("hoopnet")
    private val neck = play.toy("neck")
    private val hoop = play.toy("board", "Basket: press for a dunk") { tap = { dunk() } }
    private var was = 0.0

    /** The lion has the ball in its paws. */
    private var carried = false

    init {
        ball.r = 26.0
        ball.bounce = 0.78
        drawNet(0.0, 0.0)
        play.wall(1480.0, RIM, 1482.0, RIM) { _, _ -> play.sound.tone(420.0, 0.3, vol = 0.1) }
        play.wall(1562.0, 594.0, 1562.0, 706.0, bounce = 0.7) { _, _ ->
            play.wobble(hoop, ToyValue.A to 40.0, k = 300.0, c = 6.0)
            play.thud(700.0)
        }
        play.tick { dt, t ->
            val lean = if (ball.asleep) 0.0 else ((ball.x - 1100) * 0.03).coerceIn(-14.0, 8.0)
            neck.a += (sin(t * 1.3) * 3 - lean * 0.6 - neck.a) * (dt * 5).coerceAtMost(1.0)
        }
        shoes()
        towel()
        shotClock()
    }

    override fun takePlaces() {
        if (carried) {
            carried = false
            ball.hopping = false
        }
        super.takePlaces()
    }

    override fun touch() {
        play.launch(ball, ball.vx, if (ball.y > 850) -620.0 else 900.0, ball.va)
        play.thud(800.0)
    }

    override fun aim() {
        // It has to come in from above, so the flattest way there is still an arc; a hand on a mouse mostly throws flatter than that.
        play.aim(ball, HOOP, RIM - 15, turn = 26.0, power = 0.8, times = 1.05..1.6)
    }

    override fun landed(what: ToyBump, speed: Double) {
        super.landed(what, speed)
        if (what != ToyBump.FLOOR || ball.x < 700) return
        if (defending) wide() else miss()
    }

    override fun isIn(): Boolean {
        val through = was < RIM && ball.y >= RIM && ball.x > 1484 && ball.x < 1554 && ball.vy > 0
        was = ball.y
        return through
    }

    override fun isBlocked(): Boolean {
        // The head and the upper neck. A shot of the player may brush the ears.
        val near = if (defending) ball.r + 13 else ball.r * 0.5
        val x = guard.x + 34
        return hypot(ball.x - ball.x.coerceIn(x - 22, x + 22), ball.y - ball.y.coerceIn(guard.y - 222, guard.y - 160)) < near
    }

    override fun goal() {
        ball.vx *= 0.25
        ball.vy *= 0.5
        play.say(if (defending) "They score" else play.pick(listOf("Swish!", "Bucket!", "Nothing but net")), 1480.0, 640.0, size = 30.0)
        play.burst(HOOP, 730.0, n = 22, colors = listOf("#ff9a4a", "#5cc8ff", "#ffffff"))
        swish()
    }

    override fun block() {
        play.say(if (defending) "Blocked!" else "Too low, blocked", guard.x, guard.y - 262, size = 24.0, color = "two")
        play.launch(ball, -play.rnd(320.0, 520.0), -260.0, -300.0)
    }

    // ---- The lion --------------------------------------------------------------------------------------------------------------------------------

    override fun rivalShoots() = runner.run(ball.x - 44, 0.5) {
        carried = true
        ball.hopping = true
        val from = play.rnd(330.0, 620.0)
        val seconds = 0.5 + (from - runner.toy.x) / 420
        runner.run(from, seconds, frame = { u ->
            ball.x = runner.toy.x + 42
            ball.y = 868 - 92 * abs(cos(u * PI * ceil(seconds * 2.4)))
        }) { if (play.rnd(0.0, 1.0) < 0.3) feint() else jump() }
    }

    // It only pretends to jump, once.
    private fun feint() = runner.act(0.34, { jump() }) { u ->
        val up = sin(u * PI)
        runner.arms(-60 * up, -70 * up)
        ball.x = runner.toy.x + 34
        ball.y = 868 - 92 - 60 * up
    }

    private fun jump() = runner.act(0.3, { release() }) { u ->
        runner.toy.y = 894 - 62 * sin(u * PI / 2)
        runner.arms(-120 * u, -130 * u)
        ball.x = runner.toy.x + 34 - 14 * u
        ball.y = runner.toy.y - 40 - 108 * u
    }

    private fun release() {
        carried = false
        ball.hopping = false
        val seconds = play.rnd(1.1, 1.52) - 0.01 * match.tally.played
        // Now and then it is short by itself.
        val at = if (play.rnd(0.0, 1.0) < 0.12) HOOP - 62 else HOOP
        play.lob(ball, at, RIM - 6, seconds)
        was = ball.y
        play.sound.noise(0.1, 1600.0, vol = 0.08)
        struck(seconds)
        runner.act(0.26, {
            runner.arms(0.0, 0.0)
            rivalBack()
        }) { u -> runner.toy.y = 894 - 62 * (1 - u * u) }
    }

    /** The guard shows how it is done; it counts for nobody. */
    private fun dunk() {
        play.wobble(hoop, ToyValue.A to 60.0, k = 300.0, c = 6.0)
        if (defending || guard.moving || ball.held || ball.moving) return play.thud(900.0)
        play.sound.tone(300.0, 0.2, to = 520.0, vol = 0.06)
        play.hop(ball, 1376.0, 640.0, 60.0, 0.6) {
            play.hop(ball, HOOP, 660.0, 90.0, 0.5) {
                play.say("Dunk!", 1480.0, 640.0, size = 32.0)
                play.crowd()
                swish()
                play.launch(ball, 0.0, 300.0, 0.0)
            }
        }
    }

    private fun swish() {
        play.sound.noise(0.35, 3200.0, vol = 0.1)
        play.tween(0.8) { u -> drawNet(26 * exp(-5 * u) * cos(u * 16), 8 * exp(-4 * u) * sin(u * 14)) }
    }

    private fun drawNet(down: Double, side: Double) {
        val d = StringBuilder()
        for (i in 0..5) {
            val x = 1484.0 + i * 14
            d.append("M$x 692Q${x + (HOOP - x) * 0.35 + side} ${716 + down * 0.4} ${HOOP + (x - HOOP) * 0.55 + side * 1.6} ${742 + down}")
        }
        for (v in listOf(0.35, 0.7, 1.0)) {
            val w = 36 - 16 * v
            d.append("M${HOOP - w + side * v * 1.5} ${692 + (50 + down) * v}H${HOOP + w + side * v * 1.5}")
        }
        net.outline(d.toString())
    }

    private fun shoes() = play.toy("shoes", "Basketball shoes") {
        tap = {
            play.wobble(this, ToyValue.A to 190.0, k = 120.0, c = 4.0)
            listOf(0.0, 0.13).forEach { play.sound.tone(1500.0, 0.09, to = 2300.0, wave = PlayWave.TRIANGLE, vol = 0.06, delay = it) }
        }
    }

    private fun towel() = play.toy("towel", "Towel") {
        drag = ToyDrag.OWN
        tap = { play.wobble(this, ToyValue.A to 140.0) }
        move = { p ->
            a = ((x - p.x) * 0.5).coerceIn(-60.0, 60.0)
            sy = ((p.y - y) / 60).coerceIn(0.6, 1.7)
        }
        drop = { play.spring(this, ToyValue.A to 0.0, ToyValue.SY to 1.0, k = 180.0, c = 6.0) }
    }

    private fun shotClock() {
        val digits = play.part("clock")
        var left = 0.0
        play.toy("buzzer", "Shot clock") {
            tap = {
                left = 24.0
                play.sound.tone(220.0, 0.5, wave = PlayWave.SAW, vol = 0.05)
            }
        }
        play.tick { dt, _ ->
            if (left <= 0) return@tick
            left = max(0.0, left - dt)
            digits.write("${ceil(left).toInt()}")
            if (left > 0) return@tick
            play.sound.tone(180.0, 0.9, wave = PlayWave.SAW, vol = 0.06)
            play.say("Time!", 690.0, 90.0, color = "#ff5a4f")
            digits.write("24")
        }
    }

    private companion object {
        const val HOOP = 1519.0
        const val RIM = 690.0
    }
}
