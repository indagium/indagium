package com.indagium.testing.run

import com.indagium.ai.aiProviderFallbackReasoningEfforts
import com.indagium.ai.isLoopbackHost
import com.indagium.ai.validateAiProviderProfile
import com.indagium.edition.EditionLimits
import com.indagium.model.AiProviderProfile
import com.indagium.testing.device.replayEligibilityProblem
import com.indagium.testing.limits.LimitDecision
import com.indagium.testing.limits.LimitOperation
import com.indagium.testing.limits.decide
import com.indagium.testing.model.ALLOWED_RUN_REPEATS
import com.indagium.testing.model.HookItem
import com.indagium.testing.model.JudgeMode
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.MAX_CASE_TOOL_CALL_LIMIT
import com.indagium.testing.model.MIN_CASE_TOOL_CALL_LIMIT
import com.indagium.testing.model.ManualStepsOption
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.ScriptPermission
import com.indagium.testing.model.ScriptTarget
import com.indagium.testing.model.SharedStep
import com.indagium.testing.model.StepCheck
import com.indagium.testing.model.StepKind
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.TestCase
import com.indagium.testing.model.TestLibrary
import com.indagium.testing.model.TestScript
import com.indagium.testing.model.TestStep
import com.indagium.testing.model.TestSuite
import java.net.URI

private const val MAX_REPORTED_ACTION_CHARS = 80
private const val MAX_MODEL_OVERRIDE_CHARS = 200
private const val MAX_EFFORT_OVERRIDE_CHARS = 16

// Checks a RunConfig against the library, the edition limits and the AI profiles BEFORE anything starts. Every
// problem is returned as data (a list of messages, plus the limit decision when the edition refused), never thrown, so
// the UI and the MCP tool can show them all at once. Android device availability is checked by the coordinator (it needs adb).

internal data class RunValidation(
    val suite: TestSuite?,
    val plan: CasePlan,
    val errors: List<String>,
    val warnings: List<String>,
    val limit: LimitDecision.Refused?,
)

/** Whether a missing API key is a problem for [profile]: not for account agents and not for a local (loopback) endpoint. */
internal fun profileNeedsApiKey(profile: AiProviderProfile): Boolean {
    if (!profile.kind.usesApiKey) return false
    val host = runCatching { URI(profile.baseUrl.trim()).host }.getOrNull()?.trim('[', ']')?.lowercase()
    return host == null || !isLoopbackHost(host)
}

/** The problems of using [profile] as an agent (a lane or the judge), each starting with [label]. */
internal fun profileProblems(label: String, profile: AiProviderProfile, apiKey: (String) -> String): List<String> {
    val validation = validateAiProviderProfile(profile)
    return when {
        !validation.isValid -> listOf("$label: ${validation.problem!!.message}")
        profile.kind.usesHttpEndpoint && profile.model.isBlank() -> listOf("$label: choose a model for the profile '${profile.displayName}'.")
        profileNeedsApiKey(profile) && apiKey(profile.id).isBlank() ->
            listOf("$label: the profile '${profile.displayName}' needs an API key (enter it in Settings > AI > Providers).")
        else -> emptyList()
    }
}

/**
 * The problems of a model / reasoning-effort override of [profile] (a lane's or the judge's), each starting with [label]. The model
 * is only checked for shape (the provider's own catalog is not asked here); the effort is checked against what the profile's kind
 * accepts when that is a fixed set. An empty effort is always fine: it asks for the model's default.
 */
internal fun overrideProblems(label: String, profile: AiProviderProfile, model: String?, reasoningEffort: String?): List<String> {
    val problems = ArrayList<String>()
    if (model != null && (model.length > MAX_MODEL_OVERRIDE_CHARS || model.any { it.isISOControl() })) {
        problems += "$label: the model must be a single line of at most $MAX_MODEL_OVERRIDE_CHARS characters."
    }
    if (!reasoningEffort.isNullOrEmpty()) {
        val known = aiProviderFallbackReasoningEfforts(profile.kind)
        val valid = reasoningEffort.length <= MAX_EFFORT_OVERRIDE_CHARS && reasoningEffort.all { it in 'a'..'z' }
        when {
            !valid -> problems += "$label: the reasoning effort must be a short lowercase word such as medium."
            known != null && reasoningEffort !in known ->
                problems += "$label: the reasoning effort '$reasoningEffort' is not offered by ${profile.kind.label}; use one of ${known.joinToString(", ")}."
        }
    }
    return problems
}

/** What is wrong with a lane's target. */
private fun laneTargetProblems(label: String, target: LaneTarget): List<String> = when (target) {
    is LaneTarget.AndroidDevice -> if (target.serial.isBlank()) listOf("$label needs a target.") else emptyList()
    is LaneTarget.Stream -> buildList {
        if (target.name.isBlank()) add("$label needs a target with a name.")
        when (target.kind) {
            StreamTargetKind.DLT -> if (target.endpoint.isNullOrBlank()) add("$label needs a DLT endpoint (host:port).")
            StreamTargetKind.SCRIPT -> if (target.configurationId.isNullOrBlank()) add("$label needs a script capture configuration.")
        }
    }
}

private fun laneProblems(config: RunConfig, profiles: List<AiProviderProfile>, apiKey: (String) -> String): List<String> {
    val errors = ArrayList<String>()
    if (config.lanes.isEmpty()) errors += "A run needs at least one lane."
    val seenIds = HashSet<String>()
    for ((position, lane) in config.lanes.withIndex()) {
        val label = "Lane ${position + 1}"
        if (!seenIds.add(lane.id)) errors += "$label has the same id as another lane."
        errors += laneTargetProblems(label, lane.target)
        if (lane.kind == LaneKind.EXTERNAL) {
            if (lane.model != null || lane.reasoningEffort != null) {
                errors += "$label: an external lane has no AI model, so a model or reasoning effort cannot be set for it."
            }
            continue
        }
        val profile = profiles.profileOrNull(lane.profileId)
        if (profile == null) {
            errors += "$label: the AI profile '${lane.profileId}' does not exist."
        } else {
            val effective = profile.withRunOverrides(lane.model, lane.reasoningEffort)
            errors += overrideProblems(label, profile, lane.model, lane.reasoningEffort)
            errors += profileProblems(label, effective, apiKey)
        }
    }
    return errors
}

/** The judge settings: an unknown mode, a mode without a profile, and a profile that cannot be used. A profile without a mode is only a warning. */
private fun judgeProblems(config: RunConfig, profiles: List<AiProviderProfile>, apiKey: (String) -> String, warnings: MutableList<String>): List<String> {
    val mode = JudgeMode.parse(config.judgeMode)
    val profileId = config.judgeProfileId?.takeIf { it.isNotBlank() }
    return when {
        mode == null -> listOf("judgeMode must be one of ${JudgeMode.entries.joinToString(", ") { it.wire }}.")
        mode == JudgeMode.OFF -> {
            if (profileId != null) warnings += "A judge profile was chosen but the judge mode is off; no judge runs."
            if (config.judgeModel != null || config.judgeReasoningEffort != null) {
                warnings += "A judge model or reasoning effort was given but the judge mode is off; they are ignored."
            }
            emptyList()
        }
        profileId == null -> listOf("The judge mode is ${mode.wire}, so a judge profile is needed.")
        else -> profiles.profileOrNull(profileId)?.let { profile ->
            overrideProblems("Judge", profile, config.judgeModel, config.judgeReasoningEffort) +
                profileProblems("Judge", profile.withRunOverrides(config.judgeModel, config.judgeReasoningEffort), apiKey)
        } ?: listOf("The judge profile '$profileId' does not exist.")
    }
}

/** Explicit judge assertions must never be accepted as green without a configured, usable judge. */
private fun explicitJudgeSteps(suite: TestSuite, cases: List<TestCase>, library: TestLibrary, stopAfterStepId: String?): List<String> {
    val sharedIds = (suite.setup + suite.teardown + cases.flatMap { it.setup + it.teardown })
        .filterIsInstance<HookItem.Shared>().map { it.sharedStepId }.toSet()
    val sharedSteps: List<SharedStep> = library.sharedSteps.filter { it.id in sharedIds }
    return buildList {
        suite.cases.filter { candidate -> cases.any { it.id == candidate.id } }.forEach { candidate ->
            val selected = cases.first { it.id == candidate.id }
            val stopIndex = selected.steps.indexOfFirst { it.id == stopAfterStepId }
            val steps = if (stopIndex >= 0) selected.steps.take(stopIndex + 1) else selected.steps
            steps.filter { step -> step.checks.any { it is StepCheck.ScreenJudge || it is StepCheck.AskJudge } }
                .forEach { add("case '${candidate.name}', step '${it.action.take(MAX_REPORTED_ACTION_CHARS)}'") }
        }
        sharedSteps.forEach { shared ->
            shared.steps.filter { step -> step.checks.any { it is StepCheck.ScreenJudge || it is StepCheck.AskJudge } }
                .forEach { add("shared step '${shared.name}', step '${it.action.take(MAX_REPORTED_ACTION_CHARS)}'") }
        }
    }
}

/**
 * [streamTargets], when given, is what the saved settings hold now: a DLT or script lane whose script capture, video script or control
 * script is gone is refused with its name. Without it (a caller with no settings) those ids are not checked here.
 */
@Suppress("LongParameterList")
internal fun validateRun(
    config: RunConfig,
    library: TestLibrary,
    limits: EditionLimits,
    profiles: List<AiProviderProfile>,
    streamTargets: StreamTargetCatalog? = null,
    apiKey: (String) -> String,
): RunValidation {
    val errors = ArrayList<String>()
    val warnings = ArrayList<String>()
    var refusal: LimitDecision.Refused? = null
    val suite = library.suite(config.suiteId)
    if (suite == null) errors += "Suite '${config.suiteId}' was not found."
    errors += runScalarProblems(config)
    var plan = CasePlan(emptyList(), emptyList())
    if (suite != null) {
        when (val decision = decide(library, LimitOperation.RunSuite(suite.id), limits)) {
            is LimitDecision.Refused -> {
                refusal = decision
                errors += decision.message
            }
            is LimitDecision.AllowedWithWarning -> warnings += decision.warning
            LimitDecision.Allowed -> Unit
        }
        val unknown = config.caseIds.orEmpty().filter { id -> suite.cases.none { it.id == id } }
        if (unknown.isNotEmpty()) errors += "Unknown case id(s): ${unknown.joinToString(", ")}."
        plan = planCases(library, suite.id, config.caseIds, limits)
        plan.locked.forEach { (case, _) -> warnings += "Case '${case.name}' is locked by the edition limit and will not run." }
        if (refusal == null && unknown.isEmpty() && plan.cases.isEmpty()) errors += "There is no runnable case to run."
    }
    errors += laneProblems(config, profiles, apiKey)
    errors += judgeProblems(config, profiles, apiKey, warnings)
    errors += explicitJudgeCheckErrors(suite, plan, library, config)
    if (suite != null) {
        val driverSteps = driverStepsOf(suite, plan.cases, library, config.stopAfterStepId)
        errors += driverStepProblems(driverSteps, library, config.manualSteps)
        warnings += manualStepWarnings(driverSteps, config.manualSteps)
    }
    warnings += deviceSharingWarnings(config.lanes)
    warnings += streamLaneWarnings(config.lanes)
    streamLaneChecks(config, suite, plan.cases, library, streamTargets, errors, warnings)
    if (suite != null && config.stopAfterStepId != null && plan.cases.none { case -> case.steps.any { it.id == config.stopAfterStepId } }) {
        errors += "Step '${config.stopAfterStepId}' is not in any of the cases to run."
    }
    return RunValidation(suite, plan, errors, warnings, refusal)
}

private fun runScalarProblems(config: RunConfig): List<String> = buildList {
    if (config.repeat !in ALLOWED_RUN_REPEATS) add("repeat must be one of ${ALLOWED_RUN_REPEATS.joinToString(", ")}.")
    if (config.caseRetries !in 0..2) add("caseRetries must be between 0 and 2.")
    if (config.stepRetriesOverride?.let { it !in 0..com.indagium.testing.model.MAX_STEP_RETRIES } == true) {
        add("stepRetriesOverride must be between 0 and ${com.indagium.testing.model.MAX_STEP_RETRIES}.")
    }
    if (config.caseToolCallLimit !in MIN_CASE_TOOL_CALL_LIMIT..MAX_CASE_TOOL_CALL_LIMIT) {
        add("caseToolCallLimit must be between $MIN_CASE_TOOL_CALL_LIMIT and $MAX_CASE_TOOL_CALL_LIMIT.")
    }
    if (config.confirmationTimeoutMs <= 0) add("The confirmation timeout must be positive.")
}

private fun explicitJudgeCheckErrors(suite: TestSuite?, plan: CasePlan, library: TestLibrary, config: RunConfig): List<String> {
    if (suite == null || JudgeMode.parse(config.judgeMode) != JudgeMode.OFF) return emptyList()
    val assertions = explicitJudgeSteps(suite, plan.cases, library, config.stopAfterStepId)
    if (assertions.isEmpty()) return emptyList()
    return listOf(
        "The selected cases contain explicit ScreenJudge/AskJudge checks (${assertions.joinToString()}); " +
            "choose a judge mode and a usable judge profile before running.",
    )
}

// ── Manual and script steps ──────────────────────────────────────────

/** A manual or script step the run will perform, with where it is for a message. */
private class DriverStepRef(val where: String, val step: TestStep)

/** The manual and script steps of the cases to run (up to the step a re-run stops after) and of the shared steps their hooks use. */
private fun driverStepsOf(suite: TestSuite, cases: List<TestCase>, library: TestLibrary, stopAfterStepId: String?): List<DriverStepRef> {
    val sharedIds = (suite.setup + suite.teardown + cases.flatMap { it.setup + it.teardown })
        .filterIsInstance<HookItem.Shared>().map { it.sharedStepId }.toSet()
    return buildList {
        cases.forEach { case ->
            val stopIndex = case.steps.indexOfFirst { it.id == stopAfterStepId }
            val steps = if (stopIndex >= 0) case.steps.take(stopIndex + 1) else case.steps
            steps.filter { it.kind != StepKind.AGENT }
                .forEach { add(DriverStepRef("case '${case.name}', step '${it.action.take(MAX_REPORTED_ACTION_CHARS)}'", it)) }
        }
        library.sharedSteps.filter { it.id in sharedIds }.forEach { shared ->
            shared.steps.filter { it.kind != StepKind.AGENT }
                .forEach { add(DriverStepRef("shared step '${shared.name}', step '${it.action.take(MAX_REPORTED_ACTION_CHARS)}'", it)) }
        }
    }
}

/** A script a step needs must be in the library and startable from a step; a manual step's script only counts when the run uses it. */
private fun driverStepProblems(steps: List<DriverStepRef>, library: TestLibrary, option: ManualStepsOption): List<String> = steps.mapNotNull { ref ->
    if (ref.step.kind == StepKind.REPLAY) return@mapNotNull ref.step.replayEligibilityProblem()?.let { "${ref.where}: $it" }
    val call = ref.step.script
    val needsScript = ref.step.kind == StepKind.SCRIPT || (ref.step.kind == StepKind.MANUAL && option == ManualStepsOption.USE_SCRIPT_THEN_WAIT)
    val script = call?.let { library.script(it.scriptId) }
    when {
        !needsScript || call == null -> null
        script == null -> "${ref.where}: script '${call.scriptId}' is not in the library."
        script.permission == ScriptPermission.SETUP_TEARDOWN_ONLY -> "${ref.where}: script '${script.toolName}' is limited to setup and teardown hooks."
        else -> null
    }
}

private fun manualStepWarnings(steps: List<DriverStepRef>, option: ManualStepsOption): List<String> {
    val manual = steps.count { it.step.kind == StepKind.MANUAL }
    return when {
        manual == 0 -> emptyList()
        option == ManualStepsOption.SKIP -> listOf("$manual manual step(s) will be skipped in this run.")
        else -> listOf("$manual manual step(s): a lane waits for a tester at each (up to its time allowance) and fails it as not confirmed otherwise.")
    }
}

// ── DLT and script lanes ─────────────────────────────────────────────

private const val MAX_STREAM_PROBLEMS_PER_LANE = 10
private const val NOT_ON_A_STREAM_TARGET = "cannot run on a DLT or script target"

/**
 * What a DLT or script lane can never do, judged from the steps alone (not from a live device): errors for every Android-only use in the
 * cases to run, each naming the lane and the case and step; errors for a configuration that is gone ([catalog]); and the warnings about a
 * lane with no control script, no screen or a log that is a complete file.
 */
@Suppress("LongParameterList")
private fun streamLaneChecks(
    config: RunConfig,
    suite: TestSuite?,
    cases: List<TestCase>,
    library: TestLibrary,
    catalog: StreamTargetCatalog?,
    errors: MutableList<String>,
    warnings: MutableList<String>,
) {
    val streamLanes = config.lanes.withIndex().filter { it.value.target is LaneTarget.Stream }
    if (streamLanes.isEmpty()) return
    val usages = if (suite == null) emptyList() else androidOnlyUses(suite, cases, library, config)
    for ((index, lane) in streamLanes) {
        val label = "Lane ${index + 1}"
        val target = lane.target as LaneTarget.Stream
        usages.take(MAX_STREAM_PROBLEMS_PER_LANE).forEach { errors += "$label: $it" }
        if (usages.size > MAX_STREAM_PROBLEMS_PER_LANE) {
            errors += "$label: ${usages.size - MAX_STREAM_PROBLEMS_PER_LANE} more uses of Android-only features $NOT_ON_A_STREAM_TARGET."
        }
        if (catalog != null) errors += missingConfigurationProblems(label, target, catalog)
        warnings += streamCapabilityWarnings(label, target, catalog)
    }
}

/** The dialog and run validation use the same capabilities known before the control script describes itself. */
internal fun streamCapabilityWarnings(label: String, target: LaneTarget.Stream, catalog: StreamTargetCatalog?): List<String> = buildList {
    if (target.controlConfigurationId == null) addAll(uncontrolledLaneWarnings(label, target.videoConfigurationId, catalog))
    catalog?.script(target.configurationId)?.takeIf { it.completeFile }?.let {
        add(
            "$label: the log of '${it.name}' is a complete file (profile ${it.logProfileName}); its rows arrive only when the capture " +
                "ends, so log checks and wait_for_log will report ERROR unless the script writes live DLT frames.",
        )
    }
}

private fun uncontrolledLaneWarnings(label: String, videoId: String?, catalog: StreamTargetCatalog?): List<String> = buildList {
    val liveVideo = if (videoId == null) false else catalog?.hasLiveVideo(videoId)
    val reads = when (liveVideo) {
        true -> "can read the screen and the log but give no input"
        false -> "can only read the log"
        null -> "can read the log and can see the screen only with an MKV video script"
    }
    add("$label has no control script: the agent $reads; AI steps that need input will fail.")
    if (liveVideo == false) {
        add("$label has no screen. Screen checks and golden screenshots require a live MKV preview or a control script with screenshots.")
    }
}

private fun missingConfigurationProblems(label: String, target: LaneTarget.Stream, catalog: StreamTargetCatalog): List<String> = buildList {
    if (target.kind == StreamTargetKind.SCRIPT && catalog.script(target.configurationId) == null) {
        add("$label: the script capture '${target.name}' no longer exists.")
    }
    target.videoConfigurationId?.takeUnless(catalog::hasVideo)?.let { add("$label: the video script '$it' no longer exists.") }
    target.controlConfigurationId?.takeUnless(catalog::hasControl)?.let { add("$label: the control script '$it' no longer exists.") }
}

/** What of [step] (its kind, checks and script) needs an Android device, in a sentence each, each starting with [at]. */
private fun stepAndroidOnlyUses(at: String, step: TestStep, manualSteps: ManualStepsOption, adbScript: (String) -> TestScript?): List<String> {
    val uses = ArrayList<String>()
    if (step.kind == StepKind.REPLAY) uses += "$at: a replay step injects recorded Android input and $NOT_ON_A_STREAM_TARGET."
    step.checks.forEach { check ->
        when {
            check is StepCheck.DeviceState ->
                uses += "$at: the device-state check '${check.key}' reads an Android device and $NOT_ON_A_STREAM_TARGET."
            check is StepCheck.ScriptResult && adbScript(check.scriptId) != null ->
                uses += "$at: the check script '${adbScript(check.scriptId)?.toolName}' runs through adb shell and $NOT_ON_A_STREAM_TARGET."
        }
    }
    val runsScript = step.kind == StepKind.SCRIPT || (step.kind == StepKind.MANUAL && manualSteps == ManualStepsOption.USE_SCRIPT_THEN_WAIT)
    step.script?.takeIf { runsScript }?.let { call ->
        adbScript(call.scriptId)?.let { uses += "$at: the script '${it.toolName}' runs through adb shell and $NOT_ON_A_STREAM_TARGET." }
    }
    return uses
}

/** Every step, check and hook of the cases to run (and of the shared steps their hooks use) that needs an Android device, in a sentence each. */
private fun androidOnlyUses(suite: TestSuite, cases: List<TestCase>, library: TestLibrary, config: RunConfig): List<String> {
    val uses = ArrayList<String>()

    fun adbScript(scriptId: String) = library.script(scriptId)?.takeIf { it.target == ScriptTarget.ADB_SHELL }

    fun hooks(where: String, items: List<HookItem>) = items.filterIsInstance<HookItem.Script>().forEach { hook ->
        adbScript(hook.scriptId)?.let { uses += "$where: the script '${it.toolName}' runs through adb shell on an Android device and $NOT_ON_A_STREAM_TARGET." }
    }

    // A run that skips manual steps runs neither their checks nor their scripts.
    fun runs(step: TestStep) = step.kind != StepKind.MANUAL || config.manualSteps != ManualStepsOption.SKIP

    fun steps(where: (TestStep) -> String, list: List<TestStep>) = list.filter(::runs).forEach { step ->
        uses += stepAndroidOnlyUses(where(step), step, config.manualSteps, ::adbScript)
    }
    hooks("suite setup", suite.setup)
    hooks("suite teardown", suite.teardown)
    cases.forEach { case ->
        hooks("case '${case.name}' setup", case.setup)
        hooks("case '${case.name}' teardown", case.teardown)
        val stopIndex = case.steps.indexOfFirst { it.id == config.stopAfterStepId }
        val chosen = if (stopIndex >= 0) case.steps.take(stopIndex + 1) else case.steps
        steps({ "case '${case.name}', step '${it.action.take(MAX_REPORTED_ACTION_CHARS)}'" }, chosen)
    }
    val sharedIds = (suite.setup + suite.teardown + cases.flatMap { it.setup + it.teardown })
        .filterIsInstance<HookItem.Shared>().map { it.sharedStepId }.toSet()
    library.sharedSteps.filter { it.id in sharedIds }.forEach { shared ->
        steps({ "shared step '${shared.name}', step '${it.action.take(MAX_REPORTED_ACTION_CHARS)}'" }, shared.steps)
    }
    return uses
}
