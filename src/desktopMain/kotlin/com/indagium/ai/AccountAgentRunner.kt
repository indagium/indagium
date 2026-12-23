package com.indagium.ai

import com.indagium.debug.ManagedMcpServerLease
import com.indagium.model.AiProviderKind
import com.indagium.model.AiProviderProfile
import com.indagium.utils.deleteTree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

/**
 * The one name under which the app's managed MCP server is registered with both Claude Code (as an
 * `mcpServers` key, see [AccountAgentRunner.runClaude]) and Codex (as `mcp_servers.<name>`, see
 * [codexManagedMcpConfig]). [decideCodexElicitation] compares an incoming elicitation's
 * `serverName` against this same constant to decide whether to auto-approve it - if a caller ever
 * renames one side without the other, that comparison silently stops matching by name (see that
 * function's doc for why the bug then hides behind its `_meta.codex_approval_kind` fallback).
 */
internal const val MANAGED_MCP_SERVER_NAME = "indagium"

/**
 * Runs a locally authenticated coding agent in an empty temporary workspace. The agent receives
 * log evidence only through its per-run managed MCP endpoint; it never receives app paths or a
 * source-folder mount.
 */
internal class AccountAgentRunner(
    private val managedMcpServerFactory: (AiRun) -> ManagedMcpServerLease,
    private val maxToolRounds: Int,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Claude Code's `--max-turns`; null (the sidebar) uses [maxToolRounds]. */
    private val maxTurns: Int? = null,
    /** The paragraph between the system prompt and the request: budget wording and the MCP-server rules. */
    private val promptPreamble: (AiRun) -> String = ::defaultAccountPromptPreamble,
    // Seams so the runner can be exercised without a real CLI; the defaults are the production behaviour.
    private val cliCheck: (AiProviderProfile) -> AccountCliCheck = { checkAccountCli(it) },
    private val claudeProcessFactory: ClaudeCodeProcessFactory = SystemClaudeCodeProcessFactory,
    private val codexLauncher: (List<String>, Map<String, String>, CoroutineScope) -> CodexAppServerClient =
        { command, environment, launchScope -> CodexAppServerClient.launch(command, environment, launchScope) },
    /** The clock of the runs this runner starts (see [AiRun]); a test injects a ticking one. */
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    fun start(
        session: AiSession,
        profile: AiProviderProfile,
        prompt: String,
        systemPrompt: String,
        context: AiInvestigationContext,
        /** Tools that never spend the call budget; empty for the sidebar. */
        freeTools: Set<String> = emptySet(),
        /** A confirmation nobody answers within this many ms counts as denied; null (the sidebar) waits indefinitely. */
        confirmationTimeoutMs: Long? = null,
        /** Images that go with [prompt] (a judge's screenshots); see [acceptsImagesUpFront]. */
        images: List<LlmImage> = emptyList(),
        /** The request to send instead when [images] cannot be attached (Codex could not write its image files); null keeps [prompt]. */
        promptWithoutImages: String? = null,
        /** Called once when initial images are attached, or when a Codex image-write fallback drops them. */
        onImagesDelivered: (Boolean) -> Unit = {},
    ): AiRun {
        require(profile.kind == AiProviderKind.CODEX_ACCOUNT || profile.kind == AiProviderKind.CLAUDE_CODE_ACCOUNT)
        require(prompt.isNotBlank()) { "AI prompt must not be blank" }
        session.activeRun?.cancel()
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
            val workspace = resolveAccountAgentWorkspace(session, profile.kind)
            var lease: ManagedMcpServerLease? = null
            try {
                run.emit(AiRunEvent.Status("Checking ${profile.kind.label}…"))
                cliCheck(profile).takeIf { !it.isReady }?.let { check ->
                    throw IllegalStateException(check.message)
                }
                lease = managedMcpServerFactory(run)
                run.emit(AiRunEvent.Status("Starting ${profile.kind.label}…"))
                when (profile.kind) {
                    AiProviderKind.CODEX_ACCOUNT -> {
                        runCodex(run, profile, AccountRequest(prompt, images, promptWithoutImages, onImagesDelivered), systemPrompt, workspace, lease)
                    }
                    AiProviderKind.CLAUDE_CODE_ACCOUNT -> runClaude(session, run, profile, prompt, images, systemPrompt, workspace, lease, onImagesDelivered)
                }
            } catch (_: CancellationException) {
                run.emit(AiRunEvent.Cancelled)
            } catch (error: Exception) {
                run.emit(AiRunEvent.Error(error.message ?: "Unable to start the account agent."))
            } finally {
                lease?.close()
                if (profile.kind != AiProviderKind.CLAUDE_CODE_ACCOUNT) deleteTree(workspace.toFile())
                run.confirmations.values.forEach { it.cancel() }
                run.confirmations.clear()
                run.deviceBoundSerial = null
                if (session.activeRun === run) session.activeRun = null
            }
        }
        return run
    }

    override fun close() {
        scope.cancel()
    }

    private suspend fun runCodex(
        run: AiRun,
        profile: AiProviderProfile,
        request: AccountRequest,
        systemPrompt: String,
        workspace: Path,
        lease: ManagedMcpServerLease,
    ) {
        val command = codexManagedCommand(profile.executablePath, lease.url)
        codexLauncher(command, codexManagedMcpEnvironment(lease.token), scope).use { client ->
            client.initialize(capabilities = codexManagedMcpCapabilities())
            val thread = client.startThread(codexManagedThreadOptions(profile, workspace))
            val turnEvents = CodexTurnEvents(client, run).also { it.bind(thread.id) }
            val events: Job = scope.launch { client.events.collect { event -> turnEvents.handle(event) } }
            try {
                val input = codexTurnInput(run, request, systemPrompt, promptPreamble(run), workspace)
                client.startTurn(
                    thread.id, input.text, profile.model.takeIf(String::isNotBlank), workspace.toString(),
                    profile.reasoningEffort.takeIf(String::isNotBlank), input.imagePaths,
                )
                turnEvents.terminal.await()
                run.emit(AiRunEvent.Done)
            } finally {
                events.cancel()
            }
        }
    }

    private suspend fun runClaude(
        session: AiSession,
        run: AiRun,
        profile: AiProviderProfile,
        prompt: String,
        images: List<LlmImage>,
        systemPrompt: String,
        workspace: Path,
        lease: ManagedMcpServerLease,
        onImagesDelivered: (Boolean) -> Unit,
    ) {
        var sawDelta = false
        var completed = false
        var imageDeliveryReported = false
        // Claude Code's print-mode protocol has no per-item id like Codex's app-server events, so
        // interim narration between tool calls (the "Let me start by...", "Now let me..." bursts)
        // would otherwise land in the same AssistantDelta stream as the true final answer, glued
        // together with no separator. Key the shared buffer by a turn counter bumped on each
        // TurnBoundary instead: every turn but the last becomes AgentProgress (Investigation panel),
        // and only the last turn's text becomes the Assistant answer - mirroring runCodex below.
        var turnIndex = 0
        val turnMessages = AgentTurnMessageBuffer()
        ClaudeCodeClient(claudeProcessFactory, LocalAccountCli.executable(profile.kind, profile.executablePath)).stream(
            ClaudeCodeRequest(
                prompt = accountPrompt(run, systemPrompt, prompt),
                mcpServers = mapOf(
                    MANAGED_MCP_SERVER_NAME to ClaudeCodeMcpServer(lease.url, mapOf("Authorization" to "Bearer ${lease.token}")),
                ),
                // Resumes the same tab's prior Claude Code session (if any) so a follow-up like "are
                // you sure?" is answered from real conversation memory instead of a blank session
                // that has to either re-investigate from scratch or admit it has no context.
                sessionId = session.claudeCodeSessionId,
                model = profile.model.takeIf(String::isNotBlank),
                maxTurns = maxTurns ?: maxToolRounds,
                workingDirectory = workspace,
                effort = profile.reasoningEffort.takeIf(String::isNotBlank),
                images = images,
            ),
        ).collect { event ->
            if (!imageDeliveryReported && images.isNotEmpty() && event !is ClaudeCodeEvent.Error) {
                onImagesDelivered(true)
                imageDeliveryReported = true
            }
            when (event) {
                is ClaudeCodeEvent.TextDelta -> {
                    sawDelta = true
                    turnMessages.append(turnIndex.toString(), event.text)?.let { text ->
                        run.emit(AiRunEvent.AgentProgress(text))
                    }
                }
                is ClaudeCodeEvent.TurnBoundary -> {
                    turnIndex++
                    run.markModelResponse()
                }
                is ClaudeCodeEvent.Final -> {
                    val finalText = turnMessages.finalText()
                    if (finalText != null) {
                        run.emit(AiRunEvent.AssistantDelta(finalText))
                    } else if (!sawDelta && event.text.isNotBlank()) {
                        run.emit(AiRunEvent.AssistantDelta(event.text))
                    }
                    event.usage?.let { usage ->
                        run.emit(
                            AiRunEvent.Usage(
                                inputTokens = usage.inputTokens,
                                outputTokens = usage.outputTokens,
                                totalTokens = listOf(usage.inputTokens, usage.outputTokens, usage.cacheCreationInputTokens, usage.cacheReadInputTokens)
                                    .takeIf { it.all { count -> count != null } }
                                    ?.fold(0L) { total, count -> if (total > Long.MAX_VALUE - count!!) Long.MAX_VALUE else total + count },
                                cachedInputTokens = usage.cacheReadInputTokens,
                                cachedInputIncludedInInput = false,
                                cacheCreationInputTokens = usage.cacheCreationInputTokens,
                                requestId = session.claudeCodeSessionId,
                                aggregation = AiUsageAggregation.RUN_CUMULATIVE,
                            ),
                        )
                    }
                    completed = true
                }
                is ClaudeCodeEvent.Error -> throw IllegalStateException(event.message)
                is ClaudeCodeEvent.SessionId -> {
                    // The CLI names its session in its first stream line: it is running and has loaded the managed MCP server.
                    run.markAgentReady()
                    session.claudeCodeSessionId = event.value
                }
            }
        }
        if (!completed) throw IllegalStateException("Claude Code ended before the response completed.")
        run.emit(AiRunEvent.Done)
    }

    private fun accountPrompt(run: AiRun, systemPrompt: String, prompt: String): String =
        accountPromptText(systemPrompt, promptPreamble(run), prompt)
}

/** The sidebar's wording: the MCP budget sentence plus the rule to use only the managed MCP server's tools. */
internal fun defaultAccountPromptPreamble(run: AiRun): String =
    "${run.toolCallBudget.initialGuidance()}\n\nYou have one MCP server named " +
        "$MANAGED_MCP_SERVER_NAME. Use only its tools for log, source, filter, " +
        "tab, device, or note evidence and actions. Do not use host shell/browser/desktop actions, " +
        "and do not inspect the local workspace; it is intentionally empty."

/**
 * The workspace directory an account-agent run should use as its `cwd`. Codex gets a fresh one
 * per call - it never resumes a prior thread (see [AccountAgentRunner]'s class doc) - which the
 * caller deletes once that call ends. Claude Code instead reuses and keeps the same tab-scoped
 * workspace across follow-ups, storing it on [session]: see [AiSession.claudeCodeWorkspace] for
 * why that's required for `--resume` to work at all.
 */
internal fun resolveAccountAgentWorkspace(session: AiSession, kind: AiProviderKind): Path =
    if (kind == AiProviderKind.CLAUDE_CODE_ACCOUNT) {
        session.claudeCodeWorkspace ?: Files.createTempDirectory("indagium-agent-").also { session.claudeCodeWorkspace = it }
    } else {
        Files.createTempDirectory("indagium-agent-")
    }

/** The app-server command line of a managed, evidence-only Codex run against the MCP server at [mcpUrl]. */
internal fun codexManagedCommand(executablePath: String, mcpUrl: String): List<String> =
    CodexAppServerClient.command(executablePath) +
        codexDisableUserServersConfig() +
        codexManagedToolRestrictionConfig() +
        codexManagedMcpConfig(mcpUrl)

/** The thread of a managed Codex run: kept nowhere, read-only in [workspace], asking only for MCP approvals. */
internal fun codexManagedThreadOptions(profile: AiProviderProfile, workspace: Path) = CodexThreadOptions(
    cwd = workspace.toString(),
    model = profile.model.takeIf(String::isNotBlank),
    approvalPolicy = codexManagedMcpApprovalPolicy(),
    sandbox = "read-only",
    ephemeral = true,
)

/**
 * Supplies the localhost MCP endpoint to Codex without placing its temporary bearer credential on
 * the command line. This matters for the Windows `codex.cmd` launcher: it reparses command-line
 * arguments, so a quoted `Bearer <token>` header can be split and mistaken for a subcommand.
 */
internal fun codexManagedMcpConfig(url: String): List<String> = listOf(
    "--config", "mcp_servers.$MANAGED_MCP_SERVER_NAME.url=\"$url\"",
    "--config", "mcp_servers.$MANAGED_MCP_SERVER_NAME.bearer_token_env_var=\"$CODEX_INDAGIUM_MCP_TOKEN_ENV\"",
    "--config", "mcp_servers.$MANAGED_MCP_SERVER_NAME.required=true",
)

/**
 * Lets Codex ask this host to approve calls to the per-run Indagium MCP server, but retains the
 * read-only sandbox and rejects every other approval category. The host only accepts the managed
 * server's elicitation in [decideCodexElicitation], and [AiToolExecutionCoordinator] still asks
 * the user before any sensitive Indagium operation.
 *
 * A blanket `never` policy used to work because older Codex versions still surfaced MCP tool-call
 * elicitations. Current versions reject the call before sending that request, so it prevents even
 * read-only evidence gathering.
 */
internal fun codexManagedMcpApprovalPolicy(): JsonObject = buildJsonObject {
    put("granular", buildJsonObject {
        put("mcp_elicitations", true)
        put("rules", false)
        put("sandbox_approval", false)
        put("request_permissions", false)
        put("skill_approval", false)
    })
}

/** Granular approval policies are an opt-in app-server capability. */
internal fun codexManagedMcpCapabilities(): JsonObject = buildJsonObject {
    put("experimentalApi", true)
}

internal fun codexManagedMcpEnvironment(token: String): Map<String, String> =
    mapOf(CODEX_INDAGIUM_MCP_TOKEN_ENV to token)

private const val CODEX_INDAGIUM_MCP_TOKEN_ENV = "INDAGIUM_MCP_TOKEN"

/** Restrict a managed evidence-only Codex run to its configured Indagium MCP server. These are
 * per-process CLI overrides; the user's persistent Codex configuration is never modified. */
internal fun codexManagedToolRestrictionConfig(): List<String> = listOf(
    "--config", "features.shell_tool=false",
    "--config", "features.unified_exec=false",
    "--config", "features.apps=false",
    "--config", "browser_use.default_origin_policy.access=\"deny\"",
)

/**
 * `--config mcp_servers.<name>.enabled=false` for every MCP server in the user's Codex config
 * except the per-run [MANAGED_MCP_SERVER_NAME] endpoint. Codex loads every server from
 * `~/.codex/config.toml` for any run it starts, and an OAuth-backed one (Figma, Xcode, ...) that
 * cannot authenticate in this non-interactive launch quits with an `Auth(AuthorizationRequired)`
 * transport error printed to stderr — harmless to the analysis, but alarming in the console. The
 * panel agent only needs [MANAGED_MCP_SERVER_NAME], so the rest are disabled for the launch while
 * the real config home (and its model / account settings) is left untouched. Returns empty when
 * the config is missing or unreadable.
 */
internal fun codexDisableUserServersConfig(
    configFile: Path? = codexConfigFile(),
): List<String> {
    val configText = runCatching { configFile?.takeIf(Files::isReadable)?.let(Files::readString) }.getOrNull()
        ?: return emptyList()
    return codexUserMcpServerNames(configText).flatMap { listOf("--config", "mcp_servers.$it.enabled=false") }
}

/** Distinct MCP server names declared in a Codex `config.toml`, excluding the managed [MANAGED_MCP_SERVER_NAME]. */
internal fun codexUserMcpServerNames(configText: String): Set<String> =
    Regex("""(?m)^\s*\[?mcp_servers\.([A-Za-z0-9_-]+)""")
        .findAll(configText)
        .map { it.groupValues[1] }
        .filter { it != MANAGED_MCP_SERVER_NAME }
        .toSet()

private fun codexConfigFile(): Path? {
    val home = System.getenv("CODEX_HOME")?.trim()?.takeIf(String::isNotBlank)?.let { Path.of(it) }
        ?: System.getProperty("user.home")?.takeIf(String::isNotBlank)?.let { Path.of(it, ".codex") }
    return home?.resolve("config.toml")
}

/** The reply to send back for a Codex `mcpServer/elicitation/request`, and what it means. */
internal data class CodexElicitationDecision(
    val isManagedServerApproval: Boolean,
    val response: JsonObject,
)

/**
 * Decides how to answer a Codex app-server `mcpServer/elicitation/request`. Captured params from a
 * real run look like:
 * ```
 * {"threadId":"...","turnId":"...","serverName":"indagium","mode":"form",
 *   "_meta":{"codex_approval_kind":"mcp_tool_call", ...},
 *   "message":"Allow the indagium MCP server to run tool \"list_tabs\"?", ...}
 * ```
 * This is a tool-call approval, not an OAuth prompt. When it is for the managed
 * [MANAGED_MCP_SERVER_NAME] server (identified by `serverName`, or by `_meta.codex_approval_kind`
 * only when the protocol omits the server name),
 * accept it and let the tool run — Indagium already gates destructive tools itself via
 * [AiToolExecutionCoordinator]. Any other server (e.g. an OAuth-backed integration from the user's
 * own `~/.codex/config.toml`) is declined; that server simply stays unavailable for this run
 * instead of aborting it.
 *
 * A supplied server name takes precedence over the generic MCP approval kind, so a request from
 * another server cannot be accepted just because it uses the same elicitation type. The name lives
 * in one shared constant with both CLI config sites to avoid drift.
 */
internal fun decideCodexElicitation(params: JsonObject): CodexElicitationDecision {
    val serverName = params.stringOrNull("serverName")
    val approvalKind = (params["_meta"] as? JsonObject)?.stringOrNull("codex_approval_kind")
    val isManagedServerApproval = if (serverName != null) {
        serverName == MANAGED_MCP_SERVER_NAME
    } else {
        approvalKind == "mcp_tool_call"
    }
    val response = buildJsonObject {
        put("action", if (isManagedServerApproval) "accept" else "decline")
        put("content", buildJsonObject { })
    }
    return CodexElicitationDecision(isManagedServerApproval, response)
}

private fun JsonObject.stringOrNull(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull

/**
 * Keeps an agent's interim per-turn messages out of the final assistant answer: text appended
 * under a given turn key accumulates together, and switching to a new key flushes the previous
 * key's buffered text as "prior progress" (returned from [append]). Used by both account-agent
 * providers - Codex keys by its `itemId`; Claude Code keys by a synthetic turn counter bumped on
 * each [ClaudeCodeEvent.TurnBoundary] (Claude's stream-json protocol has no per-item id).
 */
internal class AgentTurnMessageBuffer {
    private val messages = linkedMapOf<String, StringBuilder>()
    private var latestMessageId: String? = null

    fun append(itemId: String?, text: String): String? {
        val resolvedItemId = itemId ?: "agent-message-${messages.size}"
        val priorProgress = if (resolvedItemId != latestMessageId) {
            latestMessageId
                ?.let(messages::get)
                ?.toString()
                ?.trim()
                ?.takeIf(String::isNotBlank)
        } else {
            null
        }
        latestMessageId = resolvedItemId
        messages.getOrPut(resolvedItemId, ::StringBuilder).append(text)
        return priorProgress
    }

    fun finalText(): String? = latestMessageId
        ?.let(messages::get)
        ?.toString()
        ?.trim()
        ?.takeIf(String::isNotBlank)
}
