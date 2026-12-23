package com.indagium.ui

import com.indagium.debug.AppLogger
import com.indagium.model.*
import kotlinx.coroutines.*
import java.io.File

// Workspace profile operations as AppState extensions: applying, saving, renaming, deleting, importing and exporting a profile.
// WorkspaceProfiles.kt holds the pure model; the state these write (AppState.workspaceProfileError) stays on AppState.

// ── Workspace profiles (Settings → General, ui/WorkspaceProfiles.kt) ──────────
// A profile owns the look and the defaults and points at a layout. It is applied as one updateSettings for everything the profile
// defines (the always-applied look, plus every field of its Appearance / Editor behavior groups, a missing one being the app default;
// AppSettings.withProfileSpec), then the layout through the Layout menu's own functions; the panel toggles are never written from
// here (the layout owns them).
internal fun AppState.applyWorkspaceProfile(profile: WorkspaceProfile) = applyResolvedProfile(profile.resolved(settings.customLogViewLayouts))

internal fun AppState.applyResolvedProfile(profile: ResolvedProfile) {
    val spec = profile.spec
    updateSettings { it.withProfileSpec(spec).copy(workspaceProfileId = profile.id) }
    applyProfileLayout(spec.layout)
}

/** A built-in or custom profile by id; null for no id or one that no longer exists. */
internal fun AppState.resolveWorkspaceProfile(id: String?): ResolvedProfile? =
    WorkspaceProfile.fromId(id)?.resolved(settings.customLogViewLayouts)
        ?: settings.customWorkspaceProfiles.firstOrNull { it.id == id }?.resolved(settings.customLogViewLayouts)

internal val AppState.selectedWorkspaceProfile: ResolvedProfile?
    get() = resolveWorkspaceProfile(settings.workspaceProfileId)

/** The panels a profile card's wireframe draws: those of the layout [spec] points at, or the live ones when it keeps the current layout. */
internal fun AppState.profilePanelsFor(spec: ProfileSpec): ProfilePanels =
    profilePanelsOf(spec.layout, settings.customLogViewLayouts)
        ?: ProfilePanels(filter = filterVisible, filterBar = filterBarVisible, notes = annotationVisible, video = videoPanelVisible)

/** Labels of the profile values that no longer match; empty when no (known) profile is selected. */
fun AppState.workspaceProfileDifferences(): List<String> {
    val profile = selectedWorkspaceProfile ?: return emptyList()
    return profileDifferences(profile.spec, settings)
}

/** Every profile name in use, built-in and custom, for keeping new names unique. */
internal fun AppState.workspaceProfileNames(): List<String> =
    WorkspaceProfile.entries.map { it.title } + settings.customWorkspaceProfiles.map { it.name }

/** Saves the current settings and panel layout as a new custom profile and selects it. */
internal fun AppState.saveCurrentAsWorkspaceProfile(name: String): CustomWorkspaceProfile {
    val profile = CustomWorkspaceProfile(
        id = newCustomProfileId(),
        name = uniqueProfileName(name, workspaceProfileNames()),
        spec = currentProfileSpec(settings, activeLogViewLayoutRef()),
    )
    addCustomWorkspaceProfile(profile)
    return profile
}

private fun AppState.addCustomWorkspaceProfile(profile: CustomWorkspaceProfile) {
    updateSettings {
        it.copy(
            customWorkspaceProfiles = it.customWorkspaceProfiles + profile,
            workspaceProfileId = profile.id,
        )
    }
}

internal fun AppState.renameWorkspaceProfile(id: String, name: String) {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return
    val others = workspaceProfileNames().toMutableList()
    settings.customWorkspaceProfiles.firstOrNull { it.id == id }?.let { others.remove(it.name) }
    val unique = uniqueProfileName(trimmed, others)
    updateSettings { s ->
        s.copy(customWorkspaceProfiles = s.customWorkspaceProfiles.map { if (it.id == id) it.copy(name = unique) else it })
    }
}

/** Deleting the selected profile leaves no profile selected (the panels and theme stay as they are). */
internal fun AppState.deleteWorkspaceProfile(id: String) {
    updateSettings { s ->
        s.copy(
            customWorkspaceProfiles = s.customWorkspaceProfiles.filterNot { it.id == id },
            workspaceProfileId = s.workspaceProfileId.takeUnless { it == id },
        )
    }
}

/** Points custom profile [id] at [layout] (null = keep the current layout). A built-in profile's layout is not editable. */
internal fun AppState.setWorkspaceProfileLayout(id: String, layout: ProfileLayoutRef?) {
    updateSettings { s ->
        s.copy(customWorkspaceProfiles = s.customWorkspaceProfiles.map { if (it.id == id) it.copy(spec = it.spec.copy(layout = layout)) else it })
    }
}

/** Overwrites a custom profile with the current settings and layout, and selects it. */
internal fun AppState.updateWorkspaceProfileFromCurrent(id: String) {
    val spec = currentProfileSpec(settings, activeLogViewLayoutRef())
    updateSettings { s ->
        s.copy(
            customWorkspaceProfiles = s.customWorkspaceProfiles.map { if (it.id == id) it.copy(spec = spec) else it },
            workspaceProfileId = id,
        )
    }
}

internal fun AppState.writeWorkspaceProfileFile(
    file: File,
    name: String,
    spec: ProfileSpec,
    bundledLayout: com.indagium.model.CustomLogViewLayout? = null,
): Result<Unit> = runCatching { file.writeText(encodeWorkspaceProfileFile(name, spec, bundledLayout)) }

/** Save dialog + write. A null [profile] exports the current setup, named after the selected profile if any. */
internal fun AppState.exportWorkspaceProfile(profile: ResolvedProfile?) {
    val name = profile?.title ?: selectedWorkspaceProfile?.title ?: "My setup"
    val spec = profile?.spec ?: currentProfileSpec(settings, activeLogViewLayoutRef())
    val bundledLayout = (spec.layout as? com.indagium.model.ProfileLayoutRef.Saved)?.let { ref ->
        settings.customLogViewLayouts.firstOrNull { it.id == ref.id }
    }
    val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "profile" }
    val target = pickSaveFile("Export workspace profile", "indagium_profile_$slug.json", null) ?: return
    ioScope.launch {
        writeWorkspaceProfileFile(target, name, spec, bundledLayout).fold(
            onSuccess = { AppLogger.info("profiles", "Exported workspace profile to ${target.absolutePath}") },
            onFailure = { e ->
                workspaceProfileError = "Could not save the profile file: ${e.message ?: "unknown error"}"
                AppLogger.error("profiles", "Failed to export workspace profile to ${target.absolutePath}", e)
            },
        )
    }
}

/** Reads a profile file, adds it as a custom profile (de-duplicating its name) and applies it. */
internal fun AppState.importWorkspaceProfileFrom(file: File): Result<CustomWorkspaceProfile> = runCatching {
    // The size cap's IllegalArgumentException carries the user-facing message; any other failure is a plain read error.
    val text = runCatching { readFilterImportText(file) }.getOrElse {
        if (it is IllegalArgumentException) throw it
        error("Could not read ${file.name}.")
    }
    val decoded = decodeWorkspaceProfileFile(text).getOrThrow()
    val importedLayout = decoded.bundledLayout?.let { layout ->
        layout.copy(
            id = newCustomLogViewLayoutId(),
            name = uniqueLogViewLayoutName(layout.name, settings.customLogViewLayouts.map { it.name }),
        )
    }
    val importedSpec = when (val ref = decoded.spec.layout) {
        is com.indagium.model.ProfileLayoutRef.Saved -> importedLayout?.let { decoded.spec.copy(layout = ref.copy(id = it.id)) } ?: decoded.spec
        else -> decoded.spec
    }
    val profile = CustomWorkspaceProfile(
        id = newCustomProfileId(),
        name = uniqueProfileName(decoded.name, workspaceProfileNames()),
        spec = importedSpec,
    )
    updateSettings { current ->
        current.copy(
            customLogViewLayouts = current.customLogViewLayouts + listOfNotNull(importedLayout),
            customWorkspaceProfiles = current.customWorkspaceProfiles + profile,
            workspaceProfileId = profile.id,
        ).withProfileSpec(importedSpec)
    }
    applyProfileLayout(importedSpec.layout)
    profile
}

/** Open dialog + import; [onImported] runs after a successful import (off the UI thread). */
internal fun AppState.importWorkspaceProfile(onImported: (CustomWorkspaceProfile) -> Unit = {}) {
    val file = pickImportFile("Import workspace profile", ::isJsonFileName) ?: return
    ioScope.launch {
        importWorkspaceProfileFrom(file).fold(
            onSuccess = {
                AppLogger.info("profiles", "Imported workspace profile from ${file.absolutePath}")
                onImported(it)
            },
            onFailure = { e ->
                workspaceProfileError = e.message ?: "Could not import that profile."
                AppLogger.error("profiles", "Failed to import workspace profile from ${file.absolutePath}", e)
            },
        )
    }
}
