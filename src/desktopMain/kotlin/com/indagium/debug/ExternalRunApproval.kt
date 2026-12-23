package com.indagium.debug

import com.indagium.capture.CaptureScript
import com.indagium.model.AppSettings
import com.indagium.testing.model.EXTERNAL_LANE_PROFILE_ID
import com.indagium.testing.model.HookItem
import com.indagium.testing.model.JudgeMode
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.RESERVED_SCRIPT_TOOL_NAMES
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.STREAM_RESET_TOOL_NAME
import com.indagium.testing.model.ScriptPermission
import com.indagium.testing.model.ScriptTarget
import com.indagium.testing.model.StepCheck
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.TestCase
import com.indagium.testing.model.TestLibrary
import com.indagium.testing.model.TestScript
import com.indagium.testing.model.TestSuite
import com.indagium.testing.model.label
import com.indagium.testing.model.targetKey
import com.indagium.testing.run.ApprovedStreamScripts
import com.indagium.testing.run.rerunConfig
import com.indagium.testing.run.rerunFailedCasesConfig
import com.indagium.testing.run.streamScriptFingerprints
import com.indagium.testing.run.streamTargetCatalog
import com.indagium.testing.script.ScriptArgsResult
import com.indagium.testing.script.scriptArgsFromToolValues
import com.indagium.testing.script.validateScriptArgs
import com.indagium.ui.AppState
import com.indagium.ui.ExternalActionDetails

// What the user is shown before an EXTERNAL MCP client may start a test run or run a script of an external lane. The
// dialog names the suite, the cases, every lane with its device and every script the run may execute (with its
// command), so "Allow" is an informed yes. For a run start, a call the tool would refuse anyway has no card: no run is
// started and the tool reports the error itself, so the user is not asked about it. A lane tool call that cannot be
// described is refused without reaching the lane.

private const val MAX_SCRIPTS_SHOWN = 12
private const val MAX_SCRIPT_COMMAND_CHARS = 300
private const val MAX_CASE_NAMES_SHOWN = 12
internal const val DECLINED_RUN_MESSAGE = "The user declined to start this test run, or did not answer in time; nothing was started."
private const val DECLINED_LANE_SCRIPT_MESSAGE = "The user declined to run this script, or did not answer in time; nothing was run."
private const val DECLINED_LANE_RESET_MESSAGE = "The user declined to reset the target, or did not answer in time; nothing was run."

private fun TestScript.where(): String = if (target == ScriptTarget.ADB_SHELL) "on the device" else "on this computer"

private fun TestSuite.hookAndCheckScripts(): Map<String, MutableSet<String>> {
    val reasons = LinkedHashMap<String, MutableSet<String>>()

    fun add(scriptId: String, why: String) {
        reasons.getOrPut(scriptId) { LinkedHashSet() } += why
    }
    setup.filterIsInstance<HookItem.Script>().forEach { add(it.scriptId, "suite setup") }
    teardown.filterIsInstance<HookItem.Script>().forEach { add(it.scriptId, "suite teardown") }
    cases.forEach { case ->
        case.setup.filterIsInstance<HookItem.Script>().forEach { add(it.scriptId, "case setup") }
        case.teardown.filterIsInstance<HookItem.Script>().forEach { add(it.scriptId, "case teardown") }
        case.steps.flatMap { it.checks }.filterIsInstance<StepCheck.ScriptResult>().forEach { add(it.scriptId, "step check") }
    }
    return reasons
}

/**
 * Every script the run may execute, with its command: first the saved capture scripts the stream lanes start ([captureScripts], see
 * [streamCaptureScriptLines]), then the suite's scripts. "(none)" only when there are neither.
 */
internal fun scriptLines(library: TestLibrary, suite: TestSuite, captureScripts: List<String> = emptyList()): String {
    val fixed = suite.hookAndCheckScripts()
    val lines = ArrayList<String>(captureScripts)
    val shown = LinkedHashSet<String>()
    library.scripts.forEach { script ->
        val why = ArrayList<String>()
        when (script.permission) {
            ScriptPermission.AUTO -> why += "lane tool, runs without asking"
            ScriptPermission.ASK -> why += "lane tool, asks first"
            ScriptPermission.SETUP_TEARDOWN_ONLY -> Unit
        }
        fixed[script.id]?.let { why += it.joinToString("/") }
        if (why.isNotEmpty() && shown.add(script.id)) {
            lines += "${script.toolName} (${script.where()}; ${why.joinToString(", ")}): ${script.commandTemplate.clip(MAX_SCRIPT_COMMAND_CHARS)}"
        }
    }
    if (lines.isEmpty()) return "(none)"
    val more = lines.size - MAX_SCRIPTS_SHOWN
    val text = lines.take(MAX_SCRIPTS_SHOWN).joinToString("\n")
    return if (more > 0) "$text\n+ $more more" else text
}

/**
 * The saved capture scripts that approving a run with [targets] launches on this computer, one line each: a script target's log script,
 * the video and control scripts of each stream lane, and the reset script a lane may run (the DLT reset script or the script capture's
 * own). By their saved names only, like every run surface (see StreamTargetCatalog): never a path, interpreter or parameter value. A
 * script several lanes share is listed once; a configuration that no longer exists is left out (the run refuses that lane).
 */
internal fun streamCaptureScriptLines(settings: AppSettings, targets: List<LaneTarget>): List<String> {
    val lines = LinkedHashSet<String>()

    fun add(name: String, role: String, script: CaptureScript) {
        if (script.path.isNotBlank()) lines += "$name ($role, on this computer)"
    }
    targets.filterIsInstance<LaneTarget.Stream>().forEach { target ->
        when (target.kind) {
            StreamTargetKind.DLT -> add("DLT reset script", "target reset", settings.dltResetScript)
            StreamTargetKind.SCRIPT -> settings.scriptCaptureConfigurations.firstOrNull { it.id == target.configurationId }?.let {
                add(it.name, "log script, runs for the whole lane", it.script)
                add("${it.name} reset script", "target reset", it.resetScript)
            }
        }
        settings.scriptVideoConfigurations.firstOrNull { it.id == target.videoConfigurationId }?.let {
            add(it.name, "video script, runs for the whole lane", it.script)
        }
        settings.scriptControlConfigurations.firstOrNull { it.id == target.controlConfigurationId }?.let {
            add(it.name, "control script, runs for each input action", it.script)
        }
    }
    return lines.toList()
}

/** "model · effort" of an override pair, or an empty string when neither was given (the profile's own values then apply). */
internal fun overrideText(model: String?, reasoningEffort: String?): String =
    listOfNotNull(
        model?.trim()?.takeIf { it.isNotEmpty() },
        reasoningEffort?.let { if (it.isEmpty()) "default effort" else "$it effort" },
    ).joinToString(" · ")

internal fun judgeLine(
    appState: AppState,
    judgeProfileId: String?,
    judgeMode: String,
    judgeModel: String? = null,
    judgeReasoningEffort: String? = null,
    settings: AppSettings = appState.settings,
): String? {
    val mode = JudgeMode.parse(judgeMode) ?: return null
    if (mode == JudgeMode.OFF || judgeProfileId.isNullOrBlank()) return null
    val name = settings.aiProviderProfiles.firstOrNull { it.id == judgeProfileId }?.displayName ?: judgeProfileId
    val overrides = overrideText(judgeModel, judgeReasoningEffort).let { if (it.isEmpty()) "" else " · $it" }
    return "AI profile $name$overrides (${mode.label.lowercase()})"
}

internal fun laneLine(appState: AppState, profileId: String, serial: String, model: String? = null, reasoningEffort: String? = null): String =
    laneLine(appState, profileId, LaneTarget.AndroidDevice(serial), model, reasoningEffort)

internal fun laneLine(
    appState: AppState,
    profileId: String,
    target: LaneTarget,
    model: String? = null,
    reasoningEffort: String? = null,
    settings: AppSettings = appState.settings,
): String {
    val profileName = settings.aiProviderProfiles.firstOrNull { it.id == profileId }?.displayName ?: profileId
    val overrides = overrideText(model, reasoningEffort).let { if (it.isEmpty()) "" else " · $it" }
    val driver = if (profileId.equals(EXTERNAL_LANE_PROFILE_ID, ignoreCase = true)) "driven by you over MCP" else "AI profile $profileName$overrides"
    val where = when (target) {
        is LaneTarget.AndroidDevice -> "device ${target.serial.ifBlank { "(no device)" }}"
        is LaneTarget.Stream -> "target ${target.label()}${streamScriptsText(settings, target)}"
    }
    return "$where — $driver"
}

/** " (video script V, control script C)" of a stream lane by the saved configurations' names; "(no video script, no control script)" when it has none. */
private fun streamScriptsText(settings: AppSettings, target: LaneTarget.Stream): String {
    val video = target.videoConfigurationId?.let { id -> "video script " + (settings.scriptVideoConfigurations.firstOrNull { it.id == id }?.name ?: id) }
    val control = target.controlConfigurationId?.let { id ->
        "control script " + (settings.scriptControlConfigurations.firstOrNull { it.id == id }?.name ?: id)
    }
    return " (${video ?: "no video script"}, ${control ?: "no control script"})"
}

private class RunCardOptions(
    val repeat: Int,
    val openLaneTabs: Boolean,
    val judgeProfileId: String?,
    val judgeMode: String,
    val videoHint: Boolean?,
)

/** The options the run card shows, read as the tool reads them; null for a value it would refuse, so no run can start. */
private fun runCardOptions(arguments: Map<String, Any?>): RunCardOptions? = try {
    val args = ToolArgs(arguments)
    val evidence = arguments["evidence"]?.asObject("evidence")
    RunCardOptions(
        repeat = args.int("repeat") ?: 1,
        openLaneTabs = args.bool("openLaneTabs") ?: true,
        judgeProfileId = args.string("judgeProfileId")?.trim(),
        judgeMode = args.string("judgeMode")?.trim().orEmpty(),
        videoHint = if (evidence?.get("video") != null) evidenceFlag(evidence, "video", false) else null,
    )
} catch (_: ToolArgException) {
    null
}

internal fun describeRunSuiteCall(
    appState: AppState,
    arguments: Map<String, Any?>,
    clientName: String,
    settings: AppSettings = appState.settings,
): ExternalActionDetails? {
    val options = runCardOptions(arguments) ?: return null
    val library = appState.testLibraryManager.testLibrary
    val suite = (arguments["suiteId"] as? String)?.let(library::suite) ?: return null
    val laneItems = (arguments["lanes"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
    if (laneItems.isEmpty()) return null
    val streamTargets = streamTargetCatalog(settings, appState::logFormatProfile)
    // The same parsing the tool does, so the dialog names the target the run would drive; a lane the tool would refuse shows what was asked.
    val targets = laneItems.mapIndexed { index, item ->
        runCatching {
            @Suppress("UNCHECKED_CAST")
            parseLaneTarget("lanes[$index]", item as Map<String, Any?>, streamTargets)
        }.getOrNull() ?: LaneTarget.AndroidDevice((item["deviceSerial"] as? String).orEmpty())
    }
    val laneLines = laneItems.zip(targets) { item, target ->
        laneLine(appState, (item["profileId"] as? String).orEmpty(), target, item["model"] as? String, item["reasoningEffort"] as? String, settings)
    }
    val chosen = (arguments["caseIds"] as? List<*>)?.filterIsInstance<String>()
    val caseNames = suite.cases.filter { chosen == null || it.id in chosen }.map { it.name }
    val casesText = if (chosen == null) "All ${suite.cases.size} case(s)" else "${caseNames.size} of ${suite.cases.size} case(s)"
    val shownCases = caseNames.take(MAX_CASE_NAMES_SHOWN).joinToString(", ") + if (caseNames.size > MAX_CASE_NAMES_SHOWN) ", …" else ""
    val judge = judgeLine(
        appState, options.judgeProfileId, options.judgeMode,
        arguments["judgeModel"] as? String, arguments["judgeReasoningEffort"] as? String, settings,
    )
    val capture = runCatching { parseRunCapture(arguments["capture"], settings.captureSettings, options.videoHint) }.getOrNull()
    val recording = recordingFields(capture, targets, options.openLaneTabs)
    return ExternalActionDetails(
        title = "Start a test run?",
        summary = "$clientName wants to run the test suite \"${suite.name}\". The run drives the devices below and may run the scripts listed.",
        fields = listOfNotNull(
            "Suite" to suite.name,
            "Cases" to "$casesText: $shownCases",
            "Lanes" to laneLines.joinToString("\n"),
            "Repeat" to options.repeat.toString(),
            judge?.let { "Judge" to it },
        ) + recording + listOf(
            "Scripts that may run" to scriptLines(library, suite, streamCaptureScriptLines(settings, targets)),
        ),
        allowLabel = "Start run",
        declinedMessage = DECLINED_RUN_MESSAGE,
    )
}

/**
 * The approval card of a run-starting call ([details], null when the tool would refuse the call anyway), the capture-script
 * [fingerprints] of the settings it was built from, and the run it showed ([config], for a re-run; a new run's is read from the call).
 */
internal class RunStartCard(val details: ExternalActionDetails?, val fingerprints: Map<String, String>, val config: RunConfig? = null) {
    /**
     * What the start is bound to: the scripts and the run the card showed. With no card, no run may start at all: a call that was
     * refused while the card was prepared (a re-run with no failed case yet) must not start one that became possible meanwhile.
     */
    fun approval(): ApprovedStreamScripts = ApprovedStreamScripts(fingerprints, config, startRefused = details == null)
}

/**
 * Describes a run-starting call ([RUN_STARTING_MCP_TOOLS]) from ONE settings snapshot: the card names the scripts of the same settings
 * its fingerprints are taken from, so the run is bound to exactly what the card showed (an edit afterwards refuses the start).
 */
internal suspend fun describeRunStartCall(appState: AppState, toolName: String, arguments: Map<String, Any?>, clientName: String): RunStartCard {
    val settings = appState.settings
    val fingerprints = streamScriptFingerprints(settings)
    return when (toolName) {
        "run_test_suite" -> RunStartCard(describeRunSuiteCall(appState, arguments, clientName, settings), fingerprints)
        "rerun_test_step" -> describeRerunStepCall(appState, arguments, clientName, settings)
            .let { RunStartCard(it?.first, fingerprints, it?.second) }
        "rerun_failed_test_cases" -> describeRerunFailedCall(appState, arguments, clientName, settings)
            .let { RunStartCard(it?.first, fingerprints, it?.second) }
        else -> RunStartCard(null, fingerprints)
    }
}

/** The case, step and lane of a re-run an external client asks for, as far as the library still has them. */
private data class RerunTarget(val config: RunConfig, val suite: TestSuite, val case: TestCase, val stepNumber: Int)

private suspend fun rerunTarget(appState: AppState, arguments: Map<String, Any?>): RerunTarget? {
    val run = (arguments["runId"] as? String)?.let { appState.testRunManager.testRunCoordinator.loadRun(it) }
    val laneId = arguments["laneId"] as? String
    val caseId = arguments["caseId"] as? String
    val stepId = arguments["stepId"] as? String
    if (run == null || laneId == null || caseId == null || stepId == null) return null
    val config = rerunConfig(run, laneId, caseId, stepId).getOrNull() ?: return null
    val suite = appState.testLibraryManager.testLibrary.suite(config.suiteId) ?: return null
    val case = suite.cases.firstOrNull { it.id == caseId } ?: return null
    val stepNumber = case.steps.indexOfFirst { it.id == stepId } + 1
    return if (stepNumber == 0) null else RerunTarget(config, suite, case, stepNumber)
}

/**
 * What the user is asked before an external client may re-run a step (a new run of one case, on the lane's device), with the run it
 * starts. Null when it would be refused anyway.
 */
internal suspend fun describeRerunStepCall(
    appState: AppState,
    arguments: Map<String, Any?>,
    clientName: String,
    settings: AppSettings = appState.settings,
): Pair<ExternalActionDetails, RunConfig>? {
    val target = rerunTarget(appState, arguments) ?: return null
    val (config, suite, case) = target
    val stepNumber = target.stepNumber
    val lane = config.lanes.single()
    return ExternalActionDetails(
        title = "Run a step again?",
        summary = "$clientName wants to start a new test run of the case \"${case.name}\" in \"${suite.name}\", from its first step up to " +
            "step $stepNumber. The run drives the device below and may run the scripts listed.",
        fields = listOfNotNull(
            "Suite" to suite.name,
            "Case" to "${case.name} (steps 1–$stepNumber of ${case.steps.size})",
            "Lane" to laneLine(appState, lane.profileId ?: EXTERNAL_LANE_PROFILE_ID, lane.target, lane.model, lane.reasoningEffort, settings),
            judgeLine(appState, config.judgeProfileId, config.judgeMode, config.judgeModel, config.judgeReasoningEffort, settings)?.let { "Judge" to it },
        ) + recordingFields(config.capture, config.lanes.map { it.target }, config.openLaneTabs) + listOf(
            "Scripts that may run" to scriptLines(
                appState.testLibraryManager.testLibrary, suite, streamCaptureScriptLines(settings, config.lanes.map { it.target })
            ),
        ),
        allowLabel = "Start run",
        declinedMessage = DECLINED_RUN_MESSAGE,
    ) to config
}

/** What the user is asked before an external client may re-run a run's failed cases, with the run it starts. Null when it would be refused anyway. */
internal suspend fun describeRerunFailedCall(
    appState: AppState,
    arguments: Map<String, Any?>,
    clientName: String,
    settings: AppSettings = appState.settings,
): Pair<ExternalActionDetails, RunConfig>? {
    val runId = arguments["runId"] as? String ?: return null
    val run = appState.testRunManager.testRunCoordinator.loadRun(runId) ?: return null
    val config = rerunFailedCasesConfig(run).getOrNull() ?: return null
    val suite = appState.testLibraryManager.testLibrary.suite(config.suiteId) ?: return null
    val selected = config.caseIds.orEmpty()
    if (selected.isEmpty() || selected.any { id -> suite.cases.none { it.id == id } }) return null
    return ExternalActionDetails(
        title = "Re-run failed cases?",
        summary =
            "$clientName wants to run ${selected.size} case(s) that failed, blocked, or errored in ${suite.name}. " +
                "It drives the configured devices and may run scripts.",
        fields = listOfNotNull(
            "Cases" to suite.cases.filter { it.id in selected }.joinToString(", ") { it.name },
            "Lanes" to config.lanes.joinToString("\n") {
                laneLine(appState, it.profileId ?: EXTERNAL_LANE_PROFILE_ID, it.target, it.model, it.reasoningEffort, settings)
            },
            "Repeat" to config.repeat.toString(),
            judgeLine(appState, config.judgeProfileId, config.judgeMode, config.judgeModel, config.judgeReasoningEffort, settings)?.let { "Judge" to it },
        ) + recordingFields(config.capture, config.lanes.map { it.target }, config.openLaneTabs) + listOf(
            "Scripts that may run" to scriptLines(
                appState.testLibraryManager.testLibrary, suite, streamCaptureScriptLines(settings, config.lanes.map { it.target })
            ),
        ),
        allowLabel = "Start run",
        declinedMessage = DECLINED_RUN_MESSAGE,
    ) to config
}

/** The call's `arguments` validated against [script]'s parameters; throws [ToolArgException] with the reason the tool would refuse them for. */
private fun laneScriptArguments(script: TestScript, rawArgs: Map<String, Any?>): Map<String, String> {
    val converted = try {
        scriptArgsFromToolValues(rawArgs)
    } catch (invalid: IllegalArgumentException) {
        toolArgError(invalid.message ?: "Invalid arguments.")
    }
    return when (val checked = validateScriptArgs(script, converted)) {
        is ScriptArgsResult.Valid -> checked.values
        is ScriptArgsResult.Invalid -> toolArgError(checked.message)
    }
}

/** `test_lane_tool_call`: a script of the run or the target reset is approved per call; a built-in lane tool is not. */
@Suppress("ReturnCount") // Each refusal names its own reason.
internal fun laneToolApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val rawArgs = a.map["arguments"]?.asObject("arguments") ?: emptyMap()
    val runId = a.requiredString("runId")
    val laneId = a.requiredString("laneId")
    // The lane gateway looks the name up exactly as sent, so it is not trimmed here either.
    val tool = a.requiredString("tool")
    val run = appState.testRunManager.testRunCoordinator.run(runId) ?: return refusedCall("Run '$runId' is not running in this session.")
    val lane = run.lane(laneId) ?: return refusedCall("Run '$runId' has no lane '$laneId'.")
    // On a DLT or script lane the name is always the built-in reset; on an Android lane it can only be a script of that name.
    val stream = lane.config.target as? LaneTarget.Stream
    if (tool == STREAM_RESET_TOOL_NAME && stream != null) return laneResetApproval(stream, clientName)
    if (tool in RESERVED_SCRIPT_TOOL_NAMES) return PerCallApproval.NotNeeded
    // Only a script of the run can run a command; any other name is a built-in tool or unknown to the lane.
    val script = run.scripts.firstOrNull { it.toolName == tool } ?: return PerCallApproval.NotNeeded
    val serial = lane.config.targetKey
    val values = laneScriptArguments(script, rawArgs)
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Run a script in a test run?",
            summary = "$clientName wants to run the script \"${script.toolName}\" on the external lane of a test run. " +
                "It runs once, with exactly this command.",
            fields = listOf(
                "Script" to script.toolName,
                "Runs on" to
                    if (script.target == ScriptTarget.ADB_SHELL) {
                        "Android device $serial (inside the device, through adb shell)"
                    } else {
                        "This computer (DEVICE=$serial)"
                    },
                "Command" to script.commandTemplate.clip(MAX_COMMAND_CHARS),
                "Arguments" to argumentLines(values),
            ),
            allowLabel = "Run once",
            declinedMessage = DECLINED_LANE_SCRIPT_MESSAGE,
        ),
    )
}

/** `reset_target` on an external lane of a DLT or script target: it may restart the target, so it is approved per call like an ASK script. */
private fun laneResetApproval(target: LaneTarget.Stream, clientName: String): PerCallApproval = PerCallApproval.Ask(
    ExternalActionDetails(
        title = "Reset a test target?",
        summary = "$clientName wants to run the reset script of the target of an external test lane. It runs once and may restart or reboot the target; " +
            "the lane's recording keeps running.",
        fields = listOf(
            "Target" to target.label(),
            "Runs on" to "This computer (the reset script configured for the capture)",
        ),
        allowLabel = "Reset once",
        declinedMessage = DECLINED_LANE_RESET_MESSAGE,
    ),
)
