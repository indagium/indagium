package com.indagium.testing.device

import com.indagium.capture.DltFrameSearch
import com.indagium.capture.STREAM_HEADER_SCAN_BYTES
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.findDltStorageFrame
import com.indagium.capture.streamHasHeader
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.utils.csvHeaderEndLine
import com.indagium.utils.joinsContinuations
import com.indagium.utils.parseDltContent
import com.indagium.utils.parseProfileLines
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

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
private const val LF = '\n'.code.toByte()
private const val CR = '\r'.code.toByte()
private const val DLT_MAGIC_BYTES = 4

// A storage-header frame is at most the 16-byte storage header plus the largest declared length (a 16-bit field).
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
        val rows = entries.zip(frames) { entry, frame -> LogRow(entry, fromOffset + frame.start + frame.size) }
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
 * - **Limits.** A read must start at a record boundary: an offset taken in the middle of a multi-line record reads its continuation lines
 *   as records of their own. Rows carry the line numbers of the chunk, not of the file.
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
     * Logcat profile, else the end of the last settled record, by the same rule a read holds back a record that may still grow (see the
     * class). So a marker never lands inside a CSV row with an open quote, a multi-line regex record or a CRI line still being joined; a
     * read from the marker starts at that record's first line. Each call reads only what was written since the last one.
     */
    override fun completeLength(): Long {
        val finished = !recording()
        val length = length()
        if (finished || length == 0L) return length
        return if (profile.engine == LogFormatEngine.LOGCAT) completeLineLength(length) else settledRecordLength(length)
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

    private fun read(fromOffset: Long, maxBytes: Int, firstEntryId: Int, includeHeld: Boolean): LogChunk {
        require(fromOffset >= 0) { "Log offset must not be negative" }
        // Read before the length: a capture that has ended wrote all it ever will, so the length read next is final.
        val finished = !recording()
        val length = length()
        // Never an empty read of rows nobody could tell apart: an absence check would pass on them.
        val header = if (hasHeader) readHeader(finished, length) else emptyList()
        if (header == null) throw UnreadableLaneLogException(UNREADABLE_CSV_HEADER_REASON)
        val preamble = preambleRows(header, fromOffset, firstEntryId)
        val start = maxOf(fromOffset, header.lastOrNull()?.end ?: 0L)
        if (start >= length) return LogChunk(preamble, start)
        // A read that starts inside a line (after a piece of one longer than the largest read) gets the rest of it: a fragment too.
        val startsInsideLine = start > 0L && readBytes(file, start - 1, 1)[0].let { it != LF && it != CR }
        return withPreamble(preamble, readFrom(start, length, finished, header, maxBytes, firstEntryId + preamble.size, includeHeld, startsInsideLine))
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
        return entries.filter { entry -> entry.sourceStartLine?.let { header.getOrNull((it - 1).toInt())?.start }?.let { it >= fromOffset } == true }
            .mapIndexed { index, entry -> LogRow(entry.copy(id = firstEntryId + index), header.last().end) }
    }

    @Suppress("LongParameterList")
    private fun readFrom(
        start: Long,
        length: Long,
        finished: Boolean,
        header: List<TextLine>,
        maxBytes: Int,
        firstEntryId: Int,
        includeHeld: Boolean,
        startsInsideLine: Boolean,
    ): LogChunk {
        var windowBytes = maxBytes.toLong().coerceAtLeast(1L)
        while (true) {
            val window = minOf(length - start, windowBytes).toInt()
            val cut = start + window < length
            val buffer = readBytes(file, start, window)
            var lines = splitLines(buffer, start, includeUnterminated = finished && !cut)
            var fragment = false
            if (lines.isEmpty() && cut) {
                // One line longer than the window: read it again with room for the rest, up to the largest read. A line longer still
                // is taken as it is, so a read always moves on, but its pieces are fragments a check never decides on.
                if (windowBytes < maxRecordWindowBytes) {
                    windowBytes = minOf(windowBytes * 2, maxRecordWindowBytes)
                    continue
                }
                lines = listOf(TextLine(String(buffer, Charsets.UTF_8), start, start + window))
                fragment = true
            }
            if (lines.isEmpty()) return LogChunk(emptyList(), start)
            if (profile.engine == LogFormatEngine.LOGCAT) return logcatRows(lines, firstEntryId, startsInsideLine).fragments(fragment)
            val release = finished || includeHeld || now() - file.lastModified() >= quietReleaseMs
            val lastTry = !cut || windowBytes >= maxRecordWindowBytes
            recordRows(header, lines, firstEntryId, release, cut, lastTry, startsInsideLine)?.let { return it.fragments(fragment) }
            // The window held only part of one record: read it again with room for the rest.
            windowBytes = minOf(windowBytes * 2, maxRecordWindowBytes)
        }
    }

    /**
     * The header lines (through the end of the CSV header row as the parser reads it: blank lines and raw-text rows before it, and the
     * lines a quoted field spans); empty while the file has no header yet (its lines are then read as the parser reads them, without
     * one); null when the first [STREAM_HEADER_SCAN_BYTES] of a longer file hold none, so where it ends cannot be told (the same limit the
     * save and the live tab use).
     */
    private fun readHeader(finished: Boolean, length: Long): List<TextLine>? {
        // A found header never changes while the file only grows: it is read once, not on every poll.
        foundHeader?.let { if (length >= it.last().end) return it }
        val count = minOf(length, STREAM_HEADER_SCAN_BYTES).toInt()
        val lines = splitLines(readBytes(file, 0L, count), 0L, includeUnterminated = finished && length <= STREAM_HEADER_SCAN_BYTES)
        val end = csvHeaderEndLine(lines.asSequence().map { it.text }, profile, maxLines = Int.MAX_VALUE)?.toInt()
            ?: return if (length <= STREAM_HEADER_SCAN_BYTES) emptyList() else null
        return lines.take(end).also { header -> foundHeader = header.takeIf { it.isNotEmpty() } }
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
            kept.getOrNull(index)?.let { LogRow(entry, it.end, fragment = firstLineFragment && it === lines[0]) }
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
        release: Boolean,
        cut: Boolean,
        lastTry: Boolean,
        firstLineFragment: Boolean,
    ): LogChunk? {
        val entries = parseProfileLines((header + lines).map { it.text }, profile, firstEntryId).entries
            .filter { entry -> (entry.sourceStartLine ?: Long.MAX_VALUE) > header.size }
            .mapIndexed { index, entry -> entry.copy(id = firstEntryId + index) }
        val spans = recordSpans(entries, header.size, lines.size)
        val holdFrom = if ((release && !cut) || spans.isEmpty()) null else heldGroupStart(entries, spans)
        if (holdFrom == 0 && cut && !lastTry) return null
        val keep = if (holdFrom != null && (holdFrom > 0 || !cut)) holdFrom else entries.size
        val ends = groupEnds(spans, keep)
        val rows = ArrayList<LogRow>(keep)
        for (index in 0 until keep) {
            // A CRI row whose stream ended its record (an F) is whole, even when it is held behind another stream's open record.
            val settled = profile.engine == LogFormatEngine.CRI && !isOpenCriFragment(entries[index])
            rows += LogRow(entries[index], lines[ends[index]].end, fragment = firstLineFragment && spans[index].first == 0, settled = settled)
        }
        val endOffset = if (keep < entries.size) lines[spans[keep].first].start else lines.last().end
        return LogChunk(rows, endOffset)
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
    private fun heldGroupStart(entries: List<LogEntry>, spans: List<IntRange>): Int? {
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
        val spansLines = groupEnd > spans[firstEntry].first
        val unfinished = profile.engine in UNFINISHED_AS_RAW_ENGINES &&
            entries.subList(firstEntry, entries.size).any { it.recordMetadata?.rawFallback == true }
        val last = firstEntry.takeIf { recordsMayContinue(profile) || spansLines || unfinished }
        // A CRI stream whose last fragment is a P is still open, however many rows of the other stream follow it: hold from its group.
        val open = if (profile.engine == LogFormatEngine.CRI) entries.indexOfFirst(::isOpenCriFragment).takeIf { it >= 0 } else null
        return listOfNotNull(last, open?.let { groupStartOf(spans, it) }).minOrNull()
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

    /** A CRI row the parser closed only because the input ended: its stream's last fragment is a P, so more of it may follow. */
    private fun isOpenCriFragment(entry: LogEntry): Boolean = entry.recordMetadata?.profileFields?.get(CRI_TAG_FIELD) == CRI_PARTIAL_TAG

    private fun recordsMayContinue(profile: LogFormatProfile): Boolean =
        profile.engine == LogFormatEngine.CRI ||
            (profile.engine == LogFormatEngine.REGEX && profile.multilineStartPattern.isNotBlank()) ||
            profile.joinsContinuations()

    private companion object {
        // completeLength reads the new part of a recording this much at a time.
        const val SETTLE_CHUNK_BYTES = 1 shl 20

        // How far a read widens its window for one record that does not fit (a stack trace, a long quoted CSV field).
        const val MAX_RECORD_WINDOW_BYTES = 8L shl 20

        const val CRI_TAG_FIELD = "cri_tag"
        const val CRI_PARTIAL_TAG = "P"

        // Engines that close a record themselves: what they keep as raw text at the end of a read may be a record still being written.
        val UNFINISHED_AS_RAW_ENGINES = setOf(LogFormatEngine.CSV, LogFormatEngine.JSON_LINES)
    }
}

/** This chunk with every row marked a [LogRow.fragment] when [fragment]. */
private fun LogChunk.fragments(fragment: Boolean): LogChunk = if (fragment) copy(rows = rows.map { it.copy(fragment = true) }) else this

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
