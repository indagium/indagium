package com.indagium.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.indagium.capture.CaptureNotesImportAction

// The root window's dialogs about notes files and diagrams.

/** Questions about where notes go and which log they belong to. */
@Composable
internal fun AppNoteFileDialogs(state: AppState) {
    // See PendingNoteOverwrite / AppState.autoExportAnnotations: this fires when the very
    // first annotation edit on a tab resolves to a "<base>_analysis.md" that already exists
    // on disk from an unrelated earlier session. dismissOnClickOutside = false, same as the
    // zip-picker and other consequential dialogs, so an accidental outside click can't
    // silently pick "Cancel" for the user.
    state.pendingNoteOverwrite?.let { pending -> NoteOverwriteDialog(state, pending) }

    // Change 2c's mismatch gate — see AppState.beginLogRelink/PendingLogRelink. The log
    // named here is already open as its own plain tab; this only decides whether the
    // note's blocks get attached to it. dismissOnClickOutside = false, same reasoning as
    // pendingNoteOverwrite above: an accidental outside click must not silently pick
    // "Cancel" for a decision this consequential.
    state.pendingLogRelink?.let { pending ->
        AppConfirmDialog(
            width = 420.dp,
            title = "This might be a different capture",
            message = "\"${pending.fileName}\" doesn't match the log these notes were saved against — its " +
                "content looks different. The notes will still show their stored lines, but " +
                "clicking one may jump to an unrelated row in this file.",
            confirmLabel = "Open anyway",
            onConfirm = { state.confirmLogRelink() },
            onCancel = { state.cancelLogRelink() },
            properties = DialogProperties(dismissOnClickOutside = false),
            messageMaxLines = 5,
        )
    }

    // Phase 4 (snapshot archive + import) — see AppState.offerCaptureNotesReimportIfNeeded /
    // PendingCaptureNotesImport's own doc for exactly when this can appear: reopening or
    // redropping an archive whose tab is already open AND already has its own notes.
    // Dropping a zip always opens a brand-new tab, which never reaches this dialog.
    state.pendingCaptureNotesImport?.let { pending ->
        AppCardDialog(400.dp, { state.dismissCaptureNotesImport() }, DialogProperties(dismissOnClickOutside = false)) {
            AppDialogHeading(
                "This snapshot has notes too",
                "\"${pending.archiveName}\" carries its own notes, and this tab already has some. " +
                    "Nothing is being changed while this is open — choose how to proceed.",
                maxLines = 5,
            )
            Spacer(Modifier.height(14.dp))
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppDialogButtons {
                    DialogActionButton("Append", active = true) { state.resolveCaptureNotesImport(CaptureNotesImportAction.APPEND) }
                    DialogActionButton("Replace", active = true, danger = true) {
                        state.resolveCaptureNotesImport(CaptureNotesImportAction.REPLACE)
                    }
                }
                AppDialogButtons {
                    DialogActionButton("Skip", active = false) { state.resolveCaptureNotesImport(CaptureNotesImportAction.SKIP) }
                }
            }
        }
    }
}

// WP14: pending.handEdit != null is a DIFFERENT origin sharing the same field/dialog slot —
// Seq3Session.updateNote() about to overwrite a hand-edited diagram note, not the
// file-export-target conflict this dialog was originally built for. See
// PendingNoteOverwrite.handEdit's own doc for why one field, and
// AppState.confirmSeq3NoteOverwrite/keepSeq3NoteText for that branch's own actions
// (plain cancelNoteOverwrite covers "Cancel" for both origins unchanged).
@Composable
private fun NoteOverwriteDialog(state: AppState, pending: PendingNoteOverwrite) {
    val handEdit = pending.handEdit
    AppCardDialog(380.dp, { state.cancelNoteOverwrite() }, DialogProperties(dismissOnClickOutside = false)) {
        if (handEdit == null) {
            AppDialogHeading(
                "Existing notes found",
                noteOverwriteMessage(pending.targetName, sharedNote = state.sharedNoteHost(pending.tabId) != null),
                maxLines = 5,
            )
            Spacer(Modifier.height(14.dp))
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppDialogButtons {
                    DialogActionButton("Open existing notes", active = true) { state.openExistingNoteInsteadOfOverwrite() }
                    DialogActionButton("Save to a new file", active = true) { state.saveNotesToNewNoteFile() }
                }
                AppDialogButtons {
                    DialogActionButton("Overwrite", active = true, danger = true) { state.confirmNoteOverwrite() }
                    DialogActionButton("Cancel", active = false) { state.cancelNoteOverwrite() }
                }
            }
        } else {
            AppDialogHeading(
                "Diagram note was hand-edited",
                "\"${pending.targetName}\"'s Mermaid/PlantUML text was edited by hand since it was " +
                    "generated. Confirming now would replace that text with the current diagram " +
                    "model. Nothing is being written while this is open — choose how to proceed.",
                maxLines = 6,
            )
            Spacer(Modifier.height(14.dp))
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppDialogButtons {
                    DialogActionButton("Overwrite", active = true, danger = true) { state.confirmSeq3NoteOverwrite() }
                    DialogActionButton("Keep my text", active = true) { state.keepSeq3NoteText() }
                }
                AppDialogButtons {
                    DialogActionButton("Cancel", active = false) { state.cancelNoteOverwrite() }
                }
            }
        }
    }
}

/** W0: the shared "operation not possible" popup — see AppState.DiagramNotice's own doc. */
@Composable
internal fun AppDiagramNoticeDialog(state: AppState) {
    state.pendingDiagramNotice?.let { notice ->
        AppMessageDialog(380.dp, notice.title, notice.body, messageMaxLines = 6, onDismiss = { state.pendingDiagramNotice = null }) {
            notice.detail?.let { detail ->
                Spacer(Modifier.height(6.dp))
                AppText(detail, color = tc().ts, fontSize = 10.sp, maxLines = 3)
            }
        }
    }
}
