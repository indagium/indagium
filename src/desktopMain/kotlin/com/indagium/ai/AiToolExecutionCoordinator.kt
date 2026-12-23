package com.indagium.ai

import com.indagium.debug.IndagiumToolActionPolicy
import com.indagium.debug.IndagiumToolGateway
import com.indagium.model.SHARED_NOTE_ID_PREFIX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/**
 * Shared in-process policy boundary for model function calls and managed MCP calls.
 * It is deliberately below the model/agent loops so every provider gets the same tab pinning,
 * confirmation behavior, result bounding, and evidence extraction.
 */
internal class AiToolExecutionCoordinator(
    private val toolGateway: IndagiumToolGateway,
    private val maxToolResultChars: Int = DEFAULT_MAX_TOOL_RESULT_CHARS,
    private val onCaptureTabChanged: (String, String) -> Unit = { _, _ -> },
) {
    init {
        require(maxToolResultChars > 0) { "maxToolResultChars must be positive" }
    }

    suspend fun execute(run: AiRun, call: LlmToolCall): AiToolExecutionResult {
        val arguments = parseArguments(call.name, call.argumentsJson)
            ?: return rejectMalformedArguments(run, call)
        return execute(run, call, arguments)
    }

    suspend fun executeManaged(run: AiRun, name: String, arguments: Map<String, Any?>): AiToolExecutionResult =
        execute(run, LlmToolCall("managed-${UUID.randomUUID()}", name, "{}"), arguments)

    private suspend fun execute(
        run: AiRun,
        call: LlmToolCall,
        arguments: Map<String, Any?>,
    ): AiToolExecutionResult {
        run.emit(AiRunEvent.ToolRequested(call))
        // Reserve before any confirmation or gateway access. This is the shared enforcement point
        // for direct API providers and managed Codex/Claude MCP sessions, which can call from
        // different threads.
        val budgetDecision = run.toolCallBudget.tryConsume(call.name)
        if (!budgetDecision.allowed) {
            val result = AiToolExecutionResult.error(
                run.toolCallBudget.rejectionMessage(budgetDecision.isNotesWrite, budgetDecision.snapshot),
            ).withBudgetFooter(run.toolCallBudget.resultFooter(budgetDecision.snapshot))
            return complete(
                run,
                call,
                result,
                run.toolCallBudget.recordResult(result.returnedChars, result.truncated),
            )
        }
        // The in-app panel is always tied to the tab that created the run. External MCP clients
        // remain explicitly multi-tab; only managed account-agent sessions take this path.
        //
        // In-app runs (direct-API providers via AiAgentRunner, and managed account agents via
        // ManagedMcpRunRegistry) never show a device-approval card: the user's own prompt that
        // started this run is the authorization to view and control the bound capture's device.
        // Only external MCP clients still gate device tools behind a per-session approval — see
        // ControlServer.executeExternalDeviceTool / AppState.executeExternalDeviceAiAction, which
        // this coordinator is never used for.
        val hostId = (arguments["tabId"] as? String)?.takeIf { call.name in NOTE_CONTENT_TOOL_NAMES && it.startsWith(SHARED_NOTE_ID_PREFIX) }
        if (hostId != null && !toolGateway.isSharedNoteMember(hostId, run.tabId)) {
            val result = AiToolExecutionResult.error("Shared note $hostId is unavailable to the tab for this run.")
            return completeCountedResult(run, call, result)
        }
        val prepared = prepareCallArguments(run, call, arguments, hostId)
        when (awaitConfirmationIfRequired(run, call, prepared.arguments)) {
            ConfirmationOutcome.ACCEPTED -> Unit
            ConfirmationOutcome.DECLINED ->
                return completeCountedResult(run, call, AiToolExecutionResult.error("The user declined this action; no changes were made."))
            ConfirmationOutcome.TIMED_OUT -> {
                run.emit(AiRunEvent.Status("Confirmation for ${call.name} timed out and was denied."))
                return completeCountedResult(run, call, AiToolExecutionResult.error(CONFIRMATION_TIMED_OUT_MESSAGE))
            }
        }

        val result = try {
            if (hostId != null && !toolGateway.isSharedNoteMember(hostId, run.tabId)) {
                return completeCountedResult(run, call, AiToolExecutionResult.error("Shared note $hostId is unavailable to the tab for this run."))
            }
            run.emit(AiRunEvent.ToolExecutionStarted(call))
            val rawResult = toolGateway.executeSuspending(call.name, prepared.arguments, inAppTabId = run.tabId)
            AiToolExecutionResult.from(rawResult, maxToolResultChars, AiEvidenceExtractor.from(call.name, rawResult))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AiToolExecutionResult.error("Tool '${call.name}' failed: ${error.message ?: "unexpected error"}")
        }
        updateDeviceStateAfterExecution(run, call, prepared.deviceScoped, result)
        return completeCountedResult(run, call, result)
    }

    /** Resolves the arguments actually sent to the gateway: `tabId` pinning for device/tab-scoped
     *  tools, and `deviceSerial` auto-fill/invalidation for the run's currently bound device. */
    private fun prepareCallArguments(run: AiRun, call: LlmToolCall, arguments: Map<String, Any?>, hostId: String?): PreparedCall {
        val deviceScoped = call.name in DEVICE_CAPTURE_TOOL_NAMES
        val requestedDeviceSerial = (arguments["deviceSerial"] as? String)?.trim()?.takeIf(String::isNotBlank)
        if (
            call.name == "start_device_capture" && requestedDeviceSerial != null &&
            run.deviceBoundSerial != null && requestedDeviceSerial != run.deviceBoundSerial
        ) {
            // Switching devices drops the serial this run auto-fills into later device calls; a
            // successful start below re-binds it to whichever device actually started.
            run.deviceBoundSerial = null
        }
        val pinnedArguments = when {
            deviceScoped -> arguments + ("tabId" to run.deviceCaptureTabId)
            // An in-app run is pinned to its own tab: a shared note's log rows come from that tab, whatever sourceTabId the model sent.
            call.name == "add_log_note" && hostId != null -> arguments + ("tabId" to hostId) + ("sourceTabId" to run.tabId)
            call.name in NOTE_CONTENT_TOOL_NAMES -> arguments + ("tabId" to (hostId ?: run.tabId))
            call.name in TAB_SCOPED_TOOL_NAMES || (call.name == "resolve_log_source" && "tabId" in arguments) ->
                arguments + ("tabId" to run.tabId)
            else -> arguments
        }
        val finalArguments = if (
            call.name == "start_device_capture" && requestedDeviceSerial == null && run.deviceBoundSerial != null
        ) {
            pinnedArguments + ("deviceSerial" to run.deviceBoundSerial)
        } else {
            pinnedArguments
        }
        return PreparedCall(deviceScoped, finalArguments)
    }

    /** How a CONFIRMATION_REQUIRED tool's card ended: the user accepted it, declined it, or (only when the run
     *  has a confirmation timeout) nobody answered in time, which counts as a denial. */
    private enum class ConfirmationOutcome { ACCEPTED, DECLINED, TIMED_OUT }

    /** ACCEPTED when no card was needed or the user accepted it. */
    private suspend fun awaitConfirmationIfRequired(run: AiRun, call: LlmToolCall, arguments: Map<String, Any?>): ConfirmationOutcome {
        if (toolGateway.actionPolicy(call.name, arguments) != IndagiumToolActionPolicy.CONFIRMATION_REQUIRED) return ConfirmationOutcome.ACCEPTED
        val confirmation = AiToolConfirmation(
            id = UUID.randomUUID().toString(),
            call = call,
            description = toolGateway.confirmationDescription(call.name) ?: confirmationDescription(call.name),
        )
        val decision = CompletableDeferred<Boolean>()
        run.confirmations[confirmation.id] = decision
        run.emit(AiRunEvent.ConfirmationRequired(confirmation))
        return try {
            val timeoutMs = run.confirmationTimeoutMs
            val answer = if (timeoutMs == null) decision.await() else withTimeoutOrNull(timeoutMs) { decision.await() }
            when (answer) {
                true -> ConfirmationOutcome.ACCEPTED
                false -> ConfirmationOutcome.DECLINED
                null -> ConfirmationOutcome.TIMED_OUT
            }
        } finally {
            run.confirmations.remove(confirmation.id, decision)
        }
    }

    /** Post-execution device bookkeeping: follow a capture replacement to its new tab, bind the
     *  device serial a call resolved (once per run), and drop it again on a disconnect-shaped
     *  failure so a later call doesn't auto-fill a stale one. */
    private fun updateDeviceStateAfterExecution(run: AiRun, call: LlmToolCall, deviceScoped: Boolean, result: AiToolExecutionResult) {
        val resultMap = result.raw as? Map<*, *>
        if (call.name == "start_device_capture") {
            (resultMap?.get("tabId") as? String)?.takeIf(String::isNotBlank)?.let { newTabId ->
                val previousTabId = run.deviceCaptureTabId
                if (newTabId != previousTabId) {
                    // A start after stop_device_capture also returns a new tab even when
                    // newCapture=false. Move the active conversation before returning to the
                    // model so the visible sidebar, retained transcript, and subsequent
                    // tab-scoped tools follow whichever capture was actually started.
                    onCaptureTabChanged(previousTabId, newTabId)
                    run.tabId = newTabId
                    run.context = AiInvestigationContext(newTabId, isDeviceCapture = true)
                }
                run.deviceCaptureTabId = newTabId
            }
        }
        (resultMap?.get("deviceSerial") as? String)?.takeIf(String::isNotBlank)?.let { returnedSerial ->
            if (run.deviceBoundSerial == null) run.deviceBoundSerial = returnedSerial
        }
        val deviceFailure = (resultMap?.get("error") as? String).orEmpty().lowercase()
        if (deviceScoped && listOf("disconnected", "not connected", "no longer live", "no active session").any(deviceFailure::contains)) {
            run.deviceBoundSerial = null
        }
    }

    private data class PreparedCall(val deviceScoped: Boolean, val arguments: Map<String, Any?>)

    private suspend fun rejectMalformedArguments(run: AiRun, call: LlmToolCall): AiToolExecutionResult {
        run.emit(AiRunEvent.ToolRequested(call))
        val budgetDecision = run.toolCallBudget.tryConsume(call.name)
        if (!budgetDecision.allowed) {
            val result = AiToolExecutionResult.error(
                run.toolCallBudget.rejectionMessage(budgetDecision.isNotesWrite, budgetDecision.snapshot),
            ).withBudgetFooter(run.toolCallBudget.resultFooter(budgetDecision.snapshot))
            return complete(run, call, result, run.toolCallBudget.recordResult(result.returnedChars, result.truncated))
        }
        return completeCountedResult(run, call, AiToolExecutionResult.error("Tool arguments must be a JSON object."))
    }

    private suspend fun completeCountedResult(
        run: AiRun,
        call: LlmToolCall,
        result: AiToolExecutionResult,
    ): AiToolExecutionResult {
        // The warning depends only on consumed calls, so determine it before recording this
        // response's diagnostics; the returned-character metric includes the warning itself.
        val withFooter = result.withBudgetFooter(run.toolCallBudget.resultFooter(run.toolCallBudget.snapshot()))
        return complete(
            run,
            call,
            withFooter,
            run.toolCallBudget.recordResult(withFooter.returnedChars, withFooter.truncated),
        )
    }

    private suspend fun complete(
        run: AiRun,
        call: LlmToolCall,
        result: AiToolExecutionResult,
        snapshot: AiToolBudgetSnapshot,
    ): AiToolExecutionResult {
        run.emit(AiRunEvent.ToolCompleted(call, result.preview, result.truncated, result.evidence, snapshot, result.returnedChars))
        return result
    }

    private fun parseArguments(toolName: String, rawArguments: String): Map<String, Any?>? = try {
        val declared = toolGateway.tools.firstOrNull { it.name == toolName }?.schema?.properties
        json.parseToJsonElement(rawArguments).jsonObject.toKotlinMap(declared)
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.toKotlinMap(declared: JsonObject?): Map<String, Any?> =
        entries.associate { (key, value) -> key to value.toKotlinValue(declared?.get(key) as? JsonObject) }

    private fun JsonElement.toKotlinValue(declared: JsonObject?): Any? = when (this) {
        JsonNull -> null
        is JsonObject -> toKotlinMap(declared?.get("properties") as? JsonObject)
        is JsonArray -> map { it.toKotlinValue(declared?.get("items") as? JsonObject) }
        is JsonPrimitive -> if (isString) quotedValue(declared) else booleanOrNull ?: doubleOrNull ?: content
    }

    /** A quoted value stays text ("404", "true", "1e5") unless the tool declares a number or boolean there: some models quote those. */
    private fun JsonPrimitive.quotedValue(declared: JsonObject?): Any = when ((declared?.get("type") as? JsonPrimitive)?.content) {
        "integer", "number" -> doubleOrNull?.takeIf { it.isFinite() } ?: content
        "boolean" -> booleanOrNull ?: content
        else -> content
    }

    private fun confirmationDescription(toolName: String): String = when (toolName) {
        "open_log_file", "split_log_file" -> "Open or split a log file"
        "close_tab", "merge_tabs" -> "Change open log tabs"
        "start_tailing", "stop_tailing" -> "Change live tailing"
        "reparse_tab_with_log_format_profile" -> "Reparse the run's source log in a new tab"
        "export_analysis", "export_filtered_log" -> "Write an export file"
        "save_annotations", "load_annotations" -> "Save or load annotation files"
        "clear_all_notes" -> "Clear all Notes sections and annotation blocks"
        "create_shared_note", "set_shared_note_members" -> "Share a note or change which tabs share it"
        "delete_test_suite", "delete_test_case", "delete_test_script" -> "Delete AI test-suite data"
        "import_test_suite", "export_test_suite" -> "Read or write a test-suite file"
        "set_edition" -> "Switch the edition used for test-suite limits"
        "try_test_script" -> "Run a test script on this computer or a device"
        "run_test_suite" -> "Start an AI test run that drives devices and may run scripts"
        "cancel_test_run" -> "Cancel a running AI test run"
        "send_issue_to_tracker", "create_issue_from_step" -> "Send an issue and its evidence to the issue tracker (an AI agent files it there)"
        else -> "Perform a confirmation-required action"
    }

    private companion object {
        const val DEFAULT_MAX_TOOL_RESULT_CHARS = 12_000
        const val CONFIRMATION_TIMED_OUT_MESSAGE = "No decision was made in time, so this action was denied; no changes were made."
        val NOTE_CONTENT_TOOL_NAMES = setOf(
            "get_issue_description",
            "get_annotation_sections", "get_annotation_blocks", "append_annotation_section", "set_annotation_section",
            "add_text_note", "add_log_note", "add_image_note", "update_note_block", "update_note_caption", "move_note_block",
            "delete_note_block", "clear_all_notes", "export_analysis", "save_annotations", "load_annotations", "set_case_metadata",
        )
        val TAB_SCOPED_TOOL_NAMES = setOf(
            "build_sequence_diagram",
            "close_tab", "get_filter", "set_filter", "get_visible_lines", "get_line_context",
            "select_lines", "get_selection", "toggle_group", "expand_all", "collapse_all",
            "get_tags", "get_packages", "get_log_composition", "get_crash_sites",
            "export_filtered_log", "apply_filter_preset", "start_tailing", "stop_tailing", "reparse_tab_with_log_format_profile",
            // search_similar_cases/get_case are deliberately NOT pinned — search_similar_cases is
            // tab-independent (it searches the whole notes corpus) and get_case takes a case `id`,
            // not a tabId, so pinning either would silently inject an unused/wrong argument.
        )

        // Tab-pinned for in-app runs: the coordinator always injects the run's bound capture tab
        // as `tabId` for these, so the model never has to (and can't accidentally target another
        // tab). Kept in sync with ControlServer's DEVICE_CAPTURE_MCP_INSTRUCTIONS/handler set.
        val DEVICE_CAPTURE_TOOL_NAMES = setOf(
            "start_device_capture", "get_device_screen", "device_tap", "device_swipe", "device_key", "device_text",
            "stop_device_capture", "mark_device_issue", "export_capture_snapshot", "capture_device_screenshot",
            "device_launch_app", "list_device_apps", "device_open_url", "get_device_capture_status",
            "get_device_log_settings", "set_device_log_settings",
        )
        val json = Json { ignoreUnknownKeys = true }
    }
}

internal data class AiToolExecutionResult(
    val content: String,
    val preview: String,
    val truncated: Boolean,
    val evidence: List<AiEvidence> = emptyList(),
    // The un-stringified tool result (a Map, for every existing tool), kept alongside `content`
    // so a caller that needs the original shape — e.g. ControlServer.managedMcpServer's
    // get_video_frame special-case, which needs the real imageBase64/mimeType values rather than
    // their Map.toString() rendering — doesn't have to re-parse `content`. Null for `error()`
    // results, where there is no underlying tool value.
    val raw: Any? = null,
    val images: List<LlmImage> = emptyList(),
) {
    val returnedChars: Int get() = content.length

    fun withBudgetFooter(footer: String?): AiToolExecutionResult =
        if (footer == null) this else copy(content = content + footer, preview = preview + footer)

    companion object {
        fun from(value: Any?, maxChars: Int, evidence: List<AiEvidence>): AiToolExecutionResult {
            val valueMap = value as? Map<*, *>
            val imageBase64 = valueMap?.get("imageBase64") as? String
            val mimeType = valueMap?.get("mimeType") as? String ?: "image/png"
            val displayValue = if (imageBase64 != null) valueMap.minus("imageBase64") else value
            val rendered = displayValue?.toString() ?: "null"
            val images = imageBase64?.let { listOf(LlmImage(it, mimeType)) }.orEmpty()
            return if (rendered.length <= maxChars) {
                AiToolExecutionResult(rendered, rendered, truncated = false, evidence = evidence, raw = value, images = images)
            } else {
                val notice = "\n\n[Tool result truncated to $maxChars characters by Indagium.]"
                val bounded = rendered.take((maxChars - notice.length).coerceAtLeast(0)) + notice
                AiToolExecutionResult(bounded, bounded, truncated = true, evidence = evidence, raw = value, images = images)
            }
        }

        fun error(message: String): AiToolExecutionResult = AiToolExecutionResult(message, message, truncated = false)
    }
}
