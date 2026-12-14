package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.indagium.capture.CaptureLogSource
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.StreamCaptureManifest
import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormat
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class)
class ScriptCaptureTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun addsASourceFromTheDropdownAndRestoresItsProfileAndParameters() {
        val autosave = files.newFile("workspace.cache")
        val script = files.newFile("capture.sh")
        val reset = files.newFile("reset.sh")
        val state = AppState(autosaveFile = autosave, autoExportNotes = false)
        try {
            showLauncher(state)
            click("capture-add-configuration")
            enter("capture-configuration-name", "My collector")
            enter("capture-configuration-command-path", script.absolutePath)
            click("capture-configuration-profile")
            click("capture-configuration-profile-option-3")
            click("capture-configuration-add-parameter")
            enter("capture-configuration-parameter-0", "target")
            click("capture-configuration-parameter-0-required")
            enter("capture-configuration-reset-path", reset.absolutePath)
            click("capture-configuration-save")

            rule.onNodeWithTag("capture-source-dropdown").assertTextEquals("My collector")
            rule.onNodeWithTag("capture-start").assertIsNotEnabled()
            enter("capture-parameter-target", "test-device.local")
            val saved = state.settings.scriptCaptureConfigurations.single()
            assertEquals("plain-text", saved.logProfileId)
            assertEquals(listOf(CaptureScriptParameter("target", "test-device.local", required = true)), saved.parameters)
            click("capture-source-dropdown")
            click("capture-source-logcat")
            rule.onNodeWithTag("capture-source-dropdown").assertTextEquals("Logcat")
            click("capture-source-dropdown")
            click("capture-source-${saved.id}")
            rule.onNodeWithTag("capture-parameter-target").assertTextEquals("test-device.local")
        } finally {
            state.close()
        }
        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            val saved = restored.settings.scriptCaptureConfigurations.single()
            assertEquals(saved.id, restored.settings.selectedScriptCaptureId)
            assertEquals(script.absolutePath, saved.script.path)
            assertEquals(reset.absolutePath, saved.resetScript.path)
            assertEquals("plain-text", saved.logProfileId)
            assertEquals("test-device.local", saved.parameters.single().value)
        } finally {
            restored.close()
        }
    }

    @Test
    fun scriptStdoutUsesTheSelectedCsvProfileLiveAndDrainsTheLastRow() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "capture source.sh").apply {
            writeText(
                """
                printf 'service,message\nworker,"%s"\n' "${'$'}{1#--target=}"
                printf 'diagnostic on stderr\n' >&2
                while [ ! -f finish ]; do sleep 0.05; done
                printf 'worker,final row'
                """.trimIndent(),
            )
        }
        val profile = LogFormatProfile(
            id = "capture-csv", name = "Capture CSV", engine = LogFormatEngine.CSV,
            fieldMappings = mapOf(LogFieldRole.MESSAGE to "message", LogFieldRole.COMPONENT to "service"),
        )
        val state = AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false)
        val target = "my target; literal value"
        val configuration = ScriptCaptureConfiguration(
            "example", "My collector", CaptureScript(script.absolutePath), profile.id,
            listOf(CaptureScriptParameter("target", target, required = true)),
        )
        try {
            state.updateSettings { it.copy(captureSessionsDir = directory.absolutePath, customLogFormatProfiles = listOf(profile)) }
            state.saveScriptCaptureConfiguration(configuration)
            val id = requireNotNull(state.startScriptCaptureTab(configuration.id))
            rule.waitUntil(5_000) { state.tab(id)?.logData?.singleOrNull()?.msg == target }
            val active = requireNotNull(state.tab(id))
            assertEquals(true, active.tailing)
            assertEquals("worker", active.logData.single().tag)
            assertEquals(profile.id, active.logFormatProfileId)
            File(directory, "finish").createNewFile()

            rule.waitUntil(5_000) { state.manualCaptureTabId == null }
            val complete = requireNotNull(state.tab(id))
            assertEquals(listOf(target, "final row"), complete.logData.map { it.msg })
            assertEquals("service,message\nworker,\"$target\"\nworker,final row", File(requireNotNull(complete.sourcePath)).readText())
        } finally {
            File(directory, "finish").createNewFile()
            state.close()
        }
    }

    @Test
    fun binaryScriptDltFitsTheExactSessionLimitWithAFirstOutputTimestamp() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val data = dltStorageHeader() + dltTestFrame("Script DLT row")
        File(directory, "output.bin").writeBytes(data)
        val script = File(directory, "dlt.sh").apply { writeText("cat output.bin\n") }
        val state = AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false)
        try {
            state.updateSettings {
                it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(sessionLimitBytes = data.size.toLong()))
            }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("example", "Binary output", CaptureScript(script.absolutePath), "automotive-dlt"))
            val id = requireNotNull(state.startScriptCaptureTab("example"))
            rule.waitUntil(5_000) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(id))
            assertEquals(LogFormat.DLT, tab.logFormat)
            assertEquals("Script DLT row", tab.logData.single().msg)
            val recording = File(requireNotNull(tab.sourcePath))
            assertEquals(data.toList(), recording.readBytes().toList())
            assertNotNull(StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording))?.firstLogOutputEpochMs)
        } finally {
            state.close()
        }
    }

    @Test
    fun stoppingAQuietScriptClosesTheProcessAndKeepsItsRecordedRows() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "capture.sh").apply { writeText("printf 'running\\n'\nexec sleep 30\n") }
        val state = AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false)
        try {
            state.updateSettings { it.copy(captureSessionsDir = directory.absolutePath) }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("example", "Live script", CaptureScript(script.absolutePath), "plain-text"))
            val id = requireNotNull(state.startScriptCaptureTab("example"))
            rule.setContent { state.tab(id)?.let { StreamCaptureStrip(state, it, {}) } }
            rule.waitUntil(5_000) { state.tab(id)?.logData?.singleOrNull()?.msg == "running" }
            click("capture-stream-stop")
            rule.waitUntil(5_000) { state.manualCaptureTabId == null }

            val tab = requireNotNull(state.tab(id))
            assertFalse(tab.tailing)
            assertEquals("running", tab.logData.single().msg)
            assertEquals("running\n", File(requireNotNull(tab.sourcePath)).readText())
        } finally {
            state.close()
        }
    }

    @Test
    fun dltResetIsConfiguredAndRunsOnlyAfterConfirmationWithTheSelectedEndpoint() {
        assumeTrue(File("/bin/sh").canExecute())
        val script = files.newFile("reset.sh").apply { writeText("printf '%s\\n' \"\$@\" > reset-arguments\n") }
        val invocation = File(script.parentFile, "reset-arguments")
        val state = AppState(autosaveFile = files.newFile("workspace.cache"), autoExportNotes = false)
        try {
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            showLauncher(state)
            click("capture-dlt-configure-reset")
            enter("capture-dlt-reset-command-path", script.absolutePath)
            click("capture-dlt-save-reset")
            enter("capture-dlt-host", "test-device.local")
            enter("capture-dlt-port", "3501")
            click("capture-reset-target")
            assertFalse(invocation.exists())
            rule.onNodeWithTag("capture-confirm-action").performClick()

            rule.waitUntil(5_000) { invocation.isFile && !state.captureResetRunning }
            assertEquals(listOf("--host=test-device.local", "--port=3501"), invocation.readLines())
        } finally {
            state.close()
        }
    }

    private fun showLauncher(state: AppState) {
        state.openHomeTab()
        val launcherId = requireNotNull(state.activeTab()).id
        rule.setContent { HomeCaptureSection(state, launcherId, {}, pollDevices = false, retainedSessions = emptyList()) }
    }

    private fun click(tag: String) = rule.onNodeWithTag(tag).performClick()

    private fun enter(tag: String, value: String) = rule.onNodeWithTag(tag).performTextReplacement(value)
}
