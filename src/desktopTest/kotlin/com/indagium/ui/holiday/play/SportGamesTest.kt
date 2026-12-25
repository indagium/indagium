package com.indagium.ui.holiday.play

import com.indagium.model.PlayRecord
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The matches of the sports beside Football, played by simulated hands: one that does nothing must lose most rounds, one that watches must win most, and
 * nobody may be stuck in a match that does not go on.
 */
class SportGamesTest {
    private class Table(theme: PlayTheme, seed: Int) {
        val engine = theme.play.engine(PlaySound.Silent, Random(seed)).also { it.guestsOn = false }
        val match = engine.match!!
        val tally get() = match.tally
        val hand = Random(seed + 100)

        fun toy(name: String) = engine.toyNamed(name)!!

        fun run(seconds: Double) = repeat((seconds * 60).toInt()) { engine.step(1 / 60.0) }

        fun press(name: String) = toy(name).let { engine.grip(it, ToyPoint(it.x, it.y), 0).release(10) }

        /** Takes the toy and flicks it with ([vx], [vy]) stage units a second. */
        fun fling(name: String, vx: Double, vy: Double) {
            val toy = toy(name)
            val x = toy.x
            val y = toy.y
            val grip = engine.grip(toy, ToyPoint(x, y), 0)
            for (i in 1..6) grip.move(ToyPoint(x + i * vx * 0.014, y + i * vy * 0.014), i * 14L)
            grip.release(90)
        }

        /** Steps until [rounds] rounds are played, holding the pointer where [at] says. */
        fun until(rounds: Int, at: () -> ToyPoint?) {
            var left = 400 * 60
            while (tally.played < rounds && left-- > 0) {
                engine.pointer = at()
                engine.step(1 / 60.0)
            }
            assertEquals(rounds, tally.played, "the match goes on")
        }

        /** The place [at] gives, but as a hand has it: [frames] later. */
        fun late(frames: Int, at: () -> ToyPoint): () -> ToyPoint {
            val seen = ArrayDeque<ToyPoint>()
            return {
                seen.addLast(at())
                while (seen.size > frames) seen.removeFirst()
                seen.first()
            }
        }
    }

    private class Duel(val theme: PlayTheme, val ball: String, val guard: String, val line: Double, val degrees: ClosedRange<Double>)

    private val duels = listOf(
        Duel(BasketballTheme, "ball", "giraffe", 1396.0, 10.0..65.0),
        Duel(IceHockeyTheme, "puck", "walrus", 1388.0, 0.0..45.0),
        Duel(AmericanFootballTheme, "ball", "guard", 1292.0, 10.0..65.0),
    )

    private val games = listOf(
        BasketballTheme, IceHockeyTheme, BaseballTheme, AmericanFootballTheme, CricketTheme, TennisTheme, BadmintonTheme, BoxingTheme, BowlingTheme,
    )

    /** How many of [MATCHES] matches' rounds the player wins. */
    private fun wonOf(theme: PlayTheme, play: Table.() -> Unit): Int = (1..MATCHES).sumOf { seed ->
        Table(theme, seed).run {
            play()
            assertEquals(10, tally.played, "${theme.pack}: the match was played")
            tally.won
        }
    }

    private fun assertWins(range: IntRange, won: Int, what: String) = assertTrue(won in range, "$what won $won of ${MATCHES * 10}")

    @Test
    fun anOrdinaryFlickScoresAboutHalfTheTimeAndEveryThrowCountsOnce() {
        // A hand on a mouse is anything from slow to very fast, and mostly flatter than a real shot.
        for (duel in duels) {
            val won = wonOf(duel.theme) {
                while (tally.played < 10) {
                    val before = tally.played
                    val angle = Math.toRadians(hand.nextDouble(duel.degrees.start, duel.degrees.endInclusive))
                    val speed = 1000.0 * 5.0.pow(hand.nextDouble())
                    fling(duel.ball, speed * cos(angle), -speed * sin(angle))
                    run(1.0)
                    val ball = toy(duel.ball)
                    var left = 15 * 60
                    while (!(ball.asleep && !ball.hopping && ball.x == ball.home.x) && left-- > 0) engine.step(1 / 60.0)
                    assertEquals(before + 1, tally.played, "${duel.theme.pack}: one round a throw")
                }
            }
            assertWins(28..58, won, "${duel.theme.pack} thrower")
        }
    }

    @Test
    fun aGuardWhoJumpsAtTheRightMomentBlocksMostAndOneWhoStandsDoesNot() {
        for (duel in duels) {
            val still = wonOf(duel.theme) {
                engine.pointer = ToyPoint(1390.0, 890.0)
                press(duel.guard)
                until(10) { ToyPoint(1390.0, 890.0) }
            }
            assertWins(0..52, still, "${duel.theme.pack} standing guard")
            val awake = wonOf(duel.theme) {
                engine.pointer = ToyPoint(1390.0, 880.0)
                press(duel.guard)
                val ball = toy(duel.ball)
                until(
                    10,
                    late(8) {
                        val soon = ball.vx > 0 && (duel.line - ball.x) / ball.vx < 0.4
                        val height = if (soon) engine.heightAt(ball, duel.line) else null
                        ToyPoint(1390.0, (height ?: 880.0).coerceAtMost(880.0))
                    },
                )
                assertEquals(0, tally.scored, "a guard scores nothing")
            }
            assertWins(maxOf(55, still + 15)..80, awake, "${duel.theme.pack} jumping guard")
        }
    }

    @Test
    fun aRivalWaitsForAGuardAndGivesUpWhenNobodyComes() {
        for (duel in duels) Table(duel.theme, 1).run {
            press(duel.guard)
            engine.pointer = null
            run(26.0)
            assertEquals(0, tally.played, "${duel.theme.pack}: nobody guards")
            engine.pointer = ToyPoint(1390.0, 860.0)
            run(8.0)
            assertEquals(0, tally.played, "${duel.theme.pack}: the game ended meanwhile")
            assertTrue(toy("runner").x < 0, "${duel.theme.pack}: and the rival has left")
            assertTrue(!toy(duel.ball).locked && !toy(duel.ball).hopping, "${duel.theme.pack}: the ball is a toy again")
        }
    }

    @Test
    fun aSwingInTimeHitsAndNoSwingAtAllLoses() {
        for ((theme, plate) in listOf(BaseballTheme to 232.0, CricketTheme to 214.0)) {
            fun bat(off: Double) = wonOf(theme) {
                val ball = toy("ball")
                engine.pointer = ToyPoint(200.0, 800.0)
                press("batter")
                var last = ball.x
                var early = 0.0
                var left = 300 * 60
                while (tally.played < 10 && left-- > 0) {
                    engine.step(1 / 60.0)
                    val speed = (last - ball.x) * 60
                    last = ball.x
                    if (ball.sx < 0.5) {
                        early = hand.nextDouble(-1.0, 1.0) * off
                    } else if (speed > 300 && ball.x > plate && (ball.x - plate) / speed < 0.05 + early) {
                        press("batter")
                        run(1.0)
                    }
                }
            }
            assertWins(75..80, bat(0.0), "${theme.pack} exact batter")
            assertWins(25..72, bat(0.14), "${theme.pack} human batter")
            val asleep = wonOf(theme) {
                engine.pointer = ToyPoint(200.0, 800.0)
                press("batter")
                until(10) { ToyPoint(200.0, 800.0) }
            }
            assertEquals(0, asleep, "${theme.pack}: letting all by wins nothing")
        }
    }

    @Test
    fun fastPitchesAreHarderToHitThanSlowOnes() {
        for (theme in listOf(BaseballTheme, CricketTheme)) {
            fun pitch(speed: Double) = wonOf(theme) {
                engine.pointer = ToyPoint(1400.0, 800.0)
                press("pitcher")
                while (tally.played < 10) {
                    val angle = Math.toRadians(hand.nextDouble(5.0, 40.0) * 1000 / speed)
                    fling("ball", -speed * cos(angle), -speed * sin(angle))
                    run(3.5)
                }
            }
            val slow = pitch(1000.0)
            val fast = pitch(2200.0)
            assertWins(12..60, slow, "${theme.pack} slow pitcher")
            assertWins(slow..74, fast, "${theme.pack} fast pitcher")
        }
    }

    @Test
    fun aRacketAtTheRingReturnsTheBallAndOneThatStaysAwayLoses() {
        for (theme in listOf(TennisTheme, BadmintonTheme)) {
            fun rally(frames: Int) = wonOf(theme) {
                engine.pointer = ToyPoint(200.0, 720.0)
                press("ball")
                until(10, late(frames) { ToyPoint(200.0, engine.signs.lastOrNull { it.text == "○" }?.y ?: 710.0) })
            }
            assertWins(60..80, rally(12), "${theme.pack} quick player")
            assertWins(0..rally(12), rally(40), "${theme.pack} slow player")
            val away = wonOf(theme) {
                engine.pointer = ToyPoint(200.0, 560.0)
                press("ball")
                until(10) { ToyPoint(200.0, if (toy("ball").x < 900) 560.0 else 860.0) }
            }
            assertWins(0..45, away, "${theme.pack} player who is elsewhere")
        }
    }

    @Test
    fun aPunchPastTheGuardLandsAndAGuardInTimeBlocks() {
        val punches = wonOf(BoxingTheme) {
            while (tally.played < 10) {
                val high = toy("roo").home.y + toy("fistA").y > 810
                fling("glove", -640.0, if (high) 570.0 else -570.0)
                run(3.0)
            }
        }
        assertWins(36..72, punches, "a boxer who looks")

        fun guard(frames: Int) = wonOf(BoxingTheme) {
            engine.pointer = ToyPoint(1400.0, 810.0)
            press("roo")
            val glove = toy("glove")
            var height = 810.0
            until(
                10,
                late(frames) {
                    // Drawn back down it goes high, drawn back up it goes low.
                    if (glove.x < 100) height = if (glove.y > 845) 772.0 else if (glove.y < 815) 848.0 else height
                    ToyPoint(1400.0, height)
                },
            )
        }
        assertWins(70..80, guard(6), "a quick guard")
        assertWins(20..70, guard(24), "a slow guard")
    }

    @Test
    fun aBallAtAGoodPaceClearsTheLaneAndASlowOneDoesNot() {
        fun bowl(speed: ClosedRange<Double>) = wonOf(BowlingTheme) {
            var left = 60
            while (tally.played < 10 && left-- > 0) {
                val ball = toy("ball")
                if (!ball.locked && !ball.hopping) fling("ball", hand.nextDouble(speed.start, speed.endInclusive), hand.nextDouble(-160.0, 60.0))
                run(4.0)
            }
        }
        assertWins(48..78, bowl(1250.0..1650.0), "a good pace")
        assertWins(0..25, bowl(600.0..900.0), "a slow ball")
    }

    @Test
    fun everyMatchEndsInOneRecordWithItsOwnWords() {
        for (theme in games) Table(theme, 3).run {
            val records = mutableListOf<PlayRecord>()
            match.onRecord = { records += it }
            val rules = theme.play.still.match!!.rules
            assertEquals("${rules.round} 1 of 10", engine.score.second, "${theme.pack}")
            repeat(10) { i -> match.count(if (i % 2 == 0) PlayRound.SCORED else PlayRound.LOST) }
            match.records = records.toList()
            assertEquals(rules.over, engine.score.second, "${theme.pack}")
            assertEquals(5, records.single().won, "${theme.pack}")
            press("scores")
            assertTrue(match.showing, "${theme.pack}: a press on the board opens the records")
        }
    }

    private companion object {
        const val MATCHES = 8
    }
}
