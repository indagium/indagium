package com.indagium.debug

import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.TestCase
import com.indagium.testing.run.streamTargetCatalog
import com.indagium.testing.store.StoreResult
import com.indagium.ui.AppState
import com.indagium.utils.Json
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val SECRET_PATH = "/home/someone/secret-bench/run.sh"

/** The `target` of a run_test_suite lane and list_test_targets, over synthetic saved configurations. */
class TestRunTargetsTest {
    private lateinit var dir: File
    private lateinit var state: AppState
    private lateinit var operations: IndagiumToolOperations

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("test-run-targets").toFile()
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
                dltCaptureHost = "10.0.0.5",
                dltCapturePort = 3490,
                scriptCaptureConfigurations = listOf(
                    ScriptCaptureConfiguration("script-1", "Bench rig", CaptureScript(SECRET_PATH, "/bin/sh"), logProfileId = "dlt"),
                ),
                scriptVideoConfigurations = listOf(ScriptVideoConfiguration("video-1", "Bench camera", CaptureScript(SECRET_PATH))),
                scriptControlConfigurations = listOf(ScriptControlConfiguration("control-1", "Bench control", CaptureScript(SECRET_PATH))),
            )
        }
        operations = IndagiumToolOperations(state)
    }

    @AfterTest
    fun tearDown() {
        state.close()
        dir.deleteRecursively()
    }

    private val catalog get() = streamTargetCatalog(state.settings, state::logFormatProfile)

    private fun parse(vararg lane: Pair<String, Any?>): LaneTarget = parseLaneTarget("lanes[0]", mapOf(*lane), catalog)

    private fun problem(vararg lane: Pair<String, Any?>): String = assertFailsWith<ToolArgException> { parse(*lane) }.message.orEmpty()

    @Test
    fun aDltTargetAndAScriptTargetParseWithTheirScriptsAndAnAndroidSerialStillWorks() {
        val dlt = parse("target" to mapOf("kind" to "dlt", "host" to "10.0.0.5", "port" to 3490, "controlConfigurationId" to "control-1"))
        assertIs<LaneTarget.Stream>(dlt)
        assertEquals(StreamTargetKind.DLT, dlt.kind)
        assertEquals("10.0.0.5:3490", dlt.endpoint)
        assertEquals("control-1", dlt.controlConfigurationId)
        assertEquals(null, dlt.videoConfigurationId, "the launcher's choices are not inherited by a tool call")

        val script = parse("target" to mapOf("kind" to "script", "configurationId" to "script-1", "videoConfigurationId" to "video-1"))
        assertIs<LaneTarget.Stream>(script)
        assertEquals("Bench rig", script.name)
        assertEquals("video-1", script.videoConfigurationId)

        assertEquals(LaneTarget.AndroidDevice("SER-1"), parse("deviceSerial" to "SER-1"))
    }

    @Test
    fun dltPortsAreCheckedBeforeTheyCanWrapAroundToAValidPort() {
        fun target(port: Long) = "target" to mapOf("kind" to "dlt", "host" to "h", "port" to port)
        for (port in listOf(0L, 65_536L, 4_294_970_786L, -4_294_963_806L)) {
            assertTrue(problem(target(port)).contains("between 1 and 65535"), "port $port")
        }
        for (port in listOf(3490.5, 0.5, 65_535.5, Double.NaN)) {
            assertTrue(problem("target" to mapOf("kind" to "dlt", "host" to "h", "port" to port)).contains("port has the wrong type"), "port $port")
        }
        val whole = parse("target" to mapOf("kind" to "dlt", "host" to "h", "port" to 3490.0))
        assertEquals("h:3490", assertIs<LaneTarget.Stream>(whole).endpoint, "a JSON number written as 3490.0 is a whole number")
        for (port in listOf(1L, 65_535L)) {
            assertEquals("h:$port", assertIs<LaneTarget.Stream>(parse(target(port))).endpoint)
        }
    }

    @Test
    fun aLaneNeedsExactlyOneOfDeviceSerialAndTargetAndEveryIdIsChecked() {
        assertTrue(problem("deviceSerial" to "SER-1", "target" to mapOf("kind" to "dlt")).contains("either deviceSerial or target, not both"))
        assertTrue(problem().contains("give deviceSerial"))
        assertTrue(problem("target" to "dlt").contains("wrong type"))
        assertTrue(problem("target" to mapOf("kind" to "ssh")).contains("kind must be one of dlt, script"))
        assertTrue(problem("target" to mapOf("kind" to "dlt", "port" to 3490)).contains("host is required"))
        assertTrue(problem("target" to mapOf("kind" to "dlt", "host" to "h")).contains("port is required"))
        assertTrue(problem("target" to mapOf("kind" to "dlt", "host" to "h", "port" to 70_000)).contains("between 1 and 65535"))
        assertTrue(problem("target" to mapOf("kind" to "dlt", "host" to "a b", "port" to 1)).contains("spaces"))
        assertTrue(problem("target" to mapOf("kind" to "script")).contains("configurationId is required"))
        assertTrue(problem("target" to mapOf("kind" to "script", "configurationId" to "nope")).contains("not a saved script capture"))
        assertTrue(problem("target" to mapOf("kind" to "script", "configurationId" to "script-1", "host" to "h")).contains("DLT target only"))
        assertTrue(problem("target" to mapOf("kind" to "dlt", "host" to "h", "port" to 1, "videoConfigurationId" to "x")).contains("not a saved video script"))
        val control = problem("target" to mapOf("kind" to "dlt", "host" to "h", "port" to 1, "controlConfigurationId" to "x"))
        assertTrue(control.contains("not a saved control script"), control)
    }

    @Test
    fun listTestTargetsNamesTheConfigurationsAndNeverALocalPath() {
        state.updateSettings {
            it.copy(
                scriptVideoConfigurations = it.scriptVideoConfigurations +
                    ScriptVideoConfiguration("archive", "Archive", CaptureScript(SECRET_PATH), container = CaptureVideoContainer.MP4),
            )
        }
        val listing = runBlocking { operations.toolGateway.executeSuspending("list_test_targets", emptyMap()) }
        val text = Json.encode(listing)
        assertFalse(SECRET_PATH in text || "/bin/sh" in text, text)
        @Suppress("UNCHECKED_CAST")
        val map = Json.decode(text) as Map<String, Any?>
        val dlt = map["dlt"] as Map<*, *>
        assertEquals("10.0.0.5", dlt["host"])
        assertEquals(3490, (dlt["port"] as Number).toInt())
        assertEquals("script-1", ((map["scripts"] as List<*>).single() as Map<*, *>)["configurationId"])
        val videos = (map["videos"] as List<*>).map { it as Map<*, *> }.associateBy { it["id"] }
        assertEquals("Bench camera", videos.getValue("video-1")["name"])
        assertEquals(true, videos.getValue("video-1")["liveScreen"])
        assertEquals(false, videos.getValue("archive")["liveScreen"])
        assertEquals("Bench control", ((map["controls"] as List<*>).single() as Map<*, *>)["name"])
        assertNotNull(map["devices"])
    }

    @Test
    fun theApprovalNamesTheTargetAndItsScriptsByTheirSavedNames() {
        val suite = (state.testLibraryManager.createTestSuite("Suite") as StoreResult.Ok).value
        (state.testLibraryManager.createTestCase(suite.id, TestCase("", "Case")) as StoreResult.Ok)
        val lane = mapOf(
            "profileId" to "external",
            "target" to mapOf(
                "kind" to "script", "configurationId" to "script-1", "videoConfigurationId" to "video-1", "controlConfigurationId" to "control-1",
            ),
        )
        val details = assertNotNull(describeRunSuiteCall(state, mapOf("suiteId" to suite.id, "lanes" to listOf(lane)), "Developer Claude"))
        val text = details.fields.joinToString("\n") { "${it.first}: ${it.second}" } + details.summary
        assertTrue("Bench rig" in text, text)
        assertTrue("video script Bench camera" in text && "control script Bench control" in text, text)
        assertFalse(SECRET_PATH in text, text)
    }

    @Test
    fun theApprovalShowsTheAndroidRecordingSettingsOnlyForAndroidLanes() {
        val suite = (state.testLibraryManager.createTestSuite("Suite") as StoreResult.Ok).value
        (state.testLibraryManager.createTestCase(suite.id, TestCase("", "Case")) as StoreResult.Ok)
        val stream = mapOf("profileId" to "external", "target" to mapOf("kind" to "script", "configurationId" to "script-1"))
        val android = mapOf("profileId" to "external", "deviceSerial" to "SER-A")

        fun recording(vararg lanes: Map<String, Any?>) =
            assertNotNull(describeRunSuiteCall(state, mapOf("suiteId" to suite.id, "lanes" to lanes.toList()), "Developer Claude"))
                .fields.filter { it.first.startsWith("Recording") }

        val streamOnly = recording(stream)
        assertEquals(listOf("Recording"), streamOnly.map { it.first })
        assertTrue("the target's log" in streamOnly.single().second, streamOnly.toString())
        assertFalse("screen video" in streamOnly.single().second || "device display" in streamOnly.single().second, streamOnly.toString())

        val androidOnly = recording(android)
        assertEquals(listOf("Recording"), androidOnly.map { it.first })
        assertTrue("device display" in androidOnly.single().second, androidOnly.toString())

        val mixed = recording(android, stream)
        assertEquals(listOf("Recording (Android lanes)", "Recording (DLT and script lanes)"), mixed.map { it.first })
    }

    @Test
    fun theApprovalListsTheCaptureScriptsAStreamLaneLaunchesByName() {
        val suite = (state.testLibraryManager.createTestSuite("Suite") as StoreResult.Ok).value
        (state.testLibraryManager.createTestCase(suite.id, TestCase("", "Case")) as StoreResult.Ok)
        state.updateSettings { it.copy(dltResetScript = CaptureScript("/opt/dlt/reset.sh")) }
        val stream = mapOf(
            "profileId" to "external",
            "target" to mapOf(
                "kind" to "script", "configurationId" to "script-1", "videoConfigurationId" to "video-1", "controlConfigurationId" to "control-1",
            ),
        )
        val dlt = mapOf("profileId" to "external", "target" to mapOf("kind" to "dlt", "host" to "10.0.0.5", "port" to 3490))
        val android = mapOf("profileId" to "external", "deviceSerial" to "SER-A")

        fun scripts(vararg lanes: Map<String, Any?>) =
            assertNotNull(describeRunSuiteCall(state, mapOf("suiteId" to suite.id, "lanes" to lanes.toList()), "Developer Claude"))
                .fields.single { it.first == "Scripts that may run" }.second

        assertEquals("(none)", scripts(android), "a suite without scripts on an Android lane runs none")
        val streamScripts = scripts(stream, stream).lines()
        assertEquals(
            listOf(
                "Bench rig (log script, runs for the whole lane, on this computer)",
                "Bench camera (video script, runs for the whole lane, on this computer)",
                "Bench control (control script, runs for each input action, on this computer)",
            ),
            streamScripts,
            "every saved script the lane starts is named once, by its saved name and never its path",
        )
        assertEquals(listOf("DLT reset script (target reset, on this computer)"), scripts(dlt).lines())
    }
}
