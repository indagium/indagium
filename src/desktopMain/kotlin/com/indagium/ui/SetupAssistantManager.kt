package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.model.*

/** Bump when setup gains a section that completed users should see once on their next launch. */
private const val SETUP_ASSISTANT_CURRENT_REVISION = 2

/** The name of the custom profile the setup assistant saves when its choices differ from the profile picked (made unique if taken). */
internal const val SETUP_PROFILE_NAME = "My setup"

// Owns one run of the setup assistant (ui/SetupAssistantDialog.kt): whether it is open, the settings it opened with and
// the profile applied during it. Takes no lock.
internal class SetupAssistantManager(private val appState: AppState) {
    // ── Setup assistant (ui/SetupAssistantDialog.kt) ──────────────────────────────
    var setupAssistantOpen by mutableStateOf(false)
        private set

    private var setupAssistantStartsAtSearch by mutableStateOf(false)

    /** The settings the assistant opened with: what its choices are compared against when it closes. Null while it is closed. */
    private var setupAssistantBaseline: AppSettings? = null

    /** The last profile the wizard actually applied, including a same-ID reapply. */
    private var setupAssistantAppliedProfile: ResolvedProfile? = null

    /** Called once at startup (see Main.kt). App.kt holds the dialog back until the license and
     *  update dialogs are out of the way. */
    fun maybeShowSetupAssistantOnStartup() {
        when {
            !appState.settings.setupAssistantDone -> {
                setupAssistantStartsAtSearch = false
                setupAssistantBaseline = appState.settings
                setupAssistantAppliedProfile = null
                setupAssistantOpen = true
            }
            appState.settings.setupAssistantRevision < SETUP_ASSISTANT_CURRENT_REVISION -> {
                setupAssistantStartsAtSearch = true
                setupAssistantBaseline = appState.settings
                setupAssistantAppliedProfile = null
                setupAssistantOpen = true
            }
        }
    }

    /**
     * The startup destination remains available for the lifetime of this wizard session. App.kt
     * can temporarily unmount the dialog while a license or update window is shown, then mount it
     * again; clearing this flag on the first composition would send a migrated user back to step 1.
     */
    fun shouldSetupAssistantStartAtSearch(): Boolean = setupAssistantStartsAtSearch

    /** Finishing and skipping both count as done, so the assistant never comes back on its own. */
    fun finishSetupAssistant(keepCurrent: Boolean = false) = closeSetupAssistant(keepCurrent)

    fun skipSetupAssistant(keepCurrent: Boolean = false) = closeSetupAssistant(keepCurrent)

    private fun closeSetupAssistant(keepCurrent: Boolean) {
        setupAssistantOpen = false
        setupAssistantStartsAtSearch = false
        saveSetupAssistantChoicesAsProfileIfCustom(setupAssistantAppliedProfile.takeUnless { keepCurrent })
        setupAssistantBaseline = null
        setupAssistantAppliedProfile = null
        appState.updateSettings {
            it.copy(
                setupAssistantDone = true,
                setupAssistantRevision = maxOf(it.setupAssistantRevision, SETUP_ASSISTANT_CURRENT_REVISION),
            )
        }
    }

    /** "Run setup again" from Settings: works whether or not it was done before. */
    fun rerunSetupAssistant() {
        appState.settingsOpen = false
        setupAssistantStartsAtSearch = false
        setupAssistantBaseline = appState.settings
        setupAssistantAppliedProfile = null
        setupAssistantOpen = true
    }

    /** Applies a wizard selection and records that it was applied even when its id already matched. */
    internal fun applySetupAssistantProfile(profile: ResolvedProfile) {
        recordSetupAssistantProfileApplied(profile)
        appState.applyResolvedProfile(profile)
    }

    /** Imported profiles are already applied by the import flow, so record without applying twice. */
    internal fun recordSetupAssistantProfileApplied(profile: ResolvedProfile) {
        setupAssistantAppliedProfile = profile
    }

    /**
     * When the assistant closes and the user's choices (theme, Ctrl+F target and its Original option, search scope, Original panel for
     * new files, split-panel link, or a profile pick) differ from what a profile pick alone would give, those choices become a custom
     * profile "My setup" (made unique by the usual name helper) captured from the current setup and selected. Otherwise the selected
     * profile stays as it is. The reference is the opening settings, with the profile applied during the assistant laid over them.
     */
    private fun saveSetupAssistantChoicesAsProfileIfCustom(appliedProfile: ResolvedProfile?) {
        val baseline = setupAssistantBaseline ?: AppSettings()
        val reference = appliedProfile?.let { baseline.withProfileSpec(it.spec) } ?: baseline
        if (setupChoicesDiffer(reference, appState.settings)) appState.saveCurrentAsWorkspaceProfile(SETUP_PROFILE_NAME)
    }

    private fun setupChoicesDiffer(reference: AppSettings, current: AppSettings): Boolean =
        reference.theme != current.theme ||
            reference.ctrlFTarget != current.ctrlFTarget ||
            reference.openUnfilteredOnCtrlF != current.openUnfilteredOnCtrlF ||
            reference.openNewFilesWithUnfiltered != current.openNewFilesWithUnfiltered ||
            reference.searchScopeBehavior != current.searchScopeBehavior ||
            reference.syncSplitPanelSelectionAndScroll != current.syncSplitPanelSelectionAndScroll
}
