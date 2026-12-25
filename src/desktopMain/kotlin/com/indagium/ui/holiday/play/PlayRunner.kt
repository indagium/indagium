// Joints and strides belong to the drawn figures.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * A figure that runs on two legs: [toy] with the parts `<part>LegL`, `LegR`, `ArmL` and `ArmR`, drawn facing right. The part named [number] is the
 * writing on its shirt, which stays readable when it runs back.
 */
internal class PlayRunner(
    private val play: PlayEngine, val toy: Toy, private val part: String, private val number: String, private val slides: Boolean = false,
) {
    private val ground = toy.home.y

    /** Its run, kick or walk back; only one at a time. */
    private var act: PlayTween? = null

    fun legs(left: Double, right: Double) {
        play.part("${part}LegL").turnTo(left, -10.0, -50.0)
        play.part("${part}LegR").turnTo(right, 10.0, -50.0)
    }

    fun arms(left: Double, right: Double) {
        play.part("${part}ArmL").turnTo(left, -SHOULDER_X, SHOULDER_Y)
        play.part("${part}ArmR").turnTo(right, SHOULDER_X, SHOULDER_Y)
    }

    private fun turn(way: Double) {
        toy.sx = way
        play.part(number).matrix = affine(way, 0.0, 0.0, 1.0, 0.0, 0.0)
    }

    /** Runs to [x], faster and faster with [speedUp]; [frame] is called after every step of the way. */
    fun run(x: Double, seconds: Double, speedUp: Boolean = false, frame: (Double) -> Unit = {}, done: () -> Unit = {}) {
        act?.cancel()
        val from = toy.x
        toy.a = 0.0
        turn(if (x < from) -1.0 else 1.0)
        act = play.tween(seconds, {
            turn(1.0)
            done()
        }) { u ->
            toy.x = from + (x - from) * (if (speedUp) u * (0.45 + 0.55 * u) else u)
            // Legs and arms swing with the way made, and stand still at the end of it.
            val stride = if (u >= 1.0) 0.0 else sin(abs(toy.x - from) / (if (slides) 38 else 15))
            toy.y = ground - if (slides) 0.0 else abs(stride) * 6
            val swing = if (slides) 22 else 38
            legs(swing * stride, -swing * stride)
            arms(-0.8 * swing * stride, 0.8 * swing * stride)
            frame(u)
        }
    }

    /** Does something else for [seconds] with [frame] (0..1), then [done]. */
    fun act(seconds: Double, done: () -> Unit = {}, frame: (Double) -> Unit) {
        act?.cancel()
        act = play.tween(seconds, done, frame)
    }

    /** Swings the right leg through the ball; [hit] at the moment it touches, [done] when it stands again. */
    fun kick(hit: () -> Unit, done: () -> Unit) = act(0.09, {
        hit()
        act(0.42, done) { u ->
            legs(0.0, -30 - 55 * sin(u * PI) + 30 * u)
            toy.a = -10 * sin(u * PI)
            toy.y = ground - 14 * sin(u * PI)
        }
    }) { u -> legs(0.0, 48 - 78 * u) }

    companion object {
        const val SHOULDER_X = 15.0
        const val SHOULDER_Y = -73.0
    }
}
