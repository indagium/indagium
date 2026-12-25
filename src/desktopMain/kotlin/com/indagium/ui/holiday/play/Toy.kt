@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import org.jetbrains.skia.Matrix33
import kotlin.math.abs
import kotlin.math.atan2

/** How far a toy can be dragged: not at all, freely, along one axis, or [OWN]: its script decides what a drag does. */
internal enum class ToyDrag { NONE, FREE, ACROSS, UPDOWN, OWN }

/** A place, a turn (degrees) and a size. */
internal data class ToyPose(val x: Double, val y: Double, val a: Double, val sx: Double, val sy: Double)

/** Where a drag ended and how fast it was going (stage units per second). */
internal class ToyThrow(val x: Double, val y: Double, val vx: Double, val vy: Double)

/** What a flying toy ran into. */
internal enum class ToyBump { WALL, TOP, FLOOR }

/**
 * One thing on the stage a script moves or the user plays with, drawn by [node]. The names of the physical values are the prototype's: place [x] [y],
 * turn [a], size [sx] [sy], speeds [vx] [vy] [va], radius [r], [bounce] kept per hit, rolling friction [fric], [air] drag and gravity factor [gs].
 */
@Suppress("LongParameterList")
internal class Toy(val name: String, val node: PlayNode, val label: String) {
    val home: ToyPose = poseOf(node)
    var x = home.x
    var y = home.y
    var a = home.a
    var sx = home.sx
    var sy = home.sy
    var vx = 0.0
    var vy = 0.0
    var va = 0.0
    var r = 20.0
    var bounce = 0.62
    var fric = 1.6
    var air = 0.12
    var gs = 1.0
    var mass = 1.0

    /** The fastest it can be thrown. */
    var cap = 2300.0

    /** Falls, flies and bounces once it is let go. */
    var phys = false
    var rolls = true
    var group: String? = null

    /** Falls through the tiles' top edges. */
    var noLedge = false
    var drag = ToyDrag.NONE
    var dragX: ClosedFloatingPointRange<Double> = 0.0..STAGE_WIDTH
    var dragY: ClosedFloatingPointRange<Double> = 0.0..STAGE_HEIGHT

    /** Springs back to its place after a drag. */
    var springy = false

    /** Seconds after coming to rest before it hops home; null stays where it is. */
    var comeback: Double? = null
    var tap: ((ToyPoint) -> Unit)? = null

    /** Called the moment it is pressed, for what has to answer at once: a key, a string, a drum. */
    var press: ((ToyPoint) -> Unit)? = null
    var grab: (() -> Unit)? = null
    var move: ((ToyPoint) -> Unit)? = null
    var drop: ((ToyThrow) -> Unit)? = null
    var bump: ((ToyBump, Double) -> Unit)? = null
    var knock: ((Toy, Double) -> Unit)? = null
    var step: ((Double) -> Unit)? = null
    var rest: (() -> Unit)? = null

    var asleep = true
    var held = false
    var hopping = false
    var still = 0.0

    /** Raises the drawing without moving the toy: the bounce in a walker's step. */
    var lift = 0.0

    /** 0..1: how much it shows in front of the tiles while the user is working (a ball in flight), and drops back behind them after. */
    var front = 0.0
    internal var speed = 0.0
    internal var lastX = x
    internal var lastY = y
    internal var restId = 0
    internal val springs = arrayOfNulls<Spring>(ToyValue.entries.size)

    /** Shows in front of the tiles while it flies although nobody can take hold of it: an arrow, a comet. */
    var flies = false

    /** Moves about by itself, so it stays behind the tiles unless the player just did something. */
    var wanders = false

    /** Drawn inside another toy, in that toy's own coordinates. */
    var inner = false

    /** Belongs to the canvas' title bar, which is the tab bar in the app. */
    val inTopBar: Boolean get() = !inner && home.y <= PlayArt.TOP_END && !phys

    /** Out of the player's hands for now: presses go past it. */
    var locked = false

    val playable: Boolean get() = !locked && (tap != null || press != null || drag != ToyDrag.NONE)
    val sprung: Boolean get() = springs.any { it != null }
    val moving: Boolean get() = held || hopping || sprung || (phys && !asleep)

    operator fun get(v: ToyValue): Double = when (v) {
        ToyValue.X -> x
        ToyValue.Y -> y
        ToyValue.A -> a
        ToyValue.SX -> sx
        ToyValue.SY -> sy
    }

    operator fun set(v: ToyValue, value: Double) = when (v) {
        ToyValue.X -> x = value
        ToyValue.Y -> y = value
        ToyValue.A -> a = value
        ToyValue.SX -> sx = value
        ToyValue.SY -> sy = value
    }

    /** The part named [name] in its drawing. */
    fun part(name: String): PlayNode = node.walk().first { it.part == name }

    /** Hands the current pose to the drawing. */
    fun pose() {
        node.matrix = affine(1.0, 0.0, 0.0, 1.0, x, y - lift) * turn(a) * affine(sx, 0.0, 0.0, sy, 0.0, 0.0)
    }

    companion object {
        private val CALL = Regex("""(\w+)\(([^)]*)\)""")

        private fun poseOf(node: PlayNode): ToyPose {
            val calls = CALL.findAll(node.attrs["transform"].orEmpty()).associate { it.groupValues[1] to numbers(it.groupValues[2]) }
            val at = calls["translate"].orEmpty()
            val size = calls["scale"].orEmpty()
            val sx = size.getOrElse(0) { 1.0 }
            return ToyPose(at.getOrElse(0) { 0.0 }, at.getOrElse(1) { 0.0 }, calls["rotate"]?.first() ?: 0.0, sx, size.getOrElse(1) { abs(sx) })
        }
    }
}

/** A point on the stage. */
internal data class ToyPoint(val x: Double, val y: Double)

internal enum class ToyValue { X, Y, A, SX, SY }

/** A pull of one value towards [to], stiffness [k] and damping [c], moving at [speed]. */
internal class Spring(var to: Double, var k: Double, var c: Double, var speed: Double)

/** The matrix `rotate([degrees] x y)` of a part a script turns about a point. */
internal fun PlayNode.turnTo(degrees: Double, x: Double = 0.0, y: Double = 0.0) {
    matrix = turn(degrees, x, y)
}

/** Moves a part by ([dx], [dy]) from where the art has it. */
internal fun PlayNode.shiftTo(dx: Double, dy: Double) {
    matrix = if (dx == 0.0 && dy == 0.0) Matrix33.IDENTITY else affine(1.0, 0.0, 0.0, 1.0, dx, dy)
}

/** Stretches a part [sx] and [sy] times about ([x], [y]). */
internal fun PlayNode.scaleTo(sx: Double, sy: Double, x: Double = 0.0, y: Double = 0.0) {
    matrix = affine(sx, 0.0, 0.0, sy, x - sx * x, y - sy * y)
}

/** Turns a toy like a wheel or a knob: by as much as the hand goes round its middle. */
internal class PlayDial {
    private var grip = Double.NaN

    /** The next drag takes hold somewhere else. */
    fun release() {
        grip = Double.NaN
    }

    /** The turn of [toy] with the hand at [at]. */
    fun turn(toy: Toy, at: ToyPoint): Double {
        val angle = Math.toDegrees(atan2(at.y - toy.y, at.x - toy.x))
        if (grip.isNaN()) grip = angle - toy.a
        return toy.a + Math.IEEEremainder(angle - grip - toy.a, 360.0)
    }
}
