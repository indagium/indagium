package com.indagium.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.indagium.model.DANGER_RED

// The root window's dialogs that manage saved filters: delete, rename, export and import.

// Import review rows show this many importer notes, then "+N more".
private const val IMPORT_ROW_NOTES_SHOWN = 3
private const val IMPORT_TARGET_NAME_MAX = 28

@Composable
internal fun AppSavedFilterDialogs(state: AppState) {
    state.pendingDeleteFilterId?.let { filterId ->
        val draftName = state.filterDraftsByTab.values.find { it.id == filterId }?.name
        val filterName = state.savedFilters.find { it.id == filterId }?.name
            ?: draftName
            ?: "this filter"
        AppConfirmDialog(
            width = 360.dp,
            title = if (draftName != null) "Delete filter draft?" else "Delete saved filter?",
            message = if (draftName != null) {
                "Remove \"$filterName\" from this tab's filter list. Current filter values stay applied."
            } else {
                "Delete \"$filterName\" from saved filters."
            },
            confirmLabel = "Delete",
            onConfirm = { state.confirmDeleteSF() },
            onCancel = { state.cancelDeleteSF() },
        )
    }

    state.pendingDeleteSavedFilterFolderId?.let { folderId ->
        val folderName = state.savedFilterFolders.firstOrNull { it.id == folderId }?.name ?: "this folder"
        AppConfirmDialog(
            width = 380.dp,
            title = "Delete filter folder?",
            message = "Delete “$folderName”? Its saved filters will move to Ungrouped; no filters will be deleted.",
            confirmLabel = "Delete folder",
            onConfirm = { state.confirmDeleteSavedFilterFolder() },
            onCancel = { state.cancelDeleteSavedFilterFolder() },
        )
    }

    state.pendingFilterRename?.let { pending -> RenameFilterDialog(state, pending) }

    if (state.filterExportDialogOpen) ExportFiltersDialog(state)

    state.pendingImportReview?.let { review -> ImportReviewDialog(state, review) }

    state.importError?.let { message ->
        AppMessageDialog(360.dp, "Could not import filters", message, messageMaxLines = 3, onDismiss = { state.importError = null })
    }
}

@Composable
private fun RenameFilterDialog(state: AppState, pending: PendingFilterRename) {
    AppCardDialog(380.dp, { state.cancelRenameFilter() }) {
        AppDialogHeading(
            if (pending.isDraft) "Save draft filter" else "Rename saved filter",
            if (pending.isDraft) {
                "Renaming this draft saves it as a normal filter preset."
            } else {
                "Choose a unique name for \"${pending.currentName}\"."
            },
            maxLines = 3,
        )
        Spacer(Modifier.height(12.dp))
        InlineField(
            state.filterRenameName,
            {
                state.filterRenameName = it
                state.filterRenameError = null
            },
            "Filter name…",
            Modifier.fillMaxWidth(),
            fontSize = 13.sp,
        )
        state.filterRenameError?.let {
            Spacer(Modifier.height(6.dp))
            AppText(it, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
        }
        Spacer(Modifier.height(14.dp))
        AppDialogButtons(Alignment.End) {
            DialogActionButton("Save", active = state.filterRenameName.isNotBlank()) {
                state.confirmRenameFilter()
            }
            DialogActionButton("Cancel", active = false) { state.cancelRenameFilter() }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExportFiltersDialog(state: AppState) {
    AppCardDialog(440.dp, { state.cancelExportFilters() }) {
        val tc = tc()
        AppDialogHeading("Export saved filters", "Choose which normal saved filters to export.", maxLines = 2)
        Spacer(Modifier.height(10.dp))
        ScrollColumnWithBar(Modifier.heightIn(max = 260.dp)) {
            state.savedFilters.forEach { sf ->
                CheckRow(
                    checked = sf.id in state.filterExportSelectedIds,
                    onToggle = { state.toggleExportFilterSelection(sf.id) },
                ) {
                    TooltipArea(
                        tooltip = {
                            Box(
                                Modifier.background(tc.p2, RoundedCornerShape(4.dp))
                                    .border(0.5.dp, tc.br, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                AppText(sf.name, color = tc.tx, fontSize = 11.sp)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        AppText(sf.name, color = tc.tx, fontSize = 11.sp, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        AppDialogButtons {
            DialogActionButton("Export all", active = true) { state.exportFiltersToFile() }
            DialogActionButton(
                "Export selected",
                active = state.filterExportSelectedIds.isNotEmpty(),
                enabled = state.filterExportSelectedIds.isNotEmpty(),
            ) { state.exportFiltersToFile(state.filterExportSelectedIds) }
            DialogActionButton("Cancel", active = false) { state.cancelExportFilters() }
        }
    }
}

@Composable
private fun ImportReviewDialog(state: AppState, review: PendingImportReview) {
    AppCardDialog(560.dp, { state.cancelImportFilters() }, DialogProperties(dismissOnClickOutside = false)) {
        val tc = tc()
        AppText("Import saved filters", color = tc.tx, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        AppText(
            review.sourceName?.let { "Review filters from \"$it\" before importing." }
                ?: "Review filters before importing.",
            color = tc.td,
            fontSize = 11.sp,
            maxLines = 2,
        )
        review.notes.forEach { note ->
            Spacer(Modifier.height(4.dp))
            AppText(note, color = tc.td, fontSize = 10.sp, maxLines = 3)
        }
        val addMode = review.mode == ImportReviewMode.ADD_TO_CURRENT
        if (state.canAddImportToCurrentFilter()) {
            Spacer(Modifier.height(8.dp))
            val targetName = state.tab(state.activeTabId)?.filename?.ifBlank { null }?.take(IMPORT_TARGET_NAME_MAX) ?: "current tab"
            SegmentedControl(
                options = listOf("Save as saved filters", "Add to current filter ($targetName)"),
                selectedIndices = setOf(if (addMode) 1 else 0),
                onToggle = { state.setImportReviewMode(if (it == 1) ImportReviewMode.ADD_TO_CURRENT else ImportReviewMode.SAVE_FILTERS) },
                modifier = Modifier.fillMaxWidth(),
                fillWidth = true,
                weightByLabel = true,
                segmentFontSize = 11.sp,
            )
        }
        Spacer(Modifier.height(8.dp))
        val folderNameFor: (String?) -> String = { folderId ->
            folderId?.let { id ->
                state.savedFilterFolders.firstOrNull { it.id == id }?.name
                    ?: review.stagedFolders.firstOrNull { it.id == id }?.name
            } ?: "Ungrouped"
        }
        val toggleableIds: (List<ImportFilterReviewRow>) -> Set<String> = { rows ->
            rows.filter { if (addMode) it.hasHighlighters() else it.skippedReason == null }.map { it.rowId }.toSet()
        }
        val rowChecked: (ImportFilterReviewRow) -> Boolean = { row ->
            if (addMode) row.rowId in review.highlightRowIds else row.action != ImportFilterAction.SKIP
        }
        val grouped = review.rows.groupBy { folderNameFor(it.incoming.folderId) }.toList()
            .sortedWith(compareBy { (name, _) -> name == "Ungrouped" })
        val allToggleableIds = toggleableIds(review.rows)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AppText(
                "Select all",
                color = tc.ac,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { state.setImportRowsChecked(allToggleableIds, true) },
            )
            AppText(
                "Select none",
                color = tc.ac,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { state.setImportRowsChecked(allToggleableIds, false) },
            )
        }
        Spacer(Modifier.height(8.dp))
        ScrollColumnWithBar(
            Modifier.heightIn(max = 320.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            grouped.forEach { (folderName, rowsInFolder) ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val groupToggleableIds = toggleableIds(rowsInFolder)
                    val allChecked = groupToggleableIds.isNotEmpty() &&
                        rowsInFolder.filter { it.rowId in groupToggleableIds }.all(rowChecked)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (groupToggleableIds.isNotEmpty()) {
                            Checkbox(
                                checked = allChecked,
                                onCheckedChange = { state.setImportRowsChecked(groupToggleableIds, it) },
                                colors = CheckboxDefaults.colors(checkedColor = tc.ac, uncheckedColor = tc.td, checkmarkColor = tc.bg),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        AppText(folderName, color = tc.tx, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                    rowsInFolder.forEach { row ->
                        Column(
                            Modifier.fillMaxWidth().background(tc.bg, CORNER_MD)
                                .border(1.dp, tc.br, CORNER_MD).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (row.rowId in allToggleableIds) {
                                    Checkbox(
                                        checked = rowChecked(row),
                                        onCheckedChange = { state.setImportRowsChecked(setOf(row.rowId), it) },
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = tc.ac,
                                            uncheckedColor = tc.td,
                                            checkmarkColor = tc.bg,
                                        ),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                AppText(
                                    row.incoming.name,
                                    color = tc.tx,
                                    fontSize = 11.sp,
                                    modifier = Modifier.weight(1f),
                                    overflow = TextOverflow.Ellipsis,
                                )
                                AppText(
                                    if (addMode) {
                                        if (rowChecked(row)) "add" else "skip"
                                    } else {
                                        when (row.action) {
                                            ImportFilterAction.ADD -> "add"
                                            ImportFilterAction.RENAME -> "rename"
                                            ImportFilterAction.REPLACE -> "replace"
                                            ImportFilterAction.SKIP -> "skip"
                                        }
                                    },
                                    color = if (rowChecked(row)) tc.ac else tc.td,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (addMode) {
                                AppText(
                                    if (!row.hasHighlighters()) {
                                        row.skippedReason?.let { "Skipped: $it" } ?: "No highlighters."
                                    } else if (rowChecked(row)) {
                                        "Adds ${row.incoming.highlighters.size} highlighter(s)."
                                    } else {
                                        "Not added."
                                    },
                                    color = tc.td,
                                    fontSize = 10.sp,
                                    maxLines = 2,
                                )
                            } else if (row.action == ImportFilterAction.RENAME) {
                                InlineField(
                                    row.resolvedName,
                                    { state.setImportFilterRename(row.rowId, it) },
                                    "Imported name…",
                                    Modifier.fillMaxWidth(),
                                    fontSize = 12.sp,
                                )
                            } else {
                                AppText(
                                    if (row.action == ImportFilterAction.SKIP) {
                                        row.skippedReason?.let { "Skipped: $it" } ?: "Skipped."
                                    } else {
                                        "Will import as \"${row.resolvedName}\"."
                                    },
                                    color = tc.td,
                                    fontSize = 10.sp,
                                    maxLines = 2,
                                )
                            }
                            row.notes.take(IMPORT_ROW_NOTES_SHOWN).forEach { note ->
                                AppText(note, color = tc.td, fontSize = 10.sp, maxLines = 3)
                            }
                            if (row.notes.size > IMPORT_ROW_NOTES_SHOWN) {
                                AppText(
                                    "+${row.notes.size - IMPORT_ROW_NOTES_SHOWN} more",
                                    color = tc.td,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (!addMode && row.targetId != null && row.skippedReason == null) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AppButton("Rename", onClick = {
                                        state.setImportFilterAction(row.rowId, ImportFilterAction.RENAME)
                                    }, variant = if (row.action == ImportFilterAction.RENAME) {
                                        ButtonVariant.Primary
                                    } else {
                                        ButtonVariant.Secondary
                                    })
                                    AppButton("Replace", onClick = {
                                        state.setImportFilterAction(row.rowId, ImportFilterAction.REPLACE)
                                    }, variant = if (row.action == ImportFilterAction.REPLACE) {
                                        ButtonVariant.Primary
                                    } else {
                                        ButtonVariant.Secondary
                                    })
                                    AppButton("Skip", onClick = {
                                        state.setImportFilterAction(row.rowId, ImportFilterAction.SKIP)
                                    }, variant = if (row.action == ImportFilterAction.SKIP) ButtonVariant.Primary else ButtonVariant.Secondary)
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogActionButton(if (addMode) "Add highlighters" else "Import", active = true) { state.confirmImportFilters() }
            DialogActionButton("Cancel", active = false) { state.cancelImportFilters() }
        }
    }
}
