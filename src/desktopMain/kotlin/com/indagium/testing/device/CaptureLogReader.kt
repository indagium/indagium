package com.indagium.testing.device

import com.indagium.model.LogEntry
import com.indagium.utils.RegexEvaluationContext
import com.indagium.utils.containsPattern
import com.indagium.utils.isValidRegexPattern
import com.indagium.utils.parseLogcatLines
import java.io.File
import java.io.RandomAccessFile

// Reads rows out of a growing logcat file a capture recorder is appending to. Everything is addressed by BYTE
// OFFSET into the file: an offset is the file length at some moment (a "marker"), and reading from it returns the
// complete rows written after it. A row still being written (no newline yet) is never returned; the offset after
// the last complete row is, so the next read picks the row up whole.

private const val DEFAULT_CHUNK_BYTES = 1024 * 1024
private const val NEWLINE = '\n'.code.toByte()
private const val CARRIAGE_RETURN = '\r'.code.toByte()

/**
 * One complete row and the offset a read resumes from after it (the first byte after it). Rows that share an [endOffset] are one group
 * (CRI's interleaved stdout and stderr records): resuming from that offset continues after ALL of them, so a reader that stops after a
 * number of rows takes the rest of the group too (see [takesRow]).
 */
internal data class LogRow(
    val entry: LogEntry,
    val endOffset: Long,
    /** A piece of a line longer than the largest read (taken as it is so a read moves on): shown by a read, never a verdict's match. */
    val fragment: Boolean = false,
    /**
     * The row is whole even while the source holds it back (a CRI stream's ended record, held behind another stream's open one): a check
     * at its deadline can judge it without waiting for the source to release it.
     */
    val settled: Boolean = false,
    /**
     * Where the row's own record ends. [endOffset] is its group's end (see StreamLaneLogSources.groupEnds): a CRI record of the other
     * stream that opened inside it can end much later. A reader that asks which records ended by some offset (a step's excerpt) reads
     * this one.
     */
    val recordEndOffset: Long = endOffset,
    /** The record's first byte, including across reads of a held record as it grows. */
    val recordStartOffset: Long,
    /**
     * An offset in the row's record that says which step it belongs to: the step whose range `[start, end)` holds it. A CRI record is the
     * step's it ended in (its last byte, or for one the parser gave up on, the last byte of the line that made it give up: the record was
     * settled only then), whatever the other stream still has open; a record of another profile is the step's it started in, so one
     * released after a quiet spell and continued in a later step stays in the step that saw it. By default its last byte.
     */
    val stepOffset: Long = recordEndOffset - 1,
    /** Returned only because the read includes held rows: the source still holds it back. Whole all the same when [settled]. */
    val held: Boolean = false,
    /**
     * A CRI record its stream never ended (its last fragment is a P): once the capture is over it is read as it stands, but it was
     * still being written when every step judged, so it is no step's evidence ([isStepEvidence]) then either.
     */
    val unfinished: Boolean = false,
)

/** Whether [row] belongs to the step whose range ends (exclusive) at [upper]; see [LogRow.stepOffset]. */
internal fun inStepBefore(row: LogRow, upper: Long): Boolean = row.stepOffset < upper

/**
 * Whether [row], read with the held rows, is evidence of the step whose range ends (exclusive) at [upper]: its record is whole (a record
 * still being written is not, even one the source holds back) and belongs to that step ([inStepBefore]).
 */
internal fun isStepEvidence(row: LogRow, upper: Long): Boolean = !row.unfinished && !(row.held && !row.settled) && inStepBefore(row, upper)

/**
 * Whether a reader that already holds [taken] of the [wanted] rows and stands at [cursor] must still take [row]: while it has fewer than
 * it wants, and after that only for the rest of the group it is in (rows that end at [cursor]), which a read from [cursor] would skip.
 */
internal fun takesRow(row: LogRow, taken: Int, wanted: Int, cursor: Long): Boolean = taken < wanted || row.endOffset == cursor

/**
 * [rows] are the complete rows read; [endOffset] is where the next read must start. [recordOpenAtEnd]: a record is still open there
 * (a CRI read that returned a record settled by a line after the start of one it holds back), so the end is no record boundary.
 */
internal data class LogChunk(val rows: List<LogRow>, val endOffset: Long, val recordOpenAtEnd: Boolean = false)

/** How a row's tag is written, which decides what a tag filter matches (see [LogRowMatcher]). */
internal enum class LaneTagStyle {
    /** A plain tag, compared as a whole (logcat, and every text profile's tag column). */
    LOGCAT,

    /** DLT's `ECU/APID/CTID`: a filter may also name a trailing part of it. */
    DLT,
}

/**
 * Where the engine reads the rows of a lane from: byte offsets into the lane's recorded log, complete rows only (see [CaptureLogReader]).
 * [LogcatLaneLogSource] reads raw logcat; the stream targets' sources are in `StreamLaneLogSources.kt`.
 */
internal interface LaneLogSource {
    /** False when the log is not there (not recorded, or deleted with the run's evidence). */
    val isAvailable: Boolean

    /** How the rows' tags are written; a tag filter is matched accordingly. */
    val tagStyle: LaneTagStyle get() = LaneTagStyle.LOGCAT

    /** What the rows are, as an untrusted-data envelope's `source` names it: `logcat`, `dlt` or `log` (a script capture's profile). */
    val dataSource: String get() = "logcat"

    /** The log's size in bytes right now, 0 when it is not there. */
    fun length(): Long

    /**
     * The log's size up to the end of its last complete record: what a marker taken now should be, so that a record still being written
     * counts as written after the marker. The default, [length], is right for a source whose writer always ends on a record.
     */
    fun completeLength(): Long = length()

    /** Reads up to [maxBytes] of complete rows starting at [fromOffset]; empty when nothing complete has been written yet. */
    fun readRows(fromOffset: Long, maxBytes: Int = DEFAULT_CHUNK_BYTES, firstEntryId: Int = 1): LogChunk

    /**
     * False while the source cannot yet tell whether its rows can be read live (a DLT script's file before its first bytes): it reads no
     * rows then, which proves nothing about what the script will write.
     */
    val knowsItReadsLive: Boolean get() = true

    /**
     * [readRows], but a last record held back because it may still grow is returned as it stands (complete lines only). It only tells a
     * check at its deadline that a held record may matter: the verdict waits until [readRows] releases that record whole (see
     * LaneLogWatcher). Its offsets are not record boundaries to read on from.
     */
    fun readRowsIncludingHeld(fromOffset: Long, maxBytes: Int = DEFAULT_CHUNK_BYTES, firstEntryId: Int = 1): LogChunk =
        readRows(fromOffset, maxBytes, firstEntryId)

    /**
     * What a step's evidence (the judge's or a comparison's slice, an issue's excerpt) reads from [fromOffset] for the step that ends at
     * [stepEnd]: [readRowsIncludingHeld], with every record as it stood at the step's end. A record of a profile whose records continue
     * over lines keeps only the lines written before [stepEnd]: a continuation a later step wrote is never evidence of this one.
     */
    fun readStepRows(fromOffset: Long, stepEnd: Long, maxBytes: Int = DEFAULT_CHUNK_BYTES, firstEntryId: Int = 1): LogChunk =
        readRowsIncludingHeld(fromOffset, maxBytes, firstEntryId)
}

/** The rows of a raw logcat file a capture recorder appends to. */
internal class LogcatLaneLogSource(private val file: File) : LaneLogSource {
    private val reader = CaptureLogReader(file)

    override val isAvailable: Boolean get() = file.isFile

    override fun length(): Long = reader.length()

    override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk = reader.readRows(fromOffset, maxBytes, firstEntryId)
}

internal class CaptureLogReader(private val file: File) {
    fun length(): Long = if (file.isFile) file.length() else 0L

    /** Reads up to [maxBytes] of complete rows starting at [fromOffset]; empty when nothing complete has been written yet. */
    fun readRows(fromOffset: Long, maxBytes: Int = DEFAULT_CHUNK_BYTES, firstEntryId: Int = 1): LogChunk {
        require(fromOffset >= 0) { "Log offset must not be negative" }
        val length = length()
        if (fromOffset >= length) return LogChunk(emptyList(), fromOffset)
        val toRead = minOf(length - fromOffset, maxBytes.toLong()).toInt()
        val buffer = ByteArray(toRead)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(fromOffset)
            raf.readFully(buffer)
        }
        // Only whole rows: cut at the last newline. A single row longer than the whole window is taken as it is.
        val lastNewline = buffer.lastIndexOf(NEWLINE)
        val usable = if (lastNewline >= 0) lastNewline + 1 else if (toRead >= maxBytes) toRead else 0
        if (usable == 0) return LogChunk(emptyList(), fromOffset)
        val lines = ArrayList<String>()
        val starts = ArrayList<Long>()
        val ends = ArrayList<Long>()
        var lineStart = 0
        for (index in 0 until usable) {
            val atEnd = buffer[index] == NEWLINE || index == usable - 1
            if (!atEnd) continue
            var lineEnd = if (buffer[index] == NEWLINE) index else index + 1
            if (lineEnd > lineStart && buffer[lineEnd - 1] == CARRIAGE_RETURN) lineEnd--
            val text = String(buffer, lineStart, lineEnd - lineStart, Charsets.UTF_8)
            // The parser skips blank rows and the "--------- beginning of" separators; skipping them here keeps rows and entries 1:1.
            if (text.isNotBlank() && !text.trim().startsWith("-----")) {
                lines += text
                starts += fromOffset + lineStart
                ends += fromOffset + index + 1
            }
            lineStart = index + 1
        }
        val entries = parseLogcatLines(lines.asSequence(), firstEntryId)
        return LogChunk(entries.mapIndexed { i, entry -> LogRow(entry, ends[i], recordStartOffset = starts[i]) }, fromOffset + usable)
    }
}

/**
 * Matches a parsed row by an optional tag (compared ignoring case) and a regular expression applied to the message
 * with strict regex semantics (case-sensitive unless the pattern says `(?i)`). One instance serves one operation, so
 * the backtracking budget of [RegexEvaluationContext] is per operation.
 *
 * With [LaneTagStyle.LOGCAT] the tag must equal the row's tag. With [LaneTagStyle.DLT] it may also name a trailing part of the
 * row's `ECU/APID/CTID`: `APID/CTID` or `CTID`. The parts are whole (`TID` does not match `CTID`). A filter that starts or ends
 * with `/`, or has an empty part (`//`), only ever equals the whole tag. The row's tag leaves out an empty part (`APID/CTID` with no
 * ECU, `ECU/APID` with no context, `DLT` with none of the three), and a tag that does carry an empty part (`ECU//CTID`) still
 * matches its trailing parts (`CTID`).
 */
internal class LogRowMatcher(regex: String?, private val tag: String?, style: LaneTagStyle = LaneTagStyle.LOGCAT) {
    private val pattern = regex?.takeIf { it.isNotEmpty() }
    private val context = RegexEvaluationContext()

    // "/<tag>" when a DLT row's tag may end with the filter as its trailing parts; null when the filter can only equal the whole tag.
    private val trailingPartSuffix: String? =
        tag?.takeIf { style == LaneTagStyle.DLT && it.isNotEmpty() && !it.startsWith('/') && !it.endsWith('/') && !it.contains("//") }
            ?.let { "/$it" }

    init {
        require(pattern == null || isValidRegexPattern(pattern, ignoreCase = false)) { "Invalid regular expression: $regex" }
    }

    /** Matches a complete row that can decide a verdict. */
    fun matchesWhole(row: LogRow): Boolean = !row.unfinished && matchesAsItStands(row)

    /** An open record can start the grace wait while the source still holds it. */
    fun matchesAsItStands(row: LogRow): Boolean = !row.fragment && (!row.unfinished || row.held) && matches(row.entry)

    fun matches(entry: LogEntry): Boolean {
        if (tag != null && !tagMatches(entry.tag)) return false
        return pattern == null || containsPattern(entry.msg, pattern, regex = true, ignoreCase = false, regexContext = context)
    }

    private fun tagMatches(rowTag: String): Boolean =
        rowTag.equals(tag, ignoreCase = true) || (trailingPartSuffix != null && rowTag.endsWith(trailingPartSuffix, ignoreCase = true))
}
