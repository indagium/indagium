package com.indagium.ui

import com.indagium.capture.StreamCaptureManifest
import com.indagium.utils.logFormatProfileFromJson
import java.io.File

/**
 * One "Mark issue" press in the DLT or script capture [AppState.markStreamIssue] found recording: reads the recording's manifest and
 * profile (disk work, so this runs on the IO scope), binds a [StreamMarkerWriter] to the tab's Notes, the tab's Undo and the strip's
 * status line, and runs its two steps. The strip presses with the default label and no note; the AI tool `mark_device_issue` passes
 * its own. [begin] and [Begun] let a test lane write the Note first and collect the window later.
 */
internal class StreamMarkIssue(
    private val appState: AppState,
    private val status: MarkerStatusSink,
    /** False for an AI test lane's marker, which has no Undo affordance. */
    private val undoable: Boolean = true,
) {
    /** A press that has written its Note: its [writer] finishes the trailing window (and may attach a picture first). */
    internal class Begun(val writer: StreamMarkerWriter, val context: StreamMarkerContext)

    /**
     * Returns the marker once its trailing window has been collected; null, after reporting why on the status line, when the press
     * could not be made (nothing was written then).
     */
    suspend fun press(tabId: String, label: String = MARKER_DEFAULT_LABEL, noteText: String? = null): StreamMarkerContext? {
        val begun = begin(tabId, label, noteText) ?: return null
        begun.writer.finishWindow(begun.context)
        return begun.context
    }

    /**
     * Step 1 of a press: commits the Note with the leading half of the window. Null, after reporting why, when it could not be made. The
     * caller runs [Begun.writer]'s `finishWindow` (the strip and the AI tool at once; a test lane in the background).
     */
    fun begin(tabId: String, label: String = MARKER_DEFAULT_LABEL, noteText: String? = null): Begun? {
        val recording = appState.tab(tabId)?.sourcePath?.let(::File) ?: return failed("the recording is not on disk")
        val manifestFile = StreamCaptureManifest.fileFor(recording)
        appState.refreshLiveVideoStart(recording)
        val manifest = StreamCaptureManifest.read(manifestFile) ?: return failed("the recording's manifest could not be read")
        val profile = appState.pinnedLogFormatProfile(tabId) ?: logFormatProfileFromJson(manifest.profileJson)
            ?: return failed("the recording's log format profile could not be read")
        val writer = StreamMarkerWriter(
            target = TabMarkerNotes(appState, tabId),
            rowsNow = { appState.tab(tabId)?.logData.orEmpty() },
            // The receipt file of a running capture is read again at every step: it grows with the capture.
            rowTime = { rowCount ->
                val timing = streamLineTiming(recording, manifest, allowPartialTail = true)
                streamRowEpochMs(profile, timing, System.currentTimeMillis(), recording, rowCount)
            },
            captureEnded = {
                if (appState.isStreamCaptureActive(tabId)) null else StreamCaptureManifest.read(manifestFile)?.endedEpochMs ?: System.currentTimeMillis()
            },
            status = status,
            awaitRows = { appState.awaitStreamRows(tabId, it) },
            undo = if (undoable) appState.tabMarkerUndo(tabId) else null,
        )
        return Begun(writer, writer.begin(label, noteText, manifest, appState.settings.captureSettings))
    }

    private fun failed(reason: String): Begun? {
        status.report("Mark issue failed: $reason")
        return null
    }
}
