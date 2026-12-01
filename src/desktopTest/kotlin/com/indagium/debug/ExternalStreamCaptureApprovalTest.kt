package com.indagium.debug

import com.indagium.dltTestFrame
import com.indagium.ui.AppState
import com.indagium.ui.ExternalDeviceAiApproval
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val INITIALIZE_REQUEST =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":""" +
        """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"Rogue Client","version":"1"}}}"""
private const val AWAIT_MS = 20_000L
private const val POLL_MS = 10L
private const val HOLD_MS = 400L
private const val ACCEPT_WAIT_MS = 5_000
private val HTTP_OK_RANGE = 200..299
private val OPERATION_ID = Regex("""operationId\\?"\s*:\s*\\?"([^"\\]+)""")

/**
 * An external MCP client's `export_capture_snapshot` on a DLT capture tab goes through the real server: it waits for the
 * user's per-session approval, which names the capture rather than an Android device, and runs only once it is given.
 */
class ExternalStreamCaptureApprovalTest {
    private lateinit var dir: File
    private lateinit var state: AppState
    private lateinit var server: ControlServer
    private lateinit var tabId: String
    private val client = HttpClient.newHttpClient()

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("external-stream-approval").toFile()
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
        state.updateSettings {
            it.copy(
                captureSessionsDir = File(dir, "sessions").absolutePath,
                captureZipDir = File(dir, "zips").absolutePath,
                captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0),
            )
        }
        tabId = recordStoppedDltCapture(listOf("one", "two"))
        server = ControlServer(state, 0)
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop()
        state.close()
        dir.deleteRecursively()
    }

    @Test
    fun theExportWaitsForApprovalUnderTheCapturesNameAndTheSessionIsAskedOnce() {
        val sessionId = session()
        val response = callExport(sessionId)

        val approval = awaitApproval()
        Thread.sleep(HOLD_MS)
        assertFalse(response.isDone, "the call must wait for the user")
        assertTrue(zips().isEmpty(), "nothing is saved before approval")
        assertEquals("Rogue Client", approval.clientName)
        val recording = File(requireNotNull(state.tab(tabId)?.sourcePath)).name
        assertTrue(approval.deviceLabel.startsWith("the DLT or script capture \"${state.tab(tabId)?.filename}\""), approval.deviceLabel)
        assertTrue(approval.deviceLabel.contains(recording), "the label names the recording file: ${approval.deviceLabel}")
        assertTrue(approval.deviceLabel.contains("127.0.0.1:"), "the label names the DLT endpoint: ${approval.deviceLabel}")
        assertNull(approval.action, "a device-style session approval, not a one-call action")

        state.resolveExternalDeviceAiApproval(approval.requestId, true)
        assertEquals("completed", awaitOperation(operationIdOf(response.get().body())))
        assertEquals(1, zips().size, "the approved export saved the archive")

        // The same session is not asked again for the same capture.
        val again = callExport(sessionId).get().body()
        assertTrue(state.externalDeviceAiApprovals.isEmpty(), "no second approval for this session")
        assertEquals("completed", awaitOperation(operationIdOf(again)))
        assertEquals(2, zips().size)

        // A different session is asked on its own.
        val other = callExport(session())
        val second = awaitApproval()
        assertFalse(other.isDone)
        assertTrue(second.sessionId != approval.sessionId, "the approval belongs to the other session")
        state.resolveExternalDeviceAiApproval(second.requestId, false)
        assertTrue(other.get().body().contains("Device access was not approved for this MCP session."))
        assertEquals(2, zips().size)
    }

    @Test
    fun approvingOneRecordingDoesNotApproveAnotherWithTheSameTabTitle() {
        val otherTab = recordStoppedDltCapture(listOf("three"))
        assertEquals(state.tab(tabId)?.filename, state.tab(otherTab)?.filename, "both tabs read DLT — 127.0.0.1")
        val sessionId = session()

        val first = callExport(sessionId)
        state.resolveExternalDeviceAiApproval(awaitApproval().requestId, true)
        assertEquals("completed", awaitOperation(operationIdOf(first.get().body())))
        assertEquals(1, zips().size)

        // The other recording has the same title and host but is not the one the session approved: it asks again, and a denial saves nothing.
        val second = callExport(sessionId, otherTab)
        val approval = awaitApproval()
        assertFalse(second.isDone, "the other recording must wait for the user")
        state.resolveExternalDeviceAiApproval(approval.requestId, false)
        assertTrue(second.get().body().contains("Device access was not approved for this MCP session."))
        assertEquals(1, zips().size, "the denied export saved nothing")

        // The first recording was the one approved before the denial; a denial forgets the session's approval, so it is asked again too.
        val again = callExport(sessionId)
        state.resolveExternalDeviceAiApproval(awaitApproval().requestId, true)
        assertEquals("completed", awaitOperation(operationIdOf(again.get().body())))
    }

    @Test
    fun aDeniedExportSavesNothing() {
        val response = callExport(session())

        state.resolveExternalDeviceAiApproval(awaitApproval().requestId, false)

        val body = response.get().body()
        assertTrue(body.contains("Device access was not approved for this MCP session."), body)
        assertFalse(OPERATION_ID.containsMatchIn(body), "no operation was started: $body")
        assertTrue(zips().isEmpty())
        assertTrue(state.externalDeviceAiApprovals.isEmpty())
    }

    private fun recordStoppedDltCapture(messages: List<String>): String {
        val address = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, address).use { listener ->
            listener.soTimeout = ACCEPT_WAIT_MS
            val id = requireNotNull(state.startDltCaptureTab(address.hostAddress, listener.localPort))
            listener.accept().use { peer ->
                messages.forEach { peer.getOutputStream().write(dltTestFrame(it)) }
                peer.getOutputStream().flush()
                waitFor { state.tab(id)?.logData?.size == messages.size }
                state.stopStreamCaptureTab(id)
                waitFor { state.manualCaptureTabId == null }
            }
            check(state.isStreamCaptureTab(id)) { "the stopped recording keeps its manifest" }
            return id
        }
    }

    private fun zips(): List<File> = dir.walkTopDown().filter { it.isFile && it.extension == "zip" }.toList()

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
        val init = post(INITIALIZE_REQUEST).get()
        assertTrue(init.statusCode() in HTTP_OK_RANGE, init.body())
        val id = init.headers().firstValue("mcp-session-id").orElseThrow { AssertionError("no session:\n${init.body()}") }
        post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", id).get()
        return id
    }

    private fun callExport(sessionId: String, target: String = tabId): CompletableFuture<HttpResponse<String>> = post(
        """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"export_capture_snapshot",""" +
            """"arguments":{"tabId":"$target","range":"all"}}}""",
        sessionId,
    )

    private fun operationIdOf(body: String): String =
        OPERATION_ID.find(body)?.groupValues?.get(1) ?: throw AssertionError("no operation id in:\n$body")

    private fun awaitApproval(): ExternalDeviceAiApproval = runBlocking {
        withTimeout(AWAIT_MS) {
            while (state.externalDeviceAiApprovals.isEmpty()) delay(POLL_MS)
            state.externalDeviceAiApprovals.first()
        }
    }

    /** Polls the device operation [id] until it is no longer running and returns its final status. */
    private fun awaitOperation(id: String): String {
        var status: String? = null
        waitFor {
            status = state.deviceAiOperationStatus(id)["status"] as? String
            status != "running"
        }
        return status.orEmpty()
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + AWAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for a condition" }
            Thread.sleep(POLL_MS)
        }
    }
}
