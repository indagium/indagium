@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.indagium.ui

import androidx.compose.foundation.background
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.capture.isValidTcpPort
import com.indagium.model.LogTab
import com.indagium.update.revealInFileManager
import java.io.File

@Composable
internal fun DltCaptureControls(state: AppState, onReclaimFocus: () -> Unit) {
    var host by remember(state.settings.dltCaptureHost) { mutableStateOf(state.settings.dltCaptureHost) }
    var portText by remember(state.settings.dltCapturePort) { mutableStateOf(state.settings.dltCapturePort.toString()) }
    var configureReset by remember { mutableStateOf(false) }
    val port = portText.toIntOrNull()?.takeIf(::isValidTcpPort)
    val connectionChanged = host.trim() != state.settings.dltCaptureHost || port != state.settings.dltCapturePort
    val blocked = when {
        state.captureStartInProgress -> "Connecting…"
        state.manualCaptureTabId != null -> "A capture is already running"
        state.captureResetRunning -> "Reset script is running…"
        host.isBlank() -> "Enter the DLT daemon host"
        port == null -> "Enter a TCP port from 1 to 65535"
        else -> state.scriptVideoStartBlock()
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AppText("Connect to a DLT v1 daemon over TCP. Captured logs open live and are saved as a .dlt file.", color = tc().td, maxLines = Int.MAX_VALUE)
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
                { port?.let { state.saveDltCaptureConnection(host, it) }; onReclaimFocus() },
                enabled = connectionChanged && host.isNotBlank() && port != null,
                modifier = Modifier.testTag("capture-dlt-save-connection"),
            )
            AppButton("Recording limits", { state.requestedSettingsPage = SettingsPage.CaptureLimits; state.settingsOpen = true }, ButtonVariant.Ghost)
            AppButton("Capture folder", { state.requestedSettingsPage = SettingsPage.Storage; state.settingsOpen = true }, ButtonVariant.Ghost)
            SettingsButton("Configure reset…", { configureReset = true }, modifier = Modifier.testTag("capture-dlt-configure-reset"))
            if (state.settings.dltResetScript.path.isNotBlank()) CaptureResetButton(state, port?.let { state.dltResetAction(host, it) })
        }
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

@Composable
internal fun StreamCaptureStrip(state: AppState, tab: LogTab, onReturnFocus: () -> Unit) {
    val status = tab.streamCaptureStatus ?: return
    Column(Modifier.fillMaxWidth().background(tc().p).padding(horizontal = 10.dp, vertical = 5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            AppText(status, modifier = Modifier.weight(1f), color = tc().ts, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
            if (tab.tailing) {
                state.activeCaptureResetAction(tab.id)?.let { CaptureResetButton(state, it) }
                AppButton("Stop", {
                    state.stopStreamCaptureTab(tab.id)
                    onReturnFocus()
                }, modifier = Modifier.testTag("capture-stream-stop"))
            } else {
                tab.sourcePath?.let { path -> AppButton("Show file", { revealInFileManager(File(path)) }) }
            }
        }
        CaptureResetFeedback(state)
    }
}
