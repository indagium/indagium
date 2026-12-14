package com.indagium.ui

import com.indagium.capture.CaptureMarker
import com.indagium.capture.CaptureSettings
import com.indagium.capture.StreamCaptureManifest
import com.indagium.model.LogEntry
import kotlinx.coroutines.delay

/** What [StreamMarkerWriter.begin] resolved at press time and [StreamMarkerWriter.finishWindow] needs after the trailing wait. */
internal data class StreamMarkerContext(
    val noteId: String,
    val ordinal: Int,
    val marker: CaptureMarker,
    val settings: CaptureSettings,
    /** The press time on the host clock (epoch ms). */
    val pressEpochMs: Long,
)

/**
 * A "Mark issue" press in a DLT or script capture: the same Note, header, LogRef and Undo a Logcat press writes
 * ([CaptureMarkerWriter]), with no screenshot of its own (a test lane adds its step's, see [attachScreenshot]) and the window
 * found by the rows' receive times instead of a Logcat block index. The rows are the tab's own, so the LogRef needs no copy of them.
 *
 * [rowTime] is asked again at each step, so it can re-read a receipt file that is still growing. [captureEnded] is null while the
 * capture still runs, else the host time it ended at. [awaitRows] returns once [rowsNow] holds every row received by the given host time
 * (rows reach the tab a little after they are received). [clock] is the host time source (epoch ms).
 */
internal class StreamMarkerWriter(
    private val target: MarkerNotesTarget,
    private val rowsNow: () -> List<LogEntry>,
    private val rowTime: (Int) -> (Int, LogEntry) -> Long?,
    private val captureEnded: () -> Long?,
    private val status: MarkerStatusSink = MarkerStatusSink { },
    private val undo: MarkerUndoSink? = null,
    private val awaitRows: suspend (Long) -> Unit = { },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Step 1: commits the Note for a press at the current time with the leading half of the window ([t - markerPreMs, t]) already
     * resolved. [manifest] says when the recording started and, with a video, where the video's clock starts.
     */
    fun begin(label: String, noteText: String?, manifest: StreamCaptureManifest, settings: CaptureSettings): StreamMarkerContext {
        val pressedAt = clock()
        val ordinal = target.nextMarkerOrdinal()
        val leading = idRange(windowRows(pressedAt - settings.markerPreMs, pressedAt))
        val videoStart = manifest.videoStartEpochMs?.takeIf { manifest.videoFileName != null }
        val marker = CaptureMarker(
            id = "m$ordinal",
            elapsedMs = pressedAt - manifest.startedEpochMs,
            firstOrdinal = leading?.first,
            lastOrdinal = leading?.last,
            videoMs = videoStart?.let { (pressedAt - it).takeIf { position -> position >= 0L } },
            label = label,
            preMs = settings.markerPreMs,
            postMs = settings.markerPostMs,
            screenshotPath = null,
        )
        val noteId = target.commitMarkerNote(marker, ordinal, noteText)
        undo?.noteAdded(noteId)
        return StreamMarkerContext(noteId, ordinal, marker, settings, pressedAt)
    }

    /**
     * Step 1b, for a press that has a picture to attach (an AI test lane's step screenshot): adds [png] as an image right under the Note and
     * returns the block id the trailing LogRef should insert after (the image's, or the Note's own when it could not be added). The picture
     * is stored in the notes; a stream capture has no screenshot folder, so the marker header names no screenshot file.
     */
    fun attachScreenshot(context: StreamMarkerContext, png: ByteArray, provenance: String): String {
        if (!target.markerNoteExists(context.noteId)) return context.noteId
        val imageId = target.addImage(png, provenance, context.noteId, videoFrame = null) ?: return context.noteId
        undo?.imageAdded(context.noteId, imageId, null)
        return imageId
    }

    /**
     * Step 2: waits out `markerPostMs` and for the rows received by then to arrive, takes the rows of the full window
     * [t - markerPreMs, t + markerPostMs] (clipped to when the capture ended, which the status line then reports) and appends
     * their LogRef under the Note. The Note's header is re-stamped with the window that was actually collected: the durable
     * record the archive import rebuilds from. Stops quietly when the notes are gone or the Note was deleted meanwhile, and
     * adds nothing when no row falls in the window. The LogRef goes under [afterId] (the Note itself, or the screenshot
     * [attachScreenshot] put under it).
     */
    suspend fun finishWindow(context: StreamMarkerContext, afterId: String = context.noteId) {
        val settings = context.settings
        delay(settings.markerPostMs)
        val requestedEnd = context.pressEpochMs + settings.markerPostMs
        awaitRows(requestedEnd)
        // While the capture still runs the whole requested window has elapsed, whatever the host clock says to the millisecond.
        val end = minOf(requestedEnd, captureEnded() ?: requestedEnd)
        if (end < requestedEnd) status.report(markerShortfallStatus(end - context.pressEpochMs, settings.markerPostMs))
        val window = idRange(windowRows(context.pressEpochMs - settings.markerPreMs, end)) ?: return
        if (!target.isOpen() || !target.markerNoteExists(context.noteId)) return
        // A target without a viewer holds no rows to check against: it gets the whole id range.
        val held = target.heldRows()
        val logIds = window.filter { held.isEmpty() || it in held }
        if (logIds.isEmpty()) return
        val logRefId = target.addLogRef(logIds, afterId = afterId, sourceEntries = null)
        if (logRefId != null) undo?.logRefAdded(context.noteId, logRefId)
        target.updateMarkerHeader(context.noteId) { it.copy(firstOrdinal = logIds.first(), lastOrdinal = logIds.last()) }
    }

    /** The rows received from [start] to [end] (both inclusive) on the host clock. */
    private fun windowRows(start: Long, end: Long): List<LogEntry> {
        val rows = rowsNow()
        val time = rowTime(rows.size)
        return rows.filterIndexed { position, row -> time(position, row)?.let { it in start..end } == true }
    }

    /** The smallest range of row ids that holds [rows]; null for none. */
    private fun idRange(rows: List<LogEntry>): IntRange? {
        if (rows.isEmpty()) return null
        val ids = rows.map { it.id }
        return ids.min()..ids.max()
    }
}
