// The rink's coordinates are the art's; speeds and times were tuned by playing.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** Ice hockey: the puck is flicked past a walrus into a high net; as the walrus the player stops a skating penguin's slap shots. */
internal class HockeyGame(play: PlayEngine) : DuelGame(
    play, listOf(PlayHint("Flick me", 130.0, 846.0), PlayHint("Press to defend", 1500.0, 640.0, "two")),
    DuelRules(
        ball = "puck", guard = "walrus", guardLabel = "Walrus goalkeeper: press to defend the goal", guardLine = 1388.0, middle = 60.0, leap = 170.0,
        error = 230.0, spring = 200.0..380.0, asleep = 0.5, defendWord = "You keep goal!",
    ),
) {
    private val net = play.part("net")
    private val glow = play.part("glow")
    private val halo = play.part("halo")

    init {
        ball.r = 9.0
        ball.bounce = 0.25
        ball.fric = 0.42
        ball.air = 0.05
        ball.rolls = false
        ball.noLedge = true
        ball.cap = 2600.0
        ball.dragX = 0.0..1590.0
        ball.dragY = 0.0..885.0
        play.toy("goal", "Goal: press to defend it") { tap = { guard.tap?.invoke(ToyPoint(x, y)) } }
        play.wall(1440.0, BAR, 1520.0, BAR) { _, _ ->
            play.sound.tone(700.0, 0.4, vol = 0.1)
            play.say("Bar!", 1380.0, 640.0, size = 20.0, color = "text2")
        }
        play.wall(1520.0, BAR, 1584.0, 894.0, bounce = 0.05)
        drawNet(0.0)
        props()
        machine()
    }

    override fun slides() = true

    override fun takePlaces() {
        super.takePlaces()
        ball.noLedge = true
    }

    override fun touch() {
        play.launch(ball, 1500.0, -play.rnd(60.0, 620.0), 0.0)
        play.sound.noise(0.08, 2400.0, vol = 0.2)
        shoot(1500.0)
    }

    override fun aim() {
        play.sound.noise(0.08, 2400.0, vol = 0.2)
        val height = play.heightAt(ball, GOAL_LINE) ?: LOWEST
        play.aim(ball, GOAL_LINE, height.coerceIn(BAR + 26, LOWEST))
    }

    override fun fly(dt: Double) {
        ball.a = (ball.vy * 0.02).coerceIn(-25.0, 25.0)
        if (ball.y > 880 && abs(ball.vx) > 500 && play.rnd(0.0, 1.0) < 0.4) {
            play.fly("●", ball.x - sign(ball.vx) * 20, 890.0, size = 5.0, color = "#ffffff", vx = -ball.vx * 0.1, gravity = 300.0, life = 0.5)
        }
    }

    override fun landed(what: ToyBump, speed: Double) {
        if (what == ToyBump.WALL) play.thud(600.0)
    }

    override fun isIn() = ball.x > GOAL_LINE && ball.y > BAR + 6

    override fun isBlocked(): Boolean {
        val up = ball.y - ball.y.coerceIn(guard.y - 84, guard.y - 16)
        return hypot((ball.x - guard.x) * 0.8, up) < 30 + ball.r
    }

    override fun goal() {
        siren()
        play.say(if (defending) "They score" else "GOAL!", 1440.0, 700.0, size = 34.0, color = "two")
        play.burst(1510.0, 800.0, n = 22, colors = listOf("#ffffff", "#6cc6ff", "#ff6464"))
        val push = (ball.vx * 0.03).coerceIn(8.0, 34.0)
        play.tween(0.8) { u -> drawNet(push * exp(-5 * u) * cos(u * 15)) }
        ball.vx *= 0.1
    }

    override fun block() {
        play.say(if (defending) "What a save!" else "Stopped!", guard.x, guard.y - 124, color = "two")
        play.launch(ball, -play.rnd(260.0, 460.0), -160.0, 0.0)
    }

    override fun rivalShoots() = runner.run(ball.x - 66, 0.8, speedUp = true) {
        // The stick goes back and comes through the puck.
        runner.act(0.26, {
            slap()
            runner.act(0.3, {
                runner.arms(0.0, 0.0)
                rivalBack()
            }) { u -> runner.arms(0.0, -26 * sin(u * PI)) }
        }) { u -> runner.arms(0.0, if (u < 0.62) 58 * u / 0.62 else 58 * (1 - (u - 0.62) / 0.38)) }
    }

    private fun slap() {
        val height = if (play.rnd(0.0, 1.0) < 0.6) play.rnd(BAR + 26, 770.0) else play.rnd(770.0, LOWEST)
        val seconds = play.rnd(0.68, 0.86) - 0.014 * match.tally.played
        play.sound.noise(0.08, 2400.0, vol = 0.24)
        play.thud(800.0)
        play.lob(ball, rules.guardLine, height, seconds)
        struck(seconds)
    }

    private fun siren() {
        play.tween(2.4) { u ->
            val on = if (u < 1) 0.5 + 0.5 * sin(u * 44) else 0.0
            glow.opacity = on.toFloat()
            halo.opacity = (on * 0.28).toFloat()
        }
        listOf(233.0, 294.0).forEach { play.sound.tone(it, 1.4, wave = PlayWave.SAW, vol = 0.05) }
    }

    private fun drawNet(bulge: Double) {
        val d = StringBuilder()
        for (i in 0..7) {
            val u = i / 7.0
            d.append("M${1440 + 80 * u} ${BAR}Q${1450 + 116 * u + bulge * u} 776 ${1440 + 144 * u} 893")
        }
        for (j in 1 until 14) {
            val v = j / 14.0
            d.append("M1440 ${BAR + (893 - BAR) * v}H${1520 + 64 * sqrt(v) + bulge * sin(v * 3)}")
        }
        net.outline(d.toString())
    }

    private fun props() {
        play.toy("horn", "Arena horn") {
            tap = {
                siren()
                play.crowd()
                play.wobble(this, ToyValue.SX to 3.0, ToyValue.SY to 3.0)
            }
        }
        play.toy("lamp", "Goal lamp") { tap = { siren() } }
        play.toy("skates", "Skates") {
            tap = {
                play.wobble(this, ToyValue.A to 170.0, k = 110.0, c = 4.0)
                play.sound.noise(0.3, 5200.0, vol = 0.08)
            }
        }
    }

    private fun machine() = play.toy("machine", "Ice machine: press to drive it") {
        var busy = false
        val end = 1250.0
        tap = {
            if (!busy) {
                busy = true
                for (i in 0 until 9) play.sound.tone(70.0, 0.5, wave = PlayWave.SAW, vol = 0.035, delay = i * 0.45)
                play.tween(4.4, {
                    play.after(0.4) {
                        sx = -1.0
                        play.tween(4.4, {
                            sx = 1.0
                            busy = false
                        }) { u -> x = end + (home.x - end) * play.ease(u) }
                    }
                }) { u ->
                    x = home.x + (end - home.x) * play.ease(u)
                    y = home.y - abs(sin(u * 60)) * 1.2
                    if (play.rnd(0.0, 1.0) < 0.3) play.fly("✦", x - 60, 884.0, size = 12.0, color = "#ffffff", vy = -20.0, life = 0.8)
                }
            }
        }
    }

    private companion object {
        const val BAR = 658.0
        const val GOAL_LINE = 1460.0

        /** The puck slides at 885. */
        const val LOWEST = 884.0
    }
}
