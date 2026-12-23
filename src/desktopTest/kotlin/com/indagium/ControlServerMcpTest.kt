package com.indagium

import androidx.compose.ui.graphics.Color
import com.indagium.debug.ControlServer
import com.indagium.model.HighlightTarget
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.source.SourceIndexStore
import com.indagium.source.SourceIndexer
import com.indagium.ui.AppState
import com.indagium.ui.mkTab
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val INITIALIZE_REQUEST =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":""" +
        """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}"""
private const val BROWSER_ORIGIN = "http://example.com"
private const val MCP_PROTOCOL_VERSION = "2025-06-18"
private val MCP_BROWSER_HEADERS = setOf(
    "authorization",
    "content-type",
    "mcp-session-id",
    "mcp-protocol-version",
)

// Exercises the native MCP Streamable HTTP endpoint the same ControlServer also serves the REST
// routes from — proving a real MCP client (which does exactly these JSON-RPC-over-HTTP calls)
// can drive the app by URL with no Node bridge: initialize handshake -> session id -> tools/list
// (all tools) -> tools/call reading live AppState.
class ControlServerMcpTest {
    private lateinit var state: AppState
    private lateinit var server: ControlServer
    private val client = HttpClient.newHttpClient()

    @BeforeTest
    fun setUp() {
        state = AppState(autosaveFile = File.createTempFile("openlog-mcp-test", ".cache"))
        server = ControlServer(state, 0)
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop()
        state.close()
    }

    private fun mcp(
        json: String,
        sessionId: String? = null,
        port: Int = server.boundPort,
        token: String? = server.token,
        origin: String? = null,
    ): HttpResponse<String> {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(json))
        if (token != null) b = b.header("Authorization", "Bearer $token")
        if (sessionId != null) b = b.header("Mcp-Session-Id", sessionId)
        if (origin != null) {
            b = b
                .header("Origin", origin)
                .header("Mcp-Protocol-Version", MCP_PROTOCOL_VERSION)
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun initSession(
        port: Int = server.boundPort,
        token: String = server.token,
        origin: String? = null,
    ): String {
        val init = mcp(INITIALIZE_REQUEST, port = port, token = token, origin = origin)
        assertTrue(init.statusCode() in 200..299, "initialize failed: ${init.statusCode()} ${init.body()}")
        val session = init.headers().firstValue("mcp-session-id")
            .orElseThrow { AssertionError("no Mcp-Session-Id:\n${init.body()}") }
        // Real MCP clients must send notifications/initialized before issuing requests; skipping it
        // leaves the server in a pre-ready state where tool calls behave inconsistently.
        mcp(
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            session,
            port = port,
            token = token,
            origin = origin,
        )
        return session
    }

    private fun preflight(
        target: ControlServer,
        method: String,
        requestedHeaders: String = "AUTHORIZATION, content-TYPE, MCP-session-ID, mCp-PrOtOcOl-VeRsIoN",
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${target.boundPort}/mcp"))
            .header("Origin", BROWSER_ORIGIN)
            .header("Access-Control-Request-Method", method)
            .header("Access-Control-Request-Headers", requestedHeaders)
            .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
            .build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun commaSeparatedHeader(response: HttpResponse<*>, name: String): Set<String> =
        response.headers().allValues(name)
            .flatMap { value -> value.split(",") }
            .map { value -> value.trim().lowercase() }
            .filter { value -> value.isNotEmpty() }
            .toSet()

    private fun deleteSession(target: ControlServer, sessionId: String, token: String? = target.token): HttpResponse<String> {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${target.boundPort}/mcp"))
            .header("Origin", BROWSER_ORIGIN)
            .header("Mcp-Session-Id", sessionId)
            .header("Mcp-Protocol-Version", MCP_PROTOCOL_VERSION)
            .method("DELETE", HttpRequest.BodyPublishers.noBody())
        if (token != null) request = request.header("Authorization", "Bearer $token")
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun initializeReturnsServerInfo() {
        val init = mcp(INITIALIZE_REQUEST)
        assertTrue(init.body().contains("indagium-control"), "missing serverInfo:\n${init.body()}")
    }

    @Test
    fun browserPostPreflightAllowsMcpHeadersButActualRequestStillRequiresAuthentication() {
        val browserState = AppState(autosaveFile = File.createTempFile("openlog-mcp-cors-test", ".cache"))
        val browserServer = ControlServer(browserState, 0, allowBrowserClients = true)
        browserServer.start()
        try {
            val preflight = preflight(browserServer, "POST")
            assertEquals(200, preflight.statusCode(), preflight.body())
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Origin").isPresent)
            assertTrue(
                commaSeparatedHeader(preflight, "Access-Control-Allow-Headers").containsAll(MCP_BROWSER_HEADERS),
                "missing allowed headers: ${preflight.headers().map()}",
            )

            val authenticated = mcp(
                INITIALIZE_REQUEST,
                port = browserServer.boundPort,
                token = browserServer.token,
                origin = BROWSER_ORIGIN,
            )
            assertTrue(
                authenticated.statusCode() in 200..299,
                "authenticated browser initialize failed: ${authenticated.statusCode()} ${authenticated.body()}",
            )

            val unauthenticated = mcp(
                INITIALIZE_REQUEST,
                port = browserServer.boundPort,
                token = null,
                origin = BROWSER_ORIGIN,
            )
            assertEquals(401, unauthenticated.statusCode())
        } finally {
            browserServer.stop()
            browserState.close()
        }
    }

    @Test
    fun browserDeletePreflightAllowsAuthenticatedSessionClose() {
        val browserState = AppState(autosaveFile = File.createTempFile("openlog-mcp-delete-cors-test", ".cache"))
        val browserServer = ControlServer(browserState, 0, allowBrowserClients = true)
        browserServer.start()
        try {
            val preflight = preflight(browserServer, "DELETE")
            assertEquals(200, preflight.statusCode(), preflight.body())
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Origin").isPresent)
            assertTrue(
                "delete" in commaSeparatedHeader(preflight, "Access-Control-Allow-Methods"),
                "DELETE missing from allowed methods: ${preflight.headers().map()}",
            )

            val session = initSession(
                port = browserServer.boundPort,
                token = browserServer.token,
                origin = BROWSER_ORIGIN,
            )
            val closed = deleteSession(browserServer, session)
            assertEquals(200, closed.statusCode(), closed.body())
            waitUntil { browserServer.mcpSessions().isEmpty() }

            val afterClose = mcp(
                """{"jsonrpc":"2.0","id":5,"method":"tools/list","params":{}}""",
                session,
                port = browserServer.boundPort,
                token = browserServer.token,
                origin = BROWSER_ORIGIN,
            )
            assertTrue(afterClose.statusCode() !in 200..299, "expected deleted session to be rejected")
        } finally {
            browserServer.stop()
            browserState.close()
        }
    }

    @Test
    fun toolsListExposesAllTools() {
        val session = initSession()
        val body = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""", session).body()
        // Keep the MCP tool registry complete, including the device capture POC surface.
        val expected = listOf(
            "list_tabs", "get_memory_status", "open_log_file", "preview_split_log_file", "split_log_file", "close_tab",
            "get_filter", "get_sequence_summary", "set_filter", "get_visible_lines", "get_line_context", "select_lines", "get_selection",
            "toggle_group", "expand_all", "collapse_all", "get_tags", "get_packages", "get_log_composition", "get_crash_sites",
            "get_issue_description", "get_annotation_sections", "get_annotation_blocks", "append_annotation_section", "set_annotation_section",
            "add_text_note", "add_log_note", "add_image_note", "update_note_block", "update_note_caption", "move_note_block", "delete_note_block",
            "clear_all_notes",
            "export_analysis", "export_filtered_log", "save_annotations", "load_annotations",
            "list_filter_presets", "apply_filter_preset", "merge_tabs", "start_tailing", "stop_tailing",
            "resolve_log_source", "get_source_file", "list_source_declarations", "get_source_declarations", "get_project_info",
            "set_highlighters", "register_source_folder", "reindex_sources", "add_manual_collapse", "add_sequence", "save_filter_preset",
            "search_similar_cases", "get_case", "set_case_metadata", "reindex_cases",
            "list_android_devices", "start_device_capture", "stop_device_capture", "get_device_screen",
            "device_tap", "device_swipe", "device_key", "device_text", "device_launch_app", "list_device_apps",
            "device_open_url", "mark_device_issue", "capture_device_screenshot", "export_capture_snapshot",
            "get_device_capture_status", "get_device_log_settings", "set_device_log_settings",
            "get_capture_operation_status",
            "list_test_suites", "get_test_suite", "create_test_suite", "update_test_suite", "delete_test_suite",
            "duplicate_test_suite", "move_test_suite", "import_test_suite", "export_test_suite",
            "create_test_case", "update_test_case", "delete_test_case", "duplicate_test_case", "move_test_case",
            "create_test_step", "update_test_step", "delete_test_step", "duplicate_test_step", "move_test_step",
            "list_test_scripts", "create_test_script", "update_test_script", "delete_test_script", "move_test_script",
            "try_test_script", "rewrite_test_recording", "restore_test_recording_raw",
            "list_shared_steps", "create_shared_step", "update_shared_step", "delete_shared_step", "move_shared_step",
            "get_edition", "set_edition",
            "run_test_suite", "list_test_targets", "get_test_run_status", "list_test_runs", "get_test_run_report", "cancel_test_run",
            "resolve_test_confirmation", "resume_paused_step", "resolve_manual_step", "test_lane_tool_call",
            "apply_step_fix", "mark_agent_error", "rerun_test_step",
            "create_issue_from_step", "list_issues", "get_issue", "update_issue", "delete_issue", "send_issue_to_tracker",
        )
        assertEquals(128, expected.size)
        expected.forEach { name -> assertTrue(body.contains("\"$name\""), "tools/list missing $name:\n$body") }
        assertTrue(body.contains("mapped to physical pixels automatically"), "gesture tool descriptions need the image-coordinate contract:\n$body")
        assertTrue(body.contains("Wait for completion before starting another capture"), "stop/start ordering needs to be documented:\n$body")
        assertTrue(
            body.contains("DLT or script capture tab") && body.contains("never a screenshot"),
            "the stop, mark and export tools say they also work for DLT and script captures:\n$body",
        )
    }

    @Test
    fun anExternalClientCannotAnswerAConfirmationCard() {
        for (allow in listOf(true, false)) {
            val response = mcp(
                """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"resolve_test_confirmation",""" +
                    """"arguments":{"runId":"run-1","confirmationId":"card-1","allow":$allow}}}""",
                initSession(),
            )
            assertTrue(response.body().contains("Only the person using Indagium"), response.body())
        }
    }

    @Test
    fun serverInitializationExplainsDeviceCaptureWorkflow() {
        val response = mcp(INITIALIZE_REQUEST)
        assertTrue(response.statusCode() in 200..299, "initialize failed: ${response.statusCode()} ${response.body()}")
        assertTrue(response.body().contains("attached Android device"), response.body())
        assertTrue(response.body().contains("get_device_screen"), response.body())
        assertTrue(response.body().contains("newCapture=true"), response.body())
    }

    @Test
    fun toolsListDeclaresLevelsEnum() {
        // set_filter.levels must advertise its single-char enum so a compliant client can't send a
        // value the handler would reject (and that used to silently blackout the whole view).
        val session = initSession()
        val body = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""", session).body()
        val levelsSchema = Regex(""""levels":\{[^{}]*\{[^{}]*\}[^{}]*\}""").find(body)?.value
            ?: error("no levels property found in tools/list:\n$body")
        listOf("V", "D", "I", "W", "E", "A").forEach {
            assertTrue(levelsSchema.contains("\"$it\""), "levels schema missing enum value $it:\n$levelsSchema")
        }
    }

    @Test
    fun setFilterRejectsUnknownLevelKeyWithoutBlackout() {
        // Regression: a malformed level string used to be silently dropped; if every supplied key
        // was bad the levels set collapsed to empty, hiding every row while returning {ok:true}.
        state.tabs = listOf(mkTab("t1", "s.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))
        val before = state.tab("t1")!!.filter.levels
        val session = initSession()
        val body = mcp(
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"set_filter","arguments":{"tabId":"t1","levels":["Error"]}}}""",
            session,
        ).body()
        assertTrue(body.contains("unknown level key"), "expected an explicit error:\n$body")
        assertEquals(before, state.tab("t1")!!.filter.levels, "levels must be unchanged after a rejected update")
    }

    @Test
    fun toolsListDeclaresLineIdsAsIntegersNotStrings() {
        // Regression: the schema used to hardcode every array property as items:{type:string},
        // which measurably nudges client models toward quoting line ids (observed with a local
        // Gemma build). add_log_note and select_lines must advertise integer items.
        val session = initSession()
        val body = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""", session).body()
        val lineIdsSchemas = Regex(""""lineIds":\{[^}]*\}""").findAll(body).map { it.value }.toList()
        assertTrue(lineIdsSchemas.isNotEmpty(), "no lineIds property found in tools/list:\n$body")
        lineIdsSchemas.forEach { s ->
            assertTrue(s.contains("integer"), "lineIds schema should declare integer items:\n$s")
            assertTrue(!s.contains("\"string\""), "lineIds schema should not declare string items:\n$s")
        }
    }

    @Test
    fun toolsListDeclaresAnnotationSectionEnum() {
        val session = initSession()
        val body = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""", session).body()
        val sectionSchema = Regex(""""section":\{[^}]*\}""").findAll(body).map { it.value }
            .firstOrNull { it.contains("prefix") && it.contains("suffix") }
            ?: error("no annotation section schema found in tools/list:\n$body")
        assertTrue(sectionSchema.contains("\"prefix\""), "annotation section enum missing prefix:\n$sectionSchema")
        assertTrue(sectionSchema.contains("\"suffix\""), "annotation section enum missing suffix:\n$sectionSchema")
    }

    @Test
    fun toolCallReadsLiveAppState() {
        state.tabs = listOf(mkTab("t1", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))
        val session = initSession()
        val body = mcp(
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_tabs","arguments":{}}}""",
            session,
        ).body()
        // The tool result is Json.encode(listTabs()) embedded as escaped JSON in the MCP text
        // content, so ids/filenames appear as e.g. \"id\":\"t1\" — match on the plain substrings.
        assertTrue(body.contains("sample.log"), "list_tabs didn't reflect AppState:\n$body")
        assertTrue(body.contains("id\\\":\\\"t1"), "list_tabs missing tab id:\n$body")
    }

    @Test
    fun toolsListDeclaresSequencesAndMessageRulesAsObjectArraysNotStrings() {
        // Regression: sequences/messageRules used to be declared as items:{type:string} even though
        // the backend (IndagiumToolOperations.parseSequences/parseMessageRules) requires objects with
        // named fields — every object a compliant client sent was silently dropped by Json.mapList,
        // so the AI could observe nothing happen and report it "can't" add a sequence. If this
        // schema regresses to string items, that failure mode is back.
        val session = initSession()
        val body = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""", session).body()

        val sequences = jsonPropertyValue(body, "sequences")
        assertTrue(sequences.contains("\"items\":{\"type\":\"object\""), "sequences items should be objects:\n$sequences")
        assertTrue(sequences.contains("\"matchText\""), "sequences item missing matchText:\n$sequences")
        assertTrue(sequences.contains("\"required\":[\"matchText\"]"), "sequences item missing required matchText:\n$sequences")
        assertTrue(!sequences.contains("\"color\""), "sequences item should not document server-assigned color:\n$sequences")

        val messageRules = jsonPropertyValue(body, "messageRules")
        assertTrue(messageRules.contains("\"items\":{\"type\":\"object\""), "messageRules items should be objects:\n$messageRules")
        assertTrue(messageRules.contains("\"pattern\""), "messageRules item missing pattern:\n$messageRules")
        assertTrue(messageRules.contains("\"required\":[\"pattern\"]"), "messageRules item missing required pattern:\n$messageRules")
    }

    // Extracts the raw JSON object literal for a top-level `"key":{...}` property by brace-counting
    // from its first `{`, rather than a regex — the sequences/messageRules item schemas nest several
    // levels deep (array -> object -> properties -> per-field objects), too deep for the bracket-
    // depth-1 regexes the simpler schema tests above use.
    private fun jsonPropertyValue(body: String, key: String): String {
        val marker = "\"$key\":"
        val markerIdx = body.indexOf(marker)
        if (markerIdx < 0) error("no \"$key\" property found in tools/list:\n$body")
        val start = markerIdx + marker.length
        require(body.getOrNull(start) == '{') { "expected an object value for $key at index $start:\n$body" }
        var depth = 0
        for (i in start until body.length) {
            when (body[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return body.substring(start, i + 1)
                }
            }
        }
        error("unterminated object for $key:\n$body")
    }

    @Test
    fun setFilterAddsSequencesSuppliedAsObjectsOverMcp() {
        // The actual reproduction of the original bug: an MCP client sending sequences as an array
        // of objects (per the schema) through the real JSON-RPC tools/call transport — not just the
        // REST body decode path — must land as real SequenceDefs, not be silently dropped.
        state.tabs = listOf(mkTab("t1", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))
        val session = initSession()
        val body = mcp(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"set_filter",""" +
                """"arguments":{"tabId":"t1","sequences":[{"matchText":"boot","tag":"App"}]}}}""",
            session,
        ).body()
        // The tool result is JSON-encoded then embedded as escaped text content (see
        // toolCallReadsLiveAppState above) — match the escaped form, not a bare "ok":true.
        assertTrue(body.contains("\\\"ok\\\":true"), body)
        assertEquals(1, state.tab("t1")!!.filter.sequences.size)
        assertEquals("boot", state.tab("t1")!!.filter.sequences.single().matchText)
    }

    @Test
    fun setHighlightersAcceptsWholeLineScopeAndCaseAndEchoesThemBack() {
        state.tabs = listOf(mkTab("t1", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))
        val session = initSession()
        val body = mcp(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"set_highlighters","arguments":{"tabId":"t1",""" +
                """"highlighters":[{"pattern":"boot","wholeLine":true,"target":"message","tag":"App","caseSensitive":true,""" +
                """"color":"#FF8800","textColor":"#000000"},{"pattern":"plain"}]}}}""",
            session,
        ).body()

        assertTrue(body.contains("\\\"ok\\\":true"), body)
        val (scoped, plain) = state.tab("t1")!!.filter.highlighters
        assertTrue(scoped.wholeLine)
        assertEquals(HighlightTarget.MESSAGE, scoped.target)
        assertEquals("App", scoped.tag)
        assertTrue(scoped.caseSensitive)
        assertEquals(Color(0xFF000000), scoped.textColor)
        assertTrue(scoped.kloggStyle)
        assertTrue(scoped.backgroundEnabled)
        // Everything omitted stays what highlighters always were: match-only, anywhere, insensitive.
        assertFalse(plain.wholeLine)
        assertEquals(HighlightTarget.ANY, plain.target)
        assertEquals(null, plain.tag)
        assertFalse(plain.caseSensitive)
        assertEquals(null, plain.textColor)
        assertFalse(plain.kloggStyle)
        // The echo carries the new fields.
        assertTrue(body.contains("wholeLine"), body)
        assertTrue(body.contains("caseSensitive"), body)
        assertTrue(body.contains("textColor"), body)
    }

    @Test
    fun setHighlightersSupportsNativeForegroundAndTypographyWithExplicitCompatibilityMode() {
        state.tabs = listOf(mkTab("t1", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))
        val body = mcp(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"set_highlighters","arguments":{"tabId":"t1",""" +
                """"highlighters":[{"pattern":"green","color":"#40112233","textColor":"#8044CC66","kloggStyle":false,""" +
                """"backgroundEnabled":false,"fontFamily":"Retain missing font","bold":false,"italic":true,""" +
                """"captureGroupsOnly":true,"colorVariance":25}]}}}""",
            initSession(),
        ).body()
        assertTrue(body.contains("\\\"ok\\\":true"), body)
        val rule = state.tab("t1")!!.filter.highlighters.single()
        assertFalse(rule.kloggStyle)
        assertFalse(rule.backgroundEnabled)
        assertEquals(Color(0x40112233), rule.color)
        assertEquals(Color(0x8044CC66), rule.textColor)
        assertEquals("Retain missing font", rule.fontFamily)
        assertEquals(false, rule.bold)
        assertEquals(true, rule.italic)
        assertTrue(rule.captureGroupsOnly)
        assertEquals(25, rule.colorVariance)
        listOf("kloggStyle", "backgroundEnabled", "fontFamily", "bold", "italic", "captureGroupsOnly", "colorVariance").forEach {
            assertTrue(body.contains(it), "missing field in echo: $it, $body")
        }
    }

    @Test
    fun setHighlightersRejectsAnUnknownTarget() {
        state.tabs = listOf(mkTab("t1", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))
        val session = initSession()
        val body = mcp(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"set_highlighters","arguments":{"tabId":"t1",""" +
                """"highlighters":[{"pattern":"boot","target":"nowhere"}]}}}""",
            session,
        ).body()

        assertTrue(body.contains("invalid target"), body)
        assertTrue(state.tab("t1")!!.filter.highlighters.isEmpty())
    }

    @Test
    fun setHighlightersDescriptionDocumentsTheNewFields() {
        val session = initSession()
        val body = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""", session).body()
        listOf("wholeLine", "target", "caseSensitive", "textColor", "kloggStyle", "backgroundEnabled", "fontFamily", "bold", "italic").forEach {
            assertTrue(body.contains(it), "set_highlighters description missing $it")
        }
    }

    @Test
    fun toolCallWithArgumentsMutatesAppState() {
        state.tabs = listOf(
            mkTab(
                "t1", "sample.log",
                (1..5).map { LogEntry(it, "10:00:0$it.000", if (it == 3) LogLevel.E else LogLevel.I, "App", "line $it") },
            ),
        )
        val session = initSession()
        // set_filter to errors-only, then read it back through get_filter — proves typed args
        // (arrays) flow through the JsonObject -> arg-map conversion into the shared handlers.
        mcp(
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"set_filter","arguments":{"tabId":"t1","levels":["E"]}}}""",
            session,
        )
        assertEquals(setOf(LogLevel.E), state.tab("t1")!!.filter.levels)
    }

    @Test
    fun toolCallResolvesLogSourceForIndexedFixture() {
        // resolve_log_source needs its own AppState with a real (synchronously built, so no race
        // with the async reindexSources() path) source index — build one on the side rather than
        // reusing the class-level state/server, which have no source folders configured.
        val dir = kotlin.io.path.createTempDirectory("openlog-mcp-resolve").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        File(srcDir, "Widgets.kt").writeText(
            """
            package demo

            const val TAG = "Widgets"

            class WidgetHost {
                fun attach(id: String) {
                    Log.d(TAG, "widget attached ${'$'}id")
                }
            }
            """.trimIndent(),
        )
        val indexFile = File(dir, "source-index")
        SourceIndexStore.save(SourceIndexer.build(listOf(srcDir)), indexFile)
        val indexedState = AppState(autosaveFile = File(dir, "state.cache"), sourceIndexFile = indexFile)
        indexedState.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }
        waitUntil { indexedState.sourceIndex != null }

        val indexedServer = ControlServer(indexedState, 0)
        indexedServer.start()
        try {
            val session = initSession(port = indexedServer.boundPort, token = indexedServer.token)
            val body = mcp(
                """{"jsonrpc":"2.0","id":6,"method":"tools/call",""" +
                    """"params":{"name":"resolve_log_source","arguments":{"tag":"Widgets","message":"widget attached 42"}}}""",
                session, port = indexedServer.boundPort, token = indexedServer.token,
            ).body()
            assertTrue(body.contains("attach"), "resolve_log_source didn't find the fixture method:\n$body")
        } finally {
            indexedServer.stop()
            indexedState.close()
        }
    }

    @Test
    fun mcpSessionIsListedAndDisconnectDropsIt() {
        val session = initSession()
        // mcpSessions() is keyed by the SDK's internal ServerSession.sessionId, which is a
        // separate UUID from the transport-level Mcp-Session-Id HTTP header used for routing.
        val info = server.mcpSessions().singleOrNull() ?: error("expected exactly one mcp session: ${server.mcpSessions()}")
        assertEquals("test", info.name)
        assertEquals("1", info.version)

        server.disconnectMcpSession(info.id)
        waitUntil { server.mcpSessions().isEmpty() }

        // The transport is gone, so a follow-up call on the old (header-based) session id must be rejected.
        val afterClose = mcp("""{"jsonrpc":"2.0","id":5,"method":"tools/list","params":{}}""", session)
        assertTrue(afterClose.statusCode() !in 200..299, "expected disconnected session to be rejected")
    }

    @Test
    fun staleMcpSessionWithNoListeningChannelIsReapedAutomatically() {
        // Regression for orphaned "lmstudio-mcp-server-session" entries piling up: a client that
        // never opens the GET/SSE stream a server would use to deliver a spontaneous ping (this
        // test harness is exactly that, like a real client that lost its listening connection)
        // must eventually be dropped by the periodic reaper instead of lingering forever.
        val reaping = ControlServer(state, 0, mcpReapIntervalMs = 30, mcpPingTimeoutMs = 200)
        reaping.start()
        try {
            initSession(port = reaping.boundPort, token = reaping.token)
            assertEquals(1, reaping.mcpSessions().size)

            waitUntil(timeoutMs = 5_000) { reaping.mcpSessions().isEmpty() }
        } finally {
            reaping.stop()
        }
    }

    private fun waitUntil(timeoutMs: Long = 2_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) error("condition not met within ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    @Test
    fun mcpEndpointRejectsInitializeWithoutToken() {
        // Proves the auth gate covers the native MCP transport too, not just the REST routes —
        // ControlServerTest covers the REST side.
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.boundPort}/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE_REQUEST))
            .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(401, resp.statusCode())
    }

    @Test
    fun mcpEndpointRejectsInitializeWithWrongToken() {
        val resp = mcp(INITIALIZE_REQUEST, token = "not-the-real-token")
        assertEquals(401, resp.statusCode())
    }
}
