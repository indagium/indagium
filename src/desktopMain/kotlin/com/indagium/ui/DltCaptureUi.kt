@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.indagium.capture.DltTarget
import com.indagium.capture.isValidTcpPort
import com.indagium.model.DANGER_RED
import java.util.UUID

@Composable
internal fun DltCaptureControls(state: AppState, onReclaimFocus: () -> Unit) {
    var host by remember(state.settings.dltCaptureHost) { mutableStateOf(state.settings.dltCaptureHost) }
    var portText by remember(state.settings.dltCapturePort) { mutableStateOf(state.settings.dltCapturePort.toString()) }
    var configureReset by remember { mutableStateOf(false) }
    val port = portText.toIntOrNull()?.takeIf(::isValidTcpPort)
    val targets = state.settings.dltTargets
    val savedTarget = targets.firstOrNull { it.isAt(host, port) }
    var editing by remember { mutableStateOf<DltTarget?>(null) }

    fun use(target: DltTarget) {
        // Set the fields too: the settings may already name this target while the fields hold something typed over it.
        host = target.host
        portText = target.port.toString()
        state.saveDltCaptureConnection(target.host, target.port)
    }
    val blocked = when {
        state.captureStartInProgress -> "Connecting…"
        state.manualCaptureTabId != null -> if (state.streamLaneHoldsCapture) STREAM_LANE_HOLDS_CAPTURE_HINT else "A capture is already running"
        state.captureResetRunning -> "Reset script is running…"
        host.isBlank() -> "Enter the DLT daemon host"
        port == null -> "Enter a TCP port from 1 to 65535"
        else -> state.scriptVideoStartBlock() ?: state.scriptControlStartBlock()
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AppText("Connect to a DLT v1 daemon over TCP. Captured logs open live and are saved as a .dlt file.", color = tc().td, maxLines = Int.MAX_VALUE)
        if (targets.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CaptureFormLabel("Saved target")
                Row(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsDropdown(
                        options = targets, selected = savedTarget ?: targets.first(), label = DltTarget::label,
                        onSelect = {
                            use(it)
                            onReclaimFocus()
                        },
                        testTag = "capture-dlt-targets", optionTag = { "capture-dlt-target-${it.id}" },
                        placeholder = if (savedTarget == null) "Choose a target" else null,
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Saved DLT target" },
                    )
                    SettingsButton("Edit…", { editing = savedTarget }, enabled = savedTarget != null,
                        modifier = Modifier.testTag("capture-dlt-edit-target"))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppText("Host", color = tc().ts, fontSize = 11.sp)
                SettingsTextField(
                    host, { host = it }, Modifier.fillMaxWidth().semantics { contentDescription = "DLT daemon host" },
                    placeholder = "Host name or IP address", testTag = "capture-dlt-host",
                )
            }
            Column(Modifier.width(88.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppText("TCP port", color = tc().ts, fontSize = 11.sp)
                SettingsTextField(
                    portText, { portText = it.filter(Char::isDigit).take(5) }, Modifier.fillMaxWidth().semantics { contentDescription = "DLT TCP port" },
                    invalid = port == null, keyboardType = KeyboardType.Number, testTag = "capture-dlt-port",
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            AppButton(
                "Save connection",
                { port?.let { state.saveDltTarget(DltTarget(UUID.randomUUID().toString(), host = host, port = it)) }; onReclaimFocus() },
                enabled = savedTarget == null && host.isNotBlank() && port != null,
                modifier = Modifier.testTag("capture-dlt-save-connection"),
            )
            AppButton("Recording limits", { state.requestedSettingsPage = SettingsPage.CaptureLimits; state.settingsOpen = true }, ButtonVariant.Ghost)
            AppButton("Capture folder", { state.requestedSettingsPage = SettingsPage.Storage; state.settingsOpen = true }, ButtonVariant.Ghost)
            SettingsButton("Configure reset…", { configureReset = true }, modifier = Modifier.testTag("capture-dlt-configure-reset"))
            CaptureGuideLink(state, "How to write a reset script…", CaptureGuidePage.LOG_SOURCES, "capture-guide-dlt", onReclaimFocus)
            if (state.settings.dltResetScript.path.isNotBlank()) CaptureResetButton(state, port?.let { state.dltResetAction(host, it) })
        }
        editing?.let { target -> DltTargetDialog(state, target, onSaved = ::use, onClose = { editing = null }) }
        if (configureReset) DltResetSettingsDialog(state) { configureReset = false }
        CaptureResetFeedback(state)
        AppButton(
            "Start capture",
            {
                port?.let { state.startDltCaptureTab(host, it) }
                onReclaimFocus()
            },
            ButtonVariant.Primary,
            enabled = blocked == null,
            modifier = Modifier.fillMaxWidth().testTag("capture-start"),
        )
        blocked?.let { AppText(it, color = tc().td, fontSize = 10.sp, maxLines = Int.MAX_VALUE, modifier = Modifier.testTag("capture-start-hint")) }
        state.streamCaptureError("dlt")?.let { AppText(it, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE) }
    }
}

/** Names, changes or deletes one saved DLT target. */
@Composable
private fun DltTargetDialog(state: AppState, initial: DltTarget, onSaved: (DltTarget) -> Unit, onClose: () -> Unit) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var host by remember(initial.id) { mutableStateOf(initial.host) }
    var portText by remember(initial.id) { mutableStateOf(initial.port.toString()) }
    var deleting by remember { mutableStateOf(false) }
    val port = portText.toIntOrNull()?.takeIf(::isValidTcpPort)
    val error = when {
        host.isBlank() -> "Enter the DLT daemon host."
        port == null -> "Enter a TCP port from 1 to 65535."
        state.settings.dltTargets.any { it.id != initial.id && it.isAt(host, port) } -> "Another saved target already uses this host and port."
        else -> null
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(420.dp).background(tc().p, CORNER_MD).border(1.dp, tc().br, CORNER_MD).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppText("Edit DLT target", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            CaptureScriptField("Name (optional)", name, { name = it }, "capture-dlt-target-name")
            CaptureScriptField("Host", host, { host = it }, "capture-dlt-target-host")
            CaptureScriptField("TCP port", portText, { portText = it.filter(Char::isDigit).take(5) }, "capture-dlt-target-port")
            error?.let { AppText(it, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                SettingsButton("Delete…", { deleting = true }, isDanger = true, modifier = Modifier.testTag("capture-dlt-target-delete"))
                SettingsButton("Cancel", onClose)
                SettingsButton("Save target", {
                    if (port != null) {
                        val changed = DltTarget(initial.id, name.trim(), host.trim(), port)
                        state.saveDltTarget(changed)
                        onSaved(changed)
                    }
                    onClose()
                }, ButtonVariant.Primary, enabled = error == null, modifier = Modifier.testTag("capture-dlt-target-save"))
            }
        }
    }
    if (deleting) {
        ConfirmCaptureAction("Delete DLT target?", "This removes ${initial.label} from the saved targets. Its recordings stay.", "Delete",
            onConfirm = { state.deleteDltTarget(initial.id); onClose() }, onDismiss = { deleting = false })
    }
}
