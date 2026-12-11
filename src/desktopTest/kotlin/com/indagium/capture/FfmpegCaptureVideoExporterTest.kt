package com.indagium.capture

import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MPEG4
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S16LE
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR24
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ShortBuffer
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TEST_FRAME_RATE = 10.0
private const val TEST_SAMPLE_RATE = 8_000
private const val TEST_FRAME_COUNT = 40
private const val COVERING_AUDIO_SAMPLE_RATE = 48_000
private const val TRAILER_STRIP_BYTES = 4_096
private const val NEAR_KEYFRAME_FRAME_BUDGET = 300
private const val MP4_FASTSTART_SCAN_BYTES = 4_096

@Suppress("MagicNumber")
class FfmpegCaptureVideoExporterTest {
    @Test
    fun remuxesFromPrecedingKeyframeAndPreservesAudioAndRotation() {
        val source = syntheticCapture()
        val before = sha256(source)
        val sourceCodecs = codecs(source)
        val destination = tempFile("clip", ".mkv")

        val clip = FfmpegCaptureVideoExporter().export(source, destination, 1_500, 3_250)

        assertTrue(clip.actualStartMs in 0..1_500, "clip must begin on a keyframe preceding the request: $clip")
        assertTrue(clip.coveredEndMs in 3_100..3_250, "expected a complete frame before 3250ms, got $clip")
        assertEquals(clip.coveredEndMs - clip.actualStartMs, clip.durationMs)
        assertContentEquals(before, sha256(source), "export must never modify or restart the capture source")

        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.videoStream >= 0, "export should retain video")
            assertTrue(grabber.audioStream >= 0, "export should retain audio")
            assertEquals(sourceCodecs.first, grabber.videoCodec, "video codec and extradata should be stream-copied")
            assertEquals(sourceCodecs.second, grabber.audioCodec, "audio codec should be stream-copied")
            assertTrue(grabber.grabImage() != null, "export should decode a real video frame")
            assertTrue(abs(abs(grabber.displayRotation) - 90.0) < 0.1, "display matrix should survive remux")
        }
    }

    @Test
    fun exportsAPlayableClipFromAMissingTrailerAndTruncatedPacketTail() {
        val complete = syntheticCapture()
        val bytes = complete.readBytes()
        val source = tempFile("truncated-capture", ".mkv").apply {
            writeBytes(bytes.copyOf(bytes.size - minOf(2_048, bytes.size / 10)))
        }
        val destination = tempFile("truncated-clip", ".mkv")

        val clip = FfmpegCaptureVideoExporter().export(source, destination, 0, 10_000)

        assertEquals(0L, clip.actualStartMs)
        assertTrue(clip.coveredEndMs > 2_500, "the committed prefix should retain most video: $clip")
        assertTrue(clip.coveredEndMs < 4_100)
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.grabImage() != null, "finalized export from truncated input must be playable")
        }
    }

    @Test
    fun exportFinalReadsTheFinishedSourceDirectlyAndMatchesExport() {
        val source = syntheticCapture()
        val before = sha256(source)
        val viaSnapshot = tempFile("snapshot-clip", ".mkv")
        val direct = tempFile("final-clip", ".mkv")

        val snapshotClip = FfmpegCaptureVideoExporter().export(source, viaSnapshot, 1_500, 3_250)
        val finalClip = FfmpegCaptureVideoExporter().exportFinal(source, direct, 1_500, 3_250)

        assertEquals(snapshotClip, finalClip)
        assertContentEquals(before, sha256(source), "exportFinal must never modify the source")
        // Matroska embeds a random segment UID, so compare the decoded shape rather than raw bytes.
        assertEquals(codecs(viaSnapshot), codecs(direct), "same streams either way")
        FFmpegFrameGrabber(direct).use { grabber ->
            grabber.start()
            assertTrue(grabber.grabImage() != null, "exportFinal output must be playable")
        }
    }

    @Test
    fun exportFinalToleratesAMissingTrailerAndTruncatedPacketTail() {
        val bytes = syntheticCapture().readBytes()
        val source = tempFile("final-truncated", ".mkv").apply {
            writeBytes(bytes.copyOf(bytes.size - minOf(2_048, bytes.size / 10)))
        }
        val destination = tempFile("final-truncated-clip", ".mkv")

        val clip = FfmpegCaptureVideoExporter().exportFinal(source, destination, 0, 10_000)

        assertEquals(0L, clip.actualStartMs)
        assertTrue(clip.coveredEndMs > 2_500, "the committed prefix should retain most video: $clip")
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.grabImage() != null, "interrupted-session export must be playable")
        }
    }

    @Test
    fun exportFinalRejectsSourceEqualToDestination() {
        val source = syntheticCapture()
        assertFailsWith<IllegalArgumentException> { FfmpegCaptureVideoExporter().exportFinal(source, source, 0, 1_000) }
    }

    @Test
    fun fromStartUsesAndReportsTheFirstKeyframeWhenVideoBeginsAfterZero() {
        val source = syntheticCapture(videoStartOffsetUs = 500_000L)
        val destination = tempFile("offset-clip", ".mkv")

        val clip = FfmpegCaptureVideoExporter().export(source, destination, 0, 1_500)

        assertTrue(clip.actualStartMs in 400..600, "actual start should expose the source video offset: $clip")
        assertTrue(clip.coveredEndMs > clip.actualStartMs)
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.grabImage() != null)
        }
    }

    @Test
    fun snapshotsOnePrefixWhileTheCaptureContinuesAppending() {
        val completeBytes = syntheticCapture().readBytes()
        val initialLength = completeBytes.size * 4 / 5
        val source = tempFile("growing-capture", ".mkv").apply {
            writeBytes(completeBytes.copyOf(initialLength))
        }
        val destination = tempFile("growing-clip", ".mkv")
        val appender = thread(name = "capture-test-appender") {
            RandomAccessFile(source, "rw").use { file ->
                file.seek(initialLength.toLong())
                var offset = initialLength
                while (offset < completeBytes.size) {
                    val count = minOf(97, completeBytes.size - offset)
                    file.write(completeBytes, offset, count)
                    offset += count
                    Thread.sleep(1)
                }
            }
        }

        val clip = FfmpegCaptureVideoExporter().export(source, destination, 0, 10_000)
        appender.join(10_000)

        assertTrue(!appender.isAlive, "fixture append should finish")
        assertContentEquals(completeBytes, source.readBytes(), "export must not interfere with the writer")
        assertTrue(clip.coveredEndMs > 2_000)
        assertTrue(clip.coveredEndMs <= 4_000)
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.grabImage() != null)
        }
    }

    // Regression test for the "exact-start clip" fix: a recording with sparse keyframes (here, one
    // keyframe for the entire fixture — exactly the shape the review found on a real Android
    // emulator, whose encoder produced one keyframe at pts 0 and none for ~20s afterwards) used to
    // force every Since-last-save export to restart from that single keyframe, re-exporting
    // whatever came before the actual request every time. Once the keyframe-to-request gap exceeds
    // the 500ms tolerance, the exporter must decode from that keyframe and re-encode starting at
    // (or within one frame of) the request instead.
    @Test
    fun exactStartReencodesWhenThePrecedingKeyframeIsFarBeforeTheRequest() {
        val source = syntheticCapture(gopSize = TEST_FRAME_COUNT, sparseKeyframes = true, withAudio = false)
        val before = sha256(source)
        val destination = tempFile("exact-start-clip", ".mkv")
        val requestedStartMs = 2_000L
        val requestedEndMs = 3_500L

        val clip = FfmpegCaptureVideoExporter().export(source, destination, requestedStartMs, requestedEndMs)

        assertEquals(requestedStartMs, clip.actualStartMs, "an exact-start clip should land on the very frame requested")
        assertEquals(requestedEndMs, clip.coveredEndMs)
        assertContentEquals(before, sha256(source), "export must never modify or restart the capture source")
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.videoStream >= 0, "the re-encoded clip must still have a video stream")
            assertEquals(
                "h264", grabber.videoCodecName,
                "the exact-start path must have actually re-encoded to one of its H.264 candidates, not stream-copied mpeg4",
            )
            var lastTimestamp = -1L
            var frames = 0
            while (true) {
                val frame = grabber.grabImage() ?: break
                lastTimestamp = frame.timestamp
                frames++
            }
            // Regression coverage for a real bug this test previously missed: FFmpegFrameRecorder
            // .record(Frame) ignores Frame.timestamp entirely (verified against javacv 1.5.14
            // source) and auto-increments at 1/recorder.frameRate per call unless the recorder's
            // own `timestamp` is set explicitly first — without that, a source whose grabbed frame
            // rate doesn't reflect real spacing (an emulator/device recording routinely doesn't)
            // gets its ~1.5s of requested video squashed into a few milliseconds of output, while
            // the reported actualStartMs/coveredEndMs (built from decode-side timestamps, not the
            // recorder's output) kept claiming the correct span — caught only by comparing the
            // written file's own playback duration against the requested span, as this does.
            assertTrue(frames > 1, "expected more than one frame in the requested 1.5s span, got $frames")
            val playedMs = lastTimestamp / 1_000L
            assertTrue(
                playedMs in 1_000..1_600,
                "the encoded clip's own timestamps must span close to the requested 1500ms, got ${playedMs}ms over $frames frame(s)",
            )
        }
    }

    @Test
    fun audioCaptureUsesKeyframeRemuxInsteadOfAudioDroppingExactStartReencode() {
        val source = syntheticCapture(gopSize = TEST_FRAME_COUNT, sparseKeyframes = true)
        val destination = tempFile("audio-exact-start-clip", ".mkv")

        FfmpegCaptureVideoExporter().export(source, destination, 2_000, 3_500)

        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.audioStream >= 0, "an exact-start audio capture must retain its audio stream")
            assertEquals("mpeg4", grabber.videoCodecName, "audio-bearing snapshots stay on stream-copy remux")
            assertEquals(AV_CODEC_ID_PCM_S16LE, grabber.audioCodec)
        }
    }

    // A gap within tolerance must still use the cheap, lossless keyframe-aligned remux — re-encoding
    // is strictly a fallback for when that isn't good enough, not the default path.
    @Test
    fun exactStartLeavesAWithinToleranceGapToTheOrdinaryKeyframeRemux() {
        val source = syntheticCapture(gopSize = TEST_FRAME_COUNT, sparseKeyframes = true)
        val destination = tempFile("within-tolerance-clip", ".mkv")

        val clip = FfmpegCaptureVideoExporter().export(source, destination, 400, 1_500)

        assertEquals(0L, clip.actualStartMs, "a 400ms gap is within tolerance and should stay on the source's only keyframe")
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertEquals("mpeg4", grabber.videoCodecName, "a within-tolerance clip must be the stream-copied original codec")
        }
    }

    // Regression test for a real perf bug this review found: the exact-start path decoded every
    // frame from position 0, which for a long recording (and the short keyframe interval this
    // codebase now records with — see MirrorStreamOptions.keyFrameIntervalSeconds) means
    // software-decoding a large fraction of an hour-long session's video on essentially every
    // Since-last-save snapshot.
    // `positionAtOrBeforeKeyframe` must seek near the target keyframe instead. Verified against a
    // fixture with its trailer stripped off (no Matroska Cues/SeekHead) — a real growing scrcpy MKV
    // snapshot never has a trailer either, only once the recording stops, so a fully-finalized
    // synthetic fixture (with a seek index FFmpeg built in) wouldn't actually exercise the risk this
    // review flagged: whether FFmpeg's seek is trustworthy on exactly this file shape at all.
    @Test
    fun exactStartSeeksNearTheKeyframeInsteadOfDecodingALongTrailerlessRecordingFromItsStart() {
        // A video-only fixture has fewer bytes than the older audio-bearing fixture. Keep extra
        // trailing frames so stripping the Matroska index still leaves coverage through 58s.
        val frameCount = 700
        val gopSize = 100
        val complete = syntheticCapture(gopSize = gopSize, sparseKeyframes = true, frameCount = frameCount, withAudio = false)
        val bytes = complete.readBytes()
        val source = tempFile("long-trailerless-capture", ".mkv").apply {
            writeBytes(bytes.copyOf(bytes.size - TRAILER_STRIP_BYTES))
        }
        val destination = tempFile("long-exact-start-clip", ".mkv")
        var diagnostics: ReencodeDiagnostics? = null
        val exporter = FfmpegCaptureVideoExporter(reencodeDiagnosticsHook = { diagnostics = it })

        // 700 frames @ 10fps = 70s total; gopSize=100 puts keyframes at 0/10/20/30/40/50/60s. Request
        // starting at 55s — well past the 500ms exact-start tolerance from the 50s keyframe, and
        // deep enough into the file (frame 550 of 600) that decoding from 0 would be obvious in
        // framesReadBeforeStart.
        val clip = exporter.export(source, destination, 55_000, 58_000)

        assertTrue(clip.actualStartMs in 54_900..55_100, "expected an exact start near 55000ms, got $clip")
        val seen = assertNotNull(diagnostics, "the exact-start path must have run and reported diagnostics")
        assertTrue(seen.usedSeek, "seeking must be tried and verified on a trailer-less snapshot, not silently skipped")
        assertTrue(
            seen.framesReadBeforeStart < NEAR_KEYFRAME_FRAME_BUDGET,
            "seeking should land within about one gop of the target, not decode the whole recording " +
                "from 0 (${seen.framesReadBeforeStart} frames read before reaching the requested start, of $frameCount total)",
        )
    }

    // Archive v3 / MP4 export: the container is chosen from the DESTINATION file's own extension
    // (see isMp4Destination/muxFormatFor) — no new CaptureVideoExporter parameter, so this is
    // exercised the same way every other test here drives a container choice, just with a ".mp4"
    // destination instead of ".mkv". Uses a VIDEO-ONLY fixture: CaptureArchive.kt's export() never
    // actually requests an MP4 destination when the session recorded audio (see its own doc for the
    // scoped-down fallback), so an audio track is deliberately out of scope for this exporter test.
    @Test
    fun exportsAPlayableFaststartMp4AndPreservesDuration() {
        val source = syntheticVideoOnlyCapture()
        val destination = tempFile("mp4-clip", ".mp4")

        val clip = FfmpegCaptureVideoExporter().export(source, destination, 500, 3_000)

        assertEquals(clip.coveredEndMs - clip.actualStartMs, clip.durationMs)
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.videoStream >= 0, "mp4 export should retain a video stream")
            assertTrue(grabber.grabImage() != null, "mp4 export should decode a real video frame")
        }
        // +faststart must relocate the moov atom near the front of the file instead of leaving it
        // at the very end, so playback/streaming can start before the whole file is available —
        // the whole reason this project chose Matroska for LIVE recording (see this exporter's own
        // module doc) in the first place. A finished export is static, so this is free to fix here.
        val head = destination.inputStream().use { it.readNBytes(MP4_FASTSTART_SCAN_BYTES) }
        assertTrue(
            String(head, Charsets.ISO_8859_1).contains("moov"),
            "moov atom should be relocated near the front of the file by +faststart",
        )
    }

    @Test
    fun rejectsARealAudioOnlyContainerAsHavingNoReadableVideo() {
        val source = syntheticAudioOnlyCapture()
        val failure = assertFailsWith<IOException> {
            FfmpegCaptureVideoExporter().export(source, tempFile("no-video", ".mkv"), 0, 1_000)
        }
        assertTrue(failure.message.orEmpty().contains("no video stream", ignoreCase = true))
    }

    @Test
    fun interruptedExportCleansItsStagingFiles() {
        val directory = Files.createTempDirectory("indagium-interrupted-export").toFile()
        val source = File(directory, "source.mkv").apply { writeBytes(syntheticCapture().readBytes()) }
        val destination = File(directory, "clip.mkv")

        Thread.currentThread().interrupt()
        try {
            assertFailsWith<IOException> {
                FfmpegCaptureVideoExporter().export(source, destination, 0, 1_000)
            }
        } finally {
            Thread.interrupted()
        }

        assertTrue(!destination.exists())
        assertTrue(directory.listFiles().orEmpty().none { it.name.startsWith(".capture-") })
    }

    @Test
    fun aCoveringExportOfAWindowInsideOneFrameKeepsThatFrame() {
        val source = syntheticVideoOnlyCapture()
        // Frames are 100 ms long: 1 520..1 560 lies inside the frame shown from 1 500 to 1 600, which ends after the window.
        for (final in listOf(false, true)) {
            val destination = tempFile("covering", ".mkv")
            val clip = FfmpegCaptureVideoExporter().exportCovering(source, destination, 1_520, 1_560, final)

            assertTrue(clip.actualStartMs <= 1_520 && clip.coveredEndMs >= 1_560, "the frame on screen covers the whole window: $clip")
            FFmpegFrameGrabber(destination).use { grabber ->
                grabber.start()
                assertNotNull(grabber.grabImage(), "the clip holds a real frame")
            }
        }
    }

    @Test
    fun aCoveringExportStartsAtTheFrameOnScreenAtTheRequestedStart() {
        val source = syntheticCapture(gopSize = TEST_FRAME_COUNT, sparseKeyframes = true, withAudio = false)
        val destination = tempFile("covering-exact-start", ".mkv")

        // 2 050 falls inside the frame shown from 2 000 to 2 100, far after the only keyframe: the re-encoded clip starts with it.
        val clip = FfmpegCaptureVideoExporter().exportCovering(source, destination, 2_050, 3_500, final = true)

        assertEquals(2_000L, clip.actualStartMs, "the frame on screen at the requested start is in the clip")
    }

    @Test
    fun everyVideoPacketOfACutDecodesWhenItEndsAmongBFrames() {
        val source = syntheticCapture(gopSize = TEST_FRAME_COUNT, sparseKeyframes = true, withAudio = false, bFrames = 2)
        for (covering in listOf(false, true)) {
            for (endMs in 1_950L..2_350L step 100L) {
                val destination = tempFile("bframes", ".mkv")
                val exporter = FfmpegCaptureVideoExporter()
                val clip = if (covering) {
                    exporter.exportCovering(source, destination, 0, endMs, final = true)
                } else {
                    exporter.export(source, destination, 0, endMs)
                }
                var packets = 0
                FFmpegFrameGrabber(destination).use { grabber ->
                    grabber.start()
                    while (true) {
                        val packet = grabber.grabPacket() ?: break
                        if (packet.stream_index() == grabber.videoStream) packets++
                    }
                }
                var frames = 0
                var lastUs = -1L
                val shownUs = ArrayList<Long>()
                FFmpegFrameGrabber(destination).use { grabber ->
                    grabber.start()
                    while (true) {
                        val frame = grabber.grabImage() ?: break
                        frames++
                        lastUs = maxOf(lastUs, frame.timestamp)
                        shownUs += frame.timestamp
                    }
                }
                if (covering) assertCoversEveryFrameShown(clip, shownUs)
                assertEquals(packets, frames, "every packet of the cut decodes (covering=$covering, end=$endMs, $clip)")
                assertTrue(lastUs / 1_000 + 100 >= clip.coveredEndMs - clip.actualStartMs, "the clip shows video to its covered end: $clip, last $lastUs")
                if (!covering) {
                    // An ordinary cut keeps a B-frame's reference frame only when it is shown inside the window too.
                    assertTrue(lastUs / 1_000 + 100 <= endMs, "an ordinary cut shows nothing after its requested end: end $endMs, last $lastUs, $clip")
                    assertTrue(clip.coveredEndMs <= endMs, "an ordinary cut never claims video past its end: $clip")
                }
            }
        }
    }

    @Test
    fun aCutOfH264WhoseReferencePacketsCarryNoDecodeTimeStillDecodesEveryPacket() {
        // libx264 with B-frames in Matroska: the demuxer gives the first reference packets (the one shown after the B-frames decoded
        // behind it) no DTS, so a decode-order bound taken from decode times would drop a reference frame a kept B-frame needs.
        val source = tempFile("h264-bframes", ".mkv")
        source.writeBytes(javaClass.getResourceAsStream("/video/h264-bframes-no-dts.mkv")!!.readBytes())
        for (covering in listOf(false, true)) {
            for (endMs in 150L..1_550L step 100L) {
                val destination = tempFile("h264-cut", ".mkv")
                val exporter = FfmpegCaptureVideoExporter()
                val clip = if (covering) {
                    exporter.exportCovering(source, destination, 0, endMs, final = true)
                } else {
                    exporter.export(source, destination, 0, endMs)
                }
                val packets = FFmpegFrameGrabber(destination).use { grabber ->
                    grabber.start()
                    generateSequence { grabber.grabPacket() }.count { it.stream_index() == grabber.videoStream }
                }
                var frames = 0
                var lastUs = -1L
                val shownUs = ArrayList<Long>()
                FFmpegFrameGrabber(destination).use { grabber ->
                    grabber.start()
                    while (true) {
                        val frame = grabber.grabImage() ?: break
                        frames++
                        lastUs = maxOf(lastUs, frame.timestamp)
                        shownUs += frame.timestamp
                    }
                }
                if (covering) assertCoversEveryFrameShown(clip, shownUs)
                assertEquals(packets, frames, "every packet of the cut decodes (covering=$covering, end=$endMs, $clip)")
                if (covering) {
                    assertTrue(lastUs / 1_000 + 100 >= endMs, "a covering cut shows the frame on screen at its end: end $endMs, last $lastUs")
                } else {
                    assertTrue(lastUs / 1_000 + 100 <= endMs, "an ordinary cut shows nothing after its end: end $endMs, last $lastUs")
                }
            }
        }
    }

    @Test
    fun aCoveringCutHoldsAFrameUntilTheNextOneInAVariableFrameRateGap() {
        // Frames every 100 ms up to 1 900, each packet 100 ms long; the screen then did not change until 3 500, the next frame written.
        val source = variableFrameRateCapture(lastBeforeGapMs = 1_900, nextAfterGapMs = 3_500)
        val destination = tempFile("vfr-gap", ".mkv")

        val clip = FfmpegCaptureVideoExporter().exportCovering(source, destination, 0, 2_600, final = true)

        assertTrue(clip.coveredEndMs >= 2_600, "the frame shown from 1 900 is still on screen at the window's end: $clip")
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            assertTrue(grabber.lengthInTime / 1_000 >= 2_600, "the clip holds that frame up to the end it reports: ${grabber.lengthInTime} us, $clip")
        }
    }

    @Test
    fun aLiveCoveringCutHoldsTheFrameStillOnScreenToTheRequestedEnd() {
        // A live variable-frame-rate recording: frames every 100 ms up to 1 900, and nothing written since (the screen has not changed).
        val source = variableFrameRateCapture(lastBeforeGapMs = 1_900, nextAfterGapMs = Long.MIN_VALUE)

        val live = FfmpegCaptureVideoExporter().exportCovering(source, tempFile("vfr-live", ".mkv"), 0, 2_600, final = false)
        assertTrue(live.coveredEndMs >= 2_600, "the frame shown from 1 900 is still on screen while it records: $live")
        // A stopped recording has nothing after its last frame: that frame ends where its packet says.
        val stopped = FfmpegCaptureVideoExporter().exportCovering(source, tempFile("vfr-stopped", ".mkv"), 0, 2_600, final = true)
        assertEquals(2_000L, stopped.coveredEndMs)
    }

    /**
     * A covering cut's coverage (the video the clip holds, by which frame notes are placed) reaches the end of every frame the clip shows,
     * a B-frame's reference frame kept past the requested end included: one frame interval past the last one shown.
     */
    private fun assertCoversEveryFrameShown(clip: CaptureVideoClip, shownUs: List<Long>) {
        val sorted = shownUs.sorted()
        val intervalMs = sorted.zipWithNext { a, b -> b - a }.filter { it > 0 }.minOrNull()?.div(1_000) ?: return
        val lastShownEndMs = sorted.last() / 1_000 + intervalMs
        assertTrue(clip.coveredEndMs - clip.actualStartMs + 1 >= lastShownEndMs, "the clip shows video to $lastShownEndMs ms past its start: $clip")
    }

    @Test
    fun aWindowAfterAStoppedVideoEndedGetsNoEarlierFootage() {
        // A stopped recording whose last frame starts at 1 900 and ends at 2 000; the window is from 5 000 to 6 000.
        val source = variableFrameRateCapture(lastBeforeGapMs = 1_900, nextAfterGapMs = Long.MIN_VALUE)
        assertFailsWith<IOException> {
            FfmpegCaptureVideoExporter().exportCovering(source, tempFile("after-end", ".mkv"), 5_000, 6_000, final = true)
        }
        // While it still records, the frame written last is still on screen in that window.
        val live = FfmpegCaptureVideoExporter().exportCovering(source, tempFile("after-end-live", ".mkv"), 5_000, 6_000, final = false)
        assertTrue(live.coveredEndMs >= 6_000, live.toString())
    }

    @Test
    fun anOrdinaryCutOfAScreenThatStoppedChangingBeforeItHoldsTheLastPicture() {
        // Frames every 100 ms up to 1 900, whose nominal end is 2 000; then nothing, or the next change at 3 900.
        for (nextChangeMs in listOf(Long.MIN_VALUE, 3_900L)) for (live in listOf(false, true)) {
            val source = variableFrameRateCapture(lastBeforeGapMs = 1_900, nextAfterGapMs = nextChangeMs)
            val destination = tempFile("held", ".mkv")
            val exporter = FfmpegCaptureVideoExporter()
            val case = "next=$nextChangeMs live=$live"

            val clip = if (live) exporter.export(source, destination, 2_500, 3_500) else exporter.exportFinal(source, destination, 2_500, 3_500)

            assertEquals(1_900L, clip.actualStartMs, "$case: starts with the picture on screen at 2 500")
            assertEquals(3_500L, clip.coveredEndMs, "$case: holds it to the requested end, never past it")
            // The video a live recording may still be writing is not claimed: the next Since-last-save goes on from its last frame.
            assertEquals(if (live) 2_000L else 3_500L, clip.framesEndMs, case)
            val (frames, lastMs) = decodedFrames(destination)
            assertTrue(frames in 1..3, "$case: only the held picture, got $frames frames")
            assertTrue(lastMs + 100 >= clip.durationMs, "$case: the clip shows it to its end, last frame at $lastMs ms")
            assertEquals(2_000L, exporter.coverageEndMs(source, 2_500, 3_500), "$case: the coverage probe still says where the frames end")
        }
    }

    @Test
    fun anOrdinaryCutInsideTheFirstPictureOfAStaticRecordingHoldsIt() {
        // Only the keyframe at 0, on screen for 5 s: the recording started on a screen that did not change.
        val source = longLastFrameCapture(lastFrameMs = 0, lastFrameDurationMs = 5_000)
        for (live in listOf(false, true)) {
            val destination = tempFile("held-first", ".mkv")
            val exporter = FfmpegCaptureVideoExporter()

            val clip = if (live) exporter.export(source, destination, 1_000, 2_000) else exporter.exportFinal(source, destination, 1_000, 2_000)

            assertEquals(0L, clip.actualStartMs, "live=$live: starts with the picture on screen at 1 000")
            assertEquals(2_000L, clip.coveredEndMs, "live=$live: holds it to the requested end, never past it")
            // The picture's own length reaches past the window, so even a live recording has proved it.
            assertEquals(2_000L, clip.framesEndMs, "live=$live")
            assertTrue(decodedFrames(destination).first >= 1, "live=$live: the held picture is in the clip")
            // Its own packet lasts 5 s: the clip writes it with the length it reports, not past it.
            val lengthMs = FFmpegFrameGrabber(destination).use { grabber ->
                grabber.start()
                grabber.lengthInTime / 1_000
            }
            assertTrue(lengthMs in clip.durationMs - 100..clip.durationMs + 100, "live=$live: clip lasts $lengthMs ms, reports $clip")
        }
    }

    @Test
    fun anOrdinaryCutOfAStaticScreenKeepsTheSoundOfItsWindow() {
        // The picture stops changing at 1 900; the sound goes on to 4 000.
        val source = syntheticCapture(
            gopSize = TEST_FRAME_COUNT, sparseKeyframes = true, sampleRate = COVERING_AUDIO_SAMPLE_RATE, lastVideoFrameMs = 1_900,
        )
        val destination = tempFile("held-sound", ".mkv")

        val clip = FfmpegCaptureVideoExporter().exportFinal(source, destination, 2_500, 3_500)

        assertEquals(3_500L, clip.coveredEndMs)
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            val heard = generateSequence { grabber.grabSamples() }.map { it.timestamp / 1_000 + clip.actualStartMs }.toList()
            assertTrue(heard.isNotEmpty() && heard.first() >= 2_500 && heard.last() <= 3_500, "only the window's sound: $heard")
        }
    }

    /** How many pictures [file] decodes to and the last one's time in ms. */
    private fun decodedFrames(file: File): Pair<Int, Long> = FFmpegFrameGrabber(file).use { grabber ->
        grabber.start()
        val times = generateSequence { grabber.grabImage() }.map { it.timestamp / 1_000 }.toList()
        times.size to (times.maxOrNull() ?: -1L)
    }

    /** [syntheticCapture]'s sparse-keyframe frames up to [lastBeforeGapMs] and the one at [nextAfterGapMs], with their nominal durations. */
    private fun variableFrameRateCapture(lastBeforeGapMs: Long, nextAfterGapMs: Long): File {
        val base = syntheticCapture(gopSize = TEST_FRAME_COUNT, sparseKeyframes = true, withAudio = false)
        val output = tempFile("vfr-source", ".mkv")
        FFmpegFrameGrabber(base).use { grabber ->
            grabber.start()
            FFmpegFrameRecorder(output, grabber.imageWidth, grabber.imageHeight, 0).use { recorder ->
                recorder.format = "matroska"
                recorder.videoCodec = grabber.videoCodec
                recorder.start(grabber.formatContext)
                val timeBase = grabber.formatContext.streams(grabber.videoStream).time_base()

                fun ticks(ms: Long) = ms * timeBase.den() / (1_000L * timeBase.num())
                while (true) {
                    val packet = grabber.grabPacket() ?: break
                    if (packet.pts() <= ticks(lastBeforeGapMs) || packet.pts() == ticks(nextAfterGapMs)) recorder.recordPacket(packet)
                }
            }
        }
        return output
    }

    @Test
    fun aReencodedCutOfALongLastFrameHoldsThatFrameToTheEndItReports() {
        // Frames every 100 ms up to 1 900, whose frame then stays on screen for 3 s (a screen that did not change): no frame until 4 900.
        val source = longLastFrameCapture(lastFrameMs = 1_900, lastFrameDurationMs = 3_000)
        val destination = tempFile("long-last-frame", ".mkv")

        // Far after the only keyframe: the exact-start re-encode path.
        val clip = FfmpegCaptureVideoExporter().exportCovering(source, destination, 2_050, 2_600, final = true)

        assertEquals(1_900L, clip.actualStartMs, "the clip starts with the frame on screen at 2 050")
        assertTrue(clip.coveredEndMs >= 2_600, "the frame on screen covers the window: $clip")
        var lastUs = -1L
        var frames = 0
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            while (true) {
                val frame = grabber.grabImage() ?: break
                frames++
                lastUs = maxOf(lastUs, frame.timestamp)
            }
        }
        assertTrue(frames >= 2, "the long frame is written again near the end it reports: $frames frames")
        assertTrue(lastUs / 1_000 + 100 >= clip.coveredEndMs - clip.actualStartMs, "the clip holds video up to its reported end: $clip, last $lastUs")
    }

    /** [syntheticCapture]'s sparse-keyframe frames up to [lastFrameMs], remuxed so that frame's packet lasts [lastFrameDurationMs]. */
    private fun longLastFrameCapture(lastFrameMs: Long, lastFrameDurationMs: Long): File {
        val base = syntheticCapture(gopSize = TEST_FRAME_COUNT, sparseKeyframes = true, withAudio = false)
        val output = tempFile("long-last-frame-source", ".mkv")
        FFmpegFrameGrabber(base).use { grabber ->
            grabber.start()
            FFmpegFrameRecorder(output, grabber.imageWidth, grabber.imageHeight, 0).use { recorder ->
                recorder.format = "matroska"
                recorder.videoCodec = grabber.videoCodec
                recorder.start(grabber.formatContext)
                val timeBase = grabber.formatContext.streams(grabber.videoStream).time_base()
                val lastTicks = lastFrameMs * timeBase.den() / (1_000L * timeBase.num())
                while (true) {
                    val packet = grabber.grabPacket() ?: break
                    if (packet.pts() > lastTicks) continue
                    if (packet.pts() == lastTicks) packet.duration(lastFrameDurationMs * timeBase.den() / (1_000L * timeBase.num()))
                    recorder.recordPacket(packet)
                }
            }
        }
        return output
    }

    @Test
    fun aCoveringExportKeepsOnlyAudioHeardWhollyInsideTheRequestedWindow() {
        // At 48 kHz each PCM audio packet lasts 8 192 samples (about 171 ms): they start at about 853, 1 024, 1 195, 1 365, 1 536 ms...
        val source = syntheticCapture(sampleRate = COVERING_AUDIO_SAMPLE_RATE)
        val destination = tempFile("covering-audio", ".mkv")

        val clip = FfmpegCaptureVideoExporter().exportCovering(source, destination, 1_000, 1_700, final = true)

        assertEquals(1_000L, clip.actualStartMs, "a keyframe on every frame: the clip starts at the window")
        val audioStartsUs = mutableListOf<Long>()
        FFmpegFrameGrabber(destination).use { grabber ->
            grabber.start()
            while (true) {
                val samples = grabber.grabSamples() ?: break
                audioStartsUs += samples.timestamp
            }
        }
        // The packets across 1 000 (from 853) and across 1 700 (from 1 536) would carry sound from outside the window: left out.
        assertEquals(3, audioStartsUs.size, "only 1 024, 1 195 and 1 365: $audioStartsUs")
        assertTrue(audioStartsUs.all { it >= 0L && it + 170_000L <= 700_000L }, "every packet lies inside the window: $audioStartsUs")
    }

    @Test
    fun audioFromBeforeTheRequestedStartStaysOutWhenTheVideoStartsAtAnEarlierKeyframe() {
        // One keyframe every 4 s: a window from 2.5 s starts its video at the keyframe at 0.
        val source = syntheticCapture(gopSize = 40, sparseKeyframes = true, frameCount = 60, sampleRate = COVERING_AUDIO_SAMPLE_RATE)
        val destination = tempFile("early-keyframe-audio", ".mkv")

        for (covering in listOf(true, false)) {
            val clip = if (covering) {
                FfmpegCaptureVideoExporter().exportCovering(source, destination, 2_500, 3_500, final = true)
            } else {
                FfmpegCaptureVideoExporter().export(source, destination, 2_500, 3_500)
            }
            assertTrue(clip.actualStartMs < 2_500, "the video starts at an earlier keyframe: ${clip.actualStartMs}")
            val requestedStartInClipUs = (2_500L - clip.actualStartMs) * 1_000L
            val audioStartsUs = mutableListOf<Long>()
            FFmpegFrameGrabber(destination).use { grabber ->
                grabber.start()
                while (true) {
                    val samples = grabber.grabSamples() ?: break
                    audioStartsUs += samples.timestamp
                }
            }
            assertTrue(audioStartsUs.isNotEmpty(), "the window's own audio is kept (covering=$covering)")
            assertTrue(
                audioStartsUs.all { it >= requestedStartInClipUs - 1_000L },
                "no sound from before the requested start (covering=$covering, from $requestedStartInClipUs us): $audioStartsUs",
            )
        }
    }

    @Test
    fun aFinishedVideosDurationIsReadFromItsContainer() {
        // Video only: the container's duration is its longest stream's, and the synthetic sound track runs on past the picture.
        val source = syntheticCapture(frameCount = 30, withAudio = false)
        val durationMs = assertNotNull(FfmpegCaptureVideoExporter().containerEndMs(source))
        // 30 frames at 10 fps.
        assertTrue(durationMs in 2_800L..3_300L, "$durationMs ms")
        assertNull(FfmpegCaptureVideoExporter().containerEndMs(File(source.parentFile, "missing.mkv")))
    }

    @Test
    fun aFinishedVideosFramesAreReadToTheEndOfItsLast() {
        // The sound runs on past the picture: only the video packets count.
        val source = syntheticCapture(frameCount = 30, withAudio = true)
        val durationMs = assertNotNull(FfmpegCaptureVideoExporter().framesEndMs(source))
        assertTrue(durationMs in 2_800L..3_300L, "$durationMs ms")
        assertNull(FfmpegCaptureVideoExporter().framesEndMs(File(source.parentFile, "missing.mkv")))
    }

    @Test
    fun aVideoWithAnOffsetUsesTheSameEndTimestampForCutsAndSpaceChecks() {
        val source = syntheticCapture(videoStartOffsetUs = 10_000_000L, frameCount = 30, withAudio = false)
        val exporter = FfmpegCaptureVideoExporter()
        val frameEnd = assertNotNull(exporter.framesEndMs(source))
        val cutEnd = exporter.coverageEndMs(source, requestedStartMs = 11_000L, requestedEndMs = 15_000L)

        assertTrue(frameEnd in 12_800L..13_300L, "$frameEnd ms")
        assertEquals(cutEnd, frameEnd)
        assertTrue(assertNotNull(exporter.containerEndMs(source)) >= frameEnd)
    }

    private fun syntheticCapture(
        videoStartOffsetUs: Long = 0L,
        gopSize: Int = TEST_FRAME_RATE.toInt(),
        // The default per-frame content (a large full-frame color swing every frame) makes
        // FFmpeg's native mpeg4 encoder insert a scene-cut keyframe on essentially every frame
        // regardless of gopSize — fine for the other fixtures below (they only need "keyframes
        // roughly every gopSize frames", asserted with a permissive range), but it defeats a sparse-
        // keyframe fixture outright: verified empirically that even gopSize == TEST_FRAME_COUNT
        // still produced a keyframe on every single frame. Setting this disables scene-cut
        // detection (sc_threshold) and uses a much gentler per-frame delta, matching a real mostly-
        // static device screen and actually respecting gopSize as the sole keyframe interval.
        sparseKeyframes: Boolean = false,
        frameCount: Int = TEST_FRAME_COUNT,
        withAudio: Boolean = true,
        sampleRate: Int = TEST_SAMPLE_RATE,
        // B-frames between the reference frames: a frame shown before a reference frame decoded ahead of it.
        bFrames: Int = 0,
        // No picture after this time while the sound goes on: a screen that stopped changing.
        lastVideoFrameMs: Long = Long.MAX_VALUE,
    ): File {
        val output = tempFile("synthetic-capture", ".mkv")
        val width = 64
        val height = 48
        val pixels = ByteBuffer.allocate(width * height * 3)
        val recorder = FFmpegFrameRecorder(output, width, height, if (withAudio) 1 else 0).apply {
            format = "matroska"
            frameRate = TEST_FRAME_RATE
            this.gopSize = gopSize
            videoCodec = AV_CODEC_ID_MPEG4
            videoBitrate = 300_000
            if (withAudio) {
                this.sampleRate = sampleRate
                audioCodec = AV_CODEC_ID_PCM_S16LE
            }
            setDisplayRotation(90.0)
            setVideoMetadata("capture-test", "orientation-and-audio")
            if (sparseKeyframes) setVideoOption("sc_threshold", "1000000000")
            if (bFrames > 0) setVideoOption("bf", bFrames.toString())
        }
        try {
            recorder.start()
            if (videoStartOffsetUs > 0L) recorder.timestamp = videoStartOffsetUs
            repeat(frameCount) { frameIndex ->
                pixels.clear()
                repeat(width * height) {
                    if (sparseKeyframes) {
                        val shade = (frameIndex % 4).toByte()
                        pixels.put(shade)
                        pixels.put(shade)
                        pixels.put(shade)
                    } else {
                        pixels.put((frameIndex * 5 % 255).toByte())
                        pixels.put((frameIndex * 11 % 255).toByte())
                        pixels.put((frameIndex * 17 % 255).toByte())
                    }
                }
                pixels.flip()
                if (frameIndex * 100L <= lastVideoFrameMs) recorder.recordImage(width, height, 8, 3, width * 3, AV_PIX_FMT_BGR24, pixels)
                if (withAudio) {
                    val samplesPerFrame = sampleRate / TEST_FRAME_RATE.toInt()
                    val samples = ShortArray(samplesPerFrame) { sampleIndex ->
                        val position = frameIndex * samplesPerFrame + sampleIndex
                        (sin(position * 2.0 * Math.PI * 440.0 / sampleRate) * Short.MAX_VALUE / 8).toInt().toShort()
                    }
                    recorder.recordSamples(sampleRate, 1, ShortBuffer.wrap(samples))
                }
            }
            recorder.stop()
        } finally {
            runCatching { recorder.release() }
        }
        return output
    }

    /** Same shape as [syntheticCapture]'s default (dense, near-every-frame keyframes — see that
     *  function's own comment) but with no audio track at all, for the MP4 export test: production
     *  never requests an MP4 destination when the session recorded audio, so an MP4-container test
     *  fixture never needs one either. */
    private fun syntheticVideoOnlyCapture(): File {
        val output = tempFile("synthetic-video-only-capture", ".mkv")
        val width = 64
        val height = 48
        val pixels = ByteBuffer.allocate(width * height * 3)
        val recorder = FFmpegFrameRecorder(output, width, height, 0).apply {
            format = "matroska"
            frameRate = TEST_FRAME_RATE
            videoCodec = AV_CODEC_ID_MPEG4
            videoBitrate = 300_000
        }
        try {
            recorder.start()
            repeat(TEST_FRAME_COUNT) { frameIndex ->
                pixels.clear()
                repeat(width * height) {
                    pixels.put((frameIndex * 5 % 255).toByte())
                    pixels.put((frameIndex * 11 % 255).toByte())
                    pixels.put((frameIndex * 17 % 255).toByte())
                }
                pixels.flip()
                recorder.recordImage(width, height, 8, 3, width * 3, AV_PIX_FMT_BGR24, pixels)
            }
            recorder.stop()
        } finally {
            runCatching { recorder.release() }
        }
        return output
    }

    private fun syntheticAudioOnlyCapture(): File {
        val output = tempFile("synthetic-audio", ".mkv")
        val recorder = FFmpegFrameRecorder(output, 1).apply {
            format = "matroska"
            sampleRate = TEST_SAMPLE_RATE
            audioCodec = AV_CODEC_ID_PCM_S16LE
        }
        try {
            recorder.start()
            recorder.recordSamples(TEST_SAMPLE_RATE, 1, ShortBuffer.wrap(ShortArray(TEST_SAMPLE_RATE)))
            recorder.stop()
        } finally {
            runCatching { recorder.release() }
        }
        return output
    }

    private fun tempFile(prefix: String, suffix: String): File =
        Files.createTempFile("indagium-$prefix-", suffix).toFile().apply { deleteOnExit() }

    private fun sha256(file: File): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    private fun codecs(file: File): Pair<Int, Int> = FFmpegFrameGrabber(file).use { grabber ->
        grabber.start()
        grabber.videoCodec to grabber.audioCodec
    }
}
