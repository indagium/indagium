// The drums' tuning, the sun's arc and the places are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A plain with three drums, an elephant who drums a phrase for you to play back, a sun to drag along its arc, a hippo and a weaver bird. */
@Suppress("TooManyFunctions")
internal class SavannaPlay(private val play: PlayEngine) {
    private val sound = play.sound
    private val drums = listOf("Low", "Middle", "High").mapIndexed { i, pitch ->
        play.toy("dr$i", "$pitch drum") {
            press = {
                boom(i)
                answer(i)
            }
        }
    }

    /** The phrase to play back and the beat that comes next; -1 while it is not the player's turn. */
    private var phrase = listOf<Int>()
    private var next = -1
    private var calling = false
    private var best = 0
    private val head = play.part("ph")
    private val trunk = play.part("trunk")

    private val disc = play.part("disc")
    private val sun: Toy = play.toy("orb", "Sun: drag it along its arc") {
        drag = ToyDrag.OWN
        tap = { play.showScene(play.scene + 1, byUser = true) }
        move = { at ->
            val u = ((at.x - 1290) / 280).coerceIn(0.0, 1.0)
            travel(u)
            val scene = min(3, (u * 4).toInt())
            if (scene != play.scene) play.showScene(scene, byUser = true)
        }
    }
    private var goalX = 1420.0
    private var goalY = 700.0
    private var bathing = false
    private val hippo = play.toy("hippo")

    init {
        play.score("Echo", "click the elephant")
        play.toy("phant", "Elephant: start the echo game") {
            tap = {
                if (!calling) {
                    listOf(330.0, 440.0, 554.0).forEachIndexed { i, f ->
                        sound.tone(f, 0.26, wave = PlayWave.SAW, vol = 0.08, cut = 1600.0, delay = i * 0.08, vibrato = 12.0)
                    }
                    play.wobble(this, SY to -1.6)
                    phrase = List(2) { play.pick(BEATS) }
                    call()
                }
            }
        }
        travel(0.125)
        play.onScene(::moveSun)
        play.toy("pool", "Water hole") { tap = { if (!bathing) bathe() } }
        play.toy("baobab", "Baobab") {
            tap = {
                play.wobble(this, SX to 0.7, A to 10.0, k = 260.0, c = 8.0)
                sound.noise(0.3, 2600.0, vol = 0.09)
                repeat(9) {
                    play.fly(
                        "❧", x + play.rnd(-80.0, 80.0), 630 + play.rnd(-20.0, 30.0), size = 15.0, color = "two", vx = play.rnd(-20.0, 20.0),
                        vy = play.rnd(30.0, 70.0), va = 90.0, life = 2.0,
                    )
                }
            }
        }
        weaver()
        val giraffes = play.toy("giraffes", "Giraffes on the horizon") {
            drag = ToyDrag.ACROSS
            tap = {
                play.wobble(this, SY to 2.0)
                play.say("Munch", x.coerceIn(150.0, 1450.0), 54.0, size = 15.0)
            }
        }
        play.tick { dt, _ -> if (!giraffes.held) giraffes.x = if (giraffes.x > 1500) 110.0 else giraffes.x + 5 * dt }
    }

    // ---- The echo game -----------------------------------------------------------------------------------------------------------------------

    private fun boom(i: Int, vol: Double = 1.0) {
        val f = listOf(78.0, 128.0, 205.0)[i]
        sound.tone(f, 0.34, to = f * 0.55, vol = 0.32 * vol)
        sound.noise(0.05, 700.0 + i * 700, vol = 0.16 * vol)
        play.wobble(drums[i], SY to -2.6, SX to 1.6, k = 380.0, c = 12.0)
        play.fly("◌", drums[i].x, 800.0 + i * 18, size = 30.0, vy = -20.0, life = 0.6, grow = 1.6)
    }

    private fun nod() = play.tween(0.22) { u ->
        val by = sin(u * PI)
        head.turnTo(-by * 9, -30.0, -80.0)
        trunk.outline("M-64 -88C${-88 - by * 14} -84 -92 -50 ${-84 - by * 16} -30")
    }

    private fun call() {
        calling = true
        next = -1
        play.score("Listen", "${phrase.size} beats")
        phrase.forEachIndexed { i, beat ->
            play.after(0.5 + i * 0.46) {
                boom(beat, 0.85)
                nod()
                play.fly(listOf("▼", "■", "▲")[beat], 1440.0, 730.0, size = 26.0)
            }
        }
        play.after(0.6 + phrase.size * 0.46) {
            calling = false
            next = 0
            play.score("Your turn", "play it back")
        }
    }

    private fun answer(beat: Int) {
        if (next < 0 || calling) return
        if (phrase[next] != beat) {
            next = -1
            sound.tone(150.0, 0.5, to = 90.0, wave = PlayWave.SAW, vol = 0.12, cut = 500.0)
            play.say("Almost! Click me again", 1420.0, 700.0, size = 18.0)
            play.score("Echo", "best $best, click the elephant")
            return
        }
        next++
        if (next < phrase.size) return
        next = -1
        calling = true
        best = max(best, phrase.size)
        play.score("Yes!", "best $best")
        play.after(0.35) {
            sound.tune(523.0, 659.0, 784.0, gap = 0.08, seconds = 0.25, vol = 0.1)
            nod()
            play.burst(1440.0, 740.0, n = 12)
        }
        play.after(1.3) {
            phrase = phrase + play.pick(BEATS)
            call()
        }
    }

    // ---- The sun's place is the hour ---------------------------------------------------------------------------------------------------------

    private fun travel(u: Double) {
        sun.x = 1290 + u * 280
        sun.y = 730 - sin(0.35 + u * 2.4416) * 60
    }

    private fun moveSun(scene: Int) {
        play.fill(disc, listOf("#ffb86a", "#ffd23f", "#ff7a4a", "#f4ecd2")[scene])
        if (sun.held) return
        val from = (sun.x - 1290) / 280
        val to = 0.125 + scene * 0.25
        play.tween(1.2) { u -> if (!sun.held) travel(from + (to - from) * play.ease(u)) }
    }

    // ---- The hippo and the weaver bird -------------------------------------------------------------------------------------------------------

    private fun bathe() {
        bathing = true
        sound.noise(0.5, 700.0, vol = 0.16)
        repeat(12) {
            play.fly(
                "●", 1340 + play.rnd(-40.0, 40.0), 878.0, size = play.rnd(6.0, 12.0), color = "#8ad4ec", vx = play.rnd(-90.0, 90.0),
                vy = play.rnd(-240.0, -120.0), gravity = 620.0, life = 0.8,
            )
        }
        val under = hippo.home.y
        play.tween(0.5, {
            sound.tone(120.0, 0.5, to = 90.0, wave = PlayWave.SAW, vol = 0.14, cut = 420.0)
            play.say(play.pick(listOf("Hrrm?", "Bath time", "Five more minutes")), 1340.0, 800.0, size = 18.0)
            play.after(3.4) { play.tween(0.6, { bathing = false }) { u -> hippo.y = under - 44 * (1 - u) } }
        }) { u -> hippo.y = under - 44 * play.ease(u) }
    }

    private fun weaver() {
        val wing = play.part("wing")
        val bird = play.toy("weaver", "Weaver bird") {
            drag = ToyDrag.FREE
            wanders = true
            tap = {
                listOf(2000.0, 2400.0, 2100.0).forEachIndexed { i, f -> sound.tone(f, 0.07, vol = 0.07, delay = i * 0.1) }
                play.say("Busy, busy!", x, y - 36, size = 15.0)
                goalX = play.rnd(1290.0, 1560.0)
                goalY = play.rnd(560.0, 740.0)
            }
        }
        play.toy("nest", "Nest") {
            tap = {
                play.wobble(this, A to 90.0, k = 90.0, c = 3.0)
                sound.tone(2200.0, 0.08, vol = 0.07)
                sound.tone(2600.0, 0.08, vol = 0.07, delay = 0.12)
                goalX = 176.0
                goalY = 672.0
                play.after(7.0) {
                    goalX = 1420.0
                    goalY = 700.0
                }
            }
        }
        play.tick { dt, t ->
            wing.turnTo(sin(t * 22) * 34, -2.0, -9.0)
            if (bird.held) return@tick
            val dx = goalX + sin(t) * 26 - bird.x
            val dy = goalY + sin(t * 1.7) * 16 - bird.y
            bird.x += dx.coerceIn(-260.0, 260.0) * dt
            bird.y += dy.coerceIn(-200.0, 200.0) * dt
            if (abs(dx) > 14) bird.sx = if (dx > 0) 0.8 else -0.8
        }
    }

    private companion object {
        val BEATS = listOf(0, 1, 2)
    }
}
