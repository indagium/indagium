package com.indagium.capture

import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader

/*
 * The "Mark issue" markers of a DLT or script recording in an archive. A marker is an ordinary Note whose header names the tab rows
 * of its window (CaptureMarkerCodec.kt); a stream archive carries, next to the notes, the same export-local row numbers a Logcat
 * archive does ([CaptureArchiveMarker]), which the import uses to point the marker's LogRef at the reopened rows.
 */

/** One marker of the notes being saved: its Note and the tab rows (ids, both inclusive) of its window. */
data class StreamMarkerWindow(
    val noteBlockId: String,
    val firstRow: Int,
    val lastRow: Int,
)

/**
 * The markers of the notes being saved ([windows]) and, for a cut, the record of every tab row in tab order ([rowIds], [rowRecords]:
 * -1 for a row that maps to no record, [HEADER_ROW] for one inside the header lines every cut starts with). A cut reopens as the header's
 * rows and then the rows of its records, in this order, so a marker's export-local row numbers are counted over them
 * ([archiveMarkersFor]): one record can hold several rows (CRI output whose streams interleave), and a CSV's header lines can hold rows
 * kept as raw text before the header row.
 */
class StreamMarkers internal constructor(
    val windows: List<StreamMarkerWindow>,
    internal val rowIds: IntArray,
    internal val rowRecords: IntArray,
) {
    companion object {
        val NONE = StreamMarkers(emptyList(), IntArray(0), IntArray(0))

        /** [rowRecords] of a row inside the header lines: every cut copies it. */
        internal const val HEADER_ROW = -2
    }
}

/**
 * The markers in [notes] that have a window, and the record of [index] every one of [rows] maps to. [rows] are the tab's rows as the
 * user sees them: a text row with a source line belongs to the record that line is in (or to the header, for a line among its
 * [StreamRecordIndex.headerLines]); a row without one (the Logcat profile's) to the record of the line [rowLines] gives for its position
 * (read only when there are markers; null: such rows map to no record); a DLT frame row is the next record, in order (every row but the
 * parser's "skipped bytes" rows, which stand for no frame; a frame need not carry an ECU id). Without [cut] (a whole recording, saved
 * verbatim, reopens as the tab's rows) no row is mapped.
 */
fun streamMarkerWindows(
    notes: Annotations?,
    rows: List<LogEntry>,
    index: StreamRecordIndex,
    dlt: Boolean,
    rowLines: (() -> LongArray)? = null,
    cut: Boolean = true,
): StreamMarkers {
    val windows = notes?.blocks.orEmpty().filterIsInstance<AnnBlock.Note>().mapNotNull { note ->
        val header = parseMarkerHeader(note.text) ?: return@mapNotNull null
        val first = header.firstOrdinal
        val last = header.lastOrdinal
        if (first == null || last == null) null else StreamMarkerWindow(note.id, first, last)
    }
    if (windows.isEmpty()) return StreamMarkers.NONE
    if (!cut) return StreamMarkers(windows, IntArray(0), IntArray(0))
    val lines = if (dlt || rows.all { it.sourceStartLine != null }) null else rowLines?.invoke()
    val rowIds = IntArray(rows.size)
    val rowRecords = IntArray(rows.size)
    var frames = 0
    for ((position, row) in rows.withIndex()) {
        val record = when {
            !dlt -> (row.sourceStartLine ?: lines?.getOrNull(position))?.let { line ->
                if (line <= index.headerLines) StreamMarkers.HEADER_ROW else index.recordIndexForLine(line)
            }
            !isDltFrameRow(row) -> null
            else -> (frames++).takeIf { it < index.size }
        }
        rowIds[position] = row.id
        rowRecords[position] = record ?: -1
    }
    return StreamMarkers(windows, rowIds, rowRecords)
}

/** The row the DLT parser adds for bytes it skipped (`LogEntry(id, "", W, "RAW", ...)`): it stands for no frame. */
private fun isSkippedBytesRow(row: LogEntry): Boolean =
    row.tag == "RAW" && row.level == LogLevel.W && row.dltTimestampSource == null && row.dltEcuId == null && row.dltAppId == null

/** True for a DLT tab row that stands for a frame: the n-th such row is record n-1 of the recording's DLT record index. */
internal fun isDltFrameRow(row: LogEntry): Boolean = !isSkippedBytesRow(row)

/**
 * The source line of each row the Logcat parser makes of [recording]'s first [limitBytes], in order: it makes one row of every line
 * but the blank ones and the `-----` separators (`parseLogcatLines`). Lines end like the record index's (LF, CRLF, a lone CR). At most
 * [maxRows] entries.
 */
fun logcatRowLines(recording: File, limitBytes: Long, maxRows: Int): LongArray {
    val lines = LongArray(maxRows)
    var count = 0
    var line = 0L
    BoundedLineReader(recording, limitBytes).use { reader ->
        while (count < maxRows) {
            val text = reader.readLine() ?: break
            line++
            val trimmed = (if (line == 1L) text.removePrefix("\uFEFF") else text).trim()
            if (trimmed.isEmpty() || trimmed.startsWith(LOGCAT_SEPARATOR)) continue
            lines[count++] = line
        }
    }
    return if (count == lines.size) lines else lines.copyOf(count)
}

private const val LOGCAT_SEPARATOR = "-----"

/** Reads the lines of the first [limitBytes] of [file] (a line cut by the limit counts as one). */
private class BoundedLineReader(file: File, limitBytes: Long) : AutoCloseable {
    private val stream = file.inputStream()
    private val reader = BufferedReader(InputStreamReader(LimitedStream(stream, limitBytes), Charsets.UTF_8))

    fun readLine(): String? = reader.readLine()

    override fun close() = reader.close()
}

private class LimitedStream(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = input.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0) return -1
        val count = input.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count > 0) remaining -= count
        return count
    }

    override fun close() = input.close()
}

/**
 * The descriptor's markers for [markers] in an archive of [records] (null: the whole recording, saved verbatim, whose reopened rows are
 * the tab's rows). A cut reopens as the tab rows whose records it holds, in tab order: a marker's export-local numbers are the 1-based
 * positions of its first and last such row among them, and a marker none of whose rows is in the cut is left out. It keeps its Note in
 * the notes: the import drops its LogRef and keeps the Note, as for a Logcat marker outside a snapshot. One pass over the rows, then a
 * binary search per marker (row ids grow along the tab, as the parsers number them).
 */
internal fun archiveMarkersFor(markers: StreamMarkers, records: IntRange?): List<CaptureArchiveMarker> {
    val windows = markers.windows
    if (records == null) {
        return windows.mapNotNull { window ->
            CaptureArchiveMarker(window.noteBlockId, window.firstRow, window.lastRow).takeIf { window.firstRow >= 1 && window.lastRow >= window.firstRow }
        }.distinctBy { it.noteBlockId }
    }
    val ids = markers.rowIds
    // kept[i]: how many of the first i rows the cut holds.
    val kept = IntArray(ids.size + 1)
    for (position in ids.indices) kept[position + 1] = kept[position] + if (keeps(markers.rowRecords[position], records)) 1 else 0
    val ascending = (1 until ids.size).all { ids[it] > ids[it - 1] }
    return windows.mapNotNull { window ->
        val (low, high) = if (ascending) {
            val from = lowerBound(ids, window.firstRow)
            val to = lowerBound(ids, window.lastRow + 1)
            if (from >= to) return@mapNotNull null
            kept[from] + 1 to kept[to]
        } else {
            windowOrdinals(markers, records, window) ?: return@mapNotNull null
        }
        if (high < low) null else CaptureArchiveMarker(window.noteBlockId, low, high)
    }.distinctBy { it.noteBlockId }
}

/** Whether a cut of [records] reopens to a row of [record]: one of its records, or a row of the header lines every cut copies. */
private fun keeps(record: Int, records: IntRange): Boolean = record == StreamMarkers.HEADER_ROW || record in records

/** The first position of [ids] (ascending) whose id is at least [id]. */
private fun lowerBound(ids: IntArray, id: Int): Int {
    var low = 0
    var high = ids.size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (ids[middle] < id) low = middle + 1 else high = middle
    }
    return low
}

/** [archiveMarkersFor] for rows whose ids do not grow along the tab: the first and last ordinal of [window]'s rows the cut holds. */
private fun windowOrdinals(markers: StreamMarkers, records: IntRange, window: StreamMarkerWindow): Pair<Int, Int>? {
    var ordinal = 0
    var first: Int? = null
    var last = 0
    for (position in markers.rowIds.indices) {
        if (!keeps(markers.rowRecords[position], records)) continue
        ordinal++
        if (markers.rowIds[position] !in window.firstRow..window.lastRow) continue
        if (first == null) first = ordinal
        last = ordinal
    }
    return first?.let { it to last }
}
