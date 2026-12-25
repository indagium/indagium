// The course, the club's strength and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin

/** Mini golf among dinosaurs: pull back and let go. Three holes in turn, a three-horned obstacle, a volcano and a flying dinosaur who gives a lift. */
internal class DinoGolfPlay(private val play: PlayEngine) {
    private class Hole(val x: Double, val y: Double, val par: Int)

    private val sound = play.sound
    private val holes = listOf(Hole(1310.0, PlayEngine.FLOOR, 2), Hole(1536.0, 743.0, 3), Hole(760.0, PlayEngine.FLOOR, 2))
    private var at = 0
    private var strokes = 0
    private var done = false
    private var lifted = false
    private var headed = 0.0
    private val dots = play.art.parts("dot")
    private val flag = play.toy("hole", "Flag") {
        tap = {
            play.wobble(this, A to 60.0, k = 300.0, c = 6.0)
            play.thud(300.0)
        }
    }

    init {
        play.toy("club", "Club") {
            tap = { play.tween(0.14, { play.spring(this, A to 0.0, k = 160.0, c = 6.0) }) { u -> a = 40 * u } }
        }
    }

    private val ball = play.toy("ball", "Golf ball: pull back and let go") {
        phys = true
        drag = ToyDrag.OWN
        r = 11.0
        bounce = 0.5
        fric = 1.1
        air = 0.05
        tap = { play.say("Pull back and let go", 190.0, 800.0, size = 17.0) }
        grab = { sound.tone(300.0, 0.05, vol = 0.05) }
        move = ::foresee
        drop = { putt(ToyPoint(it.x, it.y)) }
        bump = { _, v -> if (v > 160) sound.tone(700.0, 0.04, wave = PlayWave.TRIANGLE, vol = (v / 9000).coerceIn(0.02, 0.09)) }
        step = {
            val hole = holes[at]
            if (!done && abs(x - hole.x) < 17 && abs(y + 11 - hole.y) < 9 && abs(vx) < 620) sink(hole)
        }
    }
    private val board = play.toy("board", "Score board: start this hole again") {
        tap = {
            play.wobble(this, A to 90.0, k = 150.0, c = 4.0)
            if (!done) {
                strokes = 0
                tell()
                tee()
            }
        }
    }
    private var edge = false
    private val trike: PlayWalker = play.walker(
        "trike", "Three-horned dinosaur", PlayWalkerRules(walk = 30.0, stride = 44.0, bounce = 3.0, from = 400.0, to = 1160.0, think = ::patrol),
    ) { walker ->
        tap = {
            if (!walker.away) walker.jump((x + 40 * walker.side).coerceIn(400.0, 1160.0), 894.0, 40.0, 0.4)
            sound.tone(220.0, 0.25, to = 330.0, wave = PlayWave.SAW, vol = 0.1, cut = 800.0)
        }
    }
    private var course = 1.0
    private val flyer = play.toy("ptero", "Flying dinosaur: ask it for a lift") { tap = { if (!lifted && !done) carry(this) } }
    private var hatched = false

    init {
        play.boards += PlayLedge(1484.0, 1594.0, 743.0)
        tell()
        play.toy("tee", "Tee: bring the ball back") { tap = { if (!done && !lifted) tee() } }
        play.toy("rex", "Big dinosaur") {
            tap = {
                roar(1.0)
                play.fly("ROAR", 1330.0, 660.0, size = 34.0, bold = true, vx = -40.0, vy = -46.0, life = 1.5)
                if (!trike.away) trike.go(if (trike.x < 800) 1140.0 else 420.0, 190.0)
            }
        }
        play.toy("volcano", "Volcano") { tap = { erupt(this) } }
        val baby = play.part("baby")
        baby.visible = false
        play.toy("nest", "Eggs") { tap = { hatch(this, baby) } }
        val fronds = play.part("fronds")
        play.toy("palm", "Palm") {
            tap = {
                play.tween(0.8) { u -> fronds.turnTo(sin(u * 18) * 7 * (1 - u), -16.0, -160.0) }
                play.fly("●", 256.0, 742.0, size = 18.0, color = "#7a4a2c", vy = 0.0, gravity = 900.0, life = 0.6)
                play.after(0.58) { play.thud(700.0) }
            }
        }
        val wings = listOf(play.part("wingA") to 1.0, play.part("wingB") to -1.0)
        play.tick { dt, t ->
            block(t)
            val beat = sin(t * (if (lifted) 14 else 5)) * 22
            wings.forEach { (wing, way) -> wing.turnTo(beat * way) }
            if (!lifted && !flyer.hopping) hover(dt, t)
        }
    }

    private fun tell() = play.score("Hole ${at + 1}", "$strokes ${if (strokes == 1) "stroke" else "strokes"}, par ${holes[at].par}")

    private fun patrol(walker: PlayWalker) {
        if (walker.x < 430 || walker.x > 1130 || play.chance(0.35)) edge = !edge else edge = false
        if (edge) walker.stay("sit", play.rnd(5.0, 9.0)) else walker.go(if (walker.x < 780) 1160.0 else 400.0)
    }

    /** The shot for a pull to [to], like a slingshot's; along the ground it always goes up a little. */
    private fun shot(to: ToyPoint): ToyPoint {
        var vx = (ball.x - to.x) * 7.5
        var vy = (ball.y - to.y) * 7.5
        val v = hypot(vx, vy)
        if (v > HARDEST) {
            vx *= HARDEST / v
            vy *= HARDEST / v
        }
        if (vy > -abs(vx) * 0.42 && ball.y > 800) vy = -abs(vx) * 0.42
        return ToyPoint(vx, vy)
    }

    private fun foresee(to: ToyPoint) {
        val way = shot(to)
        dots.forEachIndexed { i, dot ->
            val time = (i + 1) * 0.055
            dot.shiftTo(ball.x + way.x * time, min(890.0, ball.y + way.y * time + PlayEngine.GRAVITY / 2 * time * time))
            dot.opacity = 0.9f - i * 0.08f
        }
    }

    private fun putt(to: ToyPoint) {
        dots.forEach { it.opacity = 0f }
        if (done || lifted) {
            ball.asleep = true
            return
        }
        val way = shot(to)
        play.launch(ball, way.x, way.y, way.x * 2)
        strokes++
        tell()
        sound.tone(1500.0, 0.05, to = 700.0, wave = PlayWave.SQUARE, vol = 0.07)
        play.thud(500.0)
    }

    private fun sink(hole: Hole) {
        done = true
        ball.asleep = true
        ball.vx = 0.0
        ball.vy = 0.0
        val over = strokes - hole.par
        val from = ball.x
        play.tween(0.22) { u ->
            ball.x = from + (hole.x - from) * u
            ball.y = hole.y - 11 + 14 * u
            ball.sx = max(0.001, 1 - u)
            ball.sy = ball.sx
        }
        repeat(3) { sound.tone(500.0 - it * 60, 0.07, wave = PlayWave.TRIANGLE, vol = 0.14, delay = it * 0.07) }
        sound.tune(523.0, 659.0, 784.0, 1047.0, gap = 0.1, seconds = 0.25, vol = 0.09, delay = 0.35)
        val words = if (strokes == 1) "Hole in one!" else if (over < 0) "Under par!" else if (over == 0) "Par!" else "In the hole!"
        play.say(words, hole.x.coerceIn(200.0, 1380.0), hole.y - 130, size = 32.0, life = 2.0)
        play.burst(hole.x, hole.y - 90, n = 22)
        roar(0.5)
        play.after(1.9, ::nextHole)
    }

    private fun nextHole() {
        at = (at + 1) % holes.size
        strokes = 0
        val next = holes[at]
        play.hop(flag, next.x, next.y, 120.0, 0.8) {
            play.thud(500.0)
            play.wobble(flag, SY to -3.0)
        }
        play.part("hb").write("HOLE ${at + 1}")
        play.part("hp").write("PAR ${next.par}")
        play.wobble(board, A to 60.0, k = 150.0, c = 4.0)
        tell()
        tee()
    }

    private fun tee() {
        done = false
        lifted = false
        ball.x = 140.0
        ball.y = 840.0
        ball.sx = 1.0
        ball.sy = 1.0
        play.launch(ball, 0.0, 0.0, 0.0)
    }

    private fun roar(k: Double) {
        sound.tone(110.0, 0.9 * k, to = 60.0, wave = PlayWave.SAW, vol = 0.16, cut = 700.0, vibrato = 18.0)
        sound.noise(0.8 * k, 420.0, vol = 0.2, attack = 0.08)
        val jaw = play.part("jaw")
        val head = play.part("rexhead")
        play.tween(0.9 * k) { u ->
            val open = sin(u * PI)
            jaw.turnTo(-24 * open, -8.0, -146.0)
            head.turnTo(10 * open + sin(u * 60) * 1.5 * open, 0.0, -130.0)
        }
    }

    // The three-horned one heads the ball away.
    private fun block(t: Double) {
        val near = abs(ball.x - trike.x) < 62 && ball.y > trike.y - 72
        val flying = !ball.held && !ball.asleep && !lifted
        if (!near || !flying || t < headed) return
        headed = t + 0.5
        val way = if (ball.x < trike.x) -1.0 else 1.0
        play.launch(ball, way * max(420.0, abs(ball.vx) * 0.7), -360.0, 0.0)
        play.wobble(trike.toy, SY to -2.0)
        play.say("Boop", trike.x, 790.0, size = 18.0)
        play.thud(700.0)
    }

    private fun hover(dt: Double, t: Double) {
        flyer.x += dt * 24 * course
        flyer.y = flyer.home.y + sin(t * 2) * 5
        if (flyer.x > 235) course = -1.0
        if (flyer.x < 60) course = 1.0
        flyer.sx = course
    }

    private fun carry(flyer: Toy) {
        lifted = true
        sound.tone(1400.0, 0.3, to = 2100.0, wave = PlayWave.SAW, vol = 0.05, cut = 3000.0)
        ball.asleep = true
        flyer.sx = if (ball.x < flyer.x) -1.0 else 1.0
        play.hop(flyer, ball.x, ball.y - 24, -40.0, 0.9) {
            val hole = holes[at]
            val x0 = flyer.x
            val y0 = flyer.y
            val to = (hole.x + (if (hole.x > 1400) -20 else -150)).coerceIn(330.0, 1500.0)
            flyer.sx = sign(to - x0).takeIf { it != 0.0 } ?: 1.0
            strokes++
            tell()
            play.tween(1.5, {
                play.launch(ball, 0.0, 0.0, 0.0)
                play.hop(flyer, flyer.home.x, flyer.home.y, 40.0, 1.2) { lifted = false }
                flyer.sx = -1.0
            }) { u ->
                val e = play.ease(u)
                flyer.x = x0 + (to - x0) * e
                flyer.y = y0 + (hole.y - 150 - y0) * e - 160 * sin(u * PI)
                ball.x = flyer.x
                ball.y = flyer.y + 22
            }
        }
    }

    private fun erupt(volcano: Toy) {
        play.wobble(volcano, A to 14.0, k = 500.0, c = 6.0)
        sound.noise(1.2, 160.0, vol = 0.3, attack = 0.05)
        play.series(30, 0.03) {
            play.fly(
                "●", 78 + play.rnd(-14.0, 14.0), 716.0, size = play.rnd(8.0, 18.0), color = play.pick(listOf("#ff7a3c", "#ffb13c", "#e0452a")),
                vx = play.rnd(-150.0, 200.0), vy = play.rnd(-560.0, -260.0), gravity = 760.0, life = 1.4,
            )
        }
        if (ball.x < 260 && !ball.held && !done && !lifted) play.after(0.3) { play.launch(ball, play.rnd(200.0, 900.0), -900.0, 0.0) }
    }

    private fun hatch(nest: Toy, baby: PlayNode) {
        play.wobble(nest, A to 70.0, k = 260.0, c = 6.0)
        hatched = !hatched
        val up = hatched
        baby.visible = true
        play.tween(0.25, { baby.visible = up }) { u -> baby.shiftTo(0.0, if (up) 34 - 46 * u else -12 + 46 * u) }
        listOf(900.0, 1100.0).forEachIndexed { i, f -> sound.tone(f, 0.1, to = f * 1.4, vol = 0.07, delay = i * 0.13) }
        if (up) play.fly("♥", 196.0, 830.0, size = 16.0, color = "#ff6b6b")
    }

    private companion object {
        const val HARDEST = 1750.0
    }
}
