package com.indagium.testing.device

import com.indagium.capture.DltFrameSearch
import com.indagium.capture.STREAM_HEADER_SCAN_BYTES
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.findDltStorageFrame
import com.indagium.capture.streamHasHeader
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.utils.CRI_ABANDONED_FIELD
import com.indagium.utils.MAX_CRI_REORDERED_CHARS
import com.indagium.utils.MAX_CRI_REORDERED_RECORDS
import com.indagium.utils.criLineStreamAndPartial
import com.indagium.utils.csvHeaderEndLine
import com.indagium.utils.joinsContinuations
import com.indagium.utils.parseDltContent
import com.indagium.utils.parseProfileLines
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

// The log sources of the stream targets (DLT and script captures). Like the logcat source they read a recording another thread is
// appending to, by byte offset, and return complete records only; the offset after the last returned record is where the next read must
// start. Every row is parsed by the parser the saved capture and the live tab use, so a lane row shows what they show for that record.

/** Why a lane cannot read a CSV recording: no header in the part every reader looks in, so where its rows start cannot be told. */
internal const val UNREADABLE_CSV_HEADER_REASON =
    "The CSV log has no header row in its first ${STREAM_HEADER_SCAN_BYTES / (1024 * 1024)} MiB, so its rows cannot be told apart: " +
        "no log check can be judged on it."
private const val TAIL_SCAN_BYTES = 64L * 1024

/**
 * A lane log whose rows cannot be told apart ([UNREADABLE_CSV_HEADER_REASON]): a log check reports it as an error, and evidence that is
 * only nice to have (an issue's or a comparison's log excerpt) is left out instead.
 */
internal class UnreadableLaneLogException(message: String) : IllegalStateException(message)

/** How long a text recording must be quiet before the record being held back is released. */
internal const val DEFAULT_QUIET_RELEASE_MS = 1_000L
private const val UTF8_BOM = '﻿'
private const val UTF8_BOM_BYTES = 3
private const val JSON_OFFSET_DECODE_CHARS = 256
private const val LF = '\n'.code.toByte()
private const val CR = '\r'.code.toByte()
private const val DLT_MAGIC_BYTES = 4

// A storage-header frame is at most the 16-byte storage header plus the largest declared length (a 16-bit field).
private const val LINE_SCAN_BYTES = 64 * 1024
private const val DLT_MAX_STORAGE_FRAME_BYTES = 16 + 0xFFFF
private const val LOGCAT_SEPARATOR_PREFIX = "-----"

// completeLength reads the new bytes of a DLT recording this much at a time: room for a whole frame plus the frames behind it.
private const val DLT_SETTLE_WINDOW_BYTES = 1L shl 20

/** Why a lane on a complete-file log cannot read or wait for rows. The target's [LaneDevice.missingReason] for [LaneCapability.LIVE_LOG] says it. */
internal const val COMPLETE_FILE_LOG_REASON =
    "This target's log is a complete file: its rows arrive when the capture ends, so the lane cannot read or wait for log rows."

private fun readBytes(file: File, offset: Long, count: Int): ByteArray {
    val buffer = ByteArray(count)
    RandomAccessFile(file, "r").use { raf ->
        raf.seek(offset)
        raf.readFully(buffer)
    }
    return buffer
}

/**
 * A DLT recording of storage-header frames (`DLT\u0001`, a 16-byte storage header, the standard header and the message): what a DLT TCP
 * capture writes, byte for byte. Rows are whole frames, decoded by the decoder a saved capture opens with ([parseDltContent]), so a lane
 * row has the saved row's tag (`ECU/APID/CTID`), message and time. Bytes between frames that are not a frame are skipped the way the
 * record scanner skips them ([findDltStorageFrame]), without a marker row (a saved capture shows one); a frame cut at the end of the file
 * is left for the next read, which starts at its first byte.
 */
internal class DltLaneLogSource(private val file: File) : LaneLogSource {
    override val isAvailable: Boolean get() = file.isFile

    override val tagStyle: LaneTagStyle get() = LaneTagStyle.DLT

    override val dataSource: String get() = "dlt"

    override fun length(): Long = if (file.isFile) file.length() else 0L

    // Everything before this offset is whole frames (or bytes between them); completeLength only ever moves it forward.
    private var settledTo = 0L

    /**
     * The end of the last whole frame (a frame cut by the end of the file is not counted): a marker never lands inside a frame. Each byte
     * is read once: a window is scanned frame by frame, and only a frame the window (not the file) cut is read again, with the next window.
     */
    @Synchronized
    override fun completeLength(): Long {
        val length = length()
        if (length < settledTo) settledTo = 0L
        while (settledTo < length) {
            val window = readBytes(file, settledTo, minOf(length - settledTo, DLT_SETTLE_WINDOW_BYTES).toInt())
            var search = findDltStorageFrame(window, 0, window.size)
            while (search is DltFrameSearch.Found) search = findDltStorageFrame(window, search.start + search.size, window.size)
            val resumeAt = (search as DltFrameSearch.NeedsMore).resumeAt
            val reachedEnd = settledTo + window.size >= length
            settledTo += resumeAt
            // The window is far larger than any frame, so a window that ends before the file always moves on; the check only guards that.
            if (reachedEnd || resumeAt == 0) break
        }
        return settledTo
    }

    override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk {
        require(fromOffset >= 0) { "Log offset must not be negative" }
        val length = length()
        if (fromOffset >= length) return LogChunk(emptyList(), fromOffset)
        // A frame that starts inside the first maxBytes always fits the window, so a chunk never stalls on a frame the window cut.
        val windowBytes = minOf(length - fromOffset, maxBytes.toLong().coerceAtLeast(1L) + DLT_MAX_STORAGE_FRAME_BYTES)
        val window = readBytes(file, fromOffset, windowBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val (frames, consumed) = scanFrames(window, maxBytes.coerceAtLeast(1))
        if (frames.isEmpty()) return LogChunk(emptyList(), fromOffset + consumed)
        val joined = ByteArrayOutputStream(frames.sumOf { it.size })
        frames.forEach { joined.write(window, it.start, it.size) }
        val entries = parseDltContent(ByteArrayInputStream(joined.toByteArray()), firstEntryId).entries
        val rows = entries.zip(frames) { entry, frame ->
            val start = fromOffset + frame.start
            LogRow(entry, start + frame.size, recordStartOffset = start)
        }
        return LogChunk(rows, fromOffset + consumed)
    }
}

private data class FrameScan(val frames: List<DltFrameSearch.Found>, val consumed: Int)

/** The frames that start before [limit] in [window], and how many bytes of it are done with (frames, and bytes skipped as not part of one). */
private fun scanFrames(window: ByteArray, limit: Int): FrameScan {
    val frames = ArrayList<DltFrameSearch.Found>()
    var consumed = 0
    var done = false
    while (!done && consumed < limit) {
        when (val next = findDltStorageFrame(window, consumed, window.size)) {
            is DltFrameSearch.Found -> if (next.start >= limit) {
                // Skipped bytes before a frame that belongs to the next chunk are consumed with this one: they are not part of any frame.
                consumed = next.start
                done = true
            } else {
                frames += next
                consumed = next.start + next.size
            }
            is DltFrameSearch.NeedsMore -> {
                consumed = next.resumeAt
                done = true
            }
        }
    }
    return FrameScan(frames, consumed)
}

/**
 * The log of a script capture whose output is complete only when the capture ends (a metadata JSON file; a DLT profile's file, see
 * [streamLaneLogKind]): there are no rows to read while the lane runs. [isAvailable] is false, so the engine reads nothing, and a lane on
 * it has no [LaneCapability.LIVE_LOG] (its reason is [COMPLETE_FILE_LOG_REASON]).
 */
internal class CompleteFileLaneLogSource : LaneLogSource {
    override val isAvailable: Boolean get() = false

    override val dataSource: String get() = "log"

    override fun length(): Long = 0L

    override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk = LogChunk(emptyList(), fromOffset)
}

/**
 * The log of a DLT script whose file had no first bytes when the lane opened ([StreamLaneLogKind.PendingDlt]). Until the first four bytes
 * are written there are no rows (and the marker is 0); then, once and for good, it becomes [DltLaneLogSource] when they are the storage
 * magic, else [CompleteFileLaneLogSource] ([isCompleteFile]: the lane loses its live log from then on, with [COMPLETE_FILE_LOG_REASON]).
 */
internal class PendingDltLaneLogSource(private val file: File) : LaneLogSource {
    @Volatile private var resolved: LaneLogSource? = null

    private fun resolve(): LaneLogSource? = resolved ?: synchronized(this) {
        resolved ?: if (hasDltMagicBytes(file)) {
            (if (startsWithDltStorageMagic(file)) DltLaneLogSource(file) else CompleteFileLaneLogSource()).also { resolved = it }
        } else {
            null
        }
    }

    /** True once the first bytes said the file is not storage-header frames: it has no rows until the capture ends. */
    val isCompleteFile: Boolean get() = resolve() is CompleteFileLaneLogSource

    override val isAvailable: Boolean get() = resolve()?.isAvailable ?: file.isFile

    /** Only once the first bytes said the file is storage-header frames: before that, an empty read may hide a file read only at the end. */
    override val knowsItReadsLive: Boolean get() = resolve() is DltLaneLogSource

    override val tagStyle: LaneTagStyle get() = LaneTagStyle.DLT

    override val dataSource: String get() = "dlt"

    override fun length(): Long = resolve()?.length() ?: 0L

    override fun completeLength(): Long = resolve()?.completeLength() ?: 0L

    override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk =
        resolve()?.readRows(fromOffset, maxBytes, firstEntryId) ?: LogChunk(emptyList(), fromOffset)

    override fun readRowsIncludingHeld(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk =
        resolve()?.readRowsIncludingHeld(fromOffset, maxBytes, firstEntryId) ?: LogChunk(emptyList(), fromOffset)
}

/** One physical line of a text recording: its text without the terminator, and the offsets of its first byte and of the byte after its terminator. */
private class TextLine(val text: String, val start: Long, val end: Long)

/** Maps the parser's UTF-16 columns back to the bytes it read, even on a line with malformed UTF-8. */
private class JsonRecordByteOffsets(buffer: ByteArray, private val base: Long) {
    private val bytes = ByteBuffer.wrap(buffer)
    private val chars = CharBuffer.allocate(JSON_OFFSET_DECODE_CHARS)
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
    private val bomBytes = if (base == 0L && buffer.size >= UTF8_BOM_BYTES &&
        String(buffer, 0, UTF8_BOM_BYTES, Charsets.UTF_8) == UTF8_BOM.toString()
    ) {
        UTF8_BOM_BYTES
    } else {
        0
    }
    private var lineStart = -1L
    private var column = 0
    val starts = ArrayList<Long>()

    fun add(line: TextLine, startColumn: Int) {
        if (line.start != lineStart) {
            lineStart = line.start
            column = 0
            bytes.position((lineStart - base).toInt() + if (lineStart == 0L) bomBytes else 0)
            decoder.reset()
        }
        // Records on a line arrive in order. Decode each intervening byte at most once, including on a packed line.
        while (column < startColumn) {
            chars.clear().limit(minOf(chars.capacity(), startColumn - column))
            decoder.decode(bytes, chars, true)
            check(chars.position() > 0) { "JSON record column is outside its line." }
            column += chars.position()
        }
        starts += base + bytes.position()
    }
}

/**
 * The live text recording of a script capture, read with the capture's pinned [profile] by [parseProfileLines], the parser the live tab
 * and the saved capture use for the same lines. [recording] says the capture is still writing.
 *
 * - **Lines.** LF, CRLF and a lone CR end a line (as the tail and the receipt writer count them). A line without a terminator is never
 *   read while recording; once recording is false, the unterminated last line of the file counts.
 * - **Header.** A profile's header lines ([streamHeaderLines]: through the CSV header row) are parsed in front of every read's lines, so a
 *   CSV's columns map the same way; the header row itself is never a row. Rows the parser keeps as raw text before it (a malformed
 *   preamble) are returned only by a read that starts at or before their line, never again by a later one. While the file has no header
 *   yet, its lines are read without one, as the parser reads them.
 * - **Records.** A record is the parser's own: the rows' `sourceStartLine..sourceEndLine`. While recording, the last record may still
 *   grow, so it is held back (not returned, and [LogChunk.endOffset] is its first byte) when its profile joins lines into records
 *   (multi-line regex or continuation, CRI), when it spans lines, or when a CSV or JSON Lines record is unfinished (kept as raw text).
 *   Other records are returned as soon as their line is complete. A held record is released once the file has not grown for
 *   [quietReleaseMs]: a log that goes quiet after its last line (a script waiting for the next event) must not hide that line from
 *   `wait_for_log` until the next line comes, and a stack trace is written in one burst. A line that does arrive later is then a record
 *   of its own.
 * - **CRI.** A record is one stream's `P` fragments and the `F` that ends it; stdout and stderr records interleave, and overlapping ones
 *   are a group (see [groupEnds]). A record whose stream's last fragment is still a `P` is held until its `F` (or the capture's end), never
 *   released by quiet: its message is not whole yet. A marker ([completeLength]) is the end of the last complete line, wherever the
 *   records stand, so a record belongs to the step it ended in; a read from an offset inside a group starts at that group's first line
 *   ([criResumeOffset]) and returns the records that end after the offset, whole.
 * - **Limits.** A read must start at a record boundary (a CRI read at any line boundary): an offset taken in the middle of a multi-line
 *   record reads its continuation lines as records of their own. Rows carry the line numbers of the chunk, not of the file.
 */
internal class TextProfileLaneLogSource(
    private val file: File,
    private val profile: LogFormatProfile,
    private val recording: () -> Boolean,
    private val quietReleaseMs: Long = DEFAULT_QUIET_RELEASE_MS,
    /** The largest window a read widens to for one record or line that does not fit (smaller in tests). */
    private val maxRecordWindowBytes: Long = MAX_RECORD_WINDOW_BYTES,
    private val now: () -> Long = System::currentTimeMillis,
) : LaneLogSource {
    private val hasHeader = streamHasHeader(profile)

    override val isAvailable: Boolean get() = file.isFile

    override val dataSource: String get() = "log"

    override fun length(): Long = if (file.isFile) file.length() else 0L

    // Everything before this offset is whole records; completeLength moves it forward as records settle.
    private var settledTo = 0L

    /**
     * Where a marker taken now goes: the whole file once the capture ended; while it records, the end of the last complete line for a
     * Logcat or CRI profile, else the end of the last settled record, by the same rule a read holds back a record that may still grow
     * (see the class). So a marker never lands inside a CSV row with an open quote or a multi-line regex record; a read from the marker
     * starts at that record's first line. A CRI marker is a step boundary, not a place a read resumes: a record of one stream still open
     * there never moves it back, so the other stream's records that ended before it stay in the step they ended in. Each call reads only
     * what was written since the last one.
     */
    override fun completeLength(): Long {
        val finished = !recording()
        val length = length()
        if (finished || length == 0L) return length
        return if (profile.engine == LogFormatEngine.LOGCAT || cri) completeLineLength(length) else settledRecordLength(length)
    }

    private val cri = profile.engine == LogFormatEngine.CRI

    // Offsets where no CRI record is open (a group's first line, or the end of one): the reads found them, and a look back for where a
    // group starts never needs to go past the nearest one. Bounded; the newest are kept.
    private val groupBoundaries = java.util.TreeSet<Long>()

    @Synchronized
    private fun rememberBoundary(offset: Long) {
        groupBoundaries += offset
        while (groupBoundaries.size > MAX_REMEMBERED_BOUNDARIES) groupBoundaries.pollFirst()
    }

    @Synchronized
    private fun boundaryAtOrBefore(offset: Long): Long? = groupBoundaries.floor(offset)

    /**
     * Where a read must start to return whole every CRI record that ends after [boundary] (a line boundary): the first line of the group of
     * records open there, or [boundary] when none is. A stream's record is open at a point when its last line before it is a `P`; that
     * record starts after the stream's `F` before it, and the other stream's record open at that start draws the group back further. It
     * looks back to the nearest offset known to have no open record, and at most [maxRecordWindowBytes] (a longer record is read in
     * pieces anyway). Where it stopped short, a record may have been open before what it saw: that start is never remembered.
     */
    private fun criResumeLines(boundary: Long, trustBoundaryItself: Boolean = true): List<TextLine> {
        // A boundary remembered at exactly this offset says no record is open there; one that a long line settles there (see
        // recordsSettledByLongLineAt) was open all the same, so that caller looks back past it.
        val known = boundaryAtOrBefore(if (trustBoundaryItself) boundary else boundary - 1)
        val back = criLookBack(boundary, known ?: 0L)
        val tags = back.lines.map { criLineStreamAndPartial(it.text) }
        val point = criGroupStart(tags)
        if (back.complete || criNothingOpenBefore(back.lines, tags, point)) rememberBoundary(back.lines.getOrNull(point)?.start ?: boundary)
        return back.lines.drop(point)
    }

    /** The [lines] before a boundary; [complete] when no record can be open before the first of them. */
    private class LookBack(val lines: List<TextLine>, val complete: Boolean)

    /** Look back by at most one record window, excluding the content of exceptionally long blank lines. */
    private fun criLookBack(boundary: Long, floor: Long): LookBack {
        val lines = ArrayDeque<TextLine>()
        var settled = false
        var end = boundary
        var budget = maxRecordWindowBytes
        while (end > floor && budget > 0 && !settled) {
            val from = maxOf(floor, end - budget)
            val window = splitLines(readBytes(file, from, (end - from).toInt()), from, includeUnterminated = true)
            val inside = from > floor && insideLine(from)
            for (index in window.lastIndex downTo if (inside) 1 else 0) lines.addFirst(window[index])
            val lineStart = if (inside) lineStartBefore(from, floor) else from
            val lineEnd = if (inside) window[0].end else from
            if (lineEnd - lineStart <= maxRecordWindowBytes) break
            // Every record open before so long a line settled at it, unless it is blank.
            settled = !lineIsBlankAt(lineStart, lineEnd)
            if (!settled) {
                lines.addFirst(TextLine("", lineStart, lineEnd))
                budget -= end - lineEnd + 1
                end = lineStart
            }
        }
        return LookBack(lines.toList(), complete = settled || (lines.firstOrNull()?.start ?: boundary) <= floor)
    }

    @Synchronized
    private fun settledRecordLength(length: Long): Long {
        if (length < settledTo) settledTo = 0L
        while (settledTo < length) {
            // A recording whose rows cannot be told apart has no settled record: every read of it reports why.
            val next = try {
                readRows(settledTo, SETTLE_CHUNK_BYTES, 1).endOffset
            } catch (_: UnreadableLaneLogException) {
                return settledTo
            }
            if (next <= settledTo) break
            settledTo = next
        }
        return settledTo
    }

    // completeLineLength's memory: the end of the last complete line it found, and how far past it the bytes are known to hold no
    // terminator. Lines only grow, so a later call scans only what was written since; a file that shrank starts over.
    private var completeLinesTo = 0L
    private var noTerminatorTo = 0L

    /**
     * The end of the last complete line of a file [length] bytes long (a line still being written counts as written after the marker).
     * It scans back from the end as far as it must, however long the unfinished line is: a marker never lands inside a line, so a read
     * from it always starts at a line's first byte and never loses the text in front of the marker.
     */
    @Synchronized
    private fun completeLineLength(length: Long): Long {
        if (length < noTerminatorTo) {
            completeLinesTo = 0L
            noTerminatorTo = 0L
        }
        // A CR at the very end may be the first half of a CRLF: the line it ends is complete only with the byte after it.
        val searchedEnd = if (readBytes(file, length - 1, 1)[0] == CR) length - 1 else length
        var end = searchedEnd
        while (end > noTerminatorTo) {
            val count = minOf(end - noTerminatorTo, TAIL_SCAN_BYTES).toInt()
            val window = readBytes(file, end - count, count)
            var index = count - 1
            while (index >= 0 && window[index] != LF && window[index] != CR) index--
            if (index >= 0) {
                completeLinesTo = end - count + index + 1
                break
            }
            end -= count
        }
        noTerminatorTo = maxOf(noTerminatorTo, searchedEnd)
        return completeLinesTo
    }

    override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk =
        read(fromOffset, maxBytes, firstEntryId, includeHeld = false)

    /**
     * The held last record too, as it stands now (it may still grow). Never a line still without its terminator while recording: that
     * is part of a line, not a line.
     */
    override fun readRowsIncludingHeld(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk =
        read(fromOffset, maxBytes, firstEntryId, includeHeld = true)

    /**
     * The step sees the log as it stood at [stepEnd]: it is read as if it ended there, so nothing written later changes what a step
     * was judged on. A record still open there is unfinished for this step, whatever becomes of it: a CRI record is the step's it ends
     * in, one of another profile the step's it started in (see LogRow.stepOffset).
     */
    override fun readStepRows(fromOffset: Long, stepEnd: Long, maxBytes: Int, firstEntryId: Int): LogChunk =
        read(fromOffset, maxBytes, firstEntryId, includeHeld = true, stepEnd = stepEnd)

    private fun read(fromOffset: Long, maxBytes: Int, firstEntryId: Int, includeHeld: Boolean, stepEnd: Long? = null): LogChunk {
        require(fromOffset >= 0) { "Log offset must not be negative" }
        // Read before the length: a capture that has ended wrote all it ever will, so the length read next is final.
        val finished = !recording()
        val length = length()
        // Header lookup and record parsing see the same bytes of a historical step.
        val end = if (stepEnd != null) minOf(length, stepEnd) else length
        val atEnd = finished || stepEnd != null
        // Never an empty read of rows nobody could tell apart: an absence check would pass on them.
        val header = if (hasHeader) readHeader(atEnd, end, remember = stepEnd == null) else emptyList()
        if (header == null) throw UnreadableLaneLogException(UNREADABLE_CSV_HEADER_REASON)
        val preamble = preambleRows(header, fromOffset, firstEntryId)
        val requested = maxOf(fromOffset, header.lastOrNull()?.end ?: 0L)
        if (requested >= end) return LogChunk(preamble, requested)
        val window = readWindowAt(requested, end)
        val read = readFrom(window, atEnd, header, maxBytes, firstEntryId + preamble.size, includeHeld)
        // The records still open before such a line settle at it (see recordsSettledByLongLineAt): this step's, and first.
        val chunk = if (window.longLine) withRecordsSettledByLongLineAt(requested, header, firstEntryId + preamble.size, read) else read
        // An end with no record open there (every row returned is whole: a group still open is held, and resumes at its first line).
        if (cri && !includeHeld && endsAtABoundary(chunk, window.start)) rememberBoundary(chunk.endOffset)
        val owned = if (window.start == requested && window.prefix.isEmpty()) {
            chunk
        } else {
            // The rows of the step that starts at the requested offset (see LogRow.stepOffset): a record still open before it (all its
            // lines written before the offset) is not one until it ends after it, so its earlier text never decides a check of this step.
            val rows = chunk.rows.filter { it.stepOffset >= requested }
                .mapIndexed { index, row -> row.copy(entry = row.entry.copy(id = firstEntryId + preamble.size + index)) }
            // A group still held back resumes where it starts, which may lie before the requested offset: never move a reader back.
            chunk.copy(rows = rows, endOffset = maxOf(chunk.endOffset, requested))
        }
        return withPreamble(preamble, owned)
    }

    private fun withPreamble(preamble: List<LogRow>, chunk: LogChunk): LogChunk =
        if (preamble.isEmpty()) chunk else chunk.copy(rows = preamble + chunk.rows)

    /**
     * The rows the parser keeps as raw text among the [header] lines, before the header row, whose line starts at or after [fromOffset]:
     * they resume at the end of the header.
     */
    private fun preambleRows(header: List<TextLine>, fromOffset: Long, firstEntryId: Int): List<LogRow> {
        if (header.isEmpty() || fromOffset >= header.last().end) return emptyList()
        val entries = parseProfileLines(header.map { it.text }, profile, firstEntryId).entries
        return buildList {
            for (entry in entries) {
                val first = entry.sourceStartLine ?: continue
                val line = header.getOrNull((first - 1).toInt())
                if (line != null && line.start >= fromOffset) {
                    val last = header.getOrNull(((entry.sourceEndLine ?: first) - 1).toInt()) ?: line
                    add(LogRow(entry.copy(id = firstEntryId + size), header.last().end, recordEndOffset = last.end, recordStartOffset = line.start))
                }
            }
        }
    }

    /** Whether [chunk], read from [start], ends where no record is open: past its start, every row whole, none held open there. */
    private fun endsAtABoundary(chunk: LogChunk, start: Long): Boolean =
        !chunk.recordOpenAtEnd && chunk.endOffset > start && chunk.rows.all { it.settled }

    private fun readWindowAt(requested: Long, end: Long): ReadWindow {
        // A cursor inside a blank line can be resumed from its start. A cursor inside any other long line points to a fragment.
        val inside = insideLine(requested)
        val blankStart = if (cri && inside) longBlankContaining(requested, end) else null
        val start = blankStart ?: requested
        val fragment = inside && blankStart == null
        val longLine = cri && !fragment && start > 0L && lineLongerThanAReadAt(start, end) && !lineIsBlankAt(start, end)
        val prefix = if (cri && !fragment && !longLine) criResumeLines(start) else emptyList()
        return ReadWindow(start, end, prefix, fragment, longLine)
    }

    private fun insideLine(offset: Long): Boolean =
        offset > 0L && readBytes(file, offset - 1, 1)[0].let { it != LF && it != CR }

    private fun lineStartBefore(offset: Long, floor: Long): Long {
        var end = offset
        while (end > floor) {
            val from = maxOf(floor, end - LINE_SCAN_BYTES)
            val bytes = readBytes(file, from, (end - from).toInt())
            val delimiter = bytes.indexOfLast { it == LF || it == CR }
            if (delimiter >= 0) return from + delimiter + 1
            end = from
        }
        return floor
    }

    private fun longBlankContaining(offset: Long, length: Long): Long? {
        if (!lineIsBlankAt(offset, length)) return null
        val start = lineStartBefore(offset, 0L)
        return start.takeIf { lineLongerThanAReadAt(it, length) && lineIsBlankAt(it, length) }
    }

    /**
     * Whether the line that starts at [offset] reaches past the largest read ([maxRecordWindowBytes]) with no terminator, in a log of
     * [length] bytes.
     */
    private fun lineLongerThanAReadAt(offset: Long, length: Long): Boolean {
        if (length - offset <= maxRecordWindowBytes) return false
        var position = offset
        val limit = offset + maxRecordWindowBytes
        while (position < limit) {
            val bytes = readBytes(file, position, minOf(LINE_SCAN_BYTES.toLong(), limit - position).toInt())
            if (bytes.any { it == LF || it == CR }) return false
            position += bytes.size
        }
        return true
    }

    /** The first byte after a complete blank line, using the same whitespace rule as the CRI parser. */
    private fun blankLineEnd(offset: Long, length: Long, finished: Boolean): Long? {
        if (!lineIsBlankAt(offset, length)) return null
        var position = offset
        while (position < length) {
            val bytes = readBytes(file, position, minOf(LINE_SCAN_BYTES.toLong(), length - position).toInt())
            val delimiter = bytes.indexOfFirst { it == LF || it == CR }
            if (delimiter >= 0) {
                val after = position + delimiter + 1
                if (bytes[delimiter] == LF) return after
                if (after == length) return after.takeIf { finished }
                return after + if (readBytes(file, after, 1)[0] == LF) 1 else 0
            }
            position += bytes.size
        }
        return length.takeIf { finished }
    }

    /** Whether the line at [offset] is blank in a log of [length] bytes: what was written past that never counts. */
    private fun lineIsBlankAt(offset: Long, length: Long): Boolean = java.io.FileInputStream(file).use { stream ->
        stream.channel.position(offset)
        val reader = FirstBytes(stream, length - offset).bufferedReader(Charsets.UTF_8)
        val buffer = CharArray(LINE_SCAN_BYTES)
        var first = offset == 0L
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) break
            for (index in 0 until count) {
                val char = buffer[index]
                if (char == '\n' || char == '\r') return@use true
                if (!char.isWhitespace() && !(first && char == UTF8_BOM)) return@use false
                first = false
            }
        }
        true
    }

    /**
     * [chunk], read from [at] (where a line longer than the largest read starts), with the CRI records still open before that line
     * first. Such a line is longer than a record may be and than the parser holds records back for, so every record open before it is
     * settled at it, as a read of the whole log finds: they are the rows of the step that line starts in ([LogRow.stepOffset] [at]), and
     * the read that ended at it did not return them (see recordRows). They share the end of the first row read from [at], so a reader
     * that pages by rows takes them together.
     */
    private fun withRecordsSettledByLongLineAt(at: Long, header: List<TextLine>, firstEntryId: Int, chunk: LogChunk): LogChunk {
        val lines = criResumeLines(at, trustBoundaryItself = false)
        if (lines.isEmpty()) return chunk
        val settleLine = (header.size + lines.size + 1).toLong()
        // Stands for the long line: as long as the parser's reorder bound, so it settles what is open the way the line itself does.
        val longLine = "x".repeat(MAX_CRI_REORDERED_CHARS + 1)
        val settled = parseProfileLines((header + lines).map { it.text } + longLine, profile, firstEntryId).entries
            .filter { abandonedAtLine(it) == settleLine }
        if (settled.isEmpty()) return chunk
        val end = chunk.rows.firstOrNull()?.endOffset ?: chunk.endOffset
        val rows = settled.mapIndexed { index, entry ->
            val first = ((entry.sourceStartLine ?: settleLine) - 1 - header.size).toInt().coerceIn(lines.indices)
            val last = ((entry.sourceEndLine ?: entry.sourceStartLine ?: settleLine) - 1 - header.size).toInt().coerceIn(first, lines.size - 1)
            LogRow(
                entry.copy(id = firstEntryId + index), end, settled = true, recordStartOffset = lines[first].start,
                recordEndOffset = lines[last].end, stepOffset = at,
            )
        }
        return chunk.copy(rows = rows + chunk.rows.map { it.copy(entry = it.entry.copy(id = it.entry.id + rows.size)) })
    }

    private class ReadWindow(val start: Long, val length: Long, val prefix: List<TextLine>, val fragment: Boolean, val longLine: Boolean)

    private class LineWindow(val lines: List<TextLine>, val cut: Boolean, val firstBuffer: ByteArray, val end: Long)

    private fun readLineWindow(range: ReadWindow, windowBytes: Long, finished: Boolean): LineWindow {
        val lines = ArrayList<TextLine>()
        var start = range.start
        var remaining = windowBytes
        var firstBuffer = ByteArray(0)
        var end = start
        while (start < range.length && remaining > 0) {
            val count = minOf(range.length - start, remaining).toInt()
            end = start + count
            val buffer = readBytes(file, start, count)
            if (start == range.start) firstBuffer = buffer
            val found = splitLines(buffer, start, includeUnterminated = finished && end == range.length)
            lines += found
            val next = found.lastOrNull()?.end ?: start
            if (!cri || end == range.length || windowBytes < maxRecordWindowBytes || !lineLongerThanAReadAt(next, range.length)) break
            val blankEnd = blankLineEnd(next, range.length, finished) ?: break
            lines += TextLine("", next, blankEnd)
            remaining -= next - start + 1
            start = blankEnd
            end = blankEnd
        }
        return LineWindow(lines, end < range.length, firstBuffer, end)
    }

    @Suppress("LongParameterList")
    private fun readFrom(
        range: ReadWindow,
        finished: Boolean,
        header: List<TextLine>,
        maxBytes: Int,
        firstEntryId: Int,
        includeHeld: Boolean,
    ): LogChunk {
        val start = range.start
        val length = range.length
        var windowBytes = maxBytes.toLong().coerceAtLeast(1L)
        val largestWindow = maxRecordWindowBytes
        while (true) {
            val window = readLineWindow(range, windowBytes, finished)
            val cut = window.cut
            // No complete line at or after the cursor. Widen the window before returning any fragments.
            if (cut && windowBytes < largestWindow && window.lines.isEmpty()) {
                windowBytes = minOf(windowBytes * 2, largestWindow)
                continue
            }
            var lines = if (range.prefix.isEmpty()) window.lines else range.prefix + window.lines
            val fragment = lines.isEmpty() && cut
            if (fragment) {
                val text = String(window.firstBuffer, Charsets.UTF_8)
                lines = listOf(TextLine(if (start == 0L) text.removePrefix(UTF8_BOM.toString()) else text, start, window.end))
            }
            if (lines.isEmpty()) return LogChunk(emptyList(), start)
            if (profile.engine == LogFormatEngine.LOGCAT) return logcatRows(lines, firstEntryId, range.fragment).fragments(fragment)
            // A CRI record whose stream's last fragment is a P is not whole yet: quiet never releases it, only its F or the capture's end.
            val liveRelease = finished || (!cri && now() - file.lastModified() >= quietReleaseMs)
            val lastTry = !cut || windowBytes >= largestWindow
            val release = RecordRelease(released = liveRelease || includeHeld, releasedWithoutHeld = liveRelease)
            val jsonOffsets = if (profile.engine == LogFormatEngine.JSON_LINES) JsonRecordByteOffsets(window.firstBuffer, start) else null
            recordRows(header, lines, firstEntryId, release, windowEnd(cut, lastTry, lines.last().end, length), range.fragment, jsonOffsets)
                ?.let { return it.fragments(fragment) }
            // The window held only part of one record: read it again with room for the rest.
            windowBytes = minOf(windowBytes * 2, largestWindow)
        }
    }

    /**
     * The header lines (through the end of the CSV header row as the parser reads it: blank lines and raw-text rows before it, and the
     * lines a quoted field spans); empty while the file has no header yet (its lines are then read as the parser reads them, without
     * one); null when the first [STREAM_HEADER_SCAN_BYTES] of a longer file hold none, so where it ends cannot be told (the same limit the
     * save and the live tab use).
     */
    private fun readHeader(finished: Boolean, length: Long, remember: Boolean): List<TextLine>? {
        // A found header never changes while the file only grows: it is read once, not on every poll.
        foundHeader?.let { if (length >= it.last().end) return it }
        val count = minOf(length, STREAM_HEADER_SCAN_BYTES).toInt()
        val lines = splitLines(readBytes(file, 0L, count), 0L, includeUnterminated = finished && length <= STREAM_HEADER_SCAN_BYTES)
        val end = csvHeaderEndLine(lines.asSequence().map { it.text }, profile, maxLines = Int.MAX_VALUE)?.toInt()
            ?: return if (length <= STREAM_HEADER_SCAN_BYTES) emptyList() else null
        return lines.take(end).also { header ->
            // A historical cutoff can make a partial line look like a header at EOF. Only cache live reads.
            if (remember && header.isNotEmpty()) foundHeader = header
        }
    }

    @Volatile private var foundHeader: List<TextLine>? = null

    /**
     * A Logcat profile has no record lines: one row per line, except the blank lines and separators the Logcat parser skips. With
     * [firstLineFragment] the first line is the rest of one longer than the largest read: its row is a fragment.
     */
    private fun logcatRows(lines: List<TextLine>, firstEntryId: Int, firstLineFragment: Boolean): LogChunk {
        val kept = lines.filter { it.text.isNotBlank() && !it.text.trim().startsWith(LOGCAT_SEPARATOR_PREFIX) }
        val entries = parseProfileLines(kept.map { it.text }, profile, firstEntryId).entries
        val rows = entries.mapIndexedNotNull { index, entry ->
            kept.getOrNull(index)?.let { LogRow(entry, it.end, fragment = firstLineFragment && it === lines[0], recordStartOffset = it.start) }
        }
        return LogChunk(rows, lines.last().end)
    }

    /**
     * The rows of one window's [lines]. The last record is held back (not returned; the chunk ends at its first byte) when it may still grow:
     * at the end of the file while recording and not yet [release]d, and always at the end of a [cut] window, whose next bytes may be more
     * of it. When that record is the window's only one, the window is too small: null asks for a bigger one, unless this is the [lastTry],
     * where it is returned as it stands so a read always moves on. The header's own rows ([preambleRows]) are left out. With
     * [firstLineFragment] the first line is the rest of one longer than the largest read: the rows it is part of are fragments.
     */
    @Suppress("LongParameterList")
    private fun recordRows(
        header: List<TextLine>,
        lines: List<TextLine>,
        firstEntryId: Int,
        release: RecordRelease,
        windowEnd: WindowEnd,
        firstLineFragment: Boolean,
        jsonOffsets: JsonRecordByteOffsets?,
    ): LogChunk? {
        val cut = windowEnd.cut
        val lastTry = windowEnd.lastTry
        val onRecordStart = jsonOffsets?.let { offsets ->
            { line: Long, column: Int -> offsets.add(lines[(line - 1).toInt() - header.size], column) }
        }
        val entries = parseProfileLines((header + lines).map { it.text }, profile, firstEntryId, onRecordStart = onRecordStart).entries
            .filter { entry -> (entry.sourceStartLine ?: Long.MAX_VALUE) > header.size }
            .mapIndexed { index, entry -> entry.copy(id = firstEntryId + index) }
        val spans = recordSpans(entries, header.size, lines.size)
        val open = if (cri) criOpenRows(entries) else null
        // How rows group (share an end a reader resumes from): a CRI record the parser gave up on reaches to the line it was settled
        // at, so a reader that resumes after it is past that line and never reads it again.
        val groupSpans = if (cri) settledSpans(entries, spans, header.size, lines.size) else spans

        // What is held back goes by each row's own lines: a record settled where the next one of its stream starts is whole and never
        // held behind that one (only where readers resume goes by the settling line).
        fun holdFrom(released: Boolean) = if ((released && !cut) || spans.isEmpty()) null else heldGroupStart(entries, spans, open)
        val holdFrom = holdFrom(release.released)
        if (holdFrom == 0 && cut && !lastTry) return null
        val keep = if (holdFrom != null && (holdFrom > 0 || !cut)) holdFrom else entries.size
        // The rows a read without the held ones would not have returned: held (a read that includes them marks them).
        val heldFrom = if (release.released == release.releasedWithoutHeld) keep else holdFrom(release.releasedWithoutHeld) ?: keep
        val selected = rowsThroughSettlingLine(keep, groupSpans, open)
        val unheld = if (heldFrom == keep) selected else rowsThroughSettlingLine(heldFrom, groupSpans, open)
        val rows = rowsOf(entries, spans, groupSpans, lines, selected, open, unheld, firstLineFragment, jsonOffsets?.starts)
        val heldStart = if (keep < entries.size) lines[groupSpans[keep].first].start else null
        return chunkEndingAfter(openRowsAtTheLargestRead(rows, open, holdFrom, allKept = keep == entries.size, windowEnd), heldStart, lines.last().end)
    }

    /** Include settled rows that would otherwise be skipped when a returned record advances the cursor past a held record. */
    private fun rowsThroughSettlingLine(keep: Int, spans: List<IntRange>, open: BooleanArray?): List<Int> {
        val selected = (0 until keep).toMutableList()
        if (open == null || keep == 0 || keep == spans.size) return selected
        var through = selected.maxOf { spans[it].last }
        for (index in keep until spans.size) {
            if (spans[index].first > through) break
            if (!open[index]) {
                selected += index
                through = maxOf(through, spans[index].last)
            }
        }
        return selected
    }

    /**
     * [rows] read up to [lastLineEnd], with the ones from [heldStart] held back (null: none). A row returned may reach past where the held
     * ones start: a record settled by the line that starts the next one of its stream. The read ends after it then (a reader resuming
     * there looks back to the held record's start), never before a row it returned, so a read from its end never returns that row again.
     */
    private fun chunkEndingAfter(rows: List<LogRow>, heldStart: Long?, lastLineEnd: Long): LogChunk {
        if (heldStart == null) return LogChunk(rows, lastLineEnd)
        val endOffset = maxOf(heldStart, rows.maxOfOrNull { it.endOffset } ?: heldStart)
        return LogChunk(rows, endOffset, recordOpenAtEnd = endOffset > heldStart)
    }

    /**
     * [rows] as returned. When all were kept though one is held ([holdFrom]: the largest read, still cut inside an open record), they
     * are returned as they stand so a read moves on. Before a line longer
     * than the largest read, what is open settles at that line, and the read from there returns it whole, so it is left out here;
     * otherwise an open one is a fragment, which no check decides on.
     */
    private fun openRowsAtTheLargestRead(rows: List<LogRow>, open: BooleanArray?, holdFrom: Int?, allKept: Boolean, windowEnd: WindowEnd): List<LogRow> =
        if (open == null || holdFrom == null || !allKept) {
            rows
        } else if (windowEnd.beforeLongLine) {
            rows.filterIndexed { index, _ -> !open[index] }
        } else {
            rows.mapIndexed { index, row -> if (open[index]) row.copy(fragment = true) else row }
        }

    /** How a window that ends at [lastLineEnd] ends; at the largest read, a line longer still may follow: what is open settles at it. */
    private fun windowEnd(cut: Boolean, lastTry: Boolean, lastLineEnd: Long, length: Long) =
        WindowEnd(cut, lastTry, beforeLongLine = cut && lastTry && cri && lineLongerThanAReadAt(lastLineEnd, length) && !lineIsBlankAt(lastLineEnd, length))

    /** How a window ends: [cut] before the end of the log, at the largest read ([lastTry]), and just before a longer line ([beforeLongLine]). */
    private class WindowEnd(val cut: Boolean, val lastTry: Boolean, val beforeLongLine: Boolean)

    /**
     * The [selected] rows; those missing from [unheld] are held. [open]: which CRI rows are still open (null: not CRI). [spans]: each
     * row's own lines; [groupSpans]: the lines it groups by (see [settledSpans]).
     */
    @Suppress("LongParameterList")
    private fun rowsOf(
        entries: List<LogEntry>,
        spans: List<IntRange>,
        groupSpans: List<IntRange>,
        lines: List<TextLine>,
        selected: List<Int>,
        open: BooleanArray?,
        unheld: List<Int>,
        firstLineFragment: Boolean,
        recordStarts: List<Long>?,
    ): List<LogRow> {
        val ends = groupEnds(selected.map(groupSpans::get), selected.size)
        return selected.mapIndexed { position, index ->
            val recordStart = recordStarts?.get(index) ?: lines[spans[index].first].start
            val recordEnd = lines[spans[index].last].end
            // A CRI record ends with its F, or where the parser gave up on it (a later line, maybe a later step's): it is the record of
            // the step it was settled in, so a step's evidence never gains it after that step was judged.
            val settledEnd = lines[groupSpans[index].last].end.takeIf { abandonedAtLine(entries[index]) != null }
            LogRow(
                entries[index].copy(id = entries[0].id + position), lines[ends[position]].end, fragment = firstLineFragment && spans[index].first == 0,
                // A CRI row whose record ended (an F, or a P its stream went on past) is whole, even when it is held behind another
                // stream's open record.
                settled = open != null && !open[index],
                // A CRI record its stream never ended: read as it is once the capture is over, but never a step's evidence.
                unfinished = open != null && open[index],
                recordEndOffset = recordEnd, recordStartOffset = recordStart,
                stepOffset = if (open != null) (settledEnd ?: recordEnd) - 1 else recordStart,
                held = unheld.binarySearch(index) < 0,
            )
        }
    }

    /**
     * [spans] with each CRI record the parser gave up on reaching to the line whose arrival made it give up ([CRI_ABANDONED_FIELD]):
     * it was settled only there, so it groups with every row up to that line.
     */
    private fun settledSpans(entries: List<LogEntry>, spans: List<IntRange>, headerCount: Int, lineCount: Int): List<IntRange> =
        spans.mapIndexed { index, span ->
            abandonedAtLine(entries[index])?.let { line -> span.first..(line - 1 - headerCount).toInt().coerceIn(span.last, lineCount - 1) }
                ?: span
        }

    /** Each row's first and last chunk line (0-based, inclusive). A row that names no line follows the previous one. */
    private fun recordSpans(entries: List<LogEntry>, headerCount: Int, lineCount: Int): List<IntRange> {
        var previousEnd = -1
        return entries.map { entry ->
            val start = entry.sourceStartLine?.let { (it - 1 - headerCount).toInt() } ?: (previousEnd + 1)
            val end = entry.sourceEndLine?.let { (it - 1 - headerCount).toInt() } ?: start
            val first = start.coerceIn(0, lineCount - 1)
            val last = end.coerceIn(first, lineCount - 1)
            previousEnd = last
            first..last
        }
    }

    /**
     * For each of the first [count] rows, the last chunk line of its group: rows whose spans overlap (CRI's interleaved stdout and stderr
     * records) are one group and all end where the group ends. No offset inside a group can resume a read (it would skip the rest of an
     * earlier row's lines, or a later row that started before it), so every row of a group carries the same end and a reader that pages
     * by rows never stops inside one (see [LogRow]).
     */
    private fun groupEnds(spans: List<IntRange>, count: Int): IntArray {
        val ends = IntArray(count)
        var groupStart = 0
        var groupEnd = -1
        for (index in 0..count) {
            if (index == count || (index > 0 && spans[index].first > groupEnd)) {
                for (member in groupStart until index) ends[member] = groupEnd
                groupStart = index
                if (index == count) break
                groupEnd = spans[index].last
            } else {
                groupEnd = maxOf(groupEnd, spans[index].last)
            }
        }
        return ends
    }

    /**
     * The index of the first row of the last record (rows whose spans overlap are one record, as CRI's are) when that record may still
     * grow, else null.
     */
    private fun heldGroupStart(entries: List<LogEntry>, spans: List<IntRange>, open: BooleanArray?): Int? {
        var firstEntry = 0
        var groupEnd = spans[0].last
        for (index in 1 until spans.size) {
            if (spans[index].first > groupEnd) {
                firstEntry = index
                groupEnd = spans[index].last
            } else {
                groupEnd = maxOf(groupEnd, spans[index].last)
            }
        }
        // A CRI stream whose last fragment is a P is still open, however many rows of the other stream follow it: hold from its group.
        // A CRI record that ended (its F) is whole, so a CRI group with no open record is never held.
        if (open != null) return open.indexOfFirst { it }.takeIf { it >= 0 }?.let { groupStartOf(spans, it) }
        val spansLines = groupEnd > spans[firstEntry].first
        val unfinished = profile.engine in UNFINISHED_AS_RAW_ENGINES &&
            entries.subList(firstEntry, entries.size).any { it.recordMetadata?.rawFallback == true }
        return firstEntry.takeIf { recordsMayContinue(profile) || spansLines || unfinished }
    }

    /** The index of the first row of the group (rows whose spans overlap) that row [index] is in. */
    private fun groupStartOf(spans: List<IntRange>, index: Int): Int {
        var start = 0
        var end = spans[0].last
        for (position in 1..index) {
            if (spans[position].first > end) {
                start = position
                end = spans[position].last
            } else {
                end = maxOf(end, spans[position].last)
            }
        }
        return start
    }

    /** A CRI row whose last fragment is a P: the parser closed it because the input ended, or because it held too much (see [criOpenRows]). */
    private fun isOpenCriFragment(entry: LogEntry): Boolean = entry.recordMetadata?.profileFields?.get(CRI_TAG_FIELD) == CRI_PARTIAL_TAG

    /**
     * For each CRI row, whether its record is still open: the parser closed it only because the input ended (its last fragment is a P).
     * A P record the parser gave up on while the input went on ([CRI_ABANDONED_FIELD]: too large, or past its reorder limit while the
     * other stream wrote on) never continues, so it is whole as it stands and holds nothing back.
     */
    private fun criOpenRows(entries: List<LogEntry>): BooleanArray = BooleanArray(entries.size) { index ->
        isOpenCriFragment(entries[index]) && abandonedAtLine(entries[index]) == null
    }

    /** The source line (as the entry's own lines are numbered) whose arrival made the parser give up on [entry]'s record, or null. */
    private fun abandonedAtLine(entry: LogEntry): Long? = entry.recordMetadata?.profileFields?.get(CRI_ABANDONED_FIELD)?.toLongOrNull()

    private fun recordsMayContinue(profile: LogFormatProfile): Boolean =
        (profile.engine == LogFormatEngine.REGEX && profile.multilineStartPattern.isNotBlank()) ||
            profile.joinsContinuations()

    private companion object {
        // completeLength reads the new part of a recording this much at a time.
        const val SETTLE_CHUNK_BYTES = 1 shl 20

        // How far a read widens its window for one record that does not fit (a stack trace, a long quoted CSV field).
        const val MAX_RECORD_WINDOW_BYTES = 8L shl 20

        // How many offsets without an open CRI record a source remembers (see groupBoundaries).
        const val MAX_REMEMBERED_BOUNDARIES = 4_096

        const val CRI_TAG_FIELD = "cri_tag"
        const val CRI_PARTIAL_TAG = "P"

        // Engines that close a record themselves: what they keep as raw text at the end of a read may be a record still being written.
        val UNFINISHED_AS_RAW_ENGINES = setOf(LogFormatEngine.CSV, LogFormatEngine.JSON_LINES)
    }
}

/**
 * The index of the first line of the CRI group open after the last of [lines] (each line's stream and whether it is a `P`; null for a
 * line that is no CRI line), or `lines.size` when no record is open there. See TextProfileLaneLogSource.criResumeOffset.
 */
private fun criGroupStart(lines: List<Pair<String, Boolean>?>): Int {
    var point = lines.size
    while (true) {
        val earliest = CRI_STREAM_NAMES.mapNotNull { openRecordStart(lines, point, it) }.minOrNull() ?: return point
        if (earliest >= point) return point
        point = earliest
    }
}

/** The index of the first line of [stream]'s record open at [point] (its last line before it is a `P`), or null when none is open. */
private fun openRecordStart(lines: List<Pair<String, Boolean>?>, point: Int, stream: String): Int? {
    val last = (point - 1 downTo 0).firstOrNull { lines[it]?.first == stream } ?: return null
    if (lines[last]?.second != true) return null
    // Back through the stream's own P lines to the F that ended its record before (the other stream's lines are skipped).
    val ended = (last - 1 downTo 0).firstOrNull { lines[it]?.first == stream && lines[it]?.second == false }
    return ((ended ?: -1) + 1..last).first { lines[it]?.first == stream }
}

private val CRI_STREAM_NAMES = listOf("stdout", "stderr")

/**
 * Whether no CRI record from before [lines] can still be open at line [point], where none of theirs is: each stream ended a record
 * between the two, or they hold more finished records than the parser holds back for an open one (it gave up on it then). [tags]: each
 * line's stream and whether it is a `P`.
 */
private fun criNothingOpenBefore(lines: List<TextLine>, tags: List<Pair<String, Boolean>?>, point: Int): Boolean {
    if (CRI_STREAM_NAMES.all { stream -> (0 until point).any { tags[it]?.first == stream } }) return true
    val finished = (0 until point).filter { tags[it]?.second != true && lines[it].text.isNotBlank() }
    return finished.size > MAX_CRI_REORDERED_RECORDS || finished.sumOf { lines[it].text.length.toLong() } > MAX_CRI_REORDERED_CHARS
}

/** The first [left] bytes of [source]. */
private class FirstBytes(source: java.io.InputStream, private var left: Long) : java.io.FilterInputStream(source) {
    override fun read(): Int {
        if (left <= 0L) return -1
        return super.read().also { if (it >= 0) left-- }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left <= 0L) return -1
        return super.read(buffer, offset, minOf(length.toLong(), left).toInt()).also { if (it > 0) left -= it }
    }
}

/** Whether a read releases the last record: [released] for this read, [releasedWithoutHeld] for one that does not include held rows. */
private class RecordRelease(val released: Boolean, val releasedWithoutHeld: Boolean)

/** This chunk with every row marked a [LogRow.fragment] when [fragment]. */
private fun LogChunk.fragments(fragment: Boolean): LogChunk =
    if (fragment) copy(rows = rows.map { it.copy(fragment = true) }, recordOpenAtEnd = true) else this

/** Complete lines of [buffer] (which starts at file offset [base]); a byte-order mark at the start of the file is dropped. */
private fun splitLines(buffer: ByteArray, base: Long, includeUnterminated: Boolean): List<TextLine> {
    val lines = ArrayList<TextLine>()
    var lineStart = 0
    var index = 0

    fun emit(textEnd: Int, next: Int) {
        var text = String(buffer, lineStart, textEnd - lineStart, Charsets.UTF_8)
        if (base + lineStart == 0L) text = text.removePrefix(UTF8_BOM.toString())
        lines += TextLine(text, base + lineStart, base + next)
        lineStart = next
    }
    while (index < buffer.size) {
        when (buffer[index]) {
            LF -> {
                emit(index, index + 1)
                index++
            }
            CR -> when {
                index + 1 < buffer.size -> {
                    val next = if (buffer[index + 1] == LF) index + 2 else index + 1
                    emit(index, next)
                    index = next
                }
                // A CR at the very end may be the first half of a CRLF: the line is complete only when the capture has ended.
                includeUnterminated -> {
                    emit(index, index + 1)
                    index++
                }
                else -> index++
            }
            else -> index++
        }
    }
    if (includeUnterminated && lineStart < buffer.size) emit(buffer.size, buffer.size)
    return lines
}

/** What a stream target's log is. Chosen by [streamLaneLogKind]; [streamLaneLogSource] builds its source. */
internal sealed interface StreamLaneLogKind {
    /** A DLT recording of storage-header frames. */
    data object Dlt : StreamLaneLogKind

    /** A live text recording read with [profile]. */
    data class Text(val profile: LogFormatProfile) : StreamLaneLogKind

    /** A log that is complete only when the capture ends. */
    data object CompleteFile : StreamLaneLogKind

    /**
     * A DLT script's file that has no first bytes yet: whether it is storage-header frames (live) or a complete file is decided by its
     * first four bytes when they arrive ([PendingDltLaneLogSource]). A script quiet at the start keeps its live log until then.
     */
    data object PendingDlt : StreamLaneLogKind
}

/** The source of [kind] over [file]; [recording] says the capture is still writing it (a text source holds back an unfinished record). */
internal fun streamLaneLogSource(kind: StreamLaneLogKind, file: File, recording: () -> Boolean): LaneLogSource = when (kind) {
    StreamLaneLogKind.Dlt -> DltLaneLogSource(file)
    is StreamLaneLogKind.Text -> TextProfileLaneLogSource(file, kind.profile, recording)
    StreamLaneLogKind.CompleteFile -> CompleteFileLaneLogSource()
    StreamLaneLogKind.PendingDlt -> PendingDltLaneLogSource(file)
}

/**
 * What the log of a stream capture is. This mirrors the output choice in `AppState.startDltCaptureTab` and `startScriptCaptureTab`
 * (`StreamCaptureOutput`): a DLT TCP capture is decoded frames written as storage-header frames; a script capture whose profile is DLT or
 * metadata JSON is a complete file ([StreamLaneLogKind.CompleteFile]); any other script profile is live text. The two places must agree.
 *
 * A script capture's file is the script's stdout copied byte for byte as it arrives, so a DLT profile's file is live too, but only the
 * bytes say what they are: storage-header frames, raw frames, or DLT Viewer text. Pass the [recording] file once the script has written
 * its first bytes, and a DLT script file that starts with the storage magic is read as frames ([StreamLaneLogKind.Dlt]); any other start
 * is a complete file. A [recording] without its first four bytes yet is [StreamLaneLogKind.PendingDlt]: decided when they arrive. Without a
 * [recording] (the target catalog, before any capture) it is a complete file.
 */
internal fun streamLaneLogKind(kind: StreamCaptureKind, profile: LogFormatProfile, recording: File? = null): StreamLaneLogKind = when {
    kind == StreamCaptureKind.DLT_TCP -> StreamLaneLogKind.Dlt
    profile.engine == LogFormatEngine.DLT -> when {
        recording == null -> StreamLaneLogKind.CompleteFile
        !hasDltMagicBytes(recording) -> StreamLaneLogKind.PendingDlt
        startsWithDltStorageMagic(recording) -> StreamLaneLogKind.Dlt
        else -> StreamLaneLogKind.CompleteFile
    }
    profile.engine == LogFormatEngine.METADATA_JSON -> StreamLaneLogKind.CompleteFile
    else -> StreamLaneLogKind.Text(profile)
}

private val DLT_STORAGE_MAGIC = byteArrayOf('D'.code.toByte(), 'L'.code.toByte(), 'T'.code.toByte(), 1)

private fun hasDltMagicBytes(file: File): Boolean = file.isFile && file.length() >= DLT_MAGIC_BYTES

private fun startsWithDltStorageMagic(file: File): Boolean = runCatching {
    file.isFile && file.length() >= DLT_MAGIC_BYTES && readBytes(file, 0L, DLT_MAGIC_BYTES).contentEquals(DLT_STORAGE_MAGIC)
}.getOrDefault(false)
