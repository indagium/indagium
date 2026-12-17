package com.indagium.testing.run

import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.DltTarget
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamCaptureKind
import com.indagium.model.AppSettings
import com.indagium.model.LogFormatProfile
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.device.streamLaneLogKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.key
import com.indagium.testing.model.label
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// The DLT and script capture configurations a test lane may drive, as the run surfaces (the run dialog, the MCP tools, validation) see
// them: ids, names and formats, never a script path, interpreter or parameter value. A snapshot of the settings, built by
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
internal data class NamedConfiguration(val id: String, val name: String, val videoContainer: CaptureVideoContainer? = null) {
    val liveScreen: Boolean get() = videoContainer == CaptureVideoContainer.MKV
}

internal class StreamTargetCatalog(
    /** The DLT connection in use as `host:port`, or null when none is set. */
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
    /** Every saved DLT target. [dltEndpoint], the connection in use, may be one of them. */
    val dltTargets: List<DltTarget> = emptyList(),
) {
    fun script(id: String?): ScriptTargetEntry? = scripts.firstOrNull { it.id == id }

    fun hasVideo(id: String): Boolean = videos.any { it.id == id }

    fun hasLiveVideo(id: String): Boolean = videos.any { it.id == id && it.liveScreen }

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

    /** Every target the catalog offers: the DLT connection in use, the other saved ones, then the scripts, each with the launcher's scripts. */
    fun targets(): List<LaneTarget.Stream> =
        (listOfNotNull(savedDltTarget()) + dltTargets.map { dltTarget(it.endpoint) }).distinctBy { it.key() } +
            scripts.mapNotNull { scriptTarget(it.id) }

    /** [LaneTarget.label], with the name the user gave a saved DLT target. */
    fun targetLabel(target: LaneTarget.Stream): String {
        val saved = dltTargets.firstOrNull { it.name.isNotBlank() && dltTarget(it.endpoint).key() == target.key() }
        return if (saved == null) target.label() else "DLT · ${saved.label}"
    }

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
        videos = settings.scriptVideoConfigurations.map { NamedConfiguration(it.id, it.name.ifBlank { it.id }, it.container) },
        controls = settings.scriptControlConfigurations.map { NamedConfiguration(it.id, it.name.ifBlank { it.id }) },
        defaultVideoId = settings.selectedScriptVideoId,
        defaultControlId = settings.selectedScriptControlId,
        scriptFingerprints = streamScriptFingerprints(settings),
        dltTargets = settings.dltTargets,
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
    put(DLT_RESET_FINGERPRINT_KEY, fingerprint(scriptFields(settings.dltResetScript)))
    settings.scriptCaptureConfigurations.forEach { put(scriptCaptureFingerprintKey(it.id), fingerprint(captureFields(it))) }
    settings.scriptVideoConfigurations.forEach { put(videoScriptFingerprintKey(it.id), fingerprint(videoFields(it))) }
    settings.scriptControlConfigurations.forEach { put(controlScriptFingerprintKey(it.id), fingerprint(controlFields(it))) }
}

private fun captureFields(configuration: ScriptCaptureConfiguration): List<Any?> =
    listOf(configuration.id, configuration.logProfileId) + scriptFields(configuration.script) + parameterFields(configuration.parameters) +
        scriptFields(configuration.resetScript)

private fun videoFields(configuration: ScriptVideoConfiguration): List<Any?> =
    listOf(configuration.id, configuration.container.name, configuration.stopInput) + scriptFields(configuration.script) +
        parameterFields(configuration.parameters)

private fun controlFields(configuration: ScriptControlConfiguration): List<Any?> =
    listOf(configuration.id, configuration.timeoutSeconds) + scriptFields(configuration.script) + parameterFields(configuration.parameters)

private fun scriptFields(script: CaptureScript): List<Any?> = listOf(script.path, script.interpreter)

/** The parameter list, counted first: no two different lists give the same fields. */
private fun parameterFields(parameters: List<CaptureScriptParameter>): List<Any?> =
    listOf(parameters.size) + parameters.flatMap { listOf(it.name, it.value, it.required) }

/** The [streamScriptFingerprints] keys of every saved script a lane on [target] may launch: its capture (or the DLT reset), video and control scripts. */
internal fun streamLaneScriptKeys(target: LaneTarget.Stream): List<String> = buildList {
    when (target.kind) {
        StreamTargetKind.DLT -> add(DLT_RESET_FINGERPRINT_KEY)
        StreamTargetKind.SCRIPT -> target.configurationId?.let { add(scriptCaptureFingerprintKey(it)) }
    }
    target.videoConfigurationId?.let { add(videoScriptFingerprintKey(it)) }
    target.controlConfigurationId?.let { add(controlScriptFingerprintKey(it)) }
}

/**
 * What the user was shown on the approval card of a run start (an external MCP client's run_test_suite, rerun_test_step or
 * rerun_failed_test_cases): the capture-script [fingerprints] of the settings the card was built from and, for a re-run, the run it
 * showed ([config]). [TestRunCoordinator.start] reads it from the coroutine context and refuses a run whose lanes would launch a script
 * changed since, a run other than [config], and any run at all when [startRefused] (no card was shown, because the call would have been
 * refused then), so nothing starts that the card did not show.
 */
internal class ApprovedStreamScripts(
    val fingerprints: Map<String, String>,
    val config: RunConfig? = null,
    val startRefused: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ApprovedStreamScripts>

    /** Why [started] may not start under this approval, or null when the card showed it. Lane ids are new on every re-run, so they are not compared. */
    fun refusal(started: RunConfig): String? = when {
        startRefused -> RUN_NOT_SHOWN_FOR_APPROVAL
        config != null && config.withoutLaneIds() != started.withoutLaneIds() -> RUN_CHANGED_SINCE_APPROVAL
        else -> null
    }
}

private fun RunConfig.withoutLaneIds(): RunConfig = copy(lanes = lanes.map { it.copy(id = "") })

internal const val RUN_NOT_SHOWN_FOR_APPROVAL =
    "This run could not be started when the approval was prepared, so it was never shown for approval and nothing was started. Ask again."
internal const val RUN_CHANGED_SINCE_APPROVAL =
    "The run changed while the approval was waiting (for example, more cases failed), so nothing was started. Ask again to see the new run."

/** Why a run on [targets] may not start with the scripts [current] holds when [approved] were shown, or null when every one is unchanged. */
internal fun changedSinceApproval(targets: List<LaneTarget>, approved: Map<String, String>, current: Map<String, String>): String? {
    val changed = targets.filterIsInstance<LaneTarget.Stream>().any { target ->
        streamLaneScriptKeys(target).any { key -> approved[key] == null || approved[key] != current[key] }
    }
    return if (changed) STREAM_SCRIPTS_CHANGED_SINCE_APPROVAL else null
}

internal const val STREAM_SCRIPTS_CHANGED_SINCE_APPROVAL =
    "A capture script this run uses was changed while the approval was waiting, so nothing was started. Ask again to see the changed script."

/**
 * The digest of [fields], each written with its length first (`<length>:<text>;`, null as `-;`): text inside a value can never pass for a
 * field boundary, so two different configurations never share a fingerprint (a data class's `toString` could: a value holding
 * `", value="` reads as two parameters).
 */
private fun fingerprint(fields: List<Any?>): String {
    val text = buildString {
        fields.forEach { field ->
            val value = field?.toString()
            if (value == null) append("-;") else append(value.length).append(':').append(value).append(';')
        }
    }
    return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

private const val MAX_PORT = 65_535
