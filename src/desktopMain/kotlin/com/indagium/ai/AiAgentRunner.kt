package com.indagium.ai

import com.indagium.debug.IndagiumToolGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Session-only transcript for one log tab. It intentionally is not part of [com.indagium.model.LogTab]
 * or [com.indagium.ui.AppState], so neither autosave nor note export can retain an AI conversation.
 */
internal class AiSession internal constructor(@Volatile var tabId: String) {
    internal val messages = mutableListOf<LlmMessage>()
    internal var activeRun: AiRun? = null
    internal var lastPrompt: String? = null
    internal var lastContext: AiInvestigationContext = AiInvestigationContext(tabId)

    /**
     * The Claude Code CLI's own session id for this tab, so a follow-up request in the same tab
     * resumes the prior conversation (`--resume`) instead of starting a blank one with no memory
     * of what was already investigated. Independent of [messages], which only the HTTP-endpoint
     * provider path uses; unaffected by switching to a different provider and back.
     */
    internal var claudeCodeSessionId: String? = null

    /**
     * Workspace directory backing [claudeCodeSessionId]. Claude Code's `--resume` looks up a
     * session by *project directory* (its own on-disk session store is keyed by cwd), not by id
     * alone - resuming from a different directory than the session was created in fails with "No
     * conversation found". So unlike Codex (a fresh, immediately-deleted temp dir per call is
     * fine), this one has to survive and be reused across follow-ups in the same tab. Deleted by
     * [AiSessionRegistry] once this session itself is discarded (tab closed, or app shutdown).
     */
    internal var claudeCodeWorkspace: Path? = null

    internal fun deleteClaudeCodeWorkspace() {
        val workspace = claudeCodeWorkspace ?: return
        claudeCodeWorkspace = null
        runCatching {
            Files.walk(workspace).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }

    private val _runs = ArrayDeque<AiRun>()

    /** Completed, failed, cancelled, and active requests for this tab during the current launch. */
    val runs: List<AiRun>
        get() = _runs.toList()

    internal fun retain(run: AiRun) {
        _runs += run
        while (_runs.size > MAX_RETAINED_RUNS) _runs.removeFirst()
    }

    /**
     * Removes the last attempted exchange so Retry sends the same prompt once, rather than
     * appending a duplicate user message to an incomplete or failed conversation.
     */
    internal fun prepareRetry(): String? {
        val userIndex = messages.indexOfLast { it.role == LlmRole.USER }
        val prompt = messages.getOrNull(userIndex)?.content ?: lastPrompt
        if (userIndex >= 0) {
            while (messages.size > userIndex) messages.removeLast()
            // The budget guidance added right before the question goes too; the retry adds its own.
            if (messages.lastOrNull()?.role == LlmRole.SYSTEM) messages.removeLast()
        }
        return prompt?.takeIf { it.isNotBlank() }
    }

    private companion object {
        // This bounds the session-only transcript by requests while preserving every event for each
        // retained run. A user can still clear the registry explicitly when closing a tab.
        const val MAX_RETAINED_RUNS = 50
    }
}

/** Holds the current-launch, tab-scoped sessions. This registry owns no persisted state. */
internal class AiSessionRegistry {
    private val sessions = ConcurrentHashMap<String, AiSession>()

    @Synchronized
    fun sessionFor(tabId: String): AiSession = sessions.computeIfAbsent(tabId, ::AiSession)

    /** Moves the current-launch conversation with a run that replaces its live capture tab. */
    @Synchronized
    fun transfer(fromTabId: String, toTabId: String): AiSession? {
        if (fromTabId == toTabId) return sessions[fromTabId]
        val session = sessions[fromTabId] ?: return null
        val collision = sessions[toTabId]
        if (collision != null && collision !== session) {
            check(collision.activeRun == null && collision.runs.isEmpty() && collision.messages.isEmpty()) {
                "The destination tab already has an AI conversation."
            }
            sessions.remove(toTabId, collision)
        }
        sessions.remove(fromTabId, session)
        session.tabId = toTabId
        session.lastContext = AiInvestigationContext(toTabId, isDeviceCapture = true)
        session.activeRun?.let { run ->
            run.tabId = toTabId
            run.context = AiInvestigationContext(toTabId, isDeviceCapture = true)
        }
        sessions[toTabId] = session
        return session
    }

    fun remove(tabId: String) {
        sessions.remove(tabId)?.let { session ->
            session.activeRun?.cancel()
            session.deleteClaudeCodeWorkspace()
        }
    }

    fun clear() {
        sessions.values.forEach {
            it.activeRun?.cancel()
            it.deleteClaudeCodeWorkspace()
        }
        sessions.clear()
    }
}

/** One ephemeral user request running inside an [AiSession]. */
internal class AiRun internal constructor(
    val id: String = UUID.randomUUID().toString(),
    @Volatile var tabId: String,
    val userPrompt: String = "",
    @Volatile var context: AiInvestigationContext = AiInvestigationContext(tabId),
    maxToolCalls: Int = com.indagium.model.DEFAULT_AI_MAX_TOOL_ROUNDS,
    val sentAt: Long = System.currentTimeMillis(),
    /** Tools that never spend this run's call budget (see [AiToolCallBudget]); none by default. */
    freeTools: Set<String> = emptySet(),
    /** When set, a confirmation card nobody answered within this many milliseconds counts as denied; null waits indefinitely. */
    val confirmationTimeoutMs: Long? = null,
    /** The clock of every timestamp this run records (events, first response, completion); a test injects a ticking one. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _events = MutableSharedFlow<AiRunEvent>(replay = EVENT_REPLAY, extraBufferCapacity = EVENT_BUFFER)
    private val _history = mutableListOf<AiRunEvent>()
    private val historyTimes = mutableListOf<Long>()
    private val _modelResponseTimes = mutableListOf<Long>()
    internal val confirmations = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    internal val toolCallBudget = AiToolCallBudget(maxToolCalls, freeTools)
    internal var job: Job? = null

    /** The device serial this run's device tools are currently bound to, so a follow-up call that
     *  omits `deviceSerial` reuses the same device instead of re-resolving it. Cleared when the
     *  device is switched or disconnects; re-bound from the next successful device tool result. */
    @Volatile internal var deviceBoundSerial: String? = null

    @Volatile internal var deviceCaptureTabId: String = tabId

    /** Time this run was created: the start every duration of [aiRunTiming] is measured from. */
    val createdAt: Long = clock()

    /** Time of the first model-originated event (a reply or a tool call), if any yet. */
    var firstResponseAt: Long? = null
        private set

    /** Time this run reached a terminal state (done, error, or cancelled), if any yet. */
    var completedAt: Long? = null
        private set

    /**
     * Time the agent was ready to take its prompt, if it said so: an account agent whose process and managed MCP server are up
     * ([markAgentReady]), or an in-app model whose first request is about to go out. Null for a run that never got there.
     */
    @Volatile
    var agentReadyAt: Long? = null
        private set

    /**
     * True when this run's agent was already running before the run began: a judge that took over a kept Codex process (see
     * [CodexJudgeHost]), so its startup does not include launching one. False for every run that started its own agent.
     */
    @Volatile
    internal var agentReused: Boolean = false

    val events: SharedFlow<AiRunEvent> = _events.asSharedFlow()

    /** Full event history for this retained, current-launch run; not limited by SharedFlow replay. */
    val history: List<AiRunEvent>
        get() = synchronized(_history) { _history.toList() }

    /** The same events as [history], each with the time it was emitted ([clock] at the moment of [emit], not of any later read). */
    val timedHistory: List<TimedAiRunEvent>
        get() = synchronized(_history) { _history.mapIndexed { index, event -> TimedAiRunEvent(event, historyTimes[index]) } }

    /** When each model response of this run completed, oldest first (see [markModelResponse]). */
    val modelResponseTimes: List<Long>
        get() = synchronized(_history) { _modelResponseTimes.toList() }

    /** The run's clock now. */
    fun now(): Long = clock()

    /** The agent can take its prompt now. Only the first call counts. */
    internal fun markAgentReady() {
        if (agentReadyAt == null) agentReadyAt = clock()
    }

    /** One model response has completed (an in-app model's stream ended, Codex reported token usage, Claude Code finished a turn). */
    internal fun markModelResponse() {
        synchronized(_history) { _modelResponseTimes += clock() }
    }

    /** The number of user decisions still blocking this run. */
    val pendingConfirmationCount: Int get() = confirmations.size

    fun isConfirmationPending(confirmationId: String): Boolean = confirmations.containsKey(confirmationId)

    internal suspend fun emit(event: AiRunEvent) {
        // Stamped under the lock that orders the history, so the times never run backwards along it.
        val at = synchronized(_history) {
            clock().also {
                _history += event
                historyTimes += it
            }
        }
        if (firstResponseAt == null && (
                event is AiRunEvent.AssistantDelta || event is AiRunEvent.AgentProgress || event is AiRunEvent.ToolRequested
            )
        ) {
            firstResponseAt = at
        }
        if (completedAt == null && (event is AiRunEvent.Done || event is AiRunEvent.Error || event == AiRunEvent.Cancelled)) {
            completedAt = at
        }
        _events.emit(event)
    }

    fun cancel() {
        confirmations.values.forEach { confirmation -> confirmation.cancel() }
        confirmations.clear()
        job?.cancel()
    }

    private companion object {
        const val EVENT_REPLAY = 32
        const val EVENT_BUFFER = 64
    }
}

/** An [AiRunEvent] with the time [AiRun.emit] took it in. */
internal data class TimedAiRunEvent(val event: AiRunEvent, val at: Long)

/** UI-neutral trace of an agent request. Task 05 renders these events in the sidebar. */
internal sealed interface AiRunEvent {
    data class Status(val text: String) : AiRunEvent

    /** A user-visible agent update emitted before the final response; rendered in Investigation. */
    data class AgentProgress(val text: String) : AiRunEvent

    data class AssistantDelta(val text: String) : AiRunEvent

    data class ToolRequested(val call: LlmToolCall) : AiRunEvent

    /** Emitted once when the actual gateway handler is entered; denied and over-budget requests are not counted. */
    data class ToolExecutionStarted(val call: LlmToolCall) : AiRunEvent

    /** Marks an API request whose usage may or may not arrive before the stream ends. */
    data class UsageRequestStarted(val requestId: String) : AiRunEvent

    data class ToolCompleted(
        val call: LlmToolCall,
        val resultPreview: String,
        val resultTruncated: Boolean,
        val evidence: List<AiEvidence> = emptyList(),
        val budget: AiToolBudgetSnapshot,
        val resultChars: Int,
    ) : AiRunEvent

    data class ConfirmationRequired(val confirmation: AiToolConfirmation) : AiRunEvent

    /** Forwarded from the active provider when it reports usage. */
    data class Usage(
        val inputTokens: Long?,
        val outputTokens: Long?,
        val totalTokens: Long?,
        val cachedInputTokens: Long? = null,
        val cachedInputIncludedInInput: Boolean? = true,
        val reasoningOutputTokens: Long? = null,
        val cacheCreationInputTokens: Long? = null,
        /** Identifies a provider request for providers that send cumulative snapshots during a stream. */
        val requestId: String? = null,
        val aggregation: AiUsageAggregation = AiUsageAggregation.REQUEST_SNAPSHOT,
    ) : AiRunEvent

    data class Error(val message: String) : AiRunEvent

    data object Cancelled : AiRunEvent

    data object Done : AiRunEvent
}

internal data class AiToolConfirmation(
    val id: String,
    val call: LlmToolCall,
    val description: String,
)

/**
 * A bounded, provider-neutral model -> tool -> model loop.
 *
 * It never routes through Indagium's HTTP MCP server: [toolGateway] directly invokes the same
 * transport-neutral operations used by the MCP adapter. Tools classified as destructive pause
 * before the gateway is touched, and a UI must explicitly resolve that pause.
 */
internal class AiAgentRunner(
    private val provider: LlmProvider,
    private val toolGateway: IndagiumToolGateway,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob()),
    private val maxToolRounds: Int = MAX_TOOL_ROUNDS,
    private val maxToolResultChars: Int = MAX_TOOL_RESULT_CHARS,
    private val onCaptureTabChanged: (String, String) -> Unit = { _, _ -> },
    /** The clock of the runs this runner starts (see [AiRun]); a test injects a ticking one. */
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    init {
        require(maxToolRounds > 0) { "maxToolRounds must be positive" }
        require(maxToolResultChars > 0) { "maxToolResultChars must be positive" }
    }

    private val toolExecutor = AiToolExecutionCoordinator(toolGateway, maxToolResultChars, onCaptureTabChanged)

    fun start(
        session: AiSession,
        model: String,
        prompt: String,
        systemPrompt: String? = null,
        context: AiInvestigationContext = AiInvestigationContext(session.tabId),
        reasoningEffort: String? = null,
        /** Tools that never spend the call budget; empty for the sidebar. */
        freeTools: Set<String> = emptySet(),
        /** A confirmation card nobody answers within this many ms counts as denied; null (the sidebar) waits indefinitely. */
        confirmationTimeoutMs: Long? = null,
        /** Replaces the budget sentence of the system prompt (an AI test run is not about notes); null keeps the default. */
        budgetGuidance: ((AiRun) -> String)? = null,
        /** Images attached to the first user message (a judge's screenshots), so the model has them before its first reply. */
        images: List<LlmImage> = emptyList(),
        /** Called after a successful first provider response confirms it received the user message and its images. */
        onImagesDelivered: (Boolean) -> Unit = {},
    ): AiRun {
        require(prompt.isNotBlank()) { "AI prompt must not be blank" }
        require(context.tabId == session.tabId) { "AI context must belong to the session tab." }
        val replaced = session.activeRun?.also { it.cancel() }
        val run = AiRun(
            tabId = session.tabId,
            userPrompt = prompt,
            context = context,
            maxToolCalls = maxToolRounds,
            freeTools = freeTools,
            confirmationTimeoutMs = confirmationTimeoutMs,
            clock = clock,
        )
        session.lastPrompt = prompt
        session.lastContext = context
        session.activeRun = run
        session.retain(run)
        run.job = scope.launch {
            try {
                // A replaced run still has to add its messages to the history this one continues.
                replaced?.job?.join()
                runLoop(session, run, model, prompt, systemPrompt, reasoningEffort, budgetGuidance, images, onImagesDelivered)
            } catch (_: CancellationException) {
                run.emit(AiRunEvent.Cancelled)
            } finally {
                run.confirmations.values.forEach { it.cancel() }
                run.confirmations.clear()
                run.deviceBoundSerial = null
                if (session.activeRun === run) session.activeRun = null
            }
        }
        return run
    }

    /** Returns false if the run ended/cancelled, or if this confirmation is no longer pending. */
    fun resolveConfirmation(run: AiRun, confirmationId: String, accepted: Boolean): Boolean {
        val deferred = run.confirmations.remove(confirmationId) ?: return false
        return deferred.complete(accepted)
    }

    fun cancel(run: AiRun) = run.cancel()

    override fun close() {
        scope.cancel()
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun runLoop(
        session: AiSession,
        run: AiRun,
        model: String,
        prompt: String,
        systemPrompt: String?,
        reasoningEffort: String?,
        budgetGuidance: ((AiRun) -> String)?,
        images: List<LlmImage>,
        onImagesDelivered: (Boolean) -> Unit,
    ) {
        val conversation = session.messages.toMutableList()
        val initialMessageCount = session.messages.size
        var imageDeliveryReported = false
        if (conversation.isEmpty() && !systemPrompt.isNullOrBlank()) {
            conversation += LlmMessage(LlmRole.SYSTEM, systemPrompt)
        }
        // This is independent of the caller's provider: managed Codex/Claude MCP calls consume
        // the same per-run budget in AiToolExecutionCoordinator.
        conversation += LlmMessage(LlmRole.SYSTEM, budgetGuidance?.invoke(run) ?: run.toolCallBudget.initialGuidance())
        conversation += LlmMessage(LlmRole.USER, prompt, images = images)

        try {
            // An in-app model has no process or MCP server to start: it is ready as soon as the first request can go out.
            run.markAgentReady()
            while (true) {
                run.emit(AiRunEvent.Status(if (run.toolCallBudget.snapshot().totalUsed == 0) "Generating response…" else "Continuing investigation…"))
                val assistantText = StringBuilder()
                val toolCalls = mutableListOf<LlmToolCall>()
                val blocks = mutableListOf<LlmAssistantBlock>()
                var completed = false
                var failed = false
                var assistantRecorded = false
                var textStart = 0
                val requestId = UUID.randomUUID().toString()

                // The text streamed since the last other block becomes one block of its own.
                fun closeTextBlock() {
                    if (assistantText.length > textStart) blocks += LlmAssistantBlock.Text(assistantText.substring(textStart))
                    textStart = assistantText.length
                }

                fun recordAssistantMessage() {
                    closeTextBlock()
                    if (!assistantRecorded && blocks.isNotEmpty()) {
                        conversation += LlmMessage(
                            role = LlmRole.ASSISTANT,
                            content = assistantText.toString().ifBlank { null },
                            toolCalls = toolCalls,
                            blocks = blocks.toList(),
                        )
                        assistantRecorded = true
                    }
                }

                try {
                    run.emit(AiRunEvent.UsageRequestStarted(requestId))
                    provider.streamChat(
                        LlmRequest(
                            model = model,
                            messages = conversation,
                            tools = toolGateway.openAiFunctions(),
                            reasoningEffort = reasoningEffort?.takeIf(String::isNotBlank),
                        ),
                    ).collect { event ->
                        when (event) {
                            is LlmStreamEvent.TextDelta -> {
                                assistantText.append(event.text)
                                run.emit(AiRunEvent.AssistantDelta(event.text))
                            }

                            is LlmStreamEvent.ToolCall -> {
                                closeTextBlock()
                                toolCalls += event.call
                                blocks += LlmAssistantBlock.ToolUse(event.call)
                            }

                            is LlmStreamEvent.ReasoningComplete -> {
                                closeTextBlock()
                                blocks += LlmAssistantBlock.Reasoning(event.block)
                            }

                            is LlmStreamEvent.Error -> {
                                failed = true
                                run.emit(AiRunEvent.Error(event.message))
                            }

                            is LlmStreamEvent.Warning -> run.emit(AiRunEvent.Status(event.message))
                            LlmStreamEvent.Completed -> {
                                completed = true
                                run.markModelResponse()
                            }
                            is LlmStreamEvent.ToolCallDelta -> Unit // Provider-level detail is represented by ToolRequested below.
                            is LlmStreamEvent.Usage -> run.emit(
                                AiRunEvent.Usage(
                                    inputTokens = event.promptTokens,
                                    outputTokens = event.completionTokens,
                                    totalTokens = event.totalTokens,
                                    cachedInputTokens = event.cachedInputTokens,
                                    cachedInputIncludedInInput = event.cachedInputIncludedInPrompt,
                                    reasoningOutputTokens = event.reasoningOutputTokens,
                                    cacheCreationInputTokens = event.cacheCreationInputTokens,
                                    requestId = requestId,
                                    aggregation = AiUsageAggregation.REQUEST_SNAPSHOT,
                                ),
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    recordAssistantMessage()
                    throw cancelled
                }

                recordAssistantMessage()
                if (failed) return
                if (!completed) {
                    run.emit(AiRunEvent.Error("Model stream ended before completion."))
                    return
                }

                if (!imageDeliveryReported && images.isNotEmpty()) {
                    onImagesDelivered(true)
                    imageDeliveryReported = true
                }

                if (toolCalls.isEmpty()) {
                    run.emit(AiRunEvent.Done)
                    return
                }

                toolCalls.forEach { call ->
                    val result = toolExecutor.execute(run, call)
                    conversation += LlmMessage(
                        LlmRole.TOOL,
                        content = result.content,
                        toolCallId = call.id,
                        images = result.images,
                    )
                }
            }
        } finally {
            conversation += conversation.missingToolResults()
            session.messages += conversation.drop(initialMessageCount)
        }
    }

    /**
     * Results for the tool calls a stopped or failed run left open. Providers reject a conversation with an unanswered call,
     * so without them every later question in the chat would fail.
     */
    private fun List<LlmMessage>.missingToolResults(): List<LlmMessage> {
        val turn = indexOfLast { it.role == LlmRole.ASSISTANT }
        if (turn < 0) return emptyList()
        val answered = drop(turn + 1).mapNotNull { it.toolCallId }.toSet()
        return this[turn].toolCalls.filterNot { it.id in answered }
            .map { LlmMessage(LlmRole.TOOL, content = UNANSWERED_TOOL_RESULT, toolCallId = it.id) }
    }

    private companion object {
        const val UNANSWERED_TOOL_RESULT = "The request was stopped before this call returned a result."
        const val MAX_TOOL_ROUNDS = com.indagium.model.DEFAULT_AI_MAX_TOOL_ROUNDS
        const val MAX_TOOL_RESULT_CHARS = 12_000
    }
}
