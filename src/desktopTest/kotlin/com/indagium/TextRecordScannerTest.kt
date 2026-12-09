package com.indagium

import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.ScriptLogReceiptWriter
import com.indagium.capture.StreamCutSupport
import com.indagium.capture.StreamRecordIndex
import com.indagium.capture.TextRecordScanner
import com.indagium.capture.streamCutSupport
import com.indagium.capture.streamHeaderLines
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.ui.streamRecordingCutSupport
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("MagicNumber")
class TextRecordScannerTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun everyLfLineIsOneRecord() {
        val text = "a\nbb\nccc\n"
        val index = scan(text)
        assertEquals(listOf("a\n", "bb\n", "ccc\n"), slices(index, text))
        assertEquals(listOf(0L to 2L, 2L to 5L, 5L to 9L), ranges(index))
        assertEquals(listOf(1L, 2L, 3L), (0 until index.size).map { index.record(it).firstLine })
        assertEquals(text.length.toLong(), index.indexedBytes)
        assertEquals(0L, index.headerBytes)
        assertTrue(index.ascending)
    }

    @Test
    fun crlfIsOneTerminator() {
        val text = "a\r\nb\r\n"
        val index = scan(text, includeUnterminated = false)
        assertEquals(listOf("a\r\n", "b\r\n"), slices(index, text))
        assertEquals(listOf(0L to 3L, 3L to 6L), ranges(index))
    }

    @Test
    fun aLoneCrEndsALineAndATrailingCrWaitsForAPossibleLf() {
        val text = "a\rb\rc\r"
        val live = scan(text, includeUnterminated = false)
        // The last CR may still be followed by an LF, so that line is not complete yet.
        assertEquals(listOf("a\r", "b\r"), slices(live, text))
        assertEquals(4L, live.indexedBytes)
        val stopped = scan(text, includeUnterminated = true)
        assertEquals(listOf("a\r", "b\r", "c\r"), slices(stopped, text))
        assertEquals(6L, stopped.indexedBytes)
    }

    @Test
    fun mixedTerminatorsNumberLinesLikeTheReceiptWriter() {
        val lines = listOf("alpha\r\n", "beta\r", "gamma\n", "delta\n", "\r\n", "epsilon\r", "\r\n", "zeta\n")
        // One read per line: the line a record starts on is the line its read's time was recorded for.
        val (file, timing) = withTiming(lines.mapIndexed { i, line -> line to (i + 1) * 100L })
        val index = TextRecordScanner.scan(file, timing, 0, includeUnterminatedLastLine = false)

        assertEquals(lines, slices(index, file.readText()))
        assertEquals(lines.indices.map { (it + 1) * 100L }, (0 until index.size).map { index.record(it).receivedEpochMs })
        assertEquals((1L..lines.size).toList(), (0 until index.size).map { index.record(it).firstLine })
    }

    @Test
    fun aCrlfSplitAcrossReadsStartsNoExtraLine() {
        val (file, timing) = withTiming(listOf("a\r" to 100L, "\nb\n" to 200L))
        val index = TextRecordScanner.scan(file, timing, 0, includeUnterminatedLastLine = false)
        assertEquals(listOf("a\r\n", "b\n"), slices(index, file.readText()))
        assertEquals(listOf(100L, 200L), (0 until index.size).map { index.record(it).receivedEpochMs })
    }

    @Test
    fun aCrlfSplitAtTheInternalReadBoundaryStaysWhole() {
        // The CR is the last byte of the scanner's first read and the LF the first of its second.
        val chunk = 256 * 1024
        val head = "x".repeat(chunk - 1)
        val text = head + "\r\n" + "y\n"
        val index = scan(text, includeUnterminated = false)
        assertEquals(listOf((chunk + 1).toLong(), (chunk + 3).toLong()), (0 until index.size).map { index.record(it).byteEnd })
        assertEquals(listOf(0L, (chunk + 1).toLong()), (0 until index.size).map { index.record(it).byteStart })
    }

    @Test
    fun emptyLinesAreRecords() {
        val text = "a\n\n\nb\n"
        val index = scan(text)
        assertEquals(listOf("a\n", "\n", "\n", "b\n"), slices(index, text))
        assertEquals(2L to 3L, ranges(index)[1])
    }

    @Test
    fun anEmptyFileHasNoRecords() {
        val index = scan("")
        assertEquals(0, index.size)
        assertEquals(0L, index.indexedBytes)
        assertEquals(0L, index.headerBytes)
    }

    @Test
    fun aCsvHeaderIsKeptOutOfTheRecordsAndCopiedBeforeEveryCut() {
        val csv = LogFormatProfile(id = "csv", name = "csv", engine = LogFormatEngine.CSV)
        val text = "h1,h2\r\n1,2\n3,4\r\n"
        assertEquals(1, streamHeaderLines(csv, files.newFile().apply { writeText(text) }))
        val index = scan(text, headerLines = 1)

        assertEquals(7L, index.headerBytes)
        assertEquals(listOf("1,2\n", "3,4\r\n"), slices(index, text))
        assertEquals(listOf(2L, 3L), (0 until index.size).map { index.record(it).firstLine })
        // The header followed by every record in order is the file again.
        val bytes = text.toByteArray()
        val rebuilt = bytes.copyOfRange(0, index.headerBytes.toInt()) +
            (0 until index.size).fold(ByteArray(0)) { acc, i -> acc + bytes.copyOfRange(index.record(i).byteStart.toInt(), index.record(i).byteEnd.toInt()) }
        assertEquals(text, rebuilt.decodeToString())
    }

    @Test
    fun aHeaderOnlyFileIndexesTheHeaderAlone() {
        val index = scan("h1,h2\n", headerLines = 1)
        assertEquals(0, index.size)
        assertEquals(6L, index.headerBytes)
        assertEquals(6L, index.indexedBytes)
    }

    @Test
    fun aHeaderThatIsNotCompleteWithinTheLimitGivesAnEmptyIndex() {
        val text = "h1,h2\n1,2\n"
        val cut = scan(text, headerLines = 1, limit = 3)
        assertEquals(0, cut.size)
        assertEquals(0L, cut.headerBytes)
        assertEquals(0L, cut.indexedBytes)
        // An unterminated header line counts only once the capture has stopped.
        assertEquals(0L, scan("h1,h2", headerLines = 1, includeUnterminated = false).headerBytes)
        assertEquals(5L, scan("h1,h2", headerLines = 1, includeUnterminated = true).headerBytes)
    }

    @Test
    fun onlyACsvWithAHeaderHasHeaderLines() {
        val file = files.newFile().apply { writeText("h1,h2\n1,2\n") }
        assertEquals(0, streamHeaderLines(profile(LogFormatEngine.CSV).copy(hasHeader = false), file))
        assertEquals(0, streamHeaderLines(profile(LogFormatEngine.PLAIN_TEXT), file))
        assertEquals(0, streamHeaderLines(profile(LogFormatEngine.LOGCAT), file))
        assertEquals(1, streamHeaderLines(profile(LogFormatEngine.CSV), file))
    }

    @Test
    fun aCsvHeaderAfterBlankLinesOrWithAQuotedLineBreakIsEveryLineThroughItsEnd() {
        val csv = profile(LogFormatEngine.CSV)
        val blankFirst = "\n\nh1,h2\n1,2\n"
        val multiLine = "h1,\"two\nline\"\n1,2\n3,4\n"

        assertEquals(3, streamHeaderLines(csv, files.newFile().apply { writeText(blankFirst) }))
        val lines = requireNotNull(streamHeaderLines(csv, files.newFile().apply { writeText(multiLine) }))
        assertEquals(2, lines)
        val index = scan(multiLine, headerLines = lines)
        assertEquals("h1,\"two\nline\"\n".length.toLong(), index.headerBytes)
        assertEquals(listOf("1,2\n", "3,4\n"), slices(index, multiLine))
        assertEquals(2, index.headerLines)
        // While the quoted header is still open there is no header yet: the parser reads the lines so far without one too.
        val open = "h1,\"two\n"
        assertEquals(0, streamHeaderLines(csv, files.newFile().apply { writeText(open) }, includeUnterminatedLastLine = false))
    }

    @Test
    fun parsedRowStartsMakeMultiLineRecords() {
        val text = "L1\n  c1\n  c2\nL2\nL3\n  c3\n"
        val index = scan(text, starts = longArrayOf(1, 4, 5))
        assertEquals(listOf("L1\n  c1\n  c2\n", "L2\n", "L3\n  c3\n"), slices(index, text))
        assertEquals(listOf(1L, 4L, 5L), (0 until index.size).map { index.record(it).firstLine })
        assertEquals(0, index.recordIndexForLine(1))
        assertEquals(0, index.recordIndexForLine(3))
        assertEquals(1, index.recordIndexForLine(4))
        assertEquals(2, index.recordIndexForLine(5))
        assertEquals(2, index.recordIndexForLine(6))
        assertNull(index.recordIndexForLine(7))
        assertNull(index.recordIndexForLine(0))
    }

    @Test
    fun linesBeforeTheFirstStartBelongToNoRecord() {
        val text = "pre\nL2\n  c\nL4\n"
        val index = scan(text, starts = longArrayOf(2, 4))
        assertEquals(listOf("L2\n  c\n", "L4\n"), slices(index, text))
        assertEquals(4L, index.record(0).byteStart)
        assertNull(index.recordIndexForLine(1))
        assertEquals(0, index.recordIndexForLine(2))
    }

    @Test
    fun startsInsideTheHeaderAndDuplicatesAreIgnored() {
        val text = "h\nx\ny\nL4\nL5\n"
        val index = scan(text, headerLines = 1, starts = longArrayOf(1, 1, 4, 4, 5))
        assertEquals(2L, index.headerBytes)
        // Lines 2 and 3 sit between the header and the first start: no record.
        assertEquals(listOf("L4\n", "L5\n"), slices(index, text))
        assertEquals(listOf(4L, 5L), (0 until index.size).map { index.record(it).firstLine })
    }

    @Test
    fun anUnterminatedLastLineJoinsARecordOnlyWhenTheCaptureStopped() {
        assertEquals(listOf("a\n"), slices(scan("a\nb", includeUnterminated = false), "a\nb"))
        assertEquals(2L, scan("a\nb", includeUnterminated = false).indexedBytes)
        assertEquals(listOf("a\n", "b"), slices(scan("a\nb", includeUnterminated = true), "a\nb"))
        assertEquals(3L, scan("a\nb", includeUnterminated = true).indexedBytes)

        val multi = "L1\n c\nL2\n d"
        assertEquals(listOf("L1\n c\n", "L2\n"), slices(scan(multi, starts = longArrayOf(1, 3), includeUnterminated = false), multi))
        assertEquals(listOf("L1\n c\n", "L2\n d"), slices(scan(multi, starts = longArrayOf(1, 3), includeUnterminated = true), multi))
    }

    @Test
    fun theLimitCutsAtTheLastCompleteLine() {
        val text = "aaa\nbbb\nccc\n"
        val live = scan(text, limit = 6, includeUnterminated = false)
        assertEquals(listOf("aaa\n"), slices(live, text))
        assertEquals(4L, live.indexedBytes)
        // A line cut by the limit in the middle of the file is incomplete even for a stopped capture.
        val stopped = scan(text, limit = 6, includeUnterminated = true)
        assertEquals(listOf(0L to 4L), ranges(stopped))
        assertEquals(listOf(0L to 4L, 4L to 6L), ranges(scan("aaa\nbb", includeUnterminated = true)))
        // A limit past the end of the file is the file.
        assertEquals(3, scan(text, limit = 1_000).size)
    }

    @Test
    fun timesComeFromTheReceiptFileByFirstLine() {
        val (file, timing) = withTiming(listOf("one\ntwo\nthr" to 100L, "ee\nfour\n" to 200L, "five\n" to 300L))
        val perLine = TextRecordScanner.scan(file, timing, 7, includeUnterminatedLastLine = false)
        assertEquals(listOf(100L, 100L, 100L, 200L, 300L), (0 until perLine.size).map { perLine.record(it).receivedEpochMs })

        // A multi-line record takes the time of its first line.
        val multi = TextRecordScanner.scan(file, timing, 7, recordStartLines = longArrayOf(2, 4), includeUnterminatedLastLine = false)
        assertEquals(listOf(100L, 200L), (0 until multi.size).map { multi.record(it).receivedEpochMs })
    }

    @Test
    fun withoutAReceiptFileEveryRecordTakesTheFallbackTime() {
        val index = scan("a\nb\nc\n", fallback = 777)
        assertEquals(listOf(777L, 777L, 777L), (0 until index.size).map { index.record(it).receivedEpochMs })
        assertTrue(index.ascending)
    }

    @Test
    fun linesBeyondTheReceiptFileTakeThePreviousRecordsTimeNotTheFallback() {
        val (_, timing) = withTiming(listOf("a\nb\n" to 900L))
        val file = files.newFile().apply { writeText("a\nb\nc\nd\n") }
        val index = TextRecordScanner.scan(file, timing, 100, includeUnterminatedLastLine = false)
        assertEquals(listOf(900L, 900L, 900L, 900L), (0 until index.size).map { index.record(it).receivedEpochMs })
    }

    @Test
    fun lastRecordAtOrBeforeAndRangesWorkOnTheScannedTimes() {
        val (file, timing) = withTiming(listOf("one\ntwo\nthr" to 100L, "ee\nfour\n" to 200L, "five\n" to 300L))
        val index = TextRecordScanner.scan(file, timing, 7, includeUnterminatedLastLine = false)
        assertNull(index.lastRecordAtOrBefore(99))
        assertEquals(2, index.lastRecordAtOrBefore(100))
        assertEquals(2, index.lastRecordAtOrBefore(150))
        assertEquals(3, index.lastRecordAtOrBefore(200))
        assertEquals(4, index.lastRecordAtOrBefore(999))
        assertEquals(2, index.recordIndexForLine(3))
        assertEquals(4, index.recordIndexForLine(5))
        assertNull(index.recordIndexForLine(6))
    }

    @Test
    fun recordsAndTheHeaderReproduceTheSourceByteForByte() {
        val text = "id,msg\r\n1,\"multi\r\nline\"\r\n2,x\n3,y\r4,z\r\n"
        val index = scan(text, headerLines = 1)
        val bytes = text.toByteArray()
        val covered = bytes.copyOfRange(0, index.headerBytes.toInt()) +
            (0 until index.size).fold(ByteArray(0)) { acc, i ->
                val record = index.record(i)
                acc + bytes.copyOfRange(record.byteStart.toInt(), record.byteEnd.toInt())
            }
        assertEquals(text, covered.decodeToString())
        assertEquals(bytes.size.toLong(), index.indexedBytes)
    }

    @Test
    fun cutSupportIsAllOnlyForMetadataJsonAndRootArrays() {
        val none = files.newFile().apply { writeText("") }
        assertEquals(StreamCutSupport.ALL_ONLY, streamCutSupport(profile(LogFormatEngine.METADATA_JSON), none))

        val array = files.newFile().apply { writeText(" \r\n\t [{\"a\":1},{\"a\":2}]") }
        assertEquals(StreamCutSupport.ALL_ONLY, streamCutSupport(profile(LogFormatEngine.JSON_LINES), array))
        val bomArray = files.newFile().apply { writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "\n[1]".toByteArray()) }
        assertEquals(StreamCutSupport.ALL_ONLY, streamCutSupport(profile(LogFormatEngine.JSON_LINES), bomArray))

        val lines = files.newFile().apply { writeText("{\"a\":1}\n{\"a\":2}\n") }
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.JSON_LINES), lines))
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.JSON_LINES), none))
        val whitespaceOnly = files.newFile().apply { writeText("   \n\n") }
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.JSON_LINES), whitespaceOnly))
        // A bracket past the first non-whitespace byte does not make a root array.
        val bracketLater = files.newFile().apply { writeText("{\"list\":[1,2]}\n") }
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.JSON_LINES), bracketLater))
    }

    @Test
    fun csvAndDltAreAlwaysCuttable() {
        val file = files.newFile().apply { writeText("[not json]") }
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.CSV), file))
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.DLT), file))
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.PLAIN_TEXT), file))
        assertEquals(StreamCutSupport.PARTIAL, streamCutSupport(profile(LogFormatEngine.LOGCAT), file))
    }

    @Test
    fun theScannerPassesTheCutSupportThrough() {
        val index = scan("a\n", cutSupport = StreamCutSupport.ALL_ONLY)
        assertEquals(StreamCutSupport.ALL_ONLY, index.cutSupport)
    }

    private fun profile(engine: LogFormatEngine) = LogFormatProfile(id = "p", name = "p", engine = engine)

    @Test
    fun linesAfterTheLastRecordLineBelongToNoRecord() {
        val text = "one\ntwo\nthree\nfour\n"
        val bounded = scan(text, starts = longArrayOf(1, 2, 3), lastRecordLine = 3L)
        assertEquals(listOf("one\n", "two\n", "three\n"), slices(bounded, text))
        assertEquals("one\ntwo\nthree\n".length.toLong(), bounded.indexedBytes)
        // Without the bound the last record runs to the end of the file, as before.
        assertEquals(listOf("one\n", "two\n", "three\nfour\n"), slices(scan(text, starts = longArrayOf(1, 2, 3)), text))
    }

    @Test
    fun theLastRecordLineKeepsAMultiLineRecordWholeAndDropsWhatFollowsIt() {
        val text = "r1\nr2 a\nr2 b\nr3\n\"half\n"
        val index = scan(text, starts = longArrayOf(1, 2, 4), lastRecordLine = 4L)
        assertEquals(listOf("r1\n", "r2 a\nr2 b\n", "r3\n"), slices(index, text))
        assertEquals("r1\nr2 a\nr2 b\nr3\n".length.toLong(), index.indexedBytes)
        // The record that spans lines 2..3 is cut at line 3 when that is the last line the rows cover.
        val shorter = scan(text, starts = longArrayOf(1, 2, 4), lastRecordLine = 3L)
        assertEquals(listOf("r1\n", "r2 a\nr2 b\n"), slices(shorter, text))
    }

    private fun scan(
        text: String,
        headerLines: Int = 0,
        starts: LongArray? = null,
        includeUnterminated: Boolean = true,
        fallback: Long = 1_000L,
        limit: Long? = null,
        cutSupport: StreamCutSupport = StreamCutSupport.PARTIAL,
        lastRecordLine: Long? = null,
    ): StreamRecordIndex {
        val file = files.newFile().apply { writeBytes(text.toByteArray()) }
        return TextRecordScanner.scan(
            file = file,
            timing = null,
            fallbackEpochMs = fallback,
            headerLines = headerLines,
            recordStartLines = starts,
            includeUnterminatedLastLine = includeUnterminated,
            cutSupport = cutSupport,
            limitBytes = limit ?: file.length(),
            lastRecordLine = lastRecordLine,
        )
    }

    private fun slices(index: StreamRecordIndex, text: String): List<String> {
        val bytes = text.toByteArray()
        return (0 until index.size).map {
            bytes.copyOfRange(index.record(it).byteStart.toInt(), index.record(it).byteEnd.toInt()).decodeToString()
        }
    }

    private fun ranges(index: StreamRecordIndex): List<Pair<Long, Long>> =
        (0 until index.size).map { index.record(it).byteStart to index.record(it).byteEnd }

    /** Writes the reads to a log file and its `.line-timing` file with the production writer. */
    private fun withTiming(reads: List<Pair<String, Long>>): Pair<File, ScriptLogReceiptTiming> {
        val directory = files.newFolder()
        val file = File(directory, "log.txt")
        file.writeBytes(reads.fold(ByteArray(0)) { acc, (text, _) -> acc + text.toByteArray() })
        val timingFile = ScriptLogReceiptTiming.fileFor(file)
        ScriptLogReceiptWriter(timingFile).use { writer ->
            for ((text, at) in reads) {
                val bytes = text.toByteArray()
                writer.record(bytes, bytes.size, at)
            }
        }
        return file to assertNotNull(ScriptLogReceiptTiming.read(timingFile))
    }

    @Test
    fun rowsKeptAsRawTextBeforeTheCsvHeaderAreHeaderLinesAndAFileWithoutAHeaderHasNone() {
        val csv = profile(LogFormatEngine.CSV)
        // Line 1 is no CSV row (a stray quote): the parser keeps it as raw text and takes line 2 as the header.
        assertEquals(2, streamHeaderLines(csv, files.newFile().apply { writeText("x\"y\nh1,h2\n1,2\n") }))
        // A finished file whose header never closes has none: its lines are rows (kept as raw text), which a cut can select.
        assertEquals(0, streamHeaderLines(csv, files.newFile().apply { writeText("h1,\"open\n1,2\n") }))
    }

    @Test
    fun aCsvWithNoHeaderInTheBytesTheScanReadsIsSavedWhole() {
        val csv = profile(LogFormatEngine.CSV)
        val noHeader = files.newFile().apply { writeText("x\"y\n".repeat(300_000)) }

        assertNull(streamHeaderLines(csv, noHeader), "where the header ends cannot be told")
        assertEquals(StreamCutSupport.ALL_ONLY, streamRecordingCutSupport(csv, noHeader))
        assertEquals(StreamCutSupport.PARTIAL, streamRecordingCutSupport(csv, files.newFile().apply { writeText("h1,h2\n1,2\n") }))
    }
}
