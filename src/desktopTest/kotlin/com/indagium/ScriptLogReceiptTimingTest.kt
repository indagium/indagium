package com.indagium

import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.ScriptLogReceiptWriter
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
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
