package com.indagium.ui

import com.indagium.capture.DltRecordScanner
import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.StreamCutSupport
import com.indagium.dltTestFrame
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogEntry
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.LogLevel
import com.indagium.model.LogRecordMetadata
import com.indagium.streamLineTimingBytes
import com.indagium.utils.dltTcpStorageHeader
import com.indagium.utils.logFormatProfileJson
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L

/** The one index builder the save paths share: the length it snapshots and what a live recording leaves out. */
class StreamRecordIndexBuilderTest {
    @get:Rule val files = TemporaryFolder()

    private val plain = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT }
    private val dlt = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }

    @Test
    fun aStoppedTextRecordingIncludesItsUnterminatedLastLine() {
        val recording = File(files.root, "log.txt").apply { writeText("one\ntwo\nthree") }
        val index = streamRecordIndex(recording, plain, manifest(recording), emptyList<LogEntry>(), live = false)
        assertEquals(3, index.size)
        assertEquals(recording.length(), index.indexedBytes)
    }

    @Test
    fun aLiveTextRecordingLeavesOutTheLineStillBeingWritten() {
        val recording = File(files.root, "log.txt").apply { writeText("one\ntwo\nthr") }
        val index = streamRecordIndex(recording, plain, manifest(recording), listOf(row(1, 1), row(2, 2), row(3, 3)), live = true)
        assertEquals(2, index.size)
        assertEquals("one\ntwo\n".length.toLong(), index.indexedBytes)
    }

    @Test
    fun aLiveRecordingReadsReceiptsWithAHalfWrittenTailAndAStoppedOneDoesNot() {
        val recording = File(files.root, "log.txt").apply { writeText("one\ntwo\n") }
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply {
            writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS + 100, 2L to BASE_EPOCH_MS + 200) + ByteArray(3))
        }
        val manifest = manifest(recording).copy(lineTimingFileName = timing.name)

        val live = streamRecordIndex(recording, plain, manifest, listOf(row(1, 1), row(2, 2)), live = true)
        assertEquals(listOf(BASE_EPOCH_MS + 100, BASE_EPOCH_MS + 200), (0 until live.size).map { live.record(it).receivedEpochMs })

        // A stopped recording's receipt file is whole; one that is not is no timing at all, so the start time stands in.
        val stopped = streamRecordIndex(recording, plain, manifest, emptyList<LogEntry>(), live = false)
        assertEquals(listOf(BASE_EPOCH_MS, BASE_EPOCH_MS), (0 until stopped.size).map { stopped.record(it).receivedEpochMs })
    }

    @Test
    fun aDltIndexStopsAtTheLengthSnapshotOfAFileThatKeepsGrowing() {
        val frame = dltTcpStorageHeader(Instant.ofEpochMilli(BASE_EPOCH_MS), "ECU1") + dltTestFrame("hello")
        val recording = File(files.root, "log.dlt").apply { writeBytes(frame + frame) }
        val manifest = manifest(recording, StreamCaptureKind.DLT_TCP)

        val index = streamRecordIndex(recording, dlt, manifest, emptyList<LogEntry>(), live = true)
        recording.appendBytes(frame)

        assertEquals(2, index.size)
        assertEquals((frame.size * 2).toLong(), index.indexedBytes)
        assertEquals(3, DltRecordScanner.scan(recording).size)
    }

    @Test
    fun overlappingRowSpansMergeIntoOneRecordStartAndRowsThatOnlyTouchStaySeparate() {
        // CRI: a stdout row covers lines 1..3 around a stderr row on line 2; lines 4 and 5 touch without overlapping.
        val rows = listOf(row(1, 1, 3), row(2, 2), row(3, 4), row(4, 5), row(5, 6, 7), row(6, 7))
        assertContentEquals(longArrayOf(1, 4, 5, 6), mergedRecordStartLines(rows))
        assertContentEquals(longArrayOf(1, 4, 5, 6), mergedRecordStartLines(rows.reversed()), "the order of the rows does not matter")
        assertNull(mergedRecordStartLines(listOf(LogEntry(1, "", LogLevel.I, "T", "no source lines"))))
        assertContentEquals(longArrayOf(2), mergedRecordStartLines(listOf(row(1, 2, 2), row(2, 2))), "a duplicate start is one start")
    }

    @Test
    fun anInterleavedRowIsPartOfTheRecordThatSurroundsItInTheIndex() {
        val recording = File(files.root, "cri.log").apply { writeText("a\nb\nc\nd\n") }
        val rows = listOf(row(1, 1, 3), row(2, 2), row(3, 4))

        val index = streamRecordIndex(recording, plain, manifest(recording), rows, live = false)

        assertEquals(2, index.size)
        assertEquals(0, index.recordIndexForLine(1))
        assertEquals(0, index.recordIndexForLine(2), "the interleaved row's line maps to the merged record")
        assertEquals(0, index.recordIndexForLine(3))
        assertEquals(1, index.recordIndexForLine(4))
        assertEquals("a\nb\nc\n".length.toLong(), index.record(0).byteEnd)
    }

    @Test
    fun aLiveRecordingWithNoRowsYetHasNoRecordsAndKeepsOnlyItsHeader() {
        val csv = LogFormatProfile(
            id = "builder-csv", name = "Builder CSV", engine = LogFormatEngine.CSV, hasHeader = true, fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
        )
        // The header, a complete record the viewer has not parsed yet, and a quoted record that is still being written.
        val recording = File(files.root, "log.csv").apply { writeText("time,message\n1,alpha\n2,\"beta,\nstill going") }

        val live = streamRecordIndex(recording, csv, manifest(recording), emptyList<LogEntry>(), live = true)
        assertEquals(0, live.size)
        assertEquals("time,message\n".length.toLong(), live.indexedBytes)

        // A stopped recording is not bounded by its rows, so nothing changes there.
        val stopped = streamRecordIndex(recording, csv, manifest(recording), emptyList<LogEntry>(), live = false)
        assertEquals(3, stopped.size)
    }

    @Test
    fun aLiveLogcatProfileRecordingWithNoSourceLinesKeepsOneRecordPerLine() {
        val logcat = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.LOGCAT }
        val recording = File(files.root, "log.txt").apply { writeText("one\ntwo\nthr") }

        val index = streamRecordIndex(recording, logcat, manifest(recording), emptyList<LogEntry>(), live = true)

        assertEquals(2, index.size)
    }

    @Test
    fun aDltRecordingThatIsNotStorageFramesIsSavedWholeInsteadOfIndexedAsEmpty() {
        val csv = "Index,Time,Timestamp,Count,Ecuid,Apid,Ctid,SessionId,Type,Subtype,Mode,#Args,Payload\n" +
            "1,2024/01/01 10:00:00.000000,0.0001,0,ECU1,APP1,CTX1,0,log,info,verbose,1,hello\n"
        val viewer = File(files.root, "viewer.dlt").apply { writeText(csv) }
        val headerless = File(files.root, "raw.dlt").apply { writeBytes(dltTestFrame("one") + dltTestFrame("two") + dltTestFrame("three")) }

        for (recording in listOf(viewer, headerless)) {
            val index = streamRecordIndex(recording, dlt, manifest(recording, StreamCaptureKind.SCRIPT), emptyList<LogEntry>(), live = false)
            assertEquals(StreamCutSupport.ALL_ONLY, index.cutSupport, recording.name)
            val context = StreamSnapshotContext(manifest(recording), index, live = false, BASE_EPOCH_MS, null, StreamSelectedRows(null, null), dlt = true)
            val refused = resolveStreamSnapshot(StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES), context)
            assertEquals("This format can only be saved whole", (refused as StreamSnapshotRefusal).message, recording.name)
        }
        // The popover offers what the save can do: these formats only All.
        assertEquals(StreamCutSupport.ALL_ONLY, streamRecordingCutSupport(dlt, viewer))
        assertEquals(StreamCutSupport.ALL_ONLY, streamRecordingCutSupport(dlt, headerless))
        // Storage frames are still cut frame by frame.
        val frame = dltTcpStorageHeader(Instant.ofEpochMilli(BASE_EPOCH_MS), "ECU1") + dltTestFrame("hello")
        val storage = File(files.root, "storage.dlt").apply { writeBytes(frame + frame) }
        val index = streamRecordIndex(storage, dlt, manifest(storage, StreamCaptureKind.SCRIPT), emptyList<LogEntry>(), live = false)
        assertEquals(StreamCutSupport.PARTIAL, index.cutSupport)
        assertEquals(StreamCutSupport.PARTIAL, streamRecordingCutSupport(dlt, storage))
        assertEquals(2, index.size)
    }

    @Test
    fun theCutChoicesOfALiveRecordAreProvisionalUntilItsFormatCanBeTold() {
        val csv = LogFormatProfile(
            id = "provisional-csv", name = "CSV", engine = LogFormatEngine.CSV, hasHeader = true,
            fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
        )
        // No header row yet: what it can be cut to is not known.
        val early = File(files.root, "early.csv").apply { writeText("\n") }
        assertTrue(streamCutSupportProvisional(csv, early, live = true))
        early.writeText("\ntime,message\n1,first\n")
        assertFalse(streamCutSupportProvisional(csv, early, live = true))
        // Too few DLT bytes to tell storage frames from text.
        val tiny = File(files.root, "tiny.dlt").apply { writeBytes(byteArrayOf(0x44)) }
        assertTrue(streamCutSupportProvisional(dlt, tiny, live = true))
        // A stopped recording never changes.
        assertFalse(streamCutSupportProvisional(dlt, tiny, live = false))
        assertFalse(streamCutSupportProvisional(plain, early, live = true))
        // JSON Lines with only whitespace so far may still turn out to be one root array (saved whole only).
        val json = LogFormatProfile(id = "provisional-json", name = "JSON", engine = LogFormatEngine.JSON_LINES)
        val blank = File(files.root, "blank.json").apply { writeText("  \n") }
        assertTrue(streamCutSupportProvisional(json, blank, live = true))
        assertEquals(StreamCutSupport.PARTIAL, streamRecordingCutSupport(json, blank, live = true))
        blank.writeText("  \n[{\"message\":\"a\"}")
        assertFalse(streamCutSupportProvisional(json, blank, live = true))
        assertEquals(StreamCutSupport.ALL_ONLY, streamRecordingCutSupport(json, blank, live = true))
    }

    @Test
    fun theCutChoicesAndWhetherTheyAreSettledDescribeTheSameBytesOfAGrowingRecording() {
        // The popover samples the length once: the root array written after that sample must change neither answer, or a cut choice read
        // before it would be kept as settled by a look made after it.
        val json = LogFormatProfile(id = "prefix-json", name = "JSON", engine = LogFormatEngine.JSON_LINES)
        val growing = File(files.root, "growing.json").apply { writeText("  \n[{\"message\":\"a\"}") }
        val sampled = 3L
        assertTrue(streamCutSupportProvisional(json, growing, live = true, limitBytes = sampled))
        assertEquals(StreamCutSupport.PARTIAL, streamRecordingCutSupport(json, growing, live = true, limitBytes = sampled))
        val csv = LogFormatProfile(
            id = "prefix-csv", name = "CSV", engine = LogFormatEngine.CSV, hasHeader = true,
            fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
        )
        val csvGrowing = File(files.root, "growing.csv").apply { writeText("\ntime,message\n1,first\n") }
        assertTrue(streamCutSupportProvisional(csv, csvGrowing, live = true, limitBytes = 1L), "no header in the sampled byte yet")
        assertFalse(streamCutSupportProvisional(csv, csvGrowing, live = true, limitBytes = csvGrowing.length()))
        // DLT: too few sampled bytes to tell, however many there are by now.
        val dltGrowing = File(files.root, "growing.dlt").apply { writeBytes(ByteArray(4_096) { 0x41 }) }
        assertTrue(streamCutSupportProvisional(dlt, dltGrowing, live = true, limitBytes = 2L))
        assertEquals(StreamCutSupport.PARTIAL, streamRecordingCutSupport(dlt, dltGrowing, live = true, limitBytes = 2L))
    }

    private fun row(id: Int, startLine: Long, endLine: Long = startLine) = LogEntry(
        id, "", LogLevel.I, "T", "row $id", recordMetadata = LogRecordMetadata(sourceStartLine = startLine, sourceEndLine = endLine),
    )

    private fun manifest(recording: File, kind: StreamCaptureKind = StreamCaptureKind.SCRIPT) = StreamCaptureManifest(
        kind = kind, title = "Builder test", profileJson = logFormatProfileJson(if (kind == StreamCaptureKind.DLT_TCP) dlt else plain),
        recordingFileName = recording.name, startedEpochMs = BASE_EPOCH_MS, state = StreamCaptureState.STOPPED,
    )
}
