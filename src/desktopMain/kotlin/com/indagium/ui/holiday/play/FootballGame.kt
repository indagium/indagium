// The play's coordinates, speeds and times are the design canvas' own or were tuned by playing, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The football script. What the player presses decides the side: the ball shoots at the keeper; the goal (or its keeper) puts the player in goal,
 * where the keeper goes and jumps to the pointer while a striker runs up and shoots. Both count in one match. Beside that there is a scarf to pull, a
 * whistle, a flag, a floodlight, and clicks juggle the ball.
 */
internal class FootballGame(private val play: PlayEngine) {
    private enum class Side { SHOOTING, KEEPING }

    private val match = requireNotNull(play.match)
    private val net = play.part("net")
    private var side = Side.SHOOTING
    private var juggled = 0

    /** This ball has already been counted, or was never a shot. */
    private var decided = true

    /** The player threw this ball at the goal, so it counts as lost if it ends nowhere. */
    private var attempt = false
    private var lunging = false

    /** Raised whenever the side changes, so a shot that was still planned for the old one is dropped. */
    private var shift = 0

    /** The rival's shots so far: which one a planned "wide" belongs to. */
    private var shots = 0
    private var idle = 0.0
    private var waiting = false

    /** How far the rival misjudges the shot in the air (stage units) and how fast it jumps for it (units a second). */
    private var misjudged = 0.0
    private var spring = 0.0
    private var scene = 0
    private val goal = play.toy("goal", "Goal: press to defend it") { tap = { toGoal() } }
    private val keeper = play.toy("keeper", "Goalkeeper: press to defend the goal") { tap = { toGoal() } }
    private val striker = PlayRunner(play, play.toy("striker", "Striker"), part = "kick", number = "number9")
    private val board = PlayScoreboard(
        play, listOf(PlayHint(HINT_SHOOT, 150.0, 828.0), PlayHint("Press to defend", 1500.0, 660.0, "two")),
    )

    /** How fast the keeper is falling (below nothing: rising), how long it has stood on the grass, and whether it holds the ball. */
    private var fall = 0.0
    private var stood = 0.0
    private var holds = false
    private val ball = play.toy("ball", "Ball: throw it to shoot") {
        phys = true
        drag = ToyDrag.FREE
        r = 22.0
        bounce = 0.7
        comeback = 2.2
        tap = {
            toBall()
            miss()
            juggle(this)
        }
        bump = { what, v -> if (what == ToyBump.FLOOR) landed(v) }
        grab = {
            toBall()
            miss()
        }
        drop = { thrown -> shoot(thrown) }
        step = { judge() }
        rest = { miss() }
    }

    init {
        drawNet(0.0)
        play.wall(1424.0, BAR, 1504.0, BAR) { _, _ ->
            play.sound.tone(620.0, 0.4, vol = 0.1)
            play.say("Bar!", 1390.0, 640.0, size = 20.0, color = "text2")
        }
        play.wall(1504.0, BAR, 1590.0, 894.0, bounce = 0.08)
        scarf()
        props()
        val cloth = play.part("cloth")
        play.tick { dt, t ->
            val w = sin(t * 3.2) * 4
            cloth.outline("M-1 -90Q-18 ${-88 + w} -34 ${-80 - w}Q-18 ${-70 + w} -1 -66Z")
            if (side == Side.KEEPING) keep(dt) else rival(dt, t)
            poseKeeper()
        }
        val dry = ball.fric
        play.onScene {
            scene = it
            ball.fric = if (it == 1) 0.5 else dry
        }
        play.onPlay = { on -> if (on) board.explain() else leaveGoal() }
        match.onReset = {
            leaveGoal()
            decided = true
            attempt = false
            board.show()
        }
    }

    // ---- The player shoots -----------------------------------------------------------------------------------------------------------------------

    /** The ball is the player's again and the rival stands in goal. */
    private fun toBall() {
        if (side == Side.SHOOTING) return
        side = Side.SHOOTING
        shift++
        ball.locked = false
        ball.noLedge = false
        decided = true
        attempt = false
        play.spring(keeper, ToyValue.A to 0.0, ToyValue.X to keeper.home.x)
        striker.run(striker.toy.home.x, 0.9)
    }

    /** The same when nobody has taken the ball: it goes back to its place by itself. */
    private fun leaveGoal() {
        if (side == Side.SHOOTING) return
        toBall()
        if (ball.asleep && !ball.hopping) play.home(ball)
    }

    private fun rival(dt: Double, t: Double) {
        // A shot that still rolls when the ball is fetched back has gone nowhere either.
        if (ball.hopping) miss()
        // It jumps to where it thinks the shot will pass, a little wrong and no faster than it can, and only bobs otherwise.
        val seen = if (decided || ball.asleep || ball.held || ball.x < 700) null else play.heightAt(ball, KEEPER_LINE)
        if (seen != null) {
            val feet = (seen + misjudged + CHEST).coerceIn(HIGHEST, GRASS)
            keeper.y += (feet - keeper.y).coerceIn(-spring * dt, spring * dt)
            fall = 0.0
        } else if (keeper.y < GRASS - 12) {
            drop(dt, 1.0)
        } else {
            keeper.y = GRASS - abs(sin(t * 2.4)) * 7
        }
    }

    private fun shoot(thrown: ToyThrow) {
        if (ball.x > SHOOTING_LINE) {
            // Carrying the ball into the net is no goal.
            decided = true
            play.say("Shoot from further out", 1380.0, 660.0, size = 18.0, color = "text2")
            return
        }
        // The throw goes in where it was going, as long as that is near the goal at all.
        val height = play.heightAt(ball, GOAL_LINE) ?: LOWEST_SHOT
        play.aim(ball, GOAL_LINE, height.coerceIn(BAR + 46, LOWEST_SHOT))
        val error = RIVAL_ERROR - 12 * scene
        misjudged = play.rnd(-error, error)
        // Now and then it is caught on the wrong foot and hardly gets off the grass.
        spring = if (play.rnd(0.0, 1.0) < 0.4) 80.0 else play.rnd(270.0, 470.0)
        decided = false
        attempt = thrown.vx > SHOT_SPEED
    }

    private fun juggle(ball: Toy) {
        val back = (ball.home.x - ball.x).coerceIn(-200.0, 200.0) * 0.4
        play.launch(ball, play.rnd(-60.0, 60.0) + back, -play.rnd(760.0, 900.0), play.rnd(-300.0, 300.0))
        juggled++
        play.thud(700.0)
        play.fly("$juggled", ball.x, ball.y - 34, size = 20.0, bold = true)
        if (juggled % 10 == 0) {
            play.burst(ball.x, ball.y)
            play.crowd()
        }
    }

    private fun landed(speed: Double) {
        juggled = 0
        if (speed > 200) play.thud(speed)
    }

    // ---- The player keeps goal -------------------------------------------------------------------------------------------------------------------

    private fun toGoal() {
        if (side == Side.KEEPING) return lunge()
        side = Side.KEEPING
        shift++
        idle = 0.0
        waiting = false
        miss()
        decided = true
        ball.noLedge = true
        // The place the last shooting left the keeper in must not pull at it any more.
        keeper.springs[ToyValue.X.ordinal] = null
        board.understood()
        play.say("You keep goal!", 1400.0, 660.0, size = 22.0, color = "two")
        play.sound.tone(2100.0, 0.25, wave = PlayWave.SQUARE, vol = 0.03, vibrato = 160.0)
        striker.run(RUN_UP_FROM, 0.9)
        nextShot(1.1)
    }

    /** The keeper jumps so high that its middle gets to [want], as soon as it stands; in the air it can only come down sooner. */
    private fun jumpTo(want: Double, dt: Double) {
        if (keeper.y < GRASS) {
            drop(dt, if (want > keeper.y + 30) 2.4 else 1.0)
            return
        }
        stood += dt
        if (stood < 0.1 || want > GRASS - 24) return
        fall = -sqrt(2 * LEAP_GRAVITY * (GRASS - want))
        keeper.y += fall * dt
        play.sound.tone(200.0, 0.1, to = 340.0, vol = 0.04)
    }

    private fun drop(dt: Double, weight: Double) {
        fall += LEAP_GRAVITY * weight * dt
        keeper.y = min(GRASS, keeper.y + fall * dt)
        if (keeper.y < GRASS) return
        fall = 0.0
        stood = 0.0
    }

    // Arms up and legs apart in the air, arms around the ball once it is caught.
    private fun poseKeeper() {
        val up = armLift()
        play.part("keepArmL").turnTo(up, -SHOULDER_X, SHOULDER_Y)
        play.part("keepArmR").turnTo(-up, SHOULDER_X, SHOULDER_Y)
        val apart = ((GRASS - keeper.y) / 190 * 24).coerceIn(0.0, 24.0)
        play.part("keepLegL").turnTo(apart, -10.0, -50.0)
        play.part("keepLegR").turnTo(-apart, 10.0, -50.0)
    }

    private fun armLift(): Double = if (holds) -52.0 else ((GRASS - keeper.y) / 190 * 46).coerceIn(0.0, 46.0)

    private fun lunge() {
        if (lunging) return
        lunging = true
        play.spring(keeper, ToyValue.A to -70.0, k = 260.0, c = 18.0)
        play.sound.tone(180.0, 0.18, to = 320.0, wave = PlayWave.SQUARE, vol = 0.05)
        play.after(0.35) { play.spring(keeper, ToyValue.A to 0.0) }
        play.after(0.9) { lunging = false }
    }

    /** The pointer is where the keeper can follow it. */
    private fun following(): ToyPoint? = play.pointer?.takeIf { it.x > 1180 && it.y > 480 }

    private fun keep(dt: Double) {
        play.stayAwake()
        val at = following()
        val x = (at?.x ?: keeper.home.x).coerceIn(1290.0, 1396.0)
        keeper.x += (x - keeper.x).coerceIn(-JUMP_SPEED * dt, JUMP_SPEED * dt)
        jumpTo(((at?.y ?: GRASS) + CHEST).coerceIn(HIGHEST, GRASS), dt)
        if (!waiting) return
        if (at != null) {
            waiting = false
            idle = 0.0
            nextShot(0.5)
        } else {
            // Nobody in goal: the shots wait, and after a while the ball is simply a toy again.
            idle += dt
            if (idle > PATIENCE_SEC) leaveGoal()
        }
    }

    /** Brings the ball back to its spot and shoots it in [seconds]. */
    private fun nextShot(seconds: Double) {
        val now = shift
        play.after(seconds) {
            if (now != shift) return@after
            val away = hypot(ball.x - SPOT, ball.y - ball.home.y) > 6
            if (away) play.hop(ball, SPOT, ball.home.y, 90.0, 0.55) { ball.a = 0.0 }
            play.after(if (away) 0.6 else 0.0) { if (now == shift) ready(now) }
        }
    }

    // On its spot the ball can be pressed, which makes the player the shooter again; in flight it cannot be caught by hand.
    private fun ready(now: Int) {
        ball.locked = false
        if (following() == null) waiting = true else windUp(now)
    }

    // The striker runs up, faster and faster, swings its leg through the ball and trots back.
    private fun windUp(now: Int) = striker.run(SPOT - 36, 0.62, speedUp = true) {
        striker.kick({ if (now == shift) kick() }) { striker.run(RUN_UP_FROM, 0.6) }
    }

    private fun kick() {
        // Each ball is a little faster than the last, and the cup final's are the fastest.
        val round = if (match.over) 0 else match.tally.played
        val quicker = 0.014 * round + if (scene == 3) 0.05 else 0.0
        // Anywhere between the grass and the bar as it passes the keeper, more often high than low.
        val height = if (play.rnd(0.0, 1.0) < 0.6) play.rnd(BAR + 42, 730.0) else play.rnd(730.0, LOWEST_SHOT)
        val seconds = play.rnd(0.68, 0.84) - quicker
        ball.locked = true
        // Forget the fetching back that an earlier throw of the player had planned.
        ball.restId++
        decided = false
        attempt = true
        play.thud(900.0)
        play.lob(ball, KEEPER_LINE, height, seconds)
        val now = ++shots
        if (round >= STRAIGHT_SHOTS && play.rnd(0.0, 1.0) < 0.6) play.after(seconds * 0.45) { if (now == shots && !decided) curl(seconds * 0.55) }
        // A ball that ends nowhere (off the bar and out) is not in, so it is saved.
        play.after(seconds + 1.6) { if (now == shots && !decided && side == Side.KEEPING) wide() }
    }

    /** The ball swerves in flight, up or down, and passes the keeper somewhere else after all, [seconds] from now. */
    private fun curl(seconds: Double) {
        val was = play.heightAt(ball, KEEPER_LINE) ?: return
        val by = play.rnd(70.0, 130.0)
        val up = if (was - by < BAR + 42) false else was + by > LOWEST_SHOT || play.rnd(0.0, 1.0) < 0.5
        val to = (if (up) was - by else was + by).coerceIn(BAR + 42, LOWEST_SHOT)
        ball.vy += (to - was) / seconds
        ball.va = if (up) -900.0 else 1500.0
    }

    private fun wide() {
        decided = true
        play.say("Wide!", 1390.0, 660.0, color = "two")
        count(PlayRound.SAVED)
    }

    // ---- What became of the ball -----------------------------------------------------------------------------------------------------------------

    private fun judge() {
        if (decided) return
        when {
            ball.vx > 20 && keeperTouches() -> save()
            ball.x > GOAL_LINE && ball.y > BAR + 10 -> goal()
        }
    }

    /** Whether the ball touches the keeper anywhere: boots, trousers, body, head or a glove, also while it lies in a dive. */
    private fun keeperTouches(): Boolean {
        val turn = Math.toRadians(keeper.a)
        val dx = ball.x - keeper.x
        val dy = ball.y - keeper.y
        val x = dx * cos(turn) + dy * sin(turn)
        val y = dy * cos(turn) - dx * sin(turn)
        if (hypot(x, y - y.coerceIn(-98.0, -10.0)) < BODY_RADIUS + ball.r) return true
        val lift = Math.toRadians(armLift())
        val handX = SHOULDER_X + 33 * cos(lift) - 17 * sin(lift)
        val handY = SHOULDER_Y - 33 * sin(lift) - 17 * cos(lift)
        return hypot(abs(x) - handX, y - handY) < GLOVE_RADIUS + ball.r
    }

    /** The keeper hugs the ball for a moment and throws it back into the field. */
    private fun catchBall() {
        val dx = ball.x - keeper.x
        val dy = ball.y - keeper.y
        play.launch(ball, 0.0, 0.0, 0.0)
        ball.asleep = true
        ball.hopping = true
        ball.locked = true
        ball.restId++
        holds = true
        play.tween(0.55, {
            holds = false
            ball.hopping = false
            if (side == Side.SHOOTING) ball.locked = false
            if (!ball.held) play.launch(ball, -430.0, -330.0, -200.0)
        }) { u ->
            val near = min(1.0, u * 5)
            if (!ball.held) {
                ball.x = keeper.x + dx + (-20 - dx) * near
                ball.y = keeper.y + dy + (-58 - dy) * near
            }
        }
    }

    private fun save() {
        decided = true
        catchBall()
        play.wobble(keeper, ToyValue.SY to -3.0, ToyValue.SX to 3.0)
        play.thud(900.0)
        if (side == Side.KEEPING) {
            play.say("What a save!", keeper.x, keeper.y - 130)
            play.burst(keeper.x - 30, keeper.y - 60, n = 10)
            play.crowd()
            count(PlayRound.SAVED)
        } else {
            play.say("Saved!", keeper.x, keeper.y - 130, color = "two")
            count(PlayRound.LOST)
        }
    }

    private fun goal() {
        decided = true
        val push = (ball.vx * 0.05).coerceIn(14.0, 60.0)
        play.tween(0.9) { u -> drawNet(push * exp(-4 * u) * cos(u * 14)) }
        play.wobble(keeper, ToyValue.A to -260.0)
        if (side == Side.KEEPING) {
            play.say("They score", 1400.0, 660.0, color = "text2")
            count(PlayRound.LOST)
            return
        }
        play.say("GOAL!", 1440.0, 670.0, size = 38.0)
        play.burst(1500.0, 760.0, n = 26)
        play.crowd()
        play.sound.noise(1.6, 700.0, vol = 0.1, attack = 0.3)
        count(PlayRound.SCORED)
    }

    /** The player's shot came to rest, or was picked up again, without reaching goal or keeper. */
    private fun miss() {
        if (decided || side == Side.KEEPING) return
        decided = true
        if (!attempt) return
        play.say("Missed", ball.x.coerceIn(80.0, 1500.0), ball.y - 50, size = 20.0, color = "text2")
        count(PlayRound.LOST)
    }

    private fun count(round: PlayRound) {
        attempt = false
        if (board.count(round)) leaveGoal() else if (side == Side.KEEPING) nextShot(1.0)
    }

    // ---- Around the pitch ------------------------------------------------------------------------------------------------------------------------

    private fun drawNet(bulge: Double) {
        val d = StringBuilder()
        for (i in 0..7) {
            val u = i / 7.0
            d.append("M${1424 + 80 * u} ${BAR}Q${1452 + 90 * u + bulge * (0.3 + u)} ${BAR + 150 + bulge * 0.1} ${1424 + 166 * u} 892")
        }
        for (j in 1 until 14) {
            val v = j / 14.0
            val y = BAR + (892 - BAR) * v
            d.append("M1424 ${y}Q${1470 + bulge * 0.6} ${y + 6} ${1504 + 86 * v + bulge * sin(v * PI)} $y")
        }
        net.outline(d.toString())
    }

    private fun scarf() = play.toy("scarf", "Scarf") {
        drag = ToyDrag.OWN
        tap = { play.wobble(this, ToyValue.A to 160.0) }
        move = { p ->
            sy = ((p.y - y) / 100).coerceIn(0.5, 1.9)
            a = ((x - p.x) * 0.35).coerceIn(-40.0, 40.0)
        }
        drop = {
            play.spring(this, ToyValue.SY to 1.0, ToyValue.A to 0.0, k = 220.0, c = 8.0)
            play.sound.noise(0.2, 500.0, vol = 0.06)
        }
    }

    private fun props() {
        play.toy("whistle", "Whistle") {
            tap = {
                play.wobble(this, ToyValue.A to 240.0)
                play.sound.tone(2100.0, 0.32, wave = PlayWave.SQUARE, vol = 0.035, vibrato = 160.0)
                play.sound.tone(2160.0, 0.5, wave = PlayWave.SQUARE, vol = 0.03, vibrato = 160.0, delay = 0.36)
                play.crowd()
            }
        }
        play.toy("flag", "Corner flag") {
            tap = {
                play.wobble(this, ToyValue.A to 210.0, k = 220.0, c = 5.0)
                play.sound.noise(0.15, 1800.0, vol = 0.05)
            }
        }
        val beam = play.part("beamL")
        play.toy("lampL", "Floodlight") {
            tap = {
                beam.opacity = if (beam.opacity > 0f) 0f else 0.35f
                play.sound.tone(900.0, 0.05, wave = PlayWave.SQUARE, vol = 0.04)
            }
        }
    }

    private companion object {
        const val GRASS = 894.0
        const val GOAL_LINE = 1452.0

        /** The height of the goal's bar, as in the art. */
        const val BAR = 596.0

        /** From the keeper's feet up to its middle, and the highest its feet get in a jump. */
        const val CHEST = 54.0
        const val HIGHEST = 706.0

        /** Shots pass the keeper no lower than this: the ball rolls on the grass there. */
        const val LOWEST_SHOT = 868.0

        /** The rival misjudges a shot by up to this much; less in the later scenes. */
        const val RIVAL_ERROR = 215.0

        /** Where the rival aims: in front of the goal, where the keeper can be. */
        const val KEEPER_LINE = 1382.0

        /** Shots count from the left of this line only. */
        const val SHOOTING_LINE = 1150.0

        /** Slower throws, or ones away from the goal, are only playing about: they count if they go in, but not as missed. */
        const val SHOT_SPEED = 450.0

        /** How fast the player's keeper moves to the sides, stage units a second. */
        const val JUMP_SPEED = 540.0
        const val PATIENCE_SEC = 20.0

        /** Where the ball lies for the striker, and where its run-up begins. */
        const val SPOT = 236.0
        const val RUN_UP_FROM = 34.0

        /** What pulls a jumping keeper back to the grass. */
        const val LEAP_GRAVITY = 1900.0

        /** The figures' shoulders and the keeper's outline, as drawn. */
        const val SHOULDER_X = 15.0
        const val SHOULDER_Y = -73.0
        const val BODY_RADIUS = 20.0
        const val GLOVE_RADIUS = 11.0

        /** So many shots of a match fly straight; after them some swerve. */
        const val STRAIGHT_SHOTS = 2
        const val HINT_SHOOT = "Throw me"
    }
}
