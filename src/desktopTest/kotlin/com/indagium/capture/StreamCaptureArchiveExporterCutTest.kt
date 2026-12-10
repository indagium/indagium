package com.indagium.capture

import com.indagium.dltTestFrame
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogEntry
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.VideoFrameReference
import com.indagium.model.VideoSource
import com.indagium.streamLineTimingBytes
import com.indagium.utils.dltTcpStorageHeader
import com.indagium.utils.logFormatProfileJson
import com.indagium.utils.parseDltContent
import com.indagium.utils.parseLogContent
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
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
private const val STOPPED_AT_MS = BASE_EPOCH_MS + 10_000L
private const val EXPORTED_AT_MS = 1_700_000_100_000L
private const val CLIP_START_MS = 250L
private const val CLIP_END_MS = 1_600L
private const val FAKE_VIDEO_BYTES = 64
private const val FRAME_SPACING_MS = 1_000L

/** Cutting a recording to a range of records: the bytes, the renumbered timing, and the video clip that covers them. */
class StreamCaptureArchiveExporterCutTest {
    @get:Rule val files = TemporaryFolder()

    private val dltProfile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
    private val csvProfile = LogFormatProfile(
        id = "cut-csv", name = "Cut CSV", engine = LogFormatEngine.CSV, hasHeader = true,
        fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
    )
    private val exporter = StreamCaptureArchiveExporter { EXPORTED_AT_MS }

    @Test
    fun aMiddleRangeOfACsvRecordingKeepsTheHeaderAndTheSelectedRowsWithTheirOwnTimes() {
        val root = files.newFolder()
        // Line 1 header; A line 2; B lines 3-4 (a quoted newline); C line 5; D line 6.
        val text = "time,message\n1,alpha\n2,\"beta\nsecond line\"\n3,gamma\n4,delta\n"
        val recording = File(root, "script-capture.csv").apply { writeText(text) }
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply {
            writeBytes(
                streamLineTimingBytes(
                    1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + 1_000, 4L to BASE_EPOCH_MS + 2_000, 5L to BASE_EPOCH_MS + 3_000, 6L to BASE_EPOCH_MS + 4_000,
                ),
            )
        }
        val sourceRows = parseText(recording, csvProfile)
        val starts = sourceRows.mapNotNull { it.sourceStartLine }.toLongArray()
        assertEquals(listOf(2L, 3L, 5L, 6L), starts.toList())
        val index = TextRecordScanner.scan(
            recording, ScriptLogReceiptTiming.read(timing), BASE_EPOCH_MS, headerLines = 1, recordStartLines = starts, includeUnterminatedLastLine = true,
        )
        assertEquals(4, index.size)
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, csvProfile, lineTiming = timing.name)
        val destination = File(root, "out/cut.zip")

        val result = exporter.export(request(recording, manifest, csvProfile, index, destination, records = 1..2, range = CaptureRange.EXPLICIT))

        assertEquals("Saved cut.zip · 2 records", result.message)
        CaptureArchiveReader.open(destination, File(root, "cache")).use { imported ->
            assertEquals("time,message\n2,\"beta\nsecond line\"\n3,gamma\n", imported.logFile.readText())
            assertEquals(CaptureRange.EXPLICIT, imported.descriptor.range)
            assertEquals(2, imported.descriptor.recordCount)
            assertEquals(BASE_EPOCH_MS + 2_000, imported.descriptor.logStartEpochMs)
            assertEquals(BASE_EPOCH_MS + 3_000, imported.descriptor.logEndEpochMs)
            assertEquals(2_000L, imported.descriptor.logStartMs)
            assertEquals(3_000L, imported.descriptor.logEndMs)
            val cutRows = parseText(imported.logFile, requireNotNull(imported.logProfile))
            assertEquals(listOf("beta\nsecond line", "gamma"), cutRows.map { it.msg })
            val cutTiming = assertNotNull(imported.lineTiming)
            val sourceTimes = listOf(BASE_EPOCH_MS + 2_000, BASE_EPOCH_MS + 3_000)
            assertEquals(sourceTimes, cutRows.map { cutTiming.epochMillis(requireNotNull(it.sourceStartLine)) })
        }
        assertEquals(listOf("cut.zip"), destination.parentFile.list().orEmpty().toList(), "no staging folder is left")
    }

    @Test
    fun aCutIsTimedWithTheReceiptsItWasPlannedWithNotALaterRead() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.csv").apply { writeText("time,message\n1,alpha\n2,beta\n") }
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply {
            writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + 1_000))
        }
        // Planned before line 3's receipt arrived: its record has the time the planning read gave it.
        val index = TextRecordScanner.scan(
            recording, ScriptLogReceiptTiming.read(timing), BASE_EPOCH_MS, headerLines = 1, includeUnterminatedLastLine = true,
        )
        val planned = index.record(1).receivedEpochMs
        timing.writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + 1_000, 3L to BASE_EPOCH_MS + 9_000))
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, csvProfile, lineTiming = timing.name)

        exporter.export(request(recording, manifest, csvProfile, index, File(root, "planned.zip"), records = 0..1, range = CaptureRange.EXPLICIT))

        CaptureArchiveReader.open(File(root, "planned.zip"), File(root, "cache")).use { imported ->
            assertEquals(planned, imported.descriptor.logEndEpochMs, "the save is described from the planned times")
            val cutTiming = assertNotNull(imported.lineTiming)
            assertEquals(planned, cutTiming.epochMillis(3L), "the copied line keeps its planned time")
        }
    }

    @Test
    fun aCutPlannedBeforeAnyReceiptArrivedIsNotTimedWithALaterRead() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.csv").apply { writeText("time,message\n1,alpha\n2,beta\n") }
        // The capture has just started: its receipt file exists but holds no event yet.
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply { writeBytes(ByteArray(0)) }
        val index = TextRecordScanner.scan(recording, ScriptLogReceiptTiming.read(timing), BASE_EPOCH_MS, headerLines = 1, includeUnterminatedLastLine = true)
        timing.writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS + 5_000, 2L to BASE_EPOCH_MS + 6_000, 3L to BASE_EPOCH_MS + 9_000))
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, csvProfile, lineTiming = timing.name)

        exporter.export(request(recording, manifest, csvProfile, index, File(root, "empty-receipts.zip"), records = 0..1, range = CaptureRange.EXPLICIT))

        CaptureArchiveReader.open(File(root, "empty-receipts.zip"), File(root, "cache")).use { imported ->
            assertEquals(index.record(1).receivedEpochMs, imported.descriptor.logEndEpochMs, "the save is described from the planned times")
            assertNull(imported.lineTiming, "no receipts were planned with, so none are written")
        }
    }

    @Test
    fun aRawRowBeforeTheCsvHeaderKeepsItsOwnTimeInACut() {
        val root = files.newFolder()
        // Line 1 is no CSV row (a stray quote): the parser keeps it as a raw row and takes line 2 as the header.
        val recording = File(root, "script-capture.csv").apply { writeText("x\"y\ntime,message\n1,alpha\n2,beta\n") }
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply {
            writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + 100, 3L to BASE_EPOCH_MS + 1_000, 4L to BASE_EPOCH_MS + 2_000))
        }
        val index = TextRecordScanner.scan(
            recording, ScriptLogReceiptTiming.read(timing), BASE_EPOCH_MS, headerLines = 2, recordStartLines = longArrayOf(3L, 4L),
            includeUnterminatedLastLine = true,
        )
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, csvProfile, lineTiming = timing.name)

        exporter.export(request(recording, manifest, csvProfile, index, File(root, "raw.zip"), records = 1..1, range = CaptureRange.EXPLICIT))

        CaptureArchiveReader.open(File(root, "raw.zip"), File(root, "cache")).use { imported ->
            assertEquals("x\"y\ntime,message\n2,beta\n", imported.logFile.readText())
            val cutTiming = assertNotNull(imported.lineTiming)
            assertEquals(BASE_EPOCH_MS, cutTiming.epochMillis(1L), "the raw row keeps its own time, not the selected record's")
            assertEquals(BASE_EPOCH_MS + 2_000, cutTiming.epochMillis(3L))
        }
    }

    @Test
    fun aCutOfACsvRecordingWithoutItsTimingFileHasNoTimingAsset() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.csv").apply { writeText("time,message\n1,alpha\n2,beta\n3,gamma\n") }
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, headerLines = 1, includeUnterminatedLastLine = true)
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, csvProfile)

        exporter.export(request(recording, manifest, csvProfile, index, File(root, "no-timing.zip"), records = 2..2))

        CaptureArchiveReader.open(File(root, "no-timing.zip"), File(root, "cache")).use { imported ->
            assertEquals("time,message\n3,gamma\n", imported.logFile.readText())
            assertNull(imported.descriptor.lineTiming)
            assertNull(imported.lineTiming)
        }
    }

    @Test
    fun aDltCutDropsTheGarbageBetweenFramesAndParsesToTheSelectedFrames() {
        val root = files.newFolder()
        val frames = (0..3).map { storedFrame(it * 1_000L, "message-$it") }
        val garbage = "garbage!!".toByteArray()
        val bytes = frames[0] + garbage + frames[1] + garbage + frames[2] + garbage + frames[3]
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(bytes) }
        val index = DltRecordScanner.scan(recording)
        assertEquals(4, index.size)
        val manifest = manifest(StreamCaptureKind.DLT_TCP, recording, dltProfile, endpoint = "127.0.0.1:3490")

        val result = exporter.export(request(recording, manifest, dltProfile, index, File(root, "dlt-cut.zip"), records = 0..2, range = CaptureRange.LAST_FIVE))

        assertEquals("Saved dlt-cut.zip · 3 records", result.message)
        CaptureArchiveReader.open(File(root, "dlt-cut.zip"), File(root, "cache")).use { imported ->
            assertContentEquals(frames[0] + frames[1] + frames[2], imported.logFile.readBytes())
            assertEquals(listOf("message-0", "message-1", "message-2"), imported.logFile.inputStream().use { parseDltContent(it).entries }.map { it.msg })
            assertEquals(CaptureRange.LAST_FIVE, imported.descriptor.range)
            assertEquals(3, imported.descriptor.recordCount)
            assertNull(imported.descriptor.lineTiming)
        }
    }

    @Test
    fun theCoverageOfAnOutOfOrderCutIsItsEarliestAndLatestRecord() {
        val root = files.newFolder()
        val bytes = listOf(5_000L, 0L, 3_000L, 1_000L).flatMapIndexed { i, offset -> storedFrame(offset, "m$i").toList() }.toByteArray()
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(bytes) }
        val index = DltRecordScanner.scan(recording)
        assertFalse(index.ascending)

        exporter.export(request(recording, manifest(StreamCaptureKind.SCRIPT, recording, dltProfile), dltProfile, index, File(root, "ooo.zip"), records = 1..3))

        CaptureArchiveReader.open(File(root, "ooo.zip"), File(root, "cache")).use { imported ->
            assertEquals(BASE_EPOCH_MS, imported.descriptor.logStartEpochMs)
            assertEquals(BASE_EPOCH_MS + 3_000, imported.descriptor.logEndEpochMs)
            assertEquals(3_000L, imported.descriptor.logEndMs)
            assertEquals(3, imported.descriptor.recordCount)
        }
    }

    @Test
    fun theVideoIsCutToTheSelectedRecordsAndTheArchiveIsDescribedFromTheClip() {
        val setup = videoSetup(videoStartOffsetMs = 500L)
        val notes = Annotations(
            blocks = listOf(
                AnnBlock.Image("inside", "frame", "inside the clip", "png", byteArrayOf(1), localFrame(setup.video, 300L)),
                AnnBlock.Image("outside", "frame", "before the clip", "png", byteArrayOf(2), localFrame(setup.video, 100L)),
                AnnBlock.Image("after", "frame", "after the clip", "png", byteArrayOf(3), localFrame(setup.video, 4_000L)),
            ),
        )
        val fake = FakeVideoExporter()

        exporter.export(setup.request(File(setup.root, "clip.zip"), records = 1..2, notes = notes, videoExporter = fake))

        // Records at +1000 and +2000 ms; the video's clock starts at +500 ms. The end is exclusive, so it is one past the last record.
        assertEquals(listOf(FakeCall("final", 500L, 1_501L)), fake.calls)
        CaptureArchiveReader.open(File(setup.root, "clip.zip"), File(setup.root, "cache")).use { imported ->
            val descriptor = imported.descriptor
            assertEquals("screen.mkv", requireNotNull(imported.videoFile).name)
            assertEquals(FAKE_VIDEO_BYTES.toLong(), imported.videoFile.length())
            assertEquals(BASE_EPOCH_MS + 500L + CLIP_START_MS, descriptor.videoStartEpochMs)
            assertEquals(500L + CLIP_START_MS, descriptor.videoStartMs)
            assertEquals(500L + CLIP_START_MS + (CLIP_END_MS - CLIP_START_MS), descriptor.videoEndMs)
            val images = requireNotNull(imported.notes).blocks.filterIsInstance<AnnBlock.Image>().associateBy { it.id }
            val inside = requireNotNull(images.getValue("inside").videoFrame)
            val entry = assertIs<VideoSource.ArchiveEntry>(inside.source)
            assertEquals("video/screen.mkv", entry.entryPath)
            assertEquals(300L - CLIP_START_MS, inside.positionMs)
            assertNull(images.getValue("outside").videoFrame)
            assertTrue(images.getValue("outside").provenance.endsWith("(video not included in this export)"))
            assertNull(images.getValue("after").videoFrame)
        }
    }

    @Test
    fun aLiveRecordingSnapshotsTheGrowingVideoAndAStoppedOneExportsItFinal() {
        val live = videoSetup(videoStartOffsetMs = 0L)
        val liveFake = FakeVideoExporter()
        exporter.export(live.request(File(live.root, "live.zip"), records = 0..3, live = true, videoExporter = liveFake))
        assertEquals(listOf(FakeCall("snapshot", 0L, 3_001L)), liveFake.calls)

        val stopped = videoSetup(videoStartOffsetMs = 0L)
        val stoppedFake = FakeVideoExporter()
        exporter.export(stopped.request(File(stopped.root, "stopped.zip"), records = 0..3, live = false, videoExporter = stoppedFake))
        assertEquals(listOf(FakeCall("final", 0L, 3_001L)), stoppedFake.calls)
    }

    @Test
    fun aVideoThatEndedWhileTheLogGoesOnIsCutAsItStands() {
        // The video script exited; the log is still recorded. Its last frame is not still on screen: the video is cut as final.
        val mkv = videoSetup(videoStartOffsetMs = 0L)
        val fake = FakeVideoExporter()
        exporter.export(mkv.request(File(mkv.root, "ended.zip"), records = 0..3, live = true, videoExporter = fake, videoLive = false))
        assertEquals(listOf(FakeCall("final", 0L, 3_001L)), fake.calls)

        // An MP4 the script finished writing has its index: it is cut, not left for after Stop.
        val mp4 = videoSetup(videoStartOffsetMs = 0L, videoName = "script-capture-video.mp4")
        val mp4Fake = FakeVideoExporter()
        exporter.export(mp4.request(File(mp4.root, "ended-mp4.zip"), records = 0..3, live = true, videoExporter = mp4Fake, videoLive = false))
        assertEquals(listOf(FakeCall("final", 0L, 3_001L)), mp4Fake.calls)
    }

    @Test
    fun aSingleRecordAsksForAWindowThatHoldsAFrameStartingAtItsTime() {
        val setup = videoSetup(videoStartOffsetMs = 0L)
        val fake = FakeVideoExporter()

        exporter.export(setup.request(File(setup.root, "single.zip"), records = 2..2, videoExporter = fake))

        assertEquals(listOf(FakeCall("final", 2_000L, 2_001L)), fake.calls)
    }

    @Test
    fun aRangeEntirelyBeforeTheVideoHasNoVideo() {
        // The video starts 20 s into the capture; every record is within the first 3 s.
        val setup = videoSetup(videoStartOffsetMs = 20_000L)
        val notes = Annotations(blocks = listOf(AnnBlock.Image("f", "frame", "frame", "png", byteArrayOf(1), localFrame(setup.video, 100L))))
        val fake = FakeVideoExporter()

        val result = exporter.export(setup.request(File(setup.root, "before.zip"), records = 0..3, notes = notes, videoExporter = fake))

        assertEquals(emptyList(), fake.calls)
        assertEquals("Saved before.zip · 4 records", result.message)
        CaptureArchiveReader.open(File(setup.root, "before.zip"), File(setup.root, "cache")).use { imported ->
            assertNull(imported.videoFile)
            assertNull(imported.descriptor.video)
            assertNull(imported.descriptor.videoStartEpochMs)
            assertNull(requireNotNull(imported.notes).blocks.filterIsInstance<AnnBlock.Image>().single().videoFrame)
        }
        assertFalse(entryNames(File(setup.root, "before.zip")).any { it.startsWith("video/") })
    }

    @Test
    fun aLiveMp4IsNotCutAndTheResultSaysWhen() {
        val setup = videoSetup(videoStartOffsetMs = 0L, videoName = "script-capture-video.mp4")
        val fake = FakeVideoExporter()

        val result = exporter.export(setup.request(File(setup.root, "mp4.zip"), records = 0..3, live = true, videoExporter = fake))

        assertEquals(emptyList(), fake.calls)
        assertEquals("Saved mp4.zip · 4 records · Video is included after Stop", result.message)
        CaptureArchiveReader.open(File(setup.root, "mp4.zip"), File(setup.root, "cache")).use { imported ->
            assertNull(imported.videoFile)
            assertEquals(4, imported.descriptor.recordCount)
        }
    }

    @Test
    fun aLiveMp4LargerThanTheFreeSpaceDoesNotBlockTheLogOnlyCut() {
        val setup = videoSetup(videoStartOffsetMs = 0L, videoName = "script-capture-video.mp4")
        // A sparse file as large as the disk's free space: counted, it would need twice that.
        java.io.RandomAccessFile(setup.video, "rw").use { it.setLength(setup.root.usableSpace + (1L shl 30)) }

        val result = exporter.export(setup.request(File(setup.root, "big.zip"), records = 0..3, live = true, videoExporter = FakeVideoExporter()))

        assertEquals("Saved big.zip · 4 records · Video is included after Stop", result.message)
        assertFalse(result.videoIncluded)
    }

    @Test
    fun aVideoThatStartsAfterTheSelectionTakesNoRoomInTheSpaceCheck() {
        // The video starts 20 s into the capture, every record is within the first 3 s, and the video is as large as the free space.
        val setup = videoSetup(videoStartOffsetMs = 20_000L)
        java.io.RandomAccessFile(setup.video, "rw").use { it.setLength(setup.root.usableSpace + (1L shl 30)) }

        val result = exporter.export(setup.request(File(setup.root, "early.zip"), records = 0..3, videoExporter = FakeVideoExporter()))

        assertEquals("Saved early.zip · 4 records", result.message)
        assertFalse(result.videoIncluded)
    }

    @Test
    fun aFinishedVideoThatEndedBeforeTheSelectionTakesNoRoomInTheSpaceCheck() {
        // The video starts with the capture and lasts half a second; the selected records are 2 s and 3 s in, and the video file is as
        // large as the free space.
        val setup = videoSetup(videoStartOffsetMs = 0L)
        java.io.RandomAccessFile(setup.video, "rw").use { it.setLength(setup.root.usableSpace + (1L shl 30)) }

        val result = exporter.export(
            setup.request(File(setup.root, "late.zip"), records = 2..3, videoExporter = FakeVideoExporter(videoDurationMs = 500L)),
        )

        assertTrue(result.message.startsWith("Saved late.zip"), result.message)
    }

    @Test
    fun aFinishedVideoWithNoStatedDurationIsReadToItsLastFrameOnlyWhenItWouldRefuseTheSave() {
        // The container states no duration; its frames end half a second in, before the selected records.
        val setup = videoSetup(videoStartOffsetMs = 0L)
        val small = FakeVideoExporter(framesDurationMs = 500L)
        exporter.export(setup.request(File(setup.root, "small.zip"), records = 2..3, videoExporter = small))
        assertEquals(0, small.framesRead, "a video the free space holds anyway is never read through")

        java.io.RandomAccessFile(setup.video, "rw").use { it.setLength(setup.root.usableSpace + (1L shl 30)) }
        val large = FakeVideoExporter(framesDurationMs = 500L)
        val result = exporter.export(setup.request(File(setup.root, "late.zip"), records = 2..3, videoExporter = large))

        assertTrue(result.message.startsWith("Saved late.zip"), result.message)
        assertEquals(1, large.framesRead)
    }

    @Test
    fun aStoppedMp4IsCutLikeAnyOtherVideo() {
        val setup = videoSetup(videoStartOffsetMs = 0L, videoName = "script-capture-video.mp4")
        val fake = FakeVideoExporter()

        exporter.export(setup.request(File(setup.root, "stopped-mp4.zip"), records = 0..3, live = false, videoExporter = fake))

        assertEquals(listOf(FakeCall("final", 0L, 3_001L)), fake.calls)
        CaptureArchiveReader.open(File(setup.root, "stopped-mp4.zip"), File(setup.root, "cache")).use { imported ->
            assertEquals("screen.mp4", requireNotNull(imported.videoFile).name)
        }
    }

    @Test
    fun leavingTheVideoOutDetachesItsFramesAndNeverCallsTheExporter() {
        val setup = videoSetup(videoStartOffsetMs = 0L)
        val notes = Annotations(blocks = listOf(AnnBlock.Image("f", "frame", "frame", "png", byteArrayOf(1), localFrame(setup.video, 100L))))
        val fake = FakeVideoExporter()

        val result = exporter.export(setup.request(File(setup.root, "novideo.zip"), records = 0..3, notes = notes, includeVideo = false, videoExporter = fake))

        assertEquals(emptyList(), fake.calls)
        assertEquals("Saved novideo.zip · 4 records", result.message)
        assertFalse(entryNames(File(setup.root, "novideo.zip")).any { it.startsWith("video/") })
    }

    @Test
    fun aVideoThatCannotBeCutLeavesALogOnlyArchiveWithTheReason() {
        for (failure in listOf<Exception>(IOException("boom"), IllegalArgumentException("bad window"))) {
            val setup = videoSetup(videoStartOffsetMs = 0L)
            val notes = Annotations(blocks = listOf(AnnBlock.Image("f", "frame", "frame", "png", byteArrayOf(1), localFrame(setup.video, 100L))))
            val fake = FakeVideoExporter(failure = failure)

            val result = exporter.export(setup.request(File(setup.root, "failed.zip"), records = 0..3, notes = notes, videoExporter = fake))

            assertEquals("Saved failed.zip · 4 records · Video could not be cut: ${failure.message}", result.message)
            CaptureArchiveReader.open(File(setup.root, "failed.zip"), File(setup.root, "cache")).use { imported ->
                assertNull(imported.videoFile)
                assertEquals(4, imported.descriptor.recordCount)
                assertNull(requireNotNull(imported.notes).blocks.filterIsInstance<AnnBlock.Image>().single().videoFrame)
            }
            assertEquals(listOf("failed.zip"), File(setup.root, "failed.zip").parentFile.list().orEmpty().filter { it.startsWith("failed") })
            assertFalse(File(setup.root, "failed.zip").parentFile.list().orEmpty().any { it.startsWith(".stream-export-") })
        }
    }

    @Test
    fun aCancelledVideoCutCancelsTheWholeExportAndLeavesNothing() {
        val setup = videoSetup(videoStartOffsetMs = 0L)
        val destination = File(setup.root, "out/cancelled.zip")
        val fake = FakeVideoExporter(failure = InterruptedIOException("cut cancelled"))
        try {
            assertFailsWith<InterruptedException> { exporter.export(setup.request(destination, records = 0..3, videoExporter = fake)) }
        } finally {
            Thread.interrupted()
        }
        assertFalse(destination.exists())
        assertEquals(emptyList(), destination.parentFile.list().orEmpty().toList())
    }

    @Test
    fun aCutStopsAtTheLengthTheIndexWasTakenAt() {
        val root = files.newFolder()
        val frames = (0..4).map { storedFrame(it * 1_000L, "frame-$it") }
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(frames[0] + frames[1] + frames[2]) }
        val index = DltRecordScanner.scan(recording)
        assertEquals(3, index.size)
        // The capture goes on writing after the snapshot of the index: two more frames and half of a third.
        recording.appendBytes(frames[3] + frames[4] + frames[0].copyOf(10))
        val manifest = manifest(StreamCaptureKind.DLT_TCP, recording, dltProfile)

        exporter.export(request(recording, manifest, dltProfile, index, File(root, "growing.zip"), records = 0 until index.size, live = true))

        CaptureArchiveReader.open(File(root, "growing.zip"), File(root, "cache")).use { imported ->
            assertContentEquals(frames[0] + frames[1] + frames[2], imported.logFile.readBytes())
            assertEquals(3, imported.descriptor.recordCount)
            assertEquals(BASE_EPOCH_MS + 2_000, imported.descriptor.logEndEpochMs)
        }
    }

    @Test
    fun aLiveTextRecordingIsCutWithItsHalfWrittenReceiptTail() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.csv").apply { writeText("time,message\n1,alpha\n2,beta\n3,gam") }
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply {
            writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + 1_000, 3L to BASE_EPOCH_MS + 2_000) + ByteArray(5))
        }
        assertNull(ScriptLogReceiptTiming.read(timing))
        val index = TextRecordScanner.scan(
            recording, ScriptLogReceiptTiming.read(timing, allowPartialTail = true), BASE_EPOCH_MS, headerLines = 1, includeUnterminatedLastLine = false,
        )
        assertEquals(2, index.size, "the half-written last line is not a record yet")
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, csvProfile, lineTiming = timing.name)

        exporter.export(request(recording, manifest, csvProfile, index, File(root, "live-text.zip"), records = 0 until index.size, live = true))

        CaptureArchiveReader.open(File(root, "live-text.zip"), File(root, "cache")).use { imported ->
            assertEquals("time,message\n1,alpha\n2,beta\n", imported.logFile.readText())
            val cutTiming = assertNotNull(imported.lineTiming)
            assertEquals(BASE_EPOCH_MS + 1_000, cutTiming.epochMillis(2))
            assertEquals(BASE_EPOCH_MS + 2_000, cutTiming.epochMillis(3))
        }
    }

    @Test
    fun anInvalidRecordRangeOrModeIsRefusedBeforeAnythingIsWritten() {
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply { writeBytes(storedFrame(0L, "a") + storedFrame(1_000L, "b")) }
        val index = DltRecordScanner.scan(recording)
        val manifest = manifest(StreamCaptureKind.DLT_TCP, recording, dltProfile)
        val destination = File(root, "never.zip")

        fun attempt(change: (StreamArchiveRequest) -> StreamArchiveRequest) =
            assertFailsWith<IllegalArgumentException> { exporter.export(change(request(recording, manifest, dltProfile, index, destination))) }

        attempt { it.copy(records = IntRange.EMPTY) }
        attempt { it.copy(records = -1..1) }
        attempt { it.copy(records = 0..2) }
        // A range needs its records; a live recording is only ever a cut.
        attempt { it.copy(range = CaptureRange.LAST_FIVE) }
        attempt { it.copy(live = true) }

        assertFalse(destination.exists())
        assertEquals(listOf("dlt-capture.dlt"), root.list().orEmpty().toList())
    }

    @Test
    fun aRecordingThatCanOnlyBeSavedWholeAcceptsOnlyTheFullRange() {
        val root = files.newFolder()
        val recording = File(root, "script-capture.jsonl").apply { writeText("{\"a\":1}\n{\"a\":2}\n{\"a\":3}\n") }
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, includeUnterminatedLastLine = true, cutSupport = StreamCutSupport.ALL_ONLY)
        val manifest = manifest(StreamCaptureKind.SCRIPT, recording, dltProfile)

        assertFailsWith<IllegalArgumentException> {
            exporter.export(request(recording, manifest, dltProfile, index, File(root, "partial.zip"), records = 0..1))
        }
        assertFalse(File(root, "partial.zip").exists())

        exporter.export(request(recording, manifest, dltProfile, index, File(root, "full.zip"), records = 0 until index.size, live = true))
        CaptureArchiveReader.open(File(root, "full.zip"), File(root, "cache")).use { imported ->
            assertEquals("{\"a\":1}\n{\"a\":2}\n{\"a\":3}\n", imported.logFile.readText())
        }
    }

    @Test
    fun aRealVideoIsCutAndPlaysFromTheArchive() {
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply {
            writeBytes(storedFrame(0L, "zero") + storedFrame(1_000L, "one") + storedFrame(3_000L, "three") + storedFrame(4_500L, "four"))
        }
        val index = DltRecordScanner.scan(recording)
        val video = File(root, "script-capture-video.mkv").apply { writeBytes(videoFixture()) }
        val manifest = manifest(StreamCaptureKind.DLT_TCP, recording, dltProfile, video = video.name, videoStart = BASE_EPOCH_MS)
        val real = FfmpegCaptureVideoExporter()
        val clips = mutableListOf<CaptureVideoClip>()
        val recordingExporter = object : CaptureVideoExporter {
            override fun export(source: File, destination: File, requestedStartMs: Long, requestedEndMs: Long) =
                real.export(source, destination, requestedStartMs, requestedEndMs).also(clips::add)

            override fun exportFinal(source: File, destination: File, requestedStartMs: Long, requestedEndMs: Long) =
                real.exportFinal(source, destination, requestedStartMs, requestedEndMs).also(clips::add)
        }

        exporter.export(
            request(recording, manifest, dltProfile, index, File(root, "real.zip"), records = 1..2, videoExporter = recordingExporter),
        )

        val clip = clips.single()
        assertTrue(clip.actualStartMs in 0..1_000, "the clip starts at or before the first record: $clip")
        assertTrue(clip.coveredEndMs > clip.actualStartMs, "the clip has video: $clip")
        CaptureArchiveReader.open(File(root, "real.zip"), File(root, "cache")).use { imported ->
            val videoFile = requireNotNull(imported.videoFile)
            assertTrue(videoFile.length() > 0)
            assertEquals(BASE_EPOCH_MS + clip.actualStartMs, imported.descriptor.videoStartEpochMs)
            assertEquals(clip.actualStartMs, imported.descriptor.videoStartMs)
            assertEquals(clip.actualStartMs + clip.durationMs, imported.descriptor.videoEndMs)
            FFmpegFrameGrabber(videoFile).use { grabber ->
                grabber.start()
                assertNotNull(grabber.grabImage(), "the clip plays from the archive")
            }
        }
    }

    private class VideoSetup(
        val root: File,
        val recording: File,
        val video: File,
        val index: StreamRecordIndex,
        val manifest: StreamCaptureManifest,
        val profile: LogFormatProfile,
    ) {
        fun request(
            destination: File,
            records: IntRange?,
            live: Boolean = false,
            notes: Annotations? = null,
            includeVideo: Boolean = true,
            videoExporter: CaptureVideoExporter,
            videoLive: Boolean = live,
        ) = StreamArchiveRequest(
            recording, manifest, profile, index, destination, notes, range = CaptureRange.CUSTOM, records = records, live = live,
            videoLive = videoLive, includeVideo = includeVideo, videoExporter = videoExporter,
        )
    }

    /** Four DLT frames received at +0, +1, +2 and +3 seconds, with a video file whose clock starts [videoStartOffsetMs] into the capture. */
    private fun videoSetup(videoStartOffsetMs: Long, videoName: String = "script-capture-video.mkv"): VideoSetup {
        val root = files.newFolder()
        val recording = File(root, "dlt-capture.dlt").apply {
            writeBytes((0..3).flatMap { storedFrame(it * FRAME_SPACING_MS, "frame-$it").toList() }.toByteArray())
        }
        val video = File(root, videoName).apply { writeBytes(ByteArray(FAKE_VIDEO_BYTES) { 7 }) }
        val manifest = manifest(
            StreamCaptureKind.DLT_TCP, recording, dltProfile, video = video.name, videoStart = BASE_EPOCH_MS + videoStartOffsetMs,
        )
        return VideoSetup(root, recording, video, DltRecordScanner.scan(recording), manifest, dltProfile)
    }

    private data class FakeCall(val kind: String, val startMs: Long, val endMs: Long)

    /** Records what the cut asked for and writes a small clip from 250 ms to 1600 ms; or fails with [failure]. */
    private class FakeVideoExporter(
        private val failure: Exception? = null,
        private val videoDurationMs: Long? = null,
        private val framesDurationMs: Long? = null,
    ) : CaptureVideoExporter, CaptureVideoDurationProbe {
        val calls = mutableListOf<FakeCall>()
        var framesRead = 0

        override fun durationMs(source: File): Long? = videoDurationMs

        override fun framesDurationMs(source: File): Long? = framesDurationMs.also { framesRead++ }

        override fun export(source: File, destination: File, requestedStartMs: Long, requestedEndMs: Long): CaptureVideoClip =
            respond("snapshot", destination, requestedStartMs, requestedEndMs)

        override fun exportFinal(source: File, destination: File, requestedStartMs: Long, requestedEndMs: Long): CaptureVideoClip =
            respond("final", destination, requestedStartMs, requestedEndMs)

        private fun respond(kind: String, destination: File, startMs: Long, endMs: Long): CaptureVideoClip {
            calls += FakeCall(kind, startMs, endMs)
            failure?.let { throw it }
            destination.writeBytes(ByteArray(FAKE_VIDEO_BYTES) { 1 })
            return CaptureVideoClip(CLIP_START_MS, CLIP_END_MS, CLIP_END_MS - CLIP_START_MS)
        }
    }

    private fun storedFrame(offsetMs: Long, message: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        bytes.write(dltTcpStorageHeader(Instant.ofEpochMilli(BASE_EPOCH_MS + offsetMs), "ECU1"))
        bytes.write(dltTestFrame(message))
        return bytes.toByteArray()
    }

    private fun parseText(file: File, profile: LogFormatProfile): List<LogEntry> =
        file.inputStream().use { parseLogContent(it, fileName = file.name, profile = profile).entries }

    private fun manifest(
        kind: StreamCaptureKind,
        recording: File,
        profile: LogFormatProfile,
        endpoint: String? = null,
        lineTiming: String? = null,
        video: String? = null,
        videoStart: Long? = null,
    ) = StreamCaptureManifest(
        kind = kind, title = "Cut test", endpoint = endpoint, profileJson = logFormatProfileJson(profile), recordingFileName = recording.name,
        startedEpochMs = BASE_EPOCH_MS, endedEpochMs = STOPPED_AT_MS, state = StreamCaptureState.STOPPED,
        lineTimingFileName = lineTiming, videoFileName = video, videoStartEpochMs = videoStart,
    )

    private fun request(
        recording: File,
        manifest: StreamCaptureManifest,
        profile: LogFormatProfile,
        index: StreamRecordIndex,
        destination: File,
        records: IntRange? = null,
        range: CaptureRange = CaptureRange.ALL,
        live: Boolean = false,
        videoExporter: CaptureVideoExporter = FakeVideoExporter(),
    ) = StreamArchiveRequest(recording, manifest, profile, index, destination, range = range, records = records, live = live, videoExporter = videoExporter)

    private fun localFrame(video: File, positionMs: Long) = VideoFrameReference(VideoSource.LocalFile(video.absolutePath), video.name, positionMs)

    private fun entryNames(zip: File): Set<String> = ZipFile(zip).use { it.entries().asSequence().map { entry -> entry.name }.toSet() }

    private fun videoFixture(): ByteArray = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
}
