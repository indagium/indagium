package com.indagium.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/**
 * Provider-neutral contract used by the in-app agent. Provider implementations own transport
 * details; callers only reason about messages, tool calls, and streamed run events.
 */
interface LlmProvider {
    val capabilities: ProviderCapabilities

    /**
     * Returns [ModelDiscoveryResult.Unavailable] rather than throwing when an endpoint does not
     * expose a model-list API. The profile's manually entered model remains usable in that case.
     */
    suspend fun listModels(): ModelDiscoveryResult

    /**
     * Starts one streaming completion. Cancelling collection cancels its underlying request.
     * Transport and parse failures are emitted as [LlmStreamEvent.Error]; cancellation is
     * deliberately propagated and never turned into a synthetic completed event.
     */
    fun streamChat(request: LlmRequest): Flow<LlmStreamEvent>
}

data class ProviderCapabilities(
    val streaming: Boolean,
    val toolCalls: Boolean,
    val modelDiscovery: Boolean,
)

data class LlmModel(
    val id: String,
    val displayName: String = id,
    /** Provider-reported effort values; empty means discovery did not expose configurable effort. */
    val reasoningEfforts: List<String> = emptyList(),
)

sealed interface ModelDiscoveryResult {
    data class Available(val models: List<LlmModel>) : ModelDiscoveryResult

    /** An unavailable list must not prevent manually entering or retaining a model id. */
    data class Unavailable(val message: String) : ModelDiscoveryResult
}

enum class LlmRole { SYSTEM, USER, ASSISTANT, TOOL }

data class LlmMessage(
    val role: LlmRole,
    val content: String? = null,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val toolCallId: String? = null,
    /**
     * Everything an assistant turn contained, in the order the model produced it. Newer Claude models tie a signed thinking
     * block to exactly what came before it, so a turn replayed in another order is rejected. Providers that take no reasoning
     * blocks back use [content] and [toolCalls]; empty means those two are the whole turn.
     */
    val blocks: List<LlmAssistantBlock> = emptyList(),
    /** Images attached to this message; used for real MCP screenshot results. */
    val images: List<LlmImage> = emptyList(),
)

/** One part of an assistant turn, see [LlmMessage.blocks]. */
sealed interface LlmAssistantBlock {
    data class Text(val text: String) : LlmAssistantBlock

    data class Reasoning(val block: LlmReasoning) : LlmAssistantBlock

    data class ToolUse(val call: LlmToolCall) : LlmAssistantBlock
}

data class LlmImage(val base64: String, val mimeType: String = "image/png")

/** One extended-thinking block. Either [thinking]+[signature] or [redactedData] is populated. */
data class LlmReasoning(
    val thinking: String? = null,
    val signature: String? = null,
    val redactedData: String? = null,
)

data class LlmToolCall(
    val id: String,
    val name: String,
    /** Raw JSON arguments are preserved so the gateway can validate against its own schema. */
    val argumentsJson: String,
)

data class LlmToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

data class LlmRequest(
    val model: String,
    val messages: List<LlmMessage>,
    val tools: List<LlmToolDefinition> = emptyList(),
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    /** Provider-neutral reasoning level; blank/null means the model's default. Only providers that
     *  advertise [LlmModel.reasoningEfforts] act on it (currently Anthropic extended thinking). */
    val reasoningEffort: String? = null,
)

sealed interface LlmStreamEvent {
    data class TextDelta(val text: String) : LlmStreamEvent

    /** A raw transport delta, including only the fields present in that SSE message. */
    data class ToolCallDelta(
        val index: Int,
        val id: String? = null,
        val name: String? = null,
        val argumentsDelta: String? = null,
    ) : LlmStreamEvent

    /** A complete tool call assembled from one or more [ToolCallDelta] events. */
    data class ToolCall(val call: LlmToolCall) : LlmStreamEvent

    /** A completed reasoning block that must be replayed on the next request (Anthropic thinking). */
    data class ReasoningComplete(val block: LlmReasoning) : LlmStreamEvent

    /** The provider explicitly sent a valid stream terminator. */
    data object Completed : LlmStreamEvent

    /** One malformed non-terminal SSE message was skipped while the stream continued. */
    data class Warning(val message: String) : LlmStreamEvent

    /**
     * Token accounting for one request, if the provider reports it. OpenAI-compatible servers
     * (including LM Studio) only include this on the request's final chunk, and only when asked
     * via `stream_options.include_usage` - so it may never arrive for a given provider.
     */
    data class Usage(
        val promptTokens: Long?,
        val completionTokens: Long?,
        val totalTokens: Long?,
        val cachedInputTokens: Long? = null,
        val cachedInputIncludedInPrompt: Boolean? = true,
        val cacheCreationInputTokens: Long? = null,
        val reasoningOutputTokens: Long? = null,
    ) : LlmStreamEvent

    /** A failed request or an unusable terminal response. Cancellation is never represented here. */
    data class Error(val message: String) : LlmStreamEvent
}
