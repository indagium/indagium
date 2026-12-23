package com.indagium.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.StreamRecordingEntry
import com.indagium.capture.StreamRecordingLockFailure
import com.indagium.model.DANGER_RED

/** The tag of the row of the recording [entry] (and, with a suffix, of its buttons). */
internal fun streamRecordingRowTag(entry: StreamRecordingEntry): String = "unfinished-stream-${entry.recording.name}"

/**
 * One DLT or script recording in "Unfinished sessions": the same row as a Logcat session (checkbox, title with its state, the file
 * name under it, Open / Save ZIP / Save Compact / Open folder / Discard, the export notice under the row), for a recording with no
 * tab required. [discardId] is the panel's one pending discard confirmation, shared with the Logcat rows.
 */
@Composable
internal fun UnfinishedStreamRecordingRow(
    state: AppState,
    entry: StreamRecordingEntry,
    selected: Boolean,
    onToggleSelected: () -> Unit,
    discardId: String?,
    onDiscardId: (String?) -> Unit,
) {
    val colors = tc()
    val owner = state.streamRecordingOwner(entry)
    val exportStatus = captureExportStatusFor(
        owner, state.captureExportOwner, state.captureExportBusy, state.captureExportResult, state.captureExportError,
        state.captureExportWarning, state.captureExportCancelled,
    )
    var discardMessage by remember(entry.id) { mutableStateOf<String?>(null) }
    val canSave = state.canSaveStreamRecording(entry) && !state.captureExportBusy
    val tag = streamRecordingRowTag(entry)
    Column(Modifier.testTag(tag)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggleSelected() },
                colors = CheckboxDefaults.colors(checkedColor = colors.ac, uncheckedColor = colors.td, checkmarkColor = colors.bg),
                modifier = Modifier.size(16.dp).testTag("$tag-select"),
            )
            Column(Modifier.weight(1f).padding(start = 6.dp)) {
                AppText("${entry.manifest.title} · ${if (entry.interrupted) "INTERRUPTED" else "STOPPED"}")
                AppText(entry.recording.name, color = colors.td, fontSize = 10.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AppButton("Open", { state.openStreamRecording(entry) }, ButtonVariant.Secondary, modifier = Modifier.testTag("$tag-open"))
                AppButton(
                    if (exportStatus.busy) "Saving…" else "Save ZIP",
                    { state.saveStreamRecording(entry, CaptureExportFormat.ZIP) },
                    ButtonVariant.Secondary,
                    enabled = canSave,
                    modifier = Modifier.testTag("$tag-save-zip"),
                )
                AppButton(
                    if (exportStatus.busy) "Saving…" else "Save Compact",
                    { state.saveStreamRecording(entry, CaptureExportFormat.COMPACT) },
                    ButtonVariant.Secondary,
                    enabled = canSave,
                    modifier = Modifier.testTag("$tag-save-compact"),
                )
                AppButton("Open folder", { state.openStreamRecordingFolder(entry) }, ButtonVariant.Ghost)
                AppButton("Discard", {
                    if (state.isStreamRecordingOpen(entry)) {
                        discardMessage = "$STREAM_RECORDING_CLOSE_TAB_FIRST. A tab shows this recording."
                    } else {
                        discardMessage = null
                        onDiscardId(entry.id)
                    }
                }, ButtonVariant.Ghost, modifier = Modifier.testTag("$tag-discard"))
            }
        }
        CaptureExportNotice(
            result = exportStatus.result,
            error = exportStatus.error,
            onClose = { state.clearCaptureExportStatus() },
            onReclaimFocus = {},
            warning = exportStatus.warning,
            cancelled = exportStatus.cancelled,
        )
        discardMessage?.let { AppText(it, color = DANGER_RED, fontSize = 10.sp) }
        if (discardId == entry.id) {
            AppText("Discard this recording? The recording and its files will be removed.", color = DANGER_RED, fontSize = 10.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AppButton("Confirm discard", {
                    onDiscardId(null)
                    state.discardStreamRecordings(listOf(entry)) { failures -> discardMessage = failures[entry] }
                }, ButtonVariant.Primary, modifier = Modifier.testTag("$tag-confirm-discard"))
                AppButton("Cancel", { onDiscardId(null) }, ButtonVariant.Ghost)
            }
        }
    }
}

/** Reports how many selected recordings could not be deleted and gives an actionable reason when available. */
internal fun deleteSelectedFailureMessage(failedSessions: Int, streamFailures: Collection<String>): String? {
    val count = failedSessions + streamFailures.size
    if (count == 0) return null
    val hint = when {
        STREAM_RECORDING_CLOSE_TAB_FIRST in streamFailures -> ". $STREAM_RECORDING_CLOSE_TAB_FIRST"
        StreamRecordingLockFailure.UNAVAILABLE.message in streamFailures -> ". ${StreamRecordingLockFailure.UNAVAILABLE.message}"
        else -> ""
    }
    return "Couldn't delete $count session(s)$hint"
}
