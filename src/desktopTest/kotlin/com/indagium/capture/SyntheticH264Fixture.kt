@file:Suppress("MagicNumber", "ComplexCondition")

package com.indagium.capture

import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR24
import org.bytedeco.javacv.FFmpegFrameRecorder
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.test.assertTrue

/** One encoded H.264 access unit of [SyntheticH264Fixture]: Annex-B bytes with their own start code. */
internal data class SyntheticSample(val ptsUs: Long, val keyFrame: Boolean, val data: ByteArray)

/**
 * Tiny real H.264 (libopenh264, no B-frames) for tests that need a recording to decode: [samples] are device-style NAL units,
 * [extradata] the SPS+PPS a [StreamingMkvWriter] needs. A keyframe comes every [gop] frames.
 */
internal class SyntheticH264Fixture(frameCount: Int, gop: Int, val width: Int = 64, val height: Int = 48, val stepUs: Long = 40_000L) {
    val extradata: ByteArray
    val samples: List<SyntheticSample>

    init {
        val raw = Files.createTempFile("indagium-live-fixture-", ".h264").toFile().apply { deleteOnExit() }
        val pixels = ByteBuffer.allocate(width * height * 3)
        val recorder = FFmpegFrameRecorder(raw, width, height, 0).apply {
            format = "h264"
            frameRate = 1_000_000.0 / stepUs
            videoCodec = AV_CODEC_ID_H264
            videoCodecName = "libopenh264"
            videoBitrate = 300_000
            gopSize = gop
        }
        recorder.start()
        try {
            repeat(frameCount) { index ->
                pixels.clear()
                val shade = ((index * 7) % 256).toByte()
                repeat(width * height) { pixels.put(shade).put(shade).put(shade) }
                pixels.flip()
                recorder.timestamp = index * stepUs
                recorder.recordImage(width, height, 8, 3, width * 3, AV_PIX_FMT_BGR24, pixels)
            }
        } finally {
            recorder.stop()
            recorder.release()
        }
        val bytes = raw.readBytes()
        raw.delete()
        val config = mutableListOf<ByteArray>()
        val encoded = mutableListOf<SyntheticSample>()
        for (nal in splitAnnexB(bytes)) {
            when (nal[startCodeLength(nal)].toInt() and 0x1f) {
                7, 8 -> config += nal
                5, 1 -> encoded += SyntheticSample(encoded.size * stepUs, nal[startCodeLength(nal)].toInt() and 0x1f == 5, nal)
                else -> Unit
            }
        }
        assertTrue(config.isNotEmpty() && encoded.isNotEmpty(), "encoder must have produced SPS/PPS and slices")
        extradata = config.reduce { acc, next -> acc + next }
        samples = encoded
    }

    private fun startCodeLength(nal: ByteArray): Int =
        if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 0.toByte() && nal[3] == 1.toByte()) 4 else 3

    private fun splitAnnexB(bytes: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var index = 0
        while (index + 3 < bytes.size) {
            val four = bytes[index] == 0.toByte() && bytes[index + 1] == 0.toByte() && bytes[index + 2] == 0.toByte() && bytes[index + 3] == 1.toByte()
            val three = !four && bytes[index] == 0.toByte() && bytes[index + 1] == 0.toByte() && bytes[index + 2] == 1.toByte()
            if (four || three) {
                starts += index
                index += if (four) 4 else 3
            } else {
                index++
            }
        }
        return starts.indices.map { i -> bytes.copyOfRange(starts[i], if (i + 1 < starts.size) starts[i + 1] else bytes.size) }
    }
}
