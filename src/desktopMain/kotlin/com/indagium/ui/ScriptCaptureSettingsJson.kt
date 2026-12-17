package com.indagium.ui

import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.DEFAULT_DLT_TCP_PORT
import com.indagium.capture.DEFAULT_SCRIPT_CONTROL_TIMEOUT_SECONDS
import com.indagium.capture.DltTarget
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.isValidTcpPort
import com.indagium.model.AppSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** The capture keys of AppSettings.settingsJson(): recording settings, the source choice, the DLT connections and the scripts. */
internal fun JsonObjectBuilder.putCaptureSettings(settings: AppSettings) {
    put("capture", Json.parseToJsonElement(com.indagium.capture.captureSettingsToJson(settings.captureSettings)))
    put("captureLogSource", settings.captureLogSource.name)
    put("dltCaptureHost", settings.dltCaptureHost)
    put("dltCapturePort", settings.dltCapturePort)
    put("dltTargets", settings.dltTargets.toDltTargetsJson())
    settings.selectedScriptCaptureId?.let { put("selectedScriptCaptureId", it) }
    put("scriptCaptureConfigurations", settings.scriptCaptureConfigurations.toCaptureJson())
    put("dltResetScript", settings.dltResetScript.toCaptureJson())
    settings.selectedScriptVideoId?.let { put("selectedScriptVideoId", it) }
    put("scriptVideoConfigurations", settings.scriptVideoConfigurations.toVideoCaptureJson())
    settings.selectedScriptControlId?.let { put("selectedScriptControlId", it) }
    put("scriptControlConfigurations", settings.scriptControlConfigurations.toControlCaptureJson())
}

private fun List<DltTarget>.toDltTargetsJson(): JsonArray = buildJsonArray {
    for (target in this@toDltTargetsJson) add(buildJsonObject {
        put("id", target.id)
        put("name", target.name)
        put("host", target.host)
        put("port", target.port)
    })
}

/**
 * The saved DLT targets. Settings from before the list existed keep their one saved connection as its first entry, unless it is the default
 * localhost:3490; localhost on another port (an `adb forward`) is kept.
 */
internal fun JsonObject.dltTargetsFromJson(savedHost: String, savedPort: Int): List<DltTarget> {
    val isDefault = savedHost.equals(DEFAULT_DLT_HOST, ignoreCase = true) && savedPort == DEFAULT_DLT_TCP_PORT
    val saved = this["dltTargets"] as? JsonArray
        ?: return if (isDefault) emptyList() else listOf(DltTarget("saved", host = savedHost, port = savedPort))
    return saved.mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = obj.text("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val host = obj.text("host").trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val port = (obj["port"] as? JsonPrimitive)?.intOrNull?.takeIf(::isValidTcpPort) ?: return@mapNotNull null
        DltTarget(id, obj.text("name"), host, port)
    }.distinctBy(DltTarget::id)
}

private const val DEFAULT_DLT_HOST = "localhost"

internal fun CaptureScript.toCaptureJson(): JsonObject = buildJsonObject {
    put("path", path)
    put("interpreter", interpreter)
}

internal fun JsonElement?.captureScriptFromJson(): CaptureScript {
    val obj = this as? JsonObject ?: return CaptureScript()
    return CaptureScript(obj.text("path"), obj.text("interpreter"))
}

internal fun List<ScriptCaptureConfiguration>.toCaptureJson(): JsonArray = buildJsonArray {
    for (config in this@toCaptureJson) add(buildJsonObject {
        put("id", config.id)
        put("name", config.name)
        put("script", config.script.toCaptureJson())
        put("logProfileId", config.logProfileId)
        put("resetScript", config.resetScript.toCaptureJson())
        put("parameters", config.parameters.toParametersJson())
    })
}

internal fun JsonElement?.scriptCaptureConfigurationsFromJson(): List<ScriptCaptureConfiguration> =
    (this as? JsonArray).orEmpty().mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = obj.text("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        ScriptCaptureConfiguration(
            id = id,
            name = obj.text("name"),
            script = obj["script"].captureScriptFromJson(),
            logProfileId = obj.text("logProfileId").ifBlank { "android-logcat" },
            parameters = obj["parameters"].captureParametersFromJson(),
            resetScript = obj["resetScript"].captureScriptFromJson(),
        )
    }.distinctBy(ScriptCaptureConfiguration::id)

internal fun List<ScriptVideoConfiguration>.toVideoCaptureJson(): JsonArray = buildJsonArray {
    for (config in this@toVideoCaptureJson) add(buildJsonObject {
        put("id", config.id)
        put("name", config.name)
        put("script", config.script.toCaptureJson())
        put("parameters", config.parameters.toParametersJson())
        put("container", config.container.name)
        put("stopInput", config.stopInput)
    })
}

internal fun JsonElement?.scriptVideoConfigurationsFromJson(): List<ScriptVideoConfiguration> =
    (this as? JsonArray).orEmpty().mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = obj.text("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        ScriptVideoConfiguration(
            id = id,
            name = obj.text("name"),
            script = obj["script"].captureScriptFromJson(),
            parameters = obj["parameters"].captureParametersFromJson(),
            container = CaptureVideoContainer.entries.firstOrNull { it.name == obj.text("container") } ?: CaptureVideoContainer.MKV,
            stopInput = (obj["stopInput"] as? JsonPrimitive)?.contentOrNull ?: "q",
        )
    }.distinctBy(ScriptVideoConfiguration::id)

internal fun List<ScriptControlConfiguration>.toControlCaptureJson(): JsonArray = buildJsonArray {
    for (config in this@toControlCaptureJson) add(buildJsonObject {
        put("id", config.id)
        put("name", config.name)
        put("script", config.script.toCaptureJson())
        put("parameters", config.parameters.toParametersJson())
        put("timeoutSeconds", config.timeoutSeconds)
    })
}

internal fun JsonElement?.scriptControlConfigurationsFromJson(): List<ScriptControlConfiguration> =
    (this as? JsonArray).orEmpty().mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = obj.text("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        ScriptControlConfiguration(
            id = id,
            name = obj.text("name"),
            script = obj["script"].captureScriptFromJson(),
            parameters = obj["parameters"].captureParametersFromJson(),
            timeoutSeconds = (obj["timeoutSeconds"] as? JsonPrimitive)?.intOrNull ?: DEFAULT_SCRIPT_CONTROL_TIMEOUT_SECONDS,
        )
    }.distinctBy(ScriptControlConfiguration::id)

private fun List<CaptureScriptParameter>.toParametersJson(): JsonArray = buildJsonArray {
    for (parameter in this@toParametersJson) add(buildJsonObject {
        put("name", parameter.name)
        put("value", parameter.value)
        put("required", parameter.required)
    })
}

private fun JsonElement?.captureParametersFromJson(): List<CaptureScriptParameter> =
    (this as? JsonArray).orEmpty().mapNotNull { item ->
        val parameter = item as? JsonObject ?: return@mapNotNull null
        CaptureScriptParameter(
            parameter.text("name"), parameter.text("value"),
            (parameter["required"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }

private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
