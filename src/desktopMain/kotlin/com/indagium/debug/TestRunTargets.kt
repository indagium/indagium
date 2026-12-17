package com.indagium.debug

import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.run.StreamTargetCatalog

// What a test lane may drive, for the MCP tools: `run_test_suite` lanes name an Android `deviceSerial` or a DLT or script `target`, and
// `list_test_targets` lists the choices and live screen support. A script capture configuration's path, command and parameter values never
// leave the settings.

private const val MAX_TCP_PORT = 65_535L
private const val LANE_TARGET_HINT = "see list_test_targets"

/**
 * The lane's target from its `run_test_suite` entry [item] ([where] names it in messages: "lanes[1]"): `deviceSerial` for an Android
 * device or `target` for a DLT or script capture, exactly one of them. A DLT target is `{kind: "dlt", host, port}`; a script target is
 * `{kind: "script", configurationId}`; both take optional `videoConfigurationId` and `controlConfigurationId`. Every id is checked against
 * [catalog] (the saved configurations), and the target's name is filled from it. Throws [ToolArgException] with a sentence for the caller.
 */
internal fun parseLaneTarget(where: String, item: Map<String, Any?>, catalog: StreamTargetCatalog): LaneTarget {
    val serial = (item["deviceSerial"] as? String)?.trim().orEmpty()
    val rawTarget = item["target"]
    if (rawTarget != null && serial.isNotEmpty()) toolArgError("$where: give either deviceSerial or target, not both.")
    if (rawTarget == null) {
        if (serial.isEmpty()) toolArgError("$where: give deviceSerial (an Android device) or target (a DLT or script capture; $LANE_TARGET_HINT).")
        return LaneTarget.AndroidDevice(serial)
    }
    val fields = rawTarget as? Map<*, *> ?: toolArgError("$where.target has the wrong type.")
    val target = fields.entries.associate { (key, value) -> key.toString() to value }
    val label = "$where.target"
    requireFieldTypes(
        target, label,
        strings = setOf("kind", "host", "configurationId", "videoConfigurationId", "controlConfigurationId"),
        numbers = setOf("port"),
    )
    val kind = (target["kind"] as? String)?.trim()?.lowercase()?.let(StreamTargetKind::fromWire)
        ?: toolArgError("$label.kind must be one of ${StreamTargetKind.entries.joinToString(", ") { it.wire }}.")
    val video = optionalId(target, "videoConfigurationId")?.also {
        if (!catalog.hasVideo(it)) toolArgError("$label.videoConfigurationId '$it' is not a saved video script ($LANE_TARGET_HINT).")
    }
    val control = optionalId(target, "controlConfigurationId")?.also {
        if (!catalog.hasControl(it)) toolArgError("$label.controlConfigurationId '$it' is not a saved control script ($LANE_TARGET_HINT).")
    }
    return when (kind) {
        StreamTargetKind.DLT -> dltTarget(label, target, catalog, video, control)
        StreamTargetKind.SCRIPT -> scriptTarget(label, target, catalog, video, control)
    }
}

private fun optionalId(target: Map<String, Any?>, key: String): String? = (target[key] as? String)?.trim()?.takeIf { it.isNotEmpty() }

private fun dltTarget(label: String, target: Map<String, Any?>, catalog: StreamTargetCatalog, video: String?, control: String?): LaneTarget.Stream {
    if (optionalId(target, "configurationId") != null) toolArgError("$label.configurationId applies to a script target; a DLT target takes host and port.")
    val host = (target["host"] as? String)?.trim().orEmpty()
    if (host.isEmpty()) toolArgError("$label.host is required for a DLT target.")
    if (host.any { it.isWhitespace() || it.isISOControl() }) toolArgError("$label.host must not contain spaces or control characters.")
    val port = (target["port"] as? Number)?.toLong() ?: toolArgError("$label.port is required for a DLT target.")
    if (port !in 1L..MAX_TCP_PORT) toolArgError("$label.port must be between 1 and $MAX_TCP_PORT.")
    return catalog.dltTarget("$host:$port", video, control)
}

private fun scriptTarget(label: String, target: Map<String, Any?>, catalog: StreamTargetCatalog, video: String?, control: String?): LaneTarget.Stream {
    if (target["host"] != null || target["port"] != null) toolArgError("$label.host and $label.port apply to a DLT target only.")
    val id = optionalId(target, "configurationId") ?: toolArgError("$label.configurationId is required for a script target ($LANE_TARGET_HINT).")
    return catalog.scriptTarget(id, video, control)
        ?: toolArgError("$label.configurationId '$id' is not a saved script capture configuration ($LANE_TARGET_HINT).")
}

/**
 * `list_test_targets`: the DLT connection in use (`dlt`), every saved DLT target (`dltTargets`) and the saved
 * script capture, video and control configurations ([catalog]), as ids and names. The
 * connected Android [devices] come from the caller (adb is asked off the request thread there).
 */
internal fun listTestTargetsMap(catalog: StreamTargetCatalog, devices: List<Map<String, Any?>>): Map<String, Any?> = mapOf(
    "devices" to devices,
    "dlt" to catalog.dltEndpoint?.let { endpoint ->
        mapOf("host" to endpoint.substringBeforeLast(':'), "port" to endpoint.substringAfterLast(':').toInt())
    },
    "dltTargets" to catalog.dltTargets.map { mapOf("name" to it.name, "host" to it.host, "port" to it.port) },
    "scripts" to catalog.scripts.map { mapOf("configurationId" to it.id, "name" to it.name, "logProfile" to it.logProfileName) },
    "videos" to catalog.videos.map { mapOf("id" to it.id, "name" to it.name, "liveScreen" to it.liveScreen) },
    "controls" to catalog.controls.map { mapOf("id" to it.id, "name" to it.name) },
)
