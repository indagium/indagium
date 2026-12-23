package com.indagium.capture

import com.indagium.model.Annotations
import com.indagium.model.LogFormatProfile
import java.io.File
import java.io.IOException

// The capture archive's public names and versions, and the model types a written or opened archive is described with.

const val CAPTURE_DESCRIPTOR_NAME = "capture.indagium.json"

/** v3's flat layout replaces the old `notes/capture.ann`; the boilerplate line naming both is kept
 *  here (rather than inlined at every call site) since [captureWithIndagiumBlurb] and the allowlist
 *  in [validateEntriesAndFindDescriptor] must always agree on the exact filename. */
const val CAPTURED_WITH_INDAGIUM_NAME = "captured_with_indagium.txt"

// v3 (archive v3: flat layout) bumped this 2 -> 3 for the flattened directory layout (no more
// logs/, video/, mapping/, notes/ subfolders — see this file's own module doc) and the simplified
// descriptor shape (drops the full settings dump, quality/uncertainty, requested-vs-actual video
// starts, and per-asset sizeBytes in favor of one sha256 map). parseDescriptor still reads v1's
// nested logs/video/mapping/notes/capture.ann layout and v2's optional notes/markers keys — see
// its own doc for exactly which reads stay conditional on `version`. Bumping this on every
// backward-incompatible WRITER change (not on every new optional field) is what makes an old build
// fail with an honest "unsupported/newer archive version" instead of a confusing "unreferenced
// file" error.
//
// This is the READER's maximum. Writers choose their own version: Logcat exports keep writing
// [CAPTURE_LOGCAT_ARCHIVE_VERSION] so every older Indagium still opens them, and stream (DLT and
// script) exports write [CAPTURE_STREAM_ARCHIVE_VERSION], which an older build rejects with its
// own "Unsupported capture archive version" message.
const val CAPTURE_ARCHIVE_VERSION = 6

/** The version every Logcat export writes (sparse v5 layout). Unchanged by the stream kind, so Logcat archives stay byte-identical. */
const val CAPTURE_LOGCAT_ARCHIVE_VERSION = 5

/** The version of a stream-kind archive (DLT TCP and script captures). */
const val CAPTURE_STREAM_ARCHIVE_VERSION = 6

/** [sizeBytes]/[sha256] are always populated in memory (computed from the staged file at export
 *  time, or from the zip entry + sha256 map at import time) even though v3's own JSON no longer
 *  writes a per-asset size — see [CaptureArchiveDescriptor.toJson]/[parseDescriptor]. */
data class CaptureArchiveAsset(val path: String, val sizeBytes: Long, val sha256: String)

data class CaptureArchiveDevice(
    val serial: String,
    val state: String,
    val model: String,
    val emulator: Boolean,
)

/**
 * v3 (archive v3: flat and simpler): the JSON descriptor's own shape shrank a lot, but this
 * in-memory type stays close to its v1/v2 predecessor — [parseDescriptor] fills every field the
 * same way regardless of which version it read, so nothing downstream needs to branch on
 * [formatVersion]. Dropped entirely relative to v1/v2 (per the archive-v3 plan): the full
 * [CaptureSettings] dump (nothing outside the archive code ever read `descriptor.settings` back), `quality`/
 * `uncertaintyMs` (same — only ever fed straight into [CaptureTimeline], which is happy to default
 * them), and the coverage object's `videoRequestedStartMs` (display-only, never read back either).
 * [app] is the writer's own version string ("Indagium 1.8.6"); empty for a v1/v2 archive, which
 * never recorded one.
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
    // Non-null only for a v1/v2 archive's row-by-row mapping file. v3 replaced the whole mapping
    // file with a single sync anchor instead — see [syncAnchor] and
    // com.indagium.capture.estimateCaptureSyncAnchor.
    val mapping: CaptureArchiveAsset?,
    val video: CaptureArchiveAsset?,
    val videoStartMs: Long?,
    val videoEndMs: Long?,
    val screenshots: List<CaptureArchiveAsset>,
    // Both optional on read (parseDescriptor), so a v1 archive — which has neither key at all —
    // still opens: null/empty is exactly what "this session had no Mark issue notes, or
    // markerNotesInSnapshot was off" already means for a v2/v3 archive built the same way.
    val notes: CaptureArchiveAsset?,
    val markers: List<CaptureArchiveMarker>,
    // v3 only, appended last per this class's own convention (see CaptureSettings's comment on the
    // same pattern): the single log-row <-> video-position pin this export's writer estimated in
    // place of the old per-row mapping file — see estimateCaptureSyncAnchor. Null for a v1/v2
    // archive (which instead has a non-null [mapping]), and also null for a v3 archive exported/
    // finalized with no video, or with no row that had both a parseable log timestamp and a known
    // video position.
    val syncAnchor: CaptureSyncAnchor? = null,
    /** v4 bounded JSONL row timing asset; row ordinals restart at one for every archive cut. */
    val timeline: CaptureArchiveAsset? = null,
    /** v4 device-offline intervals, relative to the export's first elapsed millisecond. */
    val availabilityIntervals: List<CaptureAvailabilityInterval> = emptyList(),
    /** Session elapsed value represented by timeline row 0; every child archive cut rebases this. */
    val timelineBaseElapsedMs: Long = 0L,
    /** Timeline duration from [timelineBaseElapsedMs], including trailing periods without log rows. */
    val timelineDurationMs: Long = 0L,
    /** Whether unavailable cards are already part of the exported media track. */
    val availabilityFramesRendered: Boolean = false,
    /** Frozen record-time preference; null only for legacy archives. */
    val showUnavailableFrames: Boolean? = null,
    /** v5 sparse raw-log block index; per-row timelines are not written by this format. */
    val blocks: CaptureArchiveAsset? = null,
    /** v5 checksummed anchor/segment metadata. */
    val sparseSync: CaptureArchiveAsset? = null,
    /** v6: [CaptureArchiveKind.STREAM] for a DLT or script capture; every older archive is [CaptureArchiveKind.LOGCAT]. */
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

/** What an archive holds: a Logcat capture session (v1-v5) or a DLT/script stream recording (v6). */
enum class CaptureArchiveKind { LOGCAT, STREAM }

/** The origin of a stream archive: [endpoint] (`host:port`) only for [StreamCaptureKind.DLT_TCP]. */
data class CaptureArchiveStreamSource(val type: StreamCaptureKind, val title: String, val endpoint: String? = null)

/**
 * One marker's EXPORT-LOCAL ordinal window — the numbering `forEachSelectedRecord` assigns this
 * export's own rows (one increment per row that carries a `rowOrdinal`) and the reopened tab's own
 * LogParser reproduces 1:1 (see CaptureMarkerCodec's doc on why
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
    // Non-null only for a v1/v2 archive's row-by-row mapping. v3 exposes [syncAnchor] instead — see
    // CaptureArchiveDescriptor.mapping/syncAnchor for which one a given formatVersion populates.
    val timeline: CaptureTimeline?,
    val descriptor: CaptureArchiveDescriptor,
    /** The archive, descriptor, or extracted directory supplied by the caller. */
    val source: File,
    // Appended last (Phase 4). The RAW notes decoded straight from the notes asset (`notes.ann` in
    // v3, `notes/capture.ann` in v1/v2) — still numbered against the ORIGINAL capture session, not
    // this archive's own freshly parsed log. Callers that
    // actually open the log (AppState.openCaptureFile has the only production `logData`) must run
    // this through [reanchorImportedCaptureNotes] before showing it; capture does not do that itself
    // here because it has no parsed log to re-anchor against, only the raw log FILE. Null for a v1
    // archive, or when the exporting session had markerNotesInSnapshot off.
    val notes: Annotations? = null,
    // v3 only, appended last per this class's own convention above. AppState turns this straight
    // into a plain VideoAnchor(videoMs, logData[row-1].id) — see AppState.openCaptureFile/
    // restoreCaptureLink/attachFinalizedCapture — rather than rehydrating a CaptureTimeline. Null
    // for v1/v2 (which populate [timeline] instead) and for a v3 archive with no usable estimate.
    val syncAnchor: CaptureSyncAnchor? = null,
    // Appended last. Non-null only when the load-time guard (recomputeStaleInPlaceSyncAnchor)
    // replaced a descriptor anchor that pointed at a pre-recording row: this is that original,
    // wrong anchor, so a caller that persisted it elsewhere (a restored tab's autosaved VideoAnchor)
    // can tell "untouched stale anchor" from a deliberate manual re-link.
    val staleSyncAnchor: CaptureSyncAnchor? = null,
    // Appended last. The descriptor's screenshot assets resolved inside the opened archive root, in
    // descriptor order; the imported snapshot session re-exports them from here.
    val screenshotFiles: List<File> = emptyList(),
    /** Parsed v5 segment manifest; null for all older archive versions. */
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

class CaptureArchiveException(message: String, cause: Throwable? = null) : IOException(message, cause)
