package com.indagium.testing

import com.indagium.capture.DltRecordScanner
import com.indagium.capture.StreamCaptureKind
import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.LogEntry
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.LogLevel
import com.indagium.model.ProfileTimestampKind
import com.indagium.testing.device.COMPLETE_FILE_LOG_REASON
import com.indagium.testing.device.CompleteFileLaneLogSource
import com.indagium.testing.device.DltLaneLogSource
import com.indagium.testing.device.LaneLogSource
import com.indagium.testing.device.LaneLogWatcher
import com.indagium.testing.device.LaneTagStyle
import com.indagium.testing.device.LogAbsentResult
import com.indagium.testing.device.LogChunk
import com.indagium.testing.device.LogRow
import com.indagium.testing.device.LogRowMatcher
import com.indagium.testing.device.LogWaitResult
import com.indagium.testing.device.PendingDltLaneLogSource
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.device.TextProfileLaneLogSource
import com.indagium.testing.device.UNREADABLE_CSV_HEADER_REASON
import com.indagium.testing.device.streamLaneLogKind
import com.indagium.testing.device.streamLaneLogSource
import com.indagium.testing.run.readStepLogSlice
import com.indagium.testing.run.storedLogRangeTail
import com.indagium.utils.MAX_CRI_REORDERED_RECORDS
import com.indagium.utils.parseLogContent
import com.indagium.utils.parseProfileLines
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("MagicNumber")
class StreamLaneLogSourcesTest {
    @get:Rule val files = TemporaryFolder()

    private fun file() = files.newFile()

    // ── DLT frames ──────────────────────────────────────────────────

    private fun frame(message: String, ecu: String = "ECU1", app: String = "NAV", ctx: String = "ROUT", micros: Long = 123_000): ByteArray =
        dltStorageHeader(ecu, micros = micros) + dltTestFrame(message, appId = app, contextId = ctx)

    private fun dlt(vararg parts: ByteArray): File = dltOf(parts.toList())

    private fun dltOf(parts: List<ByteArray>): File = file().also { f -> f.outputStream().use { out -> parts.forEach(out::write) } }

    private fun LaneLogSource.readAll(from: Long = 0L, maxBytes: Int = 1 shl 20): Pair<List<LogEntry>, Long> {
        val entries = ArrayList<LogEntry>()
        var offset = from
        while (true) {
            val chunk = readRows(offset, maxBytes, entries.size + 1)
            entries += chunk.rows.map { it.entry }
            if (chunk.endOffset == offset) break
            offset = chunk.endOffset
        }
        return entries to offset
    }

    @Test
    fun aDltLaneRowEqualsTheRowASavedCaptureShowsForThatFrame() {
        val file = dlt(frame("one"), frame("two", app = "MED", ctx = "PLAY", micros = 456_000), frame("three", ecu = "ECU2"))
        val saved = parseLogContent(file.inputStream(), fileName = file.name).entries

        val rows = DltLaneLogSource(file).readRows(0L).rows

        assertEquals(saved, rows.map { it.entry })
        assertEquals(listOf("ECU1/NAV/ROUT", "ECU1/MED/PLAY", "ECU2/NAV/ROUT"), rows.map { it.entry.tag })
        assertEquals(listOf("one", "two", "three"), rows.map { it.entry.msg })
        assertEquals(file.length(), rows.last().endOffset)
    }

    @Test
    fun theOffsetsChainAndReadingContinuesFromAnyRowEnd() {
        val frames = listOf(frame("one"), frame("two"), frame("three"))
        val file = dltOf(frames)
        val source = DltLaneLogSource(file)
        val rows = source.readRows(0L).rows
        assertEquals(listOf(frames[0].size, frames[0].size + frames[1].size, frames.sumOf { it.size }).map { it.toLong() }, rows.map { it.endOffset })

        val rest = source.readRows(rows[0].endOffset, firstEntryId = 10)
        assertEquals(listOf("two", "three"), rest.rows.map { it.entry.msg })
        assertEquals(listOf(10, 11), rest.rows.map { it.entry.id })
        assertEquals(file.length(), rest.endOffset)
        assertTrue(source.readRows(rest.endOffset).rows.isEmpty())
        assertEquals(LogChunk(emptyList(), 999L), source.readRows(999L))
    }

    @Test
    fun aSmallWindowReturnsWholeFramesAndTheChunksAddUpToTheFile() {
        val frames = (1..6).map { frame("message number $it") }
        val file = dltOf(frames)
        val source = DltLaneLogSource(file)
        val first = source.readRows(0L, maxBytes = frames[0].size + 1)
        // A chunk stops starting frames at maxBytes: the second frame starts inside the window, the third does not.
        assertEquals(listOf("message number 1", "message number 2"), first.rows.map { it.entry.msg })
        val (all, end) = source.readAll(maxBytes = 1)
        assertEquals((1..6).map { "message number $it" }, all.map { it.msg })
        assertEquals((1..6).toList(), all.map { it.id })
        assertEquals(file.length(), end)
    }

    @Test
    fun aFrameCutAtTheEndOfTheFileIsNotReturnedUntilItIsWhole() {
        val first = frame("first")
        val second = frame("second")
        val file = dlt(first, second.copyOf(second.size - 3))
        val source = DltLaneLogSource(file)

        val partial = source.readRows(0L)
        assertEquals(listOf("first"), partial.rows.map { it.entry.msg })
        assertEquals(first.size.toLong(), partial.endOffset)
        assertTrue(source.readRows(partial.endOffset).rows.isEmpty())
        assertEquals(first.size.toLong(), source.readRows(partial.endOffset).endOffset)

        file.appendBytes(second.copyOfRange(second.size - 3, second.size))
        val rest = source.readRows(partial.endOffset)
        assertEquals(listOf("second"), rest.rows.map { it.entry.msg })
        assertEquals(file.length(), rest.endOffset)
    }

    @Test
    fun aCutInsideTheMagicOrTheHeaderWaitsForTheRestOfTheFrame() {
        val first = frame("first")
        val second = frame("second")
        for (keep in listOf(1, 3, 4, 16, 19, 20)) {
            val file = dlt(first, second.copyOf(keep))
            val source = DltLaneLogSource(file)
            val partial = source.readRows(0L)
            assertEquals(listOf("first"), partial.rows.map { it.entry.msg }, "cut at $keep")
            assertTrue(partial.endOffset in first.size.toLong()..first.size.toLong() + 3, "cut at $keep, offset ${partial.endOffset}")
            file.appendBytes(second.copyOfRange(keep, second.size))
            assertEquals(listOf("second"), source.readRows(partial.endOffset).rows.map { it.entry.msg }, "cut at $keep")
        }
    }

    @Test
    fun bytesBetweenFramesThatAreNotAFrameAreSkippedWithoutARow() {
        val first = frame("first")
        val second = frame("second")
        // A near-miss of the magic, then a storage header whose frame is version 2 (rejected by the decoder), then plain junk.
        val nearMiss = byteArrayOf(1, 2, 3, 'D'.code.toByte(), 'L'.code.toByte(), 'T'.code.toByte(), 9, 8)
        val invalid = dltStorageHeader("ECU1") + byteArrayOf(0x40, 1, 0, 20) + ByteArray(8) { 7 }
        val file = dlt(byteArrayOf(5, 5, 5), first, nearMiss, invalid, second, byteArrayOf(0, 0))
        val source = DltLaneLogSource(file)

        val chunk = source.readRows(0L)
        assertEquals(listOf("first", "second"), chunk.rows.map { it.entry.msg })
        assertEquals(listOf(1, 2), chunk.rows.map { it.entry.id })
        assertEquals(3L + first.size, chunk.rows[0].endOffset)
        assertEquals(3L + first.size + nearMiss.size + invalid.size + second.size, chunk.rows[1].endOffset)
        assertTrue(chunk.endOffset >= chunk.rows[1].endOffset)
    }

    @Test
    fun theLaneFindsTheSameFramesTheRecordScannerIndexes() {
        val file = dlt(
            byteArrayOf(5, 5), frame("a"), byteArrayOf(1, 'D'.code.toByte(), 'L'.code.toByte()), frame("b"),
            dltStorageHeader("ECU1") + byteArrayOf(0x40, 1, 0, 20) + ByteArray(8) { 7 }, frame("c"), frame("d").copyOf(25),
        )
        val index = DltRecordScanner.scan(file)
        val rows = DltLaneLogSource(file).readRows(0L).rows
        assertEquals(index.size, rows.size)
        assertEquals((0 until index.size).map { index.record(it).byteEnd }, rows.map { it.endOffset })
    }

    @Test
    fun aMissingOrEmptyDltFileHasNoRows() {
        val source = DltLaneLogSource(File(files.root, "missing.dlt"))
        assertFalse(source.isAvailable)
        assertEquals(0L, source.length())
        assertEquals(LogChunk(emptyList(), 0L), source.readRows(0L))
        assertEquals(LaneTagStyle.DLT, source.tagStyle)
        assertEquals(LogChunk(emptyList(), 0L), DltLaneLogSource(dlt()).readRows(0L))
    }

    // ── Text recordings ─────────────────────────────────────────────

    private val singleLine = LogFormatProfile(
        id = "lane-single", name = "Single line", engine = LogFormatEngine.REGEX,
        regexPattern = "^(\\S+) ([A-Z]+) (\\S+): (.*)$",
        fieldMappings = mapOf(
            LogFieldRole.TIMESTAMP to "1", LogFieldRole.SEVERITY to "2", LogFieldRole.COMPONENT to "3", LogFieldRole.MESSAGE to "4",
        ),
        timestampKind = ProfileTimestampKind.ISO_8601,
        joinUnmatchedLines = false,
    )

    private val multiLine = singleLine.copy(
        id = "lane-multi", regexPattern = "(?s)^(\\S+) ([A-Z]+) (\\S+): (.*)$", multilineStartPattern = "^\\d{4}-", joinUnmatchedLines = true,
    )

    private val csv = LogFormatProfile(
        id = "lane-csv", name = "CSV", engine = LogFormatEngine.CSV,
        fieldMappings = mapOf(LogFieldRole.TIMESTAMP to "time", LogFieldRole.SEVERITY to "level", LogFieldRole.MESSAGE to "message"),
        timestampKind = ProfileTimestampKind.ISO_8601,
    )

    private fun line(second: Int, message: String, tag: String = "net") = "2024-03-01T10:00:%02dZ INFO $tag: $message".format(second)

    private fun text(
        file: File,
        profile: LogFormatProfile,
        recording: Boolean = true,
        quietReleaseMs: Long = 1_000L,
        sinceWriteMs: Long = 10L,
    ) = TextProfileLaneLogSource(file, profile, { recording }, quietReleaseMs) { file.lastModified() + sinceWriteMs }

    @Test
    fun packedJsonRowsUseTheirOwnByteStartsWithinThePhysicalLine() {
        val profile = LogFormatProfile(
            id = "lane-json", name = "JSON", engine = LogFormatEngine.JSON_LINES,
            fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
        )
        val prefix = "\uFEFF [ ".toByteArray()
        val first = "{\"message\":\"é日本🚀".toByteArray() + byteArrayOf(0xE2.toByte(), 0x82.toByte()) + "\"}, ".toByteArray()
        val second = "\"raw\", ".toByteArray()
        val third = "{\r\n  \"message\":\"last\"\r\n}]  ".toByteArray()
        val file = file().also { it.writeBytes(prefix + first + second + third + "raw suffix\r\n".toByteArray()) }
        val rows = text(file, profile, recording = false).readRows(0L).rows

        val starts = listOf(prefix, prefix + first, prefix + first + second, prefix + first + second + third)
        assertEquals(starts.map { it.size.toLong() }, rows.map { it.recordStartOffset })
        assertEquals(List(starts.size) { file.length() }, rows.map { it.endOffset })
    }

    @Test
    fun aTextLaneRowEqualsTheRowTheLiveTabShowsAndAPartialLastLineWaits() {
        val file = file().also { it.writeText(line(1, "one") + "\n" + line(2, "two") + "\n" + line(3, "thr")) }
        val source = text(file, singleLine)

        val first = source.readRows(0L)
        val expected = parseProfileLines(listOf(line(1, "one"), line(2, "two")), singleLine).entries
        assertEquals(expected, first.rows.map { it.entry })
        assertEquals(listOf("net", "net"), first.rows.map { it.entry.tag })
        assertEquals((line(1, "one") + "\n" + line(2, "two") + "\n").length.toLong(), first.endOffset)
        assertTrue(source.readRows(first.endOffset).rows.isEmpty())
        assertEquals(first.endOffset, source.readRows(first.endOffset).endOffset)

        file.appendText("ee\n")
        val rest = source.readRows(first.endOffset, firstEntryId = 3)
        assertEquals(listOf("three"), rest.rows.map { it.entry.msg })
        assertEquals(listOf(3), rest.rows.map { it.entry.id })
        assertEquals(file.length(), rest.endOffset)
        assertEquals(LaneTagStyle.LOGCAT, source.tagStyle)
    }

    @Test
    fun anUnterminatedLastLineCountsOnlyOnceTheCaptureHasEnded() {
        val file = file().also { it.writeText(line(1, "one") + "\n" + line(2, "tail")) }
        assertEquals(listOf("one"), text(file, singleLine, recording = true).readRows(0L).rows.map { it.entry.msg })
        val ended = text(file, singleLine, recording = false).readRows(0L)
        assertEquals(listOf("one", "tail"), ended.rows.map { it.entry.msg })
        assertEquals(file.length(), ended.endOffset)
    }

    @Test
    fun lineEndingsAndAByteOrderMarkDoNotChangeTheOffsets() {
        val rows = listOf(line(1, "one") + "\r\n", line(2, "two") + "\r", line(3, "three") + "\n")
        val file = file().also { it.writeBytes(("\uFEFF" + rows.joinToString("")).toByteArray()) }
        val chunk = text(file, singleLine, recording = false).readRows(0L)
        assertEquals(listOf("one", "two", "three"), chunk.rows.map { it.entry.msg })
        var offset = 3L
        assertEquals(rows.map { offset += it.length; offset }, chunk.rows.map { it.endOffset })
    }

    @Test
    fun aCsvHeaderIsNeverARowAndAReadFromAnOffsetStillMapsTheColumns() {
        val header = "time,level,message,trace\n"
        val rows = listOf("2024-01-01T00:00:00Z,INFO,first,t-a\n", "2024-01-01T00:00:01Z,WARN,second,t-b\n", "2024-01-01T00:00:02Z,ERROR,third,t-c\n")
        val file = file().also { it.writeText(header + rows.joinToString("")) }
        val source = text(file, csv)

        val all = source.readRows(0L)
        assertEquals(listOf("first", "second", "third"), all.rows.map { it.entry.msg })
        assertEquals(listOf(LogLevel.I, LogLevel.W, LogLevel.E), all.rows.map { it.entry.level })

        val fromSecond = source.readRows(header.length.toLong() + rows[0].length)
        assertEquals(listOf("second", "third"), fromSecond.rows.map { it.entry.msg })
        assertEquals(listOf(LogLevel.W, LogLevel.E), fromSecond.rows.map { it.entry.level })
        // An offset inside the header starts after it; an offset at 0 of a header with no newline yet has nothing to read.
        assertEquals(all.rows.map { it.entry }, source.readRows(3L).rows.map { it.entry })
        val unfinished = file().also { it.writeText("time,level,mess") }
        assertEquals(LogChunk(emptyList(), 0L), text(unfinished, csv).readRows(0L))
    }

    @Test
    fun aQuotedCsvRecordAcrossLinesIsOneRowAndIsHeldUntilItsEndIsKnown() {
        val header = "time,level,message\n"
        val open = "2024-01-01T00:00:00Z,INFO,\"first line\n"
        val file = file().also { it.writeText(header + "2024-01-01T00:00:00Z,INFO,plain\n" + open) }
        val source = text(file, csv)

        val chunk = source.readRows(0L)
        assertEquals(listOf("plain"), chunk.rows.map { it.entry.msg })
        assertEquals((header + "2024-01-01T00:00:00Z,INFO,plain\n").length.toLong(), chunk.endOffset)

        // Its last line arrives: it spans lines, so it is still held until a record after it shows it is closed.
        file.appendText("second line\"\n")
        val stillHeld = source.readRows(chunk.endOffset)
        assertTrue(stillHeld.rows.isEmpty())
        assertEquals(chunk.endOffset, stillHeld.endOffset)

        file.appendText("2024-01-01T00:00:03Z,INFO,after\n")
        val rest = source.readRows(chunk.endOffset)
        assertEquals(listOf("first line\nsecond line", "after"), rest.rows.map { it.entry.msg })
        assertEquals(file.length(), rest.endOffset)
    }

    @Test
    fun theLastRecordOfAMultiLineProfileIsHeldBackWhileRecordingAndReleasedWhenItStops() {
        val head = line(1, "crash") + "\n" + "\tat a.b.C(C.java:1)\n"
        val file = file().also { it.writeText(line(0, "boot") + "\n" + head) }

        val recording = text(file, multiLine, recording = true).readRows(0L)
        assertEquals(listOf("boot"), recording.rows.map { it.entry.msg })
        assertEquals((line(0, "boot") + "\n").length.toLong(), recording.endOffset)

        // More of the same record arrives: still held, and the next read picks it up whole from its first line.
        file.appendText("\tat a.b.D(D.java:2)\n")
        val stillHeld = text(file, multiLine, recording = true).readRows(recording.endOffset)
        assertTrue(stillHeld.rows.isEmpty())
        assertEquals(recording.endOffset, stillHeld.endOffset)

        // The next record's first line closes it.
        file.appendText(line(2, "next") + "\n")
        val closed = text(file, multiLine, recording = true).readRows(recording.endOffset)
        assertEquals(listOf("crash\n\tat a.b.C(C.java:1)\n\tat a.b.D(D.java:2)"), closed.rows.map { it.entry.msg.trimEnd() })
        assertEquals((head + "\tat a.b.D(D.java:2)\n").length.toLong() + (line(0, "boot") + "\n").length, closed.endOffset)

        // The capture ended: the last record is complete at the end of the file.
        val ended = text(file, multiLine, recording = false).readRows(closed.endOffset)
        assertEquals(listOf("next"), ended.rows.map { it.entry.msg })
        assertEquals(file.length(), ended.endOffset)
    }

    @Test
    fun aHeldRecordIsReleasedOnceTheFileHasBeenQuietForAWhile() {
        val file = file().also { it.writeText(line(0, "boot") + "\n" + line(1, "last") + "\n") }
        assertEquals(listOf("boot"), text(file, multiLine, sinceWriteMs = 999L).readRows(0L).rows.map { it.entry.msg })
        val quiet = text(file, multiLine, sinceWriteMs = 1_000L).readRows(0L)
        assertEquals(listOf("boot", "last"), quiet.rows.map { it.entry.msg })
        assertEquals(file.length(), quiet.endOffset)
    }

    @Test
    fun aSingleLineProfileShowsItsLastCompleteLineAtOnce() {
        val file = file().also { it.writeText(line(1, "one") + "\n" + line(2, "two") + "\n") }
        assertEquals(listOf("one", "two"), text(file, singleLine).readRows(0L).rows.map { it.entry.msg })
    }

    @Test
    fun aMultiLineRecordCutByTheReadWindowIsReadWholeEvenOnceTheCaptureHasEnded() {
        val boot = line(0, "boot") + "\n"
        val crash = line(1, "crash") + "\n\tat a.b.C(C.java:1)\n\tat d.e.F(F.java:2)\n"
        val after = line(2, "after") + "\n"
        val file = file().also { it.writeText(boot + crash + after) }
        val expected = listOf("boot", "crash\n\tat a.b.C(C.java:1)\n\tat d.e.F(F.java:2)", "after")
        // Finished and quiet alike: the window ends inside the crash's stack, and the stack still comes with it, never as rows of its own.
        for (source in listOf(text(file, multiLine, recording = false), text(file, multiLine, sinceWriteMs = 5_000L))) {
            val first = source.readRows(0L, maxBytes = boot.length + line(1, "crash").length + 5)
            assertEquals(listOf("boot"), first.rows.map { it.entry.msg }, "the cut record is held back")
            assertEquals(boot.length.toLong(), first.endOffset)
            // A window that holds only part of its one record is widened until the record fits.
            val (all, end) = source.readAll(maxBytes = 8)
            assertEquals(expected, all.map { it.msg })
            assertEquals(file.length(), end)
        }
    }

    @Test
    fun aSmallWindowReturnsWholeLinesAndALongLineStillMovesOn() {
        val lines = (1..4).map { line(it, "row $it") + "\n" }
        val file = file().also { it.writeText(lines.joinToString("")) }
        val source = text(file, singleLine)
        val chunk = source.readRows(0L, maxBytes = lines[0].length * 2 + 3)
        assertEquals(listOf("row 1", "row 2"), chunk.rows.map { it.entry.msg })
        assertEquals(lines[0].length * 2L, chunk.endOffset)
        val (all, end) = source.readAll(maxBytes = lines[0].length + 3)
        assertEquals(listOf("row 1", "row 2", "row 3", "row 4"), all.map { it.msg })
        assertEquals(file.length(), end)
    }

    @Test
    fun aLogcatProfileReadsOneRowPerLineLikeTheLogcatReader() {
        val logcat = LogFormatProfile(id = "android-logcat", name = "Logcat", engine = LogFormatEngine.LOGCAT)
        val file = file().also {
            it.writeText("--------- beginning of main\n\n" + logRow("one") + logRow("two", tag = "Net") + logRow("pa").dropLast(1))
        }
        val chunk = text(file, logcat).readRows(0L)
        assertEquals(listOf("one", "two"), chunk.rows.map { it.entry.msg })
        assertEquals(listOf("App", "Net"), chunk.rows.map { it.entry.tag })
        assertEquals(file.length() - (logRow("pa").length - 1).toLong(), chunk.endOffset)
        assertEquals(chunk.rows[1].endOffset, chunk.endOffset)
    }

    // ── Complete files and the factory ──────────────────────────────

    @Test
    fun aCompleteFileLogHasNoRowsAndIsNotAvailable() {
        val source = CompleteFileLaneLogSource()
        assertFalse(source.isAvailable)
        assertEquals(0L, source.length())
        assertEquals(LogChunk(emptyList(), 42L), source.readRows(42L))
        assertTrue(COMPLETE_FILE_LOG_REASON.contains("complete file"))
    }

    @Test
    fun theKindMirrorsWhatEachStreamCaptureRecords() {
        val dltProfile = LogFormatProfile(id = "automotive-dlt", name = "DLT", engine = LogFormatEngine.DLT)
        val json = LogFormatProfile(id = "meta", name = "Meta", engine = LogFormatEngine.METADATA_JSON)
        assertEquals(StreamLaneLogKind.Dlt, streamLaneLogKind(StreamCaptureKind.DLT_TCP, dltProfile))
        assertEquals(StreamLaneLogKind.CompleteFile, streamLaneLogKind(StreamCaptureKind.SCRIPT, dltProfile))
        assertEquals(StreamLaneLogKind.CompleteFile, streamLaneLogKind(StreamCaptureKind.SCRIPT, json))
        assertEquals(StreamLaneLogKind.Text(singleLine), streamLaneLogKind(StreamCaptureKind.SCRIPT, singleLine))
        assertEquals(StreamLaneLogKind.Text(csv), streamLaneLogKind(StreamCaptureKind.SCRIPT, csv, dlt(frame("x"))))

        // A script's DLT file that starts with the storage magic is live frames; any other start stays a complete file.
        assertEquals(StreamLaneLogKind.Dlt, streamLaneLogKind(StreamCaptureKind.SCRIPT, dltProfile, dlt(frame("x"))))
        assertEquals(StreamLaneLogKind.CompleteFile, streamLaneLogKind(StreamCaptureKind.SCRIPT, dltProfile, dlt(dltTestFrame("raw"))))
        // No first bytes yet (a script quiet at the start): decided when they arrive, not now.
        assertEquals(StreamLaneLogKind.PendingDlt, streamLaneLogKind(StreamCaptureKind.SCRIPT, dltProfile, dlt()))
        assertEquals(StreamLaneLogKind.PendingDlt, streamLaneLogKind(StreamCaptureKind.SCRIPT, dltProfile, File(files.root, "nope.dlt")))
    }

    @Test
    fun aQuietDltScriptBecomesLiveFramesWhenItsFirstBytesAreTheStorageMagic() {
        val file = File(files.root, "quiet.dlt")
        val source = assertIs<PendingDltLaneLogSource>(streamLaneLogSource(StreamLaneLogKind.PendingDlt, file) { true })
        // Nothing written yet: no rows, a marker of 0, and not (yet) a complete file.
        assertEquals(0L, source.completeLength())
        assertEquals(LogChunk(emptyList(), 0L), source.readRows(0L))
        assertFalse(source.isCompleteFile)

        file.writeBytes(frame("first") + frame("second"))
        assertEquals(listOf("first", "second"), source.readRows(0L).rows.map { it.entry.msg })
        assertEquals(file.length(), source.completeLength())
        assertFalse(source.isCompleteFile)
        assertEquals(LaneTagStyle.DLT, source.tagStyle)
    }

    @Test
    fun aQuietDltScriptWhoseFirstBytesAreNotFramesTurnsIntoACompleteFileForGood() {
        val file = File(files.root, "raw.dlt")
        val source = PendingDltLaneLogSource(file)
        assertFalse(source.isCompleteFile)
        file.writeBytes(dltTestFrame("raw"))
        assertTrue(source.isCompleteFile)
        assertFalse(source.isAvailable)
        assertEquals(LogChunk(emptyList(), 0L), source.readRows(0L))
        // Once decided it stays decided, whatever comes later.
        file.writeBytes(frame("late"))
        assertTrue(source.isCompleteFile)
    }

    @Test
    fun theFactoryBuildsTheSourceOfEachKind() {
        val file = dlt(frame("x"))
        assertIs<DltLaneLogSource>(streamLaneLogSource(StreamLaneLogKind.Dlt, file) { true })
        assertIs<TextProfileLaneLogSource>(streamLaneLogSource(StreamLaneLogKind.Text(singleLine), file) { true })
        assertIs<CompleteFileLaneLogSource>(streamLaneLogSource(StreamLaneLogKind.CompleteFile, file) { true })
    }

    // ── Matching a DLT tag ──────────────────────────────────────────

    private fun entry(tag: String, msg: String = "m") = LogEntry(1, "10:00:00.000", LogLevel.I, tag, msg)

    private fun matches(filter: String, rowTag: String, style: LaneTagStyle = LaneTagStyle.DLT) = LogRowMatcher(null, filter, style).matches(entry(rowTag))

    @Test
    fun aDltTagMatchesTheWholeTagOrATrailingPartIgnoringCase() {
        val row = "ECU1/NAV/ROUT"
        assertTrue(matches("ECU1/NAV/ROUT", row))
        assertTrue(matches("ecu1/nav/rout", row))
        assertTrue(matches("NAV/ROUT", row))
        assertTrue(matches("rout", row))
        assertFalse(matches("ECU1/NAV", row), "a leading part is not a trailing part")
        assertFalse(matches("NAV", row))
        assertFalse(matches("OUT", row), "the parts are whole: OUT is not ROUT")
        assertFalse(matches("TID", "ECU1/APID/CTID"))
        assertFalse(matches("ECU1/NAV/ROUT/X", row))
    }

    @Test
    fun aDltTagWithEmptyPartsMatchesTheTrailingPartsThatAreThere() {
        // The decoder leaves an empty part out: no ECU, no context, or none of the three.
        assertTrue(matches("APID/CTID", "APID/CTID"))
        assertTrue(matches("CTID", "APID/CTID"))
        assertTrue(matches("APID", "ECU1/APID"))
        assertFalse(matches("CTID", "ECU1/APID"))
        assertTrue(matches("DLT", "DLT"))
        // A tag that does carry an empty part still ends with the trailing parts.
        assertTrue(matches("CTID", "ECU1//CTID"))
        assertTrue(matches("ECU1//CTID", "ECU1//CTID"))
        assertFalse(matches("ECU1/CTID", "ECU1//CTID"))
    }

    @Test
    fun aFilterWithAnEmptyPartOrASlashAtAnEndMatchesNothingExtra() {
        val row = "ECU1/NAV/ROUT"
        assertFalse(matches("/ROUT", row))
        assertFalse(matches("NAV/", row))
        assertFalse(matches("/", row))
        assertFalse(matches("NAV//ROUT", row))
        assertFalse(matches("", row))
        assertTrue(matches("/ROUT", "/ROUT"), "the whole tag still equals itself")
        assertTrue(matches("", ""))
    }

    @Test
    fun aLogcatTagIsStillComparedAsAWholeEvenWithASlash() {
        assertTrue(matches("a/b", "A/B", LaneTagStyle.LOGCAT))
        assertFalse(matches("b", "a/b", LaneTagStyle.LOGCAT))
        assertFalse(matches("ROUT", "ECU1/NAV/ROUT", LaneTagStyle.LOGCAT))
        assertTrue(LogRowMatcher(null, "ROUT").matches(entry("rout")))
        assertFalse(LogRowMatcher(null, "ROUT").matches(entry("ECU1/NAV/ROUT")))
    }

    @Test
    fun theMatcherStillAppliesTheMessageRegexToADltRow() {
        val matcher = LogRowMatcher("button (A|B)", "NAV/ROUT", LaneTagStyle.DLT)
        assertTrue(matcher.matches(entry("ECU1/NAV/ROUT", "button A pressed")))
        assertFalse(matcher.matches(entry("ECU1/NAV/ROUT", "button C pressed")))
        assertFalse(matcher.matches(entry("ECU1/MED/PLAY", "button A pressed")))
    }

    // ── Where a marker may land ─────────────────────────────────────

    @Test
    fun aDltMarkerLandsAfterTheLastWholeFrameNeverInsideOne() {
        val first = frame("one")
        val second = frame("two")
        val third = frame("three")
        val file = file().also { it.writeBytes(first + second + third.copyOf(third.size - 5)) }
        val source = DltLaneLogSource(file)
        assertEquals((first.size + second.size).toLong(), source.completeLength())

        file.appendBytes(third.copyOfRange(third.size - 5, third.size))
        assertEquals((first.size + second.size + third.size).toLong(), source.completeLength())
        assertEquals(source.length(), source.completeLength())

        assertEquals(0L, DltLaneLogSource(file()).completeLength())
        assertEquals(0L, DltLaneLogSource(File(files.root, "missing.dlt")).completeLength())
    }

    @Test
    fun aDltMarkerOverManyWindowsCountsEveryWholeFrameOnceAndStopsBeforeACutOne() {
        // Over 1 MiB of frames: the marker scan crosses its read window, and a frame the window cuts is read again from its first byte.
        val frames = (0 until 25_000).map { frame("row %05d".format(it)) }
        val whole = frames.sumOf { it.size }.toLong()
        assertTrue(whole > (1L shl 20), "the fixture spans more than one scan window")
        val last = frame("last")
        val file = dltOf(frames + listOf(last.copyOf(last.size - 4)))
        val source = DltLaneLogSource(file)
        assertEquals(whole, source.completeLength())
        assertEquals(whole, source.completeLength(), "a second marker with nothing new stays put")

        file.appendBytes(last.copyOfRange(last.size - 4, last.size))
        assertEquals(file.length(), source.completeLength())
        assertEquals(frames.size + 1, source.readAll().first.size)
    }

    @Test
    fun aLogcatMarkerNeverLandsInsideAnUnfinishedLineLongerThanTheTailItScans() {
        val logcat = LogFormatProfile(id = "android-logcat", name = "Logcat", engine = LogFormatEngine.LOGCAT)
        val first = logRow("one")
        // A row far longer than the 64 KiB tail, its terminator not written yet; the text a check wants is at its start.
        val longRow = logRow("needle " + "x".repeat(200_000)).dropLast(1)
        val file = file().also { it.writeText(first + longRow) }
        val source = text(file, logcat)
        assertEquals(first.length.toLong(), source.completeLength(), "the marker is the unfinished row's first byte")
        assertEquals(first.length.toLong(), source.completeLength(), "a second marker with nothing new stays put")

        // More of the same line, then its end: the read from the marker has the whole row, its start included.
        file.appendText("y".repeat(70_000))
        assertEquals(first.length.toLong(), source.completeLength())
        file.appendText("\n")
        assertEquals(file.length(), source.completeLength())
        val (rows, _) = source.readAll(from = first.length.toLong(), maxBytes = 512 * 1024)
        assertEquals(1, rows.size)
        assertTrue(rows.single().msg.startsWith("needle "), rows.single().msg.take(20))

        // A CR at the very end may be half a CRLF: the line it ends is not complete yet.
        val end = file.length()
        file.appendText(logRow("two").dropLast(1) + "\r")
        assertEquals(end, source.completeLength())
        file.appendText("\n")
        assertEquals(file.length(), source.completeLength())
    }

    @Test
    fun aTextMarkerNeverLandsInsideAQuotedCsvRecordThatIsStillOpen() {
        val header = "time,level,message\n"
        val plain = "2024-01-01T00:00:00Z,INFO,plain\n"
        val file = file().also { it.writeText(header + plain + "2024-01-01T00:00:01Z,INFO,\"first line\n") }
        val source = text(file, csv)
        val marker = source.completeLength()
        assertEquals((header + plain).length.toLong(), marker, "the marker is the open record's first byte, not the end of its first line")

        file.appendText("second line\"\n2024-01-01T00:00:02Z,INFO,after\n")
        val fromMarker = source.readRows(marker)
        assertEquals(listOf("first line\nsecond line", "after"), fromMarker.rows.map { it.entry.msg })
        assertTrue(fromMarker.rows.none { it.entry.recordMetadata?.rawFallback == true }, "no part of the record is read as raw text")
        assertEquals(file.length(), source.completeLength())
    }

    @Test
    fun aTextMarkerStopsBeforeAMultiLineRecordThatMayStillGrowAndPassesItOnceItIsQuiet() {
        val boot = line(0, "boot") + "\n"
        val file = file().also { it.writeText(boot + line(1, "crash") + "\n\tat a.b.C(C.java:1)\n") }
        assertEquals(boot.length.toLong(), text(file, multiLine).completeLength())
        assertEquals(file.length(), text(file, multiLine, sinceWriteMs = 1_000L).completeLength(), "a quiet file released it, as a read does")
        assertEquals(file.length(), text(file, multiLine, recording = false).completeLength())
    }

    @Test
    fun aTextMarkerLandsAfterTheLastCompleteLineWhileRecordingAndAtTheEndOnceItStopped() {
        val file = file().also { it.writeText("one\ntwo\nthr") }
        assertEquals("one\ntwo\n".length.toLong(), text(file, singleLine).completeLength())

        file.appendText("ee\n")
        assertEquals(file.length(), text(file, singleLine).completeLength())

        file.appendText("half\r")
        assertEquals("one\ntwo\nthree\n".length.toLong(), text(file, singleLine).completeLength(), "a CR may be half of a CRLF")
        assertEquals(file.length(), text(file, singleLine, recording = false).completeLength(), "a stopped capture wrote all it ever will")

        assertEquals(0L, text(file().also { it.writeText("only a part") }, singleLine).completeLength())
        assertEquals(0L, text(file(), singleLine).completeLength())
    }

    // ── Paging ──────────────────────────────────────────────────────

    private val cri = LogFormatProfile(
        id = "lane-cri", name = "CRI", engine = LogFormatEngine.CRI,
        fieldMappings = mapOf(LogFieldRole.TIMESTAMP to "time", LogFieldRole.STREAM to "stream", LogFieldRole.MESSAGE to "message"),
        timestampKind = ProfileTimestampKind.ISO_8601,
    )

    // stdout's record is split by a P fragment, and stderr writes a whole record between its two halves.
    private fun interleavedCri(): File = file().also {
        it.writeText(
            "2024-01-01T00:00:00.000000000Z stdout P first half \n" +
                "2024-01-01T00:00:00.100000000Z stderr F boom\n" +
                "2024-01-01T00:00:00.200000000Z stdout F second half\n" +
                "2024-01-01T00:00:01.000000000Z stdout F after\n",
        )
    }

    @Test
    fun interleavedCriRowsShareOneResumePointAndARowLimitNeverDropsTheStderrRow() = runBlocking<Unit> {
        val file = interleavedCri()
        val source = text(file, cri, recording = false)
        val rows = source.readRows(0L).rows
        assertEquals(listOf("first half second half", "boom", "after"), rows.map { it.entry.msg })
        assertEquals(rows[0].endOffset, rows[1].endOffset, "the two records of one interleaved group resume at the same place")

        val watcher = LaneLogWatcher(source, { false }) { file.length() }
        val first = watcher.readSince(0L, limit = 1, tag = null, regex = null)
        assertEquals(listOf("first half second half", "boom"), first.rows.map { it.msg }, "the rest of the group comes with the page")
        val second = watcher.readSince(first.nextOffset, limit = 1, tag = null, regex = null)
        assertEquals(listOf("after"), second.rows.map { it.msg })

        val slice = assertNotNull(readStepLogSlice(source, 0L, file.length(), 0L, limit = 1))
        assertEquals(2, slice.rows.size, slice.rows.toString())
        val next = assertNotNull(readStepLogSlice(source, 0L, file.length(), slice.nextOffset, limit = 1))
        assertEquals(1, next.rows.size)
        assertTrue(next.rows.single().contains("after"), next.rows.toString())
    }

    @Test
    fun aLiveCriStdoutFragmentStaysHeldWhileStderrRowsFollowIt() = runBlocking<Unit> {
        val file = file().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P first half \n2024-01-01T00:00:00.100000000Z stderr F boom\n")
        }
        val source = text(file, cri, recording = true)

        // stdout's record is still open (its last fragment is a P): neither it nor the stderr row after it is judged yet.
        val held = source.readRows(0L)
        assertEquals(emptyList(), held.rows.map { it.entry.msg })
        assertEquals(0L, held.endOffset)

        // Joined, the stdout record surrounds the stderr row: the group is released once its last record ended. A record that ended
        // (its F) is whole, so the one after it is read at once too.
        file.appendText("2024-01-01T00:00:00.200000000Z stdout F second half\n2024-01-01T00:00:01.000000000Z stdout F after\n")
        assertEquals(listOf("first half second half", "boom", "after"), source.readRows(0L).rows.map { it.entry.msg })
    }

    @Test
    fun anOpenCriRecordIsNeverReleasedByQuietOnlyByItsLastFragment() = runBlocking<Unit> {
        val file = file().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P connection fail\n") }
        // Long quiet: a held record of another profile would be released by now.
        val source = text(file, cri, recording = true, sinceWriteMs = 60_000L)

        assertEquals(emptyList(), source.readRows(0L).rows.map { it.entry.msg }, "half a message decides nothing")
        file.appendText("2024-01-01T00:00:00.100000000Z stdout F ed over\n")
        assertEquals(listOf("connection failed over"), source.readRows(0L).rows.map { it.entry.msg })
    }

    @Test
    fun aCriFragmentTheParserGaveUpOnHoldsNothingBackOnceItsStreamWentOn() = runBlocking<Unit> {
        // stdout opens a record, stderr writes more whole records than the parser waits through, then stdout goes on with a new one.
        val text = buildString {
            append("2024-01-01T00:00:00.000000000Z stdout P abandoned \n")
            repeat(MAX_CRI_REORDERED_RECORDS + 8) { append("2024-01-01T00:00:01.000000000Z stderr F e$it\n") }
            append("2024-01-01T00:00:02.000000000Z stdout F later\n")
        }
        val file = file().also { it.writeText(text) }
        val source = text(file, cri, recording = true)

        // Both streams' last lines end their records: nothing is open, so nothing is held.
        val rows = source.readRows(0L).rows.map { it.entry.msg }
        assertTrue("e0" in rows && "later" in rows, "every row is read while it records: ${rows.take(3)} … ${rows.takeLast(2)}")
        assertEquals(file.length(), source.readRows(0L).endOffset)
    }

    @Test
    fun aCriRecordTheParserGaveUpOnInALaterStepIsThatStepsEvidenceNeverTheEarlierOnes() = runBlocking<Unit> {
        // Step 1: stdout opens a record and writes nothing more. Step 2: stderr writes more records than the parser waits through.
        val file = file().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P given.up.in.step.two \n") }
        val marker = file.length()
        file.appendText(buildString { repeat(MAX_CRI_REORDERED_RECORDS + 8) { append("2024-01-01T00:00:01.000000000Z stderr F e$it\n") } })
        val source = text(file, cri, recording = true)

        // Step 1 was judged while the record was open: its evidence never gains it later, an issue excerpt or a comparison included.
        val stepOne = assertNotNull(readStepLogSlice(source, 0L, marker, 0L, 50)).rows
        assertTrue(stepOne.none { "given.up.in.step.two" in it }, stepOne.toString())
        assertTrue(storedLogRangeTail(source, 0L, marker, 4_096)?.contains("given.up.in.step.two") != true)
        // It was settled in step 2: that step's.
        val stepTwo = assertNotNull(readStepLogSlice(source, marker, file.length(), 0L, 50)).rows
        assertTrue(stepTwo.any { "given.up.in.step.two" in it }, stepTwo.take(3).toString())
    }

    @Test
    fun theSettledPartOfARecordSplitAtTheSizeLimitIsReadWhileTheRestIsStillOpen() = runBlocking<Unit> {
        // One stdout record in 20,000-character P pieces: past the record size limit the parser settles what it has and starts a new
        // record with the next piece, which stays open.
        val file = file().also { f ->
            f.writeText(buildString { repeat(16) { append("2024-01-01T00:00:00.000000000Z stdout P " + "a".repeat(20_000) + "\n") } })
        }
        val source = text(file, cri, recording = true)

        val rows = source.readRows(0L).rows
        assertEquals(1, rows.size, "the settled part is read now, not when the next part ends")
        assertTrue(rows.single().settled)
        assertTrue(rows.single().entry.msg.length > 200_000)
    }

    @Test
    fun aReaderResumingWhereAReadOfASplitRecordEndedNeverGetsItsSettledPartAgain() = runBlocking<Unit> {
        // As above: the settled part is read while the next part is still open.
        val file = file().also { f ->
            f.writeText(buildString { repeat(16) { append("2024-01-01T00:00:00.000000000Z stdout P " + "a".repeat(20_000) + "\n") } })
        }
        val first = text(file, cri, recording = true).readRows(0L)
        assertEquals(1, first.rows.size)
        // A reader that resumes where the read ended, here or with another source (it remembers nothing), never gets it again; the
        // rest of the record, once it ends, is read whole.
        file.appendText("2024-01-01T00:00:01.000000000Z stdout F end\n")
        for (source in listOf(text(file, cri, recording = true), text(file, cri, recording = true))) {
            val next = source.readRows(first.endOffset).rows
            assertEquals(listOf(3 * 20_000 + 3), next.map { it.entry.msg.length }, "only the rest: ${next.map { it.entry.msg.length }}")
        }
    }

    @Test
    fun aRecordOpenAcrossABlankLineLongerThanTheLargestReadKeepsBothFragments() = runBlocking<Unit> {
        // The parser skips a blank line however long: the stdout record goes on after it.
        val file = file().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P needle- \n") }
        val marker = file.length()
        file.appendText(" ".repeat(9 shl 20) + "\n")
        val afterBlank = file.length()
        file.appendText("2024-01-01T00:00:01.000000000Z stdout F rest\n")
        val source = text(file, cri, recording = false)

        val rows = ArrayList<LogRow>()
        var cursor = 0L
        var reads = 0
        while (cursor < file.length() && reads++ < 50) {
            val chunk = source.readRows(cursor)
            assertTrue(chunk.endOffset > cursor, "every read moves on: $cursor -> ${chunk.endOffset}")
            rows += chunk.rows
            cursor = chunk.endOffset
        }
        val whole = rows.filter { it.settled && !it.fragment && it.entry.msg.startsWith("needle") }.map { it.entry.msg.trim() }
        assertEquals(listOf("needle- rest"), whole)
        assertTrue(rows.none { LogRowMatcher("^rest$", null).matchesWhole(it) })
        val step = assertNotNull(readStepLogSlice(source, marker, file.length(), 0L, 50)).rows
        assertTrue(step.single().endsWith("needle- rest"), step.toString())
        for (offset in listOf(afterBlank, marker + (8 shl 20))) {
            val resumed = text(file, cri, recording = false).readRows(offset).rows
            assertEquals(listOf("needle- rest"), resumed.map { it.entry.msg }, "resume at $offset")
        }
    }

    @Test
    fun aCriStepsEvidenceIsTheSameWhateverIsWrittenAfterItsEnd() = runBlocking<Unit> {
        val pending = "2024-01-01T00:00:00.000000000Z stdout P pending\n"
        val cases = listOf(
            // The step ends inside a line: blank so far and longer than the largest read, or cut in the middle of a word.
            Triple("a long line blank so far", pending + " ".repeat(9 shl 20), "x\n"),
            Triple("a line cut in the middle", pending + "2024-01-01T00:00:01.000000000Z stdout F login fai", "led\n"),
            Triple("a long line starts right after it", pending, "x".repeat(9 shl 20) + "\n"),
            Triple("the other stream writes past the reorder limit", pending, "2024-01-01T00:00:01.000000000Z stderr F e\n".repeat(600)),
        )
        for ((name, before, after) in cases) {
            val file = file().also { it.writeText(before) }
            val end = file.length()
            val judged = readStepLogSlice(text(file, cri, recording = true), 0L, end, 0L, 50)?.rows.orEmpty()
            file.appendText(after)
            for (recording in listOf(true, false)) {
                val later = readStepLogSlice(text(file, cri, recording = recording), 0L, end, 0L, 50)?.rows.orEmpty()
                assertEquals(judged, later, "$name, recording=$recording")
            }
        }
    }

    @Test
    fun aLookBackThatSeesOnlyARecordsSecondPartNeverHidesItsStart() {
        fun line(stream: String, message: String) = "2024-01-01T00:00:00.000000000Z $stream $message\n"

        // A blank line nearly as long as the largest read: a look back from after it stops inside the record's first part, while a read
        // of the whole record still holds it.
        val long = "a".repeat(300)
        val file = file().also { it.writeText(line("stderr P", long) + line("stderr P", "b") + " ".repeat((8 shl 20) - 101) + "\n") }
        val marker = file.length()
        val source = text(file, cri, recording = true)
        file.appendText(line("stderr F", "c"))
        source.readRows(marker)

        for (reader in listOf(text(file, cri, recording = true), source)) {
            val rows = assertNotNull(readStepLogSlice(reader, 0L, file.length(), 0L, 50)).rows
            assertEquals(1, rows.count { it.endsWith(" ${long}bc") }, rows.map { it.takeLast(20) }.toString())
        }
    }

    @Test
    fun settlingOneCriStreamReturnsTheWholeRowsItPassesBehindAnOpenStream() {
        val file = file().also { f ->
            f.writeText(buildString {
                append("2024-01-01T00:00:00.000000000Z stdout P abandoned\n")
                repeat(MAX_CRI_REORDERED_RECORDS - 1) { append("2024-01-01T00:00:01.000000000Z stderr F e$it\n") }
                append("2024-01-01T00:00:02.000000000Z stderr P pending-\n")
                append("raw one\nraw two\n")
            })
        }
        val first = text(file, cri, recording = true).readRows(0L)
        assertEquals(listOf("raw one", "raw two"), first.rows.takeLast(2).map { it.entry.msg })
        assertEquals(file.length(), first.endOffset)
        file.appendText("2024-01-01T00:00:03.000000000Z stderr F rest\n")
        val next = text(file, cri, recording = true).readRows(first.endOffset).rows
        assertEquals(listOf("pending-rest"), next.map { it.entry.msg })
    }

    @Test
    fun aRecordALineLongerThanTheLargestReadSettlesAtAStepMarkerIsThatStepsAndReadOnce() = runBlocking<Unit> {
        // Step 1 opens a stdout record; step 2 starts with a 9 MiB line, at which the parser settles it, then stdout writes a record.
        val file = file().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P pending.from.step.one \n") }
        val marker = file.length()
        file.appendText("2024-01-01T00:00:00.500000000Z stderr F " + "x".repeat(9 shl 20) + "\n")
        file.appendText("2024-01-01T00:00:01.000000000Z stdout F next\n")
        val source = text(file, cri, recording = false)

        val stepTwo = assertNotNull(readStepLogSlice(source, marker, file.length(), 0L, 50)).rows
        assertEquals(1, stepTwo.count { "pending.from.step.one" in it }, stepTwo.map { it.take(60) }.toString())
        assertTrue(assertNotNull(readStepLogSlice(source, 0L, marker, 0L, 50)).rows.none { "pending.from.step.one" in it })
        // A read of the whole log returns it once, whole.
        val whole = ArrayList<LogRow>()
        var cursor = 0L
        var reads = 0
        while (cursor < file.length() && reads++ < 50) {
            val chunk = source.readRows(cursor)
            assertTrue(chunk.endOffset > cursor, "every read moves on: $cursor -> ${chunk.endOffset}")
            whole += chunk.rows
            cursor = chunk.endOffset
        }
        val pending = whole.filter { it.entry.msg.startsWith("pending.from.step.one") }
        assertEquals(1, pending.size)
        assertTrue(pending.single().settled && !pending.single().fragment)
    }

    @Test
    fun anOpenRecordReturnedAtTheLargestReadDecidesNoCheck() = runBlocking<Unit> {
        // A small largest read: an open stdout record, then more of the other stream than fits in it.
        val file = file().also { f ->
            f.writeText("2024-01-01T00:00:00.000000000Z stdout P needle-and-more-to-come \n")
            f.appendText(buildString { repeat(60) { append("2024-01-01T00:00:01.000000000Z stderr F filler-$it\n") } })
        }
        val source = TextProfileLaneLogSource(file, cri, { true }, 1_000L, maxRecordWindowBytes = 1_024L) { file.lastModified() + 10L }

        val rows = source.readRows(0L, 256).rows
        val open = rows.filter { it.entry.msg.startsWith("needle") }
        assertTrue(open.all { it.fragment }, "an open record read as it stands is a fragment: $open")
        assertTrue(rows.none { LogRowMatcher("needle", null).matchesWhole(it) })
    }

    @Test
    fun aReadResumedAtAnOpenRecordsStartMovesPastALineLongerThanOneRead() = runBlocking<Unit> {
        // An open stdout record, then a 1 MiB line (longer than one read, shorter than the largest), then the record's end.
        val file = file().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P opened \n")
            it.appendText("2024-01-01T00:00:00.500000000Z stderr F " + "y".repeat(1 shl 20) + "\n")
            it.appendText("2024-01-01T00:00:01.000000000Z stdout F closed\n")
        }
        val source = text(file, cri, recording = false)

        var cursor = 0L
        var reads = 0
        val rows = ArrayList<LogRow>()
        while (cursor < file.length() && reads++ < 50) {
            val chunk = source.readRows(cursor, 4_096)
            assertTrue(chunk.endOffset > cursor, "every read moves on: $cursor -> ${chunk.endOffset}")
            rows += chunk.rows
            cursor = chunk.endOffset
        }
        assertEquals(file.length(), cursor)
        assertEquals(1, rows.count { it.entry.msg.startsWith("opened") }, rows.map { it.entry.msg.take(20) }.toString())
    }

    @Test
    fun aLineLongerThanTheLookBackBeforeAStepMarkerLosesNoPendingRecordsStart() = runBlocking<Unit> {
        // Step 1: stdout opens a record, then a 9 MiB line (longer than the 8 MiB look-back) ends the step. Step 2: stdout ends a record.
        val file = file().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P opened.in.step.one \n")
            it.appendText("2024-01-01T00:00:00.500000000Z stderr F " + "x".repeat(9 shl 20) + "\n")
        }
        val marker = file.length()
        file.appendText("2024-01-01T00:00:01.000000000Z stdout F ended.in.step.two\n")
        val source = text(file, cri, recording = false)

        // Read from the marker, step 2 has exactly what a read of the whole log says ends there: the parser gave the first record up at
        // the long line (it holds more than it waits through), so the F after the marker starts a record of its own, and no prefix of
        // step 1 is lost from it or added to it.
        val whole = ArrayList<String>()
        var cursor = 0L
        var reads = 0
        while (cursor < file.length() && reads++ < 50) {
            val chunk = source.readRows(cursor)
            assertTrue(chunk.endOffset > cursor, "every read moves on: $cursor -> ${chunk.endOffset}")
            whole += chunk.rows.filter { it.stepOffset >= marker }.map { it.entry.msg }
            cursor = chunk.endOffset
        }
        val fromMarker = source.readRows(marker).rows.map { it.entry.msg }
        assertEquals(listOf("ended.in.step.two"), whole)
        assertEquals(whole, fromMarker)
    }

    @Test
    fun pagingOneRowAtATimeThroughAStepWithACriRecordSettledInItEnds() = runBlocking<Unit> {
        // Step 1 opens a stdout record; step 2 writes more stderr records than the parser waits through, so it gives the record up there.
        val file = file().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P given.up.in.step.two \n") }
        val marker = file.length()
        file.appendText(buildString { repeat(MAX_CRI_REORDERED_RECORDS + 8) { append("2024-01-01T00:00:01.000000000Z stderr F e$it\n") } })
        val source = text(file, cri, recording = true)

        // A judge that pages one row at a time reaches the end of the step, and sees each row once.
        val seen = ArrayList<String>()
        var offset = 0L
        var pages = 0
        do {
            val page = assertNotNull(readStepLogSlice(source, marker, file.length(), offset, 1))
            seen += page.rows
            assertTrue(page.nextOffset > offset || !page.more, "every page moves on: $offset -> ${page.nextOffset}")
            offset = page.nextOffset
            pages++
        } while (page.more && pages < 2_000)
        assertTrue(pages < 2_000, "the paging ended")
        assertEquals(1, seen.count { "given.up.in.step.two" in it }, seen.take(3).toString())
        assertEquals(MAX_CRI_REORDERED_RECORDS + 9, seen.size)
    }

    @Test
    fun aCriRecordItsStreamNeverEndedIsNoStepsEvidenceOnceTheCaptureStopped() = runBlocking<Unit> {
        // Step 1 opens a stdout record that never ends; step 2 writes a whole stderr record; then the capture stops.
        val file = file().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P never.finished \n") }
        val marker = file.length()
        file.appendText("2024-01-01T00:00:01.000000000Z stderr F step.two.row\n")
        val stopped = text(file, cri, recording = false)

        // Step 1 was judged while it was open, so its evidence stays without it, an excerpt or a comparison made after Stop included.
        val stepOne = assertNotNull(readStepLogSlice(stopped, 0L, marker, 0L, 50)).rows
        assertTrue(stepOne.none { "never.finished" in it }, stepOne.toString())
        assertTrue(storedLogRangeTail(stopped, 0L, marker, 4_096)?.contains("never.finished") != true)
        assertTrue(assertNotNull(readStepLogSlice(stopped, marker, file.length(), 0L, 50)).rows.any { "step.two.row" in it })
        // A read of the whole log still shows it as it stands.
        assertTrue(stopped.readRows(0L).rows.any { it.entry.msg.startsWith("never.finished") })
    }

    @Test
    fun aCriRecordTheParserGaveUpOnHoldsNothingBackThoughItsStreamWroteNothingSince() = runBlocking<Unit> {
        // stdout opens a record and writes nothing more; stderr writes more whole records than the parser waits through.
        val text = buildString {
            append("2024-01-01T00:00:00.000000000Z stdout P abandoned \n")
            repeat(MAX_CRI_REORDERED_RECORDS + 8) { append("2024-01-01T00:00:01.000000000Z stderr F e$it\n") }
        }
        val file = file().also { it.writeText(text) }
        val source = text(file, cri, recording = true)

        // The parser gave the stdout record up: a later stdout fragment would start a new one, so it is whole and holds nothing back.
        val chunk = source.readRows(0L)
        val rows = chunk.rows.map { it.entry.msg }
        assertTrue("abandoned " in rows && "e0" in rows, "every row is read while it records: ${rows.take(3)}")
        assertEquals(file.length(), chunk.endOffset)
    }

    @Test
    fun aRecordReleasedAfterQuietStaysInItsStepWhenALaterStepContinuesIt() = runBlocking<Unit> {
        // A multi-line regex profile: a record starts with a timestamp, other lines continue it.
        val regex = LogFormatProfile(
            id = "lane-multiline", name = "Multiline", engine = LogFormatEngine.REGEX,
            regexPattern = "^(\\d\\d:\\d\\d) (.*)$", fieldMappings = mapOf(LogFieldRole.MESSAGE to "2"), joinUnmatchedLines = true,
        )
        val stepOne = "10:00 Crash in step one\n"
        val file = file().also { it.writeText(stepOne) }
        // Quiet for long enough: the record is released in step 1, and the marker moves past it.
        var recording = true
        val source = TextProfileLaneLogSource(file, regex, { recording }, 1_000L) { file.lastModified() + 5_000L }
        val marker = source.completeLength()
        assertEquals(stepOne.length.toLong(), marker)
        // Step 2 writes a continuation line: read again from the start, the parser joins it to step 1's record.
        file.appendText("  at continued.in.step.two\n10:01 next\n")
        recording = false

        val excerpt = assertNotNull(storedLogRangeTail(source, 0L, marker, 4_096))
        assertTrue("Crash in step one" in excerpt, "step 1 keeps the record it saw: $excerpt")
        assertTrue("continued.in.step.two" !in excerpt, "but as it stood then: step 2's continuation is not step 1's evidence: $excerpt")
        val judged = assertNotNull(readStepLogSlice(source, 0L, marker, 0L, 50)).rows
        assertTrue(judged.any { "Crash in step one" in it } && judged.none { "continued.in.step.two" in it }, judged.toString())
    }

    @Test
    fun aLiveJudgeSliceHasAWholeRecordHeldBehindAnOpenOne() = runBlocking<Unit> {
        // stdout's record is still open; stderr's ended inside it and is whole, though the source still holds it back.
        val file = file().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P slow \n2024-01-01T00:00:00.100000000Z stderr F step error\n")
        }
        val source = text(file, cri, recording = true)

        val rows = assertNotNull(readStepLogSlice(source, 0L, file.length(), 0L, 50)).rows
        assertTrue(rows.any { "step error" in it }, "the whole stderr record is evidence: $rows")
        assertTrue(rows.none { "slow" in it }, "the open stdout record is not yet: $rows")
        // An issue draft written while the lane still records has it too.
        val excerpt = storedLogRangeTail(source, 0L, file.length(), 4_096)
        assertTrue(excerpt?.contains("step error") == true && "slow" !in excerpt, "the issue excerpt: $excerpt")
    }

    @Test
    fun aCriRecordBelongsToTheStepItEndedInWhateverTheOtherStreamStillHasOpen() = runBlocking<Unit> {
        // Step 1: stdout opens a record, stderr writes a whole one. Its marker is taken while stdout's record is still open.
        val file = file().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P slow \n2024-01-01T00:00:00.100000000Z stderr F step one error\n")
        }
        var recording = true
        val source = TextProfileLaneLogSource(file, cri, { recording }, 1_000L) { file.lastModified() + 10L }
        val marker = source.completeLength()
        assertEquals(file.length(), marker, "the step boundary is the end of its last line, not the start of the open record")

        // Step 2: stdout's record ends.
        file.appendText("2024-01-01T00:00:01.000000000Z stdout F tail\n2024-01-01T00:00:01.100000000Z stderr F step two\n")
        recording = false
        val end = file.length()

        assertEquals(listOf("slow tail", "step two"), source.readRows(marker).rows.map { it.entry.msg }, "a read from the marker gets step 2")
        val stepOne = storedLogRangeTail(source, 0L, marker, 4_096)
        assertTrue(stepOne?.contains("step one error") == true, "the stderr record ended in step 1: $stepOne")
        assertFalse(stepOne.contains("slow"), "stdout's record ended in step 2: $stepOne")
        val stepTwo = storedLogRangeTail(source, marker, end, 4_096)
        assertTrue(stepTwo?.contains("slow tail") == true, "step 2's excerpt has the record it ended, begun before it: $stepTwo")
        assertFalse(stepTwo.contains("step one error"), stepTwo)

        val judgedOne = assertNotNull(readStepLogSlice(source, 0L, marker, 0L, 50)).rows
        assertTrue(judgedOne.any { "step one error" in it } && judgedOne.none { "slow" in it }, judgedOne.toString())
        val judgedTwo = assertNotNull(readStepLogSlice(source, marker, end, 0L, 50)).rows
        assertTrue(judgedTwo.any { "slow tail" in it } && judgedTwo.none { "step one error" in it }, judgedTwo.toString())
    }

    @Test
    fun aJudgeSliceKeepsARecordThatEndedInTheStepWhenItsGroupRunsOnPastIt() = runBlocking<Unit> {
        // stderr opens a record on line 1 that ends on line 3, after the step; stdout's record on line 2 ended inside the step.
        val inStep = "2024-01-01T00:00:00.000000000Z stderr P slow \n2024-01-01T00:00:00.100000000Z stdout F step one done\n"
        val file = file().also { it.writeText(inStep + "2024-01-01T00:00:00.200000000Z stderr F tail\n") }
        val source = text(file, cri, recording = false)

        val rows = assertNotNull(readStepLogSlice(source, 0L, inStep.length.toLong(), 0L, 50)).rows
        assertTrue(rows.any { "step one done" in it }, "the record that ended in the step is its evidence: $rows")
        assertTrue(rows.none { "slow" in it }, rows.toString())
    }

    @Test
    fun aLineLongerThanTheReadIsReadWholeAndOneLongerThanTheLargestReadIsOnlyAFragment() = runBlocking<Unit> {
        val logcat = LogFormatProfile(id = "android-logcat", name = "Logcat", engine = LogFormatEngine.LOGCAT)
        val prefix = "01-15 10:00:00.000  1 1 I Tag: "
        val long = prefix + "ready " + "x".repeat(40)
        val file = file().also { it.writeText(long + "\n" + prefix + "next\n") }
        val source = TextProfileLaneLogSource(file, logcat, { true }, 1_000L, maxRecordWindowBytes = 128L) { file.lastModified() + 10L }

        // 16 bytes hold no whole line: the read widens until the line fits instead of returning its first 16 bytes as a row.
        val whole = source.readRows(0L, maxBytes = 16)
        assertEquals("ready " + "x".repeat(40), whole.rows.first().entry.msg)
        assertTrue(whole.rows.none { it.fragment })

        val huge = prefix + "ready " + "y".repeat(400)
        file.writeText(huge + "\n" + prefix + "next\n")
        val pieces = source.readRows(0L, maxBytes = 16)
        assertTrue(pieces.rows.isNotEmpty() && pieces.rows.all { it.fragment }, pieces.toString())
        val matcher = LogRowMatcher("ready", null)
        assertTrue(pieces.rows.any { matcher.matches(it.entry) }, "a read still shows the piece")
        assertTrue(pieces.rows.none(matcher::matchesWhole), "but no check decides on it")
    }

    @Test
    fun aCsvHeaderWithAQuotedLineBreakIsRepeatedWholeForAReadFromALaterRecord() = runBlocking<Unit> {
        val file = file().also {
            it.writeText("time,level,message,\"no\nte\"\n2024-03-01T10:00:01Z,INFO,one,a\n2024-03-01T10:00:02Z,INFO,two,b\n")
        }
        val source = text(file, csv, recording = false)

        val all = source.readRows(0L)
        assertEquals(listOf("one", "two"), all.rows.map { it.entry.msg })
        assertEquals(listOf("two"), source.readRows(all.rows.first().endOffset).rows.map { it.entry.msg })
    }

    /** A log whose first chunk holds no row at all (only lines that are not rows) but moves on; the row comes in the next chunk. */
    private class GapSource(private val gapEnd: Long, private val row: LogEntry) : LaneLogSource {
        override val isAvailable = true

        override fun length() = gapEnd + 10

        override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk = when {
            fromOffset < gapEnd -> LogChunk(emptyList(), gapEnd)
            fromOffset < length() -> LogChunk(listOf(LogRow(row, length(), recordStartOffset = gapEnd)), length())
            else -> LogChunk(emptyList(), fromOffset)
        }
    }

    @Test
    fun aChunkWithoutRowsThatMovesOnDoesNotEndARead() = runBlocking<Unit> {
        val row = parseProfileLines(listOf(line(1, "after the gap")), singleLine, 1).entries.single()
        val source = GapSource(gapEnd = 4_000_000L, row = row)

        val read = LaneLogWatcher(source, { false }) { source.length() }.readSince(0L, limit = 10, tag = null, regex = null)
        assertEquals(listOf("after the gap"), read.rows.map { it.msg })
        assertEquals(source.length(), read.nextOffset)

        val slice = assertNotNull(readStepLogSlice(source, 0L, source.length(), 0L, limit = 10))
        assertEquals(1, slice.rows.size, slice.rows.toString())
        assertEquals(true, storedLogRangeTail(source, 0L, source.length(), 1_000)?.contains("after the gap"))

        val waited = LaneLogWatcher(source, { false }) { source.length() }.waitFor("after the gap", null, 0L, 0L)
        assertIs<LogWaitResult.Matched>(waited)
    }

    @Test
    fun aRawRowBeforeACsvHeaderComesOnlyToAReadThatStartsBeforeIt() {
        // Line 1 is no CSV row (a stray quote): the parser keeps it as raw text and takes line 2 as the header.
        val raw = "x\"y\n"
        val header = "time,level,message\n"
        val first = "2024-01-01T00:00:00Z,INFO,first\n"
        val file = file().also { it.writeText(raw + header + first + "2024-01-01T00:00:01Z,WARN,second\n") }
        val source = text(file, csv, recording = false)

        val all = source.readRows(0L)
        assertEquals(listOf("x\"y", "first", "second"), all.rows.map { it.entry.msg })
        assertEquals(listOf(1, 2, 3), all.rows.map { it.entry.id })
        // A later read never gets the raw row again: it was read once, before the header.
        val later = source.readRows((raw + header + first).length.toLong())
        assertEquals(listOf("second"), later.rows.map { it.entry.msg })
    }

    @Test
    fun aCsvHeaderAppendedAfterTheStepCannotReclassifyEarlierRows() {
        val raw = "x\"y\n"
        val file = file().also { it.writeText(raw) }
        val source = text(file, csv, recording = true)
        val end = file.length()
        val before = source.readStepRows(0L, end).rows
        assertEquals(listOf("x\"y"), before.map { it.entry.msg })

        file.appendText("time,level,message\n2024-01-01T00:00:00Z,INFO,first\n")
        // Warm the live header cache before reading the earlier step again.
        assertEquals(listOf("x\"y", "first"), source.readRowsIncludingHeld(0L).rows.map { it.entry.msg })
        val after = source.readStepRows(0L, end).rows
        assertEquals(before, after)
        assertTrue(after.all { it.stepOffset < end })
    }

    @Test
    fun aCsvHeaderSeenOnlyAtAHistoricalCutoffDoesNotEnterTheLiveCache() {
        val file = file().also { it.writeText("time,level") }
        val source = text(file, csv, recording = true)
        source.readStepRows(0L, file.length())

        file.appendText(",message\n2024-01-01T00:00:00Z,INFO,first\n")
        assertEquals(listOf("first"), source.readRowsIncludingHeld(0L).rows.map { it.entry.msg })
    }

    @Test
    fun aCsvHeaderAfterALongPreambleIsFoundAndOneNoReaderCanFindMakesEveryCheckAnError() = runBlocking<Unit> {
        val header = "time,level,message\n"
        val row = "2024-01-01T00:00:00Z,INFO,boom\n"
        // 200 KiB of blank lines before the header: past the old 64 KiB probe, inside the 1 MiB every reader uses.
        val near = file().also { it.writeText("\n".repeat(200 * 1024) + header + row) }
        val nearSource = text(near, csv, recording = false)
        assertEquals(listOf("boom"), nearSource.readRows(0L).rows.map { it.entry.msg })
        val found = LaneLogWatcher(nearSource, { false }) { near.length() }.ensureAbsent("boom", null, 0L, 0L)
        assertIs<LogAbsentResult.Found>(found)

        // Past 1 MiB nobody can tell where the rows start: a check is an error, never an absence pass on rows nobody read.
        val far = file().also { it.writeText("\n".repeat((1 shl 20) + 1) + header + row) }
        val farSource = text(far, csv, recording = false)
        assertEquals(UNREADABLE_CSV_HEADER_REASON, assertFailsWith<IllegalStateException> { farSource.readRows(0L) }.message)
        val watcher = LaneLogWatcher(farSource, { false }) { far.length() }
        assertEquals(UNREADABLE_CSV_HEADER_REASON, assertFailsWith<IllegalStateException> { watcher.ensureAbsent("boom", null, 0L, 0L) }.message)
        // Evidence that only adds to something (an issue's excerpt, a comparison's log slice) is left out, never blocks what it is part of.
        assertNull(com.indagium.testing.run.storedLogRangeTail(farSource, 0L, far.length(), 4_096))
        assertNull(com.indagium.testing.run.readStepLogSlice(farSource, 0L, far.length(), 0L, 10))
    }

    @Test
    fun aReadThatStartsInsideALineReturnsTheRestOfItAsAFragment() {
        val logcat = LogFormatProfile(id = "android-logcat", name = "Logcat", engine = LogFormatEngine.LOGCAT)
        val prefix = "01-15 10:00:00.000  1 1 I Tag: "
        val file = file().also { it.writeText(prefix + "ready now\n" + prefix + "next\n") }
        val source = TextProfileLaneLogSource(file, logcat, { false }, 1_000L) { file.lastModified() + 10L }

        val rest = source.readRows(prefix.length + 2L)
        assertEquals(listOf(true, false), rest.rows.map { it.fragment })
        assertTrue(rest.rows.none { LogRowMatcher("ady now", null).matchesWhole(it) }, "the rest of a line never decides a check")
        assertEquals(listOf(false, false), source.readRows(0L).rows.map { it.fragment })
    }

    @Test
    fun aWholeCriStderrRowBesideAnOpenStdoutFragmentIsSettled() {
        val file = file().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P first half \n2024-01-01T00:00:00.100000000Z stderr F boom\n")
        }
        val held = text(file, cri, recording = true).readRowsIncludingHeld(0L)

        assertEquals(listOf("first half ", "boom"), held.rows.map { it.entry.msg })
        assertEquals(listOf(false, true), held.rows.map { it.settled })
    }

    @Test
    fun aStepsExcerptKeepsARecordThatEndedInItWhenAnotherStreamsRecordRunsOnIntoTheNextStep() {
        // Step 1 ends after line 2: stdout's record ended in it, stderr's (opened on line 1) ends only in step 2, on line 3.
        val stepOne = "2024-01-01T00:00:00.000000000Z stderr P slow \n2024-01-01T00:00:00.100000000Z stdout F step one done\n"
        val file = file().also { it.writeText(stepOne + "2024-01-01T00:00:00.200000000Z stderr F tail\n") }
        val source = text(file, cri, recording = false)

        val excerpt = storedLogRangeTail(source, 0L, stepOne.length.toLong(), 4_096)
        assertTrue(excerpt?.contains("step one done") == true, "the record that ended in step 1 is its evidence: $excerpt")
        assertFalse(excerpt.contains("slow tail"), "the record that ended in step 2 is not: $excerpt")
    }
}
