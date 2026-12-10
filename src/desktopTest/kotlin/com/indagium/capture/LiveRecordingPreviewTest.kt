package com.indagium.capture

import com.indagium.capture.mirror.LIVE_AUDIO_CHANNELS
import com.indagium.capture.mirror.LIVE_AUDIO_SAMPLE_RATE_HZ
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val WAIT_MS = 10_000L
private const val FRAMES_PER_BATCH = 4
private const val BATCH_MS = 160L
private const val MICROS_PER_MS = 1_000L
private const val UNDISPLAYED_SETTLE_MS = 500L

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
            assertFalse(preview.hasAudio.value, "a video-only recording has no audio")
            assertTrue(preview.awaitStopped(WAIT_MS), "the decode thread ends after finish()")
        } finally {
            preview.close()
            writer.close()
        }
    }

    @Test
    fun anUndisplayedPictureConvertsAFewFramesASecondAndEveryFrameOnceDisplayed() {
        val file = File(files.root, "undisplayed.mkv")
        val preview = LiveRecordingPreview(file, "live-preview-test-undisplayed").apply { setDisplayed(false) }
        val writer = newWriter(file)
        val failed = AtomicBoolean()
        val split = 50
        try {
            val seen = sortedSetOf<Long>()
            val sampler = thread(isDaemon = true, name = "live-preview-test-undisplayed-sampler") {
                while (preview.state.value != LiveRecordingPreviewState.Ended && !failed.get()) {
                    preview.frame.value?.let { synchronized(seen) { seen += it.presentationTimeUs } }
                    Thread.sleep(2)
                }
            }
            // About 2 s of frames while nothing displays the picture (only the AI would hold it), then a moment to show them.
            writeInBackground(writer, 0, split, failed).join(WAIT_MS)
            Thread.sleep(UNDISPLAYED_SETTLE_MS)
            val undisplayed = synchronized(seen) { seen.toList() }
            preview.setDisplayed(true)
            writeInBackground(writer, split, fixture.samples.size, failed).join(WAIT_MS)
            Thread.sleep(1_000) // every displayed frame is shown at its time, before finish() flushes the rest at once
            writer.finish()
            preview.finish()
            waitFor("the preview to end") { preview.state.value == LiveRecordingPreviewState.Ended }
            sampler.join(WAIT_MS)
            assertTrue(!failed.get(), "the writer failed")
            val undisplayedMs = split / FRAMES_PER_BATCH * BATCH_MS + UNDISPLAYED_SETTLE_MS
            val most = (undisplayedMs / UNDISPLAYED_FRAME_INTERVAL_MS).toInt() + 1
            assertTrue(undisplayed.size in 1..most, "an undisplayed picture shows at most $most frames in $undisplayedMs ms: $undisplayed")
            // Frames the decoder still held at the switch come out displayed too: the decoder gives a frame out only after later packets.
            val stamps = synchronized(seen) { seen.toList() }
            val displayed = stamps.count { it > (undisplayed.lastOrNull() ?: -1L) }
            assertTrue(displayed >= 15, "a displayed picture shows every frame: $displayed in $stamps")
            assertTrue(preview.isDisplayed)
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
    fun aPreviewOfARecordingThatHasAlreadyEndedShowsItsLastFrame() {
        val file = File(files.root, "ended.mkv")
        val writer = newWriter(file)
        try {
            fixture.samples.forEach { writer.writeVideoPacket(it.ptsUs, it.keyFrame, it.data) }
            writer.finish()
        } finally {
            writer.close()
        }
        // Opened after the script exited (a Video tile shown again): it reads what the file holds, ends, and keeps its last picture.
        val preview = LiveRecordingPreview(file, "live-preview-test-ended").apply { finish() }
        try {
            waitFor("the preview to end") { preview.state.value == LiveRecordingPreviewState.Ended }
            val last = assertNotNull(preview.frame.value, "the last frame is shown, not a blank picture")
            assertEquals(fixture.samples.maxOf { it.ptsUs }, last.presentationTimeUs)
            assertTrue(preview.awaitStopped(WAIT_MS))
        } finally {
            preview.close()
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

    @Test
    fun aHeaderTheScriptHasNotWrittenYetNeverHoldsOtherVideosBack() {
        // A whole recording, of which the script has written only the first bytes of the header so far.
        val whole = File(files.root, "whole.mkv")
        val writer = newWriter(whole)
        try {
            fixture.samples.forEach { writer.writeVideoPacket(it.ptsUs, it.keyFrame, it.data) }
            writer.finish()
        } finally {
            writer.close()
        }
        val bytes = whole.readBytes()
        val file = File(files.root, "header-pending.mkv").apply { writeBytes(bytes.copyOf(24)) }
        val preview = LiveRecordingPreview(file, "live-preview-test-header")
        try {
            Thread.sleep(600)
            // Another video opened meanwhile (a player, an export): JavaCV starts every grabber inside one app-wide lock.
            val opened = AtomicBoolean()
            val other = thread(isDaemon = true, name = "live-preview-test-other") {
                com.indagium.video.awaitFfmpegNatives()
                com.indagium.video.guardedFrameGrabber(whole).apply {
                    start()
                    stop()
                    release()
                }
                opened.set(true)
            }
            other.join(3_000)
            assertTrue(opened.get(), "another video opens while the live header is still incomplete")
        } finally {
            // The script writes the rest: the picture comes.
            file.appendBytes(bytes.copyOfRange(24, bytes.size))
            preview.finish()
        }
        try {
            waitFor("the picture") { preview.frame.value != null && preview.state.value == LiveRecordingPreviewState.Ended }
        } finally {
            preview.close()
        }
    }

    private fun wholeRecordingBytes(): ByteArray {
        val whole = File(files.root, "whole-${System.nanoTime()}.mkv")
        val writer = newWriter(whole)
        try {
            fixture.samples.forEach { writer.writeVideoPacket(it.ptsUs, it.keyFrame, it.data) }
            writer.finish()
        } finally {
            writer.close()
        }
        return whole.readBytes()
    }

    private fun javaCvOpenStreams(): Int {
        val field = org.bytedeco.javacv.FFmpegFrameGrabber::class.java.getDeclaredField("inputStreams").apply { isAccessible = true }
        return (field.get(null) as Map<*, *>).size
    }

    @Test
    fun aStalledHeaderIsTriedAgainOnlyOnceTheFileGrewAndLeavesNoStreamInJavaCv() {
        val bytes = wholeRecordingBytes()
        val file = File(files.root, "stalled-header.mkv").apply { writeBytes(bytes.copyOf(24)) }
        val streamsBefore = javaCvOpenStreams()
        val preview = LiveRecordingPreview(file, "live-preview-test-stalled-header")
        try {
            Thread.sleep(2_000)
            assertEquals(1, preview.startAttempts.get(), "the same bytes are never opened again")
            assertEquals(streamsBefore, javaCvOpenStreams(), "a failed open leaves no stream behind")
            file.appendBytes(bytes.copyOfRange(24, bytes.size))
            preview.finish()
            waitFor("the picture") { preview.frame.value != null && preview.state.value == LiveRecordingPreviewState.Ended }
        } finally {
            preview.close()
        }
    }

    @Test
    fun bytesWrittenAsAStartGivesUpAreReadByTheNextStart() {
        val bytes = wholeRecordingBytes()
        val file = File(files.root, "late-header.mkv").apply { writeBytes(bytes.copyOf(24)) }
        val preview = LiveRecordingPreview(file, "live-preview-test-late-header")
        val written = AtomicBoolean()
        // The rest arrives just as the first start gives up, then the recording is quiet (it is still running).
        preview.afterStartGaveUp = { if (written.compareAndSet(false, true)) file.appendBytes(bytes.copyOfRange(24, bytes.size)) }
        try {
            // Started again on those bytes while the recording is quiet, not only once it grows further or finishes.
            waitFor("a start on what arrived as the first one gave up") { preview.startAttempts.get() >= 2 }
            preview.finish()
            waitFor("the picture") { preview.frame.value != null }
            assertEquals(2, preview.startAttempts.get())
        } finally {
            preview.close()
        }
    }

    @Test
    fun aHeaderWrittenAByteAtATimeNeverHoldsOtherVideosBackLong() {
        val bytes = wholeRecordingBytes()
        val other = File(files.root, "other.mkv").apply { writeBytes(bytes) }
        val file = File(files.root, "dribbled-header.mkv").apply { writeBytes(bytes.copyOf(8)) }
        val preview = LiveRecordingPreview(file, "live-preview-test-dribble")
        val stop = AtomicBoolean()
        // The script writes its header one byte every 60 ms.
        val dribble = thread(isDaemon = true, name = "live-preview-test-dribble") {
            var next = 8
            while (!stop.get() && next < 200) {
                file.appendBytes(byteArrayOf(bytes[next++]))
                Thread.sleep(60)
            }
        }
        try {
            Thread.sleep(500)
            repeat(3) {
                val started = System.nanoTime()
                com.indagium.video.awaitFfmpegNatives()
                com.indagium.video.guardedFrameGrabber(other).apply {
                    start()
                    stop()
                    release()
                }
                val tookMs = (System.nanoTime() - started) / 1_000_000
                assertTrue(tookMs < 1_500, "another video opens while the live header trickles in: $tookMs ms")
            }
        } finally {
            stop.set(true)
            dribble.join(2_000)
            preview.close()
        }
    }

    @Test
    fun anAudioTrackTheDecoderGuardRefusesLeavesThePictureShown() {
        // Video the guard allows (MPEG-4) with sound it does not (MP2).
        val file = File(files.root, "mp2-audio.mkv")
        val width = 64
        val height = 48
        val recorder = org.bytedeco.javacv.FFmpegFrameRecorder(file, width, height, 1).apply {
            format = "matroska"
            frameRate = 10.0
            videoCodec = org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MPEG4
            sampleRate = 48_000
            audioCodec = org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MP2
        }
        try {
            recorder.start()
            val pixels = java.nio.ByteBuffer.allocate(width * height * 3)
            repeat(20) { frame ->
                pixels.clear()
                repeat(width * height * 3) { pixels.put((frame * 7).toByte()) }
                pixels.flip()
                recorder.recordImage(width, height, 8, 3, width * 3, org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR24, pixels)
                recorder.recordSamples(48_000, 1, java.nio.ShortBuffer.wrap(ShortArray(4_800)))
            }
            recorder.stop()
        } finally {
            runCatching { recorder.release() }
        }

        // Followed while it may still be written: it opens and reads on (it shows the frames that come next), never fails.
        val live = LiveRecordingPreview(file, "live-preview-test-refused-audio-live")
        try {
            waitFor("the live preview to read the file") { live.state.value != LiveRecordingPreviewState.Waiting }
            Thread.sleep(1_000)
            assertTrue(live.state.value !is LiveRecordingPreviewState.Failed, "${live.state.value}")
            assertFalse(live.hasAudio.value)
        } finally {
            live.close()
        }
        // Opened once it ended: its last picture is shown.
        val preview = LiveRecordingPreview(file, "live-preview-test-refused-audio").apply { finish() }
        try {
            waitFor("the preview to end") {
                preview.state.value.let { it == LiveRecordingPreviewState.Ended || it is LiveRecordingPreviewState.Failed }
            }
            assertEquals(LiveRecordingPreviewState.Ended, preview.state.value, "the sound it cannot play never fails the picture")
            assertNotNull(preview.frame.value)
            assertFalse(preview.hasAudio.value, "no sound offered")
        } finally {
            preview.close()
        }
    }

    private val audioFixture by lazy { SyntheticOpusFixture(packetCount = 150, toneFromPacket = 50, toneUntilPacket = 80) }

    private fun newAudioWriter(file: File) = newWriter(file, withAudio = true)

    private fun newWriter(file: File, withAudio: Boolean) =
        StreamingMkvWriter(file, clusterTimeLimitMs = 100, clusterSizeLimitBytes = 2_048).also {
            it.start(fixture.width, fixture.height, fixture.extradata)
            if (withAudio) it.addAudio(LIVE_AUDIO_SAMPLE_RATE_HZ, LIVE_AUDIO_CHANNELS, audioFixture.extradata)
        }

    /** Records when each picture was first seen, so the time its own timeline starts at can be told. */
    private fun watchPictures(preview: LiveRecordingPreview, failed: AtomicBoolean, seenAt: MutableMap<Long, Long>): Thread =
        thread(isDaemon = true, name = "live-preview-test-sampler") {
            while (preview.state.value != LiveRecordingPreviewState.Ended && !failed.get()) {
                preview.frame.value?.let { synchronized(seenAt) { seenAt.putIfAbsent(it.presentationTimeUs / MICROS_PER_MS, System.currentTimeMillis()) } }
                Thread.sleep(2)
            }
        }

    @Test
    fun aRecordingWithAnAudioTrackSaysSoAndPlaysNothingWhileSoundIsOff() {
        val file = File(files.root, "audio-off.mkv")
        val writer = newAudioWriter(file)
        val lines = FakeAudioLines()
        val preview = LiveRecordingPreview(file, "live-preview-test-audio-off", audioLineFactory = lines::open)
        val failed = AtomicBoolean()
        try {
            val feeder = feedRecording(writer, fixture, audioFixture, 0, fixture.samples.size, failed)
            waitFor("the audio track to be seen") { preview.hasAudio.value }
            feeder.join(WAIT_MS)
            writer.finish()
            preview.finish()
            waitFor("the preview to end") { preview.state.value == LiveRecordingPreviewState.Ended }
            assertTrue(!failed.get(), "the writer failed")
            assertEquals(0, lines.opened, "no output line is opened while sound is off")
            assertEquals(0L, lines.bytesWritten)
        } finally {
            preview.close()
            writer.close()
        }
    }

    @Test
    fun soundIsHeardWhenItsPictureTimeComesAndTheLineClosesAtFinish() {
        val file = File(files.root, "audio-on.mkv")
        val writer = newAudioWriter(file)
        val lines = FakeAudioLines()
        val preview = LiveRecordingPreview(file, "live-preview-test-audio-on", audioLineFactory = lines::open)
        val failed = AtomicBoolean()
        try {
            preview.setAudioEnabled(true)
            val seenAt = sortedMapOf<Long, Long>()
            val sampler = watchPictures(preview, failed, seenAt)
            val feeder = feedRecording(writer, fixture, audioFixture, 0, fixture.samples.size, failed)
            waitFor("the audio track to be seen") { preview.hasAudio.value }
            waitFor("the tone to reach the line") { lines.firstSoundAtMs > 0 }
            // The picture's own timeline: wall-clock time of a frame minus its stamp is constant while frames are shown on time.
            val offsets = synchronized(seenAt) { seenAt.entries.map { it.value - it.key } }.sorted()
            assertTrue(offsets.size >= 5, "several pictures were shown: $offsets")
            val timelineStartMs = offsets[offsets.size / 2]
            val expectedHeardMs = timelineStartMs + audioFixture.toneStartMs
            val heardMs = lines.firstSoundAtMs + LINE_BUFFER_MS
            assertTrue(
                abs(heardMs - expectedHeardMs) < SYNC_TOLERANCE_MS,
                "the tone is heard ${heardMs - expectedHeardMs} ms off its picture time (tolerance $SYNC_TOLERANCE_MS ms)",
            )
            feeder.join(WAIT_MS)
            writer.finish()
            preview.finish()
            waitFor("the preview to end") { preview.state.value == LiveRecordingPreviewState.Ended }
            waitFor("the line to be closed") { lines.opened > 0 && lines.closed == lines.opened }
            sampler.join(WAIT_MS)
            assertTrue(!failed.get(), "the writer failed")
            assertTrue(preview.awaitStopped(WAIT_MS), "both threads end after finish()")
        } finally {
            preview.close()
            writer.close()
        }
    }

    @Test
    fun switchingSoundOffClosesTheLineAndStopsWritingToIt() {
        val file = File(files.root, "audio-toggle.mkv")
        val writer = newAudioWriter(file)
        val lines = FakeAudioLines()
        val preview = LiveRecordingPreview(file, "live-preview-test-audio-toggle", audioLineFactory = lines::open)
        val failed = AtomicBoolean()
        try {
            preview.setAudioEnabled(true)
            val feeder = feedRecording(writer, fixture, audioFixture, 0, fixture.samples.size, failed)
            waitFor("sound to reach a line") { lines.bytesWritten > 0 }
            preview.setAudioEnabled(false)
            waitFor("the line to be closed") { lines.closed == lines.opened }
            val opened = lines.opened
            val written = lines.bytesWritten
            Thread.sleep(300)
            assertEquals(opened, lines.opened, "no new line while sound is off")
            assertEquals(written, lines.bytesWritten, "nothing is written while sound is off")
            feeder.join(WAIT_MS)
            writer.finish()
            preview.finish()
            waitFor("the preview to end") { preview.state.value == LiveRecordingPreviewState.Ended }
        } finally {
            preview.close()
            writer.close()
        }
    }

    private companion object {
        // What the device's own buffer adds between a write and the speaker (LivePcmPlayer keeps the line ~50 ms full).
        const val LINE_BUFFER_MS = 50L
        const val SYNC_TOLERANCE_MS = 250L
    }
}
