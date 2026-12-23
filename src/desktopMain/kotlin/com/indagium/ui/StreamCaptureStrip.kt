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
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.StreamCaptureManifest
import com.indagium.model.LogTab
import com.indagium.update.revealInFileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private const val STREAM_CLOCK_TICK_MS = 1_000L

// How often a stopped tab's manifest is looked for again, once a tick, when it could not be read: one failed read must not hide the saves.
private const val STOPPED_MANIFEST_RETRIES = 5

/**
 * Whether [tab]'s capture is receiving rows: what can still be stopped, marked and cut live. The tab's own flag alone does not say so, as
 * Live Watching a stopped recording sets it too. Nor does it say when the files are finished ([AppState.isStreamCaptureActive] does): a
 * text capture stops tailing before its manifest says whether the video was kept.
 */
internal fun streamCaptureIsLive(state: AppState, tab: LogTab): Boolean = tab.tailing && state.isStreamCaptureActive(tab.id)

/**
 * The strip of a DLT or script capture tab, laid out like the Logcat capture strip: a 48 dp row with the source chip, the recording
 * indicator (a ticking timer while recording; "Stopped · time" or "Interrupted" otherwise), the storage meter, a video pill and, while
 * recording, the follow badges on the left; the actions on the right. While recording the actions are the optional reset, Mark issue,
 * Save snapshot and Stop. Once stopped (or restored after a restart, or found interrupted) with a recording manifest beside the file:
 * Save snapshot, Save ZIP, Save Compact and Open folder. Under the row: what the capture's status says that the row does not, and the
 * same saved / already saved / error / cancel line a Logcat save shows. The manifest and the file sizes are read off the UI thread.
 */
@Composable
internal fun StreamCaptureStrip(state: AppState, tab: LogTab, onReturnFocus: () -> Unit) {
    val recording = state.isStreamCaptureActive(tab.id)
    // While recording the manifest keeps changing (the video script names its file a moment after the start), so it is read again about
    // once a second; the read is cached by the file's time and size and `value` is an equal data class, so an unchanged one costs nothing.
    val manifest by produceState<StreamCaptureManifest?>(null, tab.sourcePath, recording, state.captureExportResult) {
        var retries = STOPPED_MANIFEST_RETRIES
        while (true) {
            value = withContext(Dispatchers.IO) { state.streamCaptureManifestFor(tab) }
            if (!recording && (value != null || retries-- == 0)) break
            delay(STREAM_CLOCK_TICK_MS)
        }
    }
    var snapshotOpen by remember(tab.id) { mutableStateOf(false) }
    if (tab.streamCaptureStatus == null && manifest == null) return
    val phase = streamStripPhase(recording, manifest)
    val colors = tc()
    Column(Modifier.fillMaxWidth().background(colors.p2)) {
        Row(
            Modifier.fillMaxWidth().height(CAPTURE_STRIP_HEIGHT_DP.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The status cluster takes what the actions leave and truncates; the action cluster is measured first and never shrinks.
            StreamStatusCluster(state, tab, manifest, phase, Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StreamStripActions(state, tab, manifest, snapshotOpen, { snapshotOpen = it }, onReturnFocus)
            }
        }
        streamStatusDetail(tab.streamCaptureStatus)?.let { detail ->
            AppText(
                detail, color = colors.td, fontSize = 10.sp, maxLines = Int.MAX_VALUE,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp).testTag("capture-stream-status-detail"),
            )
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
            CaptureResetFeedback(state)
            StreamMarkerFeedback(state, tab, onReturnFocus)
        }
        // The popover shows the same status itself while it is open.
        if (!snapshotOpen) {
            val owner = if (streamCaptureIsLive(state, tab)) state.streamCaptureRecordingOwner(tab) else state.streamCaptureExportOwner(tab, manifest)
            owner?.let { CaptureExportStatusLine(state, it, onReturnFocus) }
        }
    }
}

/** The left side of the first row: source chip, recording indicator, storage meter, video pill and follow badges. */
@Composable
private fun StreamStatusCluster(state: AppState, tab: LogTab, manifest: StreamCaptureManifest?, phase: StreamStripPhase, modifier: Modifier) {
    val colors = tc()
    val chip = streamSourceChip(manifest, tab.filename)
    val recording = phase == StreamStripPhase.RECORDING
    val disk = rememberStreamDiskStats(tab, recording, manifest)
    val now = rememberStreamClock(recording)
    Row(
        modifier.clipToBounds(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CaptureDeviceChip(model = chip.name, serial = chip.detail, live = recording, modifier = Modifier.testTag("capture-stream-chip"))
        val elapsed = streamElapsedMs(phase, manifest, now, disk.lastWriteEpochMs)
        when (phase) {
            StreamStripPhase.RECORDING -> CaptureRecordingIndicator(elapsedMs = elapsed, waitingForDevice = false)
            StreamStripPhase.STOPPED -> StreamPhaseText("Stopped · ${formatCaptureElapsed(elapsed)}", colors.td)
            StreamStripPhase.INTERRUPTED -> StreamPhaseText("Interrupted", colors.warn)
        }
        CaptureStorageMeter(usedBytes = disk.bytes, limitBytes = streamStorageLimitBytes(state.settings.captureSettings.sessionLimitBytes))
        streamVideoPill(phase, recording && state.streamCaptureHasVideoScript(tab.id), manifest, tab.streamCaptureStatus)?.let { pill ->
            CaptureStatusPill(pill.label, pill.recording, onClick = null)
        }
        if (recording) CaptureFollowBadges(state = state, tab = tab)
    }
}

@Composable
private fun StreamPhaseText(text: String, color: Color) {
    AppText(text, color = color, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** The wall clock, ticking once a second while [running]; read once otherwise. */
@Composable
private fun rememberStreamClock(running: Boolean): Long {
    val now by produceState(System.currentTimeMillis(), running) {
        value = System.currentTimeMillis()
        while (running) {
            delay(STREAM_CLOCK_TICK_MS)
            value = System.currentTimeMillis()
        }
    }
    return now
}

/** The recording's size plus its video's, sampled off the UI thread about once a second while recording and once when stopped. */
@Composable
private fun rememberStreamDiskStats(tab: LogTab, recording: Boolean, manifest: StreamCaptureManifest?): StreamDiskStats {
    val stats by produceState(StreamDiskStats(), tab.sourcePath, recording, manifest?.videoFileName) {
        while (true) {
            value = withContext(Dispatchers.IO) { streamDiskStats(tab.plainFilePath(), manifest?.videoFileName) }
            if (!recording) break
            delay(STREAM_CLOCK_TICK_MS)
        }
    }
    return stats
}

/** The right side of the first row, as 30 dp buttons. */
@Composable
private fun StreamStripActions(
    state: AppState,
    tab: LogTab,
    manifest: StreamCaptureManifest?,
    snapshotOpen: Boolean,
    onSnapshotOpenChange: (Boolean) -> Unit,
    onReturnFocus: () -> Unit,
) {
    if (streamCaptureIsLive(state, tab)) {
        state.activeCaptureResetAction(tab.id)?.let { CaptureResetButton(state, it) }
        CaptureMarkIssueButton(
            enabled = true,
            onClick = {
                state.markStreamIssue(tab.id)
                onReturnFocus()
            },
            modifier = Modifier.testTag("capture-stream-mark-issue"),
        )
        StreamSnapshotButton(state, tab, snapshotOpen, onSnapshotOpenChange, enabled = tab.sourcePath != null, onReturnFocus)
        ToolbarBtn(
            label = "Stop",
            icon = Icons.Outlined.Stop,
            tooltip = "Stop capture",
            modifier = Modifier.height(30.dp).testTag("capture-stream-stop"),
            contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
            onClick = {
                state.stopStreamCaptureTab(tab.id)
                onReturnFocus()
            },
        )
    } else if (manifest != null) {
        val canSave = state.canSaveStreamCapture(tab, manifest)
        StreamSnapshotButton(state, tab, snapshotOpen, onSnapshotOpenChange, enabled = canSave, onReturnFocus)
        StreamSaveButtons(state, tab, manifest, onReturnFocus)
    } else {
        tab.sourcePath?.let { path -> AppButton("Show file", { revealInFileManager(File(path)) }) }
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
        tooltip = streamSaveCompactTooltip(manifest?.videoFileName != null),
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
