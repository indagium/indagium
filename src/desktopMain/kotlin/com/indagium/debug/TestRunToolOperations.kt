package com.indagium.debug

import com.indagium.model.AiUsageStats
import com.indagium.testing.model.CaseAttemptRecord
import com.indagium.testing.model.DEFAULT_CASE_TOOL_CALL_LIMIT
import com.indagium.testing.model.EXTERNAL_LANE_PROFILE_ID
import com.indagium.testing.model.EvidenceFlags
import com.indagium.testing.model.JudgeInconclusivePolicy
import com.indagium.testing.model.JudgeMode
import com.indagium.testing.model.JudgeTiming
import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.LaneResult
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.MAX_STEP_RETRIES
import com.indagium.testing.model.ManualStepsOption
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.StepAttemptRecord
import com.indagium.testing.model.StepResult
import com.indagium.testing.model.TestRun
import com.indagium.testing.model.agentJudgeDisagrees
import com.indagium.testing.model.aiUsage
import com.indagium.testing.model.label
import com.indagium.testing.model.summary
import com.indagium.testing.run.ManualDecision
import com.indagium.testing.run.ManualResolveResult
import com.indagium.testing.run.PauseDecision
import com.indagium.testing.run.StartRunResult
import com.indagium.testing.run.TestRunReportFormat
import com.indagium.testing.run.availableRunArtifactPaths
import com.indagium.testing.run.compareTestRuns
import com.indagium.testing.run.streamTargetCatalog
import com.indagium.testing.run.toMarkdown
import com.indagium.testing.store.runToJson
import com.indagium.ui.AppState
import com.indagium.ui.ReportActionResult
import com.indagium.ui.applyStepFix
import com.indagium.ui.exportTestRunReport
import com.indagium.ui.markAgentError
import com.indagium.ui.rerunFailedCases
import com.indagium.ui.rerunStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Handlers of the AI test-RUN tools (catalogue: TestRunToolCatalog.kt), merged into IndagiumToolOperations like the
// authoring tools. Every handler returns a plain Map; every expected failure is DATA, `{ "error": message }`, never an
// exception. Everything that waits on the disk or on a run is a suspending handler so no request thread blocks.

private const val MAX_MANUAL_NOTE_CHARS = 500
private val RUN_JSON_DROPPED_KEYS = setOf("suite", "scripts", "sharedSteps")

private fun usageMap(usage: AiUsageStats?): Map<String, Any?>? = usage?.let {
    buildMap {
        it.toolCalls?.let { value -> put("toolCalls", value) }
        it.inputTokens?.let { value -> put("inputTokens", value) }
        it.outputTokens?.let { value -> put("outputTokens", value) }
        it.totalTokens?.let { value -> put("totalTokens", value) }
        it.cacheCreationTokens?.let { value -> put("cacheCreationTokens", value) }
        it.cachedInputTokens?.let { value -> put("cachedInputTokens", value) }
        it.cachedInputIncludedInInput?.let { value -> put("cachedInputIncludedInInput", value) }
        it.reasoningOutputTokens?.let { value -> put("reasoningOutputTokens", value) }
        put("partial", it.partial)
    }
}

internal class TestRunToolOperations(private val appState: AppState) {
    private val coordinator get() = appState.testRunCoordinator

    val handlers: Map<String, (Map<String, Any?>) -> Any?> = mapOf(
        "cancel_test_run" to tool { a -> cancelRun(a.requiredString("runId")) },
        "resolve_test_confirmation" to tool { a -> resolveConfirmation(a) },
        "resume_paused_step" to tool { a -> resume(a) },
        "resolve_manual_step" to tool { a -> resolveManual(a) },
    )

    val suspendHandlers: Map<String, suspend (Map<String, Any?>) -> Any?> = mapOf(
        "run_test_suite" to suspendTool { a -> runSuite(a) },
        "list_test_targets" to suspendTool { listTargets() },
        "get_test_run_status" to suspendTool { a -> status(a.requiredString("runId")) },
        "list_test_runs" to suspendTool { listRuns() },
        "get_test_run_report" to suspendTool { a -> report(a) },
        "test_lane_tool_call" to suspendTool { a -> laneToolCall(a) },
        "apply_step_fix" to suspendTool { a -> applyFix(a) },
        "mark_agent_error" to suspendTool { a -> markError(a) },
        "rerun_test_step" to suspendTool { a -> rerunStep(a) },
        "rerun_failed_test_cases" to suspendTool { a -> rerunFailed(a.requiredString("runId")) },
        "compare_test_runs" to suspendTool { a -> compareRuns(a) },
        "export_test_run_report" to suspendTool { a -> exportReport(a) },
    )

    private fun tool(body: (ToolArgs) -> Any?): (Map<String, Any?>) -> Any? = { raw ->
        try {
            body(ToolArgs(raw))
        } catch (e: ToolArgException) {
            errorMap(e.message ?: "Invalid arguments.")
        }
    }

    private fun suspendTool(body: suspend (ToolArgs) -> Any?): suspend (Map<String, Any?>) -> Any? = { raw ->
        try {
            body(ToolArgs(raw))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: ToolArgException) {
            errorMap(e.message ?: "Invalid arguments.")
        }
    }

    private fun errorMap(message: String): Map<String, Any?> = mapOf("error" to message)

    // ── run_test_suite ───────────────────────────────────────────────

    private suspend fun runSuite(a: ToolArgs): Map<String, Any?> {
        val config = parseConfig(a)
        return startedMap(config, coordinator.start(config))
    }

    /** What run_test_suite and rerun_test_step answer: the new run's ids, or the refusal as data. */
    private fun startedMap(config: RunConfig, started: StartRunResult): Map<String, Any?> = when (started) {
        is StartRunResult.Started -> mapOf(
            "runId" to started.runId,
            "laneIds" to started.laneIds,
            "lanes" to config.lanes.map {
                buildMap {
                    put("laneId", it.id)
                    put("kind", it.kind.name)
                    put("deviceSerial", it.deviceSerial)
                    laneTargetMap(it.target)?.let { target -> put("target", target) }
                    it.model?.let { model -> put("model", model) }
                    it.reasoningEffort?.let { effort -> put("reasoningEffort", effort) }
                }
            },
            "warnings" to started.warnings,
        )
        is StartRunResult.Rejected -> {
            val limit = started.limit
            buildMap {
                put("error", started.errors.joinToString(" "))
                put("errors", started.errors)
                if (limit != null) {
                    put(
                        "limit",
                        mapOf(
                            "kind" to limit.kind.name,
                            "max" to limit.limit,
                            "edition" to appState.editionService.current.value.name,
                            "hint" to limit.hint,
                        ),
                    )
                }
            }
        }
    }

    private fun parseConfig(a: ToolArgs): RunConfig {
        val streamTargets = streamTargetCatalog(appState.settings, appState::logFormatProfile)
        val lanes = (a.objects("lanes") ?: toolArgError("lanes is required.")).mapIndexed { index, item ->
            val where = "lanes[$index]"
            requireFieldTypes(item, where, strings = setOf("profileId", "deviceSerial", "model", "reasoningEffort"), objects = setOf("target"))
            val profileId = (item["profileId"] as? String)?.trim().orEmpty()
            if (profileId.isEmpty()) toolArgError("$where.profileId is required (an AI profile id, or \"$EXTERNAL_LANE_PROFILE_ID\").")
            val target = parseLaneTarget(where, item, streamTargets)
            val model = modelOverride(item["model"])
            val effort = effortOverride(item["reasoningEffort"])
            if (profileId.equals(EXTERNAL_LANE_PROFILE_ID, ignoreCase = true)) {
                if (model != null || effort != null) toolArgError("$where: an external lane has no AI model, so model and reasoningEffort do not apply.")
                LaneConfig(kind = LaneKind.EXTERNAL, profileId = null, target = target)
            } else {
                LaneConfig(kind = LaneKind.AGENT_PROFILE, profileId = profileId, target = target, model = model, reasoningEffort = effort)
            }
        }
        val evidence = a.map["evidence"]?.asObject("evidence")
        val defaults = EvidenceFlags()
        val videoHint = if (evidence?.get("video") != null) evidence.flag("video", defaults.video) else null
        val capture = parseRunCapture(a.map["capture"], appState.settings.captureSettings, videoHint)
        return RunConfig(
            suiteId = a.requiredString("suiteId"),
            caseIds = a.strings("caseIds"),
            lanes = lanes,
            repeat = a.int("repeat") ?: 1,
            caseToolCallLimit = a.int("caseToolCallLimit") ?: DEFAULT_CASE_TOOL_CALL_LIMIT,
            evidence = EvidenceFlags(
                video = capture.recordVideo,
                screenshots = evidence.flag("screenshots", defaults.screenshots),
                logcat = evidence.flag("logcat", defaults.logcat),
                transcript = evidence.flag("transcript", defaults.transcript),
            ),
            judgeProfileId = a.string("judgeProfileId")?.trim()?.takeIf { it.isNotEmpty() },
            judgeMode = judgeModeOf(a),
            judgeModel = modelOverride(a.map["judgeModel"]),
            judgeReasoningEffort = effortOverride(a.map["judgeReasoningEffort"]),
            capture = capture,
            openLaneTabs = a.bool("openLaneTabs") ?: true,
            manualSteps = manualStepsOf(a),
            judgeInconclusivePolicy = judgeInconclusivePolicyOf(a),
            judgeTiming = judgeTimingOf(a),
            caseRetries = a.int("caseRetries") ?: 0,
            stepRetriesOverride = stepRetriesOverrideOf(a),
        )
    }

    // ── list_test_targets ────────────────────────────────────────────

    /** The devices adb sees and the saved DLT and script configurations a lane can drive: ids and names only. */
    @Suppress("TooGenericExceptionCaught") // adb can fail in many ways; the message goes back as devicesError and the rest still lists.
    private suspend fun listTargets(): Map<String, Any?> {
        var devicesError: String? = null
        val devices = withContext(Dispatchers.IO) {
            try {
                appState.aiCaptureDevices().map { mapOf("serial" to it.serial, "model" to it.model, "state" to it.state) }
            } catch (failure: Exception) {
                devicesError = failure.message ?: "Could not list the Android devices."
                emptyList()
            }
        }
        val listing = listTestTargetsMap(streamTargetCatalog(appState.settings, appState::logFormatProfile), devices)
        return devicesError?.let { listing + ("devicesError" to it) } ?: listing
    }

    private fun judgeTimingOf(a: ToolArgs): JudgeTiming {
        val raw = a.string("judgeTiming")?.trim()?.takeIf { it.isNotEmpty() } ?: return JudgeTiming.INLINE
        return JudgeTiming.parse(raw) ?: toolArgError("judgeTiming must be one of ${JudgeTiming.entries.joinToString(", ") { it.wire }}.")
    }

    private fun stepRetriesOverrideOf(a: ToolArgs): Int? {
        if (!a.hasKey("stepRetriesOverride") || a.map["stepRetriesOverride"] == null) return null
        val retries = a.int("stepRetriesOverride") ?: toolArgError("stepRetriesOverride must be a whole number from 0 to $MAX_STEP_RETRIES.")
        if (retries !in 0..MAX_STEP_RETRIES) toolArgError("stepRetriesOverride must be between 0 and $MAX_STEP_RETRIES.")
        return retries
    }

    private fun judgeInconclusivePolicyOf(a: ToolArgs): JudgeInconclusivePolicy {
        val raw = a.string("judgeInconclusivePolicy")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return JudgeInconclusivePolicy.BLOCK
        return JudgeInconclusivePolicy.parse(raw)
            ?: toolArgError("judgeInconclusivePolicy must be block or keep_agent_pass.")
    }

    /** The manual-steps option, or a refusal for an unknown one (the codec would read it as the default and hide the mistake). */
    private fun manualStepsOf(a: ToolArgs): ManualStepsOption {
        val raw = a.string("manualSteps")?.trim()?.takeIf { it.isNotEmpty() } ?: return ManualStepsOption.USE_SCRIPT_THEN_WAIT
        return ManualStepsOption.parse(raw) ?: toolArgError("manualSteps must be one of ${ManualStepsOption.entries.joinToString(", ") { it.wire }}.")
    }

    /** A model override: absent or blank is "the profile's own model". Whether the profile accepts it is checked by the run's validation. */
    private fun modelOverride(raw: Any?): String? = when (raw) {
        null -> null
        is String -> raw.trim().takeIf { it.isNotEmpty() }
        else -> toolArgError("model must be a string.")
    }

    /** An effort override: absent is "the profile's own effort", an empty string is "the model's default effort". */
    private fun effortOverride(raw: Any?): String? = when (raw) {
        null -> null
        is String -> raw.trim().lowercase()
        else -> toolArgError("reasoningEffort must be a string.")
    }

    /** The wire name of the judge mode, or a refusal for an unknown one (the codec would read it as OFF and hide the mistake). */
    private fun judgeModeOf(a: ToolArgs): String {
        val raw = a.string("judgeMode")?.trim()?.takeIf { it.isNotEmpty() } ?: return JudgeMode.OFF.wire
        return JudgeMode.parse(raw)?.wire ?: toolArgError("judgeMode must be one of ${JudgeMode.entries.joinToString(", ") { it.wire }}.")
    }

    private fun Map<String, Any?>?.flag(key: String, default: Boolean): Boolean = when (val v = this?.get(key)) {
        null -> default
        is Boolean -> v
        else -> toolArgError("evidence.$key must be true or false.")
    }

    // ── Reading ──────────────────────────────────────────────────────

    private suspend fun status(runId: String): Map<String, Any?> {
        val run = coordinator.loadRun(runId) ?: return errorMap("Run '$runId' was not found.")
        return statusMap(run)
    }

    private fun statusMap(run: TestRun): Map<String, Any?> = buildMap {
        put("runId", run.id)
        put("suiteId", run.suite.id)
        put("suiteName", run.suite.name)
        put("status", run.status.name)
        val summary = run.summary()
        put("flaky", summary.flaky)
        put("pendingVerificationSteps", summary.pendingVerificationSteps)
        put("createdAt", run.createdAt)
        put("startedAt", run.startedAt)
        put("finishedAt", run.finishedAt)
        put("warnings", run.warnings)
        put(
            "judging",
            mapOf(
                "mode" to run.config.judgeMode,
                "timing" to run.config.judgeTiming.wire,
                "inconclusivePolicy" to run.config.judgeInconclusivePolicy.wire,
                "stepRetriesOverride" to run.config.stepRetriesOverride,
                "caseRetries" to run.config.caseRetries,
            ),
        )
        run.error?.let { put("error", it) }
        put("lanes", run.lanes.map(::laneMap))
        put("paused", coordinator.isPaused(run.id))
        put("comparisons", run.comparisons.size)
        put(
            "pendingConfirmations",
            coordinator.pendingConfirmations().filter { it.runId == run.id }.map {
                mapOf("confirmationId" to it.confirmationId, "laneId" to it.laneId, "tool" to it.toolName, "description" to it.description)
            },
        )
        put(
            "waitingLanes",
            coordinator.waitingSteps().filter { it.runId == run.id }.map {
                mapOf(
                    "laneId" to it.laneId, "case" to it.wait.caseName, "stepNumber" to it.wait.stepNumber, "instructions" to it.wait.instructions,
                    "expected" to it.wait.expected, "deviceSerial" to it.wait.deviceSerial, "completion" to it.wait.completion.name,
                    "testerCanComplete" to it.wait.testerCanComplete, "deadlineAt" to it.wait.deadlineAtMs, "hint" to it.wait.hint,
                )
            },
        )
        put(
            "pausedLanes",
            coordinator.pausedSteps().filter { it.runId == run.id }.map {
                mapOf(
                    "laneId" to it.laneId, "case" to it.step.caseName, "stepNumber" to it.step.stepNumber, "action" to it.step.action,
                    "status" to it.step.status.name, "observation" to it.step.observation,
                    "attempt" to it.step.attempt, "retryAllowed" to it.step.retryAllowed,
                )
            },
        )
        put("summary", summary.let {
            mapOf(
                "passedSteps" to it.passedSteps,
                "totalSteps" to it.totalSteps,
                "pendingVerificationSteps" to it.pendingVerificationSteps,
                "flaky" to it.flaky,
                "cases" to it.caseCount,
            )
        })
        usageMap(run.aiUsage())?.let { put("usage", it) }
    }

    /**
     * `{kind, name, label, endpoint?, configurationId?, videoConfigurationId?, controlConfigurationId?}` of a stream lane (names and ids
     * only, never a script path); null for an Android lane, whose `deviceSerial` says it all.
     */
    private fun laneTargetMap(target: LaneTarget): Map<String, Any?>? = (target as? LaneTarget.Stream)?.let {
        buildMap {
            put("kind", it.kind.wire)
            put("name", it.name)
            put("label", it.label())
            it.endpoint?.let { endpoint -> put("endpoint", endpoint) }
            it.configurationId?.let { id -> put("configurationId", id) }
            it.videoConfigurationId?.let { id -> put("videoConfigurationId", id) }
            it.controlConfigurationId?.let { id -> put("controlConfigurationId", id) }
        }
    }

    private fun laneMap(lane: LaneResult): Map<String, Any?> = buildMap {
        put("laneId", lane.laneId)
        put("kind", lane.config.kind.name)
        put("profileId", lane.config.profileId)
        lane.config.model?.let { put("model", it) }
        lane.config.reasoningEffort?.let { put("reasoningEffort", it) }
        put("deviceSerial", lane.config.deviceSerial)
        laneTargetMap(lane.config.target)?.let { put("target", it) }
        put("status", lane.status.name)
        usageMap(lane.aiUsage())?.let { put("usage", it) }
        lane.error?.let { put("error", it) }
        lane.currentCase?.let { put("currentCase", it) }
        lane.currentStepNumber?.let { put("currentStep", mapOf("number" to it, "action" to lane.currentStepAction)) }
        put(
            "cases",
            lane.cases.map { case ->
                buildMap {
                    put("caseId", case.caseId)
                    put("name", case.caseName)
                    put("iteration", case.iteration)
                    put("status", case.status?.name)
                    put("caseAttempt", case.caseAttempt)
                    put("flaky", case.flaky)
                    put("steps", case.steps.map { it.status.name })
                    put("stepResults", case.steps.map(::stepResultMap))
                    if (case.priorAttempts.isNotEmpty()) put("priorAttempts", case.priorAttempts.map(::caseAttemptMap))
                    judgedStepTimings(case.steps).takeIf { it.isNotEmpty() }?.let { put("judgedSteps", it) }
                    usageMap(case.agentUsage)?.let { put("agentUsage", it) }
                    usageMap(case.judgeUsage)?.let { put("judgeUsage", it) }
                    case.externalToolCalls?.let { put("externalToolCalls", it) }
                    usageMap(case.aiUsage())?.let { put("usage", it) }
                }
            },
        )
    }

    /** How long the judge took for each judged step, in the units of the report's `judgeMs` / `judgeModelTurns`. */
    private fun judgedStepTimings(steps: List<StepResult>): List<Map<String, Any?>> = steps.mapNotNull { step ->
        step.judge?.timing?.let { mapOf("stepNumber" to step.stepNumber, "stepId" to step.stepId, "judgeMs" to it.totalMs, "judgeModelTurns" to it.modelTurns) }
    }

    private fun stepResultMap(step: StepResult): Map<String, Any?> = buildMap {
        put("stepId", step.stepId)
        put("stepNumber", step.stepNumber)
        put("status", step.status.name)
        put("attempts", step.attempts)
        put("flaky", step.flaky)
        put("executionStatus", step.executionStatus?.name)
        put("verificationState", step.verificationState.name)
        put("provisional", step.verificationState == com.indagium.testing.model.VerificationState.PENDING)
        put("automaticRetryExcluded", step.automaticRetryExcluded)
        if (step.interrupted) put("interrupted", true)
        if (step.agentJudgeDisagrees()) put("agentJudgeDisagree", true)
        put("caseId", step.caseId)
        put("iteration", step.iteration)
        put("caseAttempt", step.caseAttempt)
        put("startedAt", step.startedAt)
        put("durationMs", step.durationMs)
        put("agentClaim", step.agentClaim)
        put("observation", step.observation)
        put("checks", step.checks.map { mapOf("kind" to it.kind, "status" to it.status.name, "detail" to it.detail, "durationMs" to it.durationMs) })
        put("screenshotPath", step.screenshotPath)
        put("startScreenshotPath", step.startScreenshotPath)
        put("sampleScreenshotPaths", step.sampleScreenshotPaths)
        put("logStartOffset", step.logStartOffset)
        put("logEndOffset", step.logEndOffset)
        put("transcriptStartOffset", step.transcriptStartOffset)
        put("transcriptEndOffset", step.transcriptEndOffset)
        put("judge", step.judge?.let { mapOf("verdict" to it.verdict.name, "usage" to usageMap(it.usage), "timing" to it.timing?.totalMs) })
        put("attemptHistory", step.attemptHistory.map(::stepAttemptMap))
    }

    private fun stepAttemptMap(attempt: StepAttemptRecord): Map<String, Any?> = mapOf(
        "caseId" to attempt.caseId,
        "iteration" to attempt.iteration,
        "caseAttempt" to attempt.caseAttempt,
        "stepId" to attempt.stepId,
        "attempt" to attempt.attempt,
        "retryReason" to attempt.retryReason,
        "status" to attempt.status.name,
        "executionStatus" to attempt.executionStatus?.name,
        "verificationState" to attempt.verificationState.name,
        "startedAt" to attempt.startedAt,
        "durationMs" to attempt.durationMs,
        "agentClaim" to attempt.agentClaim,
        "observation" to attempt.observation,
        "checks" to attempt.checks.map { mapOf("kind" to it.kind, "status" to it.status.name, "detail" to it.detail) },
        "judge" to attempt.judge?.let { mapOf("verdict" to it.verdict.name, "usage" to usageMap(it.usage), "timing" to it.timing?.totalMs) },
        "agentUsage" to usageMap(attempt.agentUsage),
        "judgeUsage" to usageMap(attempt.judgeUsage),
        "screenshotPath" to attempt.screenshotPath,
        "startScreenshotPath" to attempt.startScreenshotPath,
        "sampleScreenshotPaths" to attempt.sampleScreenshotPaths,
        "logStartOffset" to attempt.logStartOffset,
        "logEndOffset" to attempt.logEndOffset,
        "transcriptStartOffset" to attempt.transcriptStartOffset,
        "transcriptEndOffset" to attempt.transcriptEndOffset,
    )

    private fun caseAttemptMap(attempt: CaseAttemptRecord): Map<String, Any?> = mapOf(
        "caseId" to attempt.caseId,
        "iteration" to attempt.iteration,
        "attempt" to attempt.attempt,
        "status" to attempt.status.name,
        "startedAt" to attempt.startedAt,
        "finishedAt" to attempt.finishedAt,
        "note" to attempt.note,
        "steps" to attempt.steps.map(::stepResultMap),
        "agentUsage" to usageMap(attempt.agentUsage),
        "judgeUsage" to usageMap(attempt.judgeUsage),
        "externalToolCalls" to attempt.externalToolCalls,
    )

    private suspend fun listRuns(): Map<String, Any?> = mapOf(
        "runs" to coordinator.listRuns().map {
            mapOf(
                "runId" to it.id, "suiteName" to it.suiteName, "status" to it.status.name, "createdAt" to it.createdAt,
                "finishedAt" to it.finishedAt, "lanes" to it.laneCount, "cases" to it.caseCount,
                "passedSteps" to it.passedSteps, "totalSteps" to it.totalSteps,
                "usage" to usageMap(it.usage),
            )
        },
    )

    private suspend fun report(a: ToolArgs): Map<String, Any?> {
        val runId = a.requiredString("runId")
        val format = a.string("format")?.trim()?.lowercase() ?: "json"
        if (format != "json" && format != "markdown") toolArgError("format must be json or markdown.")
        val run = coordinator.loadRun(runId) ?: return errorMap("Run '$runId' was not found.")
        val artifactPaths = withContext(Dispatchers.IO) { availableRunArtifactPaths(run, coordinator.runDir(run.id)) }
        return if (format == "markdown") {
            mapOf("runId" to run.id, "format" to "markdown", "status" to run.status.name, "markdown" to run.toMarkdown(), "artifactPaths" to artifactPaths)
        } else {
            val plain = runToJson(run).toPlainMap().filterKeys { it !in RUN_JSON_DROPPED_KEYS }
            mapOf(
                "runId" to run.id,
                "format" to "json",
                "status" to run.status.name,
                "suiteName" to run.suite.name,
                "report" to plain,
                "artifactPaths" to artifactPaths,
            )
        }
    }

    // ── Controlling ──────────────────────────────────────────────────

    private fun cancelRun(runId: String): Map<String, Any?> {
        if (coordinator.run(runId) == null) return errorMap("Run '$runId' is not running in this session.")
        return if (coordinator.cancel(runId)) mapOf("runId" to runId, "cancelling" to true) else errorMap("Run '$runId' is already over.")
    }

    private fun resolveConfirmation(a: ToolArgs): Map<String, Any?> {
        val runId = a.requiredString("runId")
        val id = a.requiredString("confirmationId")
        val allow = a.bool("allow") ?: toolArgError("allow is required.")
        return if (coordinator.resolveConfirmation(runId, id, allow)) {
            mapOf("runId" to runId, "confirmationId" to id, "allowed" to allow)
        } else {
            errorMap("No pending confirmation '$id' in run '$runId'.")
        }
    }

    private fun resume(a: ToolArgs): Map<String, Any?> {
        val runId = a.requiredString("runId")
        val laneId = a.requiredString("laneId")
        val decision = a.enum("decision", PauseDecision.entries) ?: toolArgError("decision is required.")
        val paused = coordinator.pausedSteps().firstOrNull { it.runId == runId && it.laneId == laneId }?.step
        return if (decision == PauseDecision.RETRY && paused?.retryAllowed == false) {
            errorMap("The maximum of ${com.indagium.testing.model.MAX_STEP_RETRIES} retries for this step has been reached. Choose continue or stop.")
        } else if (coordinator.resumePausedStep(runId, laneId, decision)) {
            mapOf("runId" to runId, "laneId" to laneId, "decision" to decision.name.lowercase())
        } else {
            errorMap("Lane '$laneId' of run '$runId' is not paused.")
        }
    }

    private fun resolveManual(a: ToolArgs): Map<String, Any?> {
        val runId = a.requiredString("runId")
        val laneId = a.requiredString("laneId")
        val decision = a.enum("decision", ManualDecision.entries) ?: toolArgError("decision is required.")
        val note = a.string("note").orEmpty()
        if (note.length > MAX_MANUAL_NOTE_CHARS) toolArgError("note is limited to $MAX_MANUAL_NOTE_CHARS characters.")
        return when (coordinator.resolveManualStep(runId, laneId, decision, note)) {
            ManualResolveResult.RESOLVED -> mapOf("runId" to runId, "laneId" to laneId, "decision" to decision.name.lowercase())
            ManualResolveResult.NO_SUCH_LANE -> errorMap("Run '$runId' has no lane '$laneId' in this session.")
            ManualResolveResult.NOT_WAITING -> errorMap("Lane '$laneId' of run '$runId' is not waiting for a tester.")
            ManualResolveResult.CHECKS_ONLY ->
                errorMap("This manual step completes by its checks only; it cannot be answered done. Answer failed or skip, or wait for the checks.")
        }
    }

    // ── Report actions ───────────────────────────────────────────────

    private fun ReportActionResult.toMap(extra: Map<String, Any?> = emptyMap()): Map<String, Any?> = when (this) {
        is ReportActionResult.Done -> extra + ("message" to message)
        is ReportActionResult.Failed -> buildMap {
            put("error", message)
            limit?.let {
                put(
                    "limit",
                    mapOf("kind" to it.kind.name, "max" to it.limit, "edition" to appState.editionService.current.value.name, "hint" to it.hint),
                )
            }
        }
    }

    private suspend fun applyFix(a: ToolArgs): Map<String, Any?> {
        val runId = a.requiredString("runId")
        val stepId = a.requiredString("stepId")
        val fixRef = a.requiredString("fixRef")
        return appState.applyStepFix(runId, stepId, fixRef).toMap(mapOf("runId" to runId, "stepId" to stepId, "fixRef" to fixRef, "applied" to true))
    }

    private suspend fun markError(a: ToolArgs): Map<String, Any?> {
        val runId = a.requiredString("runId")
        val laneId = a.requiredString("laneId")
        val caseId = a.requiredString("caseId")
        val stepId = a.requiredString("stepId")
        val result = appState.markAgentError(runId, laneId, caseId, a.int("iteration") ?: 1, stepId, a.requiredString("note"))
        return result.toMap(mapOf("runId" to runId, "laneId" to laneId, "caseId" to caseId, "stepId" to stepId, "marked" to true))
    }

    private suspend fun rerunStep(a: ToolArgs): Map<String, Any?> {
        val started = appState.rerunStep(a.requiredString("runId"), a.requiredString("laneId"), a.requiredString("caseId"), a.requiredString("stepId"))
        val config = (started as? StartRunResult.Started)?.let { coordinator.run(it.runId)?.config }
        return startedMap(config ?: RunConfig("", null, emptyList()), started)
    }

    private suspend fun rerunFailed(runId: String): Map<String, Any?> {
        val started = appState.rerunFailedCases(runId)
        val config = (started as? StartRunResult.Started)?.let { coordinator.run(it.runId)?.config }
        return startedMap(config ?: RunConfig("", null, emptyList()), started)
    }

    private suspend fun compareRuns(a: ToolArgs): Map<String, Any?> {
        val currentId = a.requiredString("runId")
        val current = coordinator.loadRun(currentId) ?: return errorMap("Run '$currentId' was not found.")
        val requestedPreviousId = a.string("previousRunId")
        val previous = if (requestedPreviousId != null) {
            coordinator.loadRun(requestedPreviousId) ?: return errorMap("Previous run '$requestedPreviousId' was not found.")
        } else {
            coordinator.previousTerminalRunOfSameSuite(current)
                ?: return errorMap("No previous terminal run of suite '${current.suite.name}' is available.")
        }
        if (!current.isFinished || !previous.isFinished) return errorMap("Compare requires two terminal runs.")
        if (previous.suite.id != current.suite.id) return errorMap("Both runs must belong to the same suite.")
        val rows = compareTestRuns(previous, current).map { row ->
            mapOf(
                "caseId" to row.caseId, "caseName" to row.caseName, "stepId" to row.stepId,
                "presence" to row.presence.name, "casePresence" to row.casePresence.name,
                "definitionChanged" to row.definitionChanged, "caseDefinitionChanged" to row.caseDefinitionChanged,
                "suiteDefinitionChanged" to row.suiteDefinitionChanged,
                "previousAction" to row.previousAction, "currentAction" to row.currentAction,
                "previousExpected" to row.previousExpected, "currentExpected" to row.currentExpected,
                "previousStatuses" to row.previousStatuses, "currentStatuses" to row.currentStatuses,
            )
        }
        return mapOf("previousRunId" to previous.id, "runId" to current.id, "changes" to rows)
    }

    private suspend fun exportReport(a: ToolArgs): Map<String, Any?> {
        val format = when (a.requiredString("format").lowercase()) {
            "json" -> TestRunReportFormat.JSON
            "markdown" -> TestRunReportFormat.MARKDOWN
            "evidence_zip" -> TestRunReportFormat.EVIDENCE_ZIP
            else -> toolArgError("format must be json, markdown, or evidence_zip.")
        }
        val result = appState.exportTestRunReport(
            runId = a.requiredString("runId"),
            destination = a.requiredString("path"),
            format = format,
            evidencePaths = a.strings("evidencePaths") ?: emptyList(),
            overwrite = a.bool("overwrite") ?: false,
        )
        return result.fold(
            onSuccess = { mapOf("path" to it.file.absolutePath, "bytes" to it.bytes, "evidenceFiles" to it.evidenceFiles) },
            onFailure = { errorMap(it.message ?: "Could not export the run report.") },
        )
    }

    private suspend fun laneToolCall(a: ToolArgs): Any? {
        val arguments = a.map["arguments"]?.asObject("arguments") ?: emptyMap()
        return coordinator.laneToolCall(a.requiredString("runId"), a.requiredString("laneId"), a.requiredString("tool"), arguments)
    }
}
