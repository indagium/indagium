// The strides and swings are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin

/** How a walker gets about: its speed (units a second), the length of a step, how much it bounces, between where, and what it does of its own accord. */
internal class PlayWalkerRules(
    val walk: Double = 40.0,
    val stride: Double = 34.0,
    val bounce: Double = 0.0,
    val from: Double = 20.0,
    val to: Double = 1580.0,
    val walkPose: String = "walk",
    val calmPose: String = "sit",
    val firstPose: String = "sit",
    /** The longest it waits before it does anything. */
    val lag: Double = 2.5,
    /** What it does next when nobody told it; null for sitting and strolling. */
    val think: ((PlayWalker) -> Unit)? = null,
)

/** Someone who walks: the art's `data-pose` groups are its poses, one shown at a time, and its `data-sw` parts swing with the steps. */
internal class PlayWalker(private val play: PlayEngine, val toy: Toy, private val rules: PlayWalkerRules) {
    enum class State { GO, STAY, AIR }

    private val poses = toy.node.walk().filter { it.pose != null }.associateBy { it.pose!! }
    private val limbs = toy.node.walk().filter { it.swing != null }.toList()
    val size = abs(toy.home.sx)
    var state = State.STAY
    var pose = ""
        private set
    var speed = rules.walk
        private set

    /** The part of the ground it may walk on. */
    var from = rules.from
    var to = rules.to
    private var goal = toy.x
    private var until = play.rnd(0.3, rules.lag)
    private var then: (() -> Unit)? = null
    private var steps = 0.0
    private var swinging = 0.0

    /** On its way somewhere. */
    val busy: Boolean get() = state == State.GO || state == State.AIR

    /** Held in the air by the player, or jumping: nobody can tell it anything now. */
    val away: Boolean get() = toy.held || state == State.AIR
    val x: Double get() = toy.x
    val y: Double get() = toy.y

    /** 1 when it looks to the right, -1 to the left. */
    val side: Double get() = sign(toy.sx)

    init {
        strike(rules.firstPose)
    }

    fun strike(name: String) {
        if (pose == name || name !in poses) return
        pose = name
        poses.forEach { (key, node) -> node.visible = key == name }
    }

    fun face(towards: Double) {
        toy.sx = if (towards < 0) -size else size
    }

    fun go(x: Double, speed: Double = rules.walk, then: (() -> Unit)? = null) {
        state = State.GO
        goal = x.coerceIn(from, to)
        this.speed = speed
        this.then = then
        face(goal - toy.x)
        strike(rules.walkPose)
    }

    fun stay(pose: String, seconds: Double, then: (() -> Unit)? = null) {
        state = State.STAY
        strike(pose)
        until = play.t + seconds
        this.then = then
    }

    fun jump(x: Double, y: Double, height: Double, seconds: Double, then: (() -> Unit)? = null) {
        state = State.AIR
        face(if (x == toy.x) toy.sx else x - toy.x)
        strike(if ("jump" in poses) "jump" else rules.walkPose)
        play.hop(toy, x, y, height, seconds) {
            state = State.STAY
            until = play.t
            this.then = then
        }
    }

    private fun next() {
        val told = then
        then = null
        when {
            told != null -> told()
            play.calm -> stay(rules.calmPose, FOREVER)
            rules.think != null -> rules.think.invoke(this)
            play.rnd(0.0, 1.0) < 0.45 -> stay("sit", play.rnd(2.0, 6.0))
            else -> go(play.rnd(from, to))
        }
    }

    fun step(dt: Double) {
        if (toy.held) return
        var moved = 0.0
        if (state == State.GO) {
            val way = goal - toy.x
            if (abs(way) <= speed * dt) {
                toy.x = goal
                next()
            } else {
                toy.x += sign(way) * speed * dt
                moved = speed
            }
        } else if (state == State.STAY && play.t >= until) {
            next()
        }
        if (moved > 0) steps += dt * (2 + moved / rules.stride)
        swinging += ((if (moved > 0) 1.0 else 0.0) - swinging) * min(1.0, dt * 10)
        toy.lift = if (moved > 0) abs(sin(steps * 2 * PI)) * rules.bounce else 0.0
        if (!play.calm || moved > 0) limbs.forEach(::swing)
    }

    private fun swing(limb: PlayNode) {
        val swing = limb.swing!!
        val angle = when (swing.kind) {
            "w" -> sin((steps + swing.phase) * 2 * PI) * swinging
            else -> sin((play.t * (if (swing.kind == "q") 1.1 else 0.45) + swing.phase) * 2 * PI)
        }
        limb.turnTo(angle * swing.degrees, swing.pivotX, swing.pivotY)
    }

    companion object {
        const val FOREVER = 1e9
    }
}
