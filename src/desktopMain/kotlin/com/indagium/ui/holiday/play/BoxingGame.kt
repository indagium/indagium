// The ring's coordinates are the art's; speeds and times were tuned by playing and by simulated matches.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * Boxing with a glove on a spring. The player pulls it back and aims high or low, past the kangaroo's guard, which goes up and down; or presses the
 * kangaroo and holds its guard where the next punch will land. Beside the match there are a heavy bag, a speed ball and a bell.
 */
@Suppress("TooManyFunctions")
internal class BoxingGame(play: PlayEngine) : SportGame(
    play, listOf(PlayHint("Pull back and let go", 150.0, 770.0), PlayHint("Press to defend", 1420.0, 690.0, "two")),
) {
    private val head = play.toy("rhead")
    private val fists = listOf(play.toy("fistA"), play.toy("fistB"))
    private val open = play.part("open")
    private val shut = play.part("shut")
    private val coil = play.part("coil")
    private val target = play.part("target")
    private val roo: Toy = play.toy("roo", "Kangaroo: press to defend") { tap = { defend() } }
    private val glove: Toy = play.toy("glove", "Glove on a spring: pull it back and let go") {
        drag = ToyDrag.FREE
        dragX = 24.0..330.0
        dragY = 560.0..880.0
        tap = { shoot(play.pick(listOf(HIGH, LOW)), 0.3) }
        grab = { attack() }
        drop = { letGo() }
    }

    /** The height of the kangaroo's guard on the stage, where it is going, and when it moves again. */
    private var guard = LOW
    private var wanted = LOW
    private var changesAt = 0.0
    private var combo = 0
    private var lastHit = -9.0
    private var hitsInRow = 0
    private var dizzy = false

    init {
        shut.visible = false
        play.tick { dt, t ->
            holdGuard(dt, t)
            showTarget()
            drawCoil()
        }
        bagAndBall()
        play.toy("bell", "Bell: press to ring it") {
            tap = {
                play.wobble(this, ToyValue.A to 300.0, k = 260.0, c = 6.0)
                ring()
                play.crowd()
            }
        }
        drawCoil()
    }

    override fun ready(): Boolean = pointerIn(1160.0..1600.0) != null

    override fun takePlaces() {
        glove.locked = defending
        glove.hopping = false
        play.spring(glove, ToyValue.X to glove.home.x, ToyValue.Y to glove.home.y, k = 70.0, c = 7.0)
    }

    // ---- The kangaroo's guard --------------------------------------------------------------------------------------------------------------------

    private fun holdGuard(dt: Double, t: Double) {
        if (dizzy) return
        if (defending) {
            play.stayAwake()
            wanted = (pointerIn(1160.0..1600.0)?.y ?: guard).coerceIn(HIGH, LOW)
        } else if (t > changesAt) {
            // It cannot cover both, so it keeps changing; faster as the match goes on.
            wanted = if (wanted == HIGH) LOW else HIGH
            changesAt = t + play.rnd(0.9, 1.9) - 0.05 * match.tally.played
        }
        guard += (wanted - guard).coerceIn(-GUARD_SPEED * dt, GUARD_SPEED * dt)
        if (!roo.sprung) {
            roo.y = roo.home.y - abs(sin(t * 5)) * 5
            roo.x = roo.home.x + sin(t * 1.3) * 8
        }
        fists.forEachIndexed { i, fist ->
            if (!fist.sprung) fist.y = guard - roo.home.y + (if (i == 0) 0 else 6) + sin(t * 5 + i * PI) * 3
        }
    }

    // ---- The player punches ----------------------------------------------------------------------------------------------------------------------

    private fun attack() {
        take(defend = false)
    }

    /** Where a punch goes that is let go here: pulled down it goes high, pulled up it goes low, like a slingshot. */
    private fun aimed(): Double = if (glove.y >= glove.home.y) HIGH else LOW

    private fun pull() = hypot(glove.x - glove.home.x, glove.y - glove.home.y)

    private fun showTarget() {
        val shown = glove.held && pull() > SLACK
        target.opacity = if (shown) 1f else 0f
        if (shown) target.shiftTo(1398.0, aimed())
    }

    private fun letGo() {
        if (pull() < SLACK) {
            play.spring(glove, ToyValue.X to glove.home.x, ToyValue.Y to glove.home.y)
        } else {
            shoot(aimed(), 0.24)
        }
    }

    private fun shoot(height: Double, seconds: Double) {
        if (glove.hopping || dizzy || defending) return
        board.understood()
        // Sometimes it sees the punch coming.
        if (play.rnd(0.0, 1.0) < 0.18) {
            wanted = if (height < MIDDLE) HIGH else LOW
            changesAt = play.t + 0.8
        }
        punch(height, seconds) { land(height) }
    }

    private fun punch(height: Double, seconds: Double, done: () -> Unit) {
        glove.hopping = true
        val x = glove.x
        val y = glove.y
        play.sound.tone(140.0, 0.3, to = 600.0, wave = PlayWave.TRIANGLE, vol = 0.12)
        play.tween(seconds, {
            done()
            glove.hopping = false
            play.spring(glove, ToyValue.X to glove.home.x, ToyValue.Y to glove.home.y, k = 70.0, c = 7.0)
        }) { u ->
            glove.x = x + (REACH - x) * u * u
            glove.y = y + (height - y) * u * u
        }
    }

    private fun blocked(height: Double) = abs(guard - height) < COVER

    private fun land(height: Double) {
        if (blocked(height)) {
            hitsInRow = 0
            play.thud(500.0)
            fists.forEach { play.wobble(it, ToyValue.X to 260.0) }
            play.say("Blocked", 1360.0, 700.0, color = "text2")
            jab()
            count(PlayRound.LOST)
            return
        }
        struck(1390.0, height - 40)
        play.burst(1400.0, height, n = 10, signs = listOf("✦", "★"), colors = listOf("#ffd23f", "#ffffff"))
        if (height < MIDDLE) play.wobble(head, ToyValue.A to 420.0, k = 130.0, c = 6.0)
        play.wobble(roo, ToyValue.X to 400.0, k = 120.0, c = 9.0)
        if (++hitsInRow % 3 == 0) knockOut() else play.after(0.4) { if (!dizzy) jab() }
        count(PlayRound.SCORED)
    }

    private fun jab() = fists.forEachIndexed { i, fist ->
        play.after(i * 0.22) {
            play.tween(0.12, { play.spring(fist, ToyValue.X to fist.home.x, k = 200.0, c = 14.0) }) { u -> fist.x = fist.home.x - (34 + 6 * i) * u }
        }
    }

    private fun knockOut() {
        dizzy = true
        open.visible = false
        shut.visible = true
        play.spring(roo, ToyValue.A to 14.0, ToyValue.Y to 897.0, ToyValue.SY to 0.86, k = 60.0, c = 8.0)
        play.say("Knockout!", 1430.0, 690.0, size = 34.0)
        play.crowd()
        ring()
        for (i in 0 until 14) play.after(i * 0.13) {
            play.fly("★", 1440 + cos(i * 0.8) * 44, 726 + sin(i * 0.8) * 12, size = 16.0, color = "#ffd23f", vy = -6.0, life = 0.5)
        }
        play.after(2.0) {
            dizzy = false
            open.visible = true
            shut.visible = false
            play.spring(roo, ToyValue.A to 0.0, ToyValue.Y to roo.home.y, ToyValue.SY to 1.0)
        }
    }

    // ---- The player defends ----------------------------------------------------------------------------------------------------------------------

    private fun defend() {
        if (dizzy || !take(defend = true)) return
        hitsInRow = 0
        play.say("Hold your guard!", 1400.0, 690.0, size = 22.0, color = "two")
        play.sound.noise(0.14, 600.0, vol = 0.08)
        whenReady(1.2) { windUp() }
    }

    // The glove is drawn back away from where it will go: down for a high punch, up for a low one. Now and then it changes its mind.
    private fun windUp() {
        val high = play.rnd(0.0, 1.0) < 0.5
        val seconds = max(0.24, 0.46 - 0.022 * match.tally.played)
        play.sound.noise(0.2, 400.0, vol = 0.06)
        drawBack(high, seconds) {
            val feint = match.tally.played > 2 && play.rnd(0.0, 1.0) < 0.45
            if (feint) drawBack(!high, 0.2) { strike(!high) } else strike(high)
        }
    }

    private fun drawBack(high: Boolean, seconds: Double, done: () -> Unit) {
        val x = glove.x
        val y = glove.y
        glove.springs.fill(null)
        play.tween(seconds, { if (defending) done() }) { u ->
            if (!defending) return@tween
            glove.x = x + (54 - x) * play.ease(u)
            glove.y = y + ((if (high) 874.0 else 772.0) - y) * play.ease(u)
        }
    }

    private fun strike(high: Boolean) {
        val height = if (high) HIGH else LOW
        punch(height, max(0.24, 0.36 - 0.012 * match.tally.played)) {
            if (!defending) return@punch
            val safe = blocked(height)
            if (safe) {
                play.thud(700.0)
                fists.forEach { play.wobble(it, ToyValue.X to 260.0) }
                play.say("Blocked!", 1360.0, 700.0, color = "two")
                play.crowd()
            } else {
                struck(1390.0, height - 40)
                play.wobble(if (high) head else roo, ToyValue.A to 260.0, k = 130.0, c = 6.0)
            }
            count(if (safe) PlayRound.SAVED else PlayRound.LOST)
        }
    }

    private fun count(round: PlayRound) {
        if (board.count(round)) stop() else if (defending) whenReady(0.9) { windUp() }
    }

    // ---- Around the ring -------------------------------------------------------------------------------------------------------------------------

    /** One more hit on anything, with a word for it; quick ones make a combination. */
    private fun struck(x: Double, y: Double) {
        combo = if (play.t - lastHit < 1.1) combo + 1 else 1
        lastHit = play.t
        play.thud(900.0)
        play.sound.noise(0.06, 900.0, vol = 0.2)
        val word = play.pick(listOf("POW", "BAM", "THUD", "WHAP")) + if (combo > 2) " ×$combo" else ""
        val color = if (combo > 5) "two" else PlayEngine.ACCENT
        play.fly(word, x + play.rnd(-20.0, 40.0), y, size = 18.0 + combo.coerceAtMost(9) * 2, bold = true, color = color, a = play.rnd(-14.0, 14.0), life = 0.7)
        if (combo % 10 == 0) {
            play.crowd()
            play.burst(x, y)
        }
    }

    private fun ring() = listOf(0.0, 0.22, 0.44).forEach {
        play.sound.tone(1240.0, 0.7, vol = 0.09, delay = it)
        play.sound.tone(2790.0, 0.4, vol = 0.04, delay = it)
    }

    private fun bagAndBall() {
        play.toy("bag", "Heavy bag") {
            drag = ToyDrag.OWN
            tap = { p ->
                play.wobble(this, ToyValue.A to if (p.x < x) -120.0 else 120.0, ToyValue.SX to 1.4, k = 60.0, c = 2.2)
                struck(p.x, p.y)
            }
            move = { p -> a = -Math.toDegrees(kotlin.math.atan2(p.x - x, max(30.0, p.y - y))).coerceIn(-70.0, 70.0) }
            drop = { play.spring(this, ToyValue.A to 0.0, k = 60.0, c = 1.6) }
        }
        play.toy("speed", "Speed ball") {
            tap = { p ->
                play.wobble(this, ToyValue.A to if (p.x < x) -900.0 else 900.0, k = 900.0, c = 4.0)
                struck(246.0, 556.0)
            }
        }
    }

    /** The spring between its box and the glove. */
    private fun drawCoil() {
        val x0 = 54.0
        val y0 = 832.0
        val dx = glove.x - 24 - x0
        val dy = glove.y - y0
        val length = max(1.0, hypot(dx, dy))
        val turns = 16
        val d = StringBuilder("M$x0 $y0")
        for (i in 1 until turns) {
            val out = (if (i % 2 == 1) 1 else -1) * (260 / length * 9).coerceIn(3.0, 13.0)
            d.append("L${x0 + dx * i / turns - dy / length * out} ${y0 + dy * i / turns + dx / length * out}")
        }
        coil.outline("${d}L${x0 + dx} ${y0 + dy}")
    }

    private companion object {
        /** The heights of a punch to the head and one to the body, and what lies between. */
        const val HIGH = 772.0
        const val LOW = 848.0
        const val MIDDLE = 810.0

        /** A guard this near to the punch stops it. */
        const val COVER = 34.0
        const val GUARD_SPEED = 420.0
        const val REACH = 1400.0

        /** Pulled back less than this, the glove just goes home. */
        const val SLACK = 26.0
    }
}
