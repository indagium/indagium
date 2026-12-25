// The court's coordinates are the art's; speeds and times were tuned by playing and by simulated matches.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** One flight of the ball between two places, [arc] units high; without an arc it goes straight. */
internal class RallyWay(val from: ToyPoint, val to: ToyPoint, val arc: Double)

/** What tells tennis and badminton apart. */
internal class RallyStyle(
    /** The seconds a normal shot takes, and the height of its arc. */
    val seconds: Double,
    val arc: Double,
    /** The place at 0..1 of the way. */
    val path: (Double, RallyWay) -> ToyPoint,
    /** The ball flies with its nose ahead instead of turning. */
    val nose: Boolean,
    val foeLabel: String,
    val ballLabel: String,
    val pop: PlaySound.() -> Unit,
)

/**
 * Racket games: the player's racket follows the pointer and returns what it reaches. A racket that is moving fast when it meets the ball smashes it,
 * which the opponent often cannot return. Every rally is a point of the match.
 */
internal class RallyGame(play: PlayEngine, private val style: RallyStyle) : SportGame(
    play, listOf(PlayHint("Press to serve, then follow the ball", 200.0, 640.0)),
) {
    private val net = play.part("net")
    private val racket = play.toy("racket", "Your racket: move it to the ball") {
        drag = ToyDrag.FREE
        dragX = 60.0..330.0
        dragY = REACH
        tap = { serve() }
    }
    private val foe = play.toy("foe", style.foeLabel) {
        tap = {
            play.wobble(this, ToyValue.SY to -2.0, ToyValue.SX to 2.0)
            play.sound.tone(500.0, 0.12, to = 800.0, vol = 0.06)
            serve()
        }
    }
    private val foeArm = play.toy("foearm")
    private val ball = play.toy("ball", style.ballLabel) { tap = { serve() } }

    /** A point is being played, [hits] of the player's so far. */
    private var live = false
    private var hits = 0
    private var shot: PlayTween? = null

    /** How fast the racket moves up or down, smoothed. */
    private var speed = 0.0
    private var smashed = false

    init {
        play.tick { dt, t ->
            val was = racket.y
            val at = pointerIn(0.0..700.0)
            if (live && !racket.held && at != null) racket.y += (at.y.coerceIn(REACH) - racket.y) * min(1.0, dt * 14)
            if (dt > 0) speed += ((racket.y - was) / dt - speed) * min(1.0, dt * 12)
            if (!foe.sprung && !foe.hopping) foe.y = foe.home.y - abs(sin(t * 2.6)) * (if (live) 10 else 3)
            if (live) play.stayAwake()
        }
    }

    override fun ready(): Boolean = pointerIn(0.0..700.0) != null

    override fun takePlaces() {
        shot?.cancel()
        if (live) net.opacity = 0f
        live = false
        ball.hopping = false
        if (ball.x != ball.home.x || ball.y != ball.home.y) toHome()
    }

    private fun toHome() = play.hop(ball, ball.home.x, ball.home.y, 60.0, 0.5) { ball.a = ball.home.a }

    private fun swat(toy: Toy, by: Double) {
        play.tween(0.09, { play.spring(toy, ToyValue.A to toy.home.a, k = 160.0, c = 12.0) }) { u -> toy.a = toy.home.a + by * u }
        style.pop(play.sound)
    }

    private fun serve() {
        if (live || ball.hopping) return
        live = true
        hits = 0
        smashed = false
        board.understood()
        play.tween(0.4) { u -> net.opacity = (0.8 * u).toFloat() }
        play.hop(ball, racket.x + 20, racket.y - 60, 60.0, 0.35) {
            if (live) {
                swat(racket, -46.0)
                flyTo(FOE_X, FOE_Y, style.seconds, style.arc) { foeTurn(power = 0.0) }
            }
        }
    }

    private fun flyTo(x: Double, y: Double, seconds: Double, arc: Double, done: () -> Unit) {
        val way = RallyWay(ToyPoint(ball.x, ball.y), ToyPoint(x, y), arc)
        var before = ToyPoint(ball.x, ball.y)
        shot = play.tween(seconds, done) { u ->
            val at = style.path(u, way)
            ball.x = at.x
            ball.y = at.y
            if (!style.nose) ball.a += 16 else if (u > 0) ball.a = Math.toDegrees(atan2(at.y - before.y, at.x - before.x))
            before = at
        }
    }

    /** The ball is with the opponent, who may miss it: long rallies tire it, and smashes are hard to reach. */
    private fun foeTurn(power: Double) {
        if (play.rnd(0.0, 1.0) < 0.05 + 0.03 * hits + 0.42 * power) {
            smashed = power > SMASH
            play.wobble(foe, ToyValue.A to 160.0)
            flyTo(1572.0, 884.0, 0.3, 0.0) { point(won = true) }
            return
        }
        swat(foeArm, 60.0)
        play.hop(foe, foe.home.x, foe.home.y, play.rnd(6.0, 34.0), 0.3)
        // High or low, away from where the racket is now more often than not.
        val high = if (play.rnd(0.0, 1.0) < 0.7) racket.y > 720 else racket.y <= 720
        val y = if (high) play.rnd(585.0, 700.0) else play.rnd(740.0, 850.0)
        val quick = max(0.72, style.seconds - 0.055 * hits - 0.016 * match.tally.played - play.rnd(0.0, 0.18))
        // A ring shows where it will arrive, sooner in the first rallies of a match than in the last.
        val hidden = quick * min(0.62, 0.42 + 0.02 * match.tally.played)
        val now = hits
        play.after(hidden) { if (live && hits == now) play.fly("○", PLAYER_X, y, size = 74.0, color = "two", vy = 0.0, life = quick - hidden) }
        flyTo(PLAYER_X, y, quick, style.arc) { playerTurn(y) }
    }

    private fun playerTurn(y: Double) {
        if (abs(racket.y - y) > TOLERANCE) {
            point(won = false)
            return
        }
        hits++
        swat(racket, -46.0)
        val power = min(1.0, abs(speed) / 900)
        if (power > SMASH) {
            play.say(if (speed > 0) "Smash!" else "Lob!", 210.0, y - 70, size = 24.0, color = "two", life = 0.9)
            play.sound.noise(0.12, 2000.0, vol = 0.16)
        } else {
            play.fly("$hits", 210.0, y - 50, size = 20.0, bold = true)
        }
        flyTo(FOE_X, FOE_Y, style.seconds * (0.92 - 0.3 * power), style.arc + 40) { foeTurn(power) }
    }

    private fun point(won: Boolean) {
        live = false
        play.thud(500.0)
        if (won) {
            play.say(if (smashed) "Winner!" else "Point!", 1400.0, 690.0, size = 30.0)
            play.burst(1400.0, 740.0, n = 12)
            play.crowd()
        } else {
            val x = ball.x
            val y = ball.y
            play.tween(0.35) { u ->
                ball.x = x - 90 * u
                ball.y = y + (884 - y) * u * u
            }
            play.say("Out!", 150.0, 800.0, color = "text2")
        }
        play.tween(0.5) { u -> net.opacity = (0.8 * (1 - u)).toFloat() }
        play.after(0.9) { if (!live) toHome() }
        val over = board.count(if (!won) PlayRound.LOST else if (smashed) PlayRound.SCORED else PlayRound.SAVED)
        if (!over) whenReady(1.7) { serve() }
    }

    companion object {
        private val REACH = 560.0..860.0
        private const val PLAYER_X = 176.0
        private const val FOE_X = 1400.0
        private const val FOE_Y = 720.0

        /** The racket returns a ball that passes this near to its middle. */
        private const val TOLERANCE = 52.0
        private const val SMASH = 0.45

        /** A ball that bounces before it gets there. */
        val BOUNCING = { u: Double, way: RallyWay ->
            val (x0, y0) = way.from
            val (x1, y1) = way.to
            val down = 0.72
            val x = x0 + (x1 - x0) * u
            val v = u / down
            val y = if (v < 1) y0 + (881 - y0) * v - way.arc * 4 * v * (1 - v) else 881 + (y1 - 881) * sin((u - down) / (1 - down) * PI / 2)
            ToyPoint(x, if (way.arc == 0.0) y0 + (y1 - y0) * u else y)
        }

        /** A shuttlecock: fast at first, then it drops. */
        val FEATHERED = { u: Double, way: RallyWay ->
            val (x0, y0) = way.from
            val (x1, y1) = way.to
            val w = u.pow(1.25)
            ToyPoint(x0 + (x1 - x0) * (1 - (1 - u).pow(1.8)), y0 + (y1 - y0) * w - way.arc * 4 * u * (1 - w))
        }
    }
}

/** Tennis against a fox, with an owl in the umpire's chair. */
internal fun tennisGame(play: PlayEngine) {
    RallyGame(
        play,
        RallyStyle(
            seconds = 1.45, arc = 170.0, path = RallyGame.BOUNCING, nose = false, foeLabel = "Player across the net", ballLabel = "Tennis ball: press to serve",
            pop = {
                tone(230.0, 0.1, to = 140.0, wave = PlayWave.TRIANGLE, vol = 0.2)
                noise(0.05, 1200.0, vol = 0.14)
            },
        ),
    )
    play.toy("tube", "Tube of balls") {
        tap = {
            play.wobble(this, ToyValue.A to 120.0, k = 150.0, c = 5.0)
            play.sound.noise(0.25, 1800.0, vol = 0.1)
            for (i in 0 until 3) play.after(i * 0.1) {
                val vy = play.rnd(-420.0, -240.0)
                play.fly("●", 62.0, 480.0, size = 34.0, color = "#d6f04a", vx = play.rnd(-160.0, 260.0), vy = vy, gravity = 1200.0, life = 1.3)
            }
        }
    }
    val owl = play.toy("uhead")
    play.toy("umpire", "Owl umpire") {
        tap = {
            play.wobble(owl, ToyValue.A to 200.0)
            play.say(play.pick(listOf("Let!", "Deuce", "Quiet, please", "Fifteen–love")), 200.0, 640.0, size = 20.0, color = "two")
            play.sound.tone(420.0, 0.2, to = 340.0, vol = 0.08)
        }
    }
    val ball = play.toyNamed("ball")!!
    play.tick { dt, t ->
        if (owl.sprung) return@tick
        val turn = if (ball.x > 300) ((ball.x - 250) * 0.016).coerceIn(-10.0, 16.0) else sin(t * 0.8) * 4
        owl.a += (turn - owl.a) * min(1.0, dt * 6)
    }
}

/** Badminton against a mouse, with three spare shuttles to throw about. */
internal fun badmintonGame(play: PlayEngine) {
    RallyGame(
        play,
        RallyStyle(
            seconds = 1.7, arc = 330.0, path = RallyGame.FEATHERED, nose = true, foeLabel = "Mouse player", ballLabel = "Shuttlecock: press to serve",
            pop = {
                tone(900.0, 0.05, to = 420.0, wave = PlayWave.TRIANGLE, vol = 0.16)
                noise(0.05, 3400.0, vol = 0.12)
            },
        ),
    )
    for (i in 0 until 3) play.toy("sp$i", "Spare shuttle") {
        phys = true
        drag = ToyDrag.FREE
        r = 14.0
        bounce = 0.3
        air = 2.6
        gs = 0.7
        rolls = false
        comeback = 2.0
        cap = 3200.0
        tap = {
            play.launch(this, play.rnd(-90.0, 240.0), -950.0, 0.0)
            play.sound.tone(900.0, 0.05, to = 420.0, wave = PlayWave.TRIANGLE, vol = 0.14)
        }
        step = { dt ->
            va = 0.0
            if (abs(vx) + abs(vy) > 60) {
                val turn = (Math.toDegrees(atan2(vy, vx)) - a + 540).mod(360.0) - 180
                a += turn * min(1.0, dt * 12)
            }
        }
    }
    play.toy("lantern", "Paper lantern") {
        tap = {
            play.wobble(this, ToyValue.A to 150.0, k = 90.0, c = 3.0)
            play.sound.tone(1320.0, 0.8, vol = 0.05)
            play.sound.tone(1760.0, 0.8, vol = 0.04, delay = 0.12)
        }
    }
}
