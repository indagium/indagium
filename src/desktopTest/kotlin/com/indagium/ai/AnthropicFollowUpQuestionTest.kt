package com.indagium.ai

import com.indagium.debug.IndagiumToolDescriptor
import com.indagium.debug.IndagiumToolGateway
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Newer Claude models answer 400 when anything before a signed thinking block differs from what the model saw when it wrote the
 * block. So every request of a chat must repeat the previous one unchanged and only add to its end.
 */
class AnthropicFollowUpQuestionTest {
    private val requests = CopyOnWriteArrayList<JsonObject>()

    private fun answer(vararg blocks: String): String = buildString {
        blocks.forEachIndexed { index, block ->
            val (start, delta) = when (block.substringBefore(':')) {
                "thinking" -> """{"type":"thinking","thinking":""}""" to """{"type":"signature_delta","signature":"${block.substringAfter(':')}"}"""
                "text" -> """{"type":"text","text":""}""" to """{"type":"text_delta","text":"${block.substringAfter(':')}"}"""
                else -> """{"type":"tool_use","id":"${block.substringAfter(':')}","name":"probe"}""" to
                    """{"type":"input_json_delta","partial_json":"{\"n\":1}"}"""
            }
            append("""data: {"type":"content_block_start","index":$index,"content_block":$start}""").append("\n\n")
            append("""data: {"type":"content_block_delta","index":$index,"delta":$delta}""").append("\n\n")
            append("""data: {"type":"content_block_stop","index":$index}""").append("\n\n")
        }
        append("""data: {"type":"message_stop"}""").append("\n\n")
    }

    private fun runner(answers: List<String>, probe: suspend () -> Any? = { mapOf("ok" to true) }): AiAgentRunner {
        val client = HttpClient(MockEngine { request ->
            requests += Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            respond(answers[requests.size - 1], HttpStatusCode.OK, headersOf("Content-Type", "text/event-stream"))
        }) { expectSuccess = false }
        val gateway = IndagiumToolGateway(
            listOf(IndagiumToolDescriptor("probe", "probe", ToolSchema(properties = buildJsonObject { }))),
            emptyMap(),
            suspendHandlers = mapOf("probe" to { _: Map<String, Any?> -> probe() }),
        )
        return AiAgentRunner(AnthropicMessagesProvider(baseUrl = "http://provider.test/v1", httpClient = client), gateway, maxToolRounds = 7)
    }

    private fun AiAgentRunner.ask(session: AiSession, prompt: String): AiRun =
        start(session, "claude-opus-5-6", prompt, systemPrompt = "Use the log context.")

    private fun messages(request: JsonObject): List<JsonElement> = request["messages"]!!.jsonArray

    private fun blocks(message: JsonElement): List<JsonObject> = message.jsonObject["content"]!!.jsonArray.map { it.jsonObject }

    private fun texts(message: JsonElement): List<String> = blocks(message).map { it["text"]!!.jsonPrimitive.content }

    private fun assertEachRequestOnlyAppends() {
        requests.zipWithNext { before, after ->
            assertEquals(before["system"], after["system"])
            assertEquals(before["tools"], after["tools"])
            assertEquals(messages(before), messages(after).take(messages(before).size))
        }
    }

    @Test
    fun aFollowUpQuestionLeavesEverythingSentBeforeItUnchanged() = runBlocking {
        val runner = runner(
            listOf(
                answer("thinking:sig-1", "tool:call-1"),
                answer("thinking:sig-2", "text:First answer."),
                answer("thinking:sig-3", "text:Second answer."),
            ),
        )
        runner.use {
            val session = AiSession("tab-1")
            it.ask(session, "First question").job!!.join()
            it.ask(session, "Second question").job!!.join()
        }

        assertEquals(3, requests.size)
        assertEachRequestOnlyAppends()
        val followUp = texts(messages(requests.last()).last())
        assertEquals(2, followUp.size)
        assertTrue("7-call MCP budget" in followUp[0], "the budget of the new question goes out with it: $followUp")
        assertEquals("Second question", followUp[1])
    }

    @Test
    fun anAssistantTurnIsReplayedInTheOrderTheModelWroteIt() = runBlocking {
        val runner = runner(
            listOf(
                answer("thinking:sig-1", "text:Looking at the log.", "thinking:sig-2", "tool:call-1", "thinking:sig-3", "tool:call-2"),
                answer("text:Done."),
            ),
        )
        runner.use { it.ask(AiSession("tab-1"), "Question").job!!.join() }

        val replayed = blocks(messages(requests.last())[1])
        assertEquals(
            listOf("thinking", "text", "thinking", "tool_use", "thinking", "tool_use"),
            replayed.map { it["type"]!!.jsonPrimitive.content },
        )
        assertEquals(listOf("sig-1", "sig-2", "sig-3"), replayed.mapNotNull { it["signature"]?.jsonPrimitive?.content })
        assertEquals(listOf("call-1", "call-2"), replayed.mapNotNull { it["id"]?.jsonPrimitive?.content })
    }

    @Test
    fun aQuestionAfterStoppingDuringAToolCallAnswersTheOpenCall() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val runner = runner(listOf(answer("thinking:sig-1", "tool:call-1", "tool:call-2"), answer("text:Fine."))) {
            started.complete(Unit)
            awaitCancellation()
        }
        runner.use {
            val session = AiSession("tab-1")
            val run = it.ask(session, "First question")
            started.await()
            it.cancel(run)
            run.job!!.join()
            it.ask(session, "Second question").job!!.join()
        }

        assertEachRequestOnlyAppends()
        val results = messages(requests.last()).drop(2).dropLast(1).map { blocks(it).single() }
        assertEquals(listOf("call-1", "call-2"), results.map { it["tool_use_id"]!!.jsonPrimitive.content })
        assertTrue(results.all { "stopped" in it["content"]!!.jsonPrimitive.content })
    }

    @Test
    fun aQuestionSentWhileAnotherRunsWaitsForThatRunsHistory() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val runner = runner(listOf(answer("thinking:sig-1", "tool:call-1"), answer("thinking:sig-2", "text:Fine."), answer("text:Done."))) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(200) }
            }
        }
        runner.use {
            val session = AiSession("tab-1")
            it.ask(session, "First question")
            started.await()
            it.ask(session, "Second question").job!!.join()
            it.ask(session, "Third question").job!!.join()
        }

        assertEquals(3, requests.size)
        assertEachRequestOnlyAppends()
    }

    @Test
    fun aRetryDoesNotRepeatTheBudgetOfTheFailedAttempt() = runBlocking {
        val runner = runner(listOf(answer("text:First answer."), answer("text:Unwanted answer."), answer("text:Better answer.")))
        runner.use {
            val session = AiSession("tab-1")
            it.ask(session, "First question").job!!.join()
            it.ask(session, "Second question").job!!.join()
            assertEquals("Second question", session.prepareRetry())
            it.ask(session, "Second question").job!!.join()
        }

        assertEquals(requests[1], requests[2])
        assertFalse("Unwanted" in requests[2].toString())
    }
}
