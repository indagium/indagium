// The physics, spring and timing constants are the prototype's (engine.js of the design canvas); every theme's feel was tuned with them.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.random.Random

// The play engine: everything a theme's toys can do, in the canvas' 1600 x 900 coordinates. It knows nothing of Compose's layout, the window or the
// real clock (the host calls [PlayEngine.step] with the seconds that passed), so a test can play a whole game without a window. It is used from the UI
// thread only.

/** A wall, bar or board from ([x0], [y0]) to ([x1], [y1]) a flying toy bounces off. */
internal class PlayWall(
    val x0: Double, val y0: Double, val x1: Double, val y1: Double, val bounce: Double, val only: String?,
    val hit: ((Toy, Double) -> Unit)?,
) {
    var off = false
}

/** A flat top a falling toy lands on: a tile's upper edge. */
internal data class PlayLedge(val x0: Double, val x1: Double, val y: Double) {
    /** Did [toy], at [before] a moment ago, just fall through the edge? */
    fun catches(toy: Toy, before: Double): Boolean = toy.x > x0 && toy.x < x1 && before + toy.r <= y + 1 && toy.y + toy.r >= y
}

private class Timer(val at: Double, val run: () -> Unit) {
    var cancelled = false
}

/** Something that runs for a while; [cancel] stops it where it is, without its end. */
internal class PlayTween(internal val from: Double, internal val seconds: Double, internal val frame: (Double) -> Unit, internal val done: (() -> Unit)?) {
    internal var cancelled = false

    fun cancel() {
        cancelled = true
    }
}

/** A small flying sign: a word, a star, a note. */
@Suppress("LongParameterList")
internal class PlaySign(
    val text: String, var x: Double, var y: Double, var vx: Double, var vy: Double, val gravity: Double, var a: Double, val va: Double, val life: Double,
    val size: Double, val bold: Boolean, val color: String, val grow: Double = 0.0,
) {
    var age = 0.0

    /** Belongs to the scenery (steam, a snore): it stays behind the tiles and needs no frames of its own. */
    var quiet = false
}

/** What a theme's script is given to start from. */
internal fun interface PlayScript {
    fun PlayEngine.start()
}

@Suppress("TooManyFunctions", "LargeClass")
internal class PlayEngine(val art: PlayArt, private val show: PlayShow, val sound: PlaySound, private val random: Random = Random.Default) {
    /** Seconds played. */
    var t = 0.0
        private set
    private var busyUntil = 0.2

    /** Until when the player counts as playing after a press. */
    private var playedUntil = 0.0
    private var quiet = false
    val toys = mutableListOf<Toy>()
    private val byName = HashMap<String, Toy>()
    val sceneNames: List<String> get() = show.sceneNames
    private val walls = mutableListOf<PlayWall>()
    private val timers = mutableListOf<Timer>()
    private val tweens = mutableListOf<PlayTween>()
    private val ticks = mutableListOf<(Double, Double) -> Unit>()
    private val sceneHooks = mutableListOf<(Int) -> Unit>()
    val signs = ArrayDeque<PlaySign>()
    val weather = PlayWeather(show, random)
    private val walkers = mutableListOf<PlayWalker>()
    private val fronts = HashMap<PlayItem, () -> Double>()
    private val visitors = PlayGuests(this, show.guests, random)

    /** The pointer on the stage, null while it is outside the window. */
    var pointer: ToyPoint? = null

    /** The top edges of the tiles on screen. */
    var ledges: List<PlayLedge> = emptyList()

    /** What stands in the scenery and can be landed on: a wall's top, a shelf. */
    val boards = mutableListOf<PlayLedge>()

    /** No motion of its own: only what a click or a throw sets going moves. */
    var calm = false
        set(value) {
            if (field == value) return
            field = value
            if (value) art.showScene(scene)
        }

    /** Whether visitors drop by. */
    var guestsOn = true
    var scene by mutableIntStateOf(0)
        private set

    /** The score and its caption. */
    var score by mutableStateOf(show.score to show.hint)
        private set

    /** The match this theme's games count in; null when it has none. */
    val match: PlayMatch? = show.match?.let { PlayMatch(it) }

    /** Called when the toys come to the front (true) and when the user goes back to work. */
    var onPlay: ((Boolean) -> Unit)? = null

    init {
        with(show.script) { this@PlayEngine.start() }
        visitors.start()
        art.showScene(scene)
        weather.show(scene)
    }

    // ---- Building blocks the scripts use ---------------------------------------------------------------------------------------------------------

    fun rnd(from: Double, to: Double): Double = from + random.nextDouble() * (to - from)

    /** Whether something that happens with the probability [p] does. */
    fun chance(p: Double): Boolean = random.nextDouble() < p

    fun <T> pick(of: List<T>): T = of[random.nextInt(of.size)]

    /** The toy named [name] in the art, [label]led for people, set up by [setup]. */
    fun toy(name: String, label: String = name, setup: Toy.() -> Unit = {}): Toy {
        val node = requireNotNull(art.toys[name]) { "no toy $name" }
        return Toy(name, node, label).also { toy ->
            toy.inner = art.items.none { it.node === node }
            toy.setup()
            toys += toy
            byName[name] = toy
        }
    }

    fun toyNamed(name: String): Toy? = byName[name]

    fun part(name: String): PlayNode = art.part(name)

    /** Runs [frame] (seconds since the last, seconds played) on every frame, except while everything is calm. */
    fun tick(frame: (Double, Double) -> Unit) {
        ticks += frame
    }

    /** Runs [hook] with the scene's number whenever it changes. */
    fun onScene(hook: (Int) -> Unit) {
        sceneHooks += hook
    }

    /** Runs [run] in [seconds]; the returned function cancels it. */
    fun after(seconds: Double, run: () -> Unit): () -> Unit {
        val timer = Timer(t + seconds, run)
        timers += timer
        return { timer.cancelled = true }
    }

    /** Runs [run] with 0, 1, ... [times] times, [gap] seconds apart, the first at once. */
    fun series(times: Int, gap: Double, run: (Int) -> Unit) = repeat(times) { i -> if (i == 0) run(0) else after(i * gap) { run(i) } }

    /** Runs [frame] with 0..1 over [seconds], then [done]. */
    fun tween(seconds: Double, done: (() -> Unit)? = null, frame: (Double) -> Unit): PlayTween {
        frame(0.0)
        return PlayTween(t, seconds, frame, done).also { tweens += it }
    }

    fun ease(u: Double): Double = if (u < 0.5) 2 * u * u else 1 - (2 - 2 * u) * (2 - 2 * u) / 2

    fun spring(toy: Toy, vararg to: Pair<ToyValue, Double>, k: Double = 160.0, c: Double = 13.0) = to.forEach { (value, target) ->
        val s = toy.springs[value.ordinal]
        if (s == null) {
            toy.springs[value.ordinal] = Spring(target, k, c, 0.0)
        } else {
            s.to = target
            s.k = k
            s.c = c
        }
    }

    /** Knocks values away from their place with the given speeds; they swing back. */
    fun wobble(toy: Toy, vararg speeds: Pair<ToyValue, Double>, k: Double = 170.0, c: Double = 7.0) = speeds.forEach { (value, speed) ->
        spring(toy, value to (toy.springs[value.ordinal]?.to ?: homeOf(toy, value)), k = k, c = c)
        toy.springs[value.ordinal]!!.speed += speed
    }

    private fun homeOf(toy: Toy, value: ToyValue) = when (value) {
        ToyValue.X -> toy.home.x
        ToyValue.Y -> toy.home.y
        ToyValue.A -> toy.home.a
        ToyValue.SX -> toy.home.sx
        ToyValue.SY -> toy.home.sy
    }

    /** Jumps [toy] to ([x], [y]) in an arc of [height]. */
    fun hop(toy: Toy, x: Double, y: Double, height: Double = 60.0, seconds: Double = 0.5, done: (() -> Unit)? = null): PlayTween {
        val x0 = toy.x
        val y0 = toy.y
        val a0 = toy.a
        toy.asleep = true
        toy.vx = 0.0
        toy.vy = 0.0
        toy.hopping = true
        return tween(seconds, { toy.hopping = false; done?.invoke() }) { u ->
            if (toy.held) return@tween
            toy.x = x0 + (x - x0) * u
            toy.y = y0 + (y - y0) * u - height * 4 * u * (1 - u)
            if (toy.phys) toy.a = a0 * (1 - u)
        }
    }

    /** Hops [toy] back to its place in [seconds] unless somebody takes it again before. */
    fun homeLater(toy: Toy, seconds: Double, travel: Double = 0.55) {
        val id = ++toy.restId
        after(seconds) { if (toy.restId == id && !toy.held) home(toy, travel) }
    }

    /** Hops [toy] back to its place. */
    fun home(toy: Toy, seconds: Double = 0.55) {
        if (!toy.held) hop(toy, toy.home.x, toy.home.y, 90.0, seconds) { toy.a = toy.home.a }
    }

    @Suppress("LongParameterList")
    fun wall(x0: Double, y0: Double, x1: Double, y1: Double, bounce: Double = 0.6, only: String? = null, hit: ((Toy, Double) -> Unit)? = null): PlayWall =
        PlayWall(x0, y0, x1, y1, bounce, only, hit).also { walls += it }

    /** Where [toy], flying as it does now, will be when it passes x = [x]: the height, or null when it flies away from it or never gets there. */
    fun heightAt(toy: Toy, x: Double): Double? = passing(toy, x, toy.vx, toy.vy)?.second

    // The seconds until [toy] with the speeds ([vx], [vy]) passes [x], and its height there.
    private fun passing(toy: Toy, x: Double, vx: Double, vy: Double): Pair<Double, Double>? {
        if ((x - toy.x) * vx <= 0) return null
        var px = toy.x
        var py = toy.y
        var u = vx
        var w = vy
        var time = 0.0
        while ((x - px) * vx > 0 && time < 3) {
            w += GRAVITY * toy.gs * 0.008
            val k = 1 - toy.air * 0.008
            u *= k
            w *= k
            px += u * 0.008
            py += w * 0.008
            time += 0.008
        }
        return if (time >= 3) null else time to py
    }

    /** Sends [toy] off so that it is at ([x], [y]) in [seconds]. */
    fun lob(toy: Toy, x: Double, y: Double, seconds: Double) {
        val way = speedFor(toy, x, y, seconds)
        launch(toy, way.x, way.y, way.x * 0.3)
    }

    /** The speed that brings [toy] to ([x], [y]) in [seconds]. */
    private fun speedFor(toy: Toy, x: Double, y: Double, seconds: Double): ToyPoint {
        val k = toy.air
        val grip = k / (1 - exp(-k * seconds))
        val g = GRAVITY * toy.gs
        return ToyPoint((x - toy.x) * grip, g / k + (y - toy.y - g * seconds / k) * grip)
    }

    /**
     * Helps a throw that is nearly right to go through ([x], [y]); whether it will. Of all the throws that get there within [times] seconds it takes the
     * one most like what the hand did. It turns the throw by at most about [turn] degrees and changes its speed by at most about e^[power], so a throw
     * that is far off stays off and still goes where it was sent.
     */
    @Suppress("LongParameterList")
    fun aim(
        toy: Toy, x: Double, y: Double, turn: Double = 14.0, power: Double = 0.7, times: ClosedFloatingPointRange<Double> = 0.25..1.6,
    ): Boolean {
        val ahead = sign(x - toy.x)
        if (toy.vx * ahead <= 0) return false
        val hand = hypot(toy.vx, toy.vy)
        val angle = atan2(-toy.vy, toy.vx * ahead)
        var far = Double.MAX_VALUE
        var turned = 0.0
        var pushed = 0.0
        for (i in 0..AIM_STEPS) {
            val way = speedFor(toy, x, y, times.start + (times.endInclusive - times.start) * i / AIM_STEPS)
            val da = atan2(-way.y, way.x * ahead) - angle
            val dv = ln(hypot(way.x, way.y) / hand)
            val off = hypot(Math.toDegrees(da) / turn, dv / power)
            if (off < far) {
                far = off
                turned = da
                pushed = dv
            }
        }
        val part = min(1.0, 1 / far)
        val v = hand * exp(pushed * part)
        toy.vx = v * cos(angle + turned * part) * ahead
        toy.vy = -v * sin(angle + turned * part)
        return far <= 1
    }

    @Suppress("LongParameterList")
    fun fly(
        text: String, x: Double, y: Double, size: Double = 16.0, bold: Boolean = false, color: String = ACCENT, vx: Double = 0.0, vy: Double = -60.0,
        gravity: Double = 0.0, a: Double = 0.0, va: Double = 0.0, life: Double = 1.1, grow: Double = 0.0,
    ) {
        if (signs.size >= MAX_SIGNS) signs.removeFirst()
        signs += PlaySign(text, x, y, vx, vy, gravity, a, va, life, size, bold, color, grow).also { it.quiet = quiet }
    }

    /** The signs [run] sends off belong to the scenery: nobody did anything to cause them. */
    fun quietly(run: () -> Unit) {
        quiet = true
        run()
        quiet = false
    }

    /** A word that pops up and floats away. */
    fun say(text: String, x: Double, y: Double, size: Double = 26.0, color: String = ACCENT, life: Double = 1.5) =
        fly(text, x, y, size = size, bold = true, color = color, vy = -46.0, life = life)

    @Suppress("LongParameterList")
    fun burst(
        x: Double, y: Double, n: Int = 12, speed: Double = 260.0, signs: List<String> = CONFETTI, colors: List<String> = CONFETTI_COLORS, up: Double = 80.0,
        gravity: Double = 520.0, sizes: ClosedFloatingPointRange<Double> = 7.0..14.0, life: Double = 1.0,
        angles: ClosedFloatingPointRange<Double> = 0.0..2 * Math.PI,
    ) = repeat(n) {
        val angle = rnd(angles.start, angles.endInclusive)
        val v = rnd(0.35, 1.0) * speed
        fly(
            pick(signs), x, y, size = rnd(sizes.start, sizes.endInclusive), color = pick(colors), vx = cos(angle) * v, vy = sin(angle) * v - up,
            gravity = gravity, a = rnd(0.0, 360.0), va = rnd(-400.0, 400.0), life = rnd(0.7, 1.3) * life,
        )
    }

    fun score(value: String, caption: String = score.second) {
        score = value to caption
    }

    /** Colours [part]'s fill or outline as the art writes colours: `#ffd23f`, `var(--two)`. */
    fun fill(part: PlayNode, color: String) = part.fill(color, art.defs)

    fun stroke(part: PlayNode, color: String) = part.stroke(color, art.defs)

    /** The toy [name] as someone who walks about by itself, [label]led for people. */
    fun walker(name: String, label: String, rules: PlayWalkerRules = PlayWalkerRules(), setup: Toy.(PlayWalker) -> Unit = {}): PlayWalker {
        lateinit var walker: PlayWalker
        toy(name, label) {
            walker = PlayWalker(this@PlayEngine, this, rules)
            wanders = true
            setup(walker)
        }
        return walker.also { walkers += it }
    }

    /** Whether [toy] moves about by itself, so that it is never quite at rest. */
    fun walks(toy: Toy) = walkers.any { it.toy === toy }

    /** Shows the scenery [part] is in also in front of the tiles, as strongly as [how] says: the light a lantern throws on the log. */
    fun inFront(part: PlayNode, how: () -> Double) {
        art.items.firstOrNull { item -> item.node.walk().any { it === part } }?.let { fronts[it] = how }
    }

    /** How much [item] shows in front of the tiles while the user is working. */
    fun frontOf(item: PlayItem): Double = max(item.toy?.let(::toyNamed)?.takeUnless { it.inTopBar }?.front ?: 0.0, fronts[item]?.invoke() ?: 0.0)

    /** Runs a wave through the parts named `fan` in the tab bar. */
    fun crowd() {
        val fans = art.parts("fan")
        if (fans.isEmpty()) return
        tween(1.8) { u ->
            fans.forEach { fan ->
                val x = (fan.attrs["data-x"]?.toDouble() ?: 0.0) / STAGE_WIDTH
                fan.shiftTo(0.0, -7 * max(0.0, 1 - abs(u * 1.3 - 0.15 - x) * 9))
            }
        }
    }

    fun thud(v: Double = 400.0) = sound.tone(130.0, 0.14, to = 55.0, vol = (v / 5000).coerceIn(0.03, 0.2))

    // ---- Scenes ----------------------------------------------------------------------------------------------------------------------------------

    /** Goes to scene [index]; [byUser] plays its two notes. */
    fun showScene(index: Int, byUser: Boolean = false) {
        val next = index.mod(PLAY_SCENES)
        if (next == scene && !byUser) return
        scene = next
        busyUntil = t + 3
        weather.show(next)
        if (calm) art.showScene(next)
        sceneHooks.forEach { it(next) }
        if (byUser) {
            sound.tone(listOf(523.0, 587.0, 659.0, 440.0)[next], 0.5, wave = PlayWave.TRIANGLE, vol = 0.05, attack = 0.02)
            sound.tone(listOf(784.0, 880.0, 988.0, 659.0)[next], 0.7, vol = 0.04, delay = 0.09, attack = 0.02)
        }
    }

    /** Lets guest [index] come now (tests and previews; otherwise they come when they like). */
    fun visit(index: Int) = visitors.visit(index)

    // ---- Playing ---------------------------------------------------------------------------------------------------------------------------------

    /** A drag or click in progress. */
    inner class Grip internal constructor(val toy: Toy, private val start: ToyPoint, millis: Long) {
        private val dx = toy.x - start.x
        private val dy = toy.y - start.y
        private val trail = ArrayDeque(listOf(start to millis))
        private var dragged = false

        init {
            toy.press?.invoke(start)
        }

        fun move(to: ToyPoint, millis: Long) {
            busy()
            trail += to to millis
            while (trail.size > 2 && trail.first().second < millis - 90) trail.removeFirst()
            if (!dragged && hypot(to.x - start.x, to.y - start.y) > 5) {
                dragged = true
                if (toy.drag != ToyDrag.NONE) {
                    toy.held = true
                    toy.asleep = true
                    toy.springs.fill(null)
                    toy.vx = 0.0
                    toy.vy = 0.0
                    toy.va = 0.0
                    toy.grab?.invoke()
                }
            }
            if (!dragged || toy.drag == ToyDrag.NONE) return
            if (toy.drag == ToyDrag.FREE || toy.drag == ToyDrag.ACROSS) toy.x = (to.x + dx).coerceIn(toy.dragX)
            if (toy.drag == ToyDrag.FREE || toy.drag == ToyDrag.UPDOWN) toy.y = (to.y + dy).coerceIn(toy.dragY)
            toy.move?.invoke(to)
        }

        fun release(millis: Long) {
            busy()
            if (!dragged || toy.drag == ToyDrag.NONE) {
                toy.tap?.invoke(trail.last().first)
                return
            }
            toy.held = false
            val (from, t0) = trail.first()
            val (to, t1) = trail.last()
            val seconds = max(0.016, (t1 - t0) / 1000.0)
            val stale = millis - t1 > 120
            var vx = if (stale) 0.0 else (to.x - from.x) / seconds
            var vy = if (stale) 0.0 else (to.y - from.y) / seconds
            val v = hypot(vx, vy)
            if (v > toy.cap) {
                vx *= toy.cap / v
                vy *= toy.cap / v
            }
            if (toy.phys) {
                launch(toy, vx, vy, vx * 0.3)
                toy.comeback?.let { returnLater(toy, it + 3) { !toy.held && !toy.hopping } }
            }
            if (toy.springy) springHome(toy)
            toy.drop?.invoke(ToyThrow(to.x, to.y, vx, vy))
        }

        /** The press was taken away (the window lost the pointer): put the toy down without throwing it. */
        fun cancel() {
            toy.held = false
            if (toy.phys) launch(toy, 0.0, 0.0, 0.0) else springHome(toy)
        }
    }

    @Suppress("SpreadOperator")
    private fun springHome(toy: Toy) = spring(toy, *ToyValue.entries.map { it to homeOf(toy, it) }.toTypedArray())

    fun launch(toy: Toy, vx: Double, vy: Double, va: Double) {
        toy.vx = vx
        toy.vy = vy
        toy.va = va
        toy.asleep = false
        toy.still = 0.0
    }

    fun grip(toy: Toy, at: ToyPoint, millis: Long): Grip {
        busy()
        return Grip(toy, at, millis)
    }

    private fun busy() {
        busyUntil = t + 7
        playedUntil = busyUntil
    }

    /** Keeps the frames coming while a game waits for the player, also when nothing moves. */
    fun stayAwake() = busy()

    private fun returnLater(toy: Toy, seconds: Double, ready: () -> Boolean) {
        val id = ++toy.restId
        after(seconds) { if (toy.restId == id && ready()) home(toy) }
    }

    /** Something a person set going is still moving, so frames are needed even when everything else is calm or paused. */
    val lively: Boolean
        get() = tweens.isNotEmpty() || signs.any { !it.quiet } || t < busyUntil || toys.any { it.moving || it.front > 0.0 } || art.staged.any(::fading) ||
            (calm && walkers.any { it.busy })

    private fun fading(node: PlayNode) = !calm && node.sceneAlpha != (if (scene in node.scenes!!) 1f else 0f)

    /** Moves everything on by [seconds]. */
    fun step(seconds: Double) {
        val dt = seconds.coerceIn(0.0, 0.05)
        t += dt
        timers.filter { it.at <= t }.forEach { timer ->
            timers.remove(timer)
            if (!timer.cancelled) timer.run()
        }
        for (tween in tweens.toList()) {
            if (tween.cancelled) {
                tweens.remove(tween)
                continue
            }
            val u = ((t - tween.from) / tween.seconds).coerceIn(0.0, 1.0)
            tween.frame(u)
            if (u >= 1.0) {
                tweens.remove(tween)
                tween.done?.invoke()
            }
        }
        toys.toList().forEach { toy ->
            if (toy.held) return@forEach
            if (toy.phys && !toy.asleep) fall(toy, dt) else if (toy.sprung) swing(toy, dt)
        }
        walkers.forEach { it.step(dt) }
        if (!calm || t < busyUntil) {
            ticks.forEach { it(dt, t) }
            weather.step(dt, t, pointer)
        }
        fade(dt)
        signs.removeAll { sign ->
            sign.age += dt
            sign.vy += sign.gravity * dt
            sign.x += sign.vx * dt
            sign.y += sign.vy * dt
            sign.a += sign.va * dt
            sign.age >= sign.life
        }
        toys.forEach { toy ->
            comeForward(toy, dt)
            toy.pose()
        }
    }

    private fun fade(dt: Double) {
        if (calm) return
        val part = (dt / SCENE_FADE_SEC).toFloat()
        art.staged.forEach { node ->
            node.sceneAlpha = if (scene in node.scenes!!) min(1f, node.sceneAlpha + part) else max(0f, node.sceneAlpha - part)
        }
    }

    // A toy that is held or flying shows in front of the tiles; one that has come to rest sinks back behind them.
    private fun comeForward(toy: Toy, dt: Double) {
        if (toy.inner || dt <= 0.0) return
        // A toy that was put somewhere else at once did not fly there.
        val way = hypot(toy.x - toy.lastX, toy.y - toy.lastY)
        val v = if (way > PUT_ELSEWHERE) 0.0 else way / dt
        toy.lastX = toy.x
        toy.lastY = toy.y
        toy.speed = max(v, toy.speed * max(0.0, 1 - dt * 2.5))
        // Those who move by themselves come out only right after the player did something: nobody should run over the log unasked.
        val out = (toy.playable || toy.flies) && toy.speed >= FRONT_SPEED && (t < playedUntil || !toy.wanders)
        val want = if (toy.held || out) 1.0 else 0.0
        toy.front += (want - toy.front) * min(1.0, dt * (if (want > toy.front) 12 else 4))
        if (abs(want - toy.front) < 0.012) toy.front = want
    }

    private fun swing(toy: Toy, dt: Double) {
        val h = dt / 2
        for (value in ToyValue.entries) {
            val s = toy.springs[value.ordinal] ?: continue
            repeat(2) {
                s.speed += ((s.to - toy[value]) * s.k - s.speed * s.c) * h
                toy[value] = toy[value] + s.speed * h
            }
            val small = if (value == ToyValue.SX || value == ToyValue.SY) 0.002 else 0.06
            if (abs(s.speed) <= small * 14 && abs(s.to - toy[value]) <= small) {
                toy[value] = s.to
                toy.springs[value.ordinal] = null
            }
        }
    }

    private fun fall(toy: Toy, dt: Double) {
        val steps = ceil(hypot(toy.vx, toy.vy) * dt / (toy.r * 0.45)).coerceIn(1.0, 10.0).toInt()
        val h = dt / steps
        var ground = false
        repeat(steps) {
            toy.vy += GRAVITY * toy.gs * h
            val k = max(0.0, 1 - toy.air * h)
            toy.vx *= k
            toy.vy *= k
            val before = toy.y
            toy.x += toy.vx * h
            toy.y += toy.vy * h
            toy.a += toy.va * h
            if (keepInside(toy, before)) ground = true
            hitWalls(toy)
            if (toy.group != null) hitOthers(toy)
        }
        if (ground) {
            toy.vx *= max(0.0, 1 - toy.fric * dt)
            toy.vx -= sign(toy.vx) * min(abs(toy.vx), 45 * dt)
            if (toy.rolls) toy.va = toy.vx / toy.r * 57.3
        }
        toy.step?.invoke(dt)
        if (abs(toy.vx) < 9 && abs(toy.vy) < 30 && ground) settle(toy, dt) else toy.still = 0.0
    }

    private fun settle(toy: Toy, dt: Double) {
        toy.still += dt
        if (toy.still <= 0.35) return
        toy.asleep = true
        toy.vx = 0.0
        toy.vy = 0.0
        toy.va = 0.0
        toy.rest?.invoke()
        toy.comeback?.let { seconds ->
            returnLater(toy, seconds) { toy.asleep && !toy.held && !toy.hopping && hypot(toy.x - toy.home.x, toy.y - toy.home.y) > 6 }
        }
    }

    /** Keeps [toy] in the window and lands it on the floor or a tile; whether it stands on something. */
    private fun keepInside(toy: Toy, before: Double): Boolean {
        val r = toy.r
        if (toy.x < WALL_LEFT + r) {
            toy.x = WALL_LEFT + r
            toy.vx = abs(toy.vx) * toy.bounce
            toy.bump?.invoke(ToyBump.WALL, abs(toy.vx))
        }
        if (toy.x > WALL_RIGHT - r) {
            toy.x = WALL_RIGHT - r
            toy.vx = -abs(toy.vx) * toy.bounce
            toy.bump?.invoke(ToyBump.WALL, abs(toy.vx))
        }
        if (toy.y < CEILING + r) {
            toy.y = CEILING + r
            toy.vy = abs(toy.vy) * toy.bounce
            toy.bump?.invoke(ToyBump.TOP, toy.vy)
        }
        val ledge = if (toy.vy <= 0 || toy.noLedge) null else (boards + ledges).firstOrNull { it.catches(toy, before) }
        val floor = if (toy.y > FLOOR - r) FLOOR else ledge?.y ?: return false
        val speed = toy.vy
        toy.y = floor - r
        toy.vy = if (speed > 90) -speed * toy.bounce else 0.0
        if (speed > 90) toy.bump?.invoke(ToyBump.FLOOR, speed)
        return true
    }

    private fun hitWalls(toy: Toy) {
        for (wall in walls) {
            if (!wall.off && (wall.only == null || wall.only == toy.name)) hitWall(toy, wall)
        }
    }

    private fun hitWall(toy: Toy, wall: PlayWall) {
        val dx = wall.x1 - wall.x0
        val dy = wall.y1 - wall.y0
        val u = (((toy.x - wall.x0) * dx + (toy.y - wall.y0) * dy) / max(1.0, dx * dx + dy * dy)).coerceIn(0.0, 1.0)
        val ex = toy.x - (wall.x0 + dx * u)
        val ey = toy.y - (wall.y0 + dy * u)
        val d = max(0.001, hypot(ex, ey))
        val reach = toy.r + WALL_THICKNESS
        if (d >= reach) return
        val nx = ex / d
        val ny = ey / d
        val vn = toy.vx * nx + toy.vy * ny
        toy.x += nx * (reach - d)
        toy.y += ny * (reach - d)
        if (vn < 0) {
            toy.vx -= (1 + wall.bounce) * vn * nx
            toy.vy -= (1 + wall.bounce) * vn * ny
            if (vn < -60) wall.hit?.invoke(toy, -vn)
        }
    }

    private fun hitOthers(toy: Toy) {
        for (other in toys) {
            if (other !== toy && other.group == toy.group && !other.held && !other.hopping) hit(toy, other)
        }
    }

    private fun hit(toy: Toy, other: Toy) {
        val ex = toy.x - other.x
        val ey = toy.y - other.y
        val d = max(0.001, hypot(ex, ey))
        val reach = toy.r + other.r
        if (d >= reach) return
        val nx = ex / d
        val ny = ey / d
        val vn = (toy.vx - other.vx) * nx + (toy.vy - other.vy) * ny
        val sum = toy.mass + other.mass
        toy.x += nx * (reach - d) * other.mass / sum
        toy.y += ny * (reach - d) * other.mass / sum
        other.x -= nx * (reach - d) * toy.mass / sum
        other.y -= ny * (reach - d) * toy.mass / sum
        if (vn >= 0) return
        val j = 1.75 * vn / sum
        toy.vx -= j * other.mass * nx
        toy.vy -= j * other.mass * ny
        launch(other, other.vx + j * toy.mass * nx, other.vy + j * toy.mass * ny, other.va)
        if (vn < -40) toy.knock?.invoke(other, -vn)
    }

    companion object {
        const val ACCENT = "accent"
        const val FLOOR = 894.0
        const val GRAVITY = 1700.0
        private const val AIM_STEPS = 40
        private const val WALL_LEFT = 6.0
        private const val WALL_RIGHT = 1594.0
        private const val CEILING = 70.0
        private const val WALL_THICKNESS = 3.0
        private const val FRONT_SPEED = 150.0
        private const val PUT_ELSEWHERE = 250.0
        private const val SCENE_FADE_SEC = 1.1
        private const val MAX_SIGNS = 70
        val CONFETTI = listOf("■", "●", "▲")

        /** A palette token of the theme, or a plain `#rrggbb`. */
        val CONFETTI_COLORS = listOf(ACCENT, "two", "#ffd23f", "#ffffff")
    }
}
