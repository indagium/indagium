package com.indagium.debug

import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.testing.FIXTURE_SERIAL
import com.indagium.testing.ScriptedAdbRunner
import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.ScriptPermission
import com.indagium.testing.model.TestCase
import com.indagium.testing.model.TestScript
import com.indagium.testing.model.TestStep
import com.indagium.testing.openFixtureSession
import com.indagium.testing.run.ApprovedStreamScripts
import com.indagium.testing.run.EngineTuning
import com.indagium.testing.run.LaneDeviceOpener
import com.indagium.testing.run.RUN_CHANGED_SINCE_APPROVAL
import com.indagium.testing.run.RUN_NOT_SHOWN_FOR_APPROVAL
import com.indagium.testing.run.STREAM_SCRIPTS_CHANGED_SINCE_APPROVAL
import com.indagium.testing.run.StartRunResult
import com.indagium.testing.run.streamScriptFingerprints
import com.indagium.testing.script.TestScriptRunner
import com.indagium.testing.store.StoreResult
import com.indagium.ui.AppState
import com.indagium.ui.TestRunOverrides
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeFalse
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val INITIALIZE_REQUEST =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":""" +
        """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"Developer Claude","version":"1"}}}"""
private const val AWAIT_MS = 15_000L
private const val POLL_MS = 10L
private const val HOLD_MS = 400L
private val HTTP_OK_RANGE = 200..299

/** An external MCP client must be approved for every run_test_suite call and every script it runs on an external lane. */
class ExternalRunApprovalTest {
    private lateinit var dir: File
    private lateinit var state: AppState
    private lateinit var server: ControlServer
    private val client = HttpClient.newHttpClient()
    private val adb = ScriptedAdbRunner()
    private lateinit var script: TestScript
    private lateinit var suiteId: String

    @BeforeTest
    fun setUp() {
        assumeFalse(System.getProperty("os.name").lowercase().contains("win"))
        dir = createTempDirectory("external-run-approval").toFile()
        state = AppState(
            autosaveFile = File(dir, "state.cache"),
            autoExportNotes = false,
            notesDir = File(dir, "notes"),
            archiveCacheDir = File(dir, "archive"),
            customCommandsDir = File(dir, "commands"),
            controlTokenFile = File(dir, "token"),
            sourceIndexFile = File(dir, "source-index"),
            testingDir = File(dir, "testing"),
        )
        state.testRunManager.testRunOverrides = TestRunOverrides(
            openDevice = LaneDeviceOpener { _, laneDir, _ -> openFixtureSession(adb, laneDir) },
            deviceProblem = { null },
            scriptRunner = TestScriptRunner(hostShell = listOf("/bin/sh", "-c")),
            tuning = EngineTuning(persistDebounceMs = 50L),
        )
        script = (state.testLibraryManager.createTestScript(
            TestScript(
                id = "", toolName = "mark_it", commandTemplate = "printf ran > '${File(dir, "ran.txt").absolutePath}'",
                permission = ScriptPermission.AUTO,
            ),
        ) as StoreResult.Ok).value
        val suite = (state.testLibraryManager.createTestSuite("Approval suite") as StoreResult.Ok).value
        val case = (state.testLibraryManager.createTestCase(suite.id, TestCase("", "Only case")) as StoreResult.Ok).value
        state.testLibraryManager.createTestStep(case.id, TestStep("", "Look around", "Nothing odd"))
        suiteId = suite.id
        server = ControlServer(state, 0)
        server.start()
    }

    @AfterTest
    fun tearDown() {
        try {
            client.shutdownNow()
            if (::server.isInitialized) server.stop()
        } finally {
            if (::state.isInitialized) state.close()
            if (::dir.isInitialized) dir.deleteRecursively()
        }
    }

    private fun post(json: String, sessionId: String? = null): CompletableFuture<HttpResponse<String>> {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.boundPort}/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("Authorization", "Bearer ${server.token}")
            .POST(HttpRequest.BodyPublishers.ofString(json))
        if (sessionId != null) request = request.header("Mcp-Session-Id", sessionId)
        return client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).orTimeout(AWAIT_MS, TimeUnit.MILLISECONDS)
    }

    private fun session(): String {
        val init = post(INITIALIZE_REQUEST).get()
        assertTrue(init.statusCode() in HTTP_OK_RANGE, init.body())
        val id = init.headers().firstValue("mcp-session-id").orElseThrow { AssertionError("no session:\n${init.body()}") }
        post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", id).get()
        return id
    }

    private fun callTool(sessionId: String, tool: String, arguments: String) = post(
        """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""",
        sessionId,
    )

    private val lanes get() = """[{"profileId":"external","deviceSerial":"$FIXTURE_SERIAL"}]"""

    @Test
    fun runTestSuiteWaitsForTheUserAndShowsTheSuiteLanesAndScripts() {
        val sessionId = session()
        val response = callTool(sessionId, "run_test_suite", """{"suiteId":"$suiteId","lanes":$lanes}""")

        val approval = state.awaitExternalApproval()
        Thread.sleep(HOLD_MS)
        assertFalse(response.isDone, "the call waits for the user")
        assertTrue(state.testRunManager.testRuns.isEmpty(), "nothing started before approval")
        val action = assertNotNull(approval.action)
        assertEquals("Start a test run?", action.title)
        assertTrue(action.summary.contains("Developer Claude") && action.summary.contains("Approval suite"), action.summary)
        val fields = action.fields.toMap()
        assertTrue(fields.getValue("Lanes").contains(FIXTURE_SERIAL) && fields.getValue("Lanes").contains("driven by you"), fields.toString())
        val scripts = fields.getValue("Scripts that may run")
        assertTrue(scripts.contains("mark_it") && scripts.contains("printf ran"), fields.toString())
        assertEquals("Start run", action.allowLabel)

        state.resolveExternalDeviceAiApproval(approval.requestId, true)
        val body = response.get().body()
        assertTrue(body.contains("runId"), body)
        assertEquals(1, state.testRunManager.testRunCoordinator.runsFlow.value.size)
        state.testRunManager.testRunCoordinator.runsFlow.value.forEach { state.testRunManager.testRunCoordinator.cancel(it.id) }
    }

    @Test
    fun stoppingWithAPendingApprovalClosesTheRequestAndRemovesThePrompt() {
        val response = callTool(session(), "run_test_suite", """{"suiteId":"$suiteId","lanes":$lanes}""")
        state.awaitExternalApproval()

        CompletableFuture.runAsync(server::stop).get(AWAIT_MS, TimeUnit.MILLISECONDS)

        assertTrue(state.externalDeviceAiApprovals.isEmpty())
        val responseFailure = response.handle { _, failure -> failure }.get(AWAIT_MS, TimeUnit.MILLISECONDS)
        assertFalse(responseFailure is TimeoutException, "server shutdown must close the pending response")
        assertTrue(state.testRunManager.testRunCoordinator.runsFlow.value.isEmpty())
    }

    @Test
    fun aDeniedRunNeverStarts() {
        val response = callTool(session(), "run_test_suite", """{"suiteId":"$suiteId","lanes":$lanes}""")
        state.resolveExternalDeviceAiApproval(state.awaitExternalApproval().requestId, false)

        val body = response.get().body()
        assertTrue(body.contains("declined"), body)
        assertTrue(state.testRunManager.testRunCoordinator.runsFlow.value.isEmpty())
    }

    @Test
    fun aCallThatWouldBeRefusedAnywayDoesNotPromptAndTheReadToolsNeverDo() {
        val sessionId = session()
        val unknown = callTool(sessionId, "run_test_suite", """{"suiteId":"suite-missing","lanes":$lanes}""").get().body()
        assertTrue(unknown.contains("not found"), unknown)
        assertTrue(callTool(sessionId, "list_test_runs", "{}").get().body().contains("runs"))
        assertTrue(state.externalDeviceAiApprovals.isEmpty())
    }

    @Test
    fun aScriptToolOfAnExternalLaneNeedsApprovalButBuiltInLaneToolsDoNot() {
        val sessionId = session()
        val started = callTool(sessionId, "run_test_suite", """{"suiteId":"$suiteId","lanes":$lanes}""")
        state.resolveExternalDeviceAiApproval(state.awaitExternalApproval().requestId, true)
        val body = started.get().body()
        val runId = Regex("""runId\\?":\\?"(run-[^"\\]+)""").find(body)?.groupValues?.get(1) ?: error("no run id in $body")
        val laneId = Regex("""lane-[A-Za-z0-9-]+""").find(body)?.value ?: error("no lane id in $body")
        runBlocking {
            withTimeout(AWAIT_MS) {
                while (state.testRunManager.testRunCoordinator.run(runId)?.lanes?.single()?.currentStepNumber != 1) delay(POLL_MS)
            }
        }

        val builtIn = callTool(sessionId, "test_lane_tool_call", """{"runId":"$runId","laneId":"$laneId","tool":"get_current_step"}""").get().body()
        assertTrue(builtIn.contains("Look around"), builtIn)
        assertTrue(state.externalDeviceAiApprovals.isEmpty(), "a built-in lane tool needs no approval")

        val scriptCall = callTool(sessionId, "test_lane_tool_call", """{"runId":"$runId","laneId":"$laneId","tool":"mark_it"}""")
        val approval = state.awaitExternalApproval()
        Thread.sleep(HOLD_MS)
        assertFalse(scriptCall.isDone)
        assertFalse(File(dir, "ran.txt").exists(), "nothing runs before approval")
        assertEquals("Run a script in a test run?", assertNotNull(approval.action).title)
        assertTrue(approval.action!!.fields.toMap().getValue("Command").contains("printf ran"))

        state.resolveExternalDeviceAiApproval(approval.requestId, true)
        val result = scriptCall.get().body()
        assertTrue(result.contains("exitCode"), result)
        assertEquals("ran", File(dir, "ran.txt").readText())
        state.testRunManager.testRunCoordinator.cancel(runId)
    }

    @Test
    fun aCaptureScriptEditedWhileTheApprovalWaitsIsNeverRun() {
        val bench = ScriptCaptureConfiguration("script-1", "Bench rig", CaptureScript(File(dir, "approved.sh").absolutePath, "/bin/sh"), logProfileId = "dlt")
        state.updateSettings { it.copy(scriptCaptureConfigurations = listOf(bench)) }
        val lane = """[{"profileId":"external","target":{"kind":"script","configurationId":"script-1"}}]"""
        val response = callTool(session(), "run_test_suite", """{"suiteId":"$suiteId","lanes":$lane}""")
        val approval = state.awaitExternalApproval()
        assertTrue(assertNotNull(approval.action).fields.toMap().getValue("Scripts that may run").contains("Bench rig"))

        // The card still shows the approved script; the launcher now holds another command under the same name.
        val edited = bench.copy(script = CaptureScript(File(dir, "edited.sh").absolutePath, "/bin/sh"))
        state.updateSettings { it.copy(scriptCaptureConfigurations = listOf(edited)) }
        state.resolveExternalDeviceAiApproval(approval.requestId, true)

        val body = response.get().body()
        assertTrue(body.contains(STREAM_SCRIPTS_CHANGED_SINCE_APPROVAL), body)
        assertTrue(state.testRunManager.testRunCoordinator.runsFlow.value.isEmpty(), "nothing started")
    }

    @Test
    fun anAndroidLaneScriptNamedResetTargetIsApprovedAsTheScriptItIs() {
        (state.testLibraryManager.createTestScript(
            TestScript(
                id = "", toolName = "reset_target", commandTemplate = "printf reset > '${File(dir, "reset.txt").absolutePath}'",
                permission = ScriptPermission.AUTO,
            ),
        ) as StoreResult.Ok)
        val sessionId = session()
        val started = callTool(sessionId, "run_test_suite", """{"suiteId":"$suiteId","lanes":$lanes}""")
        state.resolveExternalDeviceAiApproval(state.awaitExternalApproval().requestId, true)
        val body = started.get().body()
        val runId = Regex("""runId\\?":\\?"(run-[^"\\]+)""").find(body)?.groupValues?.get(1) ?: error("no run id in $body")
        val laneId = Regex("""lane-[A-Za-z0-9-]+""").find(body)?.value ?: error("no lane id in $body")
        runBlocking {
            withTimeout(AWAIT_MS) {
                while (state.testRunManager.testRunCoordinator.run(runId)?.lanes?.single()?.currentStepNumber != 1) delay(POLL_MS)
            }
        }

        val call = callTool(sessionId, "test_lane_tool_call", """{"runId":"$runId","laneId":"$laneId","tool":"reset_target"}""")
        val approval = state.awaitExternalApproval()
        assertEquals("Run a script in a test run?", assertNotNull(approval.action).title)
        assertTrue(approval.action!!.fields.toMap().getValue("Command").contains("printf reset"))
        state.resolveExternalDeviceAiApproval(approval.requestId, true)
        assertTrue(call.get().body().contains("exitCode"))
        assertEquals("reset", File(dir, "reset.txt").readText())
        state.testRunManager.testRunCoordinator.cancel(runId)
    }

    private fun androidRun(caseIds: List<String>?, laneId: String = "lane-a") =
        RunConfig(suiteId, caseIds, listOf(LaneConfig(laneId, LaneKind.EXTERNAL, deviceSerial = FIXTURE_SERIAL)))

    @Test
    fun aRunStartThatHadNoCardNeverStartsEvenWhenItBecamePossible() {
        // A re-run refused while its card was prepared (no failed case yet) goes to the tool unapproved: it must not start a run.
        val result = runBlocking {
            withContext(ApprovedStreamScripts(emptyMap(), startRefused = true)) { state.testRunManager.testRunCoordinator.start(androidRun(null)) }
        }
        val rejected = result as? StartRunResult.Rejected ?: error("started without approval: $result")
        assertTrue(rejected.errors.contains(RUN_NOT_SHOWN_FOR_APPROVAL), rejected.errors.toString())
        assertTrue(state.testRunManager.testRunCoordinator.runsFlow.value.isEmpty())
    }

    @Test
    fun aReRunIsBoundToTheCasesItsCardShowed() {
        val caseId = state.testLibraryManager.testLibrary.suite(suiteId)!!.cases.single().id
        val shown = androidRun(listOf("case-shown"))
        val changed = runBlocking {
            withContext(ApprovedStreamScripts(emptyMap(), shown)) { state.testRunManager.testRunCoordinator.start(androidRun(listOf(caseId))) }
        }
        assertTrue((changed as StartRunResult.Rejected).errors.contains(RUN_CHANGED_SINCE_APPROVAL), changed.errors.toString())

        // The same run with new lane ids (every re-run makes them) is the run the card showed.
        val same = runBlocking {
            withContext(ApprovedStreamScripts(emptyMap(), androidRun(listOf(caseId), "lane-old"))) {
                state.testRunManager.testRunCoordinator.start(androidRun(listOf(caseId), "lane-new"))
            }
        }
        val started = same as? StartRunResult.Started ?: error("refused: $same")
        state.testRunManager.testRunCoordinator.cancel(started.runId)
    }

    @Test
    fun aRunCardNamesTheScriptsOfTheSettingsItIsFingerprintedFrom() {
        val shown = ScriptCaptureConfiguration("script-1", "Shown rig", CaptureScript(File(dir, "shown.sh").absolutePath, "/bin/sh"), logProfileId = "dlt")
        val snapshot = state.settings.copy(scriptCaptureConfigurations = listOf(shown))
        // The live settings hold another script under another name: the card must describe the snapshot, never mix the two.
        state.updateSettings { it.copy(scriptCaptureConfigurations = listOf(shown.copy(name = "Live rig"))) }
        val lane = mapOf("profileId" to "external", "target" to mapOf("kind" to "script", "configurationId" to "script-1"))
        val details = assertNotNull(describeRunSuiteCall(state, mapOf("suiteId" to suiteId, "lanes" to listOf(lane)), "Developer Claude", snapshot))
        val text = details.fields.joinToString("\n") { it.second }
        assertTrue(text.contains("Shown rig") && !text.contains("Live rig"), text)
        assertEquals(streamScriptFingerprints(snapshot).keys, streamScriptFingerprints(state.settings).keys)
    }
}
