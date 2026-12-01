package com.indagium.ui

import com.indagium.capture.StreamCaptureManifest
import com.indagium.utils.logFormatProfileFromJson
import java.io.File

/**
 * One "Mark issue" press in the DLT or script capture [AppState.markStreamIssue] found recording: reads the recording's manifest and
 * profile (disk work, so this runs on the IO scope), binds a [StreamMarkerWriter] to the tab's Notes, the tab's Undo and the strip's
 * status line, and runs its two steps.
 */
internal class StreamMarkIssue(private val appState: AppState, private val status: MarkerStatusSink) {
    suspend fun press(tabId: String) {
        val recording = appState.tab(tabId)?.sourcePath?.let(::File) ?: return failed("the recording is not on disk")
        val manifestFile = StreamCaptureManifest.fileFor(recording)
        val manifest = StreamCaptureManifest.read(manifestFile) ?: return failed("the recording's manifest could not be read")
        val profile = appState.pinnedLogFormatProfile(tabId) ?: logFormatProfileFromJson(manifest.profileJson)
            ?: return failed("the recording's log format profile could not be read")
        val writer = StreamMarkerWriter(
            target = TabMarkerNotes(appState, tabId),
            rowsNow = { appState.tab(tabId)?.logData.orEmpty() },
            // The receipt file of a running capture is read again at every step: it grows with the capture.
            rowTime = {
                streamRowEpochMs(profile, streamLineTiming(recording, manifest, allowPartialTail = true), System.currentTimeMillis())
            },
            captureEnded = {
                if (appState.isStreamCaptureActive(tabId)) null else StreamCaptureManifest.read(manifestFile)?.endedEpochMs ?: System.currentTimeMillis()
            },
            status = status,
            undo = appState.tabMarkerUndo(tabId),
        )
        val context = writer.begin(MARKER_DEFAULT_LABEL, null, manifest, appState.settings.captureSettings)
        writer.finishWindow(context)
    }

    private fun failed(reason: String) = status.report("Mark issue failed: $reason")
}
