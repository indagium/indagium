// Distances, speeds and times were tuned by playing and by simulated matches; they are no tunables of the app.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** What a duel is played with and how hard its guard is to beat. */
@Suppress("LongParameterList")
internal class DuelRules(
    val ball: String,
    val guard: String,
    val guardLabel: String,
    /** Where the ball passes the guard. */
    val guardLine: Double,
    /** From the guard's feet up to the middle of what it blocks with. */
    val middle: Double,
    /** How far up it can jump. */
    val leap: Double,
    /** The guard misjudges a shot by up to this much. */
    val error: Double,
    /** How fast it gets up to a shot, stage units a second. */
    val spring: ClosedFloatingPointRange<Double>,
    /** The part of the shots it hardly gets off the ground for. */
    val asleep: Double,
    /** How fast it gets up for those. */
    val drowsy: Double = 70.0,
    val defendWord: String,
    /** Slower throws, or ones away from the goal, are only playing about: they count if they go in, but not as missed. */
    val shotSpeed: Double = 450.0,
)

/**
 * A ball, somebody guarding what it has to get into, and a rival. The player throws the ball past the guard; or presses the guard and becomes it,
 * jumping after the pointer, while the rival runs up and shoots. The games say what the ball does, how the rival shoots and where the goal is.
 */
@Suppress("TooManyFunctions")
internal abstract class DuelGame(play: PlayEngine, hints: List<PlayHint>, protected val rules: DuelRules) : SportGame(play, hints) {
    protected val guard: Toy = play.toy(rules.guard, rules.guardLabel) { tap = { defend() } }
    protected val runner = PlayRunner(play, play.toy("runner", "Rival"), part = "run", number = "runNumber", slides = slides())
    protected val stand = guard.home.y

    /** This ball has already been counted, or was never a shot. */
    protected var decided = true

    /** The ball was shot at the goal, so it counts as lost if it ends nowhere. */
    private var attempt = false
    private var misjudged = 0.0
    private var springs = 0.0

    /** The shots so far: which one a planned end belongs to. */
    private var shots = 0

    /** How fast the guard is falling (below nothing: rising), and how long it has stood. */
    private var fall = 0.0
    private var stood = 0.0
    protected val ball: Toy = play.toy(rules.ball, "Ball: throw it to shoot") {
        phys = true
        drag = ToyDrag.FREE
        comeback = 2.0
        tap = {
            attack()
            miss()
            touch()
        }
        grab = {
            attack()
            miss()
        }
        drop = { thrown -> shoot(thrown.vx) }
        bump = { what, v -> landed(what, v) }
        step = { dt ->
            fly(dt)
            judge()
        }
        rest = { miss() }
    }

    init {
        play.tick { dt, t ->
            if (defending) keep(dt) else watch(dt, t)
            pose((stand - guard.y) / rules.leap)
        }
    }

    // ---- What the games fill in ------------------------------------------------------------------------------------------------------------------

    /** The rival glides instead of running. Asked while the game is being made. */
    protected open fun slides() = false

    /** A click on the ball. */
    protected abstract fun touch()

    /** Bends the player's throw a little towards the goal. */
    protected abstract fun aim()

    /** The ball is in. */
    protected abstract fun isIn(): Boolean

    /** The ball touches the guard. */
    protected abstract fun isBlocked(): Boolean

    /** The celebration of a goal by the player or the rival, and of a block. */
    protected abstract fun goal()

    protected abstract fun block()

    /** The rival takes the ball and shoots; it calls [struck] with the seconds the ball needs. */
    protected abstract fun rivalShoots()

    /** Where the guard stands and how high its arms are, 0 on the ground to 1 at the top of its leap. */
    protected open fun pose(up: Double) = Unit

    /** Wind and the like. */
    protected open fun fly(dt: Double) = Unit

    protected open fun landed(what: ToyBump, speed: Double) {
        if (what == ToyBump.FLOOR && speed > 160) play.thud(speed)
    }

    // ---- The player shoots -----------------------------------------------------------------------------------------------------------------------

    private fun attack() = take(defend = false)

    override fun takePlaces() {
        decided = true
        attempt = false
        fall = 0.0
        ball.locked = false
        ball.noLedge = defending
        if (defending) {
            runner.run(RUN_UP_FROM, 0.9)
            return
        }
        play.spring(guard, ToyValue.X to guard.home.x)
        runner.run(runner.toy.home.x, 0.9)
        if (ball.asleep && !ball.hopping && !ball.held && hypot(ball.x - ball.home.x, ball.y - ball.home.y) > 6) play.home(ball)
    }

    protected fun shoot(speed: Double) {
        if (ball.x > SHOOTING_LINE) {
            // Carrying the ball there is no goal.
            decided = true
            play.say("Shoot from further out", 1380.0, 660.0, size = 18.0, color = "text2")
            return
        }
        aim()
        misjudged = play.rnd(-rules.error, rules.error)
        springs = if (play.rnd(0.0, 1.0) < rules.asleep) rules.drowsy else play.rnd(rules.spring.start, rules.spring.endInclusive)
        decided = false
        attempt = speed > rules.shotSpeed
    }

    /** The guard by itself: it goes for where it thinks the ball will pass, and only bobs otherwise. */
    private fun watch(dt: Double, t: Double) {
        if (ball.hopping) miss()
        val seen = if (decided || ball.asleep || ball.held || ball.x < 640) null else play.heightAt(ball, rules.guardLine)
        if (seen != null) {
            val feet = (seen + misjudged + rules.middle).coerceIn(stand - rules.leap, stand)
            guard.y += (feet - guard.y).coerceIn(-springs * dt, springs * dt)
            fall = 0.0
        } else if (guard.y < stand - 12) {
            fallBack(dt, 1.0)
        } else {
            guard.y = stand - abs(sin(t * 2.4)) * 5
        }
    }

    // ---- The player guards -----------------------------------------------------------------------------------------------------------------------

    private fun defend() {
        if (!take(defend = true)) return
        play.say(rules.defendWord, 1400.0, 660.0, size = 22.0, color = "two")
        play.sound.tone(2100.0, 0.25, wave = PlayWave.SQUARE, vol = 0.03, vibrato = 160.0)
        guard.springs[ToyValue.X.ordinal] = null
        nextShot(1.2)
    }

    override fun ready(): Boolean = pointerIn(1160.0..1600.0) != null

    private fun keep(dt: Double) {
        play.stayAwake()
        val at = pointerIn(1160.0..1600.0)
        val x = (at?.x ?: guard.home.x).coerceIn(guard.home.x - 50, guard.home.x + 14)
        guard.x += (x - guard.x).coerceIn(-420 * dt, 420 * dt)
        val feet = ((at?.y ?: stand) + rules.middle).coerceIn(stand - rules.leap, stand)
        if (guard.y < stand) {
            fallBack(dt, if (feet > guard.y + 30) 2.4 else 1.0)
            return
        }
        stood += dt
        if (stood < CROUCH || feet > stand - 20) return
        // It jumps just so high that its middle gets to the pointer, and then has to come down again.
        fall = -sqrt(2 * LEAP_GRAVITY * (stand - feet))
        guard.y += fall * dt
        play.sound.tone(200.0, 0.1, to = 340.0, vol = 0.04)
    }

    private fun fallBack(dt: Double, weight: Double) {
        fall += LEAP_GRAVITY * weight * dt
        guard.y = min(stand, guard.y + fall * dt)
        if (guard.y < stand) return
        fall = 0.0
        stood = 0.0
    }

    private fun nextShot(seconds: Double) = whenReady(seconds) {
        val away = hypot(ball.x - ball.home.x, ball.y - ball.home.y) > 6
        // Forget the fetching back that an earlier throw of the player had planned.
        ball.restId++
        if (away) play.hop(ball, ball.home.x, ball.home.y, 90.0, 0.55) { ball.a = ball.home.a }
        later(if (away) 0.6 else 0.0) {
            ball.locked = true
            rivalShoots()
        }
    }

    /** The rival's ball is in the air and gets where it is going in [seconds]. */
    protected fun struck(seconds: Double) {
        decided = false
        attempt = true
        val now = ++shots
        later(seconds + 1.3) { if (now == shots && !decided) wide() }
    }

    protected fun rivalBack() {
        if (defending) runner.run(RUN_UP_FROM, 0.7)
    }

    // ---- What became of the ball -----------------------------------------------------------------------------------------------------------------

    private fun judge() {
        if (decided) return
        when {
            ball.vx > 20 && isBlocked() -> {
                decided = true
                play.thud(900.0)
                play.wobble(guard, ToyValue.SY to -2.4, ToyValue.SX to 2.4)
                block()
                if (defending) {
                    play.burst(guard.x - 30, guard.y - rules.middle, n = 10)
                    play.crowd()
                    end(PlayRound.SAVED)
                } else {
                    end(PlayRound.LOST)
                }
            }
            isIn() -> {
                decided = true
                goal()
                if (!defending) {
                    play.crowd()
                    play.sound.noise(1.4, 700.0, vol = 0.09, attack = 0.3)
                }
                end(if (defending) PlayRound.LOST else PlayRound.SCORED)
            }
        }
    }

    /** A rival's ball that ends nowhere is not in, so the guard has done its work. */
    protected fun wide() {
        if (decided) return
        decided = true
        play.say("Wide!", 1390.0, 660.0, color = "two")
        end(PlayRound.SAVED)
    }

    /** The player's shot came to rest, or was picked up again, without getting anywhere. */
    protected fun miss() {
        if (decided || defending) return
        decided = true
        if (!attempt) return
        play.say("Missed", ball.x.coerceIn(80.0, 1500.0), ball.y.coerceIn(120.0, 850.0) - 50, size = 20.0, color = "text2")
        end(PlayRound.LOST)
    }

    private fun end(round: PlayRound) {
        attempt = false
        if (board.count(round)) stop() else if (defending) nextShot(1.1)
    }

    protected companion object {
        const val SHOOTING_LINE = 1130.0
        const val RUN_UP_FROM = 34.0

        /** The seconds between two leaps, so that hopping all the time is no defence. */
        const val CROUCH = 0.22

        /** What pulls a jumping guard back to the ground. */
        const val LEAP_GRAVITY = 1900.0
    }
}
