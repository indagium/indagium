package com.indagium.ui

import com.indagium.capture.CaptureMarker
import com.indagium.capture.CaptureSettings
import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.parseMarkerHeader
import com.indagium.model.AnnBlock
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogLevel
import com.indagium.model.LogRecordMetadata
import com.indagium.streamLineTimingBytes
import kotlinx.coroutines.test.runTest
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val STARTED_MS = 1_700_000_000_000L
private const val PRESS_MS = STARTED_MS + 10_000L
private const val PRE_MS = 1_000L
private const val POST_MS = 5L
private const val ROW_SPACING_MS = 1_000L
private const val STORAGE_SECONDS = 1_700_000_010L

/** The "Mark issue" press of a DLT or script capture: which rows its window holds, and how the Note, LogRef and header come out. */
class StreamMarkerWriterTest {
    private val settings = CaptureSettings(markerPreMs = PRE_MS, markerPostMs = POST_MS)
    private val manifest = StreamCaptureManifest(
        kind = StreamCaptureKind.SCRIPT, title = "Bench", profileJson = "{}", recordingFileName = "bench.log", startedEpochMs = STARTED_MS,
    )

    /** A fake notes target (the in-memory lane notes) with a switch for "the tab was closed". */
    private class Target(private val notes: LaneNotes = LaneNotes()) : MarkerNotesTarget by notes {
        var open = true

        override fun isOpen(): Boolean = open

        fun deleteNotes() = updateAnnotations { it.copy(blocks = emptyList()) }

        fun deleteNote(noteId: String) = updateAnnotations { it.copy(blocks = it.blocks.filterNot { block -> block.id == noteId }) }
    }

    private class Sink : MarkerStatusSink, MarkerUndoSink {
        val messages = mutableListOf<String>()
        val logRefs = mutableListOf<String>()

        override fun report(message: String) {
            messages += message
        }

        override fun noteAdded(noteId: String) = Unit

        override fun imageAdded(noteId: String, imageBlockId: String, screenshotFile: File?) = Unit

        override fun logRefAdded(noteId: String, logRefId: String) {
            logRefs += logRefId
        }
    }

    /** Rows 1..10 received one second apart from [STARTED_MS] + 1 s: row n at `STARTED_MS + n * 1000`. */
    private fun rows(count: Int = 12): List<LogEntry> = (1..count).map { LogEntry(it, "00:00:00.000", LogLevel.I, "tag", "message $it") }

    private fun timeOfRow(entry: LogEntry): Long = STARTED_MS + entry.id * ROW_SPACING_MS

    private fun writer(
        target: Target,
        rows: List<LogEntry>,
        sink: Sink = Sink(),
        now: Long = PRESS_MS,
        ended: () -> Long? = { null },
    ) = StreamMarkerWriter(
        target = target, rowsNow = { rows }, rowTime = { { _, row -> timeOfRow(row) } }, captureEnded = ended, status = sink, undo = sink, clock = { now },
    )

    private fun noteHeader(target: Target, noteId: String): CaptureMarker =
        requireNotNull(parseMarkerHeader(target.blocks().filterIsInstance<AnnBlock.Note>().first { it.id == noteId }.text))

    @Test
    fun theNoteCarriesTheLeadingWindowAndTheTimeOfThePress() {
        val target = Target()

        val context = writer(target, rows()).begin("Issue detected here", null, manifest, settings)

        val marker = noteHeader(target, context.noteId)
        assertEquals("m1", marker.id)
        assertEquals(PRESS_MS - STARTED_MS, marker.elapsedMs)
        // Rows 9 and 10 were received within the second up to the press.
        assertEquals(9, marker.firstOrdinal)
        assertEquals(10, marker.lastOrdinal)
        assertNull(marker.screenshotPath)
        assertNull(marker.videoMs, "a recording without a video has no video position")
        assertEquals(PRE_MS, marker.preMs)
        assertEquals(POST_MS, marker.postMs)
    }

    @Test
    fun aRecordingWithAVideoGivesThePositionOnTheVideoClock() {
        val target = Target()
        val withVideo = manifest.copy(videoFileName = "screen.mkv", videoStartEpochMs = STARTED_MS + 2_500L)

        val context = writer(target, rows()).begin("Issue detected here", null, withVideo, settings)

        assertEquals(PRESS_MS - (STARTED_MS + 2_500L), noteHeader(target, context.noteId).videoMs)
    }

    @Test
    fun theTrailingWindowAddsALogRefOverTheWholeWindowAndRestampsTheHeader() = runTest {
        val target = Target()
        val sink = Sink()
        val wide = CaptureSettings(markerPreMs = 3_000L, markerPostMs = 1_500L)
        val writer = writer(target, rows(), sink)
        val context = writer.begin("Issue detected here", null, manifest, wide)

        writer.finishWindow(context)

        val logRef = target.blocks().filterIsInstance<AnnBlock.LogRef>().single()
        assertEquals(listOf(7, 8, 9, 10, 11), logRef.logIds)
        assertEquals(listOf(logRef.id), sink.logRefs)
        val marker = noteHeader(target, context.noteId)
        assertEquals(7, marker.firstOrdinal)
        assertEquals(11, marker.lastOrdinal)
        assertEquals(context.noteId, target.blocks().first().id, "the LogRef sits right under its Note")
        assertEquals(logRef.id, target.blocks()[1].id)
    }

    @Test
    fun rowsThatReachTheTabAfterTheWindowEndedStillBelongToIt() = runTest {
        val target = Target()
        val shown = rows(10).toMutableList()
        val waitedFor = mutableListOf<Long>()
        val writer = StreamMarkerWriter(
            target = target, rowsNow = { shown.toList() }, rowTime = { { _, row -> timeOfRow(row) } }, captureEnded = { null }, clock = { PRESS_MS },
            // Row 11 was received inside the window and is shown only now; row 12 came after it.
            awaitRows = { through -> waitedFor += through; shown += rows(12).drop(10) },
        )
        val context = writer.begin("Issue detected here", null, manifest, CaptureSettings(markerPreMs = 0L, markerPostMs = 1_500L))

        writer.finishWindow(context)

        assertEquals(listOf(PRESS_MS + 1_500L), waitedFor)
        assertEquals(listOf(10, 11), target.blocks().filterIsInstance<AnnBlock.LogRef>().single().logIds)
        assertEquals(11, noteHeader(target, context.noteId).lastOrdinal)
    }

    @Test
    fun aWindowWithNoRowsLeavesTheNoteAloneWithoutARange() = runTest {
        val target = Target()
        val writer = writer(target, emptyList())
        val context = writer.begin("Issue detected here", null, manifest, settings)

        writer.finishWindow(context)

        assertTrue(target.blocks().none { it is AnnBlock.LogRef })
        val marker = noteHeader(target, context.noteId)
        assertNull(marker.firstOrdinal)
        assertNull(marker.lastOrdinal)
    }

    @Test
    fun theNextNumberIsOneAboveTheHighestEvenAfterAMarkerInTheMiddleIsDeleted() {
        val target = Target()
        val writer = writer(target, rows())
        val first = writer.begin("one", null, manifest, settings)
        writer.begin("two", null, manifest, settings)
        target.deleteNote(first.noteId)

        val third = writer.begin("three", null, manifest, settings)

        assertEquals(3, third.ordinal)
        assertEquals("m3", noteHeader(target, third.noteId).id)
        assertTrue(target.blocks().filterIsInstance<AnnBlock.Note>().any { it.text.contains("## ▲ Marker 3 — three") })
    }

    @Test
    fun aCaptureThatEndedEarlyClipsTheWindowAndSaysSo() = runTest {
        val target = Target()
        val sink = Sink()
        val wide = CaptureSettings(markerPreMs = 0L, markerPostMs = 2_000L)
        // The capture ended half a second after the press: row 10 is in, row 11 (a second after) never arrived.
        val writer = writer(target, rows(), sink, ended = { PRESS_MS + 500L })
        val context = writer.begin("Issue detected here", null, manifest, wide)

        writer.finishWindow(context)

        assertEquals(listOf("+0.5 s of 2 s — capture ended"), sink.messages)
        assertEquals(listOf(10), target.blocks().filterIsInstance<AnnBlock.LogRef>().single().logIds)
        assertEquals(10, noteHeader(target, context.noteId).lastOrdinal)
    }

    @Test
    fun aNoteDeletedDuringTheWaitGetsNoLogRef() = runTest {
        val target = Target()
        val writer = writer(target, rows())
        val context = writer.begin("Issue detected here", null, manifest, CaptureSettings(markerPreMs = 2_000L, markerPostMs = POST_MS))
        target.deleteNotes()

        writer.finishWindow(context)

        assertTrue(target.blocks().isEmpty())
    }

    @Test
    fun aClosedTabGetsNoLogRef() = runTest {
        val target = Target()
        val writer = writer(target, rows())
        val context = writer.begin("Issue detected here", null, manifest, CaptureSettings(markerPreMs = 2_000L, markerPostMs = POST_MS))
        target.open = false

        writer.finishWindow(context)

        assertTrue(target.blocks().none { it is AnnBlock.LogRef })
    }

    @Test
    fun aDltRowIsTimedByItsStorageHeaderTime() {
        val dlt = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
        val row = LogEntry(
            1, "12:00:10.250", LogLevel.I, "CTX1", "frame", dltEcuId = "ECU1", dltTimestamp = STORAGE_SECONDS, dltTimestampSource = "storage",
        )

        assertEquals(STORAGE_SECONDS * 1_000L + 250L, streamRowEpochMs(dlt, null, PRESS_MS)(0, row))
        assertNull(streamRowEpochMs(dlt, null, PRESS_MS)(0, LogEntry(2, "", LogLevel.I, "", "skipped bytes")), "a raw row has no time")
    }

    @Test
    fun aTextRowIsTimedByTheReceiptOfItsSourceLine() {
        val plain = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT }
        val directory = createTempDirectory("stream-marker-timing").toFile()
        try {
            val file = File(directory, "lines.timing").apply {
                writeBytes(streamLineTimingBytes(2L to STARTED_MS + 100L, 5L to STARTED_MS + 900L))
            }
            val timing = requireNotNull(ScriptLogReceiptTiming.read(file))

            fun row(line: Long?) = LogEntry(
                1, "", LogLevel.I, "", "text", recordMetadata = LogRecordMetadata(sourceStartLine = line),
            )

            val time = streamRowEpochMs(plain, timing, PRESS_MS)

            assertEquals(STARTED_MS + 100L, time(0, row(1L)), "lines up to the first receipt share its time")
            assertEquals(STARTED_MS + 900L, time(0, row(3L)))
            assertNull(time(0, row(null)), "a row with neither a source line nor a parsed time has none")
            assertNull(time(0, row(6L)), "a line after the last receipt has not been received yet")
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun logcatMarkersUsePhysicalLineReceiptsEvenWhenDeviceTimesDisagree() {
        val logcat = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.LOGCAT }
        val directory = createTempDirectory("stream-logcat-marker").toFile()
        try {
            val file = File(directory, "capture.log").apply { writeText("----- main\r\nfirst\n\n----- system\rsecond\n") }
            val receipts = ScriptLogReceiptTiming.fileFor(file).apply {
                writeBytes(streamLineTimingBytes(1L to STARTED_MS, 2L to STARTED_MS + 100L, 5L to PRESS_MS))
            }
            val time = streamRowEpochMs(logcat, ScriptLogReceiptTiming.read(receipts), PRESS_MS, file, 2)
            val row = LogEntry(17, "02:00:00.000", LogLevel.I, "Tag", "first")
            assertEquals(STARTED_MS + 100L, time(0, row))
            assertEquals(PRESS_MS, time(1, row.copy(id = 18, ts = "", msg = "second")))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aLogcatRowIsTimedByItsTimeOfDayOnTheDayNearestThePress() {
        val logcat = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.LOGCAT }
        val zone = ZoneId.systemDefault()
        val press = Instant.ofEpochMilli(PRESS_MS).atZone(zone)
        val ts = "%02d:%02d:%02d.%03d".format(press.hour, press.minute, press.second, press.nano / 1_000_000)
        val row = LogEntry(1, ts, LogLevel.I, "Tag", "logcat row")

        val time = streamRowEpochMs(logcat, null, PRESS_MS)(0, row)

        assertEquals(PRESS_MS, time)
        assertNotNull(streamRowEpochMs(logcat, null, PRESS_MS)(0, row.copy(ts = "00:00:00.000")))
        assertNull(streamRowEpochMs(logcat, null, PRESS_MS)(0, row.copy(ts = "")), "a brief row has no time of day")
    }
}
