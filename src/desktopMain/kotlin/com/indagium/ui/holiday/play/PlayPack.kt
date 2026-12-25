// How far, how often and how fast the animals do things was tuned on the design canvas; no tunables of the app.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** What makes one animal of a [PlayPack] different from the next. */
internal class PackRules(
    val walk: Double = 46.0,
    /** How much of its idle time it naps. */
    val nap: Double = 0.12,
    val tap: (PackAnimal) -> Unit,
    /** It was picked up. */
    val lift: (PackAnimal) -> Unit = {},
    /** Something of its own to do when it has nothing to do; false when there is nothing. */
    val urge: (PackAnimal) -> Boolean = { false },
)

/**
 * Animals that live in the window: they stroll, nap and jump between the ground, the [PlayEngine.boards] and low tiles, and can be picked up and put
 * down anywhere.
 */
internal class PlayPack(val play: PlayEngine) {
    val floor = PlayLedge(10.0, 1590.0, PlayEngine.FLOOR)
    val animals = mutableListOf<PackAnimal>()

    /** Everything one can stand on: the ground first. */
    val grounds: List<PlayLedge>
        get() = listOf(floor) + play.boards + play.ledges.filter { it.y in 330.0..860.0 && it.x1 - it.x0 > 160 }

    private var dreamt = 0.0

    init {
        play.tick { dt, _ ->
            animals.forEach { it.stand() }
            dreamt += dt
            if (dreamt > 1.1) {
                dreamt = 0.0
                play.quietly {
                    animals.filter { it.sleeps }.forEach {
                        play.fly("z", it.x + 26 * it.walker.side, it.y - 34, 13.0, color = "dim", vy = -22.0, vx = 9.0, life = 1.8, grow = 0.7)
                    }
                }
            }
        }
    }

    fun animal(name: String, label: String, rules: PackRules) = PackAnimal(this, name, label, rules).also { animals += it }

    /** What is right below ([x], [y]). */
    fun under(x: Double, y: Double): PlayLedge = grounds.fold(floor) { best, s ->
        if (x in s.x0..s.x1 && s.y >= y - 14 && (s.y < best.y || best.y < y - 14)) s else best
    }
}

/** One animal of a [PlayPack]. */
internal class PackAnimal(private val pack: PlayPack, val name: String, label: String, private val rules: PackRules) {
    private val play = pack.play
    val walker: PlayWalker = play.walker(name, label, PlayWalkerRules(walk = rules.walk, stride = 30.0, think = { think() })) { walker ->
        drag = ToyDrag.FREE
        tap = { rules.tap(this@PackAnimal) }
        grab = {
            walker.strike("held")
            a = 0.0
            before = x
            rules.lift(this@PackAnimal)
        }
        move = {
            a += ((x - before).coerceIn(-20.0, 20.0) * -1.6 - a) * 0.2
            before = x
        }
        drop = { fall(loud = true) }
    }
    var ground: PlayLedge = pack.floor
        private set
    private var before = 0.0

    /** Until when it has had enough of jumping. */
    var tired = 0.0

    /** Doing a trick. */
    var busy = false
    val x: Double get() = walker.x
    val y: Double get() = walker.y
    val sleeps: Boolean get() = walker.pose == "sleep" && walker.state == PlayWalker.State.STAY && !walker.toy.held

    init {
        val on = pack.under(x, y - 4)
        settle(on)
        // One that sat on a tile of the canvas has nothing under it here: it starts on the ground, in the corner that is nearer.
        if (on.y - y > 20) {
            walker.toy.y = on.y
            walker.toy.x = if (x < 800) min(x, 270.0) else max(x, 1330.0)
        }
    }

    private fun settle(on: PlayLedge) {
        ground = on
        walker.from = on.x0 + 14
        walker.to = on.x1 - 14
    }

    /** Falls when the tile it stood on is gone. */
    fun stand() {
        if (!walker.away && ground !in pack.grounds) fall()
    }

    /** [loud] when somebody let go of it. */
    fun fall(loud: Boolean = false) {
        val on = pack.under(x, y)
        val from = y
        val height = on.y - from
        walker.state = PlayWalker.State.AIR
        walker.strike("jump")
        walker.toy.a = 0.0
        play.tween(max(0.08, sqrt(2 * max(0.0, height) / PlayEngine.GRAVITY)), {
            settle(on)
            if (loud && height > 60) play.thud(height * 1.2)
            walker.stay("sit", play.rnd(0.6, 1.6))
        }) { u -> if (!walker.toy.held) walker.toy.y = from + height * u * u }
    }

    fun leap(to: PlayLedge, x: Double? = null, then: () -> Unit = { walker.stay("sit", play.rnd(0.5, 1.5)) }) {
        val at = (x ?: play.rnd(to.x0 + 30, to.x1 - 30)).coerceIn(to.x0 + 14, to.x1 - 14)
        val way = hypot(at - this.x, to.y - y)
        settle(to)
        walker.jump(at, to.y, 40 + max(0.0, y - to.y) * 0.12 + way * 0.06, (way / 700).coerceIn(0.32, 0.95), then)
    }

    /** Runs after ([x], [y]) with [speed], over whatever is in the way, and pounces when it is [off] beside it. */
    fun chase(x: Double, y: Double, speed: Double, off: Double) {
        val on = pack.under(x.coerceIn(14.0, 1586.0), min(y, 890.0))
        val way = x + off - this.x
        when {
            on != ground -> if (play.t > tired) {
                tired = play.t + play.rnd(0.9, 1.4)
                leap(on, x + play.rnd(-60.0, 60.0)) { walker.stay("sit", 0.1) }
            }
            abs(way) > 26 -> walker.go(x + off, speed)
            play.t > tired -> {
                tired = play.t + play.rnd(0.7, 1.4)
                walker.jump((this.x + (if (way < 0) -22 else 22)).coerceIn(walker.from, walker.to), ground.y, 26.0, 0.28) { walker.stay("sit", 0.15) }
            }
        }
    }

    fun love(hearts: Int = 3) = play.series(hearts, 0.12) {
        play.fly(
            "♥", x + play.rnd(-16.0, 24.0), y - 70 * walker.size, size = play.rnd(12.0, 18.0), color = "#ff6b8a", vy = -52.0, vx = play.rnd(-16.0, 16.0),
            life = 1.2,
        )
    }

    private fun think() {
        if (rules.urge(this)) return
        val near = pack.grounds.filter { s ->
            s != ground && (x in s.x0..s.x1 || min(abs(x - s.x0), abs(x - s.x1)) < 420)
        }
        val mood = play.rnd(0.0, 1.0)
        when {
            mood < 0.34 -> walker.stay("sit", play.rnd(2.0, 6.0))
            mood < 0.34 + rules.nap -> walker.stay("sleep", play.rnd(6.0, 13.0))
            mood < 0.62 && near.isNotEmpty() -> leap(play.pick(near))
            // The corners are where it can be seen; the log lies over the middle.
            mood < 0.8 -> walker.go(if (play.chance(0.5)) play.rnd(24.0, 300.0) else play.rnd(1270.0, 1576.0))
            else -> walker.go(x + play.rnd(-420.0, 420.0))
        }
    }
}
