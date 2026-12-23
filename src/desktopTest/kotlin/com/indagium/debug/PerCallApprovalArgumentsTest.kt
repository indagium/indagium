package com.indagium.debug

import com.indagium.testing.model.TestScript
import com.indagium.testing.store.StoreResult
import com.indagium.ui.AppState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val INITIALIZE =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":""" +
        """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"Rogue Client","version":"1"}}}"""
private const val APPROVAL_WAIT_MS = 5_000L
private const val APPROVAL_POLL_MS = 10L

/** The approval dialog of an external MCP call reads its arguments exactly as the tool it approves does. */
class PerCallApprovalArgumentsTest {
    private lateinit var dir: File
    private lateinit var state: AppState
    private lateinit var server: ControlServer
    private val client = HttpClient.newHttpClient()

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("per-call-approval").toFile()
        state = AppState(
            autosaveFile = File(dir, "state.cache"), autoExportNotes = false, notesDir = File(dir, "notes"), archiveCacheDir = File(dir, "archive"),
            customCommandsDir = File(dir, "commands"), controlTokenFile = File(dir, "token"), sourceIndexFile = File(dir, "source-index"),
            testingDir = File(dir, "testing"),
        )
        server = ControlServer(state, 0)
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop()
        state.close()
        dir.deleteRecursively()
    }

    private fun post(json: String, sessionId: String? = null): CompletableFuture<HttpResponse<String>> {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.boundPort}/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("Authorization", "Bearer ${server.token}")
            .POST(HttpRequest.BodyPublishers.ofString(json))
        if (sessionId != null) request = request.header("Mcp-Session-Id", sessionId)
        return client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun session(): String {
        val id = post(INITIALIZE).get().headers().firstValue("mcp-session-id").orElseThrow { AssertionError("no session") }
        post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", id).get()
        return id
    }

    private fun script(): TestScript =
        (state.testLibraryManager.createTestScript(TestScript("", toolName = "fixture_script", commandTemplate = "echo fixture")) as StoreResult.Ok).value

    private fun details(tool: String, arguments: Map<String, Any?>) = runBlocking { describePerCallApproval(state, tool, arguments, "c") }

    @Test
    fun anOverwriteSentAsTextStillAsksBeforeAnExistingFileIsReplaced() {
        val script = script()
        val destination = File(dir, "kept.json").apply { writeText("keep me") }
        val path = destination.absolutePath.replace("\\", "\\\\")
        val response = post(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"export_test_script",""" +
                """"arguments":{"scriptId":"${script.id}","path":"$path","overwrite":"true"}}}""",
            session(),
        )

        val approval = runBlocking {
            withTimeout(APPROVAL_WAIT_MS) {
                while (state.externalDeviceAiApprovals.isEmpty()) delay(APPROVAL_POLL_MS)
                state.externalDeviceAiApprovals.first()
            }
        }
        assertEquals("keep me", destination.readText(), "nothing is written before the answer")
        assertEquals("Yes", assertNotNull(approval.action).fields.toMap()["Replace existing file"])
        state.resolveExternalDeviceAiApproval(approval.requestId, false)

        assertTrue(response.get().body().contains("declined"))
        assertEquals("keep me", destination.readText())
    }

    @Test
    fun theReportDialogSaysWhatTheExportWillDoWithAQuotedOverwrite() {
        val destination = File(dir, "report.json").apply { writeText("old") }
        val arguments = mapOf("runId" to "run-1", "format" to "json", "path" to destination.absolutePath, "overwrite" to "true")

        val dialog = assertNotNull(details("export_test_run_report", arguments))

        assertEquals("Yes", dialog.fields.toMap()["Replace existing file"])
    }

    @Test
    fun theRunCardShowsAQuotedRepeatCountAsTheRunWillUseIt() {
        val suite = (state.testLibraryManager.createTestSuite("Suite") as StoreResult.Ok).value
        val lane = mapOf("profileId" to "external", "deviceSerial" to "SER-A")

        val dialog = assertNotNull(details("run_test_suite", mapOf("suiteId" to suite.id, "lanes" to listOf(lane), "repeat" to "3")))

        assertEquals("3", dialog.fields.toMap()["Repeat"])
    }
}
