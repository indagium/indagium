// The wood's places, sounds and speeds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import com.indagium.ui.holiday.play.ToyValue.Y
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** A wood by night: marks all over the window glow only in the light of the lantern, a trail map keeps them, and all eight bring somebody out. */
internal class LanternPlay(private val play: PlayEngine) {
    private class Mark(val words: String, val x: Double, val y: Double, val node: PlayNode)

    private class Firefly(val node: PlayNode, val phase: Double, var x: Double, var y: Double) {
        var vx = 0.0
        var vy = 0.0
    }

    private val sound = play.sound
    private val marks = listOf(
        Triple("a paw with seven toes", 420.0, 160.0), Triple("a moth with a moon on it", 1040.0, 118.0), Triple("a door knob, no door", 760.0, 330.0),
        Triple("a staircase going down", 1130.0, 440.0), Triple("a fish on a tree", 470.0, 620.0), Triple("an antler that hums", 900.0, 760.0),
        Triple("a clock with 13 hours", 1420.0, 250.0), Triple("a spiral of pebbles", 1380.0, 470.0),
    ).mapIndexed { i, (words, x, y) -> Mark(words, x, y, play.part("mark$i")) }
    private val found = LinkedHashSet<Int>()
    private var page: Int? = null
    private var party = false
    private var waving = 0.0
    private var near = false
    private var before = 0.0
    private val lamp = play.toy("lamp", "Lantern: drag it over the log") {
        drag = ToyDrag.FREE
        tap = {
            play.wobble(this, A to 140.0, k = 120.0, c = 4.0)
            sound.noise(0.1, 1800.0, vol = 0.08)
        }
        grab = { before = x }
        move = {
            a = ((x - before) * 2).coerceIn(-24.0, 24.0)
            before = x
        }
        drop = {
            play.spring(this, A to 0.0, k = 120.0, c = 6.0)
            play.homeLater(this, 16.0, 1.1)
        }
    }
    private val book: Toy = play.toy("book", "Trail map: read what you found") {
        drag = ToyDrag.FREE
        springy = true
        tap = { turnPage() }
    }
    private val moss = play.walker("moss", "Something mossy", PlayWalkerRules(walk = 70.0, stride = 60.0, bounce = 5.0, think = { it.stay("sit", 3.0) })) {
        tap = {
            play.wobble(this, SY to -2.4, k = 200.0, c = 6.0)
            listOf(180.0, 220.0, 170.0, 240.0).forEachIndexed { i, f ->
                sound.tone(f, 0.14, to = f * 1.3, wave = PlayWave.TRIANGLE, vol = 0.12, delay = i * 0.13)
            }
            play.fly("♥", x, y - 150, size = 20.0, color = "#ff8a8a")
        }
    }
    private var freed = false
    private val fireflies = play.art.parts("ff").mapIndexed { i, node ->
        Firefly(node, i * 1.7, JAR_X + play.rnd(-12.0, 12.0), JAR_Y + play.rnd(-14.0, 14.0))
    }
    private var windowLit = true

    init {
        play.score("0 of 8", "glow marks found")
        play.toy("bush", "Bush") {
            tap = {
                play.wobble(this, A to 50.0, k = 240.0, c = 7.0)
                sound.noise(0.3, 3000.0, vol = 0.12)
                if (!party) {
                    play.spring(moss.toy, Y to 850.0, k = 200.0, c = 9.0)
                    play.after(1.4) { play.spring(moss.toy, Y to 900.0) }
                }
            }
        }
        val lid = play.part("jlid")
        play.toy("jar", "Firefly jar") {
            tap = {
                freed = !freed
                play.wobble(this, SY to -2.0)
                sound.tone(if (freed) 1200.0 else 800.0, 0.1, vol = 0.06)
                lid.matrix = if (freed) transformOf("translate(34 52) rotate(20)") else transformOf("")
            }
        }
        listOf(262.0, 330.0, 392.0, 494.0).forEachIndexed { i, f -> play.toy("mush$i", "Mushroom") { tap = { sing(this, f) } } }
        play.toy("tower", "Lookout tower") { tap = { callTower() } }
        play.toy("pineL", "Pine") { tap = { shakePine() } }
        val head = play.part("owlhead")
        play.toy("owl", "Owl") {
            tap = {
                play.tween(1.1) { u -> head.scaleTo(cos(play.ease(u) * 2 * PI), 1.0) }
                listOf(0.0 to 392.0, 0.22 to 392.0, 0.42 to 330.0).forEach { (at, f) ->
                    sound.tone(f, if (at > 0.4) 0.5 else 0.16, vol = 0.1, delay = at, attack = 0.04)
                }
            }
        }
        light()
    }

    private fun light() {
        val halo = play.part("halo")
        val flame = play.part("lflame")
        val arm = play.part("wave")
        play.inFront(halo) { lamp.front }
        marks.forEach { mark -> play.inFront(mark.node) { lamp.front } }
        play.tick { dt, t ->
            halo.shiftTo(lamp.x, lamp.y + 6)
            halo.circle(0.0, 0.0, 150 + sin(t * 7) * 3 + sin(t * 3.1) * 4)
            flame.scaleTo(1.0, 1 + sin(t * 9) * 0.08)
            marks.forEachIndexed { i, mark ->
                val d = hypot(mark.x - lamp.x, mark.y - lamp.y)
                mark.node.opacity = max((1.25 - d / 130).coerceIn(0.0, 1.0), if (i in found) 0.3 else 0.0).toFloat()
                if (i !in found && d < 62) find(i)
            }
            fireflies.forEach { drift(it, dt, t) }
            peek()
            arm.turnTo(if (waving > t) -120 + sin(t * 9) * 22 else 0.0, 40.0, -92.0)
        }
    }

    private fun find(i: Int) {
        found += i
        play.part("slot$i").opacity = 1f
        play.score("${found.size} of 8", "glow marks found")
        val high = 1 + found.size * 0.03
        sound.tune(523 * high, 659 * high, 880 * high, gap = 0.09, seconds = 0.5, vol = 0.07)
        val mark = marks[i]
        play.fly(mark.words, mark.x, mark.y - 36, size = 17.0, bold = true, color = "#4fe0a8", vy = -16.0, life = 2.6)
        play.wobble(book, A to 60.0)
        if (found.size == marks.size) play.after(1.6, ::reveal)
    }

    private fun turnPage() {
        sound.noise(0.16, 3200.0, vol = 0.12)
        play.wobble(book, SX to -3.0)
        val next = ((page ?: -1) + 1).takeIf { it < found.size }
        page = next
        play.part("slots").opacity = if (next == null) 1f else 0f
        val words = next?.let { marks[found.elementAt(it)].words.split(' ') }.orEmpty()
        val half = (words.size + 1) / 2
        play.part("btitle").write(if (next == null) "TRAIL MAP" else "NO. ${found.elementAt(next) + 1}")
        play.part("b1").write(words.take(half).joinToString(" "))
        play.part("b2").write(words.drop(half).joinToString(" "))
    }

    // The one behind the bush comes out, waves and hums, and goes back.
    private fun reveal() {
        party = true
        play.say("All eight!", 800.0, 130.0, size = 40.0)
        play.score("8 of 8", "Mossback says hello")
        moss.toy.y = 900.0
        moss.go(1345.0, 120.0) {
            moss.stay("sit", 6.0) {
                moss.go(moss.toy.home.x, 90.0) {
                    moss.face(1.0)
                    party = false
                    moss.stay("sit", 2.0)
                }
            }
            waving = play.t + 6
            val tune = listOf(392.0, 440.0, 523.0, 587.0, 523.0, 440.0, 392.0, 523.0)
            play.series(tune.size, 0.32) { i ->
                sound.tone(tune[i], 0.3, wave = PlayWave.TRIANGLE, vol = 0.1)
                play.fly("♪", moss.x + play.rnd(-50.0, 50.0), moss.y - 150, size = 20.0)
            }
        }
    }

    // It ducks when somebody comes close and looks where the pointer is.
    private fun peek() {
        if (party || moss.busy) return
        val at = play.pointer
        val close = at != null && hypot(at.x - 1486, at.y - 780) < 170
        if (close != near) {
            near = close
            play.spring(moss.toy, Y to (if (close) 968.0 else 900.0), k = if (close) 240.0 else 50.0, c = if (close) 20.0 else 12.0)
        }
        if (at != null) moss.face(at.x - 1486)
    }

    private fun drift(fly: Firefly, dt: Double, t: Double) {
        val k = fly.phase
        val goalX = if (freed) (play.pointer?.x ?: 200.0) + sin(t * 0.9 + k) * 70 + sin(t * 2.3 + k * 3) * 22 else JAR_X + sin(t * 1.3 + k) * 11
        val goalY = if (freed) (play.pointer?.y ?: 640.0) + cos(t * 1.1 + k * 2) * 54 else JAR_Y + 4 + cos(t * 1.7 + k) * 16
        val pull = if (freed) 3.2 else 9.0
        fly.vx += ((goalX - fly.x) * pull - fly.vx * 3) * dt
        fly.vy += ((goalY - fly.y) * pull - fly.vy * 3) * dt
        fly.x += fly.vx * dt
        fly.y += fly.vy * dt
        fly.node.shiftTo(fly.x, fly.y)
        fly.node.opacity = (0.55 + 0.45 * sin(t * 3 + k * 2)).toFloat()
    }

    private fun sing(mushroom: Toy, f: Double) {
        play.wobble(mushroom, SY to -5.0, SX to 3.0, k = 260.0, c = 7.0)
        sound.tone(f, 0.9, wave = PlayWave.TRIANGLE, vol = 0.12)
        sound.tone(f * 2.01, 0.6, vol = 0.05)
        repeat(6) {
            play.fly(
                "●", mushroom.x + play.rnd(-12.0, 12.0), mushroom.y - 40, size = 6.0, color = "#fff3b0", vx = play.rnd(-14.0, 14.0),
                vy = play.rnd(-60.0, -25.0), life = 1.6,
            )
        }
    }

    private fun callTower() {
        windowLit = !windowLit
        play.fill(play.part("twin"), if (windowLit) "#f4b04f" else "#24352f")
        sound.noise(0.35, 2200.0, vol = 0.07)
        sound.tune(900.0, 700.0, 1100.0, gap = 0.1, seconds = 0.07, wave = PlayWave.SQUARE, vol = 0.03, delay = 0.1)
        if (windowLit) play.fly("is anybody there?", 168.0, 550.0, size = 14.0, bold = true, vy = -14.0, life = 2.0)
    }

    private fun shakePine() {
        sound.noise(0.4, 3400.0, vol = 0.1)
        repeat(5) {
            play.fly(
                "♦", 48 + play.rnd(-40.0, 40.0), 700 + play.rnd(-60.0, 60.0), size = 9.0, color = "#28655a", vy = 20.0, gravity = 160.0, va = 200.0,
                life = 1.3,
            )
        }
        play.after(0.3) {
            listOf(38.0, 58.0).forEach { play.fly("●", it, 750.0, size = 10.0, color = "#ffe08a", vy = 0.0, life = 1.4) }
            sound.tone(140.0, 0.4, to = 110.0, vol = 0.08)
        }
    }

    private companion object {
        const val JAR_X = 238.0
        const val JAR_Y = 862.0
    }
}
