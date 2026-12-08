package com.indagium.testing.run

import com.indagium.capture.StreamCaptureKind
import com.indagium.model.AppSettings
import com.indagium.model.LogFormatProfile
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.device.streamLaneLogKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import java.security.MessageDigest

// The DLT and script capture configurations a test lane may drive, as the run surfaces (the run dialog, the MCP tools, validation) see
// them: ids and names only, never a script path, interpreter or parameter value. A snapshot of the settings, built by
// [streamTargetCatalog]; the lane itself resolves the real configuration again when it opens.

/** One saved script capture configuration: its [id], [name] and the log profile it records with. */
internal data class ScriptTargetEntry(
    val id: String,
    val name: String,
    val logProfileId: String,
    /** The profile's display name, or its id when the profile is gone. */
    val logProfileName: String,
    /** True when the log is a complete file (a DLT or metadata JSON profile): its rows arrive when the capture ends. */
    val completeFile: Boolean,
)

/** A saved video or control script configuration. */
internal data class NamedConfiguration(val id: String, val name: String)

internal class StreamTargetCatalog(
    /** The saved DLT endpoint as `host:port`, or null when none is set. */
    val dltEndpoint: String?,
    val scripts: List<ScriptTargetEntry>,
    val videos: List<NamedConfiguration>,
    val controls: List<NamedConfiguration>,
    /** The capture launcher's current video and control choices: what a newly picked target starts with. */
    val defaultVideoId: String? = null,
    val defaultControlId: String? = null,
    /**
     * A digest of what each capture script runs ([streamScriptFingerprints]): a run keeps the ones it started with, and a lane that opens
     * later refuses a script changed since. Never shown anywhere.
     */
    val scriptFingerprints: Map<String, String> = emptyMap(),
) {
    fun script(id: String?): ScriptTargetEntry? = scripts.firstOrNull { it.id == id }

    fun hasVideo(id: String): Boolean = videos.any { it.id == id }

    fun hasControl(id: String): Boolean = controls.any { it.id == id }

    /** The DLT target of [endpoint] (`host:port`). Its name is "DLT <endpoint>"; ids only for the scripts. */
    fun dltTarget(endpoint: String, video: String? = defaultVideoId, control: String? = defaultControlId): LaneTarget.Stream =
        LaneTarget.Stream(StreamTargetKind.DLT, null, "DLT $endpoint", endpoint, video?.takeIf(::hasVideo), control?.takeIf(::hasControl))

    /** The target of the saved script capture [id] with the given scripts, or null when no such configuration exists. */
    fun scriptTarget(id: String, video: String? = defaultVideoId, control: String? = defaultControlId): LaneTarget.Stream? =
        script(id)?.let {
            LaneTarget.Stream(StreamTargetKind.SCRIPT, it.id, it.name, null, video?.takeIf(::hasVideo), control?.takeIf(::hasControl))
        }

    /** The DLT target the saved endpoint names, with the launcher's current scripts, or null without a saved endpoint. */
    fun savedDltTarget(): LaneTarget.Stream? = dltEndpoint?.let { dltTarget(it) }

    /** Every target the catalog offers, DLT first, each with the launcher's current video and control choices. */
    fun targets(): List<LaneTarget.Stream> = listOfNotNull(savedDltTarget()) + scripts.mapNotNull { scriptTarget(it.id) }

    /** Whether [target] still exists: a script capture needs its configuration; a DLT endpoint is whatever was frozen. */
    fun contains(target: LaneTarget.Stream): Boolean = when (target.kind) {
        StreamTargetKind.DLT -> !target.endpoint.isNullOrBlank()
        StreamTargetKind.SCRIPT -> script(target.configurationId) != null
    }
}

/** The catalog of [settings]. [logProfile] resolves a log profile id (the app's built-in and imported profiles). */
internal fun streamTargetCatalog(settings: AppSettings, logProfile: (String) -> LogFormatProfile?): StreamTargetCatalog {
    val host = settings.dltCaptureHost.trim()
    val port = settings.dltCapturePort
    val endpoint = if (host.isEmpty() || port !in 1..MAX_PORT) null else "$host:$port"
    val scripts = settings.scriptCaptureConfigurations.map { configuration ->
        val profile = logProfile(configuration.logProfileId)
        ScriptTargetEntry(
            id = configuration.id,
            name = configuration.name.ifBlank { configuration.id },
            logProfileId = configuration.logProfileId,
            logProfileName = profile?.name ?: configuration.logProfileId,
            completeFile = profile != null && streamLaneLogKind(StreamCaptureKind.SCRIPT, profile) == StreamLaneLogKind.CompleteFile,
        )
    }
    return StreamTargetCatalog(
        dltEndpoint = endpoint,
        scripts = scripts,
        videos = settings.scriptVideoConfigurations.map { NamedConfiguration(it.id, it.name.ifBlank { it.id }) },
        controls = settings.scriptControlConfigurations.map { NamedConfiguration(it.id, it.name.ifBlank { it.id }) },
        defaultVideoId = settings.selectedScriptVideoId,
        defaultControlId = settings.selectedScriptControlId,
        scriptFingerprints = streamScriptFingerprints(settings),
    )
}

/** The fingerprint key of the DLT target reset script (shared by every DLT target). */
internal const val DLT_RESET_FINGERPRINT_KEY = "dlt-reset"

internal fun scriptCaptureFingerprintKey(id: String) = "script:$id"

internal fun videoScriptFingerprintKey(id: String) = "video:$id"

internal fun controlScriptFingerprintKey(id: String) = "control:$id"

/**
 * A SHA-256 digest of everything each saved capture script runs with: its script and interpreter, parameters, reset script, profile,
 * container, timeout (all but its name, which runs nothing). Keyed by [scriptCaptureFingerprintKey], [videoScriptFingerprintKey],
 * [controlScriptFingerprintKey] and [DLT_RESET_FINGERPRINT_KEY]. A run binds to the digests it started with, so a lane that opens later
 * never launches a command edited after the run was approved.
 */
internal fun streamScriptFingerprints(settings: AppSettings): Map<String, String> = buildMap {
    put(DLT_RESET_FINGERPRINT_KEY, fingerprint(settings.dltResetScript.toString()))
    settings.scriptCaptureConfigurations.forEach { put(scriptCaptureFingerprintKey(it.id), fingerprint(it.copy(name = "").toString())) }
    settings.scriptVideoConfigurations.forEach { put(videoScriptFingerprintKey(it.id), fingerprint(it.copy(name = "").toString())) }
    settings.scriptControlConfigurations.forEach { put(controlScriptFingerprintKey(it.id), fingerprint(it.copy(name = "").toString())) }
}

private fun fingerprint(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

private const val MAX_PORT = 65_535
