@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.indagium.capture.CaptureLogSource
import com.indagium.capture.CaptureResetAction
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.missingRequiredParameter
import com.indagium.capture.validationMessage
import com.indagium.model.DANGER_RED
import com.indagium.model.LogFormatEngine
import java.util.UUID

private val builtInCaptureOptions = CaptureLogSource.entries.associateBy { it.name.lowercase() }

@Composable
internal fun CaptureSourcePicker(state: AppState, configuration: ScriptCaptureConfiguration?, onReclaimFocus: () -> Unit = {}) {
    val names = builtInCaptureOptions.mapValues { it.value.label } + state.settings.scriptCaptureConfigurations.associate { it.id to it.name }
    val selected = configuration?.id ?: state.settings.captureLogSource.name.lowercase()
    var editing by remember { mutableStateOf<ScriptCaptureConfiguration?>(null) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SettingsDropdown(
            options = names.keys.toList(), selected = selected, label = { names.getValue(it) },
            onSelect = { id ->
                val builtIn = builtInCaptureOptions[id]
                if (builtIn != null) state.selectBuiltInCapture(builtIn)
                else state.updateSettings { it.copy(selectedScriptCaptureId = id) }
            },
            testTag = "capture-source-dropdown",
            optionTag = { "capture-source-$it" },
            minWidth = 120.dp,
            modifier = Modifier.semantics { contentDescription = "Capture source" },
        )
        SettingsButton("Add configuration…", { editing = ScriptCaptureConfiguration(UUID.randomUUID().toString()) },
            modifier = Modifier.testTag("capture-add-configuration"))
        if (configuration != null) SettingsButton("Edit configuration…", { editing = configuration },
            modifier = Modifier.testTag("capture-edit-configuration"))
        if (configuration != null) {
            CaptureGuideLink(state, "How to write a log script…", CaptureGuidePage.LOG_SOURCES, "capture-guide-log-script", onReclaimFocus)
        }
        CaptureGuideLink(state, "Capture scripts guide", CaptureGuidePage.OVERVIEW, "capture-guide-open", onReclaimFocus)
    }
    editing?.let { draft ->
        val exists = state.settings.scriptCaptureConfigurations.any { it.id == draft.id }
        ScriptCaptureConfigurationDialog(state, draft, exists, onClose = { editing = null })
    }
}

@Composable
private fun ScriptCaptureConfigurationDialog(state: AppState, initial: ScriptCaptureConfiguration, exists: Boolean, onClose: () -> Unit) {
    var draft by remember(initial.id) { mutableStateOf(initial) }
    var deleting by remember { mutableStateOf(false) }
    val profiles = state.availableLogFormatProfiles()
    val names = builtInCaptureOptions.values.map(CaptureLogSource::label) +
        state.settings.scriptCaptureConfigurations.filterNot { it.id == initial.id }.map(ScriptCaptureConfiguration::name)
    val error = draft.validationMessage() ?: when {
        names.any { it.equals(draft.name.trim(), ignoreCase = true) } -> "A capture source already uses this name."
        profiles.none { it.id == draft.logProfileId } -> "Choose an existing log profile."
        else -> null
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(590.dp).heightIn(max = 650.dp).background(tc().p, CORNER_MD).border(1.dp, tc().br, CORNER_MD).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                AppText(if (exists) "Edit capture configuration" else "Add capture configuration", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                CaptureGuideLink(state, "How to write a log script…", CaptureGuidePage.LOG_SOURCES, "capture-configuration-guide")
            }
            ScrollColumnWithBar(Modifier.weight(1f, fill = false), endGutter = 0.dp, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CaptureScriptField("Configuration name", draft.name, { draft = draft.copy(name = it) }, "capture-configuration-name")
                CaptureScriptFields("Capture script", draft.script, "capture-configuration-command") { draft = draft.copy(script = it) }
                AppText("Shell, Python and PowerShell scripts have a default interpreter. For a different runtime, enter its executable.",
                    color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
                CaptureFormLabel("Log profile")
                SettingsDropdown(
                    options = profiles.map { it.id }, selected = draft.logProfileId,
                    label = { id -> profiles.firstOrNull { it.id == id }?.name ?: "Choose a log profile" },
                    onSelect = { draft = draft.copy(logProfileId = it) },
                    testTag = "capture-configuration-profile", modifier = Modifier.fillMaxWidth(),
                )
                val captureInstructions = if (profiles.firstOrNull { it.id == draft.logProfileId }?.engine == LogFormatEngine.DLT) {
                    "Write DLT data or a DLT Viewer export to stdout and diagnostics to stderr. Rows load when capture ends."
                } else {
                    "Write UTF-8 log rows to stdout and diagnostics to stderr. Flush stdout to see live rows."
                }
                AppText(captureInstructions,
                    color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
                CaptureScriptParameterEditor(draft.parameters, "capture-configuration") { draft = draft.copy(parameters = it) }
                CaptureScriptFields("Target reset script (optional)", draft.resetScript, "capture-configuration-reset") {
                    draft = draft.copy(resetScript = it)
                }
                if (error != null) AppText(error, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                if (exists) SettingsButton("Delete…", { deleting = true }, isDanger = true)
                SettingsButton("Cancel", onClose)
                SettingsButton("Save configuration", {
                    state.saveScriptCaptureConfiguration(draft.copy(name = draft.name.trim()))
                    onClose()
                }, ButtonVariant.Primary, enabled = error == null, modifier = Modifier.testTag("capture-configuration-save"))
            }
        }
    }
    if (deleting) {
        ConfirmCaptureAction("Delete configuration?", "This removes ${initial.name} and its saved parameters from the capture list.", "Delete",
            onConfirm = { state.deleteScriptCaptureConfiguration(initial.id); onClose() }, onDismiss = { deleting = false })
    }
}

@Composable
internal fun ScriptCaptureControls(state: AppState, configuration: ScriptCaptureConfiguration, onReclaimFocus: () -> Unit) {
    val profile = state.logFormatProfile(configuration.logProfileId)
    val blocked = when {
        state.captureStartInProgress -> "Starting…"
        state.manualCaptureTabId != null -> if (state.streamLaneHoldsCapture) STREAM_LANE_HOLDS_CAPTURE_HINT else "A capture is already running"
        state.captureResetRunning -> "Reset script is running…"
        profile == null -> "Edit this configuration to choose an existing log profile."
        else -> configuration.validationMessage()
            ?: configuration.parameters.missingRequiredParameter()?.let { "Enter $it to start." }
            ?: state.scriptVideoStartBlock()
            ?: state.scriptControlStartBlock()
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        profile?.let {
            AppText("Log profile: ${it.name}", color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            if (it.engine in setOf(LogFormatEngine.DLT, LogFormatEngine.METADATA_JSON)) {
                AppText("Rows appear when capture finishes for this profile.", color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            }
        }
        configuration.parameters.forEach { parameter ->
            CaptureScriptField(
                if (parameter.required) "${parameter.name} (required)" else parameter.name, parameter.value,
                { state.updateScriptCaptureParameter(configuration.id, parameter.name, it) }, "capture-parameter-${parameter.name}",
            )
        }
        if (configuration.resetScript.path.isNotBlank()) CaptureResetButton(state, state.scriptResetAction(configuration))
        CaptureResetFeedback(state)
        AppButton("Start capture", { state.startScriptCaptureTab(configuration.id); onReclaimFocus() }, ButtonVariant.Primary,
            enabled = blocked == null, modifier = Modifier.fillMaxWidth().testTag("capture-start"))
        blocked?.let { AppText(it, color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE) }
        state.streamCaptureError(configuration.id)?.let { AppText(it, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE) }
    }
}

@Composable
internal fun DltResetSettingsDialog(state: AppState, onClose: () -> Unit) {
    var script by remember { mutableStateOf(state.settings.dltResetScript) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.width(510.dp).background(tc().p, CORNER_MD).border(1.dp, tc().br, CORNER_MD).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText("DLT target reset", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            AppText("The reset script receives the selected host and port as --host=value and --port=value.",
                color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            CaptureScriptFields("Reset script (optional)", script, "capture-dlt-reset-command") { script = it }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                SettingsButton("Cancel", onClose)
                SettingsButton("Save reset settings", { state.updateSettings { it.copy(dltResetScript = script) }; onClose() },
                    ButtonVariant.Primary, modifier = Modifier.testTag("capture-dlt-save-reset"))
            }
        }
    }
}

@Composable
internal fun CaptureScriptParameterEditor(
    parameters: List<CaptureScriptParameter>,
    tag: String,
    onChange: (List<CaptureScriptParameter>) -> Unit,
) {
    CaptureFormLabel("Script parameters")
    AppText("An entered value is passed as one argument, such as --host=192.0.2.10. Empty optional fields are omitted.",
        color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)

    fun update(index: Int, value: CaptureScriptParameter) {
        onChange(parameters.mapIndexed { i, parameter -> if (i == index) value else parameter })
    }
    for ((index, parameter) in parameters.withIndex()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingsTextField(parameter.name, { update(index, parameter.copy(name = it)) },
                Modifier.weight(1f), placeholder = "Parameter name", testTag = "$tag-parameter-$index")
            SettingsCheckbox(parameter.required, "Required", { update(index, parameter.copy(required = it)) },
                testTag = "$tag-parameter-$index-required")
            SettingsButton("Remove", { onChange(parameters.filterIndexed { i, _ -> i != index }) })
        }
    }
    SettingsButton("Add parameter", { onChange(parameters + CaptureScriptParameter()) },
        modifier = Modifier.testTag("$tag-add-parameter"))
}

@Composable
internal fun CaptureScriptFields(title: String, script: CaptureScript, tag: String, onChange: (CaptureScript) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CaptureFormLabel(title)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingsTextField(script.path, { onChange(script.copy(path = it)) }, Modifier.weight(1f).semantics { contentDescription = title },
                placeholder = "Path to script or executable", testTag = "$tag-path")
            SettingsButton("Browse…", { pickOpenFile("Choose $title")?.let { onChange(script.copy(path = it.absolutePath)) } })
        }
        CaptureScriptField("Interpreter (optional)", script.interpreter, { onChange(script.copy(interpreter = it)) }, "$tag-interpreter")
    }
}

@Composable
internal fun CaptureScriptField(label: String, value: String, onChange: (String) -> Unit, tag: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CaptureFormLabel(label)
        SettingsTextField(value, onChange, Modifier.fillMaxWidth().semantics { contentDescription = label }, testTag = tag)
    }
}

@Composable
internal fun CaptureFormLabel(label: String) {
    AppText(label, color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
}

@Composable
internal fun CaptureResetButton(state: AppState, action: CaptureResetAction?) {
    var pending by remember { mutableStateOf<CaptureResetAction?>(null) }
    SettingsButton("Reset target…", { pending = action }, enabled = action != null && !state.captureResetRunning,
        modifier = Modifier.testTag("capture-reset-target"))
    pending?.let { selected ->
        ConfirmCaptureAction("Run target reset?", "Run the configured reset script for ${selected.target}? This may disconnect the live source.",
            "Reset target", onConfirm = { pending = null; state.resetCaptureTarget(selected) }, onDismiss = { pending = null })
    }
}

@Composable
internal fun CaptureResetFeedback(state: AppState) {
    state.captureResetStatus?.let { AppText(it, color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE) }
}

@Composable
internal fun ConfirmCaptureAction(title: String, description: String, action: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.width(365.dp).background(tc().p, CORNER_MD).border(1.dp, tc().br, CORNER_MD).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            AppText(description, color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                SettingsButton("Cancel", onDismiss)
                SettingsButton(action, onConfirm, isDanger = true, modifier = Modifier.testTag("capture-confirm-action"))
            }
        }
    }
}
