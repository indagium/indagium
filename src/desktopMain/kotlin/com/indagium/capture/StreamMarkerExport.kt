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
 * The markers in [notes] that have a window, each with the records of [index] its rows map to. [rows] are the tab's rows as the user
 * sees them: a text row with a source line belongs to the record that line is in; a DLT frame row is the next record, in order (every
 * row but the parser's "skipped bytes" rows, which stand for no frame; a frame need not carry an ECU id). A row that maps to no record
 * (a Logcat-profile row) leaves the window's records null.
 */
fun streamMarkerWindows(notes: Annotations?, rows: List<LogEntry>, index: StreamRecordIndex, dlt: Boolean): List<StreamMarkerWindow> {
    val markers = notes?.blocks.orEmpty().filterIsInstance<AnnBlock.Note>().mapNotNull { note ->
        val header = parseMarkerHeader(note.text) ?: return@mapNotNull null
        val first = header.firstOrdinal
        val last = header.lastOrdinal
        if (first == null || last == null) null else MarkerSpan(note.id, first, last)
    }
    if (markers.isEmpty()) return emptyList()
    var frames = 0
    for (row in rows) {
        val record = when {
            !dlt -> row.sourceStartLine?.let(index::recordIndexForLine)
            isSkippedBytesRow(row) -> null
            else -> (frames++).takeIf { it < index.size }
        }
        if (record != null) markers.forEach { it.include(row.id, record) }
    }
    return markers.map { StreamMarkerWindow(it.noteBlockId, it.firstRow, it.lastRow, it.firstRecord, it.lastRecord) }
}

/** The row the DLT parser adds for bytes it skipped (`LogEntry(id, "", W, "RAW", ...)`): it stands for no frame. */
private fun isSkippedBytesRow(row: LogEntry): Boolean =
    row.tag == "RAW" && row.level == LogLevel.W && row.dltTimestampSource == null && row.dltEcuId == null && row.dltAppId == null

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
 * The descriptor's markers for [windows] in an archive of [records] (null: the whole recording, saved verbatim, whose reopened rows are
 * the tab's rows). A cut keeps a marker only when its records meet the cut; its export-local numbers are 1-based positions in the cut,
 * one row per record. A marker left out keeps its Note in the notes: the import drops its LogRef and keeps the Note, as for a Logcat
 * marker outside a snapshot.
 */
internal fun archiveMarkersFor(windows: List<StreamMarkerWindow>, records: IntRange?): List<CaptureArchiveMarker> = windows.mapNotNull { window ->
    if (records == null) {
        CaptureArchiveMarker(window.noteBlockId, window.firstRow, window.lastRow).takeIf { window.firstRow >= 1 && window.lastRow >= window.firstRow }
    } else {
        val first = window.firstRecord
        val last = window.lastRecord
        val low = if (first == null) null else maxOf(first, records.first)
        val high = if (last == null) null else minOf(last, records.last)
        if (low == null || high == null || low > high) null else CaptureArchiveMarker(window.noteBlockId, low - records.first + 1, high - records.first + 1)
    }
}.distinctBy { it.noteBlockId }
