package com.indagium.capture

import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.VideoFrameReference
import com.indagium.model.VideoSource
import com.indagium.streamDltBytes
import com.indagium.streamLineTimingBytes
import com.indagium.utils.logFormatProfileJson
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L
private const val SECOND_OFFSET_MS = 1_500L
private const val THIRD_OFFSET_MS = 3_000L
private const val VIDEO_LEAD_MS = 1_000L
private const val FRAME_POSITION_MS = 750L
private const val EXPORTED_AT_MS = 1_700_000_100_000L

/** The stream archive writer: what it stages for a DLT and a text recording, and that a failure leaves nothing behind. */
class StreamCaptureArchiveExporterTest {
    @get:Rule val files = TemporaryFolder()

    private val dltProfile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
    private val csvProfile = LogFormatProfile(
        id = "bench-csv", name = "Bench CSV", engine = LogFormatEngine.CSV, hasHeader = true,
        fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
    )
    private val exporter = StreamCaptureArchiveExporter { EXPORTED_AT_MS }

    @Test
    fun wholeExportWaitsForTheRecordingLeaseToBeReleased() {
        val root = files.newFolder()
        val recording = File(root, "active.dlt").apply {
            writeBytes(streamDltBytes(Instant.ofEpochMilli(BASE_EPOCH_MS), 0L to "one"))
        }
        val manifest = manifest(StreamCaptureKind.DLT_TCP, recording, dltProfile).copy(state = StreamCaptureState.RECORDING)
        val destination = File(root, "archive.zip")
        val request = request(recording, manifest, dltProfile, DltRecordScanner.scan(recording), destination)
        assertNotNull(CaptureRecordingLease.createForFile(streamRecordingLeaseFile(recording))).use {
            val failure = assertFailsWith<IllegalStateException> { exporter.export(request) }
            assertEquals(STREAM_RECORDING_LEASE_HELD_MESSAGE, failure.message)
            assertFalse(destination.exists())
        }
        val lease = streamRecordingLeaseFile(recording)
        assertTrue(lease.delete())
        assertTrue(lease.mkdir())
        val failure = assertFailsWith<IllegalStateException> { exporter.export(request) }
        assertEquals(StreamRecordingLockFailure.UNAVAILABLE.message, failure.message)
        assertFalse(destination.exists())
        assertTrue(lease.delete())

        assertEquals(destination, exporter.export(request).file)
    }

    @Test
    fun aDltRecordingIsSavedWholeWithItsCoverageAndNoTimingOrVideo() {
        val root = files.newFolder()
        val bytes = streamDltBytes(Instant.ofEpochMilli(BASE_EPOCH_MS), 0L to "one", SECOND_OFFSET_MS to "two", THIRD_OFFSET_MS to "three")
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(bytes) }
        val manifest = manifest(StreamCaptureKind.DLT_TCP, recording, dltProfile, endpoint = "127.0.0.1:3490", title = "DLT — lab")
        val destination = File(root, "out/dlt.zip")

        val result = exporter.export(request(recording, manifest, dltProfile, DltRecordScanner.scan(recording), destination))

        assertEquals(destination, result.file)
        assertEquals("Saved dlt.zip", result.message)
        assertTrue(destination.isFile)
        CaptureArchiveReader.open(destination, File(root, "cache")).use { imported ->
            val descriptor = imported.descriptor
            assertEquals(CaptureArchiveKind.STREAM, descriptor.kind)
            assertEquals(CAPTURE_STREAM_ARCHIVE_VERSION, descriptor.formatVersion)
            assertEquals(CaptureArchiveStreamSource(StreamCaptureKind.DLT_TCP, "DLT — lab", "127.0.0.1:3490"), descriptor.streamSource)
            assertEquals("127.0.0.1:3490", descriptor.device.serial)
            assertEquals(dltProfile.id, imported.logProfile?.id)
            assertEquals(LogFormatEngine.DLT, imported.logProfile?.engine)
            assertContentEquals(bytes, imported.logFile.readBytes())
            assertEquals("capture.dlt", imported.logFile.name)
            assertEquals(3, descriptor.recordCount)
            assertEquals(BASE_EPOCH_MS, descriptor.logStartEpochMs)
            assertEquals(BASE_EPOCH_MS + THIRD_OFFSET_MS, descriptor.logEndEpochMs)
            assertEquals(THIRD_OFFSET_MS, descriptor.logEndMs)
            assertEquals(EXPORTED_AT_MS, descriptor.exportedEpochMs)
            assertEquals(CaptureRange.ALL, descriptor.range)
            assertNull(descriptor.lineTiming)
            assertNull(imported.lineTiming)
            assertNull(descriptor.video)
            assertNull(descriptor.videoStartEpochMs)
            assertNull(descriptor.notes)
        }
        assertEquals(
            setOf(CAPTURE_DESCRIPTOR_NAME, CAPTURED_WITH_INDAGIUM_NAME, "logs/capture.dlt", "profile.json"),
            entryNames(destination),
        )
        assertEquals(listOf("dlt.zip"), File(root, "out").list().orEmpty().toList(), "no staging folder is left beside the archive")
    }

    @Test
    fun aDltRecordingWhoseTimesAreOutOfOrderStillHasValidCoverage() {
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply {
            writeBytes(streamDltBytes(Instant.ofEpochMilli(BASE_EPOCH_MS), THIRD_OFFSET_MS to "late", 0L to "early", SECOND_OFFSET_MS to "middle"))
        }
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, dltProfile)
        val index = DltRecordScanner.scan(recording)
        assertFalse(index.ascending)

        exporter.export(request(recording, manifest, dltProfile, index, File(root, "unordered.zip")))

        CaptureArchiveReader.open(File(root, "unordered.zip"), File(root, "cache")).use { imported ->
            assertEquals(BASE_EPOCH_MS, imported.descriptor.logStartEpochMs)
            assertEquals(BASE_EPOCH_MS + THIRD_OFFSET_MS, imported.descriptor.logEndEpochMs)
            assertEquals(THIRD_OFFSET_MS, imported.descriptor.logEndMs)
        }
    }

    @Test
    fun aCsvRecordingKeepsItsTimingVideoAndNotesWithTheFrameOnTheArchivedVideo() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.csv").apply { writeText("time,message\n1,first\n2,second\n") }
        val timingBytes = streamLineTimingBytes(1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + VIDEO_LEAD_MS, 3L to BASE_EPOCH_MS + THIRD_OFFSET_MS)
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply { writeBytes(timingBytes) }
        val videoBytes = videoFixture()
        val video = File(root, "script-capture-video.mkv").apply { writeBytes(videoBytes) }
        val manifest = manifest(
            StreamCaptureKind.SCRIPT, recording, csvProfile, lineTiming = timing.name, video = video.name, videoStart = BASE_EPOCH_MS + VIDEO_LEAD_MS,
        )
        val foreign = VideoFrameReference(VideoSource.LocalFile("/elsewhere/other.mkv"), "other", FRAME_POSITION_MS)
        val notes = Annotations(
            prefix = "Findings",
            blocks = listOf(
                AnnBlock.Note("n1", "Look at the second row"),
                AnnBlock.Image("ours", "frame", "from video", "png", byteArrayOf(1, 2, 3), localFrame(video)),
                AnnBlock.Image("theirs", "frame", "other video", "png", byteArrayOf(4, 5, 6), foreign),
            ),
        )
        val index = TextRecordScanner.scan(recording, ScriptLogReceiptTiming.read(timing), BASE_EPOCH_MS, headerLines = 1, includeUnterminatedLastLine = true)
        val destination = File(root, "csv.zip")

        assertTrue(exporter.export(request(recording, manifest, csvProfile, index, destination, notes)).videoIncluded)

        CaptureArchiveReader.open(destination, File(root, "cache")).use { imported ->
            val descriptor = imported.descriptor
            assertNotNull(imported.lineTiming)
            assertContentEquals(timingBytes, File(requireNotNull(imported.root), "timing/lines.bin").readBytes())
            assertContentEquals(videoBytes, requireNotNull(imported.videoFile).readBytes())
            assertEquals("screen.mkv", imported.videoFile.name)
            assertEquals(BASE_EPOCH_MS + VIDEO_LEAD_MS, descriptor.videoStartEpochMs)
            assertEquals(VIDEO_LEAD_MS, descriptor.videoStartMs)
            assertEquals("capture.csv", imported.logFile.name)
            assertEquals(2, descriptor.recordCount)
            assertEquals(BASE_EPOCH_MS + VIDEO_LEAD_MS, descriptor.logStartEpochMs)
            assertEquals(BASE_EPOCH_MS + THIRD_OFFSET_MS, descriptor.logEndEpochMs)
            assertEquals(csvProfile, imported.logProfile?.copy(readOnly = false))
            val blocks = requireNotNull(imported.notes).blocks
            assertEquals("Look at the second row", blocks.filterIsInstance<AnnBlock.Note>().single().text)
            val ours = blocks.filterIsInstance<AnnBlock.Image>().single { it.id == "ours" }
            val entry = assertIs<VideoSource.ArchiveEntry>(requireNotNull(ours.videoFrame).source)
            assertEquals("", entry.archivePath)
            assertEquals("video/screen.mkv", entry.entryPath)
            assertEquals(FRAME_POSITION_MS, ours.videoFrame.positionMs, "the whole video is included, so positions do not move")
            assertEquals(foreign, blocks.filterIsInstance<AnnBlock.Image>().single { it.id == "theirs" }.videoFrame)
        }
        assertEquals(
            setOf(
                CAPTURE_DESCRIPTOR_NAME, CAPTURED_WITH_INDAGIUM_NAME, "logs/capture.csv", "profile.json", "timing/lines.bin", "video/screen.mkv", "notes.ann",
            ),
            entryNames(destination),
        )
    }

    @Test
    fun aVideoFrameIsDetachedWhenTheVideoCannotBeShipped() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.log").apply { writeText("alpha\nbeta\n") }
        val missingVideo = File(root, "script-capture-video.mkv")
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, plainProfile(), video = missingVideo.name, videoStart = BASE_EPOCH_MS)
        val notes = Annotations(blocks = listOf(AnnBlock.Image("ours", "frame", "from video", "png", byteArrayOf(1), localFrame(missingVideo))))
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, includeUnterminatedLastLine = true)
        val destination = File(root, "plain.zip")

        assertFalse(exporter.export(request(recording, manifest, plainProfile(), index, destination, notes)).videoIncluded, "never claims a video it left out")

        CaptureArchiveReader.open(destination, File(root, "cache")).use { imported ->
            assertNull(imported.videoFile)
            assertNull(imported.descriptor.videoStartEpochMs)
            val image = requireNotNull(imported.notes).blocks.filterIsInstance<AnnBlock.Image>().single()
            assertNull(image.videoFrame)
            assertTrue(image.provenance.endsWith("(video not included in this export)"), image.provenance)
        }
        assertFalse(entryNames(destination).any { it.startsWith("video/") })
    }

    @Test
    fun theWholeRecordingIsSavedWithoutItsVideoWhenVideoIsLeftOut() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.log").apply { writeText("alpha\nbeta\n") }
        val video = File(root, "script-capture-video.mkv").apply { writeBytes(videoFixture()) }
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, plainProfile(), video = video.name, videoStart = BASE_EPOCH_MS)
        val notes = Annotations(blocks = listOf(AnnBlock.Image("ours", "frame", "from video", "png", byteArrayOf(1), localFrame(video))))
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, includeUnterminatedLastLine = true)
        val destination = File(root, "no-video.zip")

        assertFalse(exporter.export(request(recording, manifest, plainProfile(), index, destination, notes).copy(includeVideo = false)).videoIncluded)

        CaptureArchiveReader.open(destination, File(root, "cache")).use { imported ->
            assertNull(imported.videoFile)
            assertNull(imported.descriptor.videoStartEpochMs)
            assertNull(requireNotNull(imported.notes).blocks.filterIsInstance<AnnBlock.Image>().single().videoFrame)
        }
        assertFalse(entryNames(destination).any { it.startsWith("video/") })
    }

    @Test
    fun aRecordingWithoutLogRowsIsStillSavedWithItsVideo() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.log").apply { writeText("") }
        val videoBytes = videoFixture()
        val video = File(root, "script-capture-video.mkv").apply { writeBytes(videoBytes) }
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, plainProfile(), video = video.name, videoStart = BASE_EPOCH_MS)
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, includeUnterminatedLastLine = true)
        val destination = File(root, "video-only.zip")

        assertTrue(exporter.export(request(recording, manifest, plainProfile(), index, destination)).videoIncluded)

        CaptureArchiveReader.open(destination, File(root, "cache")).use { imported ->
            assertContentEquals(videoBytes, requireNotNull(imported.videoFile).readBytes())
            assertEquals(0, imported.descriptor.recordCount)
        }
    }

    @Test
    fun anExistingDestinationFailsWithoutTouchingItOrLeavingTemporaryFiles() {
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(streamDltBytes(Instant.ofEpochMilli(BASE_EPOCH_MS), 0L to "one")) }
        val manifest = manifest(StreamCaptureKind.DLT_TCP, recording, dltProfile)
        val destination = File(root, "out/existing.zip").apply {
            parentFile.mkdirs()
            writeText("not an archive")
        }

        val failure = assertFailsWith<IllegalArgumentException> {
            exporter.export(request(recording, manifest, dltProfile, DltRecordScanner.scan(recording), destination))
        }

        assertTrue(failure.message.orEmpty().contains("already exists"), failure.message)
        assertEquals("not an archive", destination.readText())
        assertEquals(listOf("existing.zip"), destination.parentFile.list().orEmpty().toList())
    }

    @Test
    fun anInterruptedExportLeavesNeitherTheDestinationNorTemporaryFiles() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.log").apply { writeText("alpha\nbeta\n") }
        val video = File(root, "script-capture-video.mkv").apply { writeBytes(videoFixture()) }
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, plainProfile(), video = video.name, videoStart = BASE_EPOCH_MS)
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, includeUnterminatedLastLine = true)
        val destination = File(root, "out/cancelled.zip")
        try {
            assertFailsWith<InterruptedException> {
                exporter.export(request(recording, manifest, plainProfile(), index, destination)) { status ->
                    // The log is already staged when the video copy is announced.
                    if (status.startsWith("Copying the video")) Thread.currentThread().interrupt()
                }
            }
        } finally {
            Thread.interrupted()
        }

        assertFalse(destination.exists())
        assertEquals(emptyList(), destination.parentFile.list().orEmpty().toList())
    }

    @Test
    fun aRangeWithoutItsRecordsIsRefusedBeforeAnythingIsWritten() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.log").apply { writeText("alpha\n") }
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, plainProfile())
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, includeUnterminatedLastLine = true)
        val destination = File(root, "never.zip")

        assertFailsWith<IllegalArgumentException> {
            exporter.export(request(recording, manifest, plainProfile(), index, destination).copy(range = CaptureRange.LAST_FIVE))
        }
        assertFalse(destination.exists())
        assertEquals(listOf("script-capture.log"), root.list().orEmpty().toList())
    }

    @Test
    fun nothingInTheArchiveNamesTheScriptOrItsFolder() {
        val root = files.newFolder("private collector folder")
        val recording = File(root, "script-capture.log").apply { writeText("alpha\nbeta\n") }
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, plainProfile(), title = "Collector")
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, includeUnterminatedLastLine = true)
        val notes = Annotations(prefix = "Summary", blocks = listOf(AnnBlock.Note("n1", "A note")))
        val destination = File(files.newFolder(), "private.zip")

        exporter.export(request(recording, manifest, plainProfile(), index, destination, notes))

        ZipFile(destination).use { zip ->
            val textEntries = zip.entries().asSequence().filter { it.name.endsWith(".json") || it.name.endsWith(".txt") || it.name.endsWith(".ann") }.toList()
            assertEquals(4, textEntries.size, textEntries.map { it.name }.toString())
            for (entry in textEntries) {
                val text = zip.getInputStream(entry).use { it.readBytes() }.toString(Charsets.UTF_8)
                for (secret in listOf(root.absolutePath, root.name, "secret-collector.sh", "s3cr3t-parameter-value", "/bin/sh")) {
                    assertFalse(text.contains(secret), "${entry.name} names $secret")
                }
            }
            val descriptor = zip.getInputStream(zip.getEntry(CAPTURE_DESCRIPTOR_NAME)).use { it.readBytes() }.toString(Charsets.UTF_8)
            assertTrue(descriptor.contains("Collector"))
            assertNotNull(zip.getEntry("notes.ann"))
        }
    }

    private fun plainProfile() = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT }

    private fun manifest(
        kind: StreamCaptureKind,
        recording: File,
        profile: LogFormatProfile,
        endpoint: String? = null,
        title: String = "Bench logs",
        lineTiming: String? = null,
        video: String? = null,
        videoStart: Long? = null,
    ) = StreamCaptureManifest(
        kind = kind, title = title, endpoint = endpoint, profileJson = logFormatProfileJson(profile), recordingFileName = recording.name,
        startedEpochMs = BASE_EPOCH_MS, endedEpochMs = BASE_EPOCH_MS + THIRD_OFFSET_MS, state = StreamCaptureState.STOPPED,
        lineTimingFileName = lineTiming, videoFileName = video, videoStartEpochMs = videoStart,
    )

    private fun request(
        recording: File,
        manifest: StreamCaptureManifest,
        profile: LogFormatProfile,
        index: StreamRecordIndex,
        destination: File,
        notes: Annotations? = null,
    ) = StreamArchiveRequest(recording, manifest, profile, index, destination, notes)

    private fun localFrame(video: File) = VideoFrameReference(VideoSource.LocalFile(video.absolutePath), video.name, FRAME_POSITION_MS)

    private fun entryNames(zip: File): Set<String> = ZipFile(zip).use { it.entries().asSequence().map { entry -> entry.name }.toSet() }

    private fun videoFixture(): ByteArray = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
}
