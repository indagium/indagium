// The bow's strength, the sounds and places are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import com.indagium.ui.holiday.play.ToyValue.X
import com.indagium.ui.holiday.play.ToyValue.Y
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A castle, a road and a dragon who only wants to sleep: a bow and its target, a sword in a stone, and a knight on a snail. */
@Suppress("TooManyFunctions")
internal class LegendPlay(private val play: PlayEngine) {
    private class Arrow(val toy: Toy) {
        var flying = false

        /** Counts its shots, so that only the last one is cleared away. */
        var shot = 0
    }

    private val sound = play.sound
    private var hits = 0
    private var next = 0
    private val arrows = List(5) { i -> Arrow(play.toy("arrow$i") { flies = true }) }
    private val string = play.part("string")
    private val nock = play.part("nock")
    private var pull = 0.0
    private val bow = play.toy("bow", "Bow: pull back and let go") {
        drag = ToyDrag.OWN
        tap = {
            pull = 62.0
            a = -9.0
            shoot()
        }
        grab = { sound.noise(0.25, 700.0, vol = 0.06) }
        move = { p ->
            val dx = x - p.x
            val dy = y - p.y
            pull = (hypot(dx, dy) * 0.7).coerceIn(0.0, 78.0)
            a = Math.toDegrees(atan2(dy, max(dx, 12.0))).coerceIn(-60.0, 50.0)
            draw(pull)
        }
        drop = { shoot() }
    }
    private val target = play.toy("target", "Target") {
        tap = {
            play.wobble(this, A to 90.0, k = 200.0, c = 5.0)
            play.thud(500.0)
        }
    }
    private var tries = 0
    private var freed = false
    private val sword = play.toy("sword", "Sword in the stone: pull it up") {
        drag = ToyDrag.OWN
        tap = {
            play.wobble(this, A to 50.0, k = 400.0, c = 8.0)
            sound.tone(1900.0, 0.2, vol = 0.05)
            play.say("Pull me up", 250.0, 740.0, size = 16.0)
        }
        move = ::heave
        drop = { letGo() }
    }
    private var awake = 0.0
    private val shut = play.part("dshut")
    private val open = play.part("dopen")
    private val head = play.part("dhead")
    private val dragon = play.toy("dragon", "Dragon") { tap = { if (awake <= play.t) wake(this) } }
    private var burning = 0.0
    private var purred = 0.0
    private var hurry = 0.0
    private var course = 1.0
    private val snail = play.toy("snail", "Snail knight") {
        wanders = true
        tap = {
            hurry = play.t + 3
            horn(523.0, 659.0, seconds = 0.16)
            play.say(play.pick(listOf("Onward!", "Tally ho!", "For the logs!")), x, 790.0, size = 18.0)
        }
    }
    private var unrolled = false

    init {
        play.score("0", "on target")
        play.inFront(play.part("flames")) { burning }
        play.toy("stone", "Stone") {
            tap = {
                play.wobble(this, SY to -1.0)
                play.thud(600.0)
            }
        }
        play.toy("coin", "Coin: toss it to the dragon") {
            phys = true
            drag = ToyDrag.FREE
            r = 11.0
            bounce = 0.55
            fric = 1.0
            comeback = 4.0
            tap = {
                play.wobble(this, SX to 8.0)
                sound.tone(2100.0, 0.3, wave = PlayWave.TRIANGLE, vol = 0.08)
            }
            bump = { _, v -> if (v > 120) sound.tone(play.rnd(1900.0, 2300.0), 0.18, wave = PlayWave.TRIANGLE, vol = 0.07) }
            step = { if (x > 1400 && y > 790 && play.t > purred) purr() }
        }
        val sheet = play.part("sheet")
        play.toy("scroll", "Map") {
            tap = {
                unrolled = !unrolled
                val down = unrolled
                sound.noise(0.4, 2800.0, vol = 0.1)
                play.tween(0.4) { u -> sheet.scaleTo(1.0, if (down) 0.12 + 0.88 * play.ease(u) else 1 - 0.88 * play.ease(u)) }
            }
        }
        val flags = listOf("flagA" to listOf(392.0, 523.0), "flagB" to listOf(330.0, 440.0)).map { (name, call) ->
            play.toy(name, "Flag") {
                tap = {
                    play.wobble(this, A to 120.0, k = 200.0, c = 5.0)
                    horn(call[0], call[1], seconds = 0.22)
                }
            }
        }
        val eagle = play.toy("eagle", "Eagle") {
            tap = {
                sound.tone(2300.0, 0.5, to = 1500.0, wave = PlayWave.SAW, vol = 0.05, cut = 3000.0)
                play.wobble(this, A to 300.0, k = 100.0, c = 5.0)
            }
        }
        live(flags.map { it.part("cloth") }, eagle)
    }

    private fun live(flags: List<PlayNode>, eagle: Toy) {
        val wings = play.part("eg")
        val wing = play.part("wing")
        play.tick { dt, t ->
            arrows.filter { it.flying }.forEach { fly(it, dt) }
            crawl(dt, t)
            flags.forEachIndexed { i, cloth ->
                val u = t * 4 + i
                cloth.outline("M0 -46Q14 ${-50 + sin(u) * 5} 40 ${-38 + sin(u + 1.4) * 4}Q16 ${-28 + sin(u) * 4} 0 -22Z")
            }
            wings.scaleTo(1.0, 0.7 + 0.5 * sin(t * 4))
            eagle.x = 420 + cos(t * 0.16) * 300
            eagle.y = 13 + sin(t * 0.7) * 4
            wing.turnTo(if (awake < t) sin(t * 1.2) * 2 else sin(t * 7) * 12, 18.0, -50.0)
            if (awake < t && play.chance(dt * 0.5)) {
                play.quietly { play.fly("●", 1394.0, 852.0, size = 9.0, color = "dim", vx = -8.0, vy = -26.0, life = 1.6, grow = 1.0) }
            }
        }
    }

    private fun horn(vararg notes: Double, seconds: Double) = notes.forEachIndexed { i, f ->
        sound.tone(f, seconds, wave = PlayWave.SAW, vol = 0.09, cut = 900.0, delay = i * seconds * 0.8, attack = 0.03)
        sound.tone(f / 2, seconds, wave = PlayWave.SAW, vol = 0.06, cut = 500.0, delay = i * seconds * 0.8, attack = 0.03)
    }

    private fun draw(by: Double) {
        string.outline("M-8 -72L${-8 - by} 0L-8 72")
        nock.shiftTo(-by, 0.0)
    }

    private fun shoot() {
        val v = 500 + pull * 17
        val strong = pull >= 14
        pull = 0.0
        draw(0.0)
        if (!strong) return
        val r = Math.toRadians(bow.a)
        val arrow = arrows[next++ % arrows.size]
        arrow.shot++
        arrow.flying = true
        arrow.toy.run {
            x = bow.x + cos(r) * 60
            y = bow.y + sin(r) * 60
            a = bow.a
            vx = cos(r) * v
            vy = sin(r) * v
            speed = v
        }
        steady(arrow.toy)
        nock.visible = false
        play.after(0.5) { nock.visible = true }
        sound.pluck(140.0, vol = 0.25, seconds = 0.4)
        sound.noise(0.25, 2400.0, vol = 0.09)
        play.spring(bow, A to 0.0, k = 90.0, c = 9.0)
    }

    // A shot that would only just miss is helped half of the way.
    private fun steady(arrow: Toy) {
        val time = (target.home.x - 16 - arrow.x) / arrow.vx
        if (time < 0) return
        val off = arrow.y + arrow.vy * time + ARROW_FALL / 2 * time * time - target.home.y
        if (abs(off) < 160) arrow.vy -= off * 0.6 / time
    }

    private fun fly(arrow: Arrow, dt: Double) = arrow.toy.run {
        repeat(4) {
            if (!arrow.flying) return@repeat
            val h = dt / 4
            vy += ARROW_FALL * h
            x += vx * h
            y += vy * h
            a = Math.toDegrees(atan2(vy, vx))
            when {
                x > 1326 && x < 1364 && abs(y - target.home.y) < 44 -> stick(arrow, true)
                y > 890 -> stick(arrow, false)
                x > 1700 || x < -100 -> arrow.flying = false
            }
        }
    }

    private fun stick(arrow: Arrow, hit: Boolean) {
        val toy = arrow.toy
        arrow.flying = false
        toy.y = min(toy.y, 890.0)
        toy.vx = 0.0
        toy.vy = 0.0
        play.thud(800.0)
        sound.noise(0.08, 500.0, vol = 0.2)
        val a0 = toy.a
        play.tween(0.5) { u -> if (!arrow.flying) toy.a = a0 + sin(u * 40) * 6 * (1 - u) }
        if (hit) {
            val off = abs(toy.y - target.home.y)
            hits++
            play.score("$hits", "on target")
            play.wobble(target, A to 50.0, k = 260.0, c = 6.0)
            play.say(if (off < 9) "Bullseye!" else if (off < 22) "Fine shot!" else "Hit!", 1346.0, 690.0, size = if (off < 9) 34.0 else 24.0)
            if (off < 9) horn(392.0, 523.0, 659.0, 784.0, seconds = 0.2)
        }
        val shot = arrow.shot
        play.after(6.0) {
            if (arrow.shot != shot) return@after
            toy.x = toy.home.x
            toy.y = toy.home.y
        }
    }

    // Twice it only gives a little; the third pull frees it.
    private fun heave(to: ToyPoint) {
        if (freed) {
            sword.x = to.x
            sword.y = to.y
            return
        }
        val up = (780 - to.y).coerceIn(0.0, 260.0)
        val most = listOf(14.0, 34.0, 400.0)[tries]
        sword.y = 850 - if (up > most) most + (up - most) * 0.04 else up
        sword.x = 251 + if (up > most) play.rnd(-1.5, 1.5) else 0.0
        if (tries < 2 || up <= 100) return
        freed = true
        play.say("Worthy!", 260.0, 600.0, size = 42.0, life = 2.4)
        horn(392.0, 523.0, 659.0, 784.0, 1047.0, seconds = 0.26)
        play.burst(250.0, 780.0, n = 34, signs = listOf("✦", "★"), colors = listOf("#ffe08a", "#ffffff", "#e0a83c"), speed = 420.0)
    }

    private fun letGo() {
        if (freed) {
            sound.noise(0.3, 4200.0, vol = 0.12)
            play.after(5.0) { if (!sword.held && freed) sheathe() }
            return
        }
        play.spring(sword, X to 251.0, Y to 850.0, k = 300.0, c = 12.0)
        tries = min(2, tries + 1)
        play.say(if (tries == 1) "It moved!" else "Almost!", 250.0, 730.0, size = 18.0)
        sound.tone(500.0, 0.2, to = 300.0, wave = PlayWave.TRIANGLE, vol = 0.1)
    }

    private fun sheathe() {
        freed = false
        tries = 0
        play.hop(sword, 251.0, 760.0, 60.0, 0.6) {
            sword.a = 0.0
            play.tween(0.2, { play.thud(900.0) }) { u -> if (!sword.held) sword.y = 760 + 90 * u }
        }
    }

    private fun look(eyesOpen: Boolean) {
        shut.visible = !eyesOpen
        open.visible = eyesOpen
    }

    private fun wake(dragon: Toy) {
        awake = play.t + 4.5
        look(true)
        play.wobble(dragon, SY to -1.5, k = 160.0, c = 5.0)
        sound.tone(90.0, 0.8, to = 140.0, wave = PlayWave.SAW, vol = 0.15, cut = 500.0, vibrato = 9.0)
        play.tween(0.5, ::breatheFire) { u -> head.turnTo(14 * u, -40.0, -20.0) }
        play.after(4.4) { if (awake <= play.t + 0.2) look(false) }
    }

    private fun breatheFire() {
        sound.noise(1.6, 480.0, vol = 0.25, attack = 0.1)
        val tongues = play.art.parts("dfire")
        play.tween(1.7, {
            burning = 0.0
            tongues.forEach { it.opacity = 0f }
            play.tween(0.5) { u -> head.turnTo(14 * (1 - u), -40.0, -20.0) }
        }) { u ->
            val k = min(1.0, min(u * 5, (1 - u) * 4))
            burning = k
            tongues.forEachIndexed { q, tongue ->
                tongue.outline(flame(430 * k * listOf(1.0, 0.76, 0.48)[q], 58 * k * listOf(1.0, 0.62, 0.32)[q], play.t * 17, q))
                tongue.opacity = if (k > 0.02) 0.92f else 0f
            }
            if (play.chance(0.5)) {
                play.fly(
                    "●", 1396 - play.rnd(120.0, 430.0), 800.0, size = play.rnd(4.0, 9.0), color = "#ffb13c", vx = play.rnd(-120.0, 20.0),
                    vy = play.rnd(-120.0, -40.0), life = 0.8,
                )
            }
        }
        if (abs(snail.x - 1100) < 330) hurry = play.t + 3
    }

    // One tongue of the fire: [length] to the left of the dragon's mouth, [height] at its thickest.
    private fun flame(length: Double, height: Double, t: Double, q: Int): String {
        val over = StringBuilder("M1396 826")
        var under = ""
        for (i in 1..9) {
            val v = i / 9.0
            val w = height * sin(min(1.0, v * 1.25) * 1.9) * (1 - v * v * 0.55)
            val y = 826 - 34 * v * v
            val z = sin(t - v * 9 + q) * 9 * v
            val odd = i % 2 == 1
            over.append("L${1396 - length * v} ${y - w * 0.62 + z - (if (odd) 9 * v else 0.0)}")
            under = "L${1396 - length * v * (if (odd) 0.96 else 1.0)} ${y + w * 0.5 + z}$under"
        }
        return "${over}L${1396 - length * 1.12} ${786 + sin(t) * 10}${under}Z"
    }

    private fun purr() {
        purred = play.t + 3
        awake = play.t + 3
        look(true)
        repeat(9) { sound.tone(52.0, 0.13, wave = PlayWave.SAW, vol = 0.1, cut = 260.0, delay = it * 0.13) }
        play.series(3, 0.2) { play.fly("♥", 1430 + play.rnd(-20.0, 40.0), 800.0, size = 20.0, color = "#ff6b6b") }
        play.after(3.0) { look(false) }
    }

    private fun crawl(dt: Double, t: Double) {
        val fast = hurry > t
        snail.x += (if (fast) 190 else 13) * course * dt
        if (snail.x > 1230) course = -1.0
        if (snail.x < 330) course = 1.0
        snail.sx = course
        snail.sy = 1 + sin(t * (if (fast) 16 else 3)) * 0.02
        snail.a = if (fast) sin(t * 5 * PI) * 2 else 0.0
    }

    private companion object {
        const val ARROW_FALL = 520.0
    }
}
