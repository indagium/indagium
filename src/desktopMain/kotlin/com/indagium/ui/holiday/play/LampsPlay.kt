// The smoke's shapes, the carpet's flight and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin

/** A night bazaar: a brass lamp to rub, a carpet that flies after the pointer, glass lanterns, a fennec with a teapot and a camel. */
@Suppress("TooManyFunctions")
internal class LampsPlay(private val play: PlayEngine) {
    /** What the smoke becomes: its outline, where its eye is and what it wishes you. */
    private class Shape(val outline: String, val eyeX: Double, val eyeY: Double, val words: String)

    private val sound = play.sound
    private val smoke = play.part("smoke")
    private val shape = play.part("shape")
    private var rubbed = 0
    private var way = 0.0
    private var rubbedAt: Double? = null
    private var wishes = 0
    private var out = false
    private var looping = false
    private var drift = 0.0
    private val rug = play.part("rug")
    private val stripe = play.part("rugl")
    private val carpet = play.toy("carpet", "Flying carpet: it follows the pointer") {
        drag = ToyDrag.FREE
        wanders = true
        tap = { if (!looping) loop(this) }
    }
    private val stream = play.part("pour")
    private val tea = play.part("tea")
    private var level = 0.2
    private var highest = 0.0
    private var gurgle = 0.0
    private val pot = play.toy("pot", "Teapot: lift it to pour") {
        drag = ToyDrag.FREE
        springy = true
        dragX = 1440.0..1560.0
        dragY = 640.0..812.0
        tap = { play.say("Drag me up to pour", 1470.0, 740.0, size = 16.0) }
        drop = { putDown() }
    }

    init {
        play.score("0 of 3", "rub the lamp for a wish")
        play.toy("lamp", "Brass lamp: rub it") {
            drag = ToyDrag.OWN
            tap = {
                sound.tone(1200.0, 0.4, wave = PlayWave.TRIANGLE, vol = 0.08)
                play.say("Rub it back and forth", 206.0, 730.0, size = 16.0)
                play.wobble(this, A to 50.0)
            }
            press = { rubbedAt = null }
            move = { at -> rub(this, at) }
            drop = {
                play.spring(this, A to 0.0)
                if (!out) rubbed = 0
            }
        }
        listOf(62, 69, 74).forEachIndexed(::lantern)
        fill()
        play.toy("glass", "Glass of tea") {
            tap = {
                level = 0.05
                fill()
                sound.tone(420.0, 0.3, to = 260.0, vol = 0.08)
                play.say("Ahh, mint", 1452.0, 780.0, size = 18.0)
            }
        }
        play.toy("fennec", "Fennec, the tea seller") {
            tap = {
                play.wobble(this, SY to -2.4)
                sound.tone(760.0, 0.12, to = 980.0, vol = 0.09)
                play.say(play.pick(listOf("Tea? Lamps? Stack traces?", "For you, a special price", "Pour from high up, friend")), 1470.0, 706.0, size = 16.0)
            }
        }
        camel()
        weave(0.0)
        play.tick { dt, t ->
            fly(dt, t)
            weave(t)
            if (pot.held) pour(dt)
        }
    }

    // ---- The lamp ----------------------------------------------------------------------------------------------------------------------------

    // Only turning back counts: that is what makes it rubbing.
    private fun rub(lamp: Toy, at: ToyPoint) {
        val before = rubbedAt
        if (before != null && abs(at.x - before) < 5) return
        rubbedAt = at.x
        val now = sign(at.x - (before ?: return))
        if (now != way) {
            way = now
            if (!out) rubbed++
            sound.noise(0.09, 2600.0 + rubbed * 160, vol = 0.07)
            play.fly("✦", at.x, 770.0, size = 12.0 + rubbed, color = "#ffd23f", vx = play.rnd(-40.0, 40.0))
            lamp.a = now * 4
        }
        if (rubbed > 7 && !out) appear()
    }

    private fun appear() {
        out = true
        rubbed = 0
        val next = SHAPES[wishes++ % 3]
        play.part("fig").outline(next.outline)
        play.part("feye").shiftTo(next.eyeX, next.eyeY)
        listOf(57, 60, 64, 69, 72, 76).forEachIndexed { i, key -> sound.tone(note(key), 0.9, wave = PlayWave.TRIANGLE, vol = 0.08, delay = i * 0.08) }
        play.burst(270.0, 760.0, n = 20, signs = listOf("✦", "●"), colors = listOf("#ffd23f", "two"), speed = 200.0)
        val n = (wishes - 1) % 3 + 1
        play.score("$n of 3", if (n == 3) "wishes granted, start over" else if (n == 1) "wish granted" else "wishes granted")
        play.tween(1.0, {
            play.say(next.words, 330.0, 560.0, size = 20.0, life = 3.4)
            play.after(4.5, ::vanish)
        }) { u -> cloud(u, 0.0, -80 * play.ease(u), 0.2 + 0.8 * play.ease(u)) }
    }

    private fun vanish() {
        play.tween(0.9, { out = false }) { u -> cloud(1 - u, 30 * u, -80 - 40 * u, 1 + u * 0.5) }
    }

    private fun cloud(thick: Double, dx: Double, dy: Double, size: Double) {
        smoke.opacity = (thick * 0.95).toFloat()
        shape.matrix = affine(size, 0.0, 0.0, size, 190 + dx, 690 + dy)
    }

    private fun lantern(i: Int, key: Int) {
        var off = false
        play.toy("hl$i", "Glass lantern") {
            val halo = part("halo")
            tap = {
                off = !off
                halo.visible = !off
                node.opacity = if (off) 0.6f else 1f
                sound.pluck(note(key), vol = 0.2, soft = 0.7)
                play.wobble(this, A to 60.0, k = 60.0, c = 2.4)
            }
        }
    }

    // ---- The carpet --------------------------------------------------------------------------------------------------------------------------

    private fun loop(carpet: Toy) {
        looping = true
        sound.tone(500.0, 0.7, to = 1100.0, vol = 0.09)
        val y = carpet.y
        play.tween(0.9, {
            carpet.a = 0.0
            looping = false
            play.say("Again!", carpet.x, carpet.y - 60, size = 18.0)
        }) { u ->
            if (carpet.held) return@tween
            carpet.a = 360 * play.ease(u)
            carpet.y = y - sin(u * PI) * 70
        }
    }

    private fun fly(dt: Double, t: Double) {
        if (carpet.held || looping) return
        val at = play.pointer
        val goalX = at?.let { (it.x + if (it.x > 800) -110 else 110).coerceIn(80.0, 1520.0) } ?: (1420 + sin(t * 0.5) * 70)
        val goalY = at?.let { (it.y - 60).coerceIn(90.0, 800.0) } ?: (690 + sin(t * 0.8) * 24)
        val dx = ((goalX - carpet.x) * 0.9).coerceIn(-330.0, 330.0)
        val dy = ((goalY - carpet.y) * 0.9).coerceIn(-240.0, 240.0)
        carpet.x += dx * dt
        carpet.y += dy * dt
        drift += (dx - drift) * min(1.0, dt * 4)
        if (abs(dx) > 14) carpet.sx = sign(dx)
        carpet.a = (dy * 0.05).coerceIn(-12.0, 12.0) * carpet.sx
    }

    // The rug ripples from end to end, more the faster it flies.
    private fun weave(t: Double) {
        fun height(x: Int) = sin(t * 5 - x / 18.0) * (2.5 + abs(drift) * 0.012)
        val across = -54..54 step 18
        rug.outline(across.joinToString("L", "M") { "$it ${height(it)}" } + across.reversed().joinToString("") { "L$it ${height(it) + 9}" } + "Z")
        stripe.outline(across.joinToString("L", "M") { "$it ${height(it) + 4.5}" })
    }

    // ---- The tea -----------------------------------------------------------------------------------------------------------------------------

    private fun fill() {
        val half = 7 + 2.6 * level
        val top = -1 - 21 * level
        tea.outline("M${-half} ${top}H${half}L8 -1H-8Z")
    }

    private fun pour(dt: Double) {
        pot.a = -min(34.0, (806 - pot.y) * 0.5)
        val up = 806 - pot.y
        val spout = pot.x - 42
        if (up <= 26 || abs(spout - GLASS) >= 40) {
            stream.outline("")
            return
        }
        highest = max(highest, up)
        stream.outline("M$spout ${pot.y + 12}Q${spout - 6} ${pot.y + 32} $GLASS ${836 - 21 * level}")
        if (level < 1) {
            level = min(1.0, level + dt * 0.35)
            fill()
        }
        gurgle -= dt
        if (gurgle > 0) return
        gurgle = 0.09
        sound.noise(0.1, 900 + level * 1500, vol = 0.05)
    }

    private fun putDown() {
        stream.outline("")
        if (level > 0.96 && highest > 120) {
            play.say("A perfect pour!", 1470.0, 690.0, size = 22.0)
            play.burst(GLASS, 800.0, n = 12, signs = listOf("✦", "♥"))
            listOf(67, 71, 74).forEachIndexed { i, key -> sound.pluck(note(key), vol = 0.2, soft = 0.7, delay = i * 0.1) }
        }
        highest = 0.0
    }

    private fun camel() {
        val head = play.part("camh")
        val mouth = play.part("chew")
        play.toy("camel", "Camel") {
            tap = {
                sound.tone(150.0, 0.6, to = 110.0, wave = PlayWave.SAW, vol = 0.12, cut = 600.0, vibrato = 8.0)
                play.say("Hrrmph", 1340.0, 750.0, size = 18.0)
                play.wobble(this, SY to -1.6)
            }
        }
        play.tick { _, t ->
            head.turnTo(sin(t * 0.7) * 4, 34.0, -44.0)
            mouth.shiftTo(sin(t * 5) * 1.5, 0.0)
        }
    }

    private companion object {
        /** Where the glass stands. */
        const val GLASS = 1452.0
        val SHAPES = listOf(
            Shape(
                "M-60 20C-70 -20 -40 -30 -26 -40C-10 -66 0 -44 8 -34C30 -40 34 -60 40 -78Q58 -92 74 -76Q70 -64 56 -62C54 -36 50 -10 34 0L36 30H26L20 6H-30" +
                    "L-36 32H-46L-48 8Z",
                52.0, -76.0, "Warm nights and short logs",
            ),
            Shape("M-70 -10C-40 -54 20 -50 46 -14L78 -42L72 4L46 -4C20 34 -40 30 -70 -10ZM-6 -36L14 -62L24 -32Z", -44.0, -14.0, "A calm sea of green rows"),
            Shape(
                "M-66 -46C-40 -50 -20 -40 -8 -18C6 -50 40 -66 74 -52C54 -44 50 -30 34 -14C50 -10 58 0 56 12C30 14 10 14 -4 24C-22 32 -34 26 -30 14" +
                    "C-26 2 -40 -28 -66 -46Z",
                36.0, 2.0, "Shade, and one more coffee",
            ),
        )
    }
}
