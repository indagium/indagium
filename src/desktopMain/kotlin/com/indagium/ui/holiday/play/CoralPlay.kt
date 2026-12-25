// The bells' notes, the currents and the places are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/** A reef: jellyfish that ring like bells, pearls to bring to the chest, a harp an otter sings back, a pufferfish and a shoal that follows you. */
@Suppress("TooManyFunctions")
internal class CoralPlay(private val play: PlayEngine) {
    private class Clam(val toy: Toy, val pearl: Toy) {
        var open = false
    }

    private val sound = play.sound
    private var kept = 0

    /** The toys are out in front, so a pointer that brushes past a bell may ring it aloud. */
    private var playing = false
    private var was: ToyPoint? = null
    private val rung = HashMap<Toy, Double>()
    private val bells = listOf(72, 76, 79, 84).mapIndexed { i, key ->
        key to play.toy("j$i", "Jellyfish bell") {
            drag = ToyDrag.FREE
            springy = true
            press = { ring(this, key, aloud = true) }
        }
    }
    private var air = 0.0
    private var blowing = 0.0
    private val puff = play.toy("puff", "Pufferfish: hold it") {
        drag = ToyDrag.FREE
        press = { blowing = play.t + 8 }
        tap = { deflate(this) }
        drop = {
            deflate(this)
            play.home(this, 0.8)
        }
    }
    private val strings = play.art.parts("hs")
    private var string = -1
    private var phrase = mutableListOf<Int>()
    private var answer: () -> Unit = {}
    private val mouth = play.part("sing")
    private val singer = play.part("oth")

    init {
        repeat(3) { i ->
            lateinit var clam: Clam
            val pearl = pearl(i)
            clam = Clam(play.toy("clam$i", "Clam") { tap = { open(clam, i) } }, pearl)
        }
        play.onPlay = { playing = it }
        play.score("0 of 5", "pearls collected")
        play.toy("harp", "Harp: draw along the strings") {
            drag = ToyDrag.OWN
            press = { at ->
                string = -1
                strum(at)
            }
            move = ::strum
        }
        play.toy("otter", "The singing sea otter") {
            tap = {
                phrase = mutableListOf()
                listOf(0, 2, 3, 5, 3).forEachIndexed { n, k -> play.after(n * 0.2) { pluck(k) } }
                play.say("La la laaa", 1480.0, 700.0, size = 20.0)
            }
        }
        play.toy("chest", "Treasure chest") {
            tap = {
                play.wobble(this, SY to -2.0)
                play.thud(1200.0)
                bubbles(x, y - 40)
            }
        }
        val turtle = play.toy("turtle", "Turtle") {
            drag = ToyDrag.ACROSS
            tap = {
                play.say("Mind the current, dear", x.coerceIn(150.0, 1400.0), 54.0, size = 16.0)
                sound.tone(220.0, 0.4, to = 180.0, vol = 0.1)
            }
        }
        play.tick { dt, _ -> if (!turtle.held) turtle.x = if (turtle.x > 1560) 60.0 else turtle.x + 12 * dt }
        live()
    }

    private fun bubbles(x: Double, y: Double, n: Int = 5) = play.series(n, 0.06) {
        play.fly("○", x + play.rnd(-10.0, 10.0), y, size = play.rnd(8.0, 18.0), vx = play.rnd(-14.0, 14.0), vy = play.rnd(-90.0, -40.0), life = 1.6)
    }

    private fun bell(key: Int, vol: Double = 0.13) {
        sound.tone(note(key), 1.4, vol = vol)
        sound.tone(note(key) * 2.76, 0.5, vol = vol * 0.25)
    }

    private fun ring(jelly: Toy, key: Int, aloud: Boolean) {
        if (play.t - (rung[jelly] ?: -9.0) < 0.25) return
        rung[jelly] = play.t
        if (aloud) bell(key)
        play.wobble(jelly, SY to -3.4, SX to 2.4, k = 160.0, c = 5.0)
        if (aloud) bubbles(jelly.x, jelly.y - 26, 3)
    }

    private fun deflate(fish: Toy) {
        blowing = 0.0
        if (air <= 0.3) return
        sound.noise(0.4 * air, 900.0, vol = 0.12)
        bubbles(fish.x + 30, fish.y, 8)
        play.say(if (air > 0.9) "PFFFFT!" else "pfft", fish.x + 50, fish.y - 40, size = 14 + air * 14)
    }

    // ---- The harp and the singer ---------------------------------------------------------------------------------------------------------------

    private fun strum(at: ToyPoint) {
        val i = floor((at.x - 1397) / 7).toInt().coerceIn(0, 5)
        if (i == string) return
        string = i
        pluck(i)
        phrase += i
        if (phrase.size > 8) phrase.removeAt(0)
        answer()
        answer = play.after(1.1, ::singBack)
    }

    private fun pluck(i: Int) {
        sound.pluck(note(STRINGS[i]), vol = 0.2, soft = 0.8)
        play.stroke(strings[i], "#ffd23f")
        play.after(0.2) { play.stroke(strings[i], "#d8fff4") }
        play.fly("♪", 1410.0 + i * 8, 740.0, size = 18.0, vx = play.rnd(-20.0, 20.0), vy = -50.0)
    }

    private fun singBack() {
        val song = phrase
        phrase = mutableListOf()
        song.forEachIndexed { n, k ->
            play.after(n * 0.24) {
                val f = note(STRINGS[k])
                sound.tone(f * 0.98, 0.34, to = f, wave = PlayWave.TRIANGLE, vol = 0.12, vibrato = 7.0, attack = 0.05)
                mouth.outline("M-4 -99a5 5.5 0 1 0 10 0a5 5.5 0 1 0 -10 0")
                singer.turnTo(if (n % 2 == 1) 7.0 else -7.0, 0.0, -92.0)
                play.fly("♫", 1520.0, 740.0, size = 20.0, vx = play.rnd(-30.0, 10.0), color = "two")
            }
        }
        play.after(song.size * 0.24 + 0.3) {
            mouth.outline("M-4 -98q5 4 10 0")
            singer.turnTo(0.0)
        }
    }

    // ---- Clams, pearls and the chest -----------------------------------------------------------------------------------------------------------

    private fun pearl(i: Int) = play.toy("pearl$i", "Pearl: drag it to the chest") {
        drag = ToyDrag.FREE
        phys = true
        r = 8.0
        bounce = 0.4
        gs = 0.22
        air = 0.9
        locked = true
        grab = { bell(88, 0.05) }
        step = { if (abs(x - CHEST) < 46 && y > 822) store(this) }
        drop = {
            if (abs(x - CHEST) < 60 && y > 760) play.hop(this, CHEST, 846.0, 20.0, 0.25) { store(this) } else play.aim(this, CHEST, 840.0)
        }
        rest = { takeBack(this, 20.0) }
    }

    /** A pearl nobody wants goes back to its clam after [seconds]. */
    private fun takeBack(pearl: Toy, seconds: Double) {
        val id = ++pearl.restId
        play.after(seconds) { if (pearl.restId == id && !pearl.moving) hide(pearl) }
    }

    private fun hide(pearl: Toy) {
        pearl.restId++
        pearl.asleep = true
        pearl.locked = true
        pearl.x = pearl.home.x
        pearl.y = pearl.home.y
    }

    private fun open(clam: Clam, i: Int) {
        if (clam.open) return
        clam.open = true
        bell(64 + i * 3, 0.1)
        val lid = clam.toy.part("lid")
        play.tween(0.35) { u -> lid.turnTo(-46 * play.ease(u), -24.0, 0.0) }
        bubbles(clam.toy.x, clam.toy.y - 20)
        val pearl = clam.pearl
        if (pearl.locked) {
            pearl.locked = false
            pearl.x = clam.toy.x
            pearl.y = clam.toy.y - 10
        }
        play.after(9.0) {
            if (!pearl.moving && hypot(pearl.x - clam.toy.x, pearl.y - clam.toy.y + 10) < 30) hide(pearl)
            play.tween(0.3, {
                clam.open = false
                play.thud(700.0)
            }) { u -> lid.turnTo(-46 * (1 - u), -24.0, 0.0) }
        }
    }

    private fun store(pearl: Toy) {
        if (pearl.locked) return
        hide(pearl)
        val shown = play.art.parts("kept")
        shown[kept % 5].opacity = 1f
        kept++
        bell(79 + kept % 5, 0.12)
        play.burst(CHEST, 830.0, n = 10, signs = listOf("✦", "○"))
        if (kept % 5 != 0) {
            play.score("${kept % 5} of 5", "pearls collected")
            return
        }
        play.score("5 of 5", "the crown jewels are safe")
        listOf(72, 76, 79, 84, 88).forEachIndexed { i, key -> play.after(i * 0.1) { bell(key) } }
        play.say("Treasure!", 220.0, 780.0, size = 30.0)
        play.after(4.0) {
            shown.forEach { it.opacity = 0f }
            play.score("0 of 5", "pearls collected")
        }
    }

    // ---- The shoal, the weeds and the drift --------------------------------------------------------------------------------------------------

    private fun live() {
        val fish = List(9) { play.toy("fish$it").apply { vx = 20.0 } }
        val weeds = play.art.parts("weed")
        val threads = play.art.parts("tent")
        val spikes = play.part("spk")
        play.tick { dt, t ->
            shoal(fish, dt, t)
            weeds.forEachIndexed { i, weed -> sway(weed, sin(t * 0.9 + i) * 14) }
            threads.forEachIndexed { i, thread -> thread.matrix = affine(1.0, 0.0, tan(Math.toRadians(sin(t * 1.5 + i) * 9)), 1.0, 0.0, 0.0) }
            brush(t)
            val hold = blowing > t
            air += ((if (hold) 1.2 else 0.0) - air) * dt * if (hold) 0.9 else 5.0
            puff.sx = 1 + air * 1.1
            puff.sy = puff.sx
            if (!puff.moving) puff.y = puff.home.y + sin(t) * 7
            spikes.scaleTo(0.86 + air * 0.3, 0.86 + air * 0.3)
        }
    }

    private fun shoal(fish: List<Toy>, dt: Double, t: Double) {
        val at = play.pointer?.takeIf { (it.x > 1240 && it.y > 600) || (it.x < 320 && it.y > 470) }
        val goalX = at?.x ?: (1420 + sin(t * 0.4) * 110)
        val goalY = at?.y ?: (690 + sin(t * 0.7) * 34)
        fish.forEachIndexed { i, one ->
            val dx = goalX + cos(i * 2.4 + t * 0.5) * 42 - one.x
            val dy = goalY + sin(i * 1.9 + t * 0.7) * 26 - one.y
            one.vx += ((dx * 1.4).coerceIn(-190.0, 190.0) - one.vx) * dt * 1.8
            one.vy += ((dy * 1.4).coerceIn(-120.0, 120.0) - one.vy) * dt * 1.8
            one.x += one.vx * dt
            one.y += one.vy * dt
            if (abs(one.vx) > 6) one.sx = if (one.vx > 0) 1.0 else -1.0
            one.a = (one.vy * 0.2).coerceIn(-24.0, 24.0) * one.sx
        }
    }

    private fun sway(weed: PlayNode, by: Double) {
        fun at(name: String) = weed.attrs.getValue(name).toDouble()
        val h = at("data-h")
        weed.outline("M${at("data-x")} ${at("data-y")}q${-by} ${-h / 3} ${by * 0.6} ${-h * 0.6}t${by * 1.2} ${-h * 0.4}")
    }

    // A pointer that sweeps through the jellyfish rings them, too.
    private fun brush(t: Double) {
        val at = play.pointer
        val before = was
        val moves = at != null && before != null && hypot(at.x - before.x, at.y - before.y) > 2
        bells.forEachIndexed { i, (key, jelly) ->
            if (!jelly.moving) jelly.y = jelly.home.y + sin(t * 0.8 + i * 1.4) * 9
            if (moves && !jelly.held && hypot(at.x - jelly.x, at.y - jelly.y) < 30) ring(jelly, key, aloud = playing)
        }
        was = at
    }

    private companion object {
        /** The middle of the chest. */
        const val CHEST = 206.0
        val STRINGS = listOf(72, 74, 76, 79, 81, 84)
    }
}
