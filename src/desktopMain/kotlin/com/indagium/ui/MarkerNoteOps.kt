package com.indagium.ui

import com.indagium.capture.CaptureMarker
import com.indagium.capture.markerHeader
import com.indagium.capture.markerHeadingLine
import com.indagium.capture.parseMarkerHeader
import com.indagium.model.AnnBlock
import java.util.Locale

// The steps of a "Mark issue" press that do not depend on where the log rows come from, shared by the Logcat press
// ([CaptureMarkerWriter]) and the DLT/script press ([StreamMarkerWriter]) so the two cannot drift apart.

private const val MARKER_MS_PER_SECOND = 1_000.0

/**
 * The number the next marker gets: the highest existing number + 1, not the count, because after a marker in the middle is
 * deleted the count would hand out a number (id "mN", heading "Marker N") that is still in use.
 */
internal fun MarkerNotesTarget.nextMarkerOrdinal(): Int =
    blocks().filterIsInstance<AnnBlock.Note>()
        .mapNotNull { parseMarkerHeader(it.text)?.id?.removePrefix("m")?.toIntOrNull() }
        .maxOrNull().let { (it ?: 0) + 1 }

/**
 * Commits the marker Note (the `indagium:marker` header, the heading line and [noteText] under it) as the last block and returns its
 * id.
 */
internal fun MarkerNotesTarget.commitMarkerNote(marker: CaptureMarker, ordinal: Int, noteText: String?): String {
    val noteId = "n${System.nanoTime()}"
    updateAnnotations { annotations ->
        val text = markerHeader(marker) + "\n" + markerHeadingLine(ordinal, marker.label) + "\n" + (noteText?.let { "$it\n" } ?: "")
        annotations.copy(blocks = annotations.blocks + AnnBlock.Note(noteId, text))
    }
    return noteId
}

/** Rewrites one marker Note's header line from its CURRENT header, so separate updates never overwrite each other with a stale copy. */
internal fun MarkerNotesTarget.updateMarkerHeader(noteId: String, transform: (CaptureMarker) -> CaptureMarker) {
    updateAnnotations { annotations ->
        val blocks = annotations.blocks.map { block ->
            if (block !is AnnBlock.Note || block.id != noteId) return@map block
            val current = parseMarkerHeader(block.text) ?: return@map block
            val updated = transform(current)
            if (updated == current) return@map block
            val body = block.text.substringAfter("\n", missingDelimiterValue = "")
            block.copy(text = markerHeader(updated) + "\n" + body)
        }
        annotations.copy(blocks = blocks)
    }
}

internal fun MarkerNotesTarget.markerNoteExists(noteId: String): Boolean = blocks().any { it.id == noteId }

/** The status line for a press whose trailing window was cut short because the capture ended: "+1.5 s of 5 s — capture ended". */
internal fun markerShortfallStatus(collectedMs: Long, requestedMs: Long): String {
    val collectedSeconds = collectedMs.coerceAtLeast(0L) / MARKER_MS_PER_SECOND
    val requestedSeconds = requestedMs / MARKER_MS_PER_SECOND
    return "+%.1f s of %.0f s — capture ended".format(Locale.US, collectedSeconds, requestedSeconds)
}
