package com.indagium.ui

import com.indagium.capture.CaptureExportResult
import com.indagium.capture.StreamArchiveRequest
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureManifestStore
import com.indagium.capture.StreamRecordIndex
import com.indagium.capture.spanOf
import com.indagium.capture.streamRecordingLeaseError
import com.indagium.capture.useStreamRecording
import com.indagium.capture.withClockTolerance
import com.indagium.debug.AppLogger
import com.indagium.model.Annotations
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.utils.logFormatProfileFromJson
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException

/** How the archive is named. */
internal sealed interface StreamSnapshotNaming {
    /** The popover's name: the capture settings' template. A file that already exists is "Already saved", never overwritten. */
    data object Rendered : StreamSnapshotNaming

    /** The AI tool's name: [filename] or the rendered one, then the first free "-N" variant, so nothing is refused or overwritten. */
    data class Unique(val filename: String?) : StreamSnapshotNaming
}

/** A save that is refused before any file is written; [message] is for the user (the popover's error line, the AI operation's error). */
internal open class StreamSnapshotRefusedException(message: String) : IllegalStateException(message)

/** The rendered destination already exists: the popover's "Already saved" line, which links to [file]. */
internal class StreamSnapshotAlreadySavedException(val file: File) : StreamSnapshotRefusedException("Already saved: ${file.name}")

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
    val naming: StreamSnapshotNaming = StreamSnapshotNaming.Rendered,
)

/** The index of the recording as it was when the save started, and what the choice resolved to against it. */
private class SnapshotResolved(val index: StreamRecordIndex, val resolution: StreamSnapshotResolution)

/**
 * One snapshot save: it reads the manifest as it is on disk now (a live recording's manifest names its timing and video while
 * recording), indexes the recording, resolves the popover's choice to records, saves them, and then advances the manifest's cursor
 * and counter through [StreamCaptureManifestStore]. The popover runs it as an export job ([run]); the AI tool `export_capture_snapshot`
 * calls [saveStreamSnapshot] directly. Both save the same archive.
 */
internal class StreamSnapshotSave(
    private val appState: AppState,
    private val saves: StreamCaptureSaves,
    private val request: StreamSnapshotRequest,
) {
    /** The popover's export job: the save, then its result, a refusal as the error line, an existing file as "Already saved". */
    suspend fun run(report: AppState.CaptureExportReport) {
        try {
            // The index scan and the copy both block on disk: interruptible so Cancel stops them and the exporter cleans up.
            val result = runInterruptible { saveStreamSnapshot(report::status) }
            report.result(result)
            if (request.openAfter) appState.openCaptureFile(result.file)
        } catch (existing: StreamSnapshotAlreadySavedException) {
            report.warning(CaptureExportWarning(existing.message.orEmpty(), existing.file))
        } catch (refused: StreamSnapshotRefusedException) {
            report.error(refused.message.orEmpty())
        }
    }

    /**
     * Blocking and interruptible: run it on an IO thread. Saves what [request] asks for and returns the export result. Throws a
     * [StreamSnapshotRefusedException] when nothing can or should be saved (no readable manifest or profile, a range with no
     * record, a format that cannot be cut, an existing file with [StreamSnapshotNaming.Rendered]) and the exporter's own
     * exceptions when the save fails. The manifest's cursor and counter move only after the archive is in place.
     */
    fun saveStreamSnapshot(onStatus: (String) -> Unit): CaptureExportResult =
        // From reading the manifest to advancing its cursor and counter, one snapshot of a recording at a time.
        saves.withSnapshotLock(request.recording) {
            // Stop can release the recorder's lease while a live snapshot is still reading its files.
            useStreamRecording(request.recording, onFailure = { refuse(it.message) }) { saveLocked(onStatus) }
        }

    private fun saveLocked(onStatus: (String) -> Unit): CaptureExportResult {
        if (!request.live) streamRecordingLeaseError(request.recording)?.let { refuse(it) }
        val manifestFile = StreamCaptureManifest.fileFor(request.recording)
        // A live recording's video start is the launch time until the script reports its first frame: take the reported one before planning.
        if (request.live) appState.refreshLiveVideoStart(request.recording)
        val manifest = StreamCaptureManifest.read(manifestFile)?.takeIf { request.recording.isFile }
            ?: refuse("The recording's manifest could not be read")
        val profile = request.pinnedProfile ?: logFormatProfileFromJson(manifest.profileJson)
            ?: refuse("The recording's log format profile could not be read")
        // Live All is a cut of complete records only. Only a stopped All copies every byte.
        if (!request.live && request.choice.range == SnapshotRangeChoice.ALL) saves.exporter.requireLogWithinLimit(request.recording.length())
        onStatus("Reading the recording…")
        val resolved = resolve(manifest, profile)
        val plan = when (val resolution = resolved.resolution) {
            is StreamSnapshotRefusal -> refuse(resolution.message)
            is StreamSnapshotPlan -> resolution
        }
        val destination = destinationFor(manifest, plan)
        val index = resolved.index
        val scriptDltWindow = scriptDltWindow(manifest, profile, index)
        val cursorOffset = if (scriptDltWindow != null && plan.records == null) {
            index.scriptDltClockOffset(scriptDltWindow, manifest.firstLogOutputEpochMs)
        } else {
            index.dltClockOffsetMs
        }
        val saved = savedThrough(index, plan.records, cursorOffset, rawScriptClock = scriptDltWindow != null && plan.records == null)
        val markers = streamMarkersFor(request.notes, request.rows, index, profile, request.recording, cut = plan.records != null)
        val result = saves.exporter.export(
            StreamArchiveRequest(
                recording = request.recording, manifest = manifest, profile = profile, index = index, destination = destination,
                notes = request.notes, range = plan.range, records = plan.records, live = request.live,
                videoLive = request.live && appState.streamVideoMayStillChange(request.recording),
                includeVideo = request.choice.includeVideo, format = request.choice.format, markers = markers,
            ),
            onStatus = onStatus,
        )
        advanceManifest(manifestFile, saved, scriptDltWindow, cursorOffset)
        return result
    }

    private fun refuse(message: String): Nothing = throw StreamSnapshotRefusedException(message)

    private fun destinationFor(manifest: StreamCaptureManifest, plan: StreamSnapshotPlan): File {
        val rendered = saves.destinationFor(request.recording, manifest, plan.range, request.choice.format)
        return when (val naming = request.naming) {
            StreamSnapshotNaming.Rendered -> rendered.also { if (it.exists()) throw StreamSnapshotAlreadySavedException(it) }
            is StreamSnapshotNaming.Unique -> uniqueSnapshotDestination(requireNotNull(rendered.parentFile), naming.filename ?: rendered.name)
        }
    }

    private fun resolve(manifest: StreamCaptureManifest, profile: LogFormatProfile): SnapshotResolved {
        val dlt = profile.engine == LogFormatEngine.DLT
        val index = streamRecordIndex(
            request.recording, profile, manifest, request.rows, request.live,
            useHostClock = request.live || request.choice.range != SnapshotRangeChoice.ALL,
        )
        val context = StreamSnapshotContext(
            manifest = manifest, index = index, live = request.live, nowEpochMs = System.currentTimeMillis(), playheadVideoMs = request.playheadVideoMs,
            selection = streamSelectedRows(request.rows, request.selected, dlt, firstRecordLine = index.headerLines + 1L), dlt = dlt,
        )
        return SnapshotResolved(index, resolveStreamSnapshot(request.choice, context))
    }

    private fun scriptDltWindow(manifest: StreamCaptureManifest, profile: LogFormatProfile, index: StreamRecordIndex): LongRange? {
        // DLT Viewer text and headerless frames use the text index, with timing planned even when receipts are absent.
        if (manifest.kind != StreamCaptureKind.SCRIPT || profile.engine != LogFormatEngine.DLT || index.timingPlanned) return null
        return manifest.startedEpochMs..streamRecordingEndEpochMs(request.recording, manifest, request.live)
    }

    /** How far a save reached, which "since last save" continues after: the latest receive time and the end byte of the saved records. */
    private class SavedThrough(val epochMs: Long?, val byte: Long)

    /** Null without records. */
    private fun savedThrough(index: StreamRecordIndex, records: IntRange?, offset: Long?, rawScriptClock: Boolean): SavedThrough? {
        val saved = records ?: 0 until index.size
        if (saved.isEmpty()) return null
        // A whole archive keeps its storage-clock coverage. Only the snapshot cursor needs the host time.
        val epoch = if (rawScriptClock) offset?.let { index.spanOf(saved).endEpochMs + it } else index.spanOf(saved).endEpochMs
        return SavedThrough(epoch, index.record(saved.last).byteEnd)
    }

    /** A save that worked is not failed by its bookkeeping: a manifest that cannot be updated only costs the next snapshot its cursor. */
    private fun advanceManifest(manifestFile: File, saved: SavedThrough?, scriptDltWindow: LongRange?, scriptDltOffset: Long?) {
        try {
            StreamCaptureManifestStore.update(manifestFile) { current ->
                val priorTime = if (scriptDltWindow == null) {
                    current.saveCursorEpochMs
                } else {
                    scriptDltHostCursor(current.saveCursorEpochMs, scriptDltWindow, scriptDltOffset)
                }
                current.copy(
                    exportCounter = current.exportCounter + 1,
                    saveCursorEpochMs = listOfNotNull(priorTime, saved?.epochMs).maxOrNull(),
                    saveCursorByte = listOfNotNull(current.saveCursorByte, saved?.byte).maxOrNull(),
                )
            }
        } catch (failure: IOException) {
            AppLogger.warn("capture", "Could not update the capture manifest after saving", failure)
        }
    }
}

/** Earlier whole exports could leave a device-clock cursor outside the capture window. */
internal fun scriptDltHostCursor(cursor: Long?, window: LongRange, offset: Long?): Long? {
    if (cursor == null || cursor in window) return cursor
    val accepted = window.withClockTolerance()
    val shifted = offset?.takeIf { it != 0L }?.let { cursor + it }
    return shifted?.takeIf { it in accepted } ?: cursor.takeIf { it in accepted }
}
