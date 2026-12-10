package com.indagium.testing.run

import com.indagium.capture.StreamCaptureManifest
import com.indagium.testing.device.LaneLogSource
import com.indagium.testing.device.LogcatLaneLogSource
import com.indagium.testing.device.UnreadableLaneLogException
import com.indagium.testing.device.isStepEvidence
import com.indagium.testing.device.streamLaneLogKind
import com.indagium.testing.device.streamLaneLogSource
import com.indagium.testing.model.LaneResult
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.label
import com.indagium.utils.logFormatProfileFromJson
import java.io.File

// Reading the recorded log of a lane after its run is over (comparison judges, issue drafts). The log of an Android lane is raw logcat, the
// log of a DLT or script lane is whatever its capture recorded; the recording's own manifest (beside it, `<recording>.capture.json`) says
// which, so no run-file field is needed. Byte offsets in a step result mean the same thing in both: positions in the recorded file.

/**
 * The source that reads [lane]'s recording kept in [runDir], or null when it was not recorded, was deleted, or (a DLT or script lane) its
 * manifest or profile cannot be read. A recording is finished, so no unfinished record is held back.
 */
internal fun storedLaneLogSource(runDir: File, lane: LaneResult): LaneLogSource? {
    val logPath = lane.logPath ?: return null
    return when (lane.config.target) {
        is LaneTarget.AndroidDevice -> LogcatLaneLogSource(File(runDir, logPath))
        is LaneTarget.Stream -> resolveRunArtifact(runDir, logPath)?.let(::storedStreamLogSource)
    }
}

/** The source of a finished DLT or script [recording], chosen by what its manifest says it was captured as. */
internal fun storedStreamLogSource(recording: File): LaneLogSource? {
    val manifest = StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording)) ?: return null
    val profile = logFormatProfileFromJson(manifest.profileJson) ?: return null
    return streamLaneLogSource(streamLaneLogKind(manifest.kind, profile, recording), recording) { false }
}

/**
 * The text of the rows between byte offsets [start] and [end] of [source], at most about [maxBytes] of it. The END is kept (a failure is at
 * the end) and a cut says so. Null when there is no range or no row in it.
 */
internal fun storedLogRangeTail(source: LaneLogSource, start: Long?, end: Long?, maxBytes: Int): String? = try {
    readStoredLogRangeTail(source, start, end, maxBytes)
} catch (_: UnreadableLaneLogException) {
    // An excerpt only adds to what it is part of (an issue draft): a log whose rows cannot be told apart has none.
    null
}

private fun readStoredLogRangeTail(source: LaneLogSource, start: Long?, end: Long?, maxBytes: Int): String? {
    if (start == null || end == null || end <= start || !source.isAvailable) return null
    val upper = minOf(end, source.length())
    val lines = ArrayDeque<String>()
    var size = 0L
    var dropped = 0L
    var cursor: Long = start
    while (cursor < upper) {
        // Held rows too: an issue draft is written while the lane may still record, and a whole record a live source holds back behind
        // another one's open record (CRI) is the step's already.
        val chunk = source.readRowsIncludingHeld(cursor, STORED_LOG_CHUNK_BYTES)
        // A chunk without rows that still moves on (only blank lines or frames that are no rows) is skipped, not the end.
        if (chunk.rows.isEmpty() && chunk.endOffset <= cursor) break
        for (row in chunk.rows) {
            // A row is in the range when its record belongs to the step (see LogRow.stepOffset). Its group's end can lie past it (a CRI
            // record of the other stream that opened inside it and goes on into the next step), and a record of another profile can have
            // been continued in a later step after a quiet spell released it: neither takes it out of this step's excerpt.
            if (!isStepEvidence(row, upper)) continue
            val line = formatLogRow(row.entry)
            lines.addLast(line)
            size += line.length + 1
            while (size > maxBytes && lines.size > 1) {
                size -= lines.removeFirst().length + 1
                dropped++
            }
        }
        if (chunk.endOffset >= upper || chunk.endOffset <= cursor) break
        cursor = chunk.endOffset
    }
    if (lines.isEmpty()) return null
    val text = lines.joinToString("\n")
    return if (dropped > 0) "… ($dropped earlier rows left out)\n$text" else text
}

private const val STORED_LOG_CHUNK_BYTES = 256 * 1024

/** What an issue says a DLT or script lane tested: "DLT · 10.0.0.5:3490" or "Script capture · Bench"; null for an Android lane. */
internal fun streamTargetDescription(target: LaneTarget): String? = (target as? LaneTarget.Stream)?.let {
    when (it.kind) {
        StreamTargetKind.DLT -> it.label()
        StreamTargetKind.SCRIPT -> "Script capture · ${it.label()}"
    }
}
