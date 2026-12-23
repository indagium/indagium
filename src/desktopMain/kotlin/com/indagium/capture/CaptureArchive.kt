package com.indagium.capture

import com.indagium.model.Annotations
import com.indagium.model.LogFormatProfile
import java.io.File
import java.io.IOException

// The capture archive's public names and versions, and the model types a written or opened archive is described with.

const val CAPTURE_DESCRIPTOR_NAME = "capture.indagium.json"

/** The note every exported archive carries beside its assets. [captureWithIndagiumBlurb] and the entry allowlist in
 *  [validateEntriesAndFindDescriptor] must agree on this exact filename. */
const val CAPTURED_WITH_INDAGIUM_NAME = "captured_with_indagium.txt"

// Bump a writer's version on every change an older build cannot read (not on every new optional field), so that build
// says "Unsupported capture archive version" instead of a confusing "unreferenced file".
//
// This is the READER's maximum. Writers choose their own version: Logcat exports write
// [CAPTURE_LOGCAT_ARCHIVE_VERSION] so every older Indagium that knows it still opens them, and stream (DLT and
// script) exports write [CAPTURE_STREAM_ARCHIVE_VERSION], which an older build rejects with its
// own "Unsupported capture archive version" message.
const val CAPTURE_ARCHIVE_VERSION = 6

/** The version every Logcat export writes (sparse v5 layout). Unchanged by the stream kind, so Logcat archives stay byte-identical. */
const val CAPTURE_LOGCAT_ARCHIVE_VERSION = 5

/** The version of a stream-kind archive (DLT TCP and script captures). */
const val CAPTURE_STREAM_ARCHIVE_VERSION = 6

/** [sha256] comes from the descriptor's one path-to-checksum map. [sizeBytes] is known only for an asset staged for
 *  export; the JSON carries no per-asset size, so a parsed descriptor holds -1. */
data class CaptureArchiveAsset(val path: String, val sizeBytes: Long, val sha256: String)

data class CaptureArchiveDevice(
    val serial: String,
    val state: String,
    val model: String,
    val emulator: Boolean,
)

/**
 * What `capture.indagium.json` holds, for the sparse Logcat layout (v5) and the stream layout (v6) alike.
 * [app] is the writer's own version string ("Indagium 1.8.15").
 */
data class CaptureArchiveDescriptor(
    val formatVersion: Int,
    val app: String,
    val sessionId: String,
    val device: CaptureArchiveDevice,
    val sessionStartedEpochMs: Long,
    val exportedEpochMs: Long,
    val range: CaptureRange,
    val manualOffsetMs: Long,
    val interruptions: List<String>,
    val log: CaptureArchiveAsset,
    val logStartMs: Long,
    val logEndMs: Long,
    val video: CaptureArchiveAsset?,
    val videoStartMs: Long?,
    val videoEndMs: Long?,
    val screenshots: List<CaptureArchiveAsset>,
    // Null and empty when the session had no Mark issue notes, or markerNotesInSnapshot was off.
    val notes: CaptureArchiveAsset?,
    val markers: List<CaptureArchiveMarker>,
    /** Device-offline intervals, relative to the export's first elapsed millisecond. */
    val availabilityIntervals: List<CaptureAvailabilityInterval> = emptyList(),
    /** Session elapsed value represented by position zero of this archive; every child archive cut rebases this. */
    val timelineBaseElapsedMs: Long = 0L,
    /** Timeline duration from [timelineBaseElapsedMs], including trailing periods without log rows. */
    val timelineDurationMs: Long = 0L,
    /** Whether unavailable cards are already part of the exported media track. */
    val availabilityFramesRendered: Boolean = false,
    /** Frozen record-time preference; null for a stream archive. */
    val showUnavailableFrames: Boolean? = null,
    /** v5 sparse raw-log block index. */
    val blocks: CaptureArchiveAsset? = null,
    /** v5 checksummed anchor/segment metadata. */
    val sparseSync: CaptureArchiveAsset? = null,
    /** v6: [CaptureArchiveKind.STREAM] for a DLT or script capture; a v5 archive is [CaptureArchiveKind.LOGCAT]. */
    val kind: CaptureArchiveKind = CaptureArchiveKind.LOGCAT,
    /** v6 stream only: `profile.json`, the pinned log format profile (`logFormatProfileJson`). */
    val logProfile: CaptureArchiveAsset? = null,
    /** v6 stream text sources only: `timing/lines.bin`, the `.line-timing` format with line numbers local to the cut. */
    val lineTiming: CaptureArchiveAsset? = null,
    /** v6 stream only: what was captured. Never a script path, interpreter, parameter or environment value. */
    val streamSource: CaptureArchiveStreamSource? = null,
    /** v6 stream only: host epoch milliseconds of the clip's first frame. */
    val videoStartEpochMs: Long? = null,
    /** v6 stream only: records in the cut. */
    val recordCount: Int? = null,
    /** v6 stream only: host receive time of the cut's first and last record. */
    val logStartEpochMs: Long? = null,
    val logEndEpochMs: Long? = null,
    /** v6 whole stream video: host capture end, paired with [sessionStartedEpochMs] for clock selection. */
    val streamCaptureEndedEpochMs: Long? = null,
    /** v6 stream video: host time of the first output for a whole log, or of the first retained frame for a mapped DLT cut. */
    val firstLogOutputEpochMs: Long? = null,
)

/** What an archive holds: a Logcat capture session (v5) or a DLT/script stream recording (v6). */
enum class CaptureArchiveKind { LOGCAT, STREAM }

/** The origin of a stream archive: [endpoint] (`host:port`) only for [StreamCaptureKind.DLT_TCP]. */
data class CaptureArchiveStreamSource(val type: StreamCaptureKind, val title: String, val endpoint: String? = null)

/**
 * One marker's EXPORT-LOCAL ordinal window — the numbering this export gives its own rows (one
 * increment per parsed log row), which the reopened tab's own LogParser reproduces 1:1 (see CaptureMarkerCodec's doc on why
 * "ordinal" always means that), already clipped to whatever this export actually kept. A marker
 * whose window shares no row with the export is simply absent from [CaptureArchiveDescriptor.markers]
 * — see `SparseStageAccumulator.markerClips` (export side) and [reanchorImportedCaptureNotes] (import side, which
 * treats the absence as "drop this marker's jump, keep its note and screenshot").
 */
data class CaptureArchiveMarker(
    val noteBlockId: String,
    val firstOrdinal: Int,
    val lastOrdinal: Int,
)

data class ImportedCapture(
    val logFile: File,
    val videoFile: File?,
    // The sparse Logcat timing; null for a stream archive, whose video sits on the host clock.
    val timeline: CaptureTimeline?,
    val descriptor: CaptureArchiveDescriptor,
    /** The archive, descriptor, or extracted directory supplied by the caller. */
    val source: File,
    // Appended last (Phase 4). The RAW notes decoded straight from the `notes.ann` asset — still numbered against
    // the ORIGINAL capture session, not this archive's own freshly parsed log. Callers that actually open the log
    // (AppState.openCaptureFile has the only production `logData`) must run this through
    // [reanchorImportedCaptureNotes] before showing it; capture does not do that itself here because it has no parsed
    // log to re-anchor against, only the raw log FILE. Null when the archive carries no notes.
    val notes: Annotations? = null,
    // Appended last. The descriptor's screenshot assets resolved inside the opened archive root, in
    // descriptor order; the imported snapshot session re-exports them from here.
    val screenshotFiles: List<File> = emptyList(),
    /** Parsed v5 segment manifest; null for a stream archive. */
    val sparseSyncMetadata: CaptureSyncMetadata? = null,
    /**
     * The directory every descriptor asset path is relative to: the folder that holds `capture.indagium.json`
     * (an in-place capture folder, where [logFile] lives in `logs/`, not here) or the extraction directory of
     * a ZIP. Appended last; null only for a value built outside [CaptureArchiveReader].
     */
    val root: File? = null,
    /**
     * Keeps a ZIP's extraction directory leased and in use for as long as a consumer reads its files; null for an
     * in-place folder or a value built outside [CaptureArchiveReader]. Appended last. Whoever opened the capture owns
     * it: a consumer that outlives the opener (a tab's imported snapshot) takes its own [CaptureExtractionUse.retain].
     */
    val extractionUse: CaptureExtractionUse? = null,
    /** The decoded `profile.json` of a stream archive; null for a Logcat archive. Appended last. */
    val logProfile: LogFormatProfile? = null,
    /** The cut's `.line-timing` clock of a stream text archive; null otherwise. Appended last. */
    val lineTiming: ScriptLogReceiptTiming? = null,
) : AutoCloseable {
    /** Releases [extractionUse]; safe to call more than once. */
    override fun close() {
        extractionUse?.close()
    }
}

open class CaptureArchiveException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * The archive or folder is in a format this build does not read. It is still an ordinary ZIP or folder around a log,
 * so a caller that only needs the log can read it that way; [message] tells the user how to convert the recording.
 */
class CaptureArchiveTooOldException : CaptureArchiveException(
    "This recording was saved by Indagium 1.8.12 or earlier, and this version can no longer open it. " +
        "Open it in Indagium 1.10.1 and save it again to convert it.",
)
