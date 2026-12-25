// The field's coordinates are the art's; speeds and times were tuned by playing.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/** American football: field goals over a jumping bulldog, with the wind to reckon with; as the bulldog the player blocks a bull's kicks. */
internal class GridironGame(play: PlayEngine) : DuelGame(
    play, listOf(PlayHint("Throw or click me", 150.0, 806.0), PlayHint("Press to block", 1300.0, 744.0, "two")),
    DuelRules(
        ball = "ball", guard = "guard", guardLabel = "Bulldog: press to block kicks", guardLine = 1292.0, middle = 78.0, leap = 260.0,
        error = 130.0, spring = 260.0..460.0, asleep = 0.32, defendWord = "You block!",
    ),
) {
    private val armL = play.toy("armL")
    private val armR = play.toy("armR")
    private val ribbons = play.part("rib")
    private var spiral = false

    /** The wind along the field, stage units a second squared; new for every kick. */
    private var wind = 0.0

    init {
        ball.r = 17.0
        ball.rolls = false
        play.toy("posts", "Goal posts") { tap = { play.sound.tone(520.0, 0.4, vol = 0.08) } }
        play.toy("ref", "Zebra referee") {
            tap = {
                play.wobble(this, ToyValue.SY to -1.6)
                play.sound.tone(2300.0, 0.35, wave = PlayWave.SQUARE, vol = 0.03, vibrato = 170.0)
                play.say(windWord(), x, y - 150, size = 18.0, color = "two")
            }
        }
        play.tick { _, t ->
            val w = sin(t * (3 + abs(wind) / 60)) * 4
            val reach = -(6 + abs(wind) / 9) * if (wind == 0.0) 1.0 else -sign(wind)
            ribbons.outline(listOf(1446, 1574).joinToString("") { "M$it 622q${reach * 0.6} ${4 + w} $reach ${-w}" })
        }
        hand()
        helmet()
        newWind()
    }

    private fun newWind() {
        wind = play.rnd(-WIND, WIND)
    }

    private fun windWord() = when {
        abs(wind) < WIND * 0.2 -> "No wind"
        wind > 0 -> "Wind → ${(wind / 12).roundToInt()}"
        else -> "Wind ← ${(-wind / 12).roundToInt()}"
    }

    override fun touch() {
        if (ball.moving) return
        play.launch(ball, play.rnd(1130.0, 1440.0), play.rnd(-1290.0, -1060.0), 900.0)
        play.thud(1000.0)
        play.burst(126.0, 890.0, n = 6, signs = listOf("●"), colors = listOf("#6aa84f", "#c78a55"), sizes = 4.0..8.0, life = 0.5)
        shoot(1200.0)
    }

    override fun aim() {
        spiral = play.aim(ball, 1510.0, 690.0, turn = 20.0, power = 0.8, times = 0.75..1.6)
    }

    override fun fly(dt: Double) {
        if (!decided) ball.vx += wind * dt
        if (spiral) {
            ball.va = 0.0
            ball.a = Math.toDegrees(atan2(ball.vy, ball.vx))
            ball.sy = 0.86 + 0.14 * sin(play.t * 50)
        } else {
            ball.sy = 1.0
        }
        if (!decided && ball.x > 1576) if (defending) wide() else miss()
    }

    override fun landed(what: ToyBump, speed: Double) {
        spiral = false
        if (what != ToyBump.FLOOR) return
        if (speed > 160) {
            ball.vx += play.rnd(-1.0, 1.0) * speed * 0.45
            ball.va = play.rnd(-700.0, 700.0)
            play.thud(speed)
        } else {
            ball.va *= 0.5
            ball.vx *= 0.7
        }
        if (ball.x < 300) return
        if (defending) wide() else miss()
    }

    override fun isIn() = ball.x in 1452.0..1566.0 && ball.y in 560.0..772.0 && ball.vx > 0

    override fun isBlocked(): Boolean {
        val dy = ball.y - ball.y.coerceIn(guard.y - 112, guard.y - 14)
        return hypot(ball.x - guard.x, dy) < 28 + ball.r
    }

    override fun pose(up: Double) {
        play.part("guardArmL").turnTo(34 * up, -15.0, -73.0)
        play.part("guardArmR").turnTo(-34 * up, 15.0, -73.0)
        play.part("guardLegL").turnTo(20 * up, -10.0, -50.0)
        play.part("guardLegR").turnTo(-20 * up, 10.0, -50.0)
    }

    override fun goal() {
        play.say(if (defending) "It's good for them" else "It's good!", 1390.0, 716.0, size = if (defending) 24.0 else 34.0, color = "two")
        if (!defending) play.burst(1510.0, 700.0, n = 24)
        signal(good = true)
        ball.asleep = true
        ball.hopping = true
        val x = ball.x
        val y = ball.y
        // Away over the stands, smaller and smaller, and back to the tee.
        play.tween(0.9, {
            ball.hopping = false
            ball.sx = 1.0
            ball.sy = 1.0
            spiral = false
            ball.x = -30.0
            ball.y = 820.0
            play.home(ball, 0.7)
        }) { u ->
            ball.sx = 1 - 0.8 * u
            ball.sy = ball.sx
            ball.x = x + 24 * u
            ball.y = y - 60 * u + 70 * u * u
            ball.a += 9.0
        }
        newWind()
    }

    override fun block() {
        spiral = false
        play.say("Blocked!", guard.x, guard.y - 140, color = "two")
        play.launch(ball, -play.rnd(260.0, 480.0), -220.0, -500.0)
        signal(good = false)
        newWind()
    }

    override fun rivalShoots() = runner.run(ball.x - 38, 0.7, speedUp = true) {
        runner.kick({ boot() }) { rivalBack() }
    }

    private fun boot() {
        play.thud(1000.0)
        val seconds = play.rnd(1.0, 1.24) - 0.012 * match.tally.played
        // Low ones the bulldog reaches standing, high ones only with its best jump; a few go wide by themselves.
        val height = if (play.rnd(0.0, 1.0) < 0.1) play.rnd(500.0, 540.0) else play.rnd(640.0, 756.0)
        wind = 0.0
        play.lob(ball, 1510.0, height, seconds)
        ball.va = 0.0
        spiral = true
        struck(seconds)
    }

    /** The referee's arms: both up for a good kick, crossed low for a bad one. */
    private fun signal(good: Boolean) {
        if (good) {
            play.spring(armL, ToyValue.A to 158.0, k = 120.0, c = 10.0)
            play.spring(armR, ToyValue.A to -158.0, k = 120.0, c = 10.0)
        } else {
            for (i in 0 until 3) for ((delay, turn) in listOf(0.0 to -40.0, 0.2 to 20.0)) {
                play.after(i * 0.4 + delay) {
                    play.spring(armL, ToyValue.A to turn, k = 200.0, c = 14.0)
                    play.spring(armR, ToyValue.A to -turn, k = 200.0, c = 14.0)
                }
            }
        }
        play.after(2.0) {
            play.spring(armL, ToyValue.A to 0.0)
            play.spring(armR, ToyValue.A to 0.0)
        }
    }

    private fun hand() = play.toy("hand", "Foam hand") {
        drag = ToyDrag.OWN
        tap = {
            play.wobble(this, ToyValue.A to 260.0, k = 160.0, c = 4.0)
            play.crowd()
            play.sound.noise(0.8, 800.0, vol = 0.06, attack = 0.2)
        }
        move = { p -> a = ((x - p.x) * 0.7).coerceIn(-75.0, 75.0) }
        drop = { play.spring(this, ToyValue.A to 0.0, k = 160.0, c = 4.0) }
    }

    private fun helmet() = play.toy("helmet", "Helmet: press to spin it") {
        tap = {
            play.tween(0.8, { sx = 1.0 }) { u -> sx = cos(play.ease(u) * 4 * PI) }
            play.thud(700.0)
        }
    }

    private companion object {
        const val WIND = 170.0
    }
}
