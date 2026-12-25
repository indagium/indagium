// The dogs' speeds, sounds and places are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.ui.holiday.play.ToyValue.A
import com.indagium.ui.holiday.play.ToyValue.SY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/** Three dogs who race for a thrown ball and bring it back, do tricks, and know a squirrel, a whistle and the sound of the treat jar. */
internal class DogsPlay(private val play: PlayEngine) {
    private class Dog(val animal: PackAnimal, val pitch: Double, val run: Double, val mouth: Double) {
        val walker get() = animal.walker
    }

    private val sound = play.sound
    private val pack = PlayPack(play)
    private var fetched = 0
    private var racing = false
    private var carrier: Dog? = null
    private var alert = 0.0
    private var treats = 0.0
    private var looked = 0.0
    private val dogs: List<Dog> = listOf(
        dog("corgi", 1.25, 300.0, 32.0, 214.0), dog("spot", 0.85, 350.0, 50.0, 1428.0), dog("sausage", 1.5, 270.0, 32.0, null),
    )
    private val ball = play.toy("ball", "Ball: throw it") {
        phys = true
        drag = ToyDrag.FREE
        r = 14.0
        bounce = 0.7
        fric = 0.8
        tap = {
            play.launch(this, play.rnd(700.0, 1500.0) * (if (x > 800) -1 else 1), -play.rnd(500.0, 900.0), 0.0)
            racing = true
            carrier = null
        }
        grab = {
            carrier = null
            racing = false
            dogs.filter { !it.walker.away }.forEach {
                it.walker.face(x - it.animal.x)
                it.walker.stay("sit", 9.0)
            }
        }
        drop = { racing = true }
        bump = { _, v -> if (v > 180) play.thud(v * 0.7) }
    }

    init {
        play.score("0", "balls fetched")
        play.tick { dt, t -> run(dt, t) }
        play.toy("tree", "Tree") { tap = { shake(this) } }
        play.toy("squirrel", "Squirrel: see who notices") { tap = { if (!hopping) tease(this) } }
        play.toy("jar", "Treat jar") { tap = { giveTreats(this) } }
        play.toy("whistle", "Dog whistle") { tap = { whistle(this) } }
        play.toy("hydrant", "Hydrant") { tap = { splash(this) } }
        val eyes = play.part("keyes")
        play.toy("kennel", "Kennel: who is in there?") {
            tap = {
                bark(0.6, 3)
                eyes.opacity = 1f
                play.after(2.0) { eyes.opacity = 0f }
            }
        }
        play.toy("bird", "Bird") {
            tap = {
                if (!hopping) {
                    listOf(2400.0, 2900.0, 2600.0).forEachIndexed { i, f -> sound.tone(f, 0.07, vol = 0.05, delay = i * 0.09) }
                    play.hop(this, if (x < 700) 1200.0 else 500.0, 14.0, 8.0, 1.4) { sx = if (x > 700) -1.0 else 1.0 }
                }
            }
        }
    }

    private fun dog(name: String, pitch: Double, run: Double, mouth: Double, place: Double?): Dog {
        lateinit var dog: Dog
        val rules = PackRules(
            nap = 0.08,
            tap = { trick(dog) },
            lift = {
                bark(pitch, 1)
                if (carrier == dog) carrier = null
            },
            urge = { place != null && !racing && it.ground == pack.floor && play.chance(0.45) && rest(it, place) },
        )
        val label = "${name.replaceFirstChar(Char::uppercase)}: click for a trick, drag to pick up"
        dog = Dog(pack.animal(name, label, rules), pitch, run, mouth)
        return dog
    }

    private fun rest(dog: PackAnimal, place: Double): Boolean {
        if (abs(dog.x - place) > 50) dog.walker.go(place) else dog.walker.stay(if (play.chance(0.5)) "sleep" else "sit", play.rnd(7.0, 14.0))
        return true
    }

    private fun bark(pitch: Double, times: Int = 2) = repeat(times) { i ->
        sound.tone(330 * pitch, 0.09, to = 170 * pitch, wave = PlayWave.SAW, vol = 0.1, cut = 1200.0, delay = i * 0.17)
        sound.noise(0.06, 900 * pitch, vol = 0.1, delay = i * 0.17)
    }

    private fun trick(dog: Dog) {
        val walker = dog.walker
        if (dog.animal.busy || walker.away) return
        bark(dog.pitch)
        dog.animal.love(2)
        play.fly("Woof!", dog.animal.x, dog.animal.y - 84, size = 17.0, bold = true, color = "two")
        if (play.chance(0.5)) {
            walker.jump(dog.animal.x, dog.animal.ground.y, 60.0, 0.45) { walker.stay("sit", 2.0) }
            return
        }
        dog.animal.busy = true
        walker.stay("walk", 1.0)
        play.tween(0.8, {
            walker.toy.sx = walker.size
            dog.animal.busy = false
            if (!walker.away) walker.stay("sit", 1.5)
        }) { u -> walker.toy.sx = walker.size * cos(u * 4 * PI) }
    }

    private fun run(dt: Double, t: Double) {
        carrier?.let(::carry)
        looked += dt
        if (looked < 0.1) return
        looked = 0.0
        dogs.forEachIndexed { i, dog -> if (!dog.walker.away && !dog.animal.busy) direct(dog, i, t) }
    }

    private fun carry(dog: Dog) {
        val walker = dog.walker
        ball.x = walker.x + walker.side * 46
        ball.y = walker.y - dog.mouth
        ball.asleep = true
        if (walker.away) return
        if (dog.animal.ground != pack.floor) {
            dog.animal.leap(pack.floor, walker.x + 120)
        } else if (abs(walker.x - HOME) < 24) {
            carrier = null
            racing = false
            fetched++
            play.score("$fetched", if (fetched == 1) "ball fetched" else "balls fetched")
            play.launch(ball, -120.0, -80.0, 0.0)
            bark(dog.pitch, 1)
            dog.animal.love()
            walker.stay("sit", 4.0)
        }
    }

    private fun direct(dog: Dog, place: Int, t: Double) {
        val walker = dog.walker
        val leader = carrier
        when {
            leader == dog -> walker.go(HOME, dog.run * 0.7)
            leader != null -> if (walker.state != PlayWalker.State.GO || walker.speed < 100) walker.go(leader.animal.x + 90 + 60 * place, 180.0)
            racing && !ball.held -> race(dog)
            treats > t -> if (dog.animal.ground != pack.floor) dog.animal.leap(pack.floor) else line(dog, 60.0 + place * 74)
            alert > t && dog.animal.ground == pack.floor -> {
                walker.go(200.0 + place * 80, dog.run)
                if (play.chance(0.06)) {
                    bark(dog.pitch, 1)
                    play.fly("!", walker.x, walker.y - 84, size = 20.0, bold = true)
                }
            }
        }
    }

    private fun line(dog: Dog, x: Double) {
        dog.walker.go(x, dog.run)
        if (abs(dog.walker.x - x) >= 6) return
        dog.walker.face(1.0)
        dog.walker.stay("sit", 1.0)
    }

    private fun race(dog: Dog) {
        val on = if (ball.asleep) pack.under(ball.x, ball.y) else pack.floor
        if (dog.animal.ground != on) {
            dog.animal.leap(on, ball.x)
            return
        }
        dog.walker.go(ball.x, dog.run)
        if (abs(dog.walker.x - ball.x) < 34 && ball.y > dog.walker.y - 60 && abs(ball.vy) < 260) {
            carrier = dog
            sound.tone(500.0, 0.08, vol = 0.08)
        }
    }

    private fun shake(tree: Toy) {
        play.wobble(tree, A to 26.0, k = 200.0, c = 6.0)
        repeat(6) {
            play.fly(
                "♣", 30 + play.rnd(0.0, 90.0), 640 + play.rnd(0.0, 60.0), size = 13.0, color = "#4f9a3c", vy = 30.0, vx = play.rnd(-20.0, 20.0),
                gravity = 60.0, va = 120.0, life = 1.8,
            )
        }
        sound.noise(0.4, 3800.0, vol = 0.08)
    }

    private fun tease(squirrel: Toy) {
        alert = play.t + 4
        sound.tone(1800.0, 0.05, wave = PlayWave.SQUARE, vol = 0.04)
        sound.tone(2100.0, 0.05, wave = PlayWave.SQUARE, vol = 0.04, delay = 0.09)
        play.hop(squirrel, 90.0, 640.0, 20.0, 0.3) {
            squirrel.sx = -1.0
            play.after(2.6) { play.hop(squirrel, squirrel.home.x, squirrel.home.y, 16.0, 0.4) { squirrel.sx = 1.0 } }
        }
    }

    private fun giveTreats(jar: Toy) {
        play.wobble(jar, A to 70.0, k = 260.0, c = 6.0)
        sound.noise(0.2, 2600.0, vol = 0.12)
        treats = play.t + 4
        play.after(2.2) {
            dogs.forEachIndexed { i, dog ->
                play.fly("●", 90.0 + i * 74, 560.0, size = 14.0, color = "#d9a35a", vy = 100.0, gravity = 900.0, life = 0.75)
                play.after(0.8) {
                    dog.animal.love(2)
                    sound.noise(0.08, 2000.0, vol = 0.1)
                }
            }
        }
    }

    private fun whistle(whistle: Toy) {
        play.wobble(whistle, A to 200.0)
        sound.tone(3200.0, 0.5, vol = 0.03)
        dogs.filter { !it.walker.away }.forEach {
            it.walker.face(whistle.x - it.walker.x)
            it.walker.stay("sit", 3.0)
            play.fly("?", it.walker.x, it.walker.y - 84, size = 20.0, bold = true)
        }
    }

    private fun splash(hydrant: Toy) {
        play.wobble(hydrant, SY to -2.0)
        sound.noise(1.2, 1600.0, vol = 0.1, attack = 0.1)
        play.series(26, 0.04) {
            play.fly(
                "●", 1346.0, 864.0, size = play.rnd(6.0, 12.0), color = "#6fc3ee", vx = play.rnd(120.0, 240.0), vy = play.rnd(-260.0, -160.0),
                gravity = 800.0, life = 0.8,
            )
        }
    }

    private companion object {
        /** Where the winner puts the ball down. */
        const val HOME = 220.0
    }
}
