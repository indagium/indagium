package com.indagium.debug

import com.indagium.ai.isLoopbackHost
import com.indagium.testing.authoring.MAX_TEST_SCRIPT_FILE_BYTES
import com.indagium.testing.limits.LimitDecision
import com.indagium.testing.limits.LimitOperation
import com.indagium.testing.limits.decide
import com.indagium.testing.model.ScriptTarget
import com.indagium.testing.model.TestScript
import com.indagium.testing.script.ScriptArgsResult.Invalid
import com.indagium.testing.script.ScriptArgsResult.Valid
import com.indagium.testing.script.scriptArgsFromToolValues
import com.indagium.testing.script.validateScriptArgs
import com.indagium.testing.store.StoreResult
import com.indagium.ui.AppState
import com.indagium.ui.ExternalActionDetails
import com.indagium.ui.LIBRARY_READ_ONLY_MESSAGE
import com.indagium.ui.SUITE_READ_ONLY_MESSAGE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

private const val APPROVAL_INSTRUCTION_PREVIEW_CHARS = 180
private const val NO_SESSION_MESSAGE = "That recording session is no longer active."
private const val NO_TARGET_MESSAGE = "The recording target is no longer available."

// Tools an EXTERNAL MCP client may call only after the user approved that exact call. CONFIRMATION_REQUIRED gates just
// Indagium's own AI panel; an external client holding the control token would otherwise run any command a script
// holds with nobody asked. Approval is per call (never remembered for the session) because each call may run a
// different command. Device tools keep their own per-session approval (ControlServer.executeExternalDeviceTool).
//
// run_test_suite starts a run that drives devices and may run scripts, so it needs the user's yes for every call; so does
// rerun_test_step (a new run of one case); so does test_lane_tool_call when it runs a SCRIPT tool of an external lane (a
// built-in lane tool such as tap needs no approval: the run itself was approved, and the lane's device is the one named
// in that approval).

// draft_test_steps, rewrite_test_recording and improve_test_case hand the case (and, for the last, a run's screenshots and the judge's text)
// to an AI provider; the dialog names the profile, its destination and the bounded context. They return a preview only.
// send_issue_to_tracker, and create_issue_from_step when its destination is the tracker, hand the issue text and evidence to an AI
// agent and an external service (ExternalTrackerApproval.kt); create_issue_from_step with any other destination needs no approval.
internal val PER_CALL_APPROVAL_MCP_TOOLS: Set<String> = setOf(
    "try_test_script", "run_test_suite", "rerun_test_step", "rerun_failed_test_cases", "test_lane_tool_call",
    "draft_test_steps", "improve_test_case", "rewrite_test_recording", "import_test_script", "export_test_script", "start_test_recording",
    "reopen_test_recording", "apply_test_recording",
    "export_test_run_report", "collect_android_bugreport", "export_issue_step_clip", "create_issue_from_step", "send_issue_to_tracker",
)

/** The per-call approved tools that start a test run: each is bound to the capture scripts its card showed (ApprovedStreamScripts). */
internal val RUN_STARTING_MCP_TOOLS: Set<String> = setOf("run_test_suite", "rerun_test_step", "rerun_failed_test_cases")

/** What a per-call approved tool call needs before it may run. A call that could not be read is [Refused], never run unasked. */
internal sealed interface PerCallApproval {
    /** Ask the user; [details] shows what the call will do. */
    data class Ask(val details: ExternalActionDetails) : PerCallApproval

    /** The call is not run; [message] is the error the client gets. */
    data class Refused(val message: String) : PerCallApproval

    /** This exact call was read and needs no yes: a provider on this computer, a local issue, a built-in lane tool, a script exported as text. */
    data object NotNeeded : PerCallApproval
}

internal fun refusedCall(message: String): PerCallApproval = PerCallApproval.Refused(message)

private fun notFound(kind: String, id: String) = refusedCall("${kind.replaceFirstChar { it.uppercase() }} '$id' not found.")

/**
 * Decides what [toolName] with [arguments] needs. The arguments are read with [ToolArgs] and the parsers the tools themselves
 * use (PerCallToolArguments.kt), so the dialog and the tool cannot read the same call differently.
 */
@Suppress("CyclomaticComplexMethod") // One branch per tool of PER_CALL_APPROVAL_MCP_TOOLS.
internal suspend fun perCallApproval(appState: AppState, toolName: String, arguments: Map<String, Any?>, clientName: String): PerCallApproval = try {
    val a = ToolArgs(arguments)
    when (toolName) {
        "try_test_script" -> tryScriptApproval(appState, arguments, clientName)
        in RUN_STARTING_MCP_TOOLS -> describeRunStartCall(appState, toolName, arguments, clientName).details?.let { PerCallApproval.Ask(it) }
            ?: refusedCall("This test run cannot be started.")
        "draft_test_steps" -> draftStepApproval(appState, a, clientName)
        "improve_test_case" -> improveCaseApproval(appState, a, clientName)
        "rewrite_test_recording" -> rewriteRecordingApproval(appState, a, clientName)
        "import_test_script" -> scriptImportApproval(a, clientName)
        "export_test_script" -> scriptExportApproval(appState, a, clientName)
        "start_test_recording" -> recordingStartApproval(appState, a, clientName)
        "reopen_test_recording" -> recordingReopenApproval(appState, a, clientName)
        "apply_test_recording" -> recordingApplyApproval(appState, a, clientName)
        "export_test_run_report" -> reportExportApproval(a, clientName)
        "collect_android_bugreport" -> bugreportApproval(appState, a, clientName)
        "export_issue_step_clip" -> issueClipApproval(appState, a, clientName)
        "test_lane_tool_call" -> laneToolApproval(appState, a, clientName)
        "create_issue_from_step", "send_issue_to_tracker" -> trackerSendApproval(appState, toolName, a, clientName)
        else -> refusedCall("$toolName cannot be described for approval, so it was not run.")
    }
} catch (invalid: ToolArgException) {
    refusedCall(invalid.message ?: "Invalid arguments.")
}

/** The approval dialog content for [toolName], or null when the call is refused or needs no dialog (see [perCallApproval]). */
internal suspend fun describePerCallApproval(appState: AppState, toolName: String, arguments: Map<String, Any?>, clientName: String): ExternalActionDetails? =
    (perCallApproval(appState, toolName, arguments, clientName) as? PerCallApproval.Ask)?.details

private fun tryScriptApproval(appState: AppState, arguments: Map<String, Any?>, clientName: String): PerCallApproval =
    when (val prepared = prepareTryScriptCall(appState, arguments, clientName)) {
        is TryScriptPreparation.Ready -> PerCallApproval.Ask(prepared.details)
        is TryScriptPreparation.Invalid -> refusedCall(prepared.message)
    }

private fun providerProfile(appState: AppState, profileId: String) = appState.settings.aiProviderProfiles.firstOrNull { it.id == profileId }

private const val UNKNOWN_PROFILE_MESSAGE = "Provider profile was not found."

@Suppress("ReturnCount") // Each refusal names its own reason.
private fun draftStepApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val suiteId = a.requiredString("suiteId")
    val caseId = a.requiredString("caseId")
    val profileId = a.requiredString("profileId")
    val instruction = a.requiredString("instruction")
    val model = a.string("model")?.takeIf(String::isNotBlank)
    val profile = providerProfile(appState, profileId) ?: return refusedCall(UNKNOWN_PROFILE_MESSAGE)
    val suite = appState.testLibraryManager.testLibrary.suite(suiteId) ?: return notFound("suite", suiteId)
    val testCase = suite.cases.firstOrNull { it.id == caseId } ?: return notFound("case", caseId)
    val endpointHost = remoteDestination(profile) ?: return PerCallApproval.NotNeeded
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Send test context to an AI provider?",
            summary =
                "$clientName wants to draft steps for '${testCase.name}'. The provider receives the request and bounded suite/case context; " +
                    "it returns a preview only and does not edit the library or control a device.",
            fields = listOfNotNull(
                "Provider" to "${profile.displayName} · ${profile.kind.label}",
                model?.let { "Model" to it },
                "Destination" to endpointHost,
                "Suite and case context" to "${suite.name} / ${testCase.name}",
                "Draft request" to instruction.clip(APPROVAL_INSTRUCTION_PREVIEW_CHARS),
                "Changes" to "Preview only; applying edited steps requires a separate action",
            ),
            allowLabel = "Generate preview",
            declinedMessage = "The user declined to send this test context to the configured provider; no draft was generated.",
        ),
    )
}

@Suppress("ReturnCount") // Each refusal names its own reason.
private fun improveCaseApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val caseId = a.requiredString("caseId")
    val profileId = a.requiredString("profileId")
    val note = a.string("note")?.takeIf(String::isNotBlank)
    val model = a.string("model")?.takeIf(String::isNotBlank)
    val runId = a.string("runId")?.takeIf(String::isNotBlank)
    val profile = providerProfile(appState, profileId) ?: return refusedCall(UNKNOWN_PROFILE_MESSAGE)
    val location = appState.testLibraryManager.testLibrary.findCase(caseId) ?: return notFound("case", caseId)
    val destination = remoteDestination(profile) ?: return PerCallApproval.NotNeeded
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Send a test case and its run evidence to an AI provider?",
            summary =
                "$clientName wants to improve the wording of the steps of '${location.case.name}'. The provider receives the steps, the suite " +
                    "and case text, the golden screenshots and, from the latest run of the case (or the run it names), each step's status, " +
                    "screenshots and the judge's verdict, reasoning and suggested fix; it returns a preview only and does not edit the library " +
                    "or control a device.",
            fields = listOfNotNull(
                "Provider" to "${profile.displayName} · ${profile.kind.label}",
                model?.let { "Model" to it },
                "Destination" to destination,
                "Suite and case" to "${location.suite.name} / ${location.case.name}",
                "Steps" to "${location.case.steps.size} saved step(s)",
                "Run evidence" to (runId ?: "The case's latest finished run, if any"),
                note?.let { "Request" to it.clip(APPROVAL_INSTRUCTION_PREVIEW_CHARS) },
                "Changes" to "Preview only; applying the accepted steps requires a separate action",
            ),
            allowLabel = "Generate preview",
            declinedMessage = "The user declined to send this test case to the configured provider; no improvement was generated.",
        ),
    )
}

/** Where a profile's requests go; null when they stay on this computer (a loopback endpoint) and need no disclosure. */
private fun remoteDestination(profile: com.indagium.model.AiProviderProfile): String? {
    val endpointHost = if (profile.kind.usesHttpEndpoint) {
        runCatching { java.net.URI(profile.baseUrl).host }.getOrNull()?.takeIf(String::isNotBlank) ?: "provider endpoint (unresolved)"
    } else {
        "signed-in local CLI account"
    }
    return endpointHost.takeIf { !profile.kind.usesHttpEndpoint || !isLoopbackHost(endpointHost) }
}

@Suppress("ReturnCount") // Each refusal names its own reason.
private fun rewriteRecordingApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val sessionId = a.requiredString("sessionId")
    val profileId = a.requiredString("profileId")
    val requestedModel = a.string("model")?.takeIf(String::isNotBlank)
    val profile = providerProfile(appState, profileId) ?: return refusedCall(UNKNOWN_PROFILE_MESSAGE)
    val snapshot = (appState.testRecordingManager.testStepRecordingSnapshot(sessionId) as? StoreResult.Ok)?.value ?: return refusedCall(NO_SESSION_MESSAGE)
    if (snapshot.active || snapshot.pendingSnapshots != 0) return refusedCall("Stop the recording and wait for its screen snapshots before rewriting it.")
    if (appState.testRecordingManager.isTestStepRecordingApplying(sessionId)) return refusedCall("This recording is already being applied.")
    val target = appState.testRecordingManager.testStepRecordingTarget ?: return refusedCall(NO_TARGET_MESSAGE)
    val suite = appState.testLibraryManager.testLibrary.suite(target.first) ?: return notFound("suite", target.first)
    val testCase = suite.cases.firstOrNull { it.id == target.second } ?: return notFound("case", target.second)
    val destination = remoteDestination(profile) ?: return PerCallApproval.NotNeeded
    val recorded = (snapshot.rawSteps ?: snapshot.steps).filterNot { it.id in snapshot.excludedSourceInputIds }
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Send a recording to an AI provider?",
            summary =
                "$clientName wants to rewrite the recording for '${testCase.name}' as readable steps. The provider receives the recorded inputs, " +
                    "screen elements and text, typed text (passwords are hidden) and screenshots from the device; it returns a preview " +
                    "only and does not edit the library or control a device.",
            fields = listOf(
                "Provider" to "${profile.displayName} · ${profile.kind.label}",
                "Model" to (requestedModel ?: profile.model),
                "Destination" to destination,
                "Suite and case context" to "${suite.name} / ${testCase.name}",
                "Recorded inputs" to "${recorded.size} input(s) with their screenshots and screen text",
                "Changes" to "Replaces the recording's rows for review; applying them to the case is a separate action",
            ),
            allowLabel = "Rewrite recording",
            declinedMessage = "The user declined to send this recording to the configured provider; it was not rewritten.",
        ),
    )
}

@Suppress("ReturnCount") // Each refusal names its own reason.
private suspend fun scriptImportApproval(a: ToolArgs, clientName: String): PerCallApproval {
    val path = a.string("path")
    val text = a.string("text")
    if ((path == null) == (text == null)) return refusedCall("Send exactly one of path or text.")
    val definition = if (path != null) {
        val file = absoluteToolFile(path)
        val bytes = withContext(Dispatchers.IO) { if (file.isFile) file.length() else null }
            ?: return refusedCall("Could not read script JSON: ${file.name} is not a file.")
        if (bytes !in 1..MAX_TEST_SCRIPT_FILE_BYTES.toLong()) {
            return refusedCall("Could not read script JSON: ${file.name} is empty or larger than 2 MiB.")
        }
        "${file.name} ($bytes bytes)"
    } else {
        if (text.isNullOrBlank() || text.toByteArray(Charsets.UTF_8).size > MAX_TEST_SCRIPT_FILE_BYTES) {
            return refusedCall("Script JSON is empty or larger than 2 MiB.")
        }
        "inline JSON (${text.length} characters)"
    }
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Import a test script?",
            summary = "$clientName wants to read a versioned script definition into the current test library. Import does not run the script.",
            fields = listOf(
                "Source" to (path ?: definition),
                "Definition" to definition,
                "Effect" to "Adds one script after validation; no device or shell command is run",
            ),
            allowLabel = "Import script",
            declinedMessage = "The user declined to import the script; the library was not changed.",
        ),
    )
}

/** Where a write to [file] really lands, when links or ".." make that differ from the path the caller sent. */
private suspend fun resolvedPathField(file: File): Pair<String, String>? = withContext(Dispatchers.IO) {
    val resolved = runCatching { file.canonicalPath }.getOrNull()
    resolved?.takeIf { it != file.absolutePath }?.let { "Resolves to" to it }
}

@Suppress("ReturnCount") // Each refusal names its own reason.
private suspend fun scriptExportApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val id = a.requiredString("scriptId")
    val script = appState.testLibraryManager.testLibrary.script(id) ?: return notFound("script", id)
    // Without a path the tool writes nothing and returns the JSON.
    val path = a.string("path") ?: return PerCallApproval.NotNeeded
    val destination = absoluteToolFile(path)
    val overwrite = a.bool("overwrite") == true
    if (destination.exists() && !overwrite) return refusedCall("$path already exists; send overwrite=true to replace it.")
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Export a test script?",
            summary = "$clientName wants to write '${script.toolName}' as a versioned JSON file.",
            fields = listOfNotNull(
                "Script" to script.toolName,
                "Destination" to destination.absolutePath,
                resolvedPathField(destination),
                "Replace existing file" to if (overwrite) "Yes" else "No",
            ),
            allowLabel = "Export script",
            declinedMessage = "The user declined to export the script; no file was written.",
        ),
    )
}

/** Why the case [caseId] of suite [suiteId] cannot be edited, or null when it can. */
@Suppress("ReturnCount") // Each refusal names its own reason.
private fun caseEditRefusal(appState: AppState, suiteId: String, caseId: String): PerCallApproval? {
    val library = appState.testLibraryManager.testLibrary
    val suite = library.suite(suiteId) ?: return notFound("suite", suiteId)
    if (suite.cases.none { it.id == caseId }) return notFound("case", caseId)
    if (library.readOnly) return refusedCall(LIBRARY_READ_ONLY_MESSAGE)
    if (suite.readOnly) return refusedCall(SUITE_READ_ONLY_MESSAGE)
    val decision = decide(library, LimitOperation.EditCase(suiteId, caseId), appState.editionService.limits())
    return (decision as? LimitDecision.Refused)?.let { refusedCall(it.message) }
}

private fun recordingStartApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val suiteId = a.requiredString("suiteId")
    val caseId = a.requiredString("caseId")
    val serial = a.requiredString("deviceSerial")
    caseEditRefusal(appState, suiteId, caseId)?.let { return it }
    val suite = appState.testLibraryManager.testLibrary.suite(suiteId) ?: return notFound("suite", suiteId)
    val targetCase = suite.cases.firstOrNull { it.id == caseId } ?: return notFound("case", caseId)
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Observe test input from a live mirror?",
            summary =
                "$clientName wants to start or reuse a capture and connect its embedded mirror on $serial, then record accepted user input " +
                    "for '${suite.name} / ${targetCase.name}'. Recording observes actions; it does not inject input or drive the device.",
            fields = listOf(
                "Source device" to serial,
                "Target case" to targetCase.name,
                "Capture" to "The app's configured local log/video capture plus ordered actions and bounded screen context",
            ),
            allowLabel = "Start recording",
            declinedMessage = "The user declined to observe mirror input; recording did not start.",
        ),
    )
}

/** Reopening a saved recording reads its stored screenshots, screen text and video back into a review the client can then read; it needs no device. */
private fun recordingReopenApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val caseId = a.requiredString("caseId")
    val recordingId = a.string("recordingId")
    val location = appState.testLibraryManager.testLibrary.findCase(caseId) ?: return notFound("case", caseId)
    caseEditRefusal(appState, location.suite.id, caseId)?.let { return it }
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Reopen a saved recording?",
            summary =
                "$clientName wants to reopen the recording evidence saved for '${location.suite.name} / ${location.case.name}' as a review. " +
                    "Its stored screenshots, screen text and video become readable through the recording tools; no device is used and nothing is " +
                    "changed until the steps are applied.",
            fields = listOf(
                "Target case" to location.case.name,
                "Recording" to (recordingId ?: "The case's only stored recording"),
            ),
            allowLabel = "Reopen recording",
            declinedMessage = "The user declined to reopen the saved recording.",
        ),
    )
}

@Suppress("CyclomaticComplexMethod", "ReturnCount") // Validate the whole reviewed snapshot before confirmation.
private fun recordingApplyApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val request = recordingApplyArguments(a)
    val sessionId = request.sessionId
    val snapshot = (appState.testRecordingManager.testStepRecordingSnapshot(sessionId) as? StoreResult.Ok)?.value ?: return refusedCall(NO_SESSION_MESSAGE)
    if (snapshot.active) return refusedCall("Stop recording before applying its draft.")
    if (snapshot.pendingSnapshots != 0) return refusedCall("Wait for captured screen snapshots to finish before applying.")
    val target = appState.testRecordingManager.testStepRecordingTarget ?: return refusedCall(NO_TARGET_MESSAGE)
    if (appState.testRecordingManager.isTestStepRecordingApplying(sessionId)) return refusedCall("This recording is already being applied.")
    caseEditRefusal(appState, target.first, target.second)?.let { return it }
    val suite = appState.testLibraryManager.testLibrary.suite(target.first) ?: return notFound("suite", target.first)
    val targetCase = suite.cases.firstOrNull { it.id == target.second } ?: return notFound("case", target.second)
    val rows = request.rows
    if (rows.size != snapshot.steps.size || (request.rowIds != null && request.rowIds != snapshot.steps.map { it.id })) {
        return refusedCall("Stop recording and send one edited action/result pair and eligible after-image choices in the original row order.")
    }
    val screenshotIds = snapshot.steps.filter { it.screenshotJpeg != null }.map { it.id }.toSet()
    if (!screenshotIds.containsAll(request.expectedScreenshotIds)) {
        return refusedCall("Only an eligible settled after image can be selected as an expected screenshot.")
    }
    val actions = rows.map { it.first }
    val libraryChange = when {
        snapshot.reopened == null -> "Adds steps at the requested position; no device action is performed"
        request.insertAsNew -> "Inserts new steps and keeps the ones this saved recording made; no device action is performed"
        else -> "Replaces the steps this saved recording made; no device action is performed"
    }
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Apply reviewed recording steps?",
            summary = "$clientName wants to add ${rows.size} edited step(s) to '${suite.name} / ${targetCase.name}'.",
            fields = listOfNotNull(
                "Actions" to
                    actions.take(8).joinToString("\n").ifBlank { "(none)" }.let { if (actions.size > 8) "$it\n+ ${actions.size - 8} more" else it },
                "Expected screenshot choices" to "${request.expectedScreenshotIds.size} reviewed input-time image(s)",
                if (request.asReplay) "Performed by" to "REPLAY: the recorded input is injected, no AI" else null,
                "Library change" to libraryChange,
            ),
            allowLabel = "Apply reviewed steps",
            declinedMessage = "The user declined to apply the recording; the test library was not changed.",
        ),
    )
}

private suspend fun reportExportApproval(a: ToolArgs, clientName: String): PerCallApproval {
    val request = reportExportArguments(a)
    // The same File the export makes of the path, so a relative one shows where it would really be written.
    val destination = File(request.path)
    if (destination.exists() && !request.overwrite) {
        return refusedCall("${destination.path} already exists; confirm overwrite before replacing it.")
    }
    val evidence = request.evidencePaths
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Export a test run report?",
            summary = "$clientName wants to write a local ${request.format.name.lowercase()} report for run ${request.runId}.",
            fields = listOfNotNull(
                "Destination" to destination.absolutePath,
                resolvedPathField(destination.absoluteFile),
                "Selected evidence" to if (evidence.isEmpty()) {
                    "None"
                } else {
                    evidence.take(8).joinToString("\n") + if (evidence.size > 8) "\n+ ${evidence.size - 8} more" else ""
                },
                "Replace existing file" to if (request.overwrite) "Yes" else "No",
            ),
            allowLabel = "Export file",
            declinedMessage = "The user declined to export the report; no file was written.",
        ),
    )
}

private const val READ_ONLY_ISSUE_MESSAGE = "This issue was saved by a newer version and is read-only here."

@Suppress("ReturnCount") // Each refusal names its own reason.
private suspend fun bugreportApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val issueId = a.requiredString("issueId")
    val issue = withContext(Dispatchers.IO) { appState.testRunManager.issueStore.load(issueId) } ?: return refusedCall("Issue '$issueId' was not found.")
    if (issue.readOnly) return refusedCall(READ_ONLY_ISSUE_MESSAGE)
    if (issue.draft.environment.target.isNotBlank()) return refusedCall("Bug reports need an Android device.")
    val serial = issue.draft.environment.deviceSerial.takeIf(String::isNotBlank)
        ?: return refusedCall("This issue has no source Android device serial.")
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Collect an Android bugreport?",
            summary = "$clientName wants to collect diagnostics from the source Android device and add them to issue '${issue.draft.title}'.",
            fields = listOf("Device" to serial, "Time limit" to "Five minutes", "Attachment" to "Added unchecked; selection remains yours"),
            allowLabel = "Collect bugreport",
            declinedMessage = "The user declined bugreport collection; the device was not queried.",
        ),
    )
}

@Suppress("ReturnCount") // Each refusal names its own reason.
private suspend fun issueClipApproval(appState: AppState, a: ToolArgs, clientName: String): PerCallApproval {
    val issueId = a.requiredString("issueId")
    val startMs = a.long("startMs")
    val endMs = a.long("endMs")
    val issue = withContext(Dispatchers.IO) { appState.testRunManager.issueStore.load(issueId) } ?: return refusedCall("Issue '$issueId' was not found.")
    if (issue.readOnly) return refusedCall(READ_ONLY_ISSUE_MESSAGE)
    val run = appState.testRunManager.testRunCoordinator.loadRun(issue.source.runId) ?: return refusedCall("Run '${issue.source.runId}' was not found.")
    val step = run.stepResult(issue.source.laneId, issue.source.caseId, issue.source.iteration, issue.source.stepId)
        ?: return refusedCall("The issue's step has no saved run result.")
    val requested = listOfNotNull(
        startMs?.let { "Requested start" to "$it ms" },
        endMs?.let { "Requested end" to "$it ms" },
    )
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Export a step video clip?",
            summary = "$clientName wants to save evidence for '${issue.draft.title}' from the source lane recording.",
            fields = listOf("Failed step" to step.action, "Default bounds" to "Five seconds before and after, clamped to recording coverage") +
                requested + listOf("Original recording" to "Kept unchanged", "Issue attachment" to "Added to the selectable checklist"),
            allowLabel = "Export clip",
            declinedMessage = "The user declined to export a video clip; no file was written.",
        ),
    )
}

internal const val MAX_COMMAND_CHARS = 2_000
private const val MAX_ARG_VALUE_CHARS = 200
private const val MAX_ARGS_SHOWN = 20
private const val ELLIPSIS = "…"
private const val DECLINED_SCRIPT_MESSAGE = "The user declined to run this script, or did not answer in time; nothing was run."
private const val INVALID_SCRIPT_ARGUMENTS_MESSAGE = "The script call arguments are invalid."

/** The full, immutable script call captured before showing its approval prompt. */
internal sealed interface TryScriptPreparation {
    data class Ready(
        val script: TestScript,
        val arguments: Map<String, String>,
        val deviceSerial: String?,
        val details: ExternalActionDetails,
    ) : TryScriptPreparation

    data class Invalid(val message: String) : TryScriptPreparation
}

/** Resolves the script, defaults and target once so approval and execution refer to the same call. */
internal fun prepareTryScriptCall(appState: AppState, arguments: Map<String, Any?>, clientName: String): TryScriptPreparation {
    return try {
        val toolArgs = ToolArgs(arguments)
        val id = toolArgs.requiredString("scriptId")
        val current = requireNotNull(appState.testLibraryManager.testLibrary.script(id)) { "Script '$id' not found." }
        val script = current.copy(params = Collections.unmodifiableList(current.params.map { it.copy() }))
        val rawArgs = if (toolArgs.has("args")) toolArgs.map["args"].asObject("args") else emptyMap()
        val converted = scriptArgsFromToolValues(rawArgs)
        val values = when (val checked = validateScriptArgs(script, converted)) {
            is Valid -> Collections.unmodifiableMap(LinkedHashMap(checked.values))
            is Invalid -> throw IllegalArgumentException(checked.message)
        }
        val serial = toolArgs.string("deviceSerial")?.trim()?.takeIf(String::isNotEmpty)
        require(script.target != ScriptTarget.ADB_SHELL || serial != null) {
            "This script runs on a device; choose a device to run it on."
        }
        TryScriptPreparation.Ready(script, values, serial, tryScriptApprovalDetails(script, values, serial, clientName))
    } catch (error: IllegalArgumentException) {
        TryScriptPreparation.Invalid(error.message ?: INVALID_SCRIPT_ARGUMENTS_MESSAGE)
    }
}

/**
 * The approval dialog content for a `try_test_script` call, or null when the call would be refused anyway (unknown
 * script, invalid arguments, a device script without a device): then the tool itself reports the error and nothing
 * runs, so the user is not asked about it.
 */
internal fun describeTryScriptCall(appState: AppState, arguments: Map<String, Any?>, clientName: String): ExternalActionDetails? {
    val prepared = prepareTryScriptCall(appState, arguments, clientName) as? TryScriptPreparation.Ready ?: return null
    return prepared.details
}

private fun tryScriptApprovalDetails(
    script: TestScript,
    values: Map<String, String>,
    serial: String?,
    clientName: String,
): ExternalActionDetails {
    val target = when {
        script.target == ScriptTarget.ADB_SHELL -> "Android device $serial (inside the device, through adb shell)"
        serial != null -> "This computer (DEVICE=$serial)"
        else -> "This computer"
    }
    return ExternalActionDetails(
        title = "Run a script?",
        summary = "$clientName wants to run the script \"${script.toolName}\". It runs once, with exactly this command and these arguments.",
        fields = listOf(
            "Script" to script.toolName,
            "Runs on" to target,
            "Command" to script.commandTemplate.clip(MAX_COMMAND_CHARS),
            "Arguments" to argumentLines(values),
        ),
        allowLabel = "Run once",
        declinedMessage = DECLINED_SCRIPT_MESSAGE,
    )
}

internal fun argumentLines(values: Map<String, String>): String {
    if (values.isEmpty()) return "(none)"
    val shown = values.entries.take(MAX_ARGS_SHOWN).joinToString("\n") { (name, value) -> "$name = ${value.clip(MAX_ARG_VALUE_CHARS)}" }
    val hidden = values.size - MAX_ARGS_SHOWN
    return if (hidden > 0) "$shown\n+ $hidden more" else shown
}

internal fun String.clip(max: Int): String = if (length <= max) this else take(max) + "$ELLIPSIS (${length - max} more characters)"
