package com.indagium

import com.indagium.capture.DltRecordScanner
import com.indagium.capture.StreamCutSupport
import com.indagium.utils.dltTcpStorageHeader
import com.indagium.utils.parseDltContent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("MagicNumber")
class DltRecordScannerTest {
    @get:Rule val files = TemporaryFolder()

    private val base = Instant.ofEpochSecond(1_700_000_000L, 250_000_000L)

    @Test
    fun everyFrameBecomesARecordWithItsByteRangeAndReceiveTime() {
        val first = stored(0, "one")
        val second = stored(1_500, "two, a bit longer")
        val third = stored(61_001, "three")
        val file = write(first, second, third)

        val index = DltRecordScanner.scan(file)

        assertEquals(3, index.size)
        assertEquals(0L, index.record(0).byteStart)
        assertEquals(first.size.toLong(), index.record(0).byteEnd)
        assertEquals(first.size.toLong(), index.record(1).byteStart)
        assertEquals((first.size + second.size).toLong(), index.record(1).byteEnd)
        assertEquals((first.size + second.size).toLong(), index.record(2).byteStart)
        assertEquals(file.length(), index.record(2).byteEnd)
        assertEquals(file.length(), index.indexedBytes)
        assertEquals(base.toEpochMilli(), index.record(0).receivedEpochMs)
        assertEquals(base.toEpochMilli() + 1_500, index.record(1).receivedEpochMs)
        assertEquals(base.toEpochMilli() + 61_001, index.record(2).receivedEpochMs)
        assertNull(index.record(0).firstLine)
        assertEquals(0L, index.headerBytes)
        assertEquals(StreamCutSupport.PARTIAL, index.cutSupport)
        assertTrue(index.ascending)
        assertNull(index.recordIndexForLine(1))
    }

    /** The snapshot popover's effect is cancelled by interrupting its read. Any other exception would end the whole composition. */
    @Test
    fun anInterruptedClockScanIsACancellationAndTheNextOneGoesOnWhereTheLastEnded() {
        val first = stored(0, "one")
        val file = write(first, stored(1_500, "two"))
        val started = base.toEpochMilli()
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<InterruptedException> { DltRecordScanner.ClockScan().read(file, file.length(), started) }
        } finally {
            Thread.interrupted()
        }

        val scan = DltRecordScanner.ClockScan()
        val oneFrame = scan.read(file, first.size.toLong(), started)
        assertEquals(0L, oneFrame.offset(started, firstOutputEpochMs = null))
        val both = scan.read(file, file.length(), started - 3_600_000L)
        assertEquals(0L, both.offset(started + 1_500, firstOutputEpochMs = null))
        scan.read(file, first.size.toLong(), started)
        val resumed = scan.read(file, file.length(), started)
        assertNull(resumed.offset(started - 60_000, firstOutputEpochMs = null), "the second frame is read from the middle of the file")
    }

    @Test
    fun anEmptyFileHasNoRecords() {
        val index = DltRecordScanner.scan(write())
        assertEquals(0, index.size)
        assertEquals(0L, index.indexedBytes)
    }

    @Test
    fun garbageBetweenFramesIsSkippedAndTheNextFrameIsFound() {
        val first = stored(0, "first")
        val second = stored(10, "second")
        // Includes a near-miss of the magic so the byte-by-byte hunt has to resume correctly.
        val garbage = byteArrayOf(1, 2, 3, 'D'.code.toByte(), 'L'.code.toByte(), 'T'.code.toByte(), 9, 8)
        val index = DltRecordScanner.scan(write(first, garbage, second))

        assertEquals(2, index.size)
        assertEquals((first.size + garbage.size).toLong(), index.record(1).byteStart)
        assertEquals((first.size + garbage.size + second.size).toLong(), index.indexedBytes)
    }

    @Test
    fun leadingGarbageIsSkipped() {
        val frame = stored(0, "after junk")
        val index = DltRecordScanner.scan(write(byteArrayOf(5, 5, 5, 5, 5), frame))
        assertEquals(1, index.size)
        assertEquals(5L, index.record(0).byteStart)
    }

    @Test
    fun aFrameWithAnInvalidVersionIsSkipped() {
        val first = stored(0, "first")
        val second = stored(10, "second")
        // A storage header followed by a version 2 standard header and some filler: no record, no resync inside it.
        val invalid = dltTcpStorageHeader(base, "ECU1") + byteArrayOf(0x40, 1, 0, 20) + ByteArray(8) { 7 }
        val index = DltRecordScanner.scan(write(first, invalid, second))

        assertEquals(2, index.size)
        assertEquals((first.size + invalid.size).toLong(), index.record(1).byteStart)
        assertEquals(second.size.toLong() + first.size + invalid.size, index.indexedBytes)
    }

    @Test
    fun aTrailingPartialFrameIsNotARecord() {
        val first = stored(0, "first")
        val second = stored(10, "second")
        val third = stored(20, "third, never finished")
        for (keep in listOf(1, 3, 4, 16, 19, 20, 24, third.size - 1)) {
            val file = write(first, second, third.copyOf(keep))
            val index = DltRecordScanner.scan(file)
            assertEquals(2, index.size, "partial tail of $keep bytes")
            assertEquals((first.size + second.size).toLong(), index.indexedBytes, "partial tail of $keep bytes")
        }
    }

    @Test
    fun theLimitIsALengthSnapshotOfAGrowingFile() {
        val first = stored(0, "first")
        val second = stored(10, "second")
        val third = stored(20, "third")
        val file = write(first, second, third)

        val atBoundary = DltRecordScanner.scan(file, (first.size + second.size).toLong())
        assertEquals(2, atBoundary.size)
        assertEquals((first.size + second.size).toLong(), atBoundary.indexedBytes)

        val insideThird = DltRecordScanner.scan(file, file.length() - 1)
        assertEquals(2, insideThird.size)
        assertEquals((first.size + second.size).toLong(), insideThird.indexedBytes)

        assertEquals(0, DltRecordScanner.scan(file, 0).size)
        assertEquals(0, DltRecordScanner.scan(file, first.size - 1L).size)
        // A limit beyond the file is the file.
        assertEquals(3, DltRecordScanner.scan(file, file.length() + 1_000).size)
    }

    @Test
    fun aGrowingFileIndexesMoreOnTheNextScan() {
        val first = stored(0, "first")
        val second = stored(10, "second")
        val file = write(first)
        assertEquals(1, DltRecordScanner.scan(file).size)
        file.appendBytes(second.copyOf(10))
        assertEquals(1, DltRecordScanner.scan(file).size)
        file.appendBytes(second.copyOfRange(10, second.size))
        assertEquals(2, DltRecordScanner.scan(file).size)
    }

    @Test
    fun timesOutOfOrderMakeTheIndexNonAscending() {
        val index = DltRecordScanner.scan(write(stored(5_000, "late"), stored(1_000, "early")))
        assertFalse(index.ascending)
        assertEquals(base.toEpochMilli() + 5_000, index.record(0).receivedEpochMs)
        assertEquals(base.toEpochMilli() + 1_000, index.record(1).receivedEpochMs)
    }

    @Test
    fun recordsMatchTheNonRawRowsTheParserProduces() {
        val frames = (0 until 12).map { stored(it * 100L, "message $it") }
        val invalid = dltTcpStorageHeader(base, "ECU1") + byteArrayOf(0x40, 1, 0, 20) + ByteArray(8) { 7 }
        val garbage = byteArrayOf(9, 9, 9, 'D'.code.toByte(), 'L'.code.toByte(), 'T'.code.toByte(), 3)
        val file = write(
            frames[0], frames[1], garbage, frames[2], frames[3], invalid, frames[4], frames[5],
            frames[6], garbage, frames[7], frames[8], frames[9], invalid, frames[10], frames[11],
            stored(2_000, "cut off").copyOf(30),
        )

        val index = DltRecordScanner.scan(file)
        val rows = file.inputStream().use { parseDltContent(it).entries }

        assertEquals(12, index.size)
        assertEquals(rows.count { it.tag != "RAW" }, index.size)
        assertTrue(rows.any { it.tag == "RAW" })
    }

    @Test
    fun frameBytesAreNeverSplitAcrossTheReadBuffer() {
        // More than a few read buffers of frames, so frames straddle every refill.
        val frames = (0 until 4_000).map { stored(it.toLong(), "message $it ".repeat(12)) }
        val file = writeAll(frames)
        val index = DltRecordScanner.scan(file)

        assertEquals(frames.size, index.size)
        var expectedStart = 0L
        for (i in frames.indices) {
            assertEquals(expectedStart, index.record(i).byteStart, "record $i")
            expectedStart += frames[i].size
            assertEquals(expectedStart, index.record(i).byteEnd, "record $i")
        }
        assertEquals(file.length(), index.indexedBytes)
    }

    @Test
    fun aMaximumSizeFrameIsOneRecord() {
        val big = stored(0, "x".repeat(60_000))
        val small = stored(1, "after")
        val index = DltRecordScanner.scan(write(small, big, small))
        assertEquals(3, index.size)
        assertEquals(big.size.toLong(), index.record(1).byteEnd - index.record(1).byteStart)
    }

    private fun stored(offsetMs: Long, message: String): ByteArray =
        dltTcpStorageHeader(base.plusMillis(offsetMs), "ECU1") + dltTestFrame(message)

    private fun write(vararg parts: ByteArray): File = writeAll(parts.toList())

    private fun writeAll(parts: List<ByteArray>): File =
        files.newFile().apply { outputStream().use { out -> parts.forEach { out.write(it) } } }
}
