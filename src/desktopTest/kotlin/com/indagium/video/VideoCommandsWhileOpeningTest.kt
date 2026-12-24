package com.indagium.video

import com.indagium.waitUntil
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MPEG4
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR24
import org.bytedeco.javacv.FFmpegFrameRecorder
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Commands sent before an MP4 is open must not fail its opening. They wake the decode thread with an interrupt, and the MP4
 * metadata check stops on one. The video panel sets a capture's virtual duration right before it starts the controller, so a
 * reopened capture ZIP showed "MP4/MOV metadata check interrupted." instead of its video.
 */
class VideoCommandsWhileOpeningTest {
    private val directory = Files.createTempDirectory("indagium-video-opening").toFile()

    @AfterTest
    fun deleteVideo() {
        directory.deleteRecursively()
    }

    @Test
    fun commandsBeforeStartDoNotFailTheOpening() {
        val controller = defaultVideoPlayerController(oneSecondMp4().absolutePath)
        try {
            // An interrupt sent to a thread that has not started yet is kept until it runs.
            sendCommands(controller)
            controller.start()
            assertCommandsApplied(controller)
        } finally {
            controller.close()
        }
    }

    @Test
    fun commandsWhileTheFileIsBeingOpenedDoNotFailTheOpening() {
        val opening = CountDownLatch(1)
        val commandsSent = CountDownLatch(1)
        val controller = videoPlayerControllerWithGrabberFactory(oneSecondMp4().absolutePath) { path ->
            opening.countDown()
            awaitKeepingInterrupt(commandsSent)
            awaitFfmpegNatives()
            guardedFrameGrabber(path)
        }
        try {
            controller.start()
            assertTrue(opening.await(WAIT_SECONDS, TimeUnit.SECONDS), "the decode thread should begin opening the file")
            sendCommands(controller)
            commandsSent.countDown()
            assertCommandsApplied(controller)
        } finally {
            commandsSent.countDown()
            controller.close()
        }
    }

    @Test
    fun closeStillInterruptsTheOpening() {
        val opening = CountDownLatch(1)
        val closeSent = CountDownLatch(1)
        val interrupted = AtomicReference<Boolean?>()
        val controller = videoPlayerControllerWithGrabberFactory(File(directory, "missing.mp4").absolutePath) {
            opening.countDown()
            awaitKeepingInterrupt(closeSent)
            interrupted.set(Thread.currentThread().isInterrupted)
            error("stop after recording the interrupt")
        }
        try {
            controller.start()
            assertTrue(opening.await(WAIT_SECONDS, TimeUnit.SECONDS), "the decode thread should begin opening the file")
        } finally {
            controller.close()
            closeSent.countDown()
        }
        waitUntil("the opening to end") { interrupted.get() != null }
        assertEquals(true, interrupted.get(), "close() must interrupt an opening in progress")
    }

    private fun sendCommands(controller: VideoPlayerController) {
        controller.setVirtualDurationMs(VIRTUAL_DURATION_MS)
        controller.seek(SEEK_MS)
        controller.setRate(2f)
        controller.play()
    }

    /** Playback from the seek target to the virtual end, past the file's own end, needs every command but the rate. */
    private fun assertCommandsApplied(controller: VideoPlayerController) {
        waitUntil("the first picture or an error") { controller.grabCurrentFrame() != null || controller.error != null }
        assertNull(controller.error)
        assertNotNull(controller.grabCurrentFrame())
        waitUntil("playback to the virtual end") { !controller.isPlaying }
        assertNull(controller.error)
        assertEquals(VIRTUAL_DURATION_MS, controller.durationMs)
        assertTrue(
            controller.positionMs in PAST_FILE_END_MS..VIRTUAL_DURATION_MS,
            "playback should reach the virtual end, got ${controller.positionMs} ms",
        )
    }

    /** Waits like native code does: an interrupt neither ends the wait nor is lost. */
    private fun awaitKeepingInterrupt(latch: CountDownLatch) {
        var interrupted = false
        while (true) {
            try {
                check(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the test never released the opening" }
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun oneSecondMp4(): File {
        awaitFfmpegNatives()
        val file = File(directory, "capture.mp4")
        val pixels = ByteBuffer.allocateDirect(WIDTH * HEIGHT * CHANNELS)
        FFmpegFrameRecorder(file, WIDTH, HEIGHT).use { recorder ->
            recorder.format = "mp4"
            recorder.frameRate = FRAMES_PER_SECOND.toDouble()
            recorder.videoCodec = AV_CODEC_ID_MPEG4
            recorder.start()
            repeat(FRAMES_PER_SECOND) {
                pixels.clear()
                recorder.recordImage(WIDTH, HEIGHT, Byte.SIZE_BITS, CHANNELS, WIDTH * CHANNELS, AV_PIX_FMT_BGR24, pixels)
            }
            recorder.stop()
        }
        assertTrue(needsGuardedMovInput(file), "the test needs a file that gets the MP4 metadata check")
        return file
    }

    private companion object {
        const val WAIT_SECONDS = 20L
        const val SEEK_MS = 500L
        const val PAST_FILE_END_MS = 1_300L
        const val VIRTUAL_DURATION_MS = 1_500L
        const val WIDTH = 64
        const val HEIGHT = 48
        const val CHANNELS = 3
        const val FRAMES_PER_SECOND = 10
    }
}
