package com.indagium.ui.holiday.play

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val STEP = 1 / 60.0

/** What the themes that are no match are about can be done, with the same drags and clicks a player has. */
class StoryPlaysTest {
    private class Room(theme: PlayTheme, seed: Int = 1) {
        val engine = theme.play!!.engine(PlaySound.Silent, Random(seed)).apply { guestsOn = false }
        val score get() = engine.score.first
        val words get() = engine.signs.map { it.text }

        fun toy(name: String) = engine.toyNamed(name)!!

        fun run(seconds: Double) = repeat((seconds / STEP).toInt()) { engine.step(STEP) }

        fun click(name: String, x: Double = toy(name).x, y: Double = toy(name).y) = engine.grip(toy(name), ToyPoint(x, y), 0).release(10)

        /** Takes [name] at [from] and leads it through [points], [frames] frames to each, then holds it for [hold] seconds and lets go. */
        fun drag(name: String, vararg points: ToyPoint, from: ToyPoint = ToyPoint(toy(name).x, toy(name).y), frames: Int = 12, hold: Double = 0.0) =
            draw(name, points.asList(), from, frames, hold)

        fun draw(name: String, points: List<ToyPoint>, from: ToyPoint = ToyPoint(toy(name).x, toy(name).y), frames: Int = 12, hold: Double = 0.0) {
            val grip = engine.grip(toy(name), from, 0)
            var at = from
            var millis = 0L
            for (to in points) {
                for (i in 1..frames) {
                    millis += 16
                    val p = ToyPoint(at.x + (to.x - at.x) * i / frames, at.y + (to.y - at.y) * i / frames)
                    engine.pointer = p
                    grip.move(p, millis)
                    engine.step(STEP)
                }
                at = to
            }
            run(hold)
            grip.release(millis + 200 + (hold * 1000).toLong())
        }
    }

    private fun assertSaid(room: Room, words: String) = assertTrue(words in room.words, "\"$words\" is in ${room.words}")

    @Test
    fun aParcelGoesInAtItsOwnDoorOnly() = with(Room(CritterCityTheme)) {
        drag("box2", ToyPoint(46.0, 850.0))
        assertSaid(this, "It will not fit!")
        run(3.0)
        assertEquals("0", score)
        listOf(46.0, 114.0, 228.0).forEachIndexed { i, x -> drag("box$i", ToyPoint(x, 850.0)) }
        assertEquals("3", score)
        run(3.0)
        assertTrue((0..2).all { toy("box$it").playable && abs(toy("box$it").x - toy("box$it").home.x) < 1 }, "there are new parcels")
    }

    @Test
    fun theCarsStopAtTheRedLight() = with(Room(CritterCityTheme)) {
        click("light")
        run(40.0)
        val cars = (0..2).map { toy("v$it") }
        assertTrue(cars.all { it.x < 1300 }, "nobody ran the light: ${cars.map { it.x }}")
        assertTrue(cars.any { it.x > 1100 }, "somebody waits at it")
        click("light")
        run(12.0)
        assertTrue(cars.any { it.x > 1300 || it.x < 0 }, "they drive on")
    }

    @Test
    fun theToysMoveOnlyWhileNobodyIsNear() = with(Room(ToyShelfTheme)) {
        engine.pointer = ToyPoint(200.0, 700.0)
        run(3.0)
        val still = toy("duck").x
        run(2.0)
        assertEquals(still, toy("duck").x)
        engine.pointer = ToyPoint(800.0, 300.0)
        run(6.0)
        assertNotEquals(still, toy("duck").x)
    }

    @Test
    fun theDollsComeOutOneByOneAndGoBackIn() = with(Room(ToyShelfTheme)) {
        for (i in 0..2) {
            click("d$i")
            run(1.0)
        }
        assertEquals(4, (0..3).map { toy("d$it").x }.toSet().size, "all four stand side by side")
        click("d0")
        run(1.5)
        assertEquals(1, (0..3).map { toy("d$it").x }.toSet().size, "all four are in one")
    }

    @Test
    fun fivePearlsFillTheChest() = with(Room(CoralCourtTheme)) {
        repeat(5) { n ->
            val i = n % 3
            click("clam$i")
            run(0.5)
            drag("pearl$i", ToyPoint(700.0, 500.0), ToyPoint(206.0, 780.0))
            run(1.0)
            assertEquals("${n + 1} of 5", score)
            run(12.0)
        }
        assertEquals("0 of 5", score)
    }

    @Test
    fun aStrokeOnTheMirrorBecomesASnowflakeAndAClickDoesNot() = with(Room(FrostPalaceTheme)) {
        click("mirror")
        run(3.0)
        assertEquals("0", score)
        drag("mirror", ToyPoint(200.0, 620.0), ToyPoint(230.0, 580.0), from = ToyPoint(156.0, 604.0))
        run(1.5)
        assertEquals("1", score)
        assertTrue(toy("flake").x > 160, "it flies away")
        run(6.0)
        assertEquals(toy("flake").home.x, toy("flake").x)
    }

    @Test
    fun rubbingTheLampBringsThreeWishes() = with(Room(LampBazaarTheme)) {
        val strokes = List(12) { ToyPoint(if (it % 2 == 0) 250.0 else 180.0, 790.0) }
        for (n in 1..3) {
            draw("lamp", strokes)
            assertEquals("$n of 3", score)
            run(10.0)
        }
        drag("lamp", ToyPoint(250.0, 790.0))
        assertEquals("3 of 3", score, "a single stroke is no rubbing")
    }

    @Test
    fun teaPouredFromHighUpIsPerfect() = with(Room(LampBazaarTheme)) {
        drag("pot", ToyPoint(1498.0, 660.0), hold = 4.0)
        assertSaid(this, "A perfect pour!")
    }

    @Test
    fun theElephantsPhraseGrowsWhenItIsPlayedBack() = with(Room(SavannaDrumsTheme)) {
        click("phant")
        repeat(3) { round ->
            val heard = mutableListOf<Int>()
            var before = emptySet<PlaySign>()
            var left = 60 * 20
            while (score != "Your turn" && left-- > 0) {
                engine.step(STEP)
                val now = engine.signs.toSet()
                (now - before).forEach { sign -> listOf("▼", "■", "▲").indexOf(sign.text).takeIf { it >= 0 && sign.x == 1440.0 }?.let { heard += it } }
                before = now
            }
            assertEquals(round + 2, heard.size, "the phrase of round $round")
            heard.forEach {
                click("dr$it")
                run(0.2)
            }
            assertEquals("Yes!", score)
            run(1.0)
        }
        run(1.0)
        assertEquals("Listen", score)
    }

    @Test
    fun arrowsHitTheTarget() {
        val hit = (0..7).count { i ->
            with(Room(OldRoadLegendTheme)) {
                val bow = toy("bow")
                drag("bow", ToyPoint(bow.x - 110, bow.y + 5 + i * 6))
                run(3.0)
                score != "0"
            }
        }
        assertTrue(hit in 1..7, "a pull at the right angle hits, $hit of 8 did")
    }

    @Test
    fun theLanternFindsEveryMark() = with(Room(LanternWoodTheme)) {
        val rows = (0..9).flatMap { row ->
            val y = 90.0 + row * 78
            if (row % 2 == 0) listOf(ToyPoint(300.0, y), ToyPoint(1500.0, y)) else listOf(ToyPoint(1500.0, y), ToyPoint(300.0, y))
        }
        draw("lamp", rows, frames = 90)
        assertEquals("8 of 8", score)
    }

    @Test
    fun aMarshmallowTurnsGoldenAndThenBurns() {
        fun after(seconds: Double) = with(Room(FiresideTheme)) {
            drag("stick", ToyPoint(156.0, 785.0), hold = seconds)
            score to words
        }
        assertEquals("0", after(0.3).first)
        assertEquals("1", (1..12).map { after(it * 0.5).first }.max())
        assertTrue("Burnt!" in after(12.0).second)
    }

    @Test
    fun aCircleWithTheWandIsASpell() = with(Room(SpellSchoolTheme)) {
        val round = List(24) { ToyPoint(800 + 120 * cos(it * 0.29), 400 + 120 * sin(it * 0.29)) }
        draw("wand", round, frames = 3)
        assertEquals("1 spell", score)
        assertSaid(this, "Light!")
    }

    @Test
    fun theCannonSinksTheShip() {
        val sunk = (0..5).count { i ->
            with(Room(PirateCoveTheme)) {
                repeat(6) {
                    drag("cannon", ToyPoint(100.0, 880.0 + i * 8))
                    run(2.5)
                }
                score != "0"
            }
        }
        assertTrue(sunk >= 1, "some angle sinks it")
    }

    @Test
    fun theDogsFetchTheBall() = with(Room(DogParkTheme)) {
        val ball = toy("ball")
        drag("ball", ToyPoint(ball.x + 200, ball.y - 120), ToyPoint(ball.x + 500, ball.y - 200), frames = 6)
        run(30.0)
        assertNotEquals("0", score)
    }

    @Test
    fun theBandComesInOneByOne() {
        with(Room(JazzCellarTheme)) {
            listOf("bass", "drums", "keys", "sax").forEach(::click)
            assertEquals("4 of 4", score)
            run(5.0)
            listOf("bass", "drums", "keys", "sax").forEach(::click)
            assertEquals("0 of 4", score)
        }
        with(Room(OrchestraPitTheme)) {
            click("baton")
            run(3.0)
            assertEquals("6 of 6", score)
        }
    }

    @Test
    fun theKeyboardCountsItsNotes() = with(Room(PianoCatTheme)) {
        drag("keys", ToyPoint(280.0, 870.0), from = ToyPoint(20.0, 870.0), frames = 60)
        assertTrue(score.toInt() > 8, "a run over the keys is $score notes")
        assertFalse(toy("keys").held)
    }
}
