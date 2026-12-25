// The school's places, sounds and speeds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import com.indagium.ui.holiday.play.ToyValue.Y
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** What a wand drew in the air. */
internal enum class WandSign { CIRCLE, ZIGZAG, UP, DOWN, NONE }

/** Reads the line a wand drew; null when it is too short to mean anything. */
internal fun wandSign(line: List<ToyPoint>): WandSign? {
    if (line.size < 6) return null
    val step = max(1, line.size / 28)
    val points = line.filterIndexed { i, _ -> i % step == 0 }
    if (points.zipWithNext().sumOf { (a, b) -> hypot(b.x - a.x, b.y - a.y) } < 90) return null
    var turn = 0.0
    var most = 0.0
    var least = 0.0
    var corners = 0
    for (i in 2 until points.size) {
        val (a, b, c) = points.subList(i - 2, i + 1)
        val raw = atan2(c.y - b.y, c.x - b.x) - atan2(b.y - a.y, b.x - a.x)
        val d = Math.IEEEremainder(raw, 2 * PI)
        turn += d
        most = max(most, turn)
        least = min(least, turn)
        if (abs(d) > 1.1) corners++
    }
    val dx = points.last().x - points.first().x
    val dy = points.last().y - points.first().y
    val upright = abs(dy) > 80 && abs(dy) > abs(dx) * 1.2
    return when {
        most - least > 4.6 -> WandSign.CIRCLE
        corners >= 2 -> WandSign.ZIGZAG
        upright -> if (dy < 0) WandSign.UP else WandSign.DOWN
        else -> WandSign.NONE
    }
}

/** A study full of magic: a wand that reads what is drawn with it, a cauldron for six mixtures, books that fly and a toad with opinions. */
@Suppress("TooManyFunctions")
internal class SpellPlay(private val play: PlayEngine) {
    private class Orb(val node: PlayNode) {
        var x = 0.0
        var y = 0.0

        /** When it was lit; null while it is dark. */
        var born: Double? = null
    }

    private class Book(val toy: Toy, val phase: Double) {
        var since: Double? = null
    }

    private class Potion(val name: String, val color: String, val signs: List<String>)

    private val sound = play.sound
    private var spells = 0
    private var line = mutableListOf<ToyPoint>()
    private val trail = play.part("trail")
    private val wand = play.toy("wand", "Wand: hold it and draw") {
        drag = ToyDrag.FREE
        tap = {
            play.burst(x, y, n = 10, signs = listOf("✦"))
            play.say("Hold me and draw", 1400.0, 670.0, size = 17.0)
        }
        grab = {
            line = mutableListOf()
            trail.opacity = 0.9f
        }
        move = { draw() }
        drop = {
            cast()
            play.tween(0.5, { trail.outline("") }) { u -> trail.opacity = (0.9 * (1 - u)).toFloat() }
            play.homeLater(this, 0.5)
        }
    }
    private val orbs = play.art.parts("orb").map(::Orb)
    private var nextOrb = 0
    private val forms = listOf("astoad", "astea", "aslamp").map(play::part)
    private var form = 0
    private val toad = play.toy("toad", "Toad") {
        drag = ToyDrag.FREE
        tap = { croak() }
        drop = {
            play.hop(this, x.coerceIn(40.0, 1560.0), 894.0, 20.0, 0.35) {
                play.thud(400.0)
                play.homeLater(this, 3.0)
            }
        }
    }
    private val brew = play.part("brew")
    private var brewColor = TEA[0]
    private val pot = play.toy("pot", "Cauldron") {
        tap = {
            play.wobble(this, A to 40.0, k = 200.0, c = 6.0)
            sound.noise(0.4, 500.0, vol = 0.15)
            repeat(6) { bubble(play.rnd(8.0, 16.0), play.rnd(-120.0, -60.0)) }
        }
    }
    private val mix = mutableListOf<Int>()
    private val pouring = mutableSetOf<Toy>()
    private val bottles = List(3) { i ->
        play.toy("f$i", "Bottle: drag it to the cauldron") {
            drag = ToyDrag.FREE
            tap = { pour(this, i) }
            drop = { if (hypot(x - 1470, y - 780) < 150) pour(this, i) else play.home(this) }
        }
    }
    private val books = List(4) { i -> play.toy("b$i", "Book") { tap = { turnLoose(i) } } }.mapIndexed { i, toy -> Book(toy, i * 1.6) }
    private var spin = 14.0
    private var turned = 0.0
    private var handX: Double? = null
    private val globe = play.toy("globe", "Star globe: spin it") {
        drag = ToyDrag.OWN
        tap = {
            spin += 700
            sound.noise(0.5, 1800.0, vol = 0.06)
        }
        move = { p ->
            spin += (p.x - (handX ?: p.x)) * 9
            handX = p.x
        }
        drop = { handX = null }
    }

    init {
        play.score("0 spells", "circle, zigzag or up")
        play.inFront(trail) { wand.front }
        orbs.forEach { orb -> play.inFront(orb.node) { if (orb.born == null) 0.0 else 0.8 } }
        play.toy("bell", "School bell") {
            tap = {
                play.wobble(this, A to 340.0, k = 130.0, c = 3.0)
                repeat(3) {
                    sound.tone(1175.0, 0.7, wave = PlayWave.TRIANGLE, vol = 0.1, delay = it * 0.45)
                    sound.tone(2360.0, 0.5, vol = 0.04, delay = it * 0.45)
                }
            }
        }
        live()
        play.onScene { scene -> paintBrew(TEA[scene]) }
    }

    private fun live() {
        val stars = play.part("gstars")
        val fire = play.part("fire")
        val throat = play.part("throat")
        play.tick { dt, t ->
            spin += (14 - spin) * dt * 0.7
            turned = (turned + spin * dt).mod(360.0)
            stars.turnTo(turned, 0.0, -64.0)
            fire.scaleTo(1 + sin(t * 11) * 0.04, 1 + sin(t * 8) * 0.12)
            throat.scaleTo(1.0, 1 + max(0.0, sin(t * 2)) * 0.8)
            if (play.chance(dt * 4)) play.quietly { bubble(play.rnd(5.0, 11.0), -34.0) }
            orbs.forEachIndexed { i, orb -> glow(orb, i, dt, t) }
            books.forEach { soar(it, dt, t) }
        }
    }

    private fun count(what: String) {
        spells++
        play.score("$spells ${if (spells == 1) "spell" else "spells"}", what)
    }

    private fun draw() {
        if (line.isNotEmpty() && hypot(wand.x - line.last().x, wand.y - line.last().y) < 7) return
        line += ToyPoint(wand.x, wand.y)
        trail.outline(line.joinToString("L", "M") { "${it.x.toInt()} ${it.y.toInt()}" })
        if (line.size % 2 == 0) {
            val color = play.pick(listOf(PlayEngine.ACCENT, "two", "#ffffff"))
            play.fly("✦", wand.x, wand.y, size = play.rnd(8.0, 16.0), color = color, vx = play.rnd(-24.0, 24.0), vy = 26.0, va = 160.0, life = 0.8)
        }
        if (line.size % 5 == 0) sound.tone(1800 - wand.y, 0.12, vol = 0.025)
    }

    private fun cast() {
        val end = line.lastOrNull() ?: return
        when (wandSign(line)) {
            WandSign.CIRCLE -> light()
            WandSign.ZIGZAG -> change()
            WandSign.UP -> lift()
            WandSign.DOWN -> rain(end)
            WandSign.NONE -> {
                play.say("Fizz", end.x, end.y - 20, size = 20.0)
                sound.noise(0.3, 3000.0, vol = 0.08)
            }
            null -> Unit
        }
    }

    private fun light() {
        count("an orb of light")
        sound.tune(659.0, 988.0, 1319.0, gap = 0.08, seconds = 0.5, vol = 0.09)
        val orb = orbs[nextOrb++ % orbs.size]
        orb.x = line.sumOf { it.x } / line.size
        orb.y = line.sumOf { it.y } / line.size
        orb.born = play.t
        play.say("Light!", orb.x, orb.y - 60)
        play.burst(orb.x, orb.y, n = 14, signs = listOf("✦"))
    }

    // An orb circles about the pointer and goes out after a while.
    private fun glow(orb: Orb, i: Int, dt: Double, t: Double) {
        val age = t - (orb.born ?: return)
        if (age > 15.2) orb.born = null
        val at = play.pointer
        val goalX = if (at == null) orb.x else at.x + cos(t * 1.3 + i * 2.1) * 80
        val goalY = if (at == null) orb.y else at.y + sin(t * 1.3 + i * 2.1) * 60
        orb.x += (goalX - orb.x) * dt * 1.6
        orb.y += (goalY - orb.y) * dt * 1.6
        orb.node.shiftTo(orb.x, orb.y)
        orb.node.circle(0.0, 0.0, if (age < 14) min(13.0, age * 40) else max(0.0, 13 - (age - 14) * 13))
    }

    private fun lift() {
        count("everything floats")
        sound.tune(392.0, 523.0, 659.0, 784.0, gap = 0.08, seconds = 0.5, vol = 0.09)
        play.say("Up!", 800.0, 420.0, size = 38.0)
        val things = listOf(pot, globe, toad) + bottles + books.filter { it.since == null }.map { it.toy }
        things.filter { !it.held && !it.moving && it !in pouring }.forEachIndexed { i, thing ->
            play.spring(thing, Y to thing.home.y - 50 - (i * 37) % 60, A to (if (i % 2 == 0) -9.0 else 9.0), k = 14.0, c = 4.0)
            play.after(5.0) {
                if (thing.held || thing.hopping || books.any { it.toy === thing && it.since != null }) return@after
                play.spring(thing, Y to thing.home.y, A to 0.0, k = 160.0, c = 11.0)
            }
        }
        play.after(5.2) { play.thud(500.0) }
    }

    private fun rain(end: ToyPoint) {
        count("indoor weather")
        play.say("Drizzle!", end.x, end.y - 40)
        sound.noise(1.6, 5200.0, vol = 0.07, attack = 0.2)
        play.series(50, 0.035) {
            play.fly("|", end.x.coerceIn(200.0, 1400.0) + play.rnd(-180.0, 180.0), 90.0, size = 16.0, color = "#5fc7ff", vy = 700.0, life = 1.0)
        }
    }

    private fun change() {
        form = (form + 1) % forms.size
        count(listOf("back to a toad", "the toad is a teacup", "the toad is a lamp")[form])
        play.burst(toad.x, toad.y - 30, n = 22, signs = listOf("✦", "●"), colors = listOf("#b98cff", "#7fe3d4", "#ffffff"))
        sound.noise(0.4, 1200.0, vol = 0.16)
        sound.tune(784.0, 622.0, 932.0, gap = 0.08, seconds = 0.5, vol = 0.09)
        forms.forEachIndexed { i, node -> node.visible = i == form }
        play.wobble(toad, SX to 5.0, SY to -5.0, k = 240.0, c = 7.0)
    }

    private fun croak() {
        play.wobble(toad, SY to -3.0, k = 260.0, c = 7.0)
        if (form > 0) {
            sound.tone(1500.0, 0.3, vol = 0.08)
            play.say("...ribbit?", toad.x, toad.y - 84, size = 16.0)
            return
        }
        sound.tone(150.0, 0.22, to = 95.0, wave = PlayWave.SQUARE, vol = 0.09, cut = 700.0)
        sound.tone(160.0, 0.2, to = 100.0, wave = PlayWave.SQUARE, vol = 0.09, cut = 700.0, delay = 0.26)
        play.say(play.pick(listOf("Ribbit.", "Read the log.", "Null, again?", "Shh. Library.")), toad.x - 26, toad.y - 84, size = 16.0)
    }

    private fun bubble(size: Double, vy: Double) = play.fly("●", 1470 + play.rnd(-42.0, 42.0), 797.0, size = size, color = brewColor, vy = vy, life = 0.9)

    private fun paintBrew(color: String) {
        brewColor = color
        play.fill(brew, color)
    }

    private fun pour(bottle: Toy, i: Int) {
        if (!pouring.add(bottle)) return
        play.hop(bottle, 1470.0, 760.0, 60.0, 0.3) {
            play.tween(0.5, {
                mix += i
                paintBrew(COLORS[i])
                sound.noise(0.5, 900.0, vol = 0.13)
                play.wobble(pot, SY to -1.5)
                play.after(0.25) {
                    bottle.a = 0.0
                    play.home(bottle, 0.8)
                    pouring -= bottle
                }
                if (mix.size == 2) {
                    val potion = POTIONS.getValue(mix.sorted())
                    mix.clear()
                    play.after(0.5) { serve(potion) }
                }
            }) { u ->
                bottle.a = 130 * play.ease(u)
                if (play.chance(0.5)) play.fly("●", 1480.0, 780.0, size = 9.0, color = COLORS[i], vy = 60.0, gravity = 500.0, life = 0.3)
            }
        }
    }

    private fun serve(potion: Potion) {
        paintBrew(potion.color)
        count(potion.name.lowercase())
        play.say("${potion.name}!", 1420.0, 690.0, size = 24.0, color = potion.color, life = 2.2)
        sound.tune(220.0, 277.0, 330.0, 440.0, gap = 0.07, seconds = 0.4, vol = 0.1)
        play.series(40, 0.04) {
            play.fly(
                play.pick(potion.signs), 1470 + play.rnd(-50.0, 50.0), 795.0, size = play.rnd(10.0, 26.0),
                color = play.pick(listOf(potion.color, "#ffffff", potion.color)), vx = play.rnd(-60.0, 60.0), vy = play.rnd(-260.0, -120.0),
                life = play.rnd(1.0, 2.0), grow = 0.8,
            )
        }
    }

    private fun turnLoose(i: Int) {
        val book = books[i]
        if (book.since != null) return shelve(book)
        val toy = book.toy
        val leaving = play.t
        book.since = leaving
        toy.part("shut").visible = false
        toy.part("open").visible = true
        sound.noise(0.2, 2600.0, vol = 0.12)
        play.after(16.0) { if (book.since == leaving) shelve(book) }
    }

    private fun shelve(book: Book) {
        val toy = book.toy
        book.since = null
        play.hop(toy, toy.home.x, toy.home.y, 60.0, 0.7) {
            toy.part("shut").visible = true
            toy.part("open").visible = false
            toy.a = 0.0
            play.thud(300.0)
        }
    }

    private fun soar(book: Book, dt: Double, t: Double) {
        val u = t - (book.since ?: return)
        val toy = book.toy
        val goalX = 800 + cos(u * 0.42 + book.phase) * 620
        val goalY = 330 + sin(u * 0.9 + book.phase * 2) * 220
        toy.x += (goalX - toy.x) * dt * 1.2
        toy.y += (goalY - toy.y) * dt * 1.2
        toy.a = ((goalX - toy.x) * 0.06).coerceIn(-24.0, 24.0)
        val beat = sin(u * 13) * 26
        toy.part("wl").turnTo(beat)
        toy.part("wr").turnTo(-beat)
    }

    private companion object {
        val TEA = listOf("#7fe3d4", "#8ae05a", "#b8d8ff", "#ffb347")
        val COLORS = listOf("#ff6b8a", "#5fc7ff", "#8fe06a")
        val POTIONS = mapOf(
            listOf(0, 1) to Potion("Sleepy fog", "#b98cff", listOf("●")), listOf(1, 2) to Potion("Bubble brew", "#3fd6b0", listOf("○", "●")),
            listOf(0, 2) to Potion("Popping sparks", "#ffb347", listOf("✦", "★")), listOf(0, 0) to Potion("Heart steam", "#ff6b8a", listOf("♥")),
            listOf(1, 1) to Potion("Snow in a pot", "#5fc7ff", listOf("❄", "●")), listOf(2, 2) to Potion("Toad tonic", "#8fe06a", listOf("●", "♣")),
        )
    }
}
