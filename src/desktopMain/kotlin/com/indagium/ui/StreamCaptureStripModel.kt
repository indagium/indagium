package com.indagium.ui

import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import java.io.File

/** What a video script that could not start reports first; the strip tells a failed start from a video still starting by it. */
internal const val STREAM_VIDEO_START_FAILED = "Could not start video"

/** The status line prefix for a control script that could not describe itself. */
internal const val STREAM_CONTROL_FAILED = "Control script"

private const val STATUS_SEPARATOR = " · "
private val REDUNDANT_STATUS_PARTS = setOf(
    "Receiving DLT", "Receiving script output", "Video script started", "Recording saved", "Video saved",
)

/** Where a DLT or script capture strip is: being recorded, stopped with its recording, or found still marked as recording (interrupted). */
internal enum class StreamStripPhase { RECORDING, STOPPED, INTERRUPTED }

/** [recording] is true until the capture has finished its files; a manifest still marked RECORDING without that means it was interrupted. */
internal fun streamStripPhase(recording: Boolean, manifest: StreamCaptureManifest?): StreamStripPhase = when {
    recording -> StreamStripPhase.RECORDING
    manifest?.state == StreamCaptureState.RECORDING -> StreamStripPhase.INTERRUPTED
    else -> StreamStripPhase.STOPPED
}

/** The two texts of the strip's source chip: the bold name and the small monospace detail. */
internal data class StreamSourceChip(val name: String, val detail: String)

/** DLT: `DLT` and `host:port`; script: the configuration's name and `Script`; no manifest yet: the tab's title alone. */
internal fun streamSourceChip(manifest: StreamCaptureManifest?, tabTitle: String): StreamSourceChip = when (manifest?.kind) {
    StreamCaptureKind.DLT_TCP -> StreamSourceChip("DLT", manifest.endpoint.orEmpty())
    StreamCaptureKind.SCRIPT -> StreamSourceChip(manifest.title, "Script")
    null -> StreamSourceChip(tabTitle, "")
}

/**
 * How long the recording ran in ms: until [nowEpochMs] while being recorded, else until the manifest's end, else until
 * [lastWriteEpochMs] (the recording file's last write). Zero without a manifest.
 */
internal fun streamElapsedMs(phase: StreamStripPhase, manifest: StreamCaptureManifest?, nowEpochMs: Long, lastWriteEpochMs: Long?): Long {
    manifest ?: return 0L
    val end = when (phase) {
        StreamStripPhase.RECORDING -> nowEpochMs
        else -> manifest.endedEpochMs ?: lastWriteEpochMs ?: manifest.startedEpochMs
    }
    return (end - manifest.startedEpochMs).coerceAtLeast(0L)
}

/**
 * The part of a capture's status text the strip's status cluster does not already say: an error, a limit, a reset, a video failure.
 * "Receiving DLT" and the like are dropped as redundant; null when nothing is left.
 */
internal fun streamStatusDetail(status: String?): String? =
    status?.split(STATUS_SEPARATOR)?.map(String::trim)?.filter { it.isNotEmpty() && it !in REDUNDANT_STATUS_PARTS }
        ?.joinToString(STATUS_SEPARATOR)?.takeIf { it.isNotEmpty() }

/** The video pill of a DLT or script strip. */
internal enum class StreamVideoPill(val label: String, val recording: Boolean) {
    RECORDING("Video REC", true),
    FAILED("Video failed", false),
    SAVED("Video saved", false),
}

/**
 * The pill the strip shows, if any. While recording: [hasVideoScript] (the capture was started with a video script) and the manifest
 * naming a video means its recorder runs; no video named and a start failure in [status] means it failed; a video still starting
 * shows nothing yet. Stopped: a manifest that names a video. Interrupted, or no video at all: none.
 */
internal fun streamVideoPill(
    phase: StreamStripPhase,
    hasVideoScript: Boolean,
    manifest: StreamCaptureManifest?,
    status: String?,
): StreamVideoPill? = when (phase) {
    StreamStripPhase.RECORDING -> when {
        !hasVideoScript -> null
        manifest?.videoFileName != null -> StreamVideoPill.RECORDING
        status?.contains(STREAM_VIDEO_START_FAILED) == true -> StreamVideoPill.FAILED
        else -> null
    }
    StreamStripPhase.STOPPED -> StreamVideoPill.SAVED.takeIf { manifest?.videoFileName != null }
    StreamStripPhase.INTERRUPTED -> null
}

/** The session limit the storage meter measures against; null (a plain size) when none is set. */
internal fun streamStorageLimitBytes(sessionLimitBytes: Long): Long? = sessionLimitBytes.takeIf { it > 0L }

/** What the strip reads from disk: the recording's size plus its video's, and when the recording was last written (null when unknown). */
internal data class StreamDiskStats(val bytes: Long = 0L, val lastWriteEpochMs: Long? = null)

/** Reads file sizes and times: run it off the UI thread. */
internal fun streamDiskStats(recordingPath: String?, videoFileName: String?): StreamDiskStats {
    val recording = recordingPath?.takeIf { '!' !in it }?.let(::File) ?: return StreamDiskStats()
    val video = videoFileName?.takeIf { File(it).name == it }?.let { File(recording.absoluteFile.parentFile, it) }
    return StreamDiskStats(recording.length() + (video?.length() ?: 0L), recording.lastModified().takeIf { it > 0L })
}

/** The Save Compact button's tooltip, with the AV1 part only for a recording that has a video. */
internal fun streamSaveCompactTooltip(hasVideo: Boolean): String =
    "Save the complete recording as Indagium Compact (.ind, zstd log" + if (hasVideo) " + AV1)" else ")"
