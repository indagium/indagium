package com.indagium.ui

import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.CaptureRange
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCutSupport
import com.indagium.capture.StreamRangeWindow
import com.indagium.capture.StreamRecordIndex
import com.indagium.model.LogEntry
import com.indagium.utils.canonicalDltParsedTime
import com.indagium.utils.indexOfEntryId

private const val MILLIS_PER_MINUTE = 60_000L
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

/** The first and last selected rows' source lines and storage times: all [resolveStreamSnapshot] needs from the tab's selection. */
internal class StreamSelectedRows(
    val firstLine: Long?,
    val lastLine: Long?,
    val earliestEpochMs: Long?,
    val latestEpochMs: Long?,
)

/** The extent of the [selected] rows of [rows] by source line and, for DLT, by storage time; ids no row has are ignored. */
internal fun streamSelectedRows(rows: List<LogEntry>, selected: Set<Int>, dlt: Boolean): StreamSelectedRows {
    var firstLine: Long? = null
    var lastLine: Long? = null
    var earliest: Long? = null
    var latest: Long? = null
    // By id, not by scanning the rows: the popover asks again on every live batch, and a tab can hold millions of rows.
    for (id in selected) {
        val index = rows.indexOfEntryId(id)
        if (index >= 0) {
            val row = rows[index]
            row.sourceStartLine?.let { line ->
                firstLine = minOf(firstLine ?: line, line)
                lastLine = maxOf(lastLine ?: line, line)
            }
            if (dlt) {
                canonicalDltParsedTime(row)?.epochMillis?.let { time ->
                    earliest = minOf(earliest ?: time, time)
                    latest = maxOf(latest ?: time, time)
                }
            }
        }
    }
    return StreamSelectedRows(firstLine, lastLine, earliest, latest)
}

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
    /** DLT recordings map a selection by storage time; text recordings by source line. */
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
) {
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
            if (context.live || videoStart == null || position == null) {
                return StreamSnapshotTime(manifest.startedEpochMs, end, duration, duration, null)
            }
            val playhead = (videoStart + position - manifest.startedEpochMs).coerceIn(0L, duration)
            return StreamSnapshotTime(manifest.startedEpochMs, end, duration, playhead, manifest.startedEpochMs + playhead)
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
    val until = time.cutoffEpochMs ?: Long.MAX_VALUE
    val byte = context.manifest.saveCursorByte
    if (byte != null) return cut(CaptureRange.SINCE_SAVE, context.index, context.index.recordsFromByte(byte, until))
    return cutBetween(CaptureRange.SINCE_SAVE, context, context.manifest.saveCursorEpochMs?.let { it + 1 } ?: Long.MIN_VALUE, until)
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
    return cutBetween(range, context, anchor - minutes * MILLIS_PER_MINUTE, time.cutoffEpochMs ?: Long.MAX_VALUE)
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
    return cutBetween(CaptureRange.EXPLICIT, context, time.startedEpochMs + start, time.startedEpochMs + end)
}

private fun selection(context: StreamSnapshotContext): StreamSnapshotResolution {
    val selected = context.selection
    if (context.dlt) {
        val earliest = selected.earliestEpochMs
        val latest = selected.latestEpochMs
        return if (earliest == null || latest == null) StreamSnapshotRefusal(NOTHING_TO_SAVE) else cutBetween(CaptureRange.SELECTION, context, earliest, latest)
    }
    val firstLine = selected.firstLine ?: return StreamSnapshotRefusal(NOTHING_TO_SAVE)
    val lastLine = selected.lastLine ?: return StreamSnapshotRefusal(NOTHING_TO_SAVE)
    val first = context.index.recordIndexForLine(firstLine)
    val last = context.index.recordIndexForLine(lastLine)
    if (first == null || last == null) return StreamSnapshotRefusal(NOTHING_TO_SAVE)
    return cut(CaptureRange.SELECTION, context.index, minOf(first, last)..maxOf(first, last))
}
