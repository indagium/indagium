// Filter, envelope and buffer constants of a small synthesizer, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.capture.mirror.openDefaultAudioLine
import com.indagium.utils.AppLogger
import java.util.concurrent.locks.ReentrantLock
import javax.sound.sampled.AudioFormat
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/** The shape of a tone. */
internal enum class PlayWave { SINE, SQUARE, TRIANGLE, SAW }

/** The sounds of the toys, made on the spot. Only ever called after a click or a throw. */
@Suppress("LongParameterList")
internal interface PlaySound {
    /** A note of [frequency] Hz for [seconds], sliding [to] another; it swells over [attack] and dies away; [cut] takes the brightness above it off. */
    fun tone(
        frequency: Double, seconds: Double, to: Double? = null, wave: PlayWave = PlayWave.SINE, vol: Double = 0.12, delay: Double = 0.0,
        attack: Double = 0.004, vibrato: Double = 0.0, cut: Double = 0.0,
    )

    /** A rush of air around [frequency] Hz. */
    fun noise(seconds: Double, frequency: Double, vol: Double = 0.18, delay: Double = 0.0, attack: Double = 0.004)

    /** A plucked string of [frequency] Hz; [soft] 0..1 is how round it sounds, [drive] above zero overloads it. */
    fun pluck(frequency: Double, vol: Double = 0.2, seconds: Double = 1.7, soft: Double = 0.5, delay: Double = 0.0, drive: Double = 0.0)

    object Silent : PlaySound {
        override fun tone(
            frequency: Double, seconds: Double, to: Double?, wave: PlayWave, vol: Double, delay: Double, attack: Double, vibrato: Double, cut: Double,
        ) = Unit

        override fun pluck(frequency: Double, vol: Double, seconds: Double, soft: Double, delay: Double, drive: Double) = Unit

        override fun noise(seconds: Double, frequency: Double, vol: Double, delay: Double, attack: Double) = Unit
    }
}

/** One sound being played: silent for [delay], then [sample] shaped by a swell of [attack] and a fall over [seconds]. */
internal class PlayVoice(
    private val delay: Double, private val seconds: Double, private val vol: Double, attack: Double, private val sample: (Double) -> Double,
) {
    private val attack = attack.coerceAtMost(seconds / 2)
    private var at = 0

    val over: Boolean get() = at / RATE > delay + seconds

    fun next(): Double {
        val t = at++ / RATE - delay
        if (t < 0 || t > seconds) return 0.0
        val gain = if (t < attack) vol * t / attack else vol * (QUIET / vol).pow((t - attack) / (seconds - attack))
        return sample(t) * gain
    }

    companion object {
        const val RATE = 44_100.0
        private const val QUIET = 0.0001

        @Suppress("LongParameterList")
        fun tone(
            frequency: Double, seconds: Double, to: Double?, wave: PlayWave, vol: Double, delay: Double, attack: Double, vibrato: Double, cut: Double,
        ): PlayVoice {
            var phase = 0.0
            var smooth = 0.0
            var smoother = 0.0
            val pass = if (cut > 0) 1 - exp(-2 * PI * cut / RATE) else 1.0
            return PlayVoice(delay, seconds, vol, attack) { t ->
                val f = (if (to == null) frequency else frequency * (to / frequency).pow(t / seconds)) + vibrato * sin(2 * PI * 5.5 * t)
                phase = (phase + f / RATE).mod(1.0)
                val raw = when (wave) {
                    PlayWave.SINE -> sin(2 * PI * phase)
                    PlayWave.SQUARE -> if (phase < 0.5) 1.0 else -1.0
                    PlayWave.TRIANGLE -> 4 * abs(phase - 0.5) - 1
                    PlayWave.SAW -> 2 * phase - 1
                }
                smooth += (raw - smooth) * pass
                smoother += (smooth - smoother) * pass
                smoother
            }
        }

        /** A string: a burst of noise going round a loop as long as one swing, a little duller each time (Karplus and Strong). */
        @Suppress("LongParameterList")
        fun pluck(frequency: Double, vol: Double, seconds: Double, soft: Double, delay: Double, drive: Double): PlayVoice {
            val random = Random(frequency.toInt())
            val ring = DoubleArray((RATE / frequency).roundToInt().coerceAtLeast(2)) { random.nextDouble(-1.0, 1.0) }
            repeat((soft * 6).roundToInt()) { for (i in ring.indices) ring[i] = (ring[i] + ring[(i + 1) % ring.size]) / 2 }
            val loudest = ring.maxOf { abs(it) }.coerceAtLeast(0.01)
            var at = 0
            return PlayVoice(delay, seconds, vol, 0.002) {
                val value = ring[at] / loudest
                val next = (at + 1) % ring.size
                ring[at] = 0.4985 * (ring[at] + ring[next])
                at = next
                if (drive > 0) tanh(value * drive) else value
            }
        }

        /** White noise through a band-pass filter. */
        fun noise(seconds: Double, frequency: Double, vol: Double, delay: Double, attack: Double): PlayVoice {
            val w = 2 * PI * frequency / RATE
            val alpha = sin(w) / (2 * 0.9)
            val random = Random(frequency.toInt())
            var x1 = 0.0
            var x2 = 0.0
            var y1 = 0.0
            var y2 = 0.0
            return PlayVoice(delay, seconds, vol, attack) {
                val x = random.nextDouble(-1.0, 1.0)
                val y = (alpha * (x - x2) + 2 * cos(w) * y1 - (1 - alpha) * y2) / (1 + alpha)
                x2 = x1
                x1 = x
                y2 = y1
                y1 = y
                y
            }
        }
    }
}

/**
 * Plays the toys' sounds on the computer's default output while [enabled]. The output line and its thread exist only while something sounds (and
 * a moment after), so an app nobody plays with holds no audio device. A computer with no output stays silent.
 */
internal class PlaySynth(private val enabled: () -> Boolean) : PlaySound {
    private val lock = ReentrantLock()
    private val voices = mutableListOf<PlayVoice>()
    private var running = false
    private var broken = false

    override fun tone(
        frequency: Double, seconds: Double, to: Double?, wave: PlayWave, vol: Double, delay: Double, attack: Double, vibrato: Double, cut: Double,
    ) = play { PlayVoice.tone(frequency, seconds, to, wave, vol, delay, attack, vibrato, cut) }

    override fun pluck(frequency: Double, vol: Double, seconds: Double, soft: Double, delay: Double, drive: Double) =
        play { PlayVoice.pluck(frequency, vol, seconds, soft, delay, drive) }

    override fun noise(seconds: Double, frequency: Double, vol: Double, delay: Double, attack: Double) =
        play { PlayVoice.noise(seconds, frequency, vol, delay, attack) }

    private fun play(voice: () -> PlayVoice) {
        if (!enabled()) return
        lock.withLock {
            if (broken || voices.size >= MAX_VOICES) return
            voices += voice()
            if (running) return
            running = true
        }
        thread(name = "play-theme-sound", isDaemon = true) { runCatching(::run).onFailure(::fail) }
    }

    private fun fail(error: Throwable) {
        AppLogger.warn("PlayTheme", "No sound for the toys", error)
        lock.withLock {
            broken = true
            running = false
            voices.clear()
        }
    }

    private fun run() {
        val format = AudioFormat(PlayVoice.RATE.toFloat(), 16, 1, true, false)
        val line = openDefaultAudioLine(format, BLOCK * 2 * 4).line
        try {
            line.start()
            val bytes = ByteArray(BLOCK * 2)
            var idle = 0
            while (true) {
                val playing = lock.withLock {
                    voices.removeAll { it.over }
                    idle = if (voices.isEmpty()) idle + 1 else 0
                    if (idle > IDLE_BLOCKS) {
                        running = false
                        return
                    }
                    voices.toList()
                }
                mix(playing, bytes)
                line.write(bytes, 0, bytes.size)
            }
        } finally {
            line.close()
        }
    }

    private fun mix(playing: List<PlayVoice>, into: ByteArray) {
        for (i in 0 until BLOCK) {
            val value = (playing.sumOf { it.next() }.coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt()
            into[i * 2] = value.toByte()
            into[i * 2 + 1] = (value shr 8).toByte()
        }
    }

    private companion object {
        const val BLOCK = 512
        const val MAX_VOICES = 24

        /** About a second and a half of silence before the line is given back. */
        const val IDLE_BLOCKS = 130
    }
}

/** Plays [notes] one after the other, [gap] seconds apart, each for [seconds]. */
@Suppress("LongParameterList")
internal fun PlaySound.tune(
    vararg notes: Double, gap: Double, seconds: Double, wave: PlayWave = PlayWave.TRIANGLE, vol: Double = 0.08, delay: Double = 0.0, cut: Double = 0.0,
) = notes.forEachIndexed { i, f -> tone(f, seconds, wave = wave, vol = vol, delay = delay + i * gap, cut = cut) }

/** The frequency of a piano key by its MIDI number: 69 is the A at 440 Hz. */
internal fun note(key: Int): Double = 440 * 2.0.pow((key - 69) / 12.0)
