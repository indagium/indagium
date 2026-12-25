// The keyboard's measures, the tunes and the sounds are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/** A piano that writes what is played on the staff in the tab bar, a cat who walks over the keys, a metronome and three old tunes. */
@Suppress("TooManyFunctions")
internal class PianoPlay(private val play: PlayEngine) {
    /** A note on its way along the staff. */
    private class Head(val node: PlayNode) {
        var on = false
        var x = 0.0
        var y = 0.0
    }

    /** A tune being played, until [over]. */
    private class Player(val tune: Int) {
        var over = false
    }

    private val sound = play.sound
    private val kit = MusicKit(play)
    private val heads = play.art.parts("nh").map(::Head)
    private var nextHead = 0
    private var played = 0
    private var last: Int? = null
    private var bpm = 133
    private var struck = 0.0
    private var side = 1
    private val clicks = PlayClock(play, bpm.toDouble(), 1) { i ->
        sound.tone(if (i % 4 == 0) 1900.0 else 1400.0, 0.04, wave = PlayWave.SQUARE, vol = 0.05)
        struck = play.t
        side = if (i % 2 == 0) -1 else 1
    }
    private val arm = play.toy("arm")
    private var height = 70.0
    private val weight = play.toy("weight", "Metronome weight: drag it for the tempo") {
        drag = ToyDrag.OWN
        tap = { if (clicks.on) clicks.stop() else clicks.start() }
        move = { at ->
            height = (874 - at.y).coerceIn(34.0, 112.0)
            bpm = (196 - (height - 34) * 1.74).roundToInt()
            clicks.bpm = bpm.toDouble()
            play.score("$bpm", "beats a minute")
        }
    }
    private var player: Player? = null
    private var strolling = false
    private var stepped = -1
    private val strolls = PlayWalkerRules(walk = 34.0, stride = 30.0, from = 14.0, to = 292.0, think = ::catThinks)
    private val cat = play.walker("cat", "Cat: let it walk on the keys", strolls) { cat ->
        tap = { if (!strolling && !cat.away) stroll(cat) }
    }

    init {
        play.score("0", "notes played")
        play.toy("keys", "Piano keyboard") {
            drag = ToyDrag.OWN
            press = { at ->
                last = null
                touch(at)
            }
            move = ::touch
        }
        play.toy("metro", "Metronome") { tap = { if (clicks.on) clicks.stop() else clicks.start() } }
        repeat(3) { i ->
            play.toy("tune$i", "Scroll: ${NAMES[i]}") {
                tap = {
                    play.wobble(this, A to 70.0, k = 200.0, c = 6.0)
                    choose(i)
                }
            }
        }
        repeat(2, ::candle)
        play.tick { dt, t ->
            if (strolling && cat.state == PlayWalker.State.GO) tread()
            swingArm(dt, t)
            heads.filter { it.on }.forEach { run(it, dt) }
        }
    }

    private fun candle(i: Int) = play.toy("can$i", "Candle") {
        val wick = part("wick")
        tap = {
            val lit = wick.opacity == 0f
            wick.opacity = if (lit) 1f else 0f
            sound.noise(0.2, if (lit) 2400.0 else 800.0, vol = 0.08)
        }
    }

    private fun strike(key: Int, vol: Double = 0.2, seconds: Double = 1.7) {
        sound.pluck(note(key), vol = vol, soft = 0.95, seconds = seconds)
        sound.tone(note(key), seconds * 0.5, vol = vol * 0.34, attack = 0.003)
        play.art.parts("k$key").firstOrNull()?.let { node ->
            play.fill(node, if (key in WHITE) "#e8c98a" else "#d86a5c")
            play.after(0.16) { play.fill(node, node.attrs.getValue("fill")) }
        }
        val line = LINES[key % 12] + (key / 12 - 5) * 7
        heads[nextHead++ % heads.size].run {
            on = true
            x = 1512.0
            y = (31 - line * 1.9).coerceIn(5.0, 31.0)
        }
    }

    private fun keyAt(at: ToyPoint): Int? {
        if (at.y !in 760.0..900.0) return null
        val black = if (at.y < 846) BLACK.firstOrNull { (i, _) -> abs(at.x - (9 + (i + 1) * KEY)) < 7 } else null
        return black?.second ?: WHITE.getOrNull(floor((at.x - 9) / KEY).toInt())
    }

    private fun touch(at: ToyPoint) {
        val key = keyAt(at)
        if (key == last) return
        last = key ?: return
        strike(key)
        played++
        play.score("$played", if (played == 1) "note played" else "notes played")
        if (played % 12 == 0) kit.quaver(60 + at.x % 200, 740.0)
    }

    // The notes run from right to left and skip the gap in the middle, where the window's name stands on the canvas.
    private fun run(head: Head, dt: Double) {
        head.x -= dt * 62
        if (head.x < 860 && head.x > 742) head.x = 742.0
        head.on = head.x >= 98
        head.node.opacity = if (head.on) 1f else 0f
        head.node.shiftTo(head.x, head.y)
    }

    private fun swingArm(dt: Double, t: Double) {
        arm.a = if (clicks.on) cos(((t - struck) / (60 / clicks.bpm)).coerceIn(0.0, 1.0) * PI) * 24 * side else arm.a * exp(-dt * 4)
        val r = Math.toRadians(arm.a - 90)
        weight.x = 1440 + cos(r) * height
        weight.y = 874 + sin(r) * height
        weight.a = arm.a
    }

    private fun choose(tune: Int) {
        val before = player
        before?.over = true
        player = null
        if (before?.tune == tune) {
            play.score("Shh", "the piano rests")
            return
        }
        play.score("♪", NAMES[tune])
        player = Player(tune).also { go(it, 0) }
    }

    private fun go(player: Player, k: Int) {
        if (player.over) return
        play.stayAwake()
        val (key, beats) = TUNES[player.tune].getOrNull(k) ?: run {
            this.player = null
            play.score("Bravo", "the cat approves")
            play.fly("♥", cat.x, cat.y - 80, size = 20.0, color = "#ff8a8a")
            return
        }
        strike(key, 0.2, 0.7 + beats * 0.8)
        if (k % 2 == 0) sound.tone(note(key - 12), 0.4 * beats, vol = 0.04)
        if (k % 5 == 4) kit.quaver(156.0, 740.0)
        play.after(beats * 60 / bpm) { go(player, k + 1) }
    }

    private fun catThinks(cat: PlayWalker) = when {
        play.chance(0.5) -> cat.stay("sleep", play.rnd(6.0, 12.0))
        play.chance(0.5) -> cat.stay("sit", 4.0)
        else -> cat.go(play.rnd(30.0, 284.0))
    }

    // Down onto the keys, along them and up again.
    private fun stroll(cat: PlayWalker) {
        strolling = true
        sound.tone(640.0, 0.3, to = 900.0, wave = PlayWave.SAW, vol = 0.05, cut = 1700.0)
        cat.jump(20.0, 826.0, 50.0, 0.55) {
            listOf(60, 62, 64).forEach { strike(it, 0.14) }
            cat.go(292.0, 74.0) {
                cat.jump(cat.toy.home.x, cat.toy.home.y, 120.0, 0.7) {
                    strolling = false
                    cat.stay("sit", 5.0)
                }
            }
        }
    }

    private fun tread() {
        val i = floor((cat.x + 14) / KEY).toInt().coerceIn(0, 13)
        if (i == stepped) return
        stepped = i
        strike(WHITE[i] + if (play.chance(0.3)) 1 else 0, 0.16)
        if (play.chance(0.4)) strike(WHITE[(i - 2).coerceAtLeast(0)], 0.12)
    }

    private companion object {
        /** The width of a white key. */
        const val KEY = 21.0
        val WHITE = listOf(60, 62, 64, 65, 67, 69, 71, 72, 74, 76, 77, 79, 81, 83)

        /** The black keys and the white one each stands behind. */
        val BLACK = listOf(0 to 61, 1 to 63, 3 to 66, 4 to 68, 5 to 70, 7 to 73, 8 to 75, 10 to 78, 11 to 80, 12 to 82)

        /** The line of the staff of each of the twelve keys. */
        val LINES = listOf(0, 0, 1, 1, 2, 3, 3, 4, 4, 5, 5, 6)
        val NAMES = listOf("Ode to Joy", "Minuet in G", "Cradle Song")

        /** Long out of copyright: keys and beats. */
        val TUNES = listOf(
            listOf(
                64 to 1.0, 64 to 1.0, 65 to 1.0, 67 to 1.0, 67 to 1.0, 65 to 1.0, 64 to 1.0, 62 to 1.0, 60 to 1.0, 60 to 1.0, 62 to 1.0, 64 to 1.0, 64 to 1.5,
                62 to 0.5, 62 to 2.0, 64 to 1.0, 64 to 1.0, 65 to 1.0, 67 to 1.0, 67 to 1.0, 65 to 1.0, 64 to 1.0, 62 to 1.0, 60 to 1.0, 60 to 1.0, 62 to 1.0,
                64 to 1.0, 62 to 1.5, 60 to 0.5, 60 to 2.0,
            ),
            listOf(
                74 to 1.0, 67 to 0.5, 69 to 0.5, 71 to 0.5, 72 to 0.5, 74 to 1.0, 67 to 1.0, 67 to 1.0, 76 to 1.0, 72 to 0.5, 74 to 0.5, 76 to 0.5, 78 to 0.5,
                79 to 1.0, 67 to 1.0, 67 to 1.0, 72 to 1.0, 74 to 0.5, 72 to 0.5, 71 to 0.5, 69 to 0.5, 71 to 1.0, 72 to 0.5, 71 to 0.5, 69 to 0.5, 67 to 0.5,
                66 to 1.0, 67 to 0.5, 69 to 0.5, 71 to 0.5, 67 to 0.5, 69 to 3.0,
            ),
            listOf(
                64 to 0.5, 64 to 0.5, 67 to 2.0, 64 to 0.5, 64 to 0.5, 67 to 2.0, 64 to 0.5, 67 to 0.5, 72 to 1.0, 71 to 1.0, 69 to 1.0, 69 to 1.0, 67 to 1.0,
                62 to 0.5, 64 to 0.5, 65 to 1.0, 62 to 1.0, 62 to 0.5, 64 to 0.5, 65 to 2.0, 62 to 0.5, 65 to 0.5, 71 to 0.5, 69 to 0.5, 67 to 1.0, 71 to 1.0,
                72 to 2.0,
            ),
        )
    }
}
