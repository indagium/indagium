package com.indagium.capture

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/** One receipt time per range of physical lines started in the same stdout read. */
class ScriptLogReceiptTiming private constructor(
    private val throughLines: LongArray,
    private val epochTimes: LongArray,
) {
    internal fun epochMillis(line: Long): Long? {
        if (line < 1) return null
        val found = throughLines.binarySearch(line)
        val index = if (found >= 0) found else -found - 1
        return epochTimes.getOrNull(index)
    }

    /**
     * The latest receive time of a line in `[firstLine, lastLine]` that has one: the receipts cover the lines up to the last event's,
     * and their times never decrease, so it is the time of the last such line. Null when none of them has a receipt yet.
     */
    internal fun latestEpochMillisIn(firstLine: Long, lastLine: Long): Long? {
        val covered = throughLines.lastOrNull() ?: return null
        val through = minOf(lastLine, covered)
        return if (through < maxOf(firstLine, 1L)) null else epochMillis(through)
    }

    companion object {
        internal fun fileFor(logFile: File): File = logFile.resolveSibling("${logFile.name}.line-timing")

        /**
         * The receipts in [file], or null when it is empty, unreadable or inconsistent. With [allowPartialTail] a size that is
         * not a whole number of events is floored to the last complete event instead of rejected: the file of a capture that
         * is still running may be mid-write.
         */
        internal fun read(file: File, allowPartialTail: Boolean = false): ScriptLogReceiptTiming? {
            val fileSize = file.length()
            val size = if (allowPartialTail) fileSize - fileSize % EVENT_BYTES else fileSize
            if (size == 0L || size % EVENT_BYTES != 0L || size / EVENT_BYTES > Int.MAX_VALUE) return null
            return try {
                val lines = LongArray((size / EVENT_BYTES).toInt())
                val times = LongArray(lines.size)
                DataInputStream(file.inputStream().buffered()).use { input ->
                    for (i in lines.indices) {
                        lines[i] = input.readLong()
                        times[i] = input.readLong()
                        if (lines[i] <= (lines.getOrNull(i - 1) ?: 0L) || times[i] < (times.getOrNull(i - 1) ?: 0L)) return null
                    }
                }
                ScriptLogReceiptTiming(lines, times)
            } catch (_: IOException) {
                null
            }
        }
    }
}

private const val EVENT_BYTES = 2L * Long.SIZE_BYTES

/** The size of one receipt event on disk. */
internal const val RECEIPT_EVENT_BYTES = EVENT_BYTES

/**
 * Writes receipts in the `.line-timing` format to [file], for a cut of a recording whose lines were renumbered. [throughLines]
 * must be strictly increasing and at least 1, [epochTimes] non-decreasing, both the same non-zero size, or the file could not
 * be read back. The caller stages [file]; it is replaced if it exists.
 */
internal fun writeLineTiming(file: File, throughLines: LongArray, epochTimes: LongArray) {
    require(throughLines.size == epochTimes.size) { "Line timing needs one time per line" }
    require(throughLines.isNotEmpty()) { "Line timing needs at least one event" }
    for (index in throughLines.indices) {
        val previousLine = if (index == 0) 0L else throughLines[index - 1]
        val previousTime = if (index == 0) Long.MIN_VALUE else epochTimes[index - 1]
        require(throughLines[index] > previousLine) { "Line timing lines must be strictly increasing and at least 1" }
        require(epochTimes[index] >= previousTime) { "Line timing times must not decrease" }
    }
    DataOutputStream(file.outputStream().buffered()).use { output ->
        for (index in throughLines.indices) {
            output.writeLong(throughLines[index])
            output.writeLong(epochTimes[index])
        }
    }
}

internal class ScriptLogReceiptWriter(val file: File) : AutoCloseable {
    private val output = DataOutputStream(file.outputStream().buffered())
    private var lastRecordedLine = 0L
    private var lastRecordedTime = 0L
    private var line = 1L
    private var previousWasCr = false

    /** Records the receive time of the lines [bytes] end or continue; returns the bytes written to the file (0 or one event). */
    fun record(bytes: ByteArray, count: Int, epochMillis: Long): Long {
        var throughLine = lastRecordedLine
        for (index in 0 until count) {
            val byte = bytes[index]
            if (!(previousWasCr && byte == LF)) {
                throughLine = line
                if (byte == CR || byte == LF) line++
            }
            previousWasCr = byte == CR
        }
        if (throughLine <= lastRecordedLine) return 0L
        lastRecordedLine = throughLine
        lastRecordedTime = maxOf(lastRecordedTime, epochMillis)
        output.writeLong(throughLine)
        output.writeLong(lastRecordedTime)
        // A snapshot of a running capture reads this file: every event is on disk as soon as it is recorded.
        output.flush()
        return EVENT_BYTES
    }

    override fun close() = output.close()

    private companion object {
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
