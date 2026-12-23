package com.indagium.ui

import com.indagium.capture.CaptureResetAction
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.DltTarget
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.isValidTcpPort
import com.indagium.capture.missingRequiredParameter
import com.indagium.capture.validationMessage
import com.indagium.model.*

// The saved capture script, script video, script control and DLT target configurations, as AppState extensions.
// They only read and write AppState.settings; the capture runs that use them are in AppState.

private fun List<CaptureScriptParameter>.withValue(name: String, value: String): List<CaptureScriptParameter> =
    map { if (it.name == name) it.copy(value = value) else it }

internal fun AppState.selectBuiltInCapture(source: com.indagium.capture.CaptureLogSource) {
    updateSettings { it.copy(captureLogSource = source, selectedScriptCaptureId = null) }
}

internal fun AppState.saveScriptCaptureConfiguration(configuration: ScriptCaptureConfiguration) {
    if (configuration.validationMessage() != null) return
    updateSettings { current ->
        current.copy(
            selectedScriptCaptureId = configuration.id,
            scriptCaptureConfigurations = current.scriptCaptureConfigurations.upsertedById(configuration) { it.id },
        )
    }
}

internal fun AppState.updateScriptCaptureParameter(id: String, name: String, value: String) {
    updateSettings { current ->
        current.copy(scriptCaptureConfigurations = current.scriptCaptureConfigurations.map { configuration ->
            if (configuration.id != id) configuration else configuration.copy(parameters = configuration.parameters.withValue(name, value))
        })
    }
}

internal fun AppState.deleteScriptCaptureConfiguration(id: String) {
    updateSettings { current ->
        current.copy(
            selectedScriptCaptureId = current.selectedScriptCaptureId?.takeUnless { it == id },
            scriptCaptureConfigurations = current.scriptCaptureConfigurations.filterNot { it.id == id },
        )
    }
}

internal fun AppState.selectedScriptVideo(): ScriptVideoConfiguration? {
    val current = settings
    return current.scriptVideoConfigurations.firstOrNull { it.id == current.selectedScriptVideoId }
}

internal fun AppState.saveScriptVideoConfiguration(configuration: ScriptVideoConfiguration) {
    if (configuration.validationMessage() != null) return
    updateSettings { current ->
        current.copy(
            selectedScriptVideoId = configuration.id,
            scriptVideoConfigurations = current.scriptVideoConfigurations.upsertedById(configuration) { it.id },
        )
    }
}

internal fun AppState.updateScriptVideoParameter(id: String, name: String, value: String) {
    updateSettings { current ->
        current.copy(scriptVideoConfigurations = current.scriptVideoConfigurations.map { configuration ->
            if (configuration.id != id) configuration else configuration.copy(parameters = configuration.parameters.withValue(name, value))
        })
    }
}

internal fun AppState.deleteScriptVideoConfiguration(id: String) {
    updateSettings { current ->
        current.copy(
            selectedScriptVideoId = current.selectedScriptVideoId?.takeUnless { it == id },
            scriptVideoConfigurations = current.scriptVideoConfigurations.filterNot { it.id == id },
        )
    }
}

internal fun AppState.scriptVideoStartBlock(configuration: ScriptVideoConfiguration? = selectedScriptVideo()): String? =
    configuration?.let {
        it.validationMessage() ?: it.parameters.missingRequiredParameter()?.let { name -> "Enter the video parameter $name to start." }
    }

internal fun AppState.selectedScriptControl(): ScriptControlConfiguration? {
    val current = settings
    return current.scriptControlConfigurations.firstOrNull { it.id == current.selectedScriptControlId }
}

internal fun AppState.saveScriptControlConfiguration(configuration: ScriptControlConfiguration) {
    if (configuration.validationMessage() != null) return
    updateSettings { current ->
        current.copy(
            selectedScriptControlId = configuration.id,
            scriptControlConfigurations = current.scriptControlConfigurations.upsertedById(configuration) { it.id },
        )
    }
}

internal fun AppState.updateScriptControlParameter(id: String, name: String, value: String) {
    updateSettings { current ->
        current.copy(scriptControlConfigurations = current.scriptControlConfigurations.map { configuration ->
            if (configuration.id != id) configuration else configuration.copy(parameters = configuration.parameters.withValue(name, value))
        })
    }
}

internal fun AppState.deleteScriptControlConfiguration(id: String) {
    updateSettings { current ->
        current.copy(
            selectedScriptControlId = current.selectedScriptControlId?.takeUnless { it == id },
            scriptControlConfigurations = current.scriptControlConfigurations.filterNot { it.id == id },
        )
    }
}

internal fun AppState.scriptControlStartBlock(configuration: ScriptControlConfiguration? = selectedScriptControl()): String? =
    configuration?.let {
        it.validationMessage() ?: it.parameters.missingRequiredParameter()?.let { name -> "Enter the control parameter $name to start." }
    }

internal fun AppState.saveDltCaptureConnection(host: String, port: Int) {
    val cleanHost = host.trim()
    if (cleanHost.isNotEmpty() && isValidTcpPort(port)) {
        updateSettings { it.copy(dltCaptureHost = cleanHost, dltCapturePort = port) }
    }
}

/** Adds [target] to the saved DLT targets, or replaces the one with its id, and makes it the connection in use. */
internal fun AppState.saveDltTarget(target: DltTarget) {
    val clean = target.copy(name = target.name.trim(), host = target.host.trim())
    if (clean.host.isEmpty() || !isValidTcpPort(clean.port)) return
    updateSettings { current ->
        current.copy(
            dltCaptureHost = clean.host,
            dltCapturePort = clean.port,
            dltTargets = current.dltTargets.upsertedById(clean) { it.id },
        )
    }
}

/** Removes a saved target; the connection in use keeps its host and port. */
internal fun AppState.deleteDltTarget(id: String) = updateSettings { it.copy(dltTargets = it.dltTargets.filterNot { target -> target.id == id }) }

internal fun AppState.dltResetAction(host: String, port: Int, script: CaptureScript = settings.dltResetScript): CaptureResetAction? {
    if (script.path.isBlank() || host.isBlank() || !isValidTcpPort(port)) return null
    return CaptureResetAction("DLT — ${host.trim()}:$port", script, listOf(
        CaptureScriptParameter("host", host.trim()), CaptureScriptParameter("port", port.toString()),
    ))
}

internal fun AppState.scriptResetAction(configuration: ScriptCaptureConfiguration): CaptureResetAction? =
    configuration.resetScript.takeIf { it.path.isNotBlank() && configuration.parameters.missingRequiredParameter() == null }
        ?.let { CaptureResetAction(configuration.name, it, configuration.parameters) }
