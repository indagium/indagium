package com.indagium

import com.indagium.video.defaultVideoPlayerController
import com.indagium.video.seekOvershotVideoStart
import com.indagium.video.seekToTimestampUs
import com.indagium.video.seekToVideoStart
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_AAC
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MPEG4
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR24
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ShortBuffer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Files that store about a second of audio before their first picture, as some phone recorders write them (`ffprobe` lists some
 * 46 audio packets, then one picture for every one or two of audio). Two kinds look the same in the file: the video is stored
 * late but starts with the audio ([storedLate]), or it really starts a second later ([startsLate]).
 */
@Suppress("MagicNumber")
class VideoLeadingAudioTest {
    @Test
    fun theFixturesStoreASecondOfAudioBeforeTheFirstPicture() {
        for (file in listOf(storedLate, startsLate)) {
            FFmpegFrameGrabber(file.absolutePath).use { grabber ->
                grabber.start()
                var audioPackets = 0
                while (assertNotNull(grabber.grabPacket()).stream_index() == grabber.audioStream) audioPackets++
                assertTrue(audioPackets in 40..50, "${file.name} has $audioPackets leading audio packets")
            }
        }
        assertEquals(0L, openingPictureUs(storedLate))
        assertEquals(1_000_000L, openingPictureUs(startsLate))
    }

    @Test
    fun rewindingAfterTheOpeningPictureBringsItsAudioBack() {
        FFmpegFrameGrabber(storedLate.absolutePath).use { grabber ->
            grabber.start()
            assertNotNull(grabber.grabImage())
            grabber.seekToVideoStart()
            val audio = generateSequence { grabber.grab() }.first { !it.samples.isNullOrEmpty() }
            assertTrue(audio.timestamp < 100_000L, "the first audio left is at ${audio.timestamp / 1_000L} ms")
        }
    }

    @Test
    fun playbackStartsWithTheFirstPicturesInsteadOfWaitingForLaterAudio() {
        // A loaded machine can miss the first pictures once; holding them back for the audio missed them every time.
        val firstPositions = (1..3).map { firstPositionShownAfterPlay(storedLate) }
        assertTrue(firstPositions.min() < 300L, "the first picture after Play was at $firstPositions ms")
    }

    @Test
    fun seekingBeforeALateFirstPictureLandsOnThatPicture() {
        FFmpegFrameGrabber(startsLate.absolutePath).use { grabber ->
            grabber.start()
            assertNotNull(grabber.grabImage())
            for (targetUs in listOf(0L, 500_000L, 3_000_000L, 0L)) {
                grabber.seekToTimestampUs(targetUs)
                val image = assertNotNull(grabber.grabImage(), "no picture after seeking to ${targetUs / 1_000L} ms")
                if (targetUs < 1_000_000L) assertEquals(1_000_000L, image.timestamp)
            }
        }
    }

    @Test
    fun rewindingToTheStartOfALateVideoStillShowsPictures() {
        val controller = defaultVideoPlayerController(startsLate.absolutePath)
        try {
            controller.start()
            await("the opening picture") { controller.currentFrame != null }
            controller.seek(3_000L)
            await("a later picture") { controller.positionMs >= 3_000L }
            controller.seek(0L)
            await("the rewind") { controller.positionMs < 1_100L }
            Thread.sleep(300L)
            val preview = controller.currentFrame
            controller.play()
            await("a picture after the rewind") { controller.currentFrame !== preview }
        } finally {
            controller.close()
        }
    }

    @Test
    fun onlyASeekAimedBeforeTheVideoAndLandingAfterItsStartHasOvershot() {
        assertTrue(seekOvershotVideoStart(0L, 0L, 1_000_000L, landedUs = 12_000_000L))
        assertFalse(seekOvershotVideoStart(0L, 0L, 1_000_000L, landedUs = 0L))
        assertFalse(seekOvershotVideoStart(0L, 0L, 1_000_000L, landedUs = 1_000_000L))
        assertFalse(seekOvershotVideoStart(1_000_000L, 0L, 1_000_000L, landedUs = 1_033_000L))
        assertFalse(seekOvershotVideoStart(0L, 1_000_000L, 1_000_000L, landedUs = 1_033_000L))
        assertFalse(seekOvershotVideoStart(0L, 0L, null, landedUs = 12_000_000L))
    }

    private fun openingPictureUs(file: File): Long = FFmpegFrameGrabber(file.absolutePath).use { grabber ->
        grabber.start()
        assertNotNull(grabber.grabImage()).timestamp
    }

    private fun firstPositionShownAfterPlay(file: File): Long {
        val controller = defaultVideoPlayerController(file.absolutePath)
        try {
            controller.setMuted(true)
            controller.start()
            await("the opening picture") { controller.currentFrame != null }
            Thread.sleep(200L)
            val opening = controller.currentFrame
            controller.play()
            await("a picture after Play", pollMs = 1L) { controller.currentFrame !== opening }
            return controller.positionMs
        } finally {
            controller.close()
        }
    }

    private fun await(label: String, pollMs: Long = 20L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000L
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(pollMs)
        assertTrue(condition(), "timed out waiting for $label")
    }

    private companion object {
        const val WIDTH = 64
        const val HEIGHT = 48
        const val FPS = 30
        const val SAMPLE_RATE = 48_000
        const val SECONDS = 5
        const val VIDEO_DELAY_US = 1_000_000L

        val startsLate: File by lazy { record() }

        /** The same file without its edit lists, which are all that says the video starts a second late. */
        val storedLate: File by lazy {
            val bytes = startsLate.readBytes()
            val edts = "edts".toByteArray()
            val free = "free".toByteArray()
            for (at in 0..bytes.size - edts.size) {
                if (edts.indices.all { bytes[at + it] == edts[it] }) free.copyInto(bytes, at)
            }
            tempFile("stored-late").apply { writeBytes(bytes) }
        }

        fun tempFile(name: String): File = Files.createTempFile("indagium-$name", ".mp4").toFile().apply { deleteOnExit() }

        fun record(): File {
            val output = tempFile("starts-late")
            val pixels = ByteBuffer.allocate(WIDTH * HEIGHT * 3)
            val recorder = FFmpegFrameRecorder(output, WIDTH, HEIGHT, 1).apply {
                format = "mp4"
                frameRate = FPS.toDouble()
                videoCodec = AV_CODEC_ID_MPEG4
                videoBitrate = 500_000
                gopSize = FPS
                audioCodec = AV_CODEC_ID_AAC
                sampleRate = SAMPLE_RATE
            }
            try {
                recorder.start()
                repeat(SECONDS * FPS) { index ->
                    val timestampUs = index * 1_000_000L / FPS
                    recorder.recordSamples(SAMPLE_RATE, 1, ShortBuffer.wrap(ShortArray(SAMPLE_RATE / FPS)))
                    if (timestampUs >= VIDEO_DELAY_US) {
                        pixels.clear()
                        repeat(WIDTH * HEIGHT * 3) { pixels.put((index * 2).toByte()) }
                        pixels.flip()
                        recorder.timestamp = timestampUs
                        recorder.recordImage(WIDTH, HEIGHT, 8, 3, WIDTH * 3, AV_PIX_FMT_BGR24, pixels)
                    }
                }
                recorder.stop()
            } finally {
                runCatching { recorder.release() }
            }
            return output
        }
    }
}
