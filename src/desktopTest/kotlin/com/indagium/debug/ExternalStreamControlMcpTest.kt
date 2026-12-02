@file:Suppress("MagicNumber")

package com.indagium.debug

import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.model.AnnBlock
import com.indagium.ui.AppState
import com.indagium.ui.ExternalDeviceAiApproval
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val INITIALIZE_REQUEST =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":""" +
        """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"Rogue Client","version":"1"}}}"""
private const val AWAIT_MS = 20_000L
private const val POLL_MS = 10L
private const val HOLD_MS = 400L
private val HTTP_OK_RANGE = 200..299
private val OPERATION_ID = Regex("""operationId\\?"\s*:\s*\\?"([^"\\]+)""")

/**
 * An external MCP client drives a live script capture through its control script over the real server: one approval per session and
 * recording, the screen from the script's screenshot action as image content, image coordinates mapped to the script's screen, declared
 * keys only, and the Android-only tools refused.
 */
class ExternalStreamControlMcpTest {
    private lateinit var dir: File
    private lateinit var state: AppState
    private lateinit var server: ControlServer
    private lateinit var tabId: String
    private val client = HttpClient.newHttpClient()

    @BeforeTest
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute())
        dir = createTempDirectory("external-stream-control").toFile()
        val image = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 100) for (x in 0 until 200) image.setRGB(x, y, if (x < 100) 0xCC3333 else 0x3333CC)
        ImageIO.write(image, "png", File(dir, "screen.png"))
        File(dir, "describe.json").writeText("""{"screen":[1280,720],"keys":["HOME","BACK","ENTER"],"actions":["tap","swipe","key","text","screenshot"]}""")
        val control = File(dir, "control.sh").apply {
            writeText(
                "d=\$(dirname \"\$0\")\n" +
                    "line=''\nfor a in \"\$@\"; do line=\"\$line|\$a\"; done\n" +
                    "printf '%s\\n' \"\$line\" >> \"\$d/argv.log\"\n" +
                    "case \"\$*\" in\n" +
                    "*--action=describe*) cat \"\$d/describe.json\"; exit 0;;\n" +
                    "*--action=screenshot*) for a in \"\$@\"; do case \"\$a\" in\n" +
                    "--output=*) cp \"\$d/screen.png\" \"\${a#--output=}\";;\n" +
                    "esac; done; exit 0;;\n" +
                    "esac\n",
            )
        }
        val logs = File(dir, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 60\n") }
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
        state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
        state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(control.path)))
        tabId = requireNotNull(state.startScriptCaptureTab("logs"))
        waitFor { state.liveStreamControl(tabId)?.capabilities != null }
        server = ControlServer(state, 0)
        server.start()
    }

    @AfterTest
    fun tearDown() {
        if (::server.isInitialized) server.stop()
        if (::state.isInitialized) {
            state.stopStreamCaptureTab(tabId)
            state.close()
        }
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    private fun argvLog(): List<String> = File(dir, "argv.log").takeIf(File::isFile)?.readLines().orEmpty()

    @Test
    fun theScreenTapsKeysAndTextGoThroughTheControlScriptWithOneApprovalPerSession() {
        val sessionId = session()
        // The first call of the session waits for the user, under the capture's name.
        val first = call(sessionId, "device_tap", """"x":100,"y":50""")
        val approval = awaitApproval()
        Thread.sleep(HOLD_MS)
        assertFalse(first.isDone, "the call waits for the user")
        assertEquals("Rogue Client", approval.clientName)
        assertTrue(approval.deviceLabel.startsWith("the DLT or script capture \""), approval.deviceLabel)
        assertEquals(listOf("|--action=describe"), argvLog(), "nothing reached the script before approval")
        state.resolveExternalDeviceAiApproval(approval.requestId, true)
        assertTrue(first.get().body().contains("Call get_device_screen first"), "a tap before any screen is refused")

        // The screen comes back as image content; later calls of the session are not asked again.
        val screen = call(sessionId, "get_device_screen").get().body()
        assertTrue(state.externalDeviceAiApprovals.isEmpty(), "no second approval for this session and recording")
        assertTrue(screen.contains("\"type\":\"image\""), screen)
        assertTrue(screen.contains("200×100"), "the dimensions are stated: $screen")
        assertTrue(argvLog().last().startsWith("|--action=screenshot|--output="))

        val tap = call(sessionId, "device_tap", """"x":100,"y":50""").get().body()
        assertTrue(tap.contains("643") && tap.contains("363"), tap)
        assertEquals("|--action=tap|--x=643|--y=363", argvLog().last())

        val swipe = call(sessionId, "device_swipe", """"x1":0,"y1":0,"x2":199,"y2":99,"durationMs":400""").get().body()
        assertTrue(swipe.contains("1279"), swipe)
        assertEquals("|--action=swipe|--x1=0|--y1=0|--x2=1279|--y2=719|--duration-ms=400", argvLog().last())

        call(sessionId, "device_key", """"key":"back"""").get()
        assertEquals("|--action=key|--key=BACK", argvLog().last())
        val refused = call(sessionId, "device_key", """"key":"POWER"""").get().body()
        assertTrue(refused.contains("HOME, BACK, ENTER"), "the error lists the declared keys: $refused")
        val sent = argvLog().size
        call(sessionId, "device_text", """"text":"hello"""").get()
        assertEquals("|--action=text|--text=hello", argvLog().last())
        assertEquals(sent + 1, argvLog().size)

        val status = call(sessionId, "get_device_capture_status", null).get().body()
        assertTrue(status.contains("HOME") && status.contains("screenshot") && status.contains("1280"), status)
        assertTrue(state.externalDeviceAiApprovals.isEmpty(), "the status call needs no approval")

        val saved = call(sessionId, "capture_device_screenshot").get().body()
        waitFor { state.deviceAiOperationStatus(operationIdOf(saved))["status"] != "running" }
        assertEquals("completed", state.deviceAiOperationStatus(operationIdOf(saved))["status"])
        assertEquals(1, requireNotNull(state.tab(tabId)).annotations.blocks.filterIsInstance<AnnBlock.Image>().size)

        // A different session is asked on its own.
        val other = call(session(), "get_device_screen")
        val second = awaitApproval()
        assertFalse(other.isDone)
        assertTrue(second.sessionId != approval.sessionId, "the approval belongs to the other session")
        state.resolveExternalDeviceAiApproval(second.requestId, false)
        assertTrue(other.get().body().contains("Device access was not approved for this MCP session."))
    }

    @Test
    fun theAndroidOnlyToolsAreRefusedForAScriptCaptureWithoutAskingForApproval() {
        val sessionId = session()
        val launch = call(sessionId, "device_launch_app", """"packageName":"com.example.app"""").get().body()
        assertTrue(launch.contains("not available for DLT or script captures"), launch)
        val url = call(sessionId, "device_open_url", """"url":"https://example.com"""").get().body()
        assertTrue(url.contains("not available for DLT or script captures"), url)
        val apps = call(sessionId, "list_device_apps").get().body()
        assertTrue(apps.contains("not available for DLT or script captures"), apps)
        assertTrue(state.externalDeviceAiApprovals.isEmpty(), "nothing to approve: nothing happens")
        assertEquals(listOf("|--action=describe"), argvLog())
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
        val init = post(INITIALIZE_REQUEST).get()
        assertTrue(init.statusCode() in HTTP_OK_RANGE, init.body())
        val id = init.headers().firstValue("mcp-session-id").orElseThrow { AssertionError("no session:\n${init.body()}") }
        post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", id).get()
        return id
    }

    private fun call(sessionId: String, tool: String, arguments: String? = null): CompletableFuture<HttpResponse<String>> {
        val body = listOfNotNull("\"tabId\":\"$tabId\"", arguments).joinToString(",")
        return post(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"$tool","arguments":{$body}}}""",
            sessionId,
        )
    }

    private fun operationIdOf(body: String): String =
        OPERATION_ID.find(body)?.groupValues?.get(1) ?: throw AssertionError("no operation id in:\n$body")

    private fun awaitApproval(): ExternalDeviceAiApproval = runBlocking {
        withTimeout(AWAIT_MS) {
            while (state.externalDeviceAiApprovals.isEmpty()) delay(POLL_MS)
            state.externalDeviceAiApprovals.first()
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + AWAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for a condition" }
            Thread.sleep(POLL_MS)
        }
    }
}
