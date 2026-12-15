package com.indagium.capture

import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.utils.csvHeaderEndLine
import com.indagium.utils.dltStorageFrameSize
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val SCAN_BUFFER_BYTES = 256 * 1024
private const val DLT_MAGIC_BYTES = 4
private const val DLT_PROBE_BYTES = 20
private const val DLT_SECONDS_OFFSET = 4
private const val DLT_MICROS_OFFSET = 8
private const val MILLIS_PER_SECOND = 1_000L
private const val MICROS_PER_MILLI = 1_000L
private const val UINT32_MASK = 0xffffffffL
private const val JSON_SNIFF_BYTES = 64 * 1024
private val DLT_MAGIC = byteArrayOf('D'.code.toByte(), 'L'.code.toByte(), 'T'.code.toByte(), 1)

/** Bounded forward-only window over a file: at most [limit] bytes, refilled in large blocks. */
private class ScanWindow(private val input: InputStream, private val limit: Long, startOffset: Long = 0L) {
    private val buffer = ByteArray(SCAN_BUFFER_BYTES)
    private var start = 0
    private var end = 0

    /** Absolute file offset of the first buffered byte. */
    var offset = startOffset
        private set

    /** Makes at least [count] bytes available; false when the limit or the end of the file comes first. */
    fun fill(count: Int): Boolean {
        require(count <= buffer.size) { "Window of $count bytes exceeds the buffer" }
        if (end - start >= count) return true
        checkNotInterrupted()
        if (start > 0) {
            buffer.copyInto(buffer, 0, start, end)
            end -= start
            start = 0
        }
        while (end < count) {
            val wanted = minOf((buffer.size - end).toLong(), limit - offset - end).toInt()
            val read = if (wanted > 0) input.read(buffer, end, wanted) else -1
            if (read < 0) return false
            end += read
        }
        return true
    }

    fun startsWithDltMagic(): Boolean = (0 until DLT_MAGIC_BYTES).all { buffer[start + it] == DLT_MAGIC[it] }

    fun peek(count: Int): ByteArray = buffer.copyOfRange(start, start + count)

    fun skip(count: Int) {
        start += count
        offset += count
    }
}

/** The answer of [findDltStorageFrame]. */
internal sealed interface DltFrameSearch {
    /** A complete frame occupies `window[start, start + size)`. Everything between the search start and [start] is not part of a frame. */
    data class Found(val start: Int, val size: Int) : DltFrameSearch

    /** No complete frame in the window: nothing before [resumeAt] is part of one, and a frame (or the magic of one) may start there. */
    data class NeedsMore(val resumeAt: Int) : DltFrameSearch
}

/**
 * The next valid storage-header frame in `window[from, end)`, by the rules [DltRecordScanner] uses on a stream: hunt for the `DLT\u0001`
 * magic byte by byte, skip the 20 bytes of a header the decoder rejects ([dltStorageFrameSize] is null) and hunt again, and leave a frame
 * that is cut by [end] for later. A live reader of a growing recording (a lane's log, which reads a window at a time) shares it.
 */
internal fun findDltStorageFrame(window: ByteArray, from: Int, end: Int): DltFrameSearch {
    var at = from
    while (true) {
        while (at + DLT_MAGIC_BYTES <= end && !hasDltMagicAt(window, at)) at++
        if (at + DLT_PROBE_BYTES > end) return DltFrameSearch.NeedsMore(at)
        val size = dltStorageFrameSize(window.copyOfRange(at, at + DLT_PROBE_BYTES))
        if (size == null) {
            at += DLT_PROBE_BYTES
        } else {
            return if (at + size > end) DltFrameSearch.NeedsMore(at) else DltFrameSearch.Found(at, size)
        }
    }
}

private fun hasDltMagicAt(window: ByteArray, at: Int): Boolean = (0 until DLT_MAGIC_BYTES).all { window[at + it] == DLT_MAGIC[it] }

/** Indexes a binary DLT recording written with storage headers. */
object DltRecordScanner {
    /**
     * Scans the first [limitBytes] of [file] (the caller's length snapshot of a growing file) one frame at a
     * time. Bytes that are not part of a valid frame are skipped, and a frame that does not end by the limit
     * is not a record.
     */
    fun scan(file: File, limitBytes: Long = file.length()): StreamRecordIndex {
        val builder = StreamRecordBuilder(withLines = false)
        scanFrames(file, limitBytes, start = 0L) { frame ->
            builder.add(frame.byteStart, frame.byteStart + frame.size, frame.receivedEpochMs, null)
        }
        return builder.build(0L, builder.lastEnd ?: 0L, StreamCutSupport.PARTIAL, 0L)
    }

    /** Keeps just the clock summary and resumes at the next frame while the popover polls a growing capture. */
    internal class ClockScan {
        private var source: File? = null
        private var clock = ScriptDltClock(0L)
        private var scannedLength = 0L
        private var resumeAt = 0L

        fun read(file: File, limitBytes: Long, startedEpochMs: Long): ScriptDltClock {
            if (source != file || clock.startedEpochMs != startedEpochMs || limitBytes < scannedLength) {
                source = file
                clock = ScriptDltClock(startedEpochMs)
                scannedLength = 0L
                resumeAt = 0L
            }
            if (limitBytes > scannedLength) {
                resumeAt = scanFrames(file, limitBytes, start = resumeAt) { clock.add(it.receivedEpochMs) }
                scannedLength = limitBytes
            }
            return clock
        }
    }

    private inline fun scanFrames(file: File, limitBytes: Long, start: Long, visit: (Frame) -> Unit): Long {
        val limit = limitBytes.coerceIn(0L, file.length())
        file.inputStream().use { stream ->
            // Not through the channel: on an interrupted thread that throws an IOException instead of letting the scan be cancelled.
            stream.skipNBytes(start)
            val window = ScanWindow(stream, limit, start)
            while (true) {
                val frame = nextFrame(window) ?: break
                visit(frame)
            }
            return window.offset
        }
    }

    private class Frame(val byteStart: Long, val size: Int, val receivedEpochMs: Long)

    private fun nextFrame(window: ScanWindow): Frame? {
        while (skipToMagic(window)) {
            if (!window.fill(DLT_PROBE_BYTES)) return null
            val probe = window.peek(DLT_PROBE_BYTES)
            val size = dltStorageFrameSize(probe)
            if (size == null) {
                // The decoder consumed the storage and standard header before it gave up, then hunts for the next magic.
                window.skip(DLT_PROBE_BYTES)
            } else {
                if (!window.fill(size)) return null
                val frame = Frame(window.offset, size, receiveTime(probe))
                window.skip(size)
                return frame
            }
        }
        return null
    }

    private fun skipToMagic(window: ScanWindow): Boolean {
        while (window.fill(DLT_MAGIC_BYTES)) {
            if (window.startsWithDltMagic()) return true
            window.skip(1)
        }
        return false
    }

    private fun receiveTime(probe: ByteArray): Long {
        val header = ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN)
        val seconds = header.getInt(DLT_SECONDS_OFFSET).toLong() and UINT32_MASK
        val micros = header.getInt(DLT_MICROS_OFFSET).toLong() and UINT32_MASK
        return seconds * MILLIS_PER_SECOND + micros / MICROS_PER_MILLI
    }
}

/** Indexes a text recording by line. Line numbers and terminators follow [ScriptLogReceiptWriter] exactly. */
object TextRecordScanner {
    /**
     * Scans the first [limitBytes] of [file] in one buffered pass.
     *
     * - [timing] gives each record's receive time from its first line; without it (or beyond it) a record takes
     *   the previous record's time, then [fallbackEpochMs]. Times are forced non-decreasing.
     * - [headerLines] leading lines are the header: [StreamRecordIndex.headerBytes] ends after them.
     * - [recordStartLines] (1-based source lines of parsed rows) make multi-line records; null makes every line
     *   after the header one record. Lines before the first start belong to no record.
     * - [lastRecordLine] (a live capture, where the file is ahead of the rows) is the last source line a record may cover: later lines
     *   belong to no record, so [StreamRecordIndex.indexedBytes] ends at the end of that line. Null means no bound.
     * - A line without a terminator, and a trailing lone CR (an LF may still follow), is part of a record only
     *   when [includeUnterminatedLastLine] (a stopped capture) and the scan reaches the end of the file; a line
     *   cut by [limitBytes] in the middle of the file is never a record.
     */
    fun scan(
        file: File,
        timing: ScriptLogReceiptTiming?,
        fallbackEpochMs: Long,
        headerLines: Int = 0,
        recordStartLines: LongArray? = null,
        includeUnterminatedLastLine: Boolean,
        cutSupport: StreamCutSupport = StreamCutSupport.PARTIAL,
        limitBytes: Long = file.length(),
        lastRecordLine: Long? = null,
    ): StreamRecordIndex {
        val limit = limitBytes.coerceIn(0L, file.length())
        val collector = TextRecordCollector(headerLines, recordStartLines, timing, fallbackEpochMs, lastRecordLine)
        // A line cut by the limit, not by the end of the file, is incomplete whatever the capture state.
        val splitter = LineSplitter(limit, includeUnterminatedLastLine && limit >= file.length(), collector::onLine)
        file.inputStream().use { stream ->
            val chunk = ByteArray(SCAN_BUFFER_BYTES)
            var position = 0L
            while (position < limit) {
                val read = stream.read(chunk, 0, minOf(chunk.size.toLong(), limit - position).toInt())
                if (read < 0) break
                splitter.feed(chunk, read, position)
                position += read
            }
            splitter.finish(position)
        }
        return collector.build(cutSupport)
    }
}

/** True when a profile's recording starts with a header that every cut repeats: the CSV header row. */
fun streamHasHeader(profile: LogFormatProfile): Boolean = profile.engine == LogFormatEngine.CSV && profile.hasHeader

/**
 * Number of leading header lines [recording] (its first [limitBytes]) has for [profile]: every line through the end of the CSV header row
 * as the parser reads it (the blank lines and the rows kept as raw text before it, and the lines a quoted field spans, included), so a cut
 * that starts with them parses the way the whole file does. 0 when the profile has none, or when what was read has no header yet: the
 * parser then reads the rows so far without one too (a header that comes later starts after them). A line without a terminator counts
 * only with [includeUnterminatedLastLine] at the end of the file, as in [TextRecordScanner.scan]. Null when the first
 * [STREAM_HEADER_SCAN_BYTES] of a longer file hold no header: where the header is cannot be told, so the recording is saved whole. Reads at
 * most that much.
 */
fun streamHeaderLines(
    profile: LogFormatProfile,
    recording: File,
    limitBytes: Long = recording.length(),
    includeUnterminatedLastLine: Boolean = true,
): Int? {
    if (!streamHasHeader(profile) || !recording.isFile) return 0
    val length = recording.length()
    val wanted = limitBytes.coerceIn(0L, length)
    val limit = minOf(wanted, STREAM_HEADER_SCAN_BYTES)
    val bytes = recording.inputStream().use { it.readNBytes(limit.toInt()) }
    val texts = ArrayList<String>()
    val splitter = LineSplitter(bytes.size.toLong(), includeUnterminatedLastLine && bytes.size.toLong() >= length) { line, start, end ->
        var stop = end.toInt()
        while (stop > start && (bytes[stop - 1] == LF_BYTE || bytes[stop - 1] == CR_BYTE)) stop--
        val text = String(bytes, start.toInt(), stop - start.toInt(), Charsets.UTF_8)
        texts += if (line == 1L) text.removePrefix(UTF8_BOM_TEXT) else text
    }
    splitter.feed(bytes, bytes.size, 0L)
    splitter.finish(bytes.size.toLong())
    csvHeaderEndLine(texts.asSequence(), profile, maxLines = Int.MAX_VALUE)?.let { return it.toInt() }
    return if (bytes.size.toLong() < wanted) null else 0
}

/** How far a stream recording is read for its CSV header: the save, the live tab and the lane reader all stop looking here. */
internal const val STREAM_HEADER_SCAN_BYTES = 1L shl 20
private const val LF_BYTE: Byte = 10
private const val CR_BYTE: Byte = 13
private const val UTF8_BOM_TEXT = "\uFEFF"

/**
 * Whether [recording] can be cut at record boundaries. A metadata JSON file, and a JSON Lines file whose first
 * non-whitespace byte opens a root array, are not valid JSON after a byte slice, so they are saved whole. Reads
 * at most 64 KiB.
 */
fun streamCutSupport(profile: LogFormatProfile, recording: File, limitBytes: Long = recording.length()): StreamCutSupport = when (profile.engine) {
    LogFormatEngine.METADATA_JSON -> StreamCutSupport.ALL_ONLY
    LogFormatEngine.JSON_LINES -> if (opensRootArray(recording, limitBytes)) StreamCutSupport.ALL_ONLY else StreamCutSupport.PARTIAL
    else -> StreamCutSupport.PARTIAL
}

private fun opensRootArray(recording: File, limitBytes: Long): Boolean = jsonFirstByte(recording, limitBytes) == '['.code.toByte()

/**
 * True when [recording]'s JSON shape is known from its first [limitBytes]: a byte that is not whitespace (or a BOM) has been written in
 * the part [streamCutSupport] reads, or that part is full. Before, a JSON Lines recording may still turn out to be one root array, which
 * is only saved whole.
 */
internal fun jsonShapeKnown(recording: File, limitBytes: Long = recording.length()): Boolean =
    recording.isFile && (jsonFirstByte(recording, limitBytes) != null || limitBytes >= JSON_SNIFF_BYTES)

private fun jsonFirstByte(recording: File, limitBytes: Long): Byte? {
    if (!recording.isFile) return null
    val head = recording.inputStream().use { it.readNBytes(limitBytes.coerceIn(0L, JSON_SNIFF_BYTES.toLong()).toInt()) }
    val bomSize = if (head.size >= UTF8_BOM.size && head.copyOf(UTF8_BOM.size).contentEquals(UTF8_BOM)) UTF8_BOM.size else 0
    return (bomSize until head.size).firstOrNull { head[it] !in JSON_WHITESPACE }?.let { head[it] }
}

private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
private val JSON_WHITESPACE = byteArrayOf(' '.code.toByte(), '\t'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())

/** Splits a byte stream into physical lines with the receipt writer's rules: LF, CRLF and a lone CR end a line. */
private class LineSplitter(
    private val limit: Long,
    private val includeUnterminated: Boolean,
    private val onLine: (line: Long, start: Long, end: Long) -> Unit,
) {
    private var lineNumber = 1L
    private var lineStart = 0L
    private var pendingCr = false
    private var pendingCrEnd = 0L

    fun feed(bytes: ByteArray, count: Int, baseOffset: Long) {
        for (index in 0 until count) {
            val position = baseOffset + index
            val byte = bytes[index]
            val completesCrLf = pendingCr && byte == LF
            if (pendingCr) {
                emit(if (completesCrLf) position + 1 else pendingCrEnd)
                pendingCr = false
            }
            if (!completesCrLf) startOrEnd(byte, position)
        }
    }

    fun finish(scannedBytes: Long) {
        if (pendingCr) {
            if (includeUnterminated) emit(pendingCrEnd)
        } else if (includeUnterminated && lineStart < minOf(scannedBytes, limit)) {
            emit(minOf(scannedBytes, limit))
        }
    }

    private fun startOrEnd(byte: Byte, position: Long) {
        if (byte == LF) {
            emit(position + 1)
        } else if (byte == CR) {
            pendingCr = true
            pendingCrEnd = position + 1
        }
    }

    private fun emit(end: Long) {
        onLine(lineNumber, lineStart, end)
        lineNumber++
        lineStart = end
    }

    private companion object {
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}

/** Turns complete lines into records: the header, then one record per line or per parsed-row start line. */
private class TextRecordCollector(
    private val headerLines: Int,
    recordStartLines: LongArray?,
    private val timing: ScriptLogReceiptTiming?,
    private val fallbackEpochMs: Long,
    private val lastRecordLine: Long?,
) {
    private val starts: LongArray? = recordStartLines
        ?.asSequence()?.filter { it > headerLines }?.distinct()?.sorted()?.toList()?.toLongArray()
    private val records = StreamRecordBuilder(withLines = true)
    private var nextStart = 0
    private var headerBytes = 0L
    private var open = false
    private var openStart = 0L
    private var openEnd = 0L
    private var openFirstLine = 0L
    private var lastCoveredLine = 0L

    fun onLine(line: Long, start: Long, end: Long) {
        if (line <= headerLines) {
            if (line == headerLines.toLong()) headerBytes = end
            return
        }
        if (lastRecordLine != null && line > lastRecordLine) return
        if (beginsRecord(line)) {
            closeRecord()
            open = true
            openStart = start
            openFirstLine = line
        }
        if (open) {
            openEnd = end
            lastCoveredLine = line
        }
    }

    fun build(cutSupport: StreamCutSupport): StreamRecordIndex {
        closeRecord()
        return records.build(headerBytes, records.lastEnd ?: headerBytes, cutSupport, lastCoveredLine, headerLines, timing, timingPlanned = true)
    }

    private fun beginsRecord(line: Long): Boolean {
        val list = starts ?: return true
        while (nextStart < list.size && list[nextStart] < line) nextStart++
        if (nextStart < list.size && list[nextStart] == line) {
            nextStart++
            return true
        }
        return false
    }

    private fun closeRecord() {
        if (!open) return
        open = false
        val previous = records.lastTime
        val raw = timing?.epochMillis(openFirstLine) ?: previous ?: fallbackEpochMs
        records.add(openStart, openEnd, if (previous == null) raw else maxOf(raw, previous), openFirstLine)
    }
}
