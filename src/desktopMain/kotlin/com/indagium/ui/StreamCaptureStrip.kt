package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.StreamCaptureManifest
import com.indagium.model.LogTab
import com.indagium.update.revealInFileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The strip of a DLT or script capture tab. While recording: the status, the optional reset, Mark issue, Save snapshot and Stop. Once stopped
 * (or restored after a restart, or found interrupted) with a recording manifest beside the file: the status, Save snapshot,
 * Save ZIP, Save Compact and Open folder. Under them the same saved / already saved / error / cancel line a Logcat save shows. The manifest is
 * read off the UI thread.
 */
@Composable
internal fun StreamCaptureStrip(state: AppState, tab: LogTab, onReturnFocus: () -> Unit) {
    val manifest by produceState<StreamCaptureManifest?>(null, tab.sourcePath, tab.tailing, state.captureExportResult) {
        value = withContext(Dispatchers.IO) { state.streamCaptureManifestFor(tab) }
    }
    var snapshotOpen by remember(tab.id) { mutableStateOf(false) }
    val status = tab.streamCaptureStatus ?: manifest?.let { "${it.title} · recording stopped" } ?: return
    Column(Modifier.fillMaxWidth().background(tc().p).padding(horizontal = 10.dp, vertical = 5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            AppText(status, modifier = Modifier.weight(1f), color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            if (tab.tailing) {
                state.activeCaptureResetAction(tab.id)?.let { CaptureResetButton(state, it) }
                CaptureMarkIssueButton(
                    enabled = true,
                    onClick = {
                        state.markStreamIssue(tab.id)
                        onReturnFocus()
                    },
                    modifier = Modifier.testTag("capture-stream-mark-issue"),
                )
                StreamSnapshotButton(state, tab, snapshotOpen, { snapshotOpen = it }, enabled = tab.sourcePath != null, onReturnFocus)
                AppButton("Stop", {
                    state.stopStreamCaptureTab(tab.id)
                    onReturnFocus()
                }, modifier = Modifier.testTag("capture-stream-stop"))
            } else if (manifest != null) {
                val canSave = state.canSaveStreamCapture(tab, manifest)
                StreamSnapshotButton(state, tab, snapshotOpen, { snapshotOpen = it }, enabled = canSave, onReturnFocus)
                StreamSaveButtons(state, tab, manifest, onReturnFocus)
            } else {
                tab.sourcePath?.let { path -> AppButton("Show file", { revealInFileManager(File(path)) }) }
            }
        }
        CaptureResetFeedback(state)
        StreamMarkerFeedback(state, tab, onReturnFocus)
        // The popover shows the same status itself while it is open.
        if (!snapshotOpen) {
            val owner = if (tab.tailing) state.streamCaptureRecordingOwner(tab) else state.streamCaptureExportOwner(tab, manifest)
            owner?.let { CaptureExportStatusLine(state, it, onReturnFocus) }
        }
    }
}

/** "Save snapshot ▾" and, while [open], its popover under the button. */
@Composable
private fun StreamSnapshotButton(
    state: AppState,
    tab: LogTab,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    enabled: Boolean,
    onReturnFocus: () -> Unit,
) {
    var bounds by remember(tab.id) { mutableStateOf<Rect?>(null) }
    Box(Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }) {
        ToolbarBtn(
            label = "Save snapshot ▾",
            icon = Icons.Outlined.Save,
            active = true,
            tooltip = "Choose a time range and save it as a ZIP archive",
            enabled = enabled,
            modifier = Modifier.height(30.dp).testTag("stream-snapshot-open"),
            contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
            onClick = {
                onOpenChange(!open)
                onReturnFocus()
            },
        )
        if (open) {
            StreamSnapshotPopover(
                state = state,
                tab = tab,
                triggerBounds = bounds,
                onDismiss = { onOpenChange(false) },
                onReturnFocus = onReturnFocus,
            )
        }
    }
}

@Composable
private fun StreamSaveButtons(state: AppState, tab: LogTab, manifest: StreamCaptureManifest?, onReturnFocus: () -> Unit) {
    val owner = state.streamCaptureExportOwner(tab, manifest)
    val saving = state.captureExportBusy && owner != null && state.captureExportOwner == owner
    val enabled = state.canSaveStreamCapture(tab, manifest) && !state.captureExportBusy
    ToolbarBtn(
        label = if (saving) "Saving…" else "Save ZIP",
        icon = Icons.Outlined.Save,
        tooltip = "Save the complete recording as a ZIP archive",
        enabled = enabled,
        modifier = Modifier.height(30.dp).testTag("capture-stream-save-zip"),
        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
        onClick = {
            state.saveStreamCaptureWhole(tab.id, CaptureExportFormat.ZIP)
            onReturnFocus()
        },
    )
    ToolbarBtn(
        label = if (saving) "Saving…" else "Save Compact",
        icon = Icons.Outlined.Save,
        tooltip = "Save the complete recording as Indagium Compact (.ind, zstd log + AV1)",
        enabled = enabled,
        modifier = Modifier.height(30.dp).testTag("capture-stream-save-compact"),
        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
        onClick = {
            state.saveStreamCaptureWhole(tab.id, CaptureExportFormat.COMPACT)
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
