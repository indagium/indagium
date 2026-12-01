package com.indagium.capture

import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.VideoFrameReference
import com.indagium.model.VideoSource
import com.indagium.streamDltBytes
import com.indagium.utils.logFormatProfileJson
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipMethod
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L
private const val STOPPED_AT_MS = BASE_EPOCH_MS + 10_000L
private const val EXPORTED_AT_MS = 1_700_000_100_000L
private const val VIDEO_BYTES = 4_096
private const val SMALL_AV1_BYTES = 512
private const val FRAME_POSITION_MS = 300L
private const val CLIP_START_MS = 250L
private const val CLIP_END_MS = 1_600L
private const val LOG_ENTRY = "logs/capture.dlt"

/** Save Compact of a stream recording: the zstd log, the AV1 choice and its messages, and where the notes' video frames end up. */
@Suppress("MagicNumber") // Fixture sizes and times.
class StreamCaptureCompactTest {
    @get:Rule val files = TemporaryFolder()

    private val dltProfile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
    private val exporter = StreamCaptureArchiveExporter { EXPORTED_AT_MS }

    @Test
    fun aSmallerAv1VideoReplacesTheOriginalAndTheMessageSaysSo() {
        val setup = setup(videoName = "script-capture-video.mp4")
        val transcoder = FakeTranscoder(av1Bytes = SMALL_AV1_BYTES)

        val result = exporter.export(setup.request(File(setup.root, "smaller.ind"), transcoder))

        assertEquals("Saved smaller.ind · Compact capture exported with AV1 video (lossy; audio copied)", result.message)
        assertEquals(1, transcoder.transcodes)
        assertEquals(setOf(CAPTURE_DESCRIPTOR_NAME, CAPTURED_WITH_INDAGIUM_NAME, LOG_ENTRY, "profile.json", "video/screen.mkv"), entryNames(result.file))
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
            val video = requireNotNull(imported.videoFile)
            assertEquals("screen.mkv", video.name)
            assertEquals(SMALL_AV1_BYTES.toLong(), video.length())
            assertEquals("video/screen.mkv", imported.descriptor.video?.path)
            assertEquals(BASE_EPOCH_MS + VIDEO_START_OFFSET_MS, imported.descriptor.videoStartEpochMs, "AV1 keeps the frame times")
            assertEquals(VIDEO_START_OFFSET_MS, imported.descriptor.videoStartMs)
        }
        assertEquals(VIDEO_BYTES.toLong(), setup.video.length(), "the recording's own video is untouched")
        assertEquals(emptyList(), stagingLeftovers(setup.root))
    }

    @Test
    fun anAv1VideoThatIsNotSmallerIsNotUsedAndTheOriginalKeepsItsOwnExtension() {
        val setup = setup(videoName = "script-capture-video.mp4")
        val transcoder = FakeTranscoder(av1Bytes = VIDEO_BYTES + 1)

        val result = exporter.export(setup.request(File(setup.root, "bigger.ind"), transcoder))

        assertEquals(
            "Saved bigger.ind · Compact capture exported; AV1 would not make this video smaller, so the original video was kept",
            result.message,
        )
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
            assertEquals("video/screen.mp4", imported.descriptor.video?.path)
            assertContentEquals(setup.video.readBytes(), requireNotNull(imported.videoFile).readBytes())
        }
        assertFalse(entryNames(result.file).contains("video/screen.mkv"))
    }

    @Test
    fun anUnavailableEncoderKeepsTheOriginalVideoAndSaysSo() {
        val setup = setup(videoName = "script-capture-video.mkv")
        val transcoder = FakeTranscoder(available = false)

        val result = exporter.export(setup.request(File(setup.root, "unavailable.ind"), transcoder))

        assertEquals(
            "Saved unavailable.ind · Compact capture exported; the AV1 encoder is unavailable in this build, so the original video was kept",
            result.message,
        )
        assertEquals(0, transcoder.transcodes)
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
            assertEquals("video/screen.mkv", imported.descriptor.video?.path)
            assertContentEquals(setup.video.readBytes(), requireNotNull(imported.videoFile).readBytes())
        }
    }

    @Test
    fun aVideoThatIsAlreadyAv1IsCopiedWithoutBeingEncoded() {
        val setup = setup(videoName = "script-capture-video.mkv")
        val transcoder = FakeTranscoder(alreadyAv1 = true)
        val statuses = mutableListOf<String>()

        val result = exporter.export(setup.request(File(setup.root, "av1.ind"), transcoder), onStatus = { statuses += it })

        assertEquals("Saved av1.ind · Compact capture saved; existing AV1 video was copied without conversion", result.message)
        assertEquals(0, transcoder.transcodes)
        assertTrue(statuses.none { it.startsWith("Encoding AV1") })
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
            assertContentEquals(setup.video.readBytes(), requireNotNull(imported.videoFile).readBytes())
        }
    }

    @Test
    fun theLogIsStoredWithZstdAndReopensWithIdenticalBytes() {
        val setup = setup(videoName = "script-capture-video.mkv")

        val result = exporter.export(setup.request(File(setup.root, "zstd.ind"), FakeTranscoder(av1Bytes = SMALL_AV1_BYTES)))

        assertFalse(result.message.contains("zstd is unavailable"))
        ZipFile.builder().setFile(result.file).get().use { zip ->
            assertEquals(ZipMethod.ZSTD.code, zip.getEntry(LOG_ENTRY).method)
            assertEquals(ZipMethod.DEFLATED.code, zip.getEntry("profile.json").method)
            val blurb = zip.getInputStream(zip.getEntry(CAPTURED_WITH_INDAGIUM_NAME)).bufferedReader().readText()
            assertTrue(blurb.contains("Open this .ind"))
            assertTrue(blurb.contains("$LOG_ENTRY is compressed with zstd (ZIP method 93)"), blurb)
            assertFalse(blurb.contains("logcat.log"))
        }
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
            assertContentEquals(setup.recording.readBytes(), imported.logFile.readBytes())
            assertEquals(CaptureArchiveKind.STREAM, imported.descriptor.kind)
            assertEquals(4, imported.descriptor.recordCount)
        }
    }

    @Test
    fun withoutZstdTheLogIsDeflatedAndTheMessageSaysSo() {
        val setup = setup(videoName = "script-capture-video.mkv")
        val noZstd = StreamCaptureArchiveExporter(zstdAvailable = { false }) { EXPORTED_AT_MS }

        val result = noZstd.export(setup.request(File(setup.root, "deflate.ind"), FakeTranscoder(av1Bytes = SMALL_AV1_BYTES)))

        assertEquals(
            "Saved deflate.ind · Compact capture exported with AV1 video (lossy; audio copied)" +
                " (log stored with DEFLATE: zstd is unavailable on this system)",
            result.message,
        )
        ZipFile.builder().setFile(result.file).get().use { zip ->
            assertEquals(ZipMethod.DEFLATED.code, zip.getEntry(LOG_ENTRY).method)
            val blurb = zip.getInputStream(zip.getEntry(CAPTURED_WITH_INDAGIUM_NAME)).bufferedReader().readText()
            assertTrue(blurb.contains("Open this .ind"))
            assertFalse(blurb.contains("zstd"))
        }
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
            assertContentEquals(setup.recording.readBytes(), imported.logFile.readBytes())
        }
    }

    @Test
    fun aLiveCutEncodesWithTheLiveEncoderAndAStoppedOneDoesNot() {
        for ((live, expected) in listOf(true to "live", false to "regular")) {
            val setup = setup(videoName = "script-capture-video.mkv")
            val used = mutableListOf<String>()
            val liveVariant = FakeTranscoder(av1Bytes = SMALL_AV1_BYTES, name = "live", used = used)
            val regular = FakeTranscoder(av1Bytes = SMALL_AV1_BYTES, name = "regular", used = used, liveVariant = liveVariant)

            exporter.export(setup.request(File(setup.root, "which.ind"), regular, records = 0..3, live = live))

            assertEquals(listOf(expected), used, "live = $live")
        }
    }

    @Test
    fun aCutIsSavedAsCompactToo() {
        val setup = setup(videoName = "script-capture-video.mkv")
        val transcoder = FakeTranscoder(av1Bytes = SMALL_AV1_BYTES)

        val result = exporter.export(setup.request(File(setup.root, "cut.ind"), transcoder, records = 1..2, range = CaptureRange.EXPLICIT))

        assertEquals("Saved cut.ind · 2 records · Compact capture exported with AV1 video (lossy; audio copied)", result.message)
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
            assertEquals(CaptureRange.EXPLICIT, imported.descriptor.range)
            assertEquals(2, imported.descriptor.recordCount)
            assertEquals("video/screen.mkv", imported.descriptor.video?.path)
            assertEquals(BASE_EPOCH_MS + VIDEO_START_OFFSET_MS + CLIP_START_MS, imported.descriptor.videoStartEpochMs)
        }
    }

    @Test
    fun aNoteFrameInsideTheVideoPointsAtTheEntryThatShipsWhetherAv1OrTheOriginal() {
        for ((transcoder, shipped) in listOf(
            FakeTranscoder(av1Bytes = SMALL_AV1_BYTES) to "video/screen.mkv",
            FakeTranscoder(av1Bytes = VIDEO_BYTES + 1) to "video/screen.mp4",
        )) {
            val setup = setup(videoName = "script-capture-video.mp4")
            val notes = Annotations(
                blocks = listOf(AnnBlock.Image("f", "frame", "frame", "png", byteArrayOf(1), localFrame(setup.video, FRAME_POSITION_MS))),
            )

            val result = exporter.export(setup.request(File(setup.root, "notes.ind"), transcoder, notes = notes))

            CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported ->
                val frame = requireNotNull(requireNotNull(imported.notes).blocks.filterIsInstance<AnnBlock.Image>().single().videoFrame)
                assertEquals(shipped, assertIs<VideoSource.ArchiveEntry>(frame.source).entryPath)
                assertEquals(FRAME_POSITION_MS, frame.positionMs, "AV1 keeps the positions")
            }
        }
    }

    @Test
    fun aRangeBeforeTheVideoSavesWithoutAVideoAndWithoutNeedingTheEncoder() {
        val setup = setup(videoName = "script-capture-video.mkv", videoStartOffsetMs = 20_000L)
        val transcoder = FakeTranscoder(available = false)

        val result = exporter.export(setup.request(File(setup.root, "novideo.ind"), transcoder, records = 0..3))

        assertEquals("Saved novideo.ind · 4 records · Compact capture exported; video has no usable coverage for this range", result.message)
        assertEquals(0, transcoder.availabilityChecks)
        CaptureArchiveReader.open(result.file, File(setup.root, "cache")).use { imported -> assertNull(imported.videoFile) }
    }

    @Test
    fun aRecordingWithoutAVideoSavesCompactWithoutVideo() {
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(frames()) }
        val manifest = manifest(recording, null, null)
        val request = StreamArchiveRequest(
            recording, manifest, dltProfile, DltRecordScanner.scan(recording), File(root, "plain.ind"), format = CaptureExportFormat.COMPACT,
            compactTranscoder = FakeTranscoder(available = false),
        )

        val result = exporter.export(request)

        assertEquals("Saved plain.ind · Compact capture exported without video", result.message)
    }

    @Test
    fun aRealEncodeRoundTripsAndThePlayableVideoComesBackFromTheArchive() {
        val transcoder = FfmpegAv1CompactVideoTranscoder()
        assumeTrue("The bundled FFmpeg build does not provide libsvtav1", runCatching { transcoder.ensureAvailable() }.isSuccess)
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(frames()) }
        val video = File(root, "script-capture-video.mkv").apply { writeBytes(videoFixture()) }
        val request = StreamArchiveRequest(
            recording, manifest(recording, video.name, BASE_EPOCH_MS), dltProfile, DltRecordScanner.scan(recording), File(root, "real.ind"),
            format = CaptureExportFormat.COMPACT, compactTranscoder = transcoder,
        )

        val result = exporter.export(request)

        assertTrue(result.message.startsWith("Saved real.ind · Compact capture"), result.message)
        CaptureArchiveReader.open(result.file, File(root, "cache")).use { imported ->
            assertContentEquals(recording.readBytes(), imported.logFile.readBytes())
            val shipped = requireNotNull(imported.videoFile)
            assertTrue(shipped.length() > 0)
            FFmpegFrameGrabber(shipped).use { grabber ->
                grabber.start()
                assertNotNull(grabber.grabImage(), "the video decodes from the archive")
            }
        }
    }

    private class Setup(
        val root: File,
        val recording: File,
        val video: File,
        val manifest: StreamCaptureManifest,
        val index: StreamRecordIndex,
        val profile: LogFormatProfile,
    ) {
        fun request(
            destination: File,
            transcoder: CaptureCompactVideoTranscoder,
            records: IntRange? = null,
            live: Boolean = false,
            notes: Annotations? = null,
            range: CaptureRange = if (records == null && !live) CaptureRange.ALL else CaptureRange.CUSTOM,
        ) = StreamArchiveRequest(
            recording, manifest, profile, index, destination, notes, format = CaptureExportFormat.COMPACT, range = range, records = records, live = live,
            videoExporter = FixedClipExporter(), compactTranscoder = transcoder,
        )
    }

    /** Four DLT frames received at +0 to +3 s and a video file whose clock starts [videoStartOffsetMs] into the capture. */
    private fun setup(videoName: String, videoStartOffsetMs: Long = VIDEO_START_OFFSET_MS): Setup {
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(frames()) }
        val video = File(root, videoName).apply { writeBytes(ByteArray(VIDEO_BYTES) { (it % 111).toByte() }) }
        return Setup(
            root, recording, video, manifest(recording, video.name, BASE_EPOCH_MS + videoStartOffsetMs), DltRecordScanner.scan(recording), dltProfile,
        )
    }

    private fun videoFixture(): ByteArray = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }

    private fun frames(): ByteArray =
        streamDltBytes(Instant.ofEpochMilli(BASE_EPOCH_MS), 0L to "zero", 1_000L to "one", 2_000L to "two", 3_000L to "three")

    private fun manifest(recording: File, video: String?, videoStart: Long?) = StreamCaptureManifest(
        kind = StreamCaptureKind.DLT_TCP, title = "Compact test", endpoint = "127.0.0.1:3490", profileJson = logFormatProfileJson(dltProfile),
        recordingFileName = recording.name, startedEpochMs = BASE_EPOCH_MS, endedEpochMs = STOPPED_AT_MS, state = StreamCaptureState.STOPPED,
        videoFileName = video, videoStartEpochMs = videoStart,
    )

    /** A cut's clip: 250 ms to 1600 ms of the video, a few bytes. */
    private class FixedClipExporter : CaptureVideoExporter {
        override fun export(source: File, destination: File, requestedStartMs: Long, requestedEndMs: Long) = clip(source, destination)

        override fun exportFinal(source: File, destination: File, requestedStartMs: Long, requestedEndMs: Long) = clip(source, destination)

        private fun clip(source: File, destination: File): CaptureVideoClip {
            source.copyTo(destination, overwrite = true)
            return CaptureVideoClip(CLIP_START_MS, CLIP_END_MS, CLIP_END_MS - CLIP_START_MS)
        }
    }

    /** Writes [av1Bytes] bytes as the "AV1" result; [alreadyAv1] and [available] model the other branches. */
    private class FakeTranscoder(
        private val av1Bytes: Int = SMALL_AV1_BYTES,
        private val available: Boolean = true,
        private val alreadyAv1: Boolean = false,
        private val name: String = "regular",
        private val used: MutableList<String> = mutableListOf(),
        private val liveVariant: CaptureCompactVideoTranscoder? = null,
    ) : CaptureCompactVideoTranscoder {
        var transcodes = 0
        var availabilityChecks = 0

        override fun ensureAvailable() {
            availabilityChecks++
            if (!available) throw IOException("encoder unavailable")
        }

        override fun isAlreadyAv1(source: File): Boolean = alreadyAv1

        override fun transcode(source: File, destination: File) {
            transcodes++
            used += name
            destination.writeBytes(ByteArray(av1Bytes) { 9 })
        }

        override fun forLiveCapture(): CaptureCompactVideoTranscoder = liveVariant ?: this
    }

    private fun localFrame(video: File, positionMs: Long) = VideoFrameReference(VideoSource.LocalFile(video.absolutePath), video.name, positionMs)

    private fun entryNames(zip: File): Set<String> = ZipFile.builder().setFile(zip).get().use { it.entries.asSequence().map { entry -> entry.name }.toSet() }

    private fun stagingLeftovers(root: File): List<String> = root.list().orEmpty().filter { it.startsWith(".stream-export-") }

    private companion object {
        const val VIDEO_START_OFFSET_MS = 500L
    }
}
