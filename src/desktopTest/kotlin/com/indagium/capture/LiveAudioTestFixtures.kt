@file:Suppress("MagicNumber")

package com.indagium.capture

import com.indagium.capture.mirror.LIVE_AUDIO_CHANNELS
import com.indagium.capture.mirror.LIVE_AUDIO_SAMPLE_RATE_HZ
import com.indagium.capture.mirror.OpenedAudioLine
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.SourceDataLine
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/** One Opus packet of [SyntheticOpusFixture]: [ptsUs] on the recording's own timeline. */
internal data class SyntheticAudioPacket(val ptsUs: Long, val data: ByteArray)

/**
 * Real Opus (the bundled encoder) of 20 ms packets that are silent except for an 880 Hz tone from packet [toneFromPacket] up to (not
 * including) [toneUntilPacket]: [extradata] is what a [StreamingMkvWriter.addAudio] track needs. Like the test stream's beeps, the tone
 * is easy to find in the decoded sound.
 */
internal class SyntheticOpusFixture(packetCount: Int, val toneFromPacket: Int, val toneUntilPacket: Int) {
    val extradata: ByteArray
    val packets: List<SyntheticAudioPacket>

    init {
        OpusPcmEncoder().use { encoder ->
            val frameSize = encoder.frameSize
            val encoded = mutableListOf<ByteArray>()
            for (index in 0 until packetCount) {
                val samples = ShortArray(frameSize * LIVE_AUDIO_CHANNELS)
                if (index in toneFromPacket until toneUntilPacket) {
                    for (frame in 0 until frameSize) {
                        val phase = 2.0 * PI * TONE_HZ * (index.toLong() * frameSize + frame) / LIVE_AUDIO_SAMPLE_RATE_HZ
                        val value = (sin(phase) * TONE_AMPLITUDE).toInt().toShort()
                        samples[frame * LIVE_AUDIO_CHANNELS] = value
                        samples[frame * LIVE_AUDIO_CHANNELS + 1] = value
                    }
                }
                encoded += encoder.encode(samples, index.toLong() * frameSize).map { it.data }
            }
            encoded += encoder.flush().map { it.data }
            extradata = encoder.extradata
            packets = encoded.mapIndexed { index, data -> SyntheticAudioPacket(index * frameSize * 1_000_000L / LIVE_AUDIO_SAMPLE_RATE_HZ, data) }
        }
    }

    /** The presentation time of the first sample of the tone, in milliseconds. */
    val toneStartMs: Long get() = packets[toneFromPacket].ptsUs / 1_000L

    private companion object {
        const val TONE_HZ = 880.0
        const val TONE_AMPLITUDE = 12_000.0
    }
}

/**
 * Stands in for the sound device: every line it opens counts its writes, keeps the time of the first one that carries sound, and
 * paces its writer in real time like a device would. No real audio device is touched.
 */
internal class FakeAudioLines {
    private val openedCount = AtomicInteger()
    private val closedCount = AtomicInteger()
    private val bytes = AtomicLong()
    private val firstSound = AtomicLong(-1L)

    val opened: Int get() = openedCount.get()
    val closed: Int get() = closedCount.get()

    /** Bytes handed to any line so far, silence included. */
    val bytesWritten: Long get() = bytes.get()

    /** Wall-clock time of the first write that carried a non-zero sample, or -1. */
    val firstSoundAtMs: Long get() = firstSound.get()

    fun open(format: AudioFormat, bufferBytes: Int): OpenedAudioLine {
        require(bufferBytes > 0)
        openedCount.incrementAndGet()
        val bytesPerMs = (format.sampleRate * format.frameSize / 1_000f).toInt()
        val line = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SourceDataLine::class.java)) { _, method, args ->
            when (method.name) {
                "write" -> {
                    val data = args[0] as ByteArray
                    val offset = args[1] as Int
                    val length = args[2] as Int
                    bytes.addAndGet(length.toLong())
                    if (firstSound.get() < 0 && (offset until offset + length).any { data[it] != 0.toByte() }) {
                        firstSound.compareAndSet(-1L, System.currentTimeMillis())
                    }
                    Thread.sleep((length / bytesPerMs).toLong())
                    length
                }
                "close" -> {
                    closedCount.incrementAndGet()
                    null
                }
                "isOpen", "isRunning", "isActive" -> true
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as SourceDataLine
        return OpenedAudioLine(line, "fake")
    }
}

/**
 * Feeds [video] (and, when given, [audio]) into [writer] at the speed they were recorded at: [framesPerBatch] pictures per
 * [batchMs], each followed by the sound that belongs before the next picture. Sets [failed] if the writer throws.
 */
internal fun feedRecording(
    writer: StreamingMkvWriter,
    video: SyntheticH264Fixture,
    audio: SyntheticOpusFixture?,
    from: Int,
    until: Int,
    failed: java.util.concurrent.atomic.AtomicBoolean,
    framesPerBatch: Int = 4,
    batchMs: Long = 160L,
): Thread = thread(isDaemon = true, name = "live-preview-test-writer") {
    try {
        var index = from
        var nextAudio = audio?.packets?.indexOfFirst { it.ptsUs >= video.samples[from].ptsUs } ?: 0
        while (index < until) {
            repeat(framesPerBatch) {
                if (index < until) {
                    val sample = video.samples[index++]
                    writer.writeVideoPacket(sample.ptsUs, sample.keyFrame, sample.data)
                }
            }
            if (audio != null) {
                val boundaryUs = if (index < video.samples.size) video.samples[index].ptsUs else Long.MAX_VALUE
                while (nextAudio < audio.packets.size && audio.packets[nextAudio].ptsUs < boundaryUs && audio.packets[nextAudio].ptsUs < until * video.stepUs) {
                    writer.writeAudioPacket(audio.packets[nextAudio].ptsUs, audio.packets[nextAudio].data)
                    nextAudio++
                }
            }
            Thread.sleep(batchMs)
        }
    } catch (_: Throwable) {
        failed.set(true)
    }
}
