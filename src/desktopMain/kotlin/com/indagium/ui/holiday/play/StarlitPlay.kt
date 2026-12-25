// The planets' pull, the places and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** Dunes under two moons: comets go into orbit about planets that can be moved, seven stars make a whale, and an otter flies a small ship. */
@Suppress("TooManyFunctions")
internal class StarlitPlay(private val play: PlayEngine) {
    private class Planet(val toy: Toy, val pull: Double, val radius: Double)

    private inner class Comet(val toy: Toy, private val tail: PlayNode, val color: String) {
        var on = false
        var orbiting = false
        var born = 0.0
        private var near: Planet? = null
        private var angle = 0.0
        private var turned = 0.0
        private val path = ArrayDeque<ToyPoint>()

        fun start(speedX: Double, speedY: Double) {
            on = true
            orbiting = false
            born = play.t
            near = null
            turned = 0.0
            path.clear()
            toy.run {
                x = 80.0
                y = 836.0
                vx = speedX
                vy = speedY
            }
        }

        fun step(dt: Double) {
            if (!on) return
            toy.flies = play.t - born < 4
            repeat(4) { fall(dt / 4) }
            planets.minBy { hypot(it.toy.x - toy.x, it.toy.y - toy.y) }.let { round(it, dt) }
            path += ToyPoint(toy.x, toy.y)
            if (path.size > 46) path.removeFirst()
            val lost = toy.x !in -500.0..2100.0 || toy.y !in -600.0..1500.0
            if (!on || lost || play.t - born > 30) end(burst = !lost)
            tail.outline(if (path.size > 2) path.joinToString("L", "M") { "${it.x.toInt()} ${it.y.toInt()}" } else "")
        }

        private fun fall(h: Double) {
            for (planet in planets) {
                val dx = planet.toy.x - toy.x
                val dy = planet.toy.y - toy.y
                val square = max(dx * dx + dy * dy, 900.0)
                val d = sqrt(square)
                toy.vx += dx / d * planet.pull / square * h * 4
                toy.vy += dy / d * planet.pull / square * h * 4
                if (d < planet.radius + 5 && play.t - born > 0.25) on = false
            }
            val v = hypot(toy.vx, toy.vy)
            if (v > 1500) {
                toy.vx *= 1500 / v
                toy.vy *= 1500 / v
            }
            toy.x += toy.vx * h
            toy.y += toy.vy * h
        }

        // Counts the turns about the nearest planet, and lets a slow comet close to one settle into a circle.
        private fun round(planet: Planet, dt: Double) {
            val dx = toy.x - planet.toy.x
            val dy = toy.y - planet.toy.y
            val now = atan2(dy, dx)
            if (near === planet) turned += Math.IEEEremainder(now - angle, 2 * PI) else turned = 0.0
            near = planet
            angle = now
            val d = hypot(dx, dy)
            if (play.t - born > 0.2 && d < 270 && hypot(toy.vx, toy.vy) < 1150) {
                val ux = dx / d
                val uy = dy / d
                val way = if (ux * toy.vy - uy * toy.vx < 0) -1 else 1
                val round = sqrt(4 * planet.pull / d) * way
                val out = if (d < planet.radius + 50) 160.0 else if (d > 190) -60.0 else 0.0
                val k = min(1.0, dt * 3.4)
                toy.vx += (-uy * round + ux * out - toy.vx) * k
                toy.vy += (ux * round + uy * out - toy.vy) * k
            }
            if (orbiting || abs(turned) <= 6.6) return
            orbiting = true
            play.say("In orbit!", planet.toy.x, planet.toy.y - 90, size = 22.0)
            sound.tune(523.0, 784.0, 1047.0, gap = 0.1, seconds = 0.5, wave = PlayWave.SINE)
            count()
        }

        private fun end(burst: Boolean) {
            if (burst) play.burst(toy.x, toy.y, n = 14, signs = listOf("✦", "●"), colors = listOf(color, "#ffffff"), gravity = 0.0, up = 0.0)
            if (burst && !orbiting) play.thud(700.0)
            val counted = orbiting
            on = false
            orbiting = false
            toy.x = toy.home.x
            toy.y = toy.home.y
            path.clear()
            if (counted) count()
        }
    }

    private class Rock(val toy: Toy, val spin: Double) {
        var until = 0.0
        var dx = 0.0
        var dy = 0.0
    }

    private val sound = play.sound
    private val planets = listOf(
        Planet(planet("p0", "Ringed planet: drag it", 220.0), 5.2e6, 46.0), Planet(planet("p1", "Green planet: drag it", 330.0), 3.4e6, 28.0),
    )
    private val comets = play.art.parts("tail").mapIndexed { i, tail -> Comet(play.toy("orb$i"), tail, tail.attrs["stroke"] ?: "#ffffff") }
    private var next = 0
    private val band = play.part("band")
    private val sling = play.toy("comet", "Comet: pull it back and let go") {
        drag = ToyDrag.OWN
        tap = { launch(620.0, -420.0) }
        move = { p ->
            val dx = (p.x - 70).coerceIn(-64.0, 110.0)
            val dy = (p.y - 846).coerceIn(-110.0, 46.0)
            x = 70 + dx
            y = 846 + dy
            band.outline("M-22 4L$dx ${dy - 2}L22 4")
        }
        drop = { launch(((70 - x) * 9.5).takeIf { it != 0.0 } ?: 200.0, (846 - y) * 9.5 - 60) }
    }
    private val lit = mutableSetOf<Int>()
    private var awake = false
    private var swims: Double? = null
    private val whale = play.toy("whale", "Sky whale") {
        wanders = true
        locked = true
        tap = {
            song()
            play.wobble(this, SY to -1.0, k = 80.0, c = 4.0)
            play.series(16, 0.05) {
                play.fly(
                    "✦", x + 50, y - 60, size = play.rnd(8.0, 18.0), color = "#c8f0ff", vx = play.rnd(-70.0, 70.0), vy = play.rnd(-260.0, -140.0),
                    gravity = 260.0, life = 1.4,
                )
            }
        }
    }
    private val stars = NOTES.mapIndexed { i, f -> play.toy("s$i", "Star ${i + 1}") { tap = { join(i, f, this) } } }
    private var pilot: Double? = null
    private val ship = play.toy("ship", "Otter courier: it follows the pointer") {
        wanders = true
        tap = { if (pilot == null) follow() else park() }
    }
    private val rocks = List(3) { i ->
        Rock(play.toy("r$i", "Space rock: click to break it") { wanders = true; locked = true }, play.rnd(-30.0, 30.0)).also { rock ->
            rock.toy.tap = { smash(rock) }
            away(rock, i * 5 + 1.0)
        }
    }

    init {
        count()
        play.art.parts("tail").forEachIndexed { i, tail -> play.inFront(tail) { comets[i].toy.front } }
        whale.node.let { node -> play.inFront(node) { if (swims == null) 0.0 else 0.6 } }
        val fluke = play.part("fluke")
        val jet = play.part("jet")
        play.tick { dt, t ->
            comets.forEach { it.step(dt) }
            swims?.let { swim(it, t, fluke) }
            steer(dt, t)
            jet.scaleTo(play.rnd(0.7, 1.2), 1.0, -34.0, 4.0)
            rocks.forEach { drift(it, dt, t) }
        }
    }

    private fun planet(name: String, label: String, f: Double) = play.toy(name, label) {
        drag = ToyDrag.FREE
        tap = {
            play.wobble(this, SX to 2.0, SY to 2.0, k = 200.0, c = 6.0)
            listOf(1.0, 1.5, 2.0).forEachIndexed { i, k -> sound.tone(f * k, 1.6, vol = 0.07, delay = i * 0.1, attack = 0.1) }
        }
        drop = { play.homeLater(this, 18.0, 1.6) }
    }

    private fun count() {
        val n = comets.count { it.orbiting }
        play.score("$n", if (n == 1) "comet in orbit" else "comets in orbit")
    }

    private fun launch(vx: Double, vy: Double) {
        comets[next++ % comets.size].start(vx, vy)
        sling.x = 70.0
        sling.y = 846.0
        sling.sx = 0.01
        sling.sy = 0.01
        play.spring(sling, SX to 1.0, SY to 1.0, k = 60.0, c = 9.0)
        band.outline("M-22 4L0 4L22 4")
        sound.tone(300.0, 0.6, to = 1300.0, wave = PlayWave.TRIANGLE, vol = 0.09)
    }

    private fun song() = listOf(Triple(180.0, 320.0, 0.0), Triple(320.0, 210.0, 0.8), Triple(240.0, 420.0, 1.5)).forEach { (from, to, at) ->
        sound.tone(from, 1.0, to = to, vol = 0.13, delay = at, attack = 0.25, vibrato = 5.0)
    }

    private fun join(i: Int, f: Double, star: Toy) {
        if (awake) return
        lit += i
        sound.tone(f, 1.1, wave = PlayWave.TRIANGLE, vol = 0.1)
        play.wobble(star, A to 400.0, SX to 6.0, SY to 6.0, k = 90.0, c = 5.0)
        play.fill(star.part("sp"), "#ffe08a")
        LINKS.forEachIndexed { k, (a, b) -> if (a in lit && b in lit) play.part("link$k").opacity = 0.9f }
        if (lit.size < stars.size) return
        awake = true
        play.say("The sky whale wakes", 1430.0, 620.0, size = 22.0, life = 2.4)
        play.after(0.7) {
            song()
            swims = play.t
            whale.locked = false
        }
        play.after(22.0) {
            awake = false
            lit.clear()
            stars.forEach { play.fill(it.part("sp"), "var(--dim)") }
            LINKS.indices.forEach { play.part("link$it").opacity = 0.14f }
        }
    }

    private fun swim(since: Double, t: Double, fluke: PlayNode) {
        val u = t - since
        whale.x = -220 + u * 100
        whale.y = 430 + sin(u * 0.8) * 90
        whale.a = cos(u * 0.8) * 9
        fluke.turnTo(sin(u * 2.4) * 14, -110.0, 4.0)
        if (whale.x <= 1900) return
        swims = null
        whale.x = -300.0
        whale.locked = true
    }

    private fun beep(words: String) {
        sound.tune(660.0, 880.0, gap = 0.1, seconds = 0.1, wave = PlayWave.SQUARE, vol = 0.05)
        play.say(words, ship.x, ship.y - 50, size = 17.0)
    }

    private fun follow() {
        val start = play.t
        pilot = start
        ship.vx = 0.0
        ship.vy = 0.0
        beep("Follow you? Aye!")
        play.after(40.0) { if (pilot == start) park() }
    }

    private fun park() {
        pilot = null
        beep("Parking.")
        play.hop(ship, ship.home.x, ship.home.y, 100.0, 1.2) {
            ship.a = 0.0
            ship.sx = 1.0
        }
    }

    private fun steer(dt: Double, t: Double) {
        if (ship.moving) return
        val at = play.pointer
        if (pilot == null) {
            ship.y = ship.home.y + sin(t * 1.6) * 4
            return
        }
        if (at == null) return
        val dx = at.x - ship.x
        val dy = at.y - ship.y
        if (hypot(dx, dy) > 70) {
            ship.vx += dx * 5 * dt
            ship.vy += dy * 5 * dt
        }
        ship.vx *= 1 - 2.2 * dt
        ship.vy *= 1 - 2.2 * dt
        ship.x += ship.vx * dt
        ship.y += ship.vy * dt
        if (abs(ship.vx) > 20) ship.sx = sign(ship.vx)
        ship.a = (ship.vy * 0.05).coerceIn(-28.0, 28.0) * ship.sx
        if (play.chance(dt * 24)) {
            play.fly("●", ship.x - 48 * ship.sx, ship.y + 4, size = play.rnd(5.0, 11.0), color = "#ffb35c", vx = -ship.vx * 0.2, vy = 0.0, life = 0.6)
        }
        rocks.filter { !it.toy.locked && hypot(it.toy.x - ship.x, it.toy.y - ship.y) < 48 }.forEach(::smash)
    }

    private fun away(rock: Rock, seconds: Double) {
        rock.until = play.t + seconds
        rock.toy.locked = true
        rock.toy.x = -100.0
    }

    private fun smash(rock: Rock) {
        sound.noise(0.4, 300.0, vol = 0.25)
        play.burst(
            rock.toy.x, rock.toy.y, n = 16, signs = listOf("▲", "●", "◆"), colors = listOf("#8a7f9e", "#6d6383", "#ffe08a"), gravity = 60.0, up = 0.0,
        )
        away(rock, play.rnd(3.0, 7.0))
    }

    private fun drift(rock: Rock, dt: Double, t: Double) {
        val toy = rock.toy
        if (toy.locked) {
            if (t < rock.until) return
            toy.locked = false
            toy.x = 1640.0
            toy.y = play.rnd(110.0, 560.0)
            rock.dx = -play.rnd(34.0, 70.0)
            rock.dy = play.rnd(-8.0, 6.0)
        }
        toy.x += rock.dx * dt
        toy.y += rock.dy * dt
        toy.a += rock.spin * dt
        if (toy.x < -40) away(rock, 2.0)
    }

    private companion object {
        val NOTES = listOf(523.0, 587.0, 659.0, 784.0, 880.0, 1047.0, 1175.0)

        /** Which stars the lines of the whale join. */
        val LINKS = listOf(0 to 1, 1 to 2, 2 to 3, 3 to 4, 4 to 5, 2 to 6)
    }
}
