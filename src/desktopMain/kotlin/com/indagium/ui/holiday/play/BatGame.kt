// The field's coordinates are the art's; speeds and times were tuned by playing and by simulated matches.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** What tells baseball and cricket apart. */
@Suppress("LongParameterList")
internal class BatStyle(
    /** Where bat and ball meet. */
    val plate: Double,
    /** How far the bat turns in a swing. */
    val swing: Double,
    /** The box a pitch of the player's has to pass: its middle and its upper and lower edge. */
    val zoneX: Double,
    val zone: ClosedFloatingPointRange<Double>,
    /** A pitch near the edge of the box is harder to hit. */
    val corners: Boolean,
    /** The height of a rival's pitch at 0..1 of its way, for a pitch off by a few units. */
    val path: (Double, Double) -> Double,
    val knock: Double,
    val big: String,
    val small: String,
    val missed: String,
    val struckOut: String,
    val wide: String,
    val hints: List<PlayHint>,
    val batterLabel: String,
    val pitcherLabel: String,
)

/**
 * Bat and ball. The player bats: a press brings a pitch, the next one swings, and timing is all. Or presses the pitcher and throws the ball at the box
 * beside the batter, who hits fast and well placed ones less often. Both count in one match.
 */
@Suppress("TooManyFunctions")
internal abstract class BatGame(play: PlayEngine, private val style: BatStyle) : SportGame(play, style.hints) {
    /** What the ball is doing: in the pitcher's hand, on its way (thrown by the rival or the player), or done with. */
    private enum class State { HAND, WINDUP, PITCHED, THROWN, DONE }

    protected val bat = play.toy("bat")
    private val pitcher = play.toy("pitcher", style.pitcherLabel) { tap = { pitch() } }
    private val arm = play.toy("arm")
    private val box = play.part("zone")
    private var state = State.HAND
    private var flight: PlayTween? = null

    /** When the bat is ready for another swing. */
    private var rested = 0.0

    /** How fast the rival's pitch goes, stage units a second. */
    private var pace = 1.0

    /** What the batter will do with the player's pitch, and what became of it. */
    private var hits = false
    private var swung = false
    private val ball = play.toy("ball", "Ball") {
        phys = true
        bounce = 0.55
        air = 0.1
        tap = { if (!defending) swing() }
        grab = { if (state != State.HAND) asleep = true }
        drop = { thrown -> throwAt(thrown.vx) }
        bump = { what, v -> if (what == ToyBump.FLOOR && v > 200) play.thud(v) }
        step = { follow() }
        rest = { if (state == State.THROWN) lost() }
    }

    init {
        play.toy("batter", style.batterLabel) { tap = { swing() } }
        inHand()
    }

    /** What happens at the batter's end when a ball gets past them; [bowled] when it was in the box. */
    protected open fun past(bowled: Boolean) = Unit

    override fun ready(): Boolean = pointerIn(if (defending) 900.0..1600.0 else 0.0..640.0) != null

    override fun takePlaces() {
        flight?.cancel()
        flight = null
        play.spring(arm, ToyValue.A to 0.0)
        box.opacity = if (defending) 1f else 0f
        inHand()
    }

    /** The ball is back with the pitcher; it only shows when the player is to throw it. */
    private fun inHand() {
        state = State.HAND
        ball.asleep = true
        ball.x = ball.home.x
        ball.y = ball.home.y
        ball.vx = 0.0
        ball.vy = 0.0
        ball.restId++
        ball.drag = if (defending) ToyDrag.FREE else ToyDrag.NONE
        ball.noLedge = defending
        ball.sx = if (defending) 1.0 else HIDDEN
        ball.sy = ball.sx
        swung = false
    }

    // ---- The player bats -------------------------------------------------------------------------------------------------------------------------

    private fun wind(done: () -> Unit) {
        play.wobble(pitcher, ToyValue.SY to -1.4)
        play.tween(0.5, {
            play.tween(0.16, {
                play.spring(arm, ToyValue.A to 0.0)
                done()
            }) { u -> arm.a = -200 + 260 * u }
        }) { u -> arm.a = -200 * play.ease(u) }
    }

    private fun serve() {
        if (state != State.HAND) return
        state = State.WINDUP
        wind {
            if (state != State.WINDUP) return@wind
            state = State.PITCHED
            ball.sx = 1.0
            ball.sy = 1.0
            play.sound.noise(0.12, 1400.0, vol = 0.08)
            // A fast one, a normal one or a slow one; faster in general as the match goes on.
            val seconds = play.pick(listOf(1.0, 1.25, 1.25, 1.6)) * play.rnd(0.94, 1.06) - 0.015 * match.tally.played
            val off = play.rnd(-14.0, 14.0)
            val end = style.plate - 190
            pace = (ball.home.x - end) / seconds
            flight = play.tween(seconds, { if (state == State.PITCHED) letBy() }) { u ->
                ball.x = ball.home.x + (end - ball.home.x) * u
                ball.y = style.path(u, off)
                ball.a -= 14
            }
        }
    }

    private fun swing() {
        if (defending) {
            take(defend = false)
            return
        }
        if (play.t < rested) return
        if (state == State.HAND) {
            board.understood()
            serve()
            return
        }
        rested = play.t + 0.38
        swingBat()
        play.after(0.05) { if (state == State.PITCHED) meet() }
    }

    protected fun swingBat() {
        play.sound.noise(0.12, 700.0, vol = 0.1)
        play.tween(0.13, { play.spring(bat, ToyValue.A to bat.home.a, k = 90.0, c = 12.0) }) { u -> bat.a = bat.home.a + style.swing * u }
    }

    private fun meet() {
        val late = abs(ball.x - style.plate) / pace
        if (late > FOUL_SEC) return
        flight?.cancel()
        state = State.DONE
        play.sound.tone(style.knock, 0.09, to = style.knock * 0.5, wave = PlayWave.SQUARE, vol = 0.08)
        play.sound.noise(0.07, 2600.0, vol = 0.25)
        play.burst(ball.x, ball.y, n = 8, signs = listOf("✦"), colors = listOf("#ffffff", "two"), life = 0.5)
        if (late > HIT_SEC) {
            // Only just touched: it flies off backwards and the pitch is thrown again.
            play.say("Foul, once more", 300.0, 640.0, size = 22.0, color = "text2")
            play.launch(ball, -play.rnd(200.0, 500.0), -760.0, -700.0)
            again()
            return
        }
        val clean = 1 - late / HIT_SEC
        val far = clean > 0.55
        play.launch(ball, 900 + 900 * clean, -700 - 620 * clean, 700.0)
        play.say(if (far) style.big else style.small, 300.0, 640.0, size = if (far) 40.0 else 28.0)
        if (far) {
            play.crowd()
            play.sound.noise(1.4, 700.0, vol = 0.09, attack = 0.3)
            play.after(0.7) { play.burst(800.0, 90.0, n = 24) }
        }
        // A home run and a base hit both win the ball; the table tells them apart.
        end(if (far) PlayRound.SCORED else PlayRound.SAVED)
    }

    private fun letBy() {
        state = State.DONE
        past(bowled = true)
        play.say(style.missed, 110.0, 700.0, color = "text2")
        play.thud(700.0)
        end(PlayRound.LOST)
    }

    // ---- The player pitches ----------------------------------------------------------------------------------------------------------------------

    private fun pitch() {
        if (!defending) {
            take(defend = true)
            play.say("You pitch!", 1400.0, 640.0, size = 22.0, color = "two")
            play.fly("Throw the ball at the box", 1330.0, 700.0, size = 18.0, bold = true, vy = -8.0, life = 3.0)
            return
        }
        // A press on the pitcher throws one for the player, no better than that.
        if (state != State.HAND || ball.held) return
        state = State.WINDUP
        wind {
            if (state != State.WINDUP) return@wind
            play.launch(ball, -play.rnd(900.0, 1700.0), -play.rnd(120.0, 420.0), -700.0)
            throwAt(ball.vx)
        }
    }

    private fun throwAt(speed: Double) {
        if (!defending) return
        if (speed > -250 || ball.x < 900) {
            inHand()
            return
        }
        state = State.THROWN
        ball.locked = true
        ball.va = -700.0
        play.sound.noise(0.12, 1400.0, vol = 0.1)
        val middle = (style.zone.start + style.zone.endInclusive) / 2
        val half = (style.zone.endInclusive - style.zone.start) / 2
        val height = play.heightAt(ball, style.zoneX) ?: middle
        play.aim(ball, style.zoneX, height.coerceIn(style.zone))
        val corner = if (style.corners) (abs((play.heightAt(ball, style.zoneX) ?: middle) - middle) / half).coerceIn(0.0, 1.0) else 0.5
        // The faster and the nearer to an edge, the less often the batter gets it.
        val chance = 0.86 - 0.4 * ((hypot(ball.vx, ball.vy) - 700) / 1500).coerceIn(0.0, 1.0) - 0.2 * corner
        hits = play.rnd(0.0, 1.0) < max(0.08, chance)
    }

    private fun follow() {
        if (state != State.THROWN) return
        val inside = ball.y in (style.zone.start - ball.r)..(style.zone.endInclusive + ball.r)
        if (!swung && ball.x < style.plate + 90) {
            swung = true
            if (inside) swingBat()
        }
        if (inside && hits && ball.x < style.plate + 14) {
            state = State.DONE
            play.launch(ball, play.rnd(800.0, 1500.0), -play.rnd(600.0, 1100.0), 700.0)
            play.sound.tone(style.knock, 0.09, to = style.knock * 0.5, wave = PlayWave.SQUARE, vol = 0.08)
            play.sound.noise(0.07, 2600.0, vol = 0.25)
            play.say("They hit it", 300.0, 640.0, color = "text2")
            end(PlayRound.LOST)
        } else if (ball.x < style.zoneX) {
            state = State.DONE
            past(bowled = inside)
            play.say(if (inside) style.struckOut else style.wide, 200.0, 690.0, size = 28.0, color = if (inside) "two" else "text2")
            if (inside) {
                play.crowd()
                play.thud(900.0)
            }
            end(if (inside) PlayRound.SAVED else PlayRound.LOST)
        }
    }

    /** The player's pitch never got there. */
    private fun lost() {
        state = State.DONE
        play.say("Too short", ball.x.coerceIn(100.0, 1400.0), ball.y - 40, size = 20.0, color = "text2")
        end(PlayRound.LOST)
    }

    // ---- The next ball ---------------------------------------------------------------------------------------------------------------------------

    private fun end(round: PlayRound) {
        if (board.count(round)) {
            // The last ball may still fly for a while.
            play.after(AFTER_SEC) { if (state == State.DONE) stop() }
        } else {
            again()
        }
    }

    private fun again() = later(AFTER_SEC) {
        ball.locked = false
        inHand()
        if (!defending) whenReady(0.3) { serve() }
    }

    private companion object {
        /** Too small to see: the ball is in the pitcher's paw. */
        const val HIDDEN = 0.001

        /** So far off the right moment, a swing still hits, or only just touches the ball. */
        const val HIT_SEC = 0.1
        const val FOUL_SEC = 0.15
        const val AFTER_SEC = 1.7
    }
}

/** Baseball: a bear bats, a mole pitches. */
internal class BaseballGame(play: PlayEngine) : BatGame(
    play,
    BatStyle(
        plate = 232.0, swing = 190.0, zoneX = 232.0, zone = 756.0..860.0, corners = true,
        path = { u, off -> 830 - 30 * u - 280 * u * (1 - u) + off * u }, knock = 900.0,
        big = "HOME RUN!", small = "Base hit", missed = "Strike", struckOut = "Strike!", wide = "Outside the box",
        hints = listOf(PlayHint("Press, then press again to swing", 170.0, 742.0), PlayHint("Press to pitch", 1440.0, 752.0, "two")),
        batterLabel = "Bear batter: press for a ball, press again to swing", pitcherLabel = "Mole pitcher: press to pitch yourself",
    ),
) {
    init {
        play.toy("cap", "Cap") { tap = { play.wobble(this, ToyValue.A to 180.0, k = 140.0, c = 4.0) } }
        play.toy("gum", "Gum machine") {
            tap = {
                play.wobble(this, ToyValue.A to 90.0, k = 260.0, c = 7.0)
                for (i in 0 until 3) play.after(i * 0.12) {
                    val color = play.pick(listOf("#ff6b6b", "#ffd23f", "#4fc3f7", "#81c784"))
                    play.fly("●", 256.0, 536.0, size = 17.0, color = color, vx = play.rnd(-90.0, 60.0), gravity = 900.0, life = 0.9)
                    play.sound.tone(700.0 + i * 160, 0.08, vol = 0.05)
                }
            }
        }
        play.toy("nuts", "Peanuts") {
            tap = {
                play.wobble(this, ToyValue.SY to -3.0, ToyValue.SX to 2.0)
                play.burst(40.0, 836.0, n = 9, speed = 240.0, signs = listOf("●"), colors = listOf("#d9a35a", "#c48a42"), up = 160.0, sizes = 9.0..13.0)
                play.sound.noise(0.12, 3000.0, vol = 0.08)
            }
        }
    }
}

/** Cricket: a tiger bats before the stumps, an elephant bowls. */
internal class CricketGame(play: PlayEngine) : BatGame(
    play,
    BatStyle(
        plate = 214.0, swing = -170.0, zoneX = 56.0, zone = 806.0..890.0, corners = false,
        path = { u, off -> if (u < 0.7) 780 + 104 * (u / 0.7) * (u / 0.7) else 884 - sin((u - 0.7) / 0.3 * 0.557 * PI) * 60 + off * (u - 0.7) * 3 },
        knock = 640.0, big = "SIX!", small = "Four!", missed = "Bowled!", struckOut = "Bowled!", wide = "Wide",
        hints = listOf(PlayHint("Press, then press again to swing", 170.0, 742.0), PlayHint("Press to bowl", 1440.0, 732.0, "two")),
        batterLabel = "Tiger batter: press for a ball, press again to swing", pitcherLabel = "Elephant bowler: press to bowl yourself",
    ),
) {
    private val stumps = List(3) { play.toy("st$it") }
    private val bails = List(2) { play.toy("ba$it") }
    private var fallen = false

    init {
        play.toy("stumps", "Stumps") { tap = { tumble() } }
        play.toy("tea", "Tea") {
            tap = {
                play.wobble(this, ToyValue.A to 70.0, k = 240.0, c = 6.0)
                play.sound.tone(2100.0, 0.25, vol = 0.05)
                repeat(4) { i ->
                    play.fly("●", 232.0 + i * 5, 470.0, size = 10.0, color = "dim", vx = play.rnd(-14.0, 14.0), vy = -40.0 - i * 9, life = 1.4)
                }
            }
        }
        val flags = mutableListOf<Toy>()
        repeat(FLAGS) { i ->
            flags += play.toy("bunt$i", "Bunting") {
                tap = {
                    flags.forEachIndexed { k, flag -> play.after(abs(k - i) * 0.03) { play.wobble(flag, ToyValue.A to 260.0, k = 180.0, c = 5.0) } }
                    play.sound.tone(900.0 + i * 30, 0.15, vol = 0.05)
                }
            }
        }
    }

    override fun past(bowled: Boolean) {
        if (bowled) tumble()
    }

    private fun tumble() {
        if (fallen) return
        fallen = true
        play.sound.tone(520.0, 0.1, wave = PlayWave.TRIANGLE, vol = 0.12)
        play.sound.tone(700.0, 0.12, wave = PlayWave.TRIANGLE, vol = 0.1, delay = 0.06)
        stumps.zip(listOf(-34.0, -12.0, 26.0)).forEach { (stump, turn) -> play.spring(stump, ToyValue.A to turn, k = 160.0, c = 9.0) }
        bails.zip(listOf(-40.0, 46.0)).forEach { (bail, dx) -> play.hop(bail, bail.home.x + dx, -2.0, 70.0, 0.6) }
        play.after(1.5) {
            stumps.forEach { play.spring(it, ToyValue.A to 0.0) }
            bails.forEach { play.hop(it, it.home.x, it.home.y, 40.0, 0.5) }
            play.after(0.6) { fallen = false }
        }
    }

    private companion object {
        const val FLAGS = 26
    }
}
