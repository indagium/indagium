package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import com.indagium.model.SavedFilterFolder
import kotlin.math.roundToInt

// The root window's dialogs about the filter being edited and saving it as a preset.
// Saved-filter management (delete, rename, export, import) is in AppSavedFilterDialogs.kt.

/** Saving the current filter: a new preset, a name that is already taken, and changes about to be lost by loading another. */
@Composable
internal fun AppFilterPresetDialogs(state: AppState) {
    if (state.sfDialog) SaveFilterPresetDialog(state)

    state.pendingDuplicateFilterSave?.let { pending ->
        AppConfirmDialog(
            width = 380.dp,
            title = "Replace saved filter?",
            message = "\"${pending.existingName}\" already exists. Replace it with the current filter settings, or cancel and save with another name.",
            confirmLabel = "Replace",
            onConfirm = { state.confirmReplaceDuplicateFilter() },
            onCancel = { state.cancelDuplicateFilterSave() },
        )
    }

    state.pendingFilterLoad?.takeIf { !state.sfDialog && !state.updateExistingPickerOpen }?.let { pending ->
        val current = pending.currentFilterId?.let { id -> state.savedFilters.find { it.id == id } }
        val target = state.savedFilters.find { it.id == pending.targetFilterId }
        AppCardDialog(380.dp, { state.cancelPendingFilterLoad() }) {
            AppDialogHeading(
                "Save current filter changes?",
                "Before loading \"${target?.name ?: "another filter"}\", save the changes to \"${current?.name ?: "current filter"}\".",
                maxLines = 3,
            )
            Spacer(Modifier.height(14.dp))
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppDialogButtons {
                    DialogActionButton("Save as new", active = true) { state.beginSavePendingFilterAsNew() }
                    DialogActionButton("Update existing", active = true) { state.beginUpdateExistingPick() }
                }
                AppDialogButtons {
                    DialogActionButton("Do not save", active = true, danger = true) { state.discardPendingFilterChangesAndLoad() }
                    DialogActionButton("Cancel", active = false) { state.cancelPendingFilterLoad() }
                }
            }
        }
    }
}

@Composable
private fun SaveFilterPresetDialog(state: AppState) {
    AppCardDialog(340.dp, { state.sfDialog = false; state.sfFolderId = null }) {
        val tc = tc()
        AppDialogTitle("Save filter preset")
        Spacer(Modifier.height(5.dp))
        AppText("Saves: levels · tags · keyword · highlighters · sequences", color = tc.td, fontSize = 11.sp, maxLines = 2)
        Spacer(Modifier.height(14.dp))
        val trySaveFilter = {
            val tid = state.sfTabId
            if (tid != null && state.sfName.isNotBlank()) {
                state.saveFilter(tid, state.sfName, state.sfFolderId)
            }
        }
        InlineField(
            state.sfName,
            { state.sfName = it },
            "Preset name…",
            Modifier.fillMaxWidth(),
            fontSize = 13.sp,
            onSubmit = trySaveFilter,
        )
        Spacer(Modifier.height(10.dp))
        AppText("Folder", color = tc.td, fontSize = 10.sp)
        Spacer(Modifier.height(4.dp))
        SavedFilterFolderPicker(
            folders = state.savedFilterFolders,
            selectedFolderId = state.sfFolderId,
            onSelect = { state.sfFolderId = it },
        )
        Spacer(Modifier.height(12.dp))
        AppDialogButtons {
            DialogActionButton("Save", active = state.sfName.isNotBlank()) { trySaveFilter() }
            DialogActionButton("Cancel", active = false) {
                state.sfDialog = false
                state.sfFolderId = null
            }
        }
    }
}

/** Questions about the live filter: which preset to overwrite, clearing it, and a package prefix that clashes with a class. */
@Composable
internal fun AppFilterEditDialogs(state: AppState) {
    state.pendingFilterLoad?.takeIf { state.updateExistingPickerOpen }?.let { pending -> UpdateExistingFilterDialog(state, pending) }

    state.pendingClearFilterTabId?.let { tabId ->
        val tabName = state.tab(tabId)?.filename ?: "current file"
        AppConfirmDialog(
            width = 380.dp,
            title = "Clear filters?",
            message = "Reset levels, tags, keyword rules, highlighters, message rules, and the active preset for \"$tabName\".",
            confirmLabel = "Clear filters",
            onConfirm = { state.confirmClearFilter() },
            onCancel = { state.cancelClearFilter() },
        )
    }

    // Wave 2.2: raised by AppState.toggleTag/addPkgPrefix BEFORE mutating, only on a real
    // conflict (see PendingTagPrefixConflict's own doc) — the frequent, non-conflicting
    // path never shows this.
    state.pendingTagPrefixConflict?.let { pending -> TagPrefixConflictDialog(state, pending) }
}

@Composable
private fun UpdateExistingFilterDialog(state: AppState, pending: PendingFilterLoad) {
    val target = state.savedFilters.find { it.id == pending.targetFilterId }
    AppCardDialog(320.dp, { state.cancelUpdateExistingPick() }) {
        val tc = tc()
        var pickerExpanded by remember { mutableStateOf(false) }
        val pickerDensity = LocalDensity.current.density
        AppDialogHeading(
            "Update which filter?",
            "Overwrite the chosen preset with your current changes, then load \"${target?.name ?: "another filter"}\".",
            maxLines = 3,
        )
        Spacer(Modifier.height(12.dp))
        Box(Modifier.fillMaxWidth()) {
            HoverBox(
                modifier = Modifier.fillMaxWidth()
                    .border(1.dp, tc.br, RoundedCornerShape(5.dp))
                    .clip(RoundedCornerShape(5.dp)),
                onClick = { pickerExpanded = true },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppText("Choose a filter…", color = tc.td, fontSize = 12.sp)
                    AppText("▾", color = tc.td, fontSize = 12.sp)
                }
            }
            if (pickerExpanded) {
                Popup(
                    alignment = Alignment.TopStart,
                    offset = IntOffset(0, (36 * pickerDensity).roundToInt()),
                    onDismissRequest = { pickerExpanded = false },
                    properties = PopupProperties(focusable = true),
                ) {
                    ScrollColumnWithBar(
                        Modifier.width(280.dp).heightIn(max = 220.dp)
                            .background(tc.p, RoundedCornerShape(7.dp))
                            .border(1.dp, tc.br, RoundedCornerShape(7.dp)),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        state.savedFilters.forEach { sf ->
                            HoverBox(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { pickerExpanded = false; state.confirmUpdateExisting(sf.id) },
                            ) {
                                AppText(
                                    sf.name,
                                    color = tc.tx,
                                    fontSize = 12.sp,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        AppDialogButtons(Alignment.End) {
            DialogActionButton("Cancel", active = false) { state.cancelUpdateExistingPick() }
        }
    }
}

// "Show only the selected classes" is the highlighted (active) button since it's the unchanged
// narrowing behavior — the safe default.
@Composable
private fun TagPrefixConflictDialog(state: AppState, pending: PendingTagPrefixConflict) {
    AppCardDialog(380.dp, { state.cancelTagPrefixConflict() }) {
        val tc = tc()
        var dontAskAgain by remember(pending) { mutableStateOf(false) }
        val prefixLabel = when (pending) {
            is PendingTagPrefixConflict.AddingPrefix -> pending.prefix
            is PendingTagPrefixConflict.CheckingTag -> pending.prefixes.sorted().joinToString(", ")
        }
        val bodyText = when (pending) {
            is PendingTagPrefixConflict.AddingPrefix ->
                "\"${pending.prefix}\" already has one or more of its classes individually selected. " +
                    "A package prefix only shows the whole package while none of its classes are " +
                    "selected on their own — right now it would only show those already-picked classes."
            is PendingTagPrefixConflict.CheckingTag ->
                "\"${pending.tag}\" falls under the already-selected package prefix \"$prefixLabel\". " +
                    "Selecting it on its own narrows that prefix down to just the classes you pick, " +
                    "instead of showing the whole package."
        }
        AppDialogHeading("Package prefix and class both selected", bodyText, maxLines = 5)
        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = dontAskAgain,
                onCheckedChange = { dontAskAgain = it },
                colors = CheckboxDefaults.colors(checkedColor = tc.ac, uncheckedColor = tc.td, checkmarkColor = tc.bg),
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            AppText(
                "Don't ask again",
                color = tc.td,
                fontSize = 11.sp,
                modifier = Modifier.clickable { dontAskAgain = !dontAskAgain },
            )
        }
        Spacer(Modifier.height(10.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppDialogButtons {
                DialogActionButton("Only selected classes", active = true) {
                    state.resolveTagPrefixConflict(showWholePackage = false, dontAskAgain = dontAskAgain)
                }
                DialogActionButton("Whole package", active = false) {
                    state.resolveTagPrefixConflict(showWholePackage = true, dontAskAgain = dontAskAgain)
                }
            }
            AppDialogButtons {
                DialogActionButton("Cancel", active = false) { state.cancelTagPrefixConflict() }
            }
        }
    }
}

@Composable
private fun SavedFilterFolderPicker(
    folders: List<SavedFilterFolder>,
    selectedFolderId: String?,
    onSelect: (String?) -> Unit,
) {
    val tc = tc()
    var open by remember { mutableStateOf(false) }
    val selectedName = folders.firstOrNull { it.id == selectedFolderId }?.name ?: "Ungrouped"
    Box(Modifier.fillMaxWidth()) {
        HoverBox(
            modifier = Modifier.fillMaxWidth().height(28.dp)
                .clip(CORNER_SM)
                .background(tc.bg, CORNER_SM)
                .border(1.dp, tc.br, CORNER_SM),
            onClick = { open = !open },
        ) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                AppText(selectedName, color = tc.tx, fontSize = 11.sp, overflow = TextOverflow.Ellipsis)
                AppText(if (open) "▲" else "▼", color = tc.td, fontSize = 8.sp)
            }
        }
        if (open) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, 30),
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                ScrollColumnWithBar(
                    Modifier.width(300.dp).heightIn(max = 220.dp)
                        .shadow(8.dp, RoundedCornerShape(8.dp))
                        .background(tc.p, RoundedCornerShape(8.dp))
                        .border(1.dp, tc.br, RoundedCornerShape(8.dp)),
                    contentPadding = PaddingValues(4.dp),
                ) {
                    (listOf<SavedFilterFolder?>(null) + folders).forEach { folder ->
                        val selected = folder?.id == selectedFolderId
                        HoverBox(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)),
                            baseBg = if (selected) tc.abg else Color.Transparent,
                            onClick = {
                                onSelect(folder?.id)
                                open = false
                            },
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                AppText(if (selected) "✓" else "", color = tc.ac, fontSize = 10.sp, modifier = Modifier.width(10.dp))
                                AppText(folder?.name ?: "Ungrouped", color = tc.tx, fontSize = 11.sp, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}
