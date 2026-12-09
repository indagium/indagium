package com.indagium.capture

import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel

/*
 * The "Mark issue" markers of a DLT or script recording in an archive. A marker is an ordinary Note whose header names the tab rows
 * of its window (CaptureMarkerCodec.kt); a stream archive carries, next to the notes, the same export-local row numbers a Logcat
 * archive does ([CaptureArchiveMarker]), which the import uses to point the marker's LogRef at the reopened rows.
 */

/**
 * One marker of the notes being saved: its Note, the tab rows of its window, and, when the rows could be mapped to the recording's
 * records, the 0-based indices of the first and last record they cover.
 */
data class StreamMarkerWindow(
    val noteBlockId: String,
    val firstRow: Int,
    val lastRow: Int,
    val firstRecord: Int?,
    val lastRecord: Int?,
)

/**
 * The markers of the notes being saved ([windows]) and, for a cut, the record of every tab row in tab order ([rowIds], [rowRecords]:
 * -1 for a row that maps to no record). A cut reopens as the rows of its records in this order, so a marker's export-local row
 * numbers are counted over them ([archiveMarkersFor]): one record can hold several rows (CRI output whose streams interleave).
 */
class StreamMarkers internal constructor(
    val windows: List<StreamMarkerWindow>,
    internal val rowIds: IntArray,
    internal val rowRecords: IntArray,
) {
    companion object {
        val NONE = StreamMarkers(emptyList(), IntArray(0), IntArray(0))
    }
}

/**
 * The markers in [notes] that have a window, each with the records of [index] its rows map to. [rows] are the tab's rows as the user
 * sees them: a text row with a source line belongs to the record that line is in; a DLT frame row is the next record, in order (every
 * row but the parser's "skipped bytes" rows, which stand for no frame; a frame need not carry an ECU id). A row that maps to no record
 * (a Logcat-profile row) leaves the window's records null.
 */
fun streamMarkerWindows(notes: Annotations?, rows: List<LogEntry>, index: StreamRecordIndex, dlt: Boolean): StreamMarkers {
    val markers = notes?.blocks.orEmpty().filterIsInstance<AnnBlock.Note>().mapNotNull { note ->
        val header = parseMarkerHeader(note.text) ?: return@mapNotNull null
        val first = header.firstOrdinal
        val last = header.lastOrdinal
        if (first == null || last == null) null else MarkerSpan(note.id, first, last)
    }
    if (markers.isEmpty()) return StreamMarkers.NONE
    val rowIds = IntArray(rows.size)
    val rowRecords = IntArray(rows.size)
    var frames = 0
    for ((position, row) in rows.withIndex()) {
        val record = when {
            !dlt -> row.sourceStartLine?.let(index::recordIndexForLine)
            !isDltFrameRow(row) -> null
            else -> (frames++).takeIf { it < index.size }
        }
        rowIds[position] = row.id
        rowRecords[position] = record ?: -1
        if (record != null) markers.forEach { it.include(row.id, record) }
    }
    return StreamMarkers(markers.map { StreamMarkerWindow(it.noteBlockId, it.firstRow, it.lastRow, it.firstRecord, it.lastRecord) }, rowIds, rowRecords)
}

/** The row the DLT parser adds for bytes it skipped (`LogEntry(id, "", W, "RAW", ...)`): it stands for no frame. */
private fun isSkippedBytesRow(row: LogEntry): Boolean =
    row.tag == "RAW" && row.level == LogLevel.W && row.dltTimestampSource == null && row.dltEcuId == null && row.dltAppId == null

/** True for a DLT tab row that stands for a frame: the n-th such row is record n-1 of the recording's DLT record index. */
internal fun isDltFrameRow(row: LogEntry): Boolean = !isSkippedBytesRow(row)

private class MarkerSpan(val noteBlockId: String, val firstRow: Int, val lastRow: Int) {
    var firstRecord: Int? = null
    var lastRecord: Int? = null

    fun include(rowId: Int, record: Int) {
        if (rowId !in firstRow..lastRow) return
        firstRecord = minOf(firstRecord ?: record, record)
        lastRecord = maxOf(lastRecord ?: record, record)
    }
}

/**
 * The descriptor's markers for [markers] in an archive of [records] (null: the whole recording, saved verbatim, whose reopened rows are
 * the tab's rows). A cut reopens as the tab rows whose records it holds, in tab order: a marker's export-local numbers are the 1-based
 * positions of its first and last such row among them, and a marker none of whose rows is in the cut is left out. It keeps its Note in
 * the notes: the import drops its LogRef and keeps the Note, as for a Logcat marker outside a snapshot.
 */
internal fun archiveMarkersFor(markers: StreamMarkers, records: IntRange?): List<CaptureArchiveMarker> {
    val windows = markers.windows
    if (records == null) {
        return windows.mapNotNull { window ->
            CaptureArchiveMarker(window.noteBlockId, window.firstRow, window.lastRow).takeIf { window.firstRow >= 1 && window.lastRow >= window.firstRow }
        }.distinctBy { it.noteBlockId }
    }
    val first = arrayOfNulls<Int>(windows.size)
    val last = arrayOfNulls<Int>(windows.size)
    var ordinal = 0
    for (position in markers.rowIds.indices) {
        if (markers.rowRecords[position] !in records) continue
        ordinal++
        val id = markers.rowIds[position]
        for ((slot, window) in windows.withIndex()) {
            if (id !in window.firstRow..window.lastRow) continue
            if (first[slot] == null) first[slot] = ordinal
            last[slot] = ordinal
        }
    }
    return windows.mapIndexedNotNull { slot, window ->
        val low = first[slot]
        val high = last[slot]
        if (low == null || high == null) null else CaptureArchiveMarker(window.noteBlockId, low, high)
    }.distinctBy { it.noteBlockId }
}
