package com.indagium.capture

import com.indagium.dltTestFrame
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogEntry
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.LogLevel
import com.indagium.model.ProfileTimestampKind
import com.indagium.ui.mergedRecordStartLines
import com.indagium.utils.dltTcpStorageHeader
import com.indagium.utils.logFormatProfileJson
import com.indagium.utils.parseDltContent
import com.indagium.utils.parseLogContent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L
private const val STOPPED_AT_MS = BASE_EPOCH_MS + 10_000L
private const val EXPORTED_AT_MS = 1_700_000_100_000L
private const val NOTE_ID = "note-1"
private const val LOGREF_ID = "ref-1"
private const val FRAME_COUNT = 4
private const val FRAME_SPACING_MS = 1_000L
private const val MARKER_AT_MS = 4_000L
private const val MARKER_PRE_MS = 1_000L
private const val MARKER_POST_MS = 500L

/** The markers of a DLT or text recording in an archive: mapped to records at save time, written as export-local rows, re-anchored on open. */
class StreamMarkerExportTest {
    @get:Rule val files = TemporaryFolder()

    private val dltProfile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
    private val exporter = StreamCaptureArchiveExporter { EXPORTED_AT_MS }

    /** Four frames with garbage after each of the first three, as the tab shows them: frame, RAW, frame, RAW, frame, RAW, frame (ids 1..7). */
    private fun dltRecording(): Triple<File, StreamRecordIndex, List<LogEntry>> {
        val garbage = "garbage!!".toByteArray()
        val bytes = ByteArrayOutputStream()
        for (number in 0 until FRAME_COUNT) {
            bytes.write(dltTcpStorageHeader(Instant.ofEpochMilli(BASE_EPOCH_MS + number * FRAME_SPACING_MS), "ECU1"))
            bytes.write(dltTestFrame("message-$number"))
            if (number < FRAME_COUNT - 1) bytes.write(garbage)
        }
        val recording = File(files.newFolder(), "dlt-capture.dlt").apply { writeBytes(bytes.toByteArray()) }
        val rows = recording.inputStream().use { parseDltContent(it).entries }
        assertEquals(listOf(false, true, false, true, false, true, false), rows.map { it.tag == "RAW" }, "frames and skipped-bytes rows alternate")
        return Triple(recording, DltRecordScanner.scan(recording), rows)
    }

    private fun markerNotes(firstRow: Int?, lastRow: Int?): Annotations {
        val marker = CaptureMarker("m1", MARKER_AT_MS, firstRow, lastRow, null, "Issue detected here", MARKER_PRE_MS, MARKER_POST_MS, null)
        val text = markerHeader(marker) + "\n" + markerHeadingLine(1, marker.label) + "\n"
        val blocks = listOfNotNull(
            AnnBlock.Note(NOTE_ID, text),
            if (firstRow != null && lastRow != null) AnnBlock.LogRef(LOGREF_ID, (firstRow..lastRow).toList(), "") else null,
        )
        return Annotations(blocks = blocks)
    }

    private fun manifest(recording: File) = StreamCaptureManifest(
        kind = StreamCaptureKind.DLT_TCP, title = "Marker test", endpoint = "127.0.0.1:3490", profileJson = logFormatProfileJson(dltProfile),
        recordingFileName = recording.name, startedEpochMs = BASE_EPOCH_MS, endedEpochMs = STOPPED_AT_MS, state = StreamCaptureState.STOPPED,
    )

    private fun export(
        recording: File,
        index: StreamRecordIndex,
        rows: List<LogEntry>,
        notes: Annotations?,
        records: IntRange?,
        destination: File,
    ) {
        val windows = streamMarkerWindows(notes, rows, index, dlt = true)
        exporter.export(
            StreamArchiveRequest(
                recording, manifest(recording), dltProfile, index, destination, notes, range = if (records == null) CaptureRange.ALL else CaptureRange.EXPLICIT,
                records = records, markers = windows,
            ),
        )
    }

    @Test
    fun theWindowOfADltMarkerIsMappedToFrameRecordsSkippingTheRawRows() {
        val (_, index, rows) = dltRecording()

        val windows = streamMarkerWindows(markerNotes(3, 5), rows, index, dlt = true)

        assertEquals(listOf(StreamMarkerWindow(NOTE_ID, 3, 5)), windows.windows)
        // Rows 3..5 are frame 1, a skipped-bytes row and frame 2: records 1, none and 2.
        assertEquals(listOf(1, -1, 2), windows.rowRecords.slice(2..4))
    }

    @Test
    fun aMarkerWithoutAWindowOrWithoutNotesHasNoWindowEntry() {
        val (_, index, rows) = dltRecording()

        assertTrue(streamMarkerWindows(markerNotes(null, null), rows, index, dlt = true).windows.isEmpty())
        assertTrue(streamMarkerWindows(null, rows, index, dlt = true).windows.isEmpty())
        assertTrue(streamMarkerWindows(Annotations(blocks = listOf(AnnBlock.Note("plain", "just text"))), rows, index, dlt = true).windows.isEmpty())
    }

    @Test
    fun logcatRowsWithoutTheirLinesMapToNoRecord() {
        val (_, index, _) = dltRecording()
        val logcatRows = (1..3).map { LogEntry(it, "12:00:0$it.000", LogLevel.I, "Tag", "line $it") }

        val windows = streamMarkerWindows(markerNotes(1, 3), logcatRows, index, dlt = false)

        assertEquals(listOf(StreamMarkerWindow(NOTE_ID, 1, 3)), windows.windows)
        assertTrue(windows.rowRecords.all { it == -1 })
    }

    @Test
    fun theWholeRecordingKeepsTheMarkerWithTheTabsOwnRowNumbers() {
        val (recording, index, rows) = dltRecording()
        val notes = markerNotes(3, 5)
        val destination = File(files.newFolder(), "whole.zip")

        export(recording, index, rows, notes, records = null, destination = destination)

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            assertEquals(listOf(CaptureArchiveMarker(NOTE_ID, 3, 5)), imported.descriptor.markers)
            val reopened = imported.logFile.inputStream().use { parseDltContent(it).entries }
            assertEquals(rows.map { it.msg }, reopened.map { it.msg }, "the reopened file parses to the same rows")
            val anchored = reanchorImportedCaptureNotes(requireNotNull(imported.notes), imported.descriptor.markers, reopened)
            assertEquals(listOf(3, 4, 5), anchored.blocks.filterIsInstance<AnnBlock.LogRef>().single().logIds)
        }
    }

    @Test
    fun aCutNumbersTheMarkerByTheRecordsItKept() {
        val (recording, index, rows) = dltRecording()
        val destination = File(files.newFolder(), "cut.zip")

        export(recording, index, rows, markerNotes(3, 5), records = 1..2, destination = destination)

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            assertEquals(listOf(CaptureArchiveMarker(NOTE_ID, 1, 2)), imported.descriptor.markers)
            val reopened = imported.logFile.inputStream().use { parseDltContent(it).entries }
            val anchored = reanchorImportedCaptureNotes(requireNotNull(imported.notes), imported.descriptor.markers, reopened)
            val logRef = anchored.blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(listOf("message-1", "message-2"), logRef.logIds.map { id -> reopened.first { it.id == id }.msg })
        }
    }

    @Test
    fun aCutThatCutsTheWindowInHalfKeepsTheRecordsItStillHolds() {
        val (recording, index, rows) = dltRecording()
        val destination = File(files.newFolder(), "half.zip")

        export(recording, index, rows, markerNotes(3, 5), records = 2..3, destination = destination)

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            assertEquals(listOf(CaptureArchiveMarker(NOTE_ID, 1, 1)), imported.descriptor.markers)
        }
    }

    @Test
    fun aCutOutsideTheWindowDropsTheMarkerAndItsLogRefButKeepsTheNote() {
        val (recording, index, rows) = dltRecording()
        val destination = File(files.newFolder(), "outside.zip")

        export(recording, index, rows, markerNotes(3, 5), records = 3..3, destination = destination)

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            assertTrue(imported.descriptor.markers.isEmpty())
            val reopened = imported.logFile.inputStream().use { parseDltContent(it).entries }
            val anchored = reanchorImportedCaptureNotes(requireNotNull(imported.notes), imported.descriptor.markers, reopened)
            assertTrue(anchored.blocks.none { it is AnnBlock.LogRef })
            val marker = requireNotNull(parseMarkerHeader((anchored.blocks.single() as AnnBlock.Note).text))
            assertNull(marker.firstOrdinal)
        }
    }

    @Test
    fun withoutNotesTheArchiveHasNoMarkersEvenWhenWindowsAreGiven() {
        val (recording, index, rows) = dltRecording()
        val destination = File(files.newFolder(), "no-notes.zip")
        val windows = streamMarkerWindows(markerNotes(3, 5), rows, index, dlt = true)

        exporter.export(StreamArchiveRequest(recording, manifest(recording), dltProfile, index, destination, notes = null, markers = windows))

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            assertNull(imported.descriptor.notes)
            assertTrue(imported.descriptor.markers.isEmpty())
        }
    }

    @Test
    fun aCutOfInterleavedCriOutputNumbersTheMarkerByTheRowsThatReopen() {
        val cri = LogFormatProfile(
            id = "marker-cri", name = "CRI", engine = LogFormatEngine.CRI,
            fieldMappings = mapOf(LogFieldRole.TIMESTAMP to "time", LogFieldRole.STREAM to "stream", LogFieldRole.MESSAGE to "message"),
            timestampKind = ProfileTimestampKind.ISO_8601,
        )
        // The stdout record is written in two parts around a stderr line: one record of the index, two rows of the tab.
        val text = "2024-01-01T00:00:01.000000000Z stdout P part-a1\n" +
            "2024-01-01T00:00:01.100000000Z stderr F err-1\n" +
            "2024-01-01T00:00:01.200000000Z stdout F part-a2\n" +
            "2024-01-01T00:00:02.000000000Z stdout F after\n" +
            "2024-01-01T00:00:03.000000000Z stdout F last\n"
        val recording = File(files.newFolder(), "cri.log").apply { writeText(text) }
        val rows = recording.inputStream().use { parseLogContent(it, profile = cri).entries }
        val after = rows.single { it.msg.trimEnd() == "after" }
        val index = TextRecordScanner.scan(
            recording, timing = null, fallbackEpochMs = BASE_EPOCH_MS, recordStartLines = mergedRecordStartLines(rows), includeUnterminatedLastLine = true,
        )
        assertEquals(3, index.size, "the two interleaved rows are one record")
        val notes = markerNotes(after.id, after.id)
        val destination = File(files.newFolder(), "cri-cut.zip")
        val manifest = manifest(recording).copy(kind = StreamCaptureKind.SCRIPT, endpoint = null, profileJson = logFormatProfileJson(cri))

        exporter.export(
            StreamArchiveRequest(
                recording, manifest, cri, index, destination, notes, range = CaptureRange.EXPLICIT, records = 0..1,
                markers = streamMarkerWindows(notes, rows, index, dlt = false),
            ),
        )

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            val reopened = imported.logFile.inputStream().use { parseLogContent(it, profile = cri).entries }
            assertEquals(3, reopened.size)
            val anchored = reanchorImportedCaptureNotes(requireNotNull(imported.notes), imported.descriptor.markers, reopened)
            val logRef = anchored.blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(listOf("after"), logRef.logIds.map { id -> reopened.first { it.id == id }.msg.trimEnd() })
        }
    }

    @Test
    fun aCutOfALogcatProfileRecordingKeepsTheMarkerOnTheRowItExported() {
        val logcat = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.LOGCAT }
        // Line 1 is a separator and line 3 is blank: the parser makes rows of lines 2, 4, 5 and 6 only.
        val text = "--------- beginning of main\n" +
            "01-15 10:00:00.000  1 1 I Boot: one\n\n" +
            "01-15 10:00:01.000  1 1 I Boot: two\n" +
            "01-15 10:00:02.000  1 1 I Boot: three\n" +
            "01-15 10:00:03.000  1 1 I Boot: four\n"
        val recording = File(files.newFolder(), "logcat.log").apply { writeText(text) }
        val rows = recording.inputStream().use { parseLogContent(it, profile = logcat).entries }
        assertEquals(listOf("one", "two", "three", "four"), rows.map { it.msg })
        val index = TextRecordScanner.scan(recording, timing = null, fallbackEpochMs = BASE_EPOCH_MS, includeUnterminatedLastLine = true)
        val three = rows.single { it.msg == "three" }
        val notes = markerNotes(three.id, three.id)
        val markers = streamMarkerWindows(notes, rows, index, dlt = false, rowLines = { logcatRowLines(recording, index.indexedBytes, rows.size) })
        val destination = File(files.newFolder(), "logcat-cut.zip")
        val manifest = manifest(recording).copy(kind = StreamCaptureKind.SCRIPT, endpoint = null, profileJson = logFormatProfileJson(logcat))

        // Records 3..4 are lines 4 and 5: rows "two" and "three".
        exporter.export(
            StreamArchiveRequest(recording, manifest, logcat, index, destination, notes, range = CaptureRange.EXPLICIT, records = 3..4, markers = markers),
        )

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            assertEquals(listOf(CaptureArchiveMarker(NOTE_ID, 2, 2)), imported.descriptor.markers)
            val reopened = imported.logFile.inputStream().use { parseLogContent(it, profile = logcat).entries }
            val anchored = reanchorImportedCaptureNotes(requireNotNull(imported.notes), imported.descriptor.markers, reopened)
            val logRef = anchored.blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(listOf("three"), logRef.logIds.map { id -> reopened.first { it.id == id }.msg })
        }
    }

    @Test
    fun rowIdsThatDoNotGrowAlongTheTabAreNumberedTheSameWay() {
        val windows = listOf(StreamMarkerWindow("a", 5, 6), StreamMarkerWindow("b", 1, 1), StreamMarkerWindow("c", 9, 9))
        val records = intArrayOf(0, 1, -1, 2, 3)
        val ascending = StreamMarkers(windows, intArrayOf(1, 2, 5, 6, 9), records)
        val shuffled = StreamMarkers(windows, intArrayOf(2, 1, 5, 6, 9), records)

        // Kept rows (records 1..3): ids 2, 6, 9 in the first; 1, 6, 9 in the second.
        assertEquals(listOf(CaptureArchiveMarker("a", 2, 2), CaptureArchiveMarker("c", 3, 3)), archiveMarkersFor(ascending, 1..3))
        assertEquals(
            listOf(CaptureArchiveMarker("a", 2, 2), CaptureArchiveMarker("b", 1, 1), CaptureArchiveMarker("c", 3, 3)),
            archiveMarkersFor(shuffled, 1..3),
        )
    }

    @Test
    fun aCutOfACsvWithARawRowBeforeItsHeaderCountsThatRowWhichEveryCutCopies() {
        val csv = LogFormatProfile(id = "marker-csv", name = "CSV", engine = LogFormatEngine.CSV, fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"))
        // Line 1 is no CSV row (a stray quote): kept as raw text, then the header, then three records.
        val text = "x\"y\ntime,message\n1,one\n2,two\n3,three\n"
        val recording = File(files.newFolder(), "bench.csv").apply { writeText(text) }
        val rows = recording.inputStream().use { parseLogContent(it, profile = csv).entries }
        assertEquals(4, rows.size)
        assertEquals(listOf("one", "two", "three"), rows.drop(1).map { it.msg })
        val headerLines = requireNotNull(streamHeaderLines(csv, recording))
        val index = TextRecordScanner.scan(
            recording, timing = null, fallbackEpochMs = BASE_EPOCH_MS, headerLines = headerLines,
            recordStartLines = mergedRecordStartLines(rows), includeUnterminatedLastLine = true,
        )
        val three = rows.last()
        val notes = markerNotes(three.id, three.id)
        val markers = streamMarkerWindows(notes, rows, index, dlt = false)
        val destination = File(files.newFolder(), "csv-cut.zip")
        val manifest = manifest(recording).copy(kind = StreamCaptureKind.SCRIPT, endpoint = null, profileJson = logFormatProfileJson(csv))

        // Records 1..2: "two" and "three", after the header lines (the raw row included) every cut starts with.
        exporter.export(
            StreamArchiveRequest(recording, manifest, csv, index, destination, notes, range = CaptureRange.EXPLICIT, records = 1..2, markers = markers),
        )

        CaptureArchiveReader.open(destination, File(files.newFolder(), "cache")).use { imported ->
            assertEquals(listOf(CaptureArchiveMarker(NOTE_ID, 3, 3)), imported.descriptor.markers)
            val reopened = imported.logFile.inputStream().use { parseLogContent(it, profile = csv).entries }
            val anchored = reanchorImportedCaptureNotes(requireNotNull(imported.notes), imported.descriptor.markers, reopened)
            val logRef = anchored.blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(listOf("three"), logRef.logIds.map { id -> reopened.first { it.id == id }.msg })
        }
    }

    @Test
    fun aWholeSaveMapsNoRowsSoItNeverReadsTheRecordingForTheirLines() {
        val (_, index, _) = dltRecording()
        val logcatRows = (1..3).map { LogEntry(it, "12:00:0$it.000", LogLevel.I, "Tag", "line $it") }

        val whole = streamMarkerWindows(markerNotes(1, 3), logcatRows, index, dlt = false, rowLines = { error("a whole save reads no lines") }, cut = false)

        assertEquals(listOf(StreamMarkerWindow(NOTE_ID, 1, 3)), whole.windows)
        assertEquals(listOf(CaptureArchiveMarker(NOTE_ID, 1, 3)), archiveMarkersFor(whole, null))
    }
}
