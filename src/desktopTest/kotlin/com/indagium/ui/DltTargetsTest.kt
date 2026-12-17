package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.indagium.capture.CaptureLogSource
import com.indagium.capture.DltTarget
import com.indagium.model.AppSettings
import com.indagium.testing.run.streamTargetCatalog
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The list of saved DLT targets: its settings form, the capture tile that picks from it, and the test-run targets made of it. */
@OptIn(ExperimentalTestApi::class)
class DltTargetsTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val files = TemporaryFolder()

    private val headUnit = DltTarget("a", "Head unit", "10.0.0.5", 3490)
    private val cluster = DltTarget("b", "", "10.0.0.6", 3491)

    @Test
    fun theListSurvivesASaveAndOneOldConnectionBecomesItsFirstEntry() {
        val saved = AppSettings(dltTargets = listOf(headUnit, cluster))
        assertEquals(saved.dltTargets, assertNotNull(settingsFromJson(saved.settingsJson())).dltTargets)

        val old = assertNotNull(settingsFromJson("""{"dltCaptureHost":"10.0.0.9","dltCapturePort":3500}"""))
        assertEquals(listOf("10.0.0.9:3500"), old.dltTargets.map { it.endpoint })
        assertTrue(assertNotNull(settingsFromJson("{}")).dltTargets.isEmpty(), "the default connection is not a saved target")
        val emptied = AppSettings(dltCaptureHost = "10.0.0.9")
        assertTrue(assertNotNull(settingsFromJson(emptied.settingsJson())).dltTargets.isEmpty(), "a deleted entry must not come back")
    }

    // Only localhost:3490 is the default; localhost on another port is an `adb forward` the user saved.
    @Test
    fun anOldLocalhostConnectionOnAnotherPortIsKept() {
        val forwarded = assertNotNull(settingsFromJson("""{"dltCaptureHost":"localhost","dltCapturePort":3491}"""))
        assertEquals(listOf("localhost:3491"), forwarded.dltTargets.map { it.endpoint })
        val defaultPort = assertNotNull(settingsFromJson("""{"dltCaptureHost":"LocalHost","dltCapturePort":3490}"""))
        assertTrue(defaultPort.dltTargets.isEmpty(), "localhost:3490 in any case is the default")
    }

    // The capture tile matches host names in any case, and so must the test-run targets.
    @Test
    fun testRunsListATargetOnceWhateverTheCaseOfItsHost() {
        val bench = DltTarget("c", "Bench", "localhost", 3490)
        val catalog = streamTargetCatalog(AppSettings(dltCaptureHost = "Localhost", dltCapturePort = 3490, dltTargets = listOf(bench))) { null }
        assertEquals(listOf("DLT · Bench (localhost:3490)"), catalog.targets().map(catalog::targetLabel))
    }

    @Test
    fun unusableEntriesAreLeftOut() {
        val json = """{"dltTargets":[{"id":"a","host":"h","port":3490},{"id":"a","host":"dup","port":1},{"id":"b","host":" ","port":1},""" +
            """{"id":"c","host":"h","port":70000},{"host":"h","port":1},7]}"""
        assertEquals(listOf(DltTarget("a", "", "h", 3490)), assertNotNull(settingsFromJson(json)).dltTargets)
    }

    @Test
    fun theTileSavesPicksNamesAndDeletesTargets() = withTile { state ->
        rule.onNodeWithTag("capture-dlt-targets").assertDoesNotExist()
        saveTyped("10.0.0.5", "3490")
        saveTyped("10.0.0.6", "3491")
        assertEquals(listOf("10.0.0.5:3490", "10.0.0.6:3491"), state.settings.dltTargets.map { it.endpoint })
        rule.onNodeWithTag("capture-dlt-save-connection").assertIsNotEnabled()

        val first = state.settings.dltTargets.first()
        rule.onNodeWithTag("capture-dlt-targets").performClick()
        rule.onNodeWithTag("capture-dlt-target-${first.id}").performClick()
        rule.onNodeWithTag("capture-dlt-host").assertTextEquals("10.0.0.5")
        rule.onNodeWithTag("capture-dlt-port").assertTextEquals("3490")
        assertEquals("10.0.0.5", state.settings.dltCaptureHost)

        rule.onNodeWithTag("capture-dlt-edit-target").performClick()
        rule.onNodeWithTag("capture-dlt-target-name").performTextReplacement("Head unit")
        rule.onNodeWithTag("capture-dlt-target-port").performTextReplacement("3500")
        rule.onNodeWithTag("capture-dlt-target-save").performClick()
        assertEquals(first.copy(name = "Head unit", port = 3500), state.settings.dltTargets.first())
        rule.onNodeWithTag("capture-dlt-targets").assertTextEquals("Head unit (10.0.0.5:3500)")
        rule.onNodeWithTag("capture-dlt-port").assertTextEquals("3500")

        rule.onNodeWithTag("capture-dlt-edit-target").performClick()
        rule.onNodeWithTag("capture-dlt-target-delete").performClick()
        rule.onNodeWithTag("capture-confirm-action").performClick()
        assertEquals(listOf("10.0.0.6:3491"), state.settings.dltTargets.map { it.endpoint })
        rule.onNodeWithTag("capture-dlt-host").assertTextEquals("10.0.0.5")
    }

    @Test
    fun pickingTheTargetInUseRestoresFieldsTypedOver() = withTile { state ->
        saveTyped("10.0.0.5", "3490")
        rule.onNodeWithTag("capture-dlt-host").performTextReplacement("typo")
        rule.onNodeWithTag("capture-dlt-edit-target").assertIsNotEnabled()
        rule.onNodeWithTag("capture-dlt-targets").performClick()
        rule.onNodeWithTag("capture-dlt-target-${state.settings.dltTargets.single().id}").performClick()
        rule.onNodeWithTag("capture-dlt-host").assertTextEquals("10.0.0.5")
    }

    @Test
    fun anEditCannotDuplicateAnotherTarget() = withTile {
        saveTyped("10.0.0.5", "3490")
        saveTyped("10.0.0.6", "3490")
        rule.onNodeWithTag("capture-dlt-edit-target").performClick()
        rule.onNodeWithTag("capture-dlt-target-host").performTextReplacement("10.0.0.5")
        rule.onNodeWithTag("capture-dlt-target-save").assertIsNotEnabled()
    }

    @Test
    fun testRunsOfferEverySavedTargetOnceUnderItsName() {
        val settings = AppSettings(dltCaptureHost = "10.0.0.5", dltCapturePort = 3490, dltTargets = listOf(headUnit, cluster))
        val catalog = streamTargetCatalog(settings) { null }
        assertEquals(listOf("DLT · Head unit (10.0.0.5:3490)", "DLT · 10.0.0.6:3491"), catalog.targets().map(catalog::targetLabel))
    }

    private fun saveTyped(host: String, port: String) {
        rule.onNodeWithTag("capture-dlt-host").performTextReplacement(host)
        rule.onNodeWithTag("capture-dlt-port").performTextReplacement(port)
        rule.onNodeWithTag("capture-dlt-save-connection").assertIsEnabled().performClick()
    }

    private fun withTile(block: (AppState) -> Unit) {
        val state = AppState(autosaveFile = files.newFile("workspace.cache"), autoExportNotes = false)
        try {
            state.updateSettings { it.copy(captureLogSource = CaptureLogSource.DLT) }
            state.openHomeTab()
            val launcher = requireNotNull(state.activeTab()).id
            rule.setContent { HomeCaptureSection(state, launcher, {}, pollDevices = false, retainedSessions = emptyList()) }
            block(state)
        } finally {
            state.close()
        }
    }
}
