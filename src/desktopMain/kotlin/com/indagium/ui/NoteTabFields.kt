package com.indagium.ui

import com.indagium.model.LogTab

/**
 * This (live) tab with the note state of [pending], a tab snapshot whose note edit the overwrite prompt is holding back.
 * Only what an `AppState.upAnn` edit can change is taken from the snapshot: rows, analysis, filter, shared-note
 * membership and everything else keep their live values, which may have moved on since the snapshot was made.
 */
internal fun LogTab.withNoteFieldsFrom(pending: LogTab): LogTab = copy(
    annotations = pending.annotations,
    // A cited log closed while the prompt was up is recorded on the live tab only; upAnn drops what nothing cites.
    noteClosedSources = noteClosedSources + pending.noteClosedSources.filter { added ->
        noteClosedSources.none { it.tabId == added.tabId }
    },
    pendingLegacyLogRefPreferences = pending.pendingLegacyLogRefPreferences ?: pendingLegacyLogRefPreferences,
)
