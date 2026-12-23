package com.indagium.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.indagium.ai.LlmModel
import com.indagium.ai.ModelDiscoveryResult
import com.indagium.ai.aiProviderFallbackReasoningEfforts
import com.indagium.model.AiProviderProfile
import com.indagium.model.WorkflowAiSelection
import kotlinx.coroutines.launch

// The AI pickers of the tests surface: the model and reasoning-effort pickers every AI-profile choice shares (a lane or the judge of
// a run, and the dialogs below), and the profile-model-effort row of the AI dialogs (step draft, step improve, script draft) and the
// recording rewrite.

private val PICKER_WIDTH = 190.dp
private val EFFORT_PICKER_WIDTH = 130.dp
private val PROFILE_FIELD_WIDTH = 200.dp
private val PROFILE_MENU_WIDTH = 320.dp

/** Finds the models of an AI profile on request, once per profile and dialog; the result feeds the model and effort pickers. */
internal class ModelCatalog {
    private val results = mutableStateMapOf<String, ModelDiscoveryResult?>()
    private val searching = HashSet<String>()

    /** The last result for [profileId]; null while it is being found or was never asked. */
    fun result(profileId: String): ModelDiscoveryResult? = results[profileId]

    /** Finds the models the first time a profile's picker is shown, like the AI sidebar does; later pickers of the same profile reuse it. */
    fun ensure(state: AppState, scope: kotlinx.coroutines.CoroutineScope, profile: AiProviderProfile) {
        if (results[profile.id] == null) find(state, scope, profile)
    }

    fun find(state: AppState, scope: kotlinx.coroutines.CoroutineScope, profile: AiProviderProfile) {
        if (!searching.add(profile.id)) return
        results.remove(profile.id)
        scope.launch {
            val found = runCatching { state.aiSidebarRuntime.discoverModels(profile, state.aiProviderApiKey(profile.id)) }
                .getOrElse { ModelDiscoveryResult.Unavailable(it.message ?: "The models could not be listed.") }
            results[profile.id] = found
            searching.remove(profile.id)
        }
    }
}

/** The profile, model and effort last used for [workflow], resolved against the configured [profiles]. */
@Composable
internal fun rememberWorkflowAiSelection(workflow: String, profiles: List<AiProviderProfile>): MutableState<WorkflowAiSelection> {
    val ui = LocalTestsUi.current
    val savedSelection = ui.state.settings.workflowAiSelections[workflow]
    return remember(profiles, savedSelection) { mutableStateOf(resolveAiWorkflowSelection(ui.state.settings, workflow, profiles)) }
}

/** The profile, model and effort pickers of an AI dialog of the tests surface; every pick is remembered for [workflow]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkflowProfilePickers(
    workflow: String,
    selectionState: MutableState<WorkflowAiSelection>,
    profiles: List<AiProviderProfile>,
    catalog: ModelCatalog,
    enabled: Boolean = true,
    menuWidth: Dp = PROFILE_MENU_WIDTH,
) {
    val ui = LocalTestsUi.current
    var selection by selectionState
    val profile = profiles.firstOrNull { it.id == selection.profileId }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        TestsDropdown(
            selectedLabel = profile?.displayName ?: "Choose a configured profile",
            options = profiles,
            optionLabel = { it.displayName },
            onSelect = {
                selection = WorkflowAiSelection(profileId = it.id)
                ui.state.rememberAiWorkflowSelection(workflow, selection)
            },
            modifier = Modifier.width(PROFILE_FIELD_WIDTH),
            enabled = enabled,
            isSelected = { it.id == profile?.id },
            emptyText = "Configure a provider profile in Settings first",
            menuWidth = menuWidth,
            filled = true,
        )
        profile?.let { chosen ->
            ModelAndEffortPickers(
                profile = chosen,
                catalog = catalog,
                model = selection.modelId,
                effort = selection.reasoningEffort,
                modelWasDiscovered = selection.modelWasDiscovered,
                onChange = { pickedModel, pickedEffort, discovered ->
                    selection = WorkflowAiSelection(chosen.id, pickedModel, pickedEffort, discovered)
                    ui.state.rememberAiWorkflowSelection(workflow, selection)
                },
            )
        }
    }
}

/** The reasoning efforts to offer for [model] of [profile]: the catalog's when it lists the model, else the kind's fixed set; empty hides the picker. */
internal fun effortChoicesFor(profile: AiProviderProfile, model: String, discovery: ModelDiscoveryResult?): List<String> {
    val listed: LlmModel? = (discovery as? ModelDiscoveryResult.Available)?.models?.firstOrNull { it.id == model }
    return listed?.reasoningEfforts ?: aiProviderFallbackReasoningEfforts(profile.kind).orEmpty()
}

/** Keep the previous effort only when the newly selected catalog model supports it. Empty suppresses a profile-level effort. */
internal fun effortOverrideForModel(
    profile: AiProviderProfile,
    selectedModel: String?,
    previousEffort: String?,
    discovery: ModelDiscoveryResult?,
): String? {
    if (selectedModel == null) return null
    val listed = (discovery as? ModelDiscoveryResult.Available)?.models?.firstOrNull { it.id == selectedModel } ?: return previousEffort
    val effective = previousEffort ?: profile.reasoningEffort.takeIf(String::isNotBlank)
    if (effective != null && effective in listed.reasoningEfforts) return previousEffort
    if (listed.reasoningEfforts.isNotEmpty()) return listed.reasoningEfforts.first()
    return "".takeIf { profile.reasoningEffort.isNotBlank() }
}

/**
 * A model picker (the one of the AI sidebar: the profile's models when they can be found, a free-text field when they cannot) and,
 * when the model has reasoning levels, an effort picker. They show the profile's own values until the user picks something; [onChange]
 * gets the overrides (null = the profile's own).
 */
@Composable
internal fun ModelAndEffortPickers(
    profile: AiProviderProfile,
    catalog: ModelCatalog,
    model: String?,
    effort: String?,
    modelWasDiscovered: Boolean = false,
    onChange: (model: String?, effort: String?, modelWasDiscovered: Boolean) -> Unit,
) {
    val ui = LocalTestsUi.current
    LaunchedEffect(profile.id) { catalog.ensure(ui.state, ui.scope, profile) }
    LaunchedEffect(profile.id, model, effort, modelWasDiscovered, catalog.result(profile.id)) {
        val normalized = normalizeAiWorkflowSelectionForCatalog(
            WorkflowAiSelection(profile.id, model, effort, modelWasDiscovered),
            profile,
            catalog.result(profile.id),
        )
        if (
            normalized.modelId != model || normalized.reasoningEffort != effort ||
            normalized.modelWasDiscovered != modelWasDiscovered
        ) {
            onChange(normalized.modelId, normalized.reasoningEffort, normalized.modelWasDiscovered)
        }
    }
    val shownModel = model ?: profile.model
    val shownEffort = effort ?: profile.reasoningEffort
    val efforts = effortChoicesFor(profile, shownModel, catalog.result(profile.id))
    Column(Modifier.width(PICKER_WIDTH)) {
        AiModelDropdown(
            model = shownModel,
            discovery = catalog.result(profile.id),
            onDiscoverModels = { catalog.find(ui.state, ui.scope, profile) },
            onPickModel = { picked ->
                val override = picked.trim().takeIf { it.isNotEmpty() && it != profile.model }
                val catalogued = override != null &&
                    (catalog.result(profile.id) as? ModelDiscoveryResult.Available)?.models?.any { it.id == override } == true
                onChange(override, effortOverrideForModel(profile, override, effort, catalog.result(profile.id)), catalogued)
            },
        )
    }
    if (efforts.isNotEmpty()) {
        Column(Modifier.width(EFFORT_PICKER_WIDTH)) {
            AiReasoningEffortDropdown(
                efforts = efforts,
                selected = shownEffort,
                onPick = { picked -> onChange(model, picked.takeIf { it != profile.reasoningEffort }, modelWasDiscovered) },
            )
        }
    }
}
