package com.indagium.ui

import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.CaptureRange
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCutSupport
import com.indagium.capture.StreamRangeWindow
import com.indagium.capture.StreamRecordIndex
import com.indagium.capture.UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE
import com.indagium.capture.isDltFrameRow
import com.indagium.model.LogEntry
import com.indagium.utils.indexOfEntryId

private const val MILLIS_PER_MINUTE = 60_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val FIVE_MINUTES = 5
private const val TEN_MINUTES = 10
private const val NOTHING_TO_SAVE = "Nothing to save in this range"

/**
 * What the snapshot popover asks for, in the Logcat popover's vocabulary ([SnapshotRangeChoice]). Elapsed values count from
 * the manifest's `startedEpochMs`.
 */
internal data class StreamSnapshotChoice(
    val range: SnapshotRangeChoice,
    val customMinutes: Int = FIVE_MINUTES,
    val beforeMs: Long = CAPTURE_DEFAULT_PLAYHEAD_WINDOW_MS,
    val afterMs: Long = CAPTURE_DEFAULT_PLAYHEAD_WINDOW_MS,
    val offsetMs: Long = 0L,
    val explicitStartMs: Long? = null,
    val explicitEndMs: Long? = null,
    val includeVideo: Boolean = true,
    val format: CaptureExportFormat = CaptureExportFormat.ZIP,
)

/**
 * The first and last selected rows' source lines (text) or frame ordinals (DLT): all [resolveStreamSnapshot] needs from the tab's
 * selection. A frame ordinal is the 0-based position of the row's frame among the recording's frames ([isDltFrameRow]), which is the
 * record index of a DLT record index; never a storage time, which frames received in the same millisecond share.
 */
internal class StreamSelectedRows(
    val firstLine: Long?,
    val lastLine: Long?,
    val firstFrame: Int? = null,
    val lastFrame: Int? = null,
)

/**
 * The extent of the [selected] rows of [rows]: by source line, or for [dlt] by frame ordinal; ids no row has, and DLT rows that stand
 * for no frame, are ignored. A DLT selection counts the non-frame rows in front of its last row once (one pass up to it). Text rows
 * before [firstRecordLine] are among the header lines (a raw row before a CSV header), which every cut starts with: they add nothing.
 */
internal fun streamSelectedRows(rows: List<LogEntry>, selected: Set<Int>, dlt: Boolean, firstRecordLine: Long = 1L): StreamSelectedRows {
    var firstLine: Long? = null
    var lastLine: Long? = null
    var firstIndex = -1
    var lastIndex = -1
    // By id, not by scanning the rows: a tab can hold millions of rows.
    for (id in selected) {
        val index = rows.indexOfEntryId(id)
        if (index < 0) continue
        val row = rows[index]
        if (dlt) {
            if (!isDltFrameRow(row)) continue
            if (firstIndex < 0 || index < firstIndex) firstIndex = index
            if (index > lastIndex) lastIndex = index
        } else {
            row.sourceStartLine?.takeIf { it >= firstRecordLine }?.let { line ->
                firstLine = minOf(firstLine ?: line, line)
                lastLine = maxOf(lastLine ?: line, line)
            }
        }
    }
    if (!dlt || firstIndex < 0) return StreamSelectedRows(firstLine, lastLine)
    var skipped = 0
    var firstFrame = 0
    for (index in 0..lastIndex) {
        if (index == firstIndex) firstFrame = index - skipped
        if (!isDltFrameRow(rows[index])) skipped++
    }
    return StreamSelectedRows(null, null, firstFrame, lastIndex - skipped)
}

/** True when one of the [selected] rows of a DLT tab stands for a frame: without the ordinal scan [streamSelectedRows] does. */
internal fun anyDltFrameSelected(rows: List<LogEntry>, selected: Set<Int>): Boolean =
    selected.any { id -> rows.indexOfEntryId(id).let { it >= 0 && isDltFrameRow(rows[it]) } }

/** Everything [resolveStreamSnapshot] reads: nothing in it changes while it works. */
internal class StreamSnapshotContext(
    val manifest: StreamCaptureManifest,
    val index: StreamRecordIndex,
    /** The recording is still being written. */
    val live: Boolean,
    val nowEpochMs: Long,
    /** The video's position, when the tab has a video player open; the playhead then follows it. */
    val playheadVideoMs: Long?,
    val selection: StreamSelectedRows,
    /** DLT recordings map a selection by frame ordinal; text recordings by source line. */
    val dlt: Boolean,
)

internal sealed interface StreamSnapshotResolution

/** [range] is written into the archive; [records] is null for the whole recording copied verbatim (a stopped "All"). */
internal class StreamSnapshotPlan(val range: CaptureRange, val records: IntRange?) : StreamSnapshotResolution

/** Why nothing is saved; shown as the export error line. */
internal class StreamSnapshotRefusal(val message: String) : StreamSnapshotResolution

/**
 * Maps a popover [choice] to the records to save, the way `CaptureSnapshotPopover` maps it for a Logcat capture:
 * the time base is the host receive time, "now" while recording and the manifest's end once stopped, and elapsed values count
 * from the recording's start. "Last N minutes" and "Since last save" stop at the playhead when a stopped recording's video
 * is open. An explicit window is inclusive at both ends.
 */
internal fun resolveStreamSnapshot(choice: StreamSnapshotChoice, context: StreamSnapshotContext): StreamSnapshotResolution {
    val index = context.index
    if (index.cutSupport == StreamCutSupport.ALL_ONLY) {
        return when {
            index.dltClockOffsetMs == null && (context.live || choice.range != SnapshotRangeChoice.ALL) ->
                StreamSnapshotRefusal(UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE)
            context.live -> StreamSnapshotRefusal("This format can be saved when the capture stops")
            choice.range != SnapshotRangeChoice.ALL -> StreamSnapshotRefusal("This format can only be saved whole")
            else -> StreamSnapshotPlan(CaptureRange.ALL, null)
        }
    }
    val time = StreamSnapshotTime.of(context)
    return when (choice.range) {
        SnapshotRangeChoice.ALL -> if (context.live) cut(CaptureRange.ALL, index, 0 until index.size) else StreamSnapshotPlan(CaptureRange.ALL, null)
        SnapshotRangeChoice.LAST_MINUTES -> lastMinutes(choice, context, time)
        SnapshotRangeChoice.SINCE_SAVE -> sinceLastSave(context, time)
        SnapshotRangeChoice.SELECTION -> selection(context)
        SnapshotRangeChoice.AROUND_PLAYHEAD, SnapshotRangeChoice.START_TO_PLAYHEAD, SnapshotRangeChoice.EXPLICIT -> explicit(choice, context, time)
    }
}

/** The times a choice is measured against, computed once. */
private class StreamSnapshotTime(
    val startedEpochMs: Long,
    val endEpochMs: Long,
    val durationMs: Long,
    val playheadElapsedMs: Long,
    /** The playhead as an epoch time when a stopped recording's video is open; null otherwise (no upper cut-off). */
    val cutoffEpochMs: Long?,
    /** Script DLT: frames a little outside the capture belong to it too ([StreamRecordIndex.onScriptDltHostClock] accepted them). */
    private val openEdges: Boolean,
) {
    /** The first receive time of a range from [epochMs] on: a range from the capture's start takes what lies before it too. */
    fun rangeStart(epochMs: Long): Long = if (openEdges && epochMs <= startedEpochMs) Long.MIN_VALUE else epochMs

    /** The last receive time of a range up to [epochMs]. Ends are typed in whole seconds: the capture's last second counts as its end. */
    fun rangeEnd(epochMs: Long): Long = if (openEdges && epochMs > endEpochMs - MILLIS_PER_SECOND) Long.MAX_VALUE else epochMs

    companion object {
        fun of(context: StreamSnapshotContext): StreamSnapshotTime {
            val manifest = context.manifest
            val end = when {
                context.live -> context.nowEpochMs
                else -> manifest.endedEpochMs ?: lastRecordTime(context.index) ?: manifest.startedEpochMs
            }
            val duration = (end - manifest.startedEpochMs).coerceAtLeast(0L)
            val videoStart = manifest.videoStartEpochMs
            val position = context.playheadVideoMs
            val openEdges = context.dlt && manifest.kind == StreamCaptureKind.SCRIPT
            if (context.live || videoStart == null || position == null) {
                return StreamSnapshotTime(manifest.startedEpochMs, end, duration, duration, null, openEdges)
            }
            val playhead = (videoStart + position - manifest.startedEpochMs).coerceIn(0L, duration)
            return StreamSnapshotTime(manifest.startedEpochMs, end, duration, playhead, manifest.startedEpochMs + playhead, openEdges)
        }

        private fun lastRecordTime(index: StreamRecordIndex): Long? {
            if (index.size == 0) return null
            if (index.ascending) return index.record(index.size - 1).receivedEpochMs
            return (0 until index.size).maxOf { index.record(it).receivedEpochMs }
        }
    }
}

private fun cut(range: CaptureRange, index: StreamRecordIndex, records: IntRange?): StreamSnapshotResolution =
    if (records == null || records.isEmpty() || index.size == 0) StreamSnapshotRefusal(NOTHING_TO_SAVE) else StreamSnapshotPlan(range, records)

/** The records received within [fromEpochMs]..[toEpochMs], both inclusive, written into the archive as [range]. */
private fun cutBetween(range: CaptureRange, context: StreamSnapshotContext, fromEpochMs: Long, toEpochMs: Long): StreamSnapshotResolution {
    val window = StreamRangeWindow(endEpochMs = toEpochMs, explicitStartEpochMs = fromEpochMs, explicitEndEpochMs = toEpochMs)
    return cut(range, context.index, context.index.recordsForRange(CaptureRange.EXPLICIT, window))
}

/**
 * Everything after the last save, up to the playhead when a stopped recording's video is open. A manifest with a byte cursor resumes
 * at the first record starting at or after it, so records that share the last saved record's receive time are not skipped; one without
 * (an older manifest) takes the records received strictly after the time cursor. Everything when nothing was saved yet.
 */
private fun sinceLastSave(context: StreamSnapshotContext, time: StreamSnapshotTime): StreamSnapshotResolution {
    val until = time.cutoffEpochMs?.let(time::rangeEnd) ?: Long.MAX_VALUE
    val byte = context.manifest.saveCursorByte
    if (byte != null) return cut(CaptureRange.SINCE_SAVE, context.index, context.index.recordsFromByte(byte, until))
    val cursor = context.manifest.saveCursorEpochMs
    val after = if (cursor != null && context.dlt && context.manifest.kind == StreamCaptureKind.SCRIPT) {
        scriptDltHostCursor(cursor, time.startedEpochMs..time.endEpochMs, context.index.dltClockOffsetMs)
            ?: return StreamSnapshotRefusal("The last save time cannot be mapped to the capture clock. Choose another range.")
    } else {
        cursor
    }
    return cutBetween(CaptureRange.SINCE_SAVE, context, after?.let { it + 1 } ?: Long.MIN_VALUE, until)
}

private fun lastMinutes(choice: StreamSnapshotChoice, context: StreamSnapshotContext, time: StreamSnapshotTime): StreamSnapshotResolution {
    val minutes = choice.customMinutes
    if (minutes < 1) return StreamSnapshotRefusal("Enter a positive number of minutes")
    val range = when (minutes) {
        FIVE_MINUTES -> CaptureRange.LAST_FIVE
        TEN_MINUTES -> CaptureRange.LAST_TEN
        else -> CaptureRange.CUSTOM
    }
    val anchor = time.cutoffEpochMs ?: time.endEpochMs
    val until = time.cutoffEpochMs?.let(time::rangeEnd) ?: Long.MAX_VALUE
    return cutBetween(range, context, time.rangeStart(anchor - minutes * MILLIS_PER_MINUTE), until)
}

private fun explicit(choice: StreamSnapshotChoice, context: StreamSnapshotContext, time: StreamSnapshotTime): StreamSnapshotResolution {
    val (start, end) = captureSnapshotExplicitBounds(
        choice = choice.range,
        durationMs = time.durationMs,
        playheadElapsedMs = time.playheadElapsedMs,
        beforeMs = choice.beforeMs,
        afterMs = choice.afterMs,
        offsetMs = choice.offsetMs,
        explicitStartMs = choice.explicitStartMs,
        explicitEndMs = choice.explicitEndMs,
    ) ?: return StreamSnapshotRefusal(NOTHING_TO_SAVE)
    if (start < 0L || end <= start || start >= time.durationMs) {
        return StreamSnapshotRefusal("Enter a non-empty range inside the capture duration.")
    }
    return cutBetween(CaptureRange.EXPLICIT, context, time.rangeStart(time.startedEpochMs + start), time.rangeEnd(time.startedEpochMs + end))
}

private fun selection(context: StreamSnapshotContext): StreamSnapshotResolution {
    val records = if (context.dlt) selectedFrames(context) else selectedTextRecords(context)
    return if (records == null) StreamSnapshotRefusal(NOTHING_TO_SAVE) else cut(CaptureRange.SELECTION, context.index, records)
}

/** The selected frames themselves, by ordinal: a frame received in the same millisecond but not selected stays out. */
private fun selectedFrames(context: StreamSnapshotContext): IntRange? {
    val first = context.selection.firstFrame ?: return null
    val last = minOf(context.selection.lastFrame ?: return null, context.index.size - 1)
    return if (first > last) null else first..last
}

/** The records that hold the selected rows' first and last source lines. */
private fun selectedTextRecords(context: StreamSnapshotContext): IntRange? {
    val first = context.selection.firstLine?.let { context.index.recordIndexForLine(it) } ?: return null
    val last = context.selection.lastLine?.let { context.index.recordIndexForLine(it) } ?: return null
    return minOf(first, last)..maxOf(first, last)
}
