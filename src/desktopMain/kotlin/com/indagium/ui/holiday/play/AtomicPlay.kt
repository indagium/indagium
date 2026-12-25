// The ray gun's speed, the channels and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Tomorrow as people once drew it: a ray gun for saucers, a television with five channels, a robot butler and a theremin. */
@Suppress("TooManyFunctions")
internal class AtomicPlay(private val play: PlayEngine) {
    private class Ray(val node: PlayNode) {
        var on = false
        var x = 0.0
        var y = 0.0
        var angle = 0.0
        var age = 0.0
    }

    private class Saucer(val toy: Toy) {
        var until = 0.0
        var speed = 0.0
        var level = 0.0
        var phase = 0.0
        val there: Boolean get() = !toy.locked
    }

    private val sound = play.sound
    private var zapped = 0
    private val rays = play.art.parts("ray").map(::Ray)
    private var next = 0
    private var holding = 0.0
    private val gun = play.toy("gun", "Ray gun: it points at the pointer, click to fire") { tap = { fireAtNearest() } }
    private val saucers = List(3) { i ->
        Saucer(play.toy("u$i", "Saucer") { wanders = true }).also { saucer ->
            saucer.toy.tap = { fire(saucer.toy.x + saucer.speed * 0.3, saucer.toy.y) }
            away(saucer, 1.0 + i * 3)
        }
    }
    private var channel = 0
    private val snow = play.part("snow")

    init {
        play.toy("dial", "Channel dial") {
            drag = ToyDrag.OWN
            tap = {
                tune((channel + 1) % 5)
                play.spring(this, A to channel * 72.0 + 20, k = 200.0, c = 14.0)
            }
            move = { p ->
                a = (Math.toDegrees(atan2(p.y - y, p.x - x)) + 450).mod(360.0)
                tune(floor(a / 72).toInt().coerceIn(0, 4))
            }
            drop = { play.spring(this, A to channel * 72.0 + 20, k = 200.0, c = 14.0) }
        }
    }

    private val head: Toy = play.toy("head", "Robot head: it comes off") {
        drag = ToyDrag.FREE
        tap = {
            play.wobble(this, A to 900.0, k = 60.0, c = 6.0)
            beep(880.0, 1320.0, 990.0)
        }
        grab = {
            beep(1500.0, 1800.0)
            play.say("Pardon!", 1510.0, 720.0, size = 18.0)
        }
        drop = { play.after(1.6, ::putOn) }
    }
    private val arm = play.toy("arm")
    private var played = 0.0
    private val aerial = play.toy("ball", "Theremin: hold and move") {
        drag = ToyDrag.FREE
        springy = true
        dragX = 60.0..900.0
        dragY = 480.0..860.0
        tap = { sound.tone(440.0, 0.8, vol = 0.1, vibrato = 8.0, attack = 0.08) }
    }
    private var trip: Double? = null
    private val car = play.toy("car", "Flying car") {
        tap = {
            if (trip == null) {
                trip = play.t
                sound.tone(160.0, 1.4, to = 420.0, wave = PlayWave.SAW, vol = 0.09, cut = 700.0, attack = 0.1)
                beep(523.0, 659.0)
            }
        }
    }
    private var riding = false

    init {
        play.score("0", "saucers zapped")
        rays.forEach { ray -> play.inFront(ray.node) { if (ray.on) 1.0 else 0.0 } }
        play.toy("tv", "Television") {
            tap = {
                play.wobble(this, A to 30.0, k = 300.0, c = 7.0)
                play.thud(700.0)
                play.tween(0.5) { u -> snow.opacity = (1 - u).toFloat() }
                sound.noise(0.4, 4000.0, vol = 0.08)
            }
        }
        play.toy("bot", "Robot butler") { tap = { serve() } }
        play.toy("ther", "Theremin box") {
            tap = {
                listOf(523.0, 659.0, 587.0, 494.0, 523.0).forEachIndexed { i, f ->
                    sound.tone(f, 0.45, vol = 0.08, delay = i * 0.32, attack = 0.06, vibrato = 7.0)
                }
            }
        }
        play.toy("mono", "Monorail") { tap = { if (!riding) ride(this) } }
        play.toy("burstA", "Atom clock") {
            tap = {
                play.wobble(this, A to 900.0, k = 30.0, c = 3.0)
                sound.tune(1047.0, 1319.0, 1568.0, gap = 0.08, seconds = 0.4, vol = 0.06)
            }
        }
        val flame = play.part("fl")
        val pupils = play.part("pup")
        play.tick { dt, t ->
            aimAtPointer(dt, t)
            saucers.forEach { cruise(it, dt, t) }
            rays.filter { it.on }.forEach { shine(it, dt) }
            drive(t)
            flame.scaleTo(1.0, play.rnd(0.8, 1.15), 0.0, 14.0)
            play.pointer?.let {
                val angle = atan2(it.y - head.y + 26, it.x - head.x)
                pupils.shiftTo(cos(angle) * 3, sin(angle) * 3)
            }
            if (aerial.held) sing(dt)
        }
    }

    private fun beep(vararg notes: Double) = notes.forEachIndexed { i, f -> sound.tone(f, 0.08, wave = PlayWave.SQUARE, vol = 0.05, delay = i * 0.09) }

    private fun fireAtNearest() {
        val target = saucers.filter { it.there }.minByOrNull { hypot(it.toy.x - gun.x, it.toy.y - gun.y) }
        if (target == null) fire(900.0, 300.0) else fire(target.toy.x + target.speed * 0.35, target.toy.y)
    }

    private fun fire(x: Double, y: Double) {
        val angle = atan2(y - gun.y, x - gun.x)
        gun.a = Math.toDegrees(angle)
        holding = play.t + 0.6
        play.series(3, 0.05) {
            rays[next++ % rays.size].run {
                on = true
                this.x = gun.x + cos(angle) * 62
                this.y = gun.y + sin(angle) * 62
                this.angle = angle
                age = 0.0
            }
        }
        sound.tone(1800.0, 0.32, to = 240.0, wave = PlayWave.SQUARE, vol = 0.06, cut = 3000.0)
    }

    private fun aimAtPointer(dt: Double, t: Double) {
        val at = play.pointer ?: return
        if (holding > t) return
        val want = Math.toDegrees(atan2(at.y - gun.y, max(20.0, at.x - gun.x))).coerceIn(-80.0, 20.0)
        gun.a += (want - gun.a) * min(1.0, dt * 10)
    }

    private fun shine(ray: Ray, dt: Double) {
        ray.age += dt
        ray.x += cos(ray.angle) * 1500 * dt
        ray.y += sin(ray.angle) * 1500 * dt
        val k = 1 + ray.age * 1.6
        ray.node.matrix = affine(1.0, 0.0, 0.0, 1.0, ray.x, ray.y) * turn(Math.toDegrees(ray.angle)) * affine(k, 0.0, 0.0, k, 0.0, 0.0)
        val hit = saucers.firstOrNull { it.there && hypot(it.toy.x - ray.x, it.toy.y - ray.y) < 34 + 14 * k }
        ray.on = ray.age <= 1.3 && hit == null
        ray.node.opacity = if (ray.on) 0.9f else 0f
        hit?.let(::pop)
    }

    private fun pop(saucer: Saucer) {
        val x = saucer.toy.x
        val y = saucer.toy.y
        zapped++
        play.score("$zapped", if (zapped == 1) "saucer zapped" else "saucers zapped")
        play.burst(x, y, n = 20, colors = listOf("#ff6f4a", "#f2b83c", "#5fbfc4", "#ffffff"))
        play.say(play.pick(listOf("Zap!", "Pow!", "Zowie!", "Kaboom!")), x, y - 30, size = 30.0)
        sound.noise(0.35, 500.0, vol = 0.22)
        sound.tone(400.0, 0.4, to = 80.0, wave = PlayWave.SAW, vol = 0.08, cut = 900.0)
        play.fly("☂", x, y + 10, size = 22.0, color = "#6dbb5a", vx = 14.0, vy = 50.0, life = 2.6)
        away(saucer, play.rnd(1.5, 4.0))
    }

    private fun away(saucer: Saucer, seconds: Double) {
        saucer.until = play.t + seconds
        saucer.toy.locked = true
        saucer.toy.x = -100.0
    }

    private fun cruise(saucer: Saucer, dt: Double, t: Double) {
        val toy = saucer.toy
        if (toy.locked) {
            if (t < saucer.until) return
            val right = play.chance(0.5)
            toy.locked = false
            toy.x = if (right) -50.0 else 1650.0
            saucer.level = play.rnd(110.0, 560.0)
            saucer.speed = play.rnd(90.0, 170.0) * (if (right) 1 else -1)
            saucer.phase = play.rnd(0.0, 6.0)
        }
        toy.x += saucer.speed * dt
        toy.y = saucer.level + sin(t * 2 + saucer.phase) * 26
        toy.a = sin(t * 3 + saucer.phase) * 6
        if (toy.x < -80 || toy.x > 1690) away(saucer, 2.0)
    }

    private fun tune(to: Int) {
        if (to == channel) return
        channel = to
        repeat(5) { play.part("ch$it").visible = it == to }
        play.tween(0.35) { u -> snow.opacity = (1 - u).toFloat() }
        sound.noise(0.3, 4200.0, vol = 0.08)
        JINGLES[to].forEachIndexed { i, f -> sound.tone(f, 0.14, wave = PlayWave.TRIANGLE, vol = 0.07, delay = 0.3 + i * 0.13) }
    }

    private fun putOn() {
        if (head.held) return
        play.hop(head, head.home.x, head.home.y, 110.0, 0.7) {
            head.a = 0.0
            play.thud(500.0)
            play.wobble(head, SY to -3.0)
            beep(660.0, 990.0)
        }
    }

    private fun serve() {
        beep(660.0, 880.0, 660.0, 1320.0)
        play.tween(0.4) { u ->
            arm.a = -20 * sin(u * PI)
            arm.x = arm.home.x - 24 * sin(u * PI)
        }
        val words = listOf("Tea, or a stack trace?", "Your log, at 72 degrees.", "I have ironed the nulls.", "Beep. Politely.")
        play.fly(play.pick(words), 1420.0, 700.0, size = 16.0, bold = true, vy = -16.0, life = 2.4)
        play.series(5, 0.15) { play.fly("~", 1438 + play.rnd(-6.0, 6.0), 776.0, size = 16.0, color = "dim", vy = -30.0, life = 1.0) }
    }

    // Up and down is the pitch, left and right the loudness.
    private fun sing(dt: Double) {
        played += dt
        if (played <= 0.07) return
        played = 0.0
        val f = 220 * 2.0.pow(((840 - aerial.y) / 180).coerceIn(0.0, 2.0))
        sound.tone(f, 0.16, vol = ((aerial.x - 60) / 6000 + 0.04).coerceIn(0.03, 0.14), attack = 0.05)
        play.fly("~", aerial.x + 14, aerial.y, size = 16.0, vx = 60.0, vy = 0.0, life = 0.6)
    }

    // Out to the right and in again from the left.
    private fun drive(t: Double) {
        val start = trip
        if (start == null) {
            car.y = car.home.y + sin(t * 2.2) * 5
            return
        }
        val u = (t - start) / 5
        if (u >= 1) {
            trip = null
            car.x = car.home.x
            car.a = 0.0
            return
        }
        val out = u < 0.6
        car.x = if (out) 180 + 1600 * play.ease(u / 0.6) else -120 + 300 * play.ease((u - 0.6) / 0.4)
        car.y = car.home.y - sin(u * 3 * PI) * (if (out) 70 else 21)
        car.a = if (out) -6.0 else 0.0
    }

    private fun ride(train: Toy) {
        riding = true
        sound.tone(880.0, 0.4, wave = PlayWave.TRIANGLE, vol = 0.08)
        sound.tone(1109.0, 0.4, wave = PlayWave.TRIANGLE, vol = 0.06)
        val from = train.x
        val to = if (abs(from - 1420) > abs(from - 250)) 1420.0 else 250.0
        play.tween(2.4, { riding = false }) { u -> train.x = from + (to - from) * play.ease(u) }
    }

    private companion object {
        val JINGLES = listOf(
            listOf(440.0, 440.0), listOf(330.0, 494.0, 659.0), listOf(523.0, 392.0, 523.0), listOf(880.0, 880.0, 220.0), listOf(700.0, 900.0),
        )
    }
}
