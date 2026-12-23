package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties

// The root window's dialogs about opening, splitting and merging logs.

/** Choosing what to open from an archive or folder, how to split a big file, and which tabs to merge. */
@Composable
internal fun AppOpenFileDialogs(state: AppState) {
    state.pendingZipPicker?.let { pending ->
        EntryPickerDialog(
            sourceLabel = pending.zipFile.name,
            candidates = pending.candidates,
            videoCandidates = pending.videoCandidates,
            onCancel = { state.cancelZipPicker() },
            onConfirm = { selected, video -> state.openZipEntries(pending.zipFile, selected, video) },
        )
    }

    state.pendingFolderPicker?.let { pending ->
        EntryPickerDialog(
            sourceLabel = pending.folder.name,
            candidates = pending.candidates,
            videoCandidates = pending.videoCandidates,
            truncatedNotice = if (pending.truncated) {
                "This folder has more entries than could be scanned — some logs may be missing from this list."
            } else {
                null
            },
            onCancel = { state.cancelFolderPicker() },
            onConfirm = { selected, video -> state.openFolderEntries(pending.folder, selected, video) },
        )
    }

    state.pendingSplitPrompt?.let { pending ->
        SplitPromptDialog(
            state = state,
            pending = pending,
            onDismiss = { state.cancelSplitPrompt() },
        )
    }

    if (state.mergeTabsDialogOpen) MergeTabsDialog(state)
}

@Composable
private fun MergeTabsDialog(state: AppState) {
    var selected by remember {
        mutableStateOf(state.mergeTabsPreselectedId?.let { setOf(it) } ?: emptySet())
    }
    var mergedName by remember { mutableStateOf("Merged") }

    fun close() {
        state.mergeTabsDialogOpen = false
        state.mergeTabsPreselectedId = null
        selected = emptySet()
    }
    AppCardDialog(420.dp, { close() }, DialogProperties(dismissOnClickOutside = false)) {
        val tc = tc()
        AppDialogHeading("Merge tabs", "Pick 2 or more open tabs to merge into one, interleaved by time-of-day.", maxLines = 2)
        Spacer(Modifier.height(10.dp))
        ScrollColumnWithBar(Modifier.heightIn(max = 260.dp)) {
            state.tabs.forEach { candidateTab ->
                CheckRow(
                    checked = candidateTab.id in selected,
                    onToggle = {
                        selected = if (candidateTab.id in selected) {
                            selected - candidateTab.id
                        } else {
                            selected + candidateTab.id
                        }
                    },
                ) {
                    AppText(candidateTab.filename, color = tc.tx, fontSize = 11.sp, fontFamily = MONO,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        InlineField(mergedName, { mergedName = it }, "Merged tab name…", Modifier.fillMaxWidth(), fontSize = 13.sp)
        Spacer(Modifier.height(14.dp))
        AppDialogButtons {
            DialogActionButton(
                "Merge",
                active = selected.size >= 2,
                enabled = selected.size >= 2,
            ) {
                state.mergeTabs(selected.toList(), mergedName.ifBlank { "Merged" })
                close()
            }
            DialogActionButton("Cancel", active = false) { close() }
        }
    }
}

/** What came of opening a log: retracing, a file that could not be opened, and a tab's format details. */
@Composable
internal fun AppOpenResultDialogs(state: AppState) {
    state.retraceDialogState?.let { result ->
        RetraceDialog(state, result)
    }

    state.openError?.let { error ->
        AppMessageDialog(
            420.dp,
            error.title,
            error.message,
            messageMaxLines = 4,
            onDismiss = { state.dismissOpenError() },
            buttonLabel = "Close",
        ) {
            val tc = tc()
            error.path?.let { path ->
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier.fillMaxWidth().background(tc.bg, CORNER_SM)
                        .border(1.dp, tc.br, CORNER_SM).padding(10.dp),
                ) {
                    AppText(
                        path,
                        color = tc.ts,
                        fontSize = 11.sp,
                        fontFamily = MONO,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    ActiveLogFormatDetailsDialog(state)
}
