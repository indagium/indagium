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
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.validationMessage
import com.indagium.model.DANGER_RED
import java.util.UUID

private const val NO_VIDEO = ""

@Composable
internal fun ScriptVideoCapturePicker(state: AppState, onReclaimFocus: () -> Unit = {}) {
    val configurations = state.settings.scriptVideoConfigurations
    val selected = state.selectedScriptVideo()
    val labels = mapOf(NO_VIDEO to "No video") + configurations.associate { it.id to it.name }
    var editing by remember { mutableStateOf<ScriptVideoConfiguration?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CaptureFormLabel("Video capture")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SettingsDropdown(
                options = labels.keys.toList(), selected = selected?.id ?: NO_VIDEO,
                label = { labels.getValue(it) },
                onSelect = { id -> state.updateSettings { it.copy(selectedScriptVideoId = id.takeIf(String::isNotEmpty)) } },
                testTag = "capture-video-dropdown",
                optionTag = { "capture-video-option-${it.ifEmpty { "none" }}" },
                minWidth = 120.dp,
                modifier = Modifier.semantics { contentDescription = "Video capture" },
            )
            SettingsButton("Add video configuration…", { editing = ScriptVideoConfiguration(UUID.randomUUID().toString()) },
                modifier = Modifier.testTag("capture-video-add"))
            if (selected != null) SettingsButton("Edit video configuration…", { editing = selected },
                modifier = Modifier.testTag("capture-video-edit"))
            CaptureGuideLink(state, "How to write a video script…", CaptureGuidePage.VIDEO, "capture-guide-video", onReclaimFocus)
        }
        selected?.let { configuration ->
            configuration.parameters.forEach { parameter ->
                val label = "Video · ${parameter.name}" + if (parameter.required) " (required)" else ""
                CaptureScriptField(label, parameter.value, {
                    state.updateScriptVideoParameter(configuration.id, parameter.name, it)
                }, "capture-video-parameter-${parameter.name}")
            }
        }
    }
    editing?.let { draft ->
        ScriptVideoConfigurationDialog(state, draft, configurations.any { it.id == draft.id }) { editing = null }
    }
}

@Composable
private fun ScriptVideoConfigurationDialog(
    state: AppState,
    initial: ScriptVideoConfiguration,
    exists: Boolean,
    onClose: () -> Unit,
) {
    var draft by remember(initial.id) { mutableStateOf(initial) }
    var deleting by remember { mutableStateOf(false) }
    val name = draft.name.trim()
    val error = draft.validationMessage() ?: if (name.equals("No video", ignoreCase = true) ||
        state.settings.scriptVideoConfigurations.any { it.id != draft.id && it.name.equals(name, ignoreCase = true) }
    ) "A video option already uses this name." else null
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(590.dp).heightIn(max = 650.dp).background(tc().p, CORNER_MD).border(1.dp, tc().br, CORNER_MD).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                AppText(if (exists) "Edit video configuration" else "Add video configuration", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                CaptureGuideLink(state, "How to write a video script…", CaptureGuidePage.VIDEO, "capture-video-guide")
            }
            ScrollColumnWithBar(Modifier.weight(1f, fill = false), endGutter = 0.dp, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CaptureScriptField("Configuration name", draft.name, { draft = draft.copy(name = it) }, "capture-video-name")
                CaptureScriptFields("Video script", draft.script, "capture-video-command") { draft = draft.copy(script = it) }
                AppText(
                    "The script runs alongside the log capture. Write the recording to the path passed as --output=… " +
                        "and keep the script running until the recorder has finished.",
                    color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE,
                )
                AppText(
                    "For a more accurate automatic link, write the first frame’s UTC Unix time in milliseconds to " +
                        "INDAGIUM_VIDEO_START_TIME_FILE. Otherwise, sync uses the script launch time. " +
                        "For a live picture during capture, write MKV and flush it often " +
                        "(with ffmpeg: -flush_packets 1 -cluster_time_limit 200 -cluster_size_limit 262144).",
                    color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE,
                )
                CaptureFormLabel("Video format")
                SettingsDropdown(
                    options = CaptureVideoContainer.entries, selected = draft.container, label = { it.name },
                    onSelect = { draft = draft.copy(container = it) }, testTag = "capture-video-format",
                )
                CaptureScriptField("Stop input", draft.stopInput, { draft = draft.copy(stopInput = it) }, "capture-video-stop-input")
                AppText(
                    "On Stop, the app writes this line to the script and closes stdin. Use q for FFmpeg or leave it empty " +
                        "if your script stops when stdin closes.",
                    color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE,
                )
                CaptureScriptParameterEditor(draft.parameters, "capture-video-config") { draft = draft.copy(parameters = it) }
                if (error != null) AppText(error, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                if (exists) SettingsButton("Delete…", { deleting = true }, isDanger = true)
                SettingsButton("Cancel", onClose)
                SettingsButton("Save configuration", {
                    state.saveScriptVideoConfiguration(draft.copy(name = name))
                    onClose()
                }, ButtonVariant.Primary, enabled = error == null, modifier = Modifier.testTag("capture-video-save"))
            }
        }
    }
    if (deleting) {
        ConfirmCaptureAction("Delete video configuration?", "Remove ${initial.name} and its saved parameters from the video list?", "Delete",
            onConfirm = { state.deleteScriptVideoConfiguration(initial.id); onClose() }, onDismiss = { deleting = false })
    }
}
