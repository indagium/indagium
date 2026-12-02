package com.indagium.capture

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val WAIT_MS = 10_000L
private const val FRAMES_PER_BATCH = 4
private const val BATCH_MS = 160L

/** Real FFmpeg: the preview follows a Matroska file that a [StreamingMkvWriter] is still writing. */
class LiveRecordingPreviewTest {
    @get:Rule val files = TemporaryFolder()

    private val fixture by lazy { SyntheticH264Fixture(frameCount = 75, gop = 10) }

    /** Writes [fixture]'s samples from [from] up to (not including) [until], [FRAMES_PER_BATCH] per [BATCH_MS] of real time. */
    private fun writeInBackground(writer: StreamingMkvWriter, from: Int, until: Int, failed: AtomicBoolean): Thread =
        thread(isDaemon = true, name = "live-preview-test-writer") {
            try {
                var index = from
                while (index < until) {
                    repeat(FRAMES_PER_BATCH) {
                        if (index < until) {
                            val sample = fixture.samples[index++]
                            writer.writeVideoPacket(sample.ptsUs, sample.keyFrame, sample.data)
                        }
                    }
                    Thread.sleep(BATCH_MS)
                }
            } catch (_: Throwable) {
                failed.set(true)
            }
        }

    private fun newWriter(file: File) = StreamingMkvWriter(file, clusterTimeLimitMs = 100, clusterSizeLimitBytes = 2_048).also {
        it.start(fixture.width, fixture.height, fixture.extradata)
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun followsAGrowingRecordingLiveAndEndsWithTheLastFrameKept() {
        val file = File(files.root, "growing.mkv")
        val preview = LiveRecordingPreview(file, "live-preview-test")
        val writer = newWriter(file)
        val failed = AtomicBoolean()
        try {
            val seen = sortedSetOf<Long>()
            val sampler = thread(isDaemon = true, name = "live-preview-test-sampler") {
                while (preview.state.value != LiveRecordingPreviewState.Ended && !failed.get()) {
                    preview.frame.value?.let { synchronized(seen) { seen += it.presentationTimeUs } }
                    Thread.sleep(5)
                }
            }
            val feeder = writeInBackground(writer, 0, fixture.samples.size, failed)
            waitFor("the preview to go live") { preview.state.value == LiveRecordingPreviewState.Live }
            val liveAtUs = synchronized(seen) { seen.lastOrNull() } ?: 0L
            waitFor("frames written after it went live") { synchronized(seen) { (seen.lastOrNull() ?: 0L) > liveAtUs + 400_000L } }
            feeder.join(WAIT_MS)
            writer.finish()
            preview.finish()
            waitFor("the preview to end") { preview.state.value == LiveRecordingPreviewState.Ended }
            sampler.join(WAIT_MS)
            assertTrue(!failed.get(), "the writer failed")
            assertNotNull(preview.frame.value, "the last frame stays")
            val stamps = synchronized(seen) { seen.toList() }
            assertTrue(stamps.size >= 5, "several frames were presented: $stamps")
            assertEquals(fixture.width, preview.frame.value?.width)
            assertTrue(preview.awaitStopped(WAIT_MS), "the decode thread ends after finish()")
        } finally {
            preview.close()
            writer.close()
        }
    }

    @Test
    fun aRecordingWithABacklogIsSkippedAheadAndOnlyTheLiveTailIsShown() {
        val file = File(files.root, "backlog.mkv")
        val writer = newWriter(file)
        val failed = AtomicBoolean()
        val backlog = 50
        // About two seconds of recording exist before the preview opens; the writer is still running.
        repeat(backlog) { writer.writeVideoPacket(fixture.samples[it].ptsUs, fixture.samples[it].keyFrame, fixture.samples[it].data) }
        val preview = LiveRecordingPreview(file, "live-preview-test-backlog")
        try {
            val states = mutableListOf<LiveRecordingPreviewState>()
            val firstShownUs = longArrayOf(-1L)
            val feeder = writeInBackground(writer, backlog, fixture.samples.size, failed)
            val deadline = System.currentTimeMillis() + WAIT_MS
            while (preview.state.value != LiveRecordingPreviewState.Live) {
                check(System.currentTimeMillis() < deadline) { "Timed out waiting for the preview to go live; states $states" }
                preview.state.value.let { if (states.lastOrNull() != it) states += it }
                Thread.sleep(5)
            }
            firstShownUs[0] = requireNotNull(preview.frame.value).presentationTimeUs
            assertTrue(LiveRecordingPreviewState.CatchingUp in states, "the backlog is read while catching up: $states")
            val lastBacklogUs = fixture.samples[backlog - 1].ptsUs
            assertTrue(
                firstShownUs[0] >= lastBacklogUs - 400_000L,
                "backlog frames are not shown one by one: first shown ${firstShownUs[0]} us, backlog ends at $lastBacklogUs us",
            )
            feeder.join(WAIT_MS)
            writer.finish()
            preview.finish()
            waitFor("the preview to end") { preview.state.value == LiveRecordingPreviewState.Ended }
            assertTrue(!failed.get(), "the writer failed")
        } finally {
            preview.close()
            writer.close()
        }
    }

    @Test
    fun closeWhileWaitingForTheFileEndsTheThread() {
        val preview = LiveRecordingPreview(File(files.root, "never-written.mkv"), "live-preview-test-wait")
        try {
            Thread.sleep(150)
            assertEquals(LiveRecordingPreviewState.Waiting, preview.state.value)
        } finally {
            preview.close()
        }
        assertTrue(preview.awaitStopped(WAIT_MS), "the decode thread ends after close()")
    }

    @Test
    fun closeWhileTheStreamIsWaitingForMoreDataEndsTheThread() {
        val file = File(files.root, "stalled.mkv")
        val writer = newWriter(file)
        val preview = LiveRecordingPreview(file, "live-preview-test-stalled")
        try {
            val failed = AtomicBoolean()
            // A few keyframes and then nothing: the decoder is parked at the end of the file.
            writeInBackground(writer, 0, 30, failed).join(WAIT_MS)
            waitFor("the preview to show a picture") { preview.frame.value != null }
            Thread.sleep(200)
            preview.close()
            assertTrue(preview.awaitStopped(WAIT_MS), "the decode thread ends after close() mid-wait")
        } finally {
            preview.close()
            writer.close()
        }
    }

    @Test
    fun aFileThatIsNotMatroskaFailsTheStateAndNothingElse() {
        val file = File(files.root, "garbage.mkv").apply { writeBytes(ByteArray(256 * 1024) { 0x55 }) }
        val preview = LiveRecordingPreview(file, "live-preview-test-garbage")
        try {
            waitFor("the preview to fail") { preview.state.value is LiveRecordingPreviewState.Failed }
            assertTrue(preview.awaitStopped(WAIT_MS))
        } finally {
            preview.close()
        }
    }
}
