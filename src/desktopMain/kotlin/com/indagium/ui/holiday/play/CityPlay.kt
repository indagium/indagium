// The parcels' sizes, the cars' speeds and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** A town where every door has its own size: parcels to bring to the right one, neighbours behind windows, a traffic light and a tram. */
internal class CityPlay(private val play: PlayEngine) {
    /** A door: how far to its sides and from what height on a parcel counts as brought to it. */
    private class Door(val toy: Toy, val reach: Double, val top: Double)

    private class Car(val toy: Toy, val pace: Double, val horn: List<Double>, val word: String, val size: Double) {
        var speed = 0.0
        var waited = 0.0
    }

    private inner class Window(private val toy: Toy, private val word: String, private val late: Boolean) {
        private val who = toy.part("who")
        private val glass = toy.part("glass")
        private var open = false

        fun knock() {
            turn(!open)
            sound.tone(if (open) 660.0 else 440.0, 0.1, wave = PlayWave.TRIANGLE, vol = 0.08)
            if (!open) return
            play.say(word, toy.x + 10, toy.y - 28, size = 15.0)
            play.after(play.rnd(6.0, 11.0)) { turn(false) }
        }

        fun turn(on: Boolean = open) {
            open = on
            who.visible = on
            play.fill(glass, if (on) "#ffe08a" else if (late && play.scene > 1) "#ffd86a" else "#7ab8dc")
        }
    }

    private val sound = play.sound
    private var sent = 0
    private var green = true
    private var stamps = 0
    private val doors = listOf(
        door(0, "Mouse door", 26.0, 820.0, "Too tall? Knock lower"),
        door(1, "Middle door", 30.0, 770.0, "Nobody home"),
        door(2, "Hippo door", 62.0, 730.0, "MIND THE STEP"),
    )
    private val windows = TALK.mapIndexed { i, word ->
        lateinit var window: Window
        val toy = play.toy("win$i", "Window: knock") { tap = { window.knock() } }
        window = Window(toy, word, i % 3 != 0)
        window
    }
    private val cars = listOf(
        car(0, "Taxi", 120.0, listOf(440.0, 554.0), "Beep beep"), car(1, "Scooter", 170.0, listOf(900.0, 900.0), "Meep!"),
        car(2, "Bus", 84.0, listOf(196.0, 247.0), "HOOONK"),
    )

    init {
        // The counter the parcels wait on, and the pavement on both sides.
        play.boards += listOf(PlayLedge(1350.0, 1474.0, 812.0), PlayLedge(0.0, 312.0, 868.0), PlayLedge(1258.0, 1600.0, 868.0))
        play.score("0", "parcels delivered")
        listOf("Small", "Middle", "Big").forEachIndexed { i, size -> parcel(i, "$size parcel: drag it to its door") }
        light()
        play.toy("capy", "Capybara the postmaster") {
            tap = {
                stamps++
                play.wobble(this, SY to -3.0, SX to 2.0)
                play.thud(900.0)
                play.say(listOf("Stamped.", "No rush, friend", "Stamped twice")[stamps % 3], 1500.0, 720.0, size = 18.0)
                play.fly("✉", 1490.0, 760.0, size = 26.0, vx = -60.0, vy = -90.0, life = 1.4)
            }
        }
        val tram = play.toy("tram", "Tram") {
            drag = ToyDrag.ACROSS
            wanders = true
            tap = {
                sound.tune(784.0, 659.0, gap = 0.18, seconds = 0.4, vol = 0.09)
                play.say("Ding ding! Next stop: Line 1300", x.coerceIn(180.0, 1300.0), 58.0, size = 16.0)
            }
        }
        cars.forEachIndexed { i, car -> car.toy.x = -300.0 - i * 520 }
        play.tick { dt, _ ->
            cars.forEach { drive(it, dt) }
            if (!tram.held && !tram.sprung) {
                tram.x = if (tram.x > 1640) -80.0 else tram.x + 14 * dt
                tram.locked = tram.x !in 0.0..STAGE_WIDTH
            }
        }
        play.onScene { windows.forEach { it.turn() } }
    }

    private fun door(i: Int, label: String, reach: Double, top: Double, answer: String) = Door(
        play.toy("door$i", label) {
            tap = {
                val v = i * 400 + 500.0
                play.thud(v)
                play.after(0.12) { play.thud(v) }
                play.after(0.5) { play.say(answer, max(x, 60.0), top, size = 11.0 + i * 4) }
            }
        },
        reach, top,
    )

    private fun parcel(i: Int, label: String) = play.toy("box$i", label) {
        drag = ToyDrag.FREE
        phys = true
        r = listOf(10.0, 16.0, 24.0)[i]
        bounce = 0.2
        fric = 6.0
        rolls = false
        comeback = 2.0
        grab = { sound.tone(300.0 - i * 60, 0.08, wave = PlayWave.TRIANGLE, vol = 0.08) }
        step = { a *= 0.9 }
        drop = {
            val at = doors.indexOfFirst { abs(x - it.toy.x) < it.reach + 14 && y > it.top - 30 }
            if (at == i) deliver(i, this) else if (at >= 0) refuse(doors[at], at < i, this)
        }
    }

    private fun refuse(door: Door, tooBig: Boolean, box: Toy) {
        play.say(if (tooBig) "It will not fit!" else "That one is not mine", door.toy.x + 40, door.top - 10, size = 17.0, color = "two")
        sound.tone(180.0, 0.2, wave = PlayWave.SQUARE, vol = 0.06)
        play.home(box, 0.7)
    }

    private fun deliver(i: Int, box: Toy) {
        val door = doors[i]
        sent++
        // Nothing else brings it home: the door does.
        box.restId++
        box.asleep = true
        box.locked = true
        play.score("$sent", if (sent % 3 == 0) "delivered, one round done!" else if (sent == 1) "parcel delivered" else "parcels delivered")
        val leaf = door.toy.part("leaf")
        leaf.opacity = 0.25f
        play.tween(0.4) { u ->
            box.sx = 1 - u
            box.sy = 1 - u
        }
        CHORD.forEachIndexed { k, step ->
            sound.tone(listOf(1318.0, 784.0, 330.0)[i] * 2.0.pow(step / 12.0), 0.2, wave = PlayWave.TRIANGLE, vol = 0.1, delay = k * 0.08)
        }
        play.say(listOf("Squeak! Thank you!", "For me? Lovely!", "HRUMPH. Splendid!")[i], door.toy.x + 50, door.top - 14, size = 14.0 + i * 5)
        play.burst(door.toy.x, door.top + 20, n = 12, signs = listOf("♥", "✦"), speed = 160.0)
        play.after(1.6) {
            leaf.opacity = 1f
            box.x = box.home.x
            box.y = 560.0
            box.a = 0.0
            box.sx = 1.0
            box.sy = 1.0
            play.hop(box, box.home.x, box.home.y, 0.0, 0.5) {
                box.locked = false
                play.thud(500.0)
                play.wobble(box, SY to -3.0)
            }
        }
    }

    private fun light() {
        val stop = play.part("red")
        val go = play.part("grn")
        play.toy("light", "Traffic light") {
            tap = {
                green = !green
                play.fill(stop, if (green) "#5a2430" else "#ff4a4a")
                play.fill(go, if (green) "#3ae07a" else "#1f4a34")
                sound.tone(if (green) 880.0 else 520.0, 0.1, wave = PlayWave.SQUARE, vol = 0.05)
                play.wobble(this, A to 20.0, k = 260.0)
            }
        }
    }

    private fun car(i: Int, label: String, pace: Double, horn: List<Double>, word: String): Car {
        lateinit var car: Car
        val toy = play.toy("v$i", label) {
            wanders = true
            locked = true
            tap = { honk(car, aloud = true) }
        }
        car = Car(toy, pace, horn, word, 15.0 + i * 3)
        return car
    }

    private fun honk(car: Car, aloud: Boolean) {
        if (aloud) car.horn.forEachIndexed { k, f -> sound.tone(f, 0.16, wave = PlayWave.SQUARE, vol = 0.06, cut = 1800.0, delay = k * 0.14) }
        play.wobble(car.toy, SY to 2.0)
        val word = { play.say(car.word, car.toy.x + 40, car.toy.y - 74, size = car.size) }
        if (aloud) word() else play.quietly { word() }
    }

    // They keep their distance, stop at the red light and lose patience there.
    private fun drive(car: Car, dt: Double) {
        val toy = car.toy
        val behind = cars.any { it !== car && it.toy.x - toy.x > 0 && it.toy.x - toy.x < 150 }
        val stop = !green && toy.x in 1120.0..1236.0
        val want = if (stop || behind) 0.0 else car.pace
        car.speed += (want - car.speed) * min(1.0, dt * 4)
        toy.x += car.speed * dt
        if (toy.x > 1760) toy.x = -200 - play.rnd(0.0, 700.0)
        toy.y = 893 - abs(sin(toy.x / 26)) * 1.4
        toy.locked = toy.x !in 0.0..STAGE_WIDTH
        car.waited = if (stop && car.speed < 4) car.waited + dt else 0.0
        if (car.waited > 5) {
            car.waited = 0.0
            honk(car, aloud = false)
        }
    }

    private companion object {
        val CHORD = listOf(0, 4, 7, 12)
        val TALK = listOf("Lovely day", "Who is it?", "Shhh, naptime", "Ribbit!", "Good morning", "Any post?", "Hoo-llo", "Watch the flowers")
    }
}
