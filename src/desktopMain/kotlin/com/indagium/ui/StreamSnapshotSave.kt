package com.indagium.ui

import com.indagium.capture.StreamArchiveRequest
import com.indagium.capture.StreamCaptureArchiveExporter
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureManifestStore
import com.indagium.capture.StreamRecordIndex
import com.indagium.capture.spanOf
import com.indagium.capture.streamMarkerWindows
import com.indagium.debug.AppLogger
import com.indagium.model.Annotations
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.utils.logFormatProfileFromJson
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException

/** What a snapshot click captured: the choice, and the tab state it depends on, frozen at click time. */
internal data class StreamSnapshotRequest(
    val recording: File,
    val choice: StreamSnapshotChoice,
    val live: Boolean,
    val openAfter: Boolean,
    val notes: Annotations?,
    val rows: List<LogEntry>,
    val selected: Set<Int>,
    val pinnedProfile: LogFormatProfile?,
    val playheadVideoMs: Long?,
)

/** The index of the recording as it was when the save started, and what the choice resolved to against it. */
private class SnapshotResolved(val index: StreamRecordIndex, val resolution: StreamSnapshotResolution)

/**
 * One snapshot save, run on the export job's IO scope: it reads the manifest as it is on disk now (a live recording's manifest
 * names its timing and video while recording), indexes the recording, resolves the popover's choice to records, saves them, and
 * then advances the manifest's cursor and counter through [StreamCaptureManifestStore].
 */
internal class StreamSnapshotSave(
    private val appState: AppState,
    private val saves: StreamCaptureSaves,
    private val request: StreamSnapshotRequest,
) {
    suspend fun run(report: AppState.CaptureExportReport) {
        val manifestFile = StreamCaptureManifest.fileFor(request.recording)
        val manifest = StreamCaptureManifest.read(manifestFile)
        if (manifest == null || !request.recording.isFile) {
            report.error("The recording's manifest could not be read")
            return
        }
        val profile = request.pinnedProfile ?: logFormatProfileFromJson(manifest.profileJson)
        if (profile == null) {
            report.error("The recording's log format profile could not be read")
            return
        }
        // The index scan and the copy both block on disk: interruptible so Cancel stops them and the exporter cleans up.
        val resolved = runInterruptible {
            report.status("Reading the recording…")
            resolve(manifest, profile)
        }
        val plan = when (val resolution = resolved.resolution) {
            is StreamSnapshotRefusal -> {
                report.error(resolution.message)
                return
            }
            is StreamSnapshotPlan -> resolution
        }
        val destination = saves.destinationFor(request.recording, manifest, plan.range, request.choice.format)
        if (destination.exists()) {
            report.warning(CaptureExportWarning("Already saved: ${destination.name}", destination))
            return
        }
        val result = runInterruptible {
            val markers = streamMarkerWindows(request.notes, request.rows, resolved.index, dlt = profile.engine == LogFormatEngine.DLT)
            StreamCaptureArchiveExporter().export(
                StreamArchiveRequest(
                    recording = request.recording, manifest = manifest, profile = profile, index = resolved.index, destination = destination,
                    notes = request.notes, range = plan.range, records = plan.records, live = request.live,
                    includeVideo = request.choice.includeVideo, format = request.choice.format, markers = markers,
                ),
                onStatus = report::status,
            )
        }
        advanceManifest(manifestFile, savedThrough(resolved.index, plan.records))
        report.result(result)
        if (request.openAfter) appState.openCaptureFile(result.file)
    }

    private fun resolve(manifest: StreamCaptureManifest, profile: LogFormatProfile): SnapshotResolved {
        val dlt = profile.engine == LogFormatEngine.DLT
        val index = streamRecordIndex(request.recording, profile, manifest, request.rows, request.live)
        val context = StreamSnapshotContext(
            manifest = manifest, index = index, live = request.live, nowEpochMs = System.currentTimeMillis(), playheadVideoMs = request.playheadVideoMs,
            selection = streamSelectedRows(request.rows, request.selected, dlt), dlt = dlt,
        )
        return SnapshotResolved(index, resolveStreamSnapshot(request.choice, context))
    }

    /** The latest receive time among the saved records, which "since last save" continues after; null without records. */
    private fun savedThrough(index: StreamRecordIndex, records: IntRange?): Long? {
        val saved = records ?: 0 until index.size
        return if (saved.isEmpty()) null else index.spanOf(saved).endEpochMs
    }

    /** A save that worked is not failed by its bookkeeping: a manifest that cannot be updated only costs the next snapshot its cursor. */
    private fun advanceManifest(manifestFile: File, savedThroughEpochMs: Long?) {
        try {
            StreamCaptureManifestStore.update(manifestFile) { current ->
                current.copy(
                    exportCounter = current.exportCounter + 1,
                    saveCursorEpochMs = listOfNotNull(current.saveCursorEpochMs, savedThroughEpochMs).maxOrNull(),
                )
            }
        } catch (failure: IOException) {
            AppLogger.warn("capture", "Could not update the capture manifest after saving", failure)
        }
    }
}
