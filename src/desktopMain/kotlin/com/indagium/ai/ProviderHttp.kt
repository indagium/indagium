package com.indagium.ai

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLine

// What the HTTP providers share: reading a server-sent event stream and describing a refused request.

private const val MAX_ERROR_BODY_CHARS = 1_000

/**
 * Reads server-sent events from [channel] until [isDone] says so or the stream ends, passing each
 * event's `data:` lines, joined, to [onData]. Lines still pending at the end are passed on too.
 */
internal suspend fun readSseData(channel: ByteReadChannel, isDone: () -> Boolean, onData: suspend (String) -> Unit) {
    val dataLines = mutableListOf<String>()

    suspend fun dispatchFrame() {
        if (dataLines.isEmpty()) return
        val data = dataLines.joinToString("\n")
        dataLines.clear()
        onData(data)
    }

    while (!isDone()) {
        val line = channel.readLine() ?: break
        if (line.isEmpty()) {
            dispatchFrame()
        } else if (line.startsWith("data:")) {
            dataLines += line.removePrefix("data:").removePrefix(" ")
        }
    }
    dispatchFrame()
}

/**
 * The one error event a non-2xx chat response reports. A request that carried an image says that
 * [rejectedBy] refused it, followed by the provider's own details, or [imageHint] when it sent none.
 */
internal suspend fun httpFailureEvent(
    request: LlmRequest,
    response: HttpResponse,
    rejectedBy: String,
    imageHint: String,
): LlmStreamEvent.Error {
    val details = runCatching { response.bodyAsText().take(MAX_ERROR_BODY_CHARS) }.getOrNull().orEmpty()
    val message = if (request.messages.any { it.images.isNotEmpty() }) {
        "$rejectedBy rejected the screen image input (HTTP ${response.status.value}). " + details.ifBlank { imageHint }
    } else {
        "Provider request failed (HTTP ${response.status.value})."
    }
    return LlmStreamEvent.Error(message)
}
