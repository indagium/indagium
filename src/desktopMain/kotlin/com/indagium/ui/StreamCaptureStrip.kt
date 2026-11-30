package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Save
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.capture.StreamCaptureManifest
import com.indagium.model.LogTab
import com.indagium.update.revealInFileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The strip of a DLT or script capture tab. While recording: the status, the optional reset and Stop. Once stopped (or restored
 * after a restart, or found interrupted) with a recording manifest beside the file: the status, Save ZIP and Open folder, and
 * under them the same saved / already saved / error / cancel line a Logcat save shows. The manifest is read off the UI thread.
 */
@Composable
internal fun StreamCaptureStrip(state: AppState, tab: LogTab, onReturnFocus: () -> Unit) {
    val manifest by produceState<StreamCaptureManifest?>(null, tab.sourcePath, tab.tailing, state.captureExportResult) {
        value = withContext(Dispatchers.IO) { state.streamCaptureManifestFor(tab) }
    }
    val status = tab.streamCaptureStatus ?: manifest?.let { "${it.title} · recording stopped" } ?: return
    Column(Modifier.fillMaxWidth().background(tc().p).padding(horizontal = 10.dp, vertical = 5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            AppText(status, modifier = Modifier.weight(1f), color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            if (tab.tailing) {
                state.activeCaptureResetAction(tab.id)?.let { CaptureResetButton(state, it) }
                AppButton("Stop", {
                    state.stopStreamCaptureTab(tab.id)
                    onReturnFocus()
                }, modifier = Modifier.testTag("capture-stream-stop"))
            } else if (manifest != null) {
                StreamSaveButtons(state, tab, manifest, onReturnFocus)
            } else {
                tab.sourcePath?.let { path -> AppButton("Show file", { revealInFileManager(File(path)) }) }
            }
        }
        CaptureResetFeedback(state)
        if (!tab.tailing) state.streamCaptureExportOwner(tab, manifest)?.let { CaptureExportStatusLine(state, it, onReturnFocus) }
    }
}

@Composable
private fun StreamSaveButtons(state: AppState, tab: LogTab, manifest: StreamCaptureManifest?, onReturnFocus: () -> Unit) {
    val owner = state.streamCaptureExportOwner(tab, manifest)
    val saving = state.captureExportBusy && owner != null && state.captureExportOwner == owner
    ToolbarBtn(
        label = if (saving) "Saving…" else "Save ZIP",
        icon = Icons.Outlined.Save,
        tooltip = "Save the complete recording as a ZIP archive",
        enabled = state.canSaveStreamCapture(tab, manifest) && !state.captureExportBusy,
        modifier = Modifier.height(30.dp).testTag("capture-stream-save-zip"),
        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
        onClick = {
            state.saveStreamCaptureZip(tab.id)
            onReturnFocus()
        },
    )
    ToolbarBtn(
        label = "Open folder",
        icon = Icons.Outlined.FolderOpen,
        tooltip = "Show the recording in its folder",
        enabled = tab.sourcePath != null,
        modifier = Modifier.height(30.dp).testTag("capture-stream-open-folder"),
        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
        onClick = {
            tab.sourcePath?.let { revealInFileManager(File(it)) }
            onReturnFocus()
        },
    )
}
