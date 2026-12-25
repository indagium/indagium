package com.indagium.ui.holiday.play

import com.indagium.model.PlayRecord
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FootballGameTest {
    private val engine = FootballTheme.play.engine(PlaySound.Silent, Random(7)).also { it.guestsOn = false }
    private val ball = engine.toyNamed("ball")!!
    private val keeper = engine.toyNamed("keeper")!!

    private fun run(seconds: Double) = repeat((seconds * 60).toInt()) { engine.step(1 / 60.0) }

    private val match = engine.match!!

    /** Throws the ball from ([x], [y]) with a flick of [dx], [dy] stage units every 14 ms. */
    private fun throwBall(x: Double, y: Double, dx: Double, dy: Double) {
        ball.x = x
        ball.y = y
        val grip = engine.grip(ball, ToyPoint(x, y), 0)
        for (i in 1..6) grip.move(ToyPoint(x + i * dx, y + i * dy), i * 14L)
        grip.release(90)
    }

    private fun press(name: String) = engine.toyNamed(name)!!.let { engine.grip(it, ToyPoint(it.x, it.y), 0).release(10) }

    /** Keeps goal until the match has [balls] balls, moving the pointer as [hand] says for the ball as it is. */
    private fun keepGoal(balls: Int, hand: () -> ToyPoint?) {
        var left = 120 * 60
        while (match.tally.played < balls && left-- > 0) {
            engine.pointer = hand()
            engine.step(1 / 60.0)
        }
        assertEquals(balls, match.tally.played, "the shots came")
    }

    private fun shotsUntil(balls: Int) {
        var left = 60
        while (match.tally.played < balls && left-- > 0) {
            throwBall(500.0, 700.0, 30.0, -15.0)
            run(4.0)
        }
        assertEquals(balls, match.tally.played)
    }

    @Test
    fun aThrowAtTheGoalCountsOnceForOneOfTheSides() {
        throwBall(150.0, 872.0, 32.0, -19.0)
        run(6.0)
        assertEquals(1, match.tally.played, engine.score.first)
        assertEquals("ball 2 of 10", engine.score.second)
    }

    @Test
    fun aShotTheKeeperTouchesIsCaughtAndThrownBack() {
        throwBall(800.0, 840.0, 30.0, 0.0)
        // Whether the keeper is in the way depends on its jump, so put the ball where it is.
        ball.x = keeper.x - 45
        ball.y = keeper.y - 54
        engine.launch(ball, 700.0, 0.0, 0.0)
        run(0.3)
        assertEquals("0 : 1", engine.score.first)
        assertEquals(keeper.x - 20, ball.x, 1.0, "it holds the ball")
        run(0.5)
        assertTrue(ball.vx < 0, "and throws it back")
    }

    @Test
    fun aShotThatEndsNowhereIsMissed() {
        throwBall(200.0, 860.0, 7.0, 0.0)
        run(8.0)
        assertEquals("0 : 1", engine.score.first)
    }

    @Test
    fun rollingTheBallAboutOrCarryingItIntoTheNetCountsForNothing() {
        throwBall(400.0, 860.0, -20.0, 0.0)
        run(8.0)
        throwBall(1400.0, 800.0, 15.0, 0.0)
        run(4.0)
        assertEquals("0 : 0", engine.score.first)
    }

    @Test
    fun pressingTheGoalMakesThePlayerTheKeeper() {
        var saved = 0
        repeat(5) {
            match.reset()
            press("goal")
            keepGoal(8) { ToyPoint(1380.0, (ball.y).coerceIn(600.0, 880.0)) }
            saved += match.tally.saved
            assertEquals(0, match.tally.scored)
        }
        assertTrue(saved >= 28, "following the ball saves most: $saved of 40")
    }

    @Test
    fun aKeeperWhoStandsStillLetsManyIn() {
        var saved = 0
        repeat(6) {
            match.reset()
            press("goal")
            keepGoal(9) { ToyPoint(1382.0, 842.0) }
            saved += match.tally.saved
        }
        assertTrue(saved in 8..46, "standing still saved $saved of 54")
    }

    @Test
    fun theShotsWaitForAKeeperAndThenTheBallIsAToyAgain() {
        press("goal")
        engine.pointer = null
        run(8.0)
        assertEquals(0, match.tally.played, "nobody is in goal")
        press("ball")
        run(6.0)
        engine.pointer = ToyPoint(1382.0, 842.0)
        run(6.0)
        assertEquals(0, match.tally.played, "pressing the ball ended keeping goal")
        assertEquals(keeper.home.x, keeper.x, 0.5)
    }

    @Test
    fun anyPartOfTheKeeperStopsTheBall() {
        // Boots, trousers, head and a glove; just over the head it goes by.
        for ((dy, touched) in listOf(-20.0 to true, -50.0 to true, -110.0 to true, -128.0 to true, -170.0 to false)) {
            match.reset()
            run(3.0)
            throwBall(800.0, 700.0, 30.0, 0.0)
            keeper.y = 894.0
            ball.x = keeper.x - 60
            ball.y = 894.0 + dy
            engine.launch(ball, 1500.0, 0.0, 0.0)
            run(0.12)
            assertEquals(touched, match.tally.lost == 1, "at $dy")
        }
    }

    @Test
    fun theKeeperJumpsToThePointerAndComesDownAgain() {
        press("goal")
        engine.pointer = ToyPoint(1382.0, 680.0)
        var top = 894.0
        repeat(40) {
            engine.step(1 / 60.0)
            top = minOf(top, keeper.y)
        }
        assertEquals(734.0, top, 12.0, "its middle reaches the pointer")
        engine.pointer = ToyPoint(1382.0, 860.0)
        run(0.8)
        assertEquals(894.0, keeper.y, 0.1)
    }

    @Test
    fun theStrikerRunsUpToTheBallBeforeEveryShotAndLeavesWithThePlayer() {
        val striker = engine.toyNamed("striker")!!
        assertTrue(striker.x < 0, "nobody there while the player shoots")
        press("goal")
        engine.pointer = ToyPoint(1382.0, 840.0)
        run(1.0)
        val start = striker.x
        var before = 0.0
        while (ball.vx <= 0.0) {
            before = striker.x
            engine.step(1 / 60.0)
        }
        assertTrue(before - start > 120, "it ran from $start to $before")
        assertEquals(36.0, ball.home.x + 86 - before, 6.0, "it stands at the ball when it flies")
        press("goal")
        engine.onPlay!!(false)
        run(2.0)
        assertTrue(striker.x < 0, "it left")
    }

    @Test
    fun goingBackToWorkLeavesTheGoal() {
        press("goal")
        engine.pointer = ToyPoint(1382.0, 842.0)
        run(0.5)
        engine.onPlay!!(false)
        run(6.0)
        assertEquals(0, match.tally.played)
    }

    @Test
    fun aFinishedMatchIsARecordAndTheNextBallStartsANewOne() {
        val records = mutableListOf<PlayRecord>()
        match.onRecord = { records += it }
        shotsUntil(5)
        press("goal")
        keepGoal(10) { ToyPoint(1382.0, 842.0) }
        val record = records.single()
        assertEquals(10, record.won + record.lost)
        assertEquals(record.won, record.scored + record.saved)
        assertEquals("Full time", engine.score.second)
        run(8.0)
        assertEquals(1, records.size, "the match is over, no more shots come")
        throwBall(500.0, 700.0, 30.0, -15.0)
        run(6.0)
        assertEquals(1, match.tally.played)
    }

    @Test
    fun aNewMatchStartsAtNothing() {
        shotsUntil(2)
        match.reset()
        assertEquals("0 : 0", engine.score.first)
        assertEquals("ball 1 of 10", engine.score.second)
    }

    @Test
    fun aHighShotGoesInOverAKeeperOnTheGrass() {
        press("goal")
        engine.pointer = null
        run(2.5)
        press("ball")
        keeper.y = 894.0
        throwBall(600.0, 700.0, 24.0, -14.0)
        // The rival is slow this time.
        repeat(150) {
            keeper.y = 894.0
            engine.step(1 / 60.0)
        }
        assertEquals("1 : 0", engine.score.first)
    }

    @Test
    fun theBoardShowsTheMatchAndTheRecord() {
        fun word(part: String) = engine.part(part).shape!!.text!!.text

        fun lit(part: String) = engine.art.parts(part).count { it.opacity > 0f }
        match.records = listOf(PlayRecord(8, 2, 6, 2, 4, "2026-12-24"))
        assertEquals("BALL 1 OF 10  ·  BEST 8 : 2", word("boardLine"))
        shotsUntil(4)
        assertEquals(engine.score.first, word("boardScore"))
        assertEquals(listOf(match.tally.won, match.tally.lost), listOf(lit("lampWon"), lit("lampLost")))
        match.reset()
        assertEquals("0 : 0", word("boardScore"))
        assertEquals(0, lit("lampWon") + lit("lampLost"))
        press("scores")
        assertTrue(match.showing, "a press on the board opens the records")
    }

    @Test
    fun theBestMatchesStayInOrder() {
        fun record(won: Int, streak: Int = won) = PlayRecord(won, 10 - won, won, 0, streak, "2026-12-25")
        val table = listOf(3, 9, 5, 7, 1, 6).fold(emptyList<PlayRecord>()) { t, won -> t.withRecord(record(won)) }
        assertEquals(listOf(9, 7, 6, 5, 3), table.map { it.won })
        assertEquals(listOf(4, 2), listOf(record(5, 2)).withRecord(record(5, 4)).map { it.streak })
        assertTrue(match.beats(record(10), table) && !match.beats(record(9), table))
    }

    @Test
    fun clicksJuggleTheBallAndCount() {
        repeat(3) {
            engine.grip(ball, ToyPoint(ball.x, ball.y), 0).release(10)
            run(0.3)
        }
        assertTrue(engine.signs.any { it.text == "3" }, "counted ${engine.signs.map { it.text }}")
    }

    @Test
    fun aToneSwellsAndEnds() {
        val voice = PlayVoice.tone(440.0, 0.1, null, PlayWave.SINE, 0.2, 0.05, 0.004, 0.0, cut = 0.0)
        val samples = List((0.2 * PlayVoice.RATE).toInt()) { voice.next() }
        assertTrue(samples.take(2000).all { it == 0.0 }, "silent before its time")
        assertTrue(samples.max() in 0.1..0.2, "as loud as asked: ${samples.max()}")
        assertTrue(voice.over && samples.takeLast(1000).all { it == 0.0 }, "and over")
    }
}
