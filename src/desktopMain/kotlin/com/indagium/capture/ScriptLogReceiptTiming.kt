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

    companion object {
        internal fun fileFor(logFile: File): File = logFile.resolveSibling("${logFile.name}.line-timing")

        internal fun read(file: File): ScriptLogReceiptTiming? {
            val size = file.length()
            val eventSize = 2 * Long.SIZE_BYTES
            if (size == 0L || size % eventSize != 0L || size / eventSize > Int.MAX_VALUE) return null
            return try {
                val lines = LongArray((size / eventSize).toInt())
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

internal class ScriptLogReceiptWriter(val file: File) : AutoCloseable {
    private val output = DataOutputStream(file.outputStream().buffered())
    private var lastRecordedLine = 0L
    private var lastRecordedTime = 0L
    private var line = 1L
    private var previousWasCr = false

    fun record(bytes: ByteArray, count: Int, epochMillis: Long) {
        var throughLine = lastRecordedLine
        for (index in 0 until count) {
            val byte = bytes[index]
            if (!(previousWasCr && byte == LF)) {
                throughLine = line
                if (byte == CR || byte == LF) line++
            }
            previousWasCr = byte == CR
        }
        if (throughLine <= lastRecordedLine) return
        lastRecordedLine = throughLine
        lastRecordedTime = maxOf(lastRecordedTime, epochMillis)
        output.writeLong(throughLine)
        output.writeLong(lastRecordedTime)
    }

    override fun close() = output.close()

    private companion object {
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
