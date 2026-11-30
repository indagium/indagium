package com.indagium

import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.ScriptLogReceiptWriter
import com.indagium.capture.writeLineTiming
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ScriptLogReceiptTimingTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun eachLineTakesTheTimeOfTheReadThatStartedIt() {
        val timing = record(
            "one\ntwo\nthr" to 100L,
            "ee\nfour\r" to 200L,
            "\nfive\r\n" to 300L,
            "\r\nseven" to 400L,
        )
        assertEquals(100L, timing.epochMillis(1))
        assertEquals(100L, timing.epochMillis(2))
        // Line 3 began in the first read; its end arrived later.
        assertEquals(100L, timing.epochMillis(3))
        assertEquals(200L, timing.epochMillis(4))
        // The LF that completes a CRLF split across reads starts no line.
        assertEquals(300L, timing.epochMillis(5))
        assertEquals(400L, timing.epochMillis(6))
        assertEquals(400L, timing.epochMillis(7))
        assertNull(timing.epochMillis(8))
        assertNull(timing.epochMillis(0))
    }

    @Test
    fun aClockStepBackKeepsTimesNonDecreasing() {
        val timing = record("a\n" to 500L, "b\n" to 450L)
        assertEquals(500L, timing.epochMillis(1))
        assertEquals(500L, timing.epochMillis(2))
    }

    @Test
    fun aTruncatedFileIsRejected() {
        val file = files.newFile("log.txt.line-timing").apply { writeBytes(ByteArray(12)) }
        assertNull(ScriptLogReceiptTiming.read(file))
    }

    @Test
    fun aHalfWrittenTailIsRejectedUnlessPartialTailsAreAllowed() {
        val timing = record("one\n" to 100L, "two\n" to 200L)
        assertEquals(200L, timing.epochMillis(2))
        val file = ScriptLogReceiptTiming.fileFor(File(files.root, "log.txt"))
        file.appendBytes(ByteArray(7) { 9 })

        assertNull(ScriptLogReceiptTiming.read(file))
        val partial = assertNotNull(ScriptLogReceiptTiming.read(file, allowPartialTail = true))
        assertEquals(100L, partial.epochMillis(1))
        assertEquals(200L, partial.epochMillis(2))
        assertNull(partial.epochMillis(3))

        // A tail of 15 bytes is still no event, and a file without one complete event is empty.
        file.appendBytes(ByteArray(8) { 9 })
        assertEquals(200L, assertNotNull(ScriptLogReceiptTiming.read(file, allowPartialTail = true)).epochMillis(2))
        val short = files.newFile("short.line-timing").apply { writeBytes(ByteArray(15)) }
        assertNull(ScriptLogReceiptTiming.read(short, allowPartialTail = true))
        assertNull(ScriptLogReceiptTiming.read(files.newFile("empty.line-timing"), allowPartialTail = true))
    }

    @Test
    fun aWholeFileStillReadsTheSameWithPartialTailsAllowed() {
        record("a\n" to 10L, "b\n" to 20L)
        val file = ScriptLogReceiptTiming.fileFor(File(files.root, "log.txt"))
        val strict = assertNotNull(ScriptLogReceiptTiming.read(file))
        val lenient = assertNotNull(ScriptLogReceiptTiming.read(file, allowPartialTail = true))
        for (line in 1L..3L) assertEquals(strict.epochMillis(line), lenient.epochMillis(line))
    }

    @Test
    fun theWriterPutsEveryEventOnDiskBeforeItIsClosed() {
        val file = ScriptLogReceiptTiming.fileFor(File(files.root, "log.txt"))
        ScriptLogReceiptWriter(file).use { writer ->
            val first = "one\n".toByteArray()
            writer.record(first, first.size, 100L)
            assertEquals(16L, file.length())
            assertEquals(100L, assertNotNull(ScriptLogReceiptTiming.read(file)).epochMillis(1))
            val second = "two\n".toByteArray()
            writer.record(second, second.size, 200L)
            assertEquals(32L, file.length())
        }
    }

    @Test
    fun writeLineTimingWritesAFileThatReadsBack() {
        val file = File(files.root, "cut.line-timing")
        writeLineTiming(file, longArrayOf(2L, 4L, 9L), longArrayOf(100L, 100L, 300L))

        assertEquals(48L, file.length())
        val timing = assertNotNull(ScriptLogReceiptTiming.read(file))
        assertEquals(100L, timing.epochMillis(1))
        assertEquals(100L, timing.epochMillis(2))
        assertEquals(100L, timing.epochMillis(4))
        assertEquals(300L, timing.epochMillis(5))
        assertEquals(300L, timing.epochMillis(9))
        assertNull(timing.epochMillis(10))
    }

    @Test
    fun writeLineTimingMatchesWhatTheWriterProduces() {
        record("one\n" to 100L, "two\n" to 200L, "three\n" to 300L)
        val produced = ScriptLogReceiptTiming.fileFor(File(files.root, "log.txt"))
        val file = File(files.root, "copy.line-timing")
        writeLineTiming(file, longArrayOf(1L, 2L, 3L), longArrayOf(100L, 200L, 300L))
        assertContentEquals(produced.readBytes(), file.readBytes())
    }

    @Test
    fun writeLineTimingRejectsWhatCouldNotBeReadBack() {
        val file = File(files.root, "bad.line-timing")
        // Different sizes, no events, a line below 1, a repeated or falling line, a falling time.
        assertFailsWith<IllegalArgumentException> { writeLineTiming(file, longArrayOf(1L, 2L), longArrayOf(1L)) }
        assertFailsWith<IllegalArgumentException> { writeLineTiming(file, longArrayOf(), longArrayOf()) }
        assertFailsWith<IllegalArgumentException> { writeLineTiming(file, longArrayOf(0L), longArrayOf(1L)) }
        assertFailsWith<IllegalArgumentException> { writeLineTiming(file, longArrayOf(1L, 1L), longArrayOf(1L, 2L)) }
        assertFailsWith<IllegalArgumentException> { writeLineTiming(file, longArrayOf(3L, 2L), longArrayOf(1L, 2L)) }
        assertFailsWith<IllegalArgumentException> { writeLineTiming(file, longArrayOf(1L, 2L), longArrayOf(5L, 4L)) }
        assertEquals(false, file.exists())
    }

    private fun record(vararg reads: Pair<String, Long>): ScriptLogReceiptTiming {
        val file = ScriptLogReceiptTiming.fileFor(File(files.root, "log.txt"))
        ScriptLogReceiptWriter(file).use { writer ->
            for ((text, at) in reads) {
                val bytes = text.toByteArray()
                writer.record(bytes, bytes.size, at)
            }
        }
        return requireNotNull(ScriptLogReceiptTiming.read(file))
    }
}
