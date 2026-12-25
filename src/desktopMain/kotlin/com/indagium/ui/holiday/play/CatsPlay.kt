// The cats' speeds, sounds and places are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import org.jetbrains.skia.ColorFilter
import org.jetbrains.skia.ColorMatrix
import kotlin.math.hypot

/** Three cats on a fence, a balcony and the ground: to pet, to carry, to send after a yarn ball, a dot of light or their dinner. */
internal class CatsPlay(private val play: PlayEngine) {
    private class Cat(val animal: PackAnimal, val off: Double, val pitch: Double)

    private val sound = play.sound
    private val pack = PlayPack(play.apply { boards += listOf(PlayLedge(6.0, 306.0, 702.0), PlayLedge(1276.0, 1530.0, 767.0)) })
    private var pets = 0
    private var dinner = 0.0
    private var yarnUntil = 0.0
    private var yarnHit = 0.0
    private var looked = 0.0
    private val dots = play.art.parts("dot")
    private var laser = false
    private val cats: List<Cat> = listOf(Triple("tabby", -26.0, 1.0), Triple("tux", 30.0, 0.8), Triple("calico", 62.0, 1.2)).map { (name, off, pitch) ->
        val rules = PackRules(tap = { pet(it, pitch) }, lift = { meow(1.2) })
        Cat(pack.animal(name, "${name.replaceFirstChar(Char::uppercase)} cat: click to pet, drag to pick up", rules), off, pitch)
    }
    private val yarn = play.toy("yarn", "Yarn ball") {
        phys = true
        drag = ToyDrag.FREE
        r = 17.0
        bounce = 0.5
        fric = 0.9
        tap = {
            play.launch(this, play.rnd(300.0, 900.0) * (if (x > 800) -1 else 1), -play.rnd(300.0, 700.0), 0.0)
            yarnUntil = play.t + 7
        }
        drop = { yarnUntil = play.t + 7 }
        bump = { _, v -> if (v > 250) play.thud(v * 0.5) }
    }
    private val popCat = play.part("popcat")
    private val lid = play.toy("lid", "Bin lid: someone is under it") {
        drag = ToyDrag.FREE
        tap = { peek() }
        drop = { play.hop(this, home.x, home.y, 60.0, 0.45) { clang() } }
    }
    private var peeking = false
    private val lit = mutableListOf(true, false)

    init {
        play.score("0", "pets so far")
        dots.forEach { dot -> play.inFront(dot) { if (laser) 1.0 else 0.0 } }
        play.toy("laser", "Laser pointer: switch it and move the pointer") { tap = { switchLaser() } }
        play.toy("bowl", "Fish bowl: call the cats") { tap = { callForDinner(this) } }
        play.toy("bin", "Bin") { tap = { peek() } }
        play.toy("plant", "Flower pot") { tap = { if (!hopping) breakPot(this) } }
        listOf(0, 1).forEach { i -> play.toy("win$i", "Window") { tap = { light(i, !lit[i]); sound.tone(600.0, 0.04, wave = PlayWave.SQUARE, vol = 0.04) } } }
        val prowl = PlayWalkerRules(walk = 26.0, stride = 26.0, from = 100.0, to = 1500.0)
        play.walker("roofcat", "Roof cat", prowl) { walker ->
            tap = {
                meow(1.4)
                walker.go(if (x < 800) 1400.0 else 110.0, 160.0)
            }
        }
        play.toy("moon", "Moon: a concert") { tap = { sing(this) } }
        play.tick { dt, _ -> watch(dt) }
        play.onScene { daylight(it) }
    }

    private fun meow(high: Double = 1.0) {
        val f = play.rnd(520.0, 700.0) * high
        sound.tone(f, 0.34, to = f * 1.5, wave = PlayWave.SAW, vol = 0.045, cut = 1800.0, attack = 0.04)
        sound.tone(f * 1.5, 0.3, to = f * 0.8, wave = PlayWave.SAW, vol = 0.04, cut = 1500.0, delay = 0.26, attack = 0.02)
    }

    private fun pet(cat: PackAnimal, pitch: Double) {
        pets++
        play.score("$pets", if (pets == 1) "pet, the cats approve" else "pets, the cats approve")
        cat.love()
        val asleep = cat.walker.pose == "sleep"
        if (asleep || play.chance(0.5)) {
            repeat(7) { sound.tone(46.0, 0.1, wave = PlayWave.SAW, vol = 0.07, cut = 220.0, delay = it * 0.1) }
            if (!asleep && !cat.walker.away) cat.walker.stay("sit", 2.5)
        } else {
            meow(pitch)
            if (!cat.walker.away) cat.walker.stay("sit", 2.0)
        }
    }

    private fun switchLaser() {
        laser = !laser
        sound.tone(if (laser) 1400.0 else 700.0, 0.06, wave = PlayWave.SQUARE, vol = 0.04)
        if (laser) return
        dots.forEach { it.opacity = 0f }
        cats.map { it.animal.walker }.filter { !it.away }.forEach { it.stay("sit", play.rnd(1.0, 3.0)) }
    }

    private fun watch(dt: Double) {
        val pointer = play.pointer?.takeIf { laser }
        if (laser) {
            dots.forEachIndexed { i, dot ->
                dot.opacity = if (pointer == null) 0f else if (i == 0) 1f else 0.3f
                pointer?.let { dot.shiftTo(it.x + play.rnd(-1.0, 1.0), it.y + 16) }
            }
        }
        looked += dt
        if (looked < 0.12) return
        looked = 0.0
        for (cat in cats) {
            val animal = cat.animal
            if (animal.walker.away) continue
            when {
                pointer != null -> animal.chase(pointer.x, pointer.y + 16, 330.0, cat.off)
                dinner > play.t -> animal.chase(1310.0, 880.0, 250.0, cat.off)
                yarnUntil > play.t -> playWithYarn(cat)
            }
        }
    }

    private fun playWithYarn(cat: Cat) {
        cat.animal.chase(yarn.x, yarn.y, 280.0, cat.off)
        if (hypot(cat.animal.x - yarn.x, cat.animal.y - 17 - yarn.y) >= 48 || yarn.held || play.t <= yarnHit) return
        yarnHit = play.t + 0.8
        play.launch(yarn, play.rnd(260.0, 620.0) * (if (play.chance(0.5)) -1 else 1), -play.rnd(150.0, 420.0), 0.0)
        play.thud(300.0)
    }

    private fun callForDinner(bowl: Toy) {
        play.wobble(bowl, A to 80.0, k = 260.0, c = 6.0)
        dinner = play.t + 6
        repeat(3) { sound.tone(1700.0, 0.1, vol = 0.06, delay = it * 0.18) }
        play.after(2.4) {
            play.series(8, 0.25) {
                sound.noise(0.05, 2400.0, vol = 0.07)
                play.fly(
                    "●", 1310 + play.rnd(-14.0, 14.0), 872.0, size = 6.0, color = "#8fb8d8", vx = play.rnd(-60.0, 60.0), vy = -90.0, gravity = 400.0,
                    life = 0.5,
                )
            }
            play.after(2.2) { cats.forEach { it.animal.love(2) } }
        }
    }

    private fun clang() {
        sound.tone(320.0, 0.5, wave = PlayWave.TRIANGLE, vol = 0.12)
        sound.tone(517.0, 0.4, wave = PlayWave.TRIANGLE, vol = 0.07)
        play.wobble(lid, A to 160.0, k = 400.0, c = 6.0)
    }

    private fun peek() {
        if (peeking) return
        peeking = true
        sound.tone(320.0, 0.4, wave = PlayWave.TRIANGLE, vol = 0.12)
        val up = { u: Double ->
            popCat.shiftTo(0.0, -34 * u)
            if (!lid.held) {
                lid.y = lid.home.y - 44 * u
                lid.a = 14 * u
            }
        }
        play.tween(0.25, {
            meow(1.3)
            play.after(1.6) {
                play.tween(0.2, {
                    peeking = false
                    sound.tone(300.0, 0.3, wave = PlayWave.TRIANGLE, vol = 0.1)
                }) { up(1 - it) }
            }
        }, up)
    }

    private fun breakPot(pot: Toy) {
        play.wobble(pot, A to 200.0, k = 90.0, c = 3.0)
        play.after(0.5) {
            play.hop(pot, pot.x + 6, 894.0, 10.0, 0.5) {
                sound.noise(0.25, 2600.0, vol = 0.2)
                play.burst(pot.x, 880.0, n = 12, colors = listOf("#c2571a", "#4c9a56", "#6b4629"))
                pot.sx = 0.001
                pot.sy = 0.001
                play.after(2.0) {
                    pot.x = pot.home.x
                    pot.y = pot.home.y
                    pot.a = 0.0
                    play.spring(pot, SX to 1.0, SY to 1.0, A to 0.0, k = 120.0, c = 9.0)
                }
            }
        }
    }

    private fun light(window: Int, on: Boolean) {
        lit[window] = on
        play.part("lit$window").opacity = if (on) 1f else 0f
        if (window == 1) play.part("shy").opacity = if (on) 1f else 0f
    }

    private fun sing(moon: Toy) {
        play.wobble(moon, SX to 3.0, SY to 3.0)
        play.series(cats.size, 0.4) { i ->
            val cat = cats[i]
            if (cat.animal.walker.away) return@series
            cat.animal.walker.stay("sit", 2.5)
            meow(cat.pitch * 0.8)
            play.fly("♪", cat.animal.x + 20 * cat.animal.walker.side, cat.animal.y - 74, size = 20.0)
        }
    }

    // The yard was drawn for the night; by day the same roofs and wall stand in the sun.
    private fun daylight(scene: Int) {
        val day = scene > 1
        play.part("roofs").tint = if (day) DAYLIGHT else null
        val tone = play.part("walltone")
        play.fill(tone, if (!day) "var(--panel2)" else if (scene == 2) "#d8a08a" else "#e0b48c")
        tone.opacity = if (day) 1f else 0.75f
        light(0, !day)
    }

    private companion object {
        val DAYLIGHT: ColorFilter = ColorFilter.makeMatrix(
            ColorMatrix(
                1.5f, 0.3f, 0.1f, 0f, 0.04f,
                0.2f, 1.4f, 0.2f, 0f, 0.03f,
                0.1f, 0.3f, 1.3f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
    }
}
