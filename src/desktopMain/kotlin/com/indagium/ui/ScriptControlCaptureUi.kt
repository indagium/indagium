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
import androidx.compose.runtime.DisposableEffect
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
import com.indagium.capture.ScriptControl
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.validationMessage
import com.indagium.model.DANGER_RED
import java.util.UUID

private const val NO_CONTROL = ""

/** What a successful `describe` found, in one line for the configuration dialog's Test result. */
internal fun ScriptControlCapabilities.summary(): String = buildList {
    if (screenWidth != null && screenHeight != null) add("screen $screenWidth×$screenHeight")
    add("actions: ${actions.joinToString { it.wireName }}")
    if (keys.isNotEmpty()) add("keys: ${keys.joinToString()}")
}.joinToString(" · ")

@Composable
internal fun ScriptControlCapturePicker(state: AppState, onReclaimFocus: () -> Unit = {}) {
    val configurations = state.settings.scriptControlConfigurations
    val selected = state.selectedScriptControl()
    val labels = mapOf(NO_CONTROL to "No control") + configurations.associate { it.id to it.name }
    var editing by remember { mutableStateOf<ScriptControlConfiguration?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CaptureFormLabel("Control script")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SettingsDropdown(
                options = labels.keys.toList(), selected = selected?.id ?: NO_CONTROL,
                label = { labels.getValue(it) },
                onSelect = { id -> state.updateSettings { it.copy(selectedScriptControlId = id.takeIf(String::isNotEmpty)) } },
                testTag = "capture-control-dropdown",
                optionTag = { "capture-control-option-${it.ifEmpty { "none" }}" },
                minWidth = 120.dp,
                modifier = Modifier.semantics { contentDescription = "Control script" },
            )
            SettingsButton("Add control script…", { editing = ScriptControlConfiguration(UUID.randomUUID().toString()) },
                modifier = Modifier.testTag("capture-control-add"))
            if (selected != null) SettingsButton("Edit control script…", { editing = selected },
                modifier = Modifier.testTag("capture-control-edit"))
            CaptureGuideLink(state, "How to write a control script…", CaptureGuidePage.CONTROL, "capture-guide-control", onReclaimFocus)
        }
        selected?.let { configuration ->
            configuration.parameters.forEach { parameter ->
                val label = "Control · ${parameter.name}" + if (parameter.required) " (required)" else ""
                CaptureScriptField(label, parameter.value, {
                    state.updateScriptControlParameter(configuration.id, parameter.name, it)
                }, "capture-control-parameter-${parameter.name}")
            }
        }
    }
    editing?.let { draft ->
        ScriptControlConfigurationDialog(state, draft, configurations.any { it.id == draft.id }) { editing = null }
    }
}

@Composable
private fun ScriptControlConfigurationDialog(
    state: AppState,
    initial: ScriptControlConfiguration,
    exists: Boolean,
    onClose: () -> Unit,
) {
    var draft by remember(initial.id) { mutableStateOf(initial) }
    var timeoutText by remember(initial.id) { mutableStateOf(initial.timeoutSeconds.toString()) }
    var deleting by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf<ScriptControl?>(null) }
    var testResult by remember { mutableStateOf<Result<String>?>(null) }
    DisposableEffect(Unit) { onDispose { testing?.close() } }
    val name = draft.name.trim()
    val timeout = timeoutText.trim().toIntOrNull()
    val candidate = draft.copy(name = name, timeoutSeconds = timeout ?: 0)
    val error = candidate.validationMessage() ?: if (name.equals("No control", ignoreCase = true) ||
        state.settings.scriptControlConfigurations.any { it.id != draft.id && it.name.equals(name, ignoreCase = true) }
    ) "A control script already uses this name." else null
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(590.dp).heightIn(max = 650.dp).background(tc().p, CORNER_MD).border(1.dp, tc().br, CORNER_MD).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                AppText(if (exists) "Edit control script" else "Add control script", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                CaptureGuideLink(state, "How to write a control script…", CaptureGuidePage.CONTROL, "capture-control-guide")
            }
            ScrollColumnWithBar(Modifier.weight(1f, fill = false), endGutter = 0.dp, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CaptureScriptField("Configuration name", draft.name, { draft = draft.copy(name = it) }, "capture-control-name")
                CaptureScriptFields("Control script", draft.script, "capture-control-command") { draft = draft.copy(script = it) }
                AppText(
                    "The script runs once per action, with --action=describe, tap, swipe, key, text or screenshot and the action's " +
                        "values (--x, --y, --x1, --y1, --x2, --y2, --duration-ms, --key, --text, --output). Exit 0 when done; " +
                        "otherwise its error text is shown. With --action=describe it prints one JSON object such as " +
                        "{\"screen\":[1280,720],\"keys\":[\"HOME\",\"BACK\"],\"actions\":[\"tap\",\"swipe\",\"key\",\"text\"]}.",
                    color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE,
                )
                CaptureScriptField("Timeout per action (seconds)", timeoutText, { timeoutText = it }, "capture-control-timeout")
                CaptureScriptParameterEditor(draft.parameters, "capture-control-config") { draft = draft.copy(parameters = it) }
                if (error != null) AppText(error, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
                testResult?.let { result ->
                    AppText(
                        result.fold({ "Works: $it" }, { it.message ?: "The test failed." }),
                        color = if (result.isSuccess) tc().ts else DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE,
                        modifier = Modifier.testTag("capture-control-test-result"),
                    )
                    if (result.isFailure) {
                        CaptureGuideLink(state, "Troubleshooting…", CaptureGuidePage.TROUBLESHOOTING, "capture-control-test-troubleshooting")
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                if (exists) SettingsButton("Delete…", { deleting = true }, isDanger = true)
                SettingsButton("Test", {
                    val control = ScriptControl(candidate, hostControlCommandRunner())
                    testing = control
                    testResult = null
                    control.describe().thenAccept { outcome ->
                        testResult = outcome.map(ScriptControlCapabilities::summary)
                        testing = null
                        control.close()
                    }
                }, enabled = error == null && testing == null, modifier = Modifier.testTag("capture-control-test"))
                SettingsButton("Cancel", onClose)
                SettingsButton("Save configuration", {
                    state.saveScriptControlConfiguration(candidate)
                    onClose()
                }, ButtonVariant.Primary, enabled = error == null, modifier = Modifier.testTag("capture-control-save"))
            }
        }
    }
    if (deleting) {
        ConfirmCaptureAction("Delete control script?", "Remove ${initial.name} and its saved parameters from the control list?", "Delete",
            onConfirm = { state.deleteScriptControlConfiguration(initial.id); onClose() }, onDismiss = { deleting = false })
    }
}
