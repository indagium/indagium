package com.indagium.ai

import com.indagium.debug.IndagiumToolGateway
import com.indagium.debug.IndagiumToolOperations
import com.indagium.debug.MCP_TOOLS
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.ui.AppState
import com.indagium.ui.mkTab
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A model's function-call arguments keep their JSON type: quoted text stays text unless the tool declares a number or boolean. */
class AiToolArgumentTypesTest {
    private lateinit var dir: File
    private lateinit var state: AppState

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("ai-argument-types").toFile()
        state = AppState(
            autosaveFile = File(dir, "state.cache"), autoExportNotes = false, notesDir = File(dir, "notes"), archiveCacheDir = File(dir, "archive"),
            customCommandsDir = File(dir, "commands"), controlTokenFile = File(dir, "token"), sourceIndexFile = File(dir, "source-index"),
            testingDir = File(dir, "testing"),
        )
        state.tabs = listOf(mkTab("a", "a.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "status 404"))))
        state.activeTabId = "a"
    }

    @AfterTest
    fun tearDown() {
        state.close()
        dir.deleteRecursively()
    }

    /** What the handler of [tool] receives for [argumentsJson], with the real catalogue schema. */
    private fun received(tool: String, argumentsJson: String): Map<String, Any?> = runBlocking {
        var seen: Map<String, Any?>? = null
        val gateway = IndagiumToolGateway(
            catalog = MCP_TOOLS.filter { it.name == tool },
            handlers = mapOf(tool to { arguments: Map<String, Any?> -> seen = arguments; mapOf("ok" to true) }),
        )
        AiToolExecutionCoordinator(gateway).execute(AiRun(tabId = "a"), LlmToolCall("call-1", tool, argumentsJson))
        checkNotNull(seen) { "$tool did not reach its handler" }
    }

    @Test
    fun quotedValuesOfStringParametersStayText() {
        assertEquals("1234", received("device_text", """{"text":"1234"}""")["text"])
        assertEquals("404", received("search_similar_cases", """{"query":"404"}""")["query"])
        assertEquals("true", received("search_similar_cases", """{"query":"true"}""")["query"])
        assertEquals("1e5", received("search_similar_cases", """{"query":"1e5"}""")["query"])
        assertEquals("NaN", received("search_similar_cases", """{"query":"NaN"}""")["query"])
        assertEquals(listOf("404", "true"), received("search_similar_cases", """{"query":"x","tags":["404","true"]}""")["tags"])
    }

    @Test
    fun unquotedAndQuotedValuesOfNumberAndBooleanParametersAreNumbersAndBooleans() {
        assertEquals(5.0, received("search_similar_cases", """{"query":"x","limit":5}""")["limit"])
        assertEquals(5.0, received("search_similar_cases", """{"query":"x","limit":"5"}""")["limit"])
        assertEquals("five", received("search_similar_cases", """{"query":"x","limit":"five"}""")["limit"])

        val filter = received("set_filter", """{"tabId":"a","kwRegex":"true","messageRules":[{"pattern":"404","include":"false"}]}""")
        assertEquals(true, filter["kwRegex"])
        val rule = (filter["messageRules"] as List<*>).single() as Map<*, *>
        assertEquals("404", rule["pattern"])
        assertEquals(false, rule["include"])
    }

    @Test
    fun aNumericNameAndQuotedBooleansWorkThroughTheRealHandlers() = runBlocking<Unit> {
        val coordinator = AiToolExecutionCoordinator(IndagiumToolOperations(state).toolGateway)

        val created = coordinator.execute(AiRun(tabId = "a"), LlmToolCall("call-1", "create_test_suite", """{"name":"404"}"""))
        assertEquals("404", state.testLibraryManager.testLibrary.suites.singleOrNull()?.name, created.content)

        // `highlighters` items have no declared shape, so the handler itself reads the quoted booleans.
        val highlighted = coordinator.execute(
            AiRun(tabId = "a"),
            LlmToolCall("call-2", "set_highlighters", """{"tabId":"a","highlighters":[{"pattern":"404","regex":"true","wholeLine":"true"}]}"""),
        )
        val highlighter = assertNotNull(state.tab("a")!!.filter.highlighters.singleOrNull(), highlighted.content)
        assertEquals("404", highlighter.pattern)
        assertTrue(highlighter.regex && highlighter.wholeLine, highlighted.content)
    }
}
