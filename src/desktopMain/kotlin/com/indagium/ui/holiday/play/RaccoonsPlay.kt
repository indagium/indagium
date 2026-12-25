// The raccoons' speeds, sounds and places are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SX
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sign
import kotlin.math.sin

/** Two raccoons after your cookies, who wash what they steal and freeze in the beam of a torch; bins with somebody in them, a bag to throw. */
@Suppress("TooManyFunctions")
internal class RaccoonsPlay(private val play: PlayEngine) {
    private class Thief(val animal: PackAnimal, val pitch: Double) {
        val walker get() = animal.walker
        var food: Cookie? = null
        var want: Cookie? = null
        var washing = false
    }

    private class Cookie(val toy: Toy) {
        /** Out of the box, for anybody to take. */
        var out = false
        var eater: Thief? = null
    }

    private val sound = play.sound
    private val pack = PlayPack(play)
    private var stolen = 0
    private var looked = 0.0
    private var torchOn = false
    private var lampOn = true
    private val gang: List<Thief> = listOf(thief("bandit", 1.0), thief("coal", 0.85))
    private val cookies: List<Cookie> = (0..2).map(::cookie)
    private val ray = play.part("ray")
    private val torch: Toy = play.toy("torch", "Torch: click to switch, drag to aim") {
        drag = ToyDrag.OWN
        tap = {
            torchOn = !torchOn
            sound.tone(900.0, 0.04, wave = PlayWave.SQUARE, vol = 0.05)
        }
        move = { p ->
            a = angle(p.x, p.y)
            torchOn = true
        }
    }
    private val popper = play.part("popper")
    private val hider = play.toy("pop")
    private val opening = mutableSetOf<Toy>()

    init {
        play.score("0", "cookies stolen")
        play.toy("box", "Cookie box: give them one") { tap = { offer(this) } }
        val lids = listOf("lidA", "lidB").mapIndexed { i, name ->
            play.toy(name, "Bin lid") {
                drag = ToyDrag.FREE
                tap = { open(this, i == 1) }
                drop = {
                    play.hop(this, home.x, home.y, 50.0, 0.45) {
                        clang(300.0)
                        play.wobble(this, A to 160.0, k = 420.0, c = 6.0)
                    }
                }
            }
        }
        play.toy("binA", "Bin") { tap = { open(lids[0], false) } }
        play.toy("binB", "Bin: someone may be inside") { tap = { open(lids[1], true) } }
        popper.visible = false
        play.toy("bag", "Rubbish bag") {
            phys = true
            drag = ToyDrag.FREE
            r = 24.0
            bounce = 0.25
            fric = 3.0
            rolls = false
            mass = 3.0
            comeback = 5.0
            tap = {
                play.wobble(this, SY to -3.0, SX to 3.0)
                sound.noise(0.2, 1800.0, vol = 0.12)
            }
            bump = { _, v -> if (v > 200) sound.noise(0.18, 900.0, vol = 0.14) }
        }
        play.toy("bucket", "Bucket") { tap = { splash(this) } }
        play.toy("streetlamp", "Street lamp") { tap = { switchLamp() } }
        play.toy("sign", "Sign") {
            tap = {
                play.wobble(this, A to 120.0, k = 200.0, c = 5.0)
                play.thud(600.0)
            }
        }
        play.toy("star", "Star: make it fall") { tap = { fallingStar(this) } }
        play.tick { dt, _ -> run(dt) }
    }

    private fun angle(x: Double, y: Double) = Math.toDegrees(atan2(y - torch.y, x - torch.x))

    private fun chatter(pitch: Double = 1.0) =
        repeat(4) { sound.tone(play.rnd(700.0, 1100.0) * pitch, 0.06, wave = PlayWave.TRIANGLE, vol = 0.08, delay = it * 0.08) }

    private fun thief(name: String, pitch: Double): Thief {
        lateinit var thief: Thief
        val rules = PackRules(
            walk = 52.0,
            tap = {
                chatter(pitch)
                it.love(2)
                if (!it.walker.away) it.walker.stay("hands", 1.2)
            },
            lift = {
                chatter(1.3)
                thief.food?.out = true
                thief.food = null
                thief.washing = false
            },
        )
        thief = Thief(pack.animal(name, "${name.replaceFirstChar(Char::uppercase)} the raccoon", rules), pitch)
        return thief
    }

    private fun cookie(i: Int): Cookie {
        lateinit var cookie: Cookie
        val toy = play.toy("cookie$i", "Cookie: drop it anywhere") {
            phys = true
            drag = ToyDrag.FREE
            r = 12.0
            bounce = 0.4
            tap = { toss(cookie) }
            grab = {
                cookie.out = false
                gang.filter { it.food == cookie }.forEach { it.food = null }
            }
            drop = { cookie.out = true }
        }
        cookie = Cookie(toy)
        return cookie
    }

    private fun toss(cookie: Cookie) {
        play.launch(cookie.toy, play.rnd(200.0, 900.0), -play.rnd(200.0, 500.0), 0.0)
        cookie.out = true
    }

    private fun offer(box: Toy) {
        play.wobble(box, A to 50.0, k = 260.0, c = 7.0)
        cookies.firstOrNull { c -> !c.out && c.eater == null && gang.none { it.food == c } }?.let(::toss)
    }

    private fun run(dt: Double) {
        shine()
        for (thief in gang) {
            val held = thief.food ?: cookies.firstOrNull { it.eater == thief } ?: continue
            held.toy.x = thief.walker.x + (if (thief.walker.pose == "sit") 16 else 40) * thief.walker.side
            held.toy.y = thief.walker.y - (if (held.eater == thief) 34 else 30)
            held.toy.asleep = true
        }
        looked += dt
        if (looked < 0.1) return
        looked = 0.0
        gang.filter { !it.walker.away }.forEach(::direct)
    }

    private fun shine() {
        ray.opacity = if (torchOn) 0.2f else 0f
        if (!torchOn) return
        play.pointer?.takeIf { !torch.held }?.let { torch.a = angle(it.x, it.y).coerceIn(-100.0, 12.0) }
        val r = Math.toRadians(torch.a)
        val x = torch.x + cos(r) * 30
        val y = torch.y + sin(r) * 30
        val end = { side: Double -> "L${x + cos(r + side) * 1500} ${y + sin(r + side) * 1500}" }
        ray.outline("M$x $y${end(-0.085)}${end(0.085)}Z")
    }

    private fun direct(thief: Thief) {
        val walker = thief.walker
        if (torchOn && abs(angle(walker.x, walker.y - 40) - torch.a) < 6) {
            if (walker.pose != "hands") {
                play.fly("!", walker.x, walker.y - 90, size = 22.0, bold = true, color = "two")
                sound.tone(1400.0, 0.08, vol = 0.06)
            }
            walker.stay("hands", 0.6)
            return
        }
        if (thief.food != null) {
            if (thief.animal.ground != pack.floor) thief.animal.leap(pack.floor) else if (!thief.washing) wash(thief)
            return
        }
        val cookie = cookies.filter { c ->
            c.out && !c.toy.held && c.eater == null && gang.none { it.food == c || (it != thief && it.want == c) }
        }.minByOrNull { abs(it.toy.x - walker.x) }
        thief.want = cookie
        if (cookie != null) fetch(thief, cookie)
    }

    private fun fetch(thief: Thief, cookie: Cookie) {
        val on = if (cookie.toy.asleep) pack.under(cookie.toy.x, cookie.toy.y) else pack.floor
        if (thief.animal.ground != on) {
            thief.animal.leap(on, cookie.toy.x)
            return
        }
        thief.walker.go(cookie.toy.x, 260.0)
        if (abs(cookie.toy.x - thief.walker.x) >= 30 || cookie.toy.y <= thief.walker.y - 60) return
        thief.food = cookie
        thief.want = null
        cookie.out = false
        chatter(thief.pitch)
    }

    private fun wash(thief: Thief) {
        val walker = thief.walker
        walker.go(BUCKET + 38, 230.0)
        if (abs(walker.x - BUCKET - 38) >= 6) return
        thief.washing = true
        walker.face(-1.0)
        walker.stay("sit", 5.0)
        play.series(5, 0.2) {
            sound.noise(0.1, 1500.0, vol = 0.07)
            play.fly(
                "●", BUCKET + play.rnd(-14.0, 14.0), 852.0, size = 8.0, color = "#9fdcf4", vx = play.rnd(-60.0, 60.0), vy = -140.0, gravity = 600.0, life = 0.6,
            )
        }
        play.after(1.1) { eat(thief) }
    }

    private fun eat(thief: Thief) {
        thief.washing = false
        val cookie = thief.food ?: return
        thief.food = null
        cookie.eater = thief
        stolen++
        play.score("$stolen", if (stolen == 1) "cookie stolen" else "cookies stolen")
        if (!thief.walker.away) thief.walker.stay("sit", 2.4)
        val toy = cookie.toy
        play.series(5, 0.3) { i ->
            sound.noise(0.05, 2600.0, vol = 0.09)
            play.fly("●", toy.x, toy.y, size = 5.0, color = "#d9a35a", vx = play.rnd(-60.0, 60.0), vy = -60.0, gravity = 500.0, life = 0.5)
            toy.sx = max(0.001, 1 - i * 0.24)
            toy.sy = toy.sx
        }
        play.after(1.6) {
            thief.animal.love()
            cookie.eater = null
            cookie.out = false
            toy.x = toy.home.x
            toy.y = toy.home.y
            toy.a = 0.0
            toy.asleep = true
            play.spring(toy, SX to 1.0, SY to 1.0, k = 140.0, c = 9.0)
        }
    }

    private fun clang(f: Double) {
        sound.tone(f, 0.5, wave = PlayWave.TRIANGLE, vol = 0.12)
        sound.tone(f * 1.63, 0.35, wave = PlayWave.TRIANGLE, vol = 0.07)
    }

    private fun open(lid: Toy, inhabited: Boolean) {
        if (!opening.add(lid)) return
        clang(if (inhabited) 380.0 else 320.0)
        if (inhabited) {
            popper.visible = true
            play.tween(0.25, { chatter(1.2) }) { u -> hider.y = 960 - 60 * u }
        }
        val turn = if (inhabited) 24.0 else -30.0
        val lift = { u: Double ->
            if (!lid.held && !lid.hopping) {
                lid.y = lid.home.y - 52 * u
                lid.a = turn * u
            }
        }
        play.tween(0.3, {
            if (!inhabited) play.burst(1380.0, 810.0, n = 8, signs = listOf("●", "■"), colors = listOf("#d9a35a", "#7fd0c0", "#eef2f5"), life = 0.8)
            play.after(1.5) { close(lid, inhabited, lift) }
        }, lift)
    }

    private fun close(lid: Toy, inhabited: Boolean, lift: (Double) -> Unit) {
        if (inhabited) play.tween(0.2, { popper.visible = false }) { u -> hider.y = 900 + 60 * u }
        play.tween(0.25, {
            opening.remove(lid)
            clang(280.0)
            play.wobble(lid, A to 120.0, k = 420.0, c = 7.0)
        }) { u -> lift(1 - u * u) }
    }

    private fun splash(bucket: Toy) {
        play.wobble(bucket, A to 110.0, k = 240.0, c = 6.0)
        play.burst(BUCKET, 850.0, n = 10, signs = listOf("●"), colors = listOf("#9fdcf4", "#4f86b8"), sizes = 5.0..11.0, angles = 3.6..5.8)
        sound.noise(0.3, 1300.0, vol = 0.1)
    }

    private fun switchLamp() {
        lampOn = !lampOn
        play.part("cone").opacity = if (lampOn) 0.16f else 0f
        play.fill(play.part("bulb"), if (lampOn) "#ffe9a8" else "#6a7280")
        sound.tone(120.0, 0.12, wave = PlayWave.SQUARE, vol = 0.05)
    }

    private fun fallingStar(star: Toy) {
        play.wobble(star, A to 500.0, k = 80.0, c = 4.0)
        sound.tone(1568.0, 0.6, vol = 0.06)
        play.series(12, 0.03) { i ->
            play.fly("✦", star.x + i * 18 * sign(800 - star.x), 90.0 + i * 14, size = 14 - i * 0.7, color = "#ffc857", vy = 0.0, life = 0.6)
        }
    }

    private companion object {
        const val BUCKET = 220.0
    }
}
