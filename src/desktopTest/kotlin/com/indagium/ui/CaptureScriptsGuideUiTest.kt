@file:Suppress("MagicNumber")

package com.indagium.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.indagium.capture.CaptureLogSource
import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CaptureScriptsGuideUiTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    private val windowSize = IntSize(1400, 900)

    private class Harness(initial: CaptureGuidePage) {
        var page by mutableStateOf(initial)
        var closed by mutableStateOf(false)
        val copied = mutableListOf<String>()
        val chooser = mutableListOf<Pair<String, File?>>()
        var chosen: File? = null
        val actions = CaptureGuideActions(
            copy = { copied += it },
            chooseSaveFile = { name, directory -> chooser += name to directory; chosen },
            initialDirectory = { null },
        )
    }

    private fun show(harness: Harness) {
        rule.setContent {
            CaptureScriptsGuideContent(harness.page, { harness.page = it }, { harness.closed = true }, harness.actions, windowSize)
        }
        waitForFences()
    }

    private fun waitForFences() {
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("capture-guide-fence").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun fenceCount() = rule.onAllNodesWithTag("capture-guide-fence").fetchSemanticsNodes().size

    private fun fenceNode(tag: String, index: Int): SemanticsNodeInteraction = rule.onAllNodesWithTag(tag)[index]

    private fun pageFences(page: CaptureGuidePage) = scanFences(requireNotNull(loadCaptureGuidePage(page)))

    @Test
    fun theDialogOpensOnTheRequestedPageAndTheNavSwitchesPages() {
        val harness = Harness(CaptureGuidePage.VIDEO)
        show(harness)
        rule.onNodeWithTag("capture-guide-page-VIDEO").assertExists()
        rule.onNodeWithTag("capture-guide-nav-VIDEO").assertIsSelected()
        rule.onNodeWithTag("capture-guide-nav-CONTROL").performClick()
        assertEquals(CaptureGuidePage.CONTROL, harness.page)
        rule.waitForIdle()
        rule.onNodeWithTag("capture-guide-page-CONTROL").assertExists()
        rule.onNodeWithTag("capture-guide-page-VIDEO").assertDoesNotExist()
        rule.onNodeWithTag("capture-guide-nav-CONTROL").assertIsSelected()
        CaptureGuidePage.entries.forEach { entry ->
            rule.onNodeWithTag("capture-guide-nav-${entry.name}").assertExists()
        }
    }

    @Test
    fun aTableOfAPageIsRenderedAsText() {
        show(Harness(CaptureGuidePage.OVERVIEW))
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("A picture of the target, synced with the rows", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun copySendsTheExactFenceText() {
        val harness = Harness(CaptureGuidePage.OVERVIEW)
        show(harness)
        val expected = pageFences(CaptureGuidePage.OVERVIEW)
        assertEquals(expected.size, fenceCount())
        expected.indices.forEach { index ->
            fenceNode("capture-guide-fence-copy", index).performScrollTo().performClick()
            assertEquals(expected[index].code, harness.copied.last(), "fence $index")
        }
        assertEquals(expected.map { it.code }, harness.copied)
        assertFalse(harness.copied.any { it.endsWith("\n") })
    }

    @Test
    fun copyShowsCopiedForAboutOneAndAHalfSeconds() {
        val harness = Harness(CaptureGuidePage.OVERVIEW)
        show(harness)
        fenceNode("capture-guide-fence-copy", 0).performScrollTo()
        rule.mainClock.autoAdvance = false
        try {
            fenceNode("capture-guide-fence-copy", 0).performClick()
            rule.mainClock.advanceTimeBy(200)
            fenceNode("capture-guide-fence-copy", 0).assertTextEquals("Copied")
            rule.mainClock.advanceTimeBy(2_000)
            fenceNode("capture-guide-fence-copy", 0).assertTextEquals("Copy")
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun aFenceWithoutAFileNameShowsItsLanguageAndNoSaveButton() {
        show(Harness(CaptureGuidePage.OVERVIEW))
        fenceNode("capture-guide-fence-title", 0).assertTextEquals("sh")
        assertEquals(0, rule.onAllNodesWithTag("capture-guide-fence-save").fetchSemanticsNodes().size)
    }

    @Test
    fun saveAsWritesTheScriptWhereTheUserChoseAndMakesItExecutable() {
        val harness = Harness(CaptureGuidePage.LOG_SOURCES)
        val target = File(files.newFolder(), "my-follow.sh")
        harness.chosen = target
        show(harness)
        val first = pageFences(CaptureGuidePage.LOG_SOURCES).first()
        fenceNode("capture-guide-fence-title", 0).assertTextEquals("follow-file.sh")
        fenceNode("capture-guide-fence-save", 0).performScrollTo().performClick()
        assertEquals(listOf<Pair<String, File?>>("follow-file.sh" to null), harness.chooser)
        assertEquals(first.code + "\n", target.readText())
        assertFalse(target.readText().contains('\r'))
        if (!System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)) assertTrue(target.canExecute())
        fenceNode("capture-guide-fence-save-message", 0).assertTextEquals("Saved to ${target.absolutePath}")
    }

    @Test
    fun saveAsWritesNothingWhenTheUserCancelsTheDialog() {
        val harness = Harness(CaptureGuidePage.LOG_SOURCES)
        show(harness)
        fenceNode("capture-guide-fence-save", 0).performScrollTo().performClick()
        assertEquals(1, harness.chooser.size)
        assertEquals(0, rule.onAllNodesWithTag("capture-guide-fence-save-message").fetchSemanticsNodes().size)
    }

    @Test
    fun saveAsShowsAFailureInline() {
        val harness = Harness(CaptureGuidePage.LOG_SOURCES)
        harness.chosen = File(files.root, "no-such-folder/follow.sh")
        show(harness)
        fenceNode("capture-guide-fence-save", 0).performScrollTo().performClick()
        fenceNode("capture-guide-fence-save-message", 0).assertTextContains("Could not save follow.sh", substring = true)
        assertFalse(harness.chosen!!.exists())
    }

    @Test
    fun escapeAndTheCloseButtonsCloseTheDialog() {
        val escape = Harness(CaptureGuidePage.OVERVIEW)
        show(escape)
        rule.onNodeWithTag("capture-guide").performKeyInput { pressKey(Key.Escape) }
        assertTrue(escape.closed)
    }

    @Test
    fun theFooterCloseButtonClosesTheDialog() {
        val harness = Harness(CaptureGuidePage.OVERVIEW)
        show(harness)
        rule.onNodeWithTag("capture-guide-close").performClick()
        assertTrue(harness.closed)
    }

    @Test
    fun theKeyboardStillReachesTheDialogAfterAClick() {
        val harness = Harness(CaptureGuidePage.OVERVIEW)
        show(harness)
        fenceNode("capture-guide-fence-copy", 0).performScrollTo().performClick()
        rule.onNodeWithTag("capture-guide-nav-LOG_SOURCES").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("capture-guide").performKeyInput { pressKey(Key.Escape) }
        assertTrue(harness.closed)
    }

    @Test
    fun theGuideAppearsOverAnotherDialogAndClosingItLeavesThatDialogOpen() {
        var page by mutableStateOf<CaptureGuidePage?>(null)
        rule.setContent {
            Dialog(onDismissRequest = {}) {
                Box(Modifier.size(200.dp).testTag("parent-dialog").focusable()) {
                    androidx.compose.material3.Text("parent", Modifier.testTag("parent-text"))
                }
            }
            page?.let { current ->
                CaptureScriptsGuideDialog(current, { page = it }, { page = null }, windowSize = windowSize)
            }
        }
        rule.onNodeWithTag("parent-dialog").assertExists()
        rule.onNodeWithTag("capture-guide").assertDoesNotExist()
        page = CaptureGuidePage.CONTROL
        rule.waitForIdle()
        rule.onNodeWithTag("capture-guide").assertExists()
        rule.onNodeWithTag("parent-dialog").assertExists()
        rule.onNodeWithTag("capture-guide-close").performClick()
        rule.waitForIdle()
        assertNull(page)
        rule.onNodeWithTag("capture-guide").assertDoesNotExist()
        rule.onNodeWithTag("parent-dialog").assertExists()
    }

    // ── Entry points ──────────────────────────────────────────────────────────

    private fun appWithLauncher(): Pair<AppState, String> {
        val state = AppState(autosaveFile = files.newFile(), autoExportNotes = false)
        state.openHomeTab()
        return state to requireNotNull(state.activeTab()).id
    }

    private fun showLauncher(state: AppState, launcher: String) {
        rule.setContent { HomeCaptureSection(state, launcher, {}, pollDevices = false, retainedSessions = emptyList()) }
    }

    private fun click(tag: String) = rule.onNodeWithTag(tag).performClick()

    private fun enter(tag: String, value: String) = rule.onNodeWithTag(tag).performTextReplacement(value)

    private fun AppState.assertGuideOpens(tag: String, expected: CaptureGuidePage) {
        captureGuidePage = null
        click(tag)
        assertEquals(expected, captureGuidePage, tag)
        captureGuidePage = null
    }

    @Test
    fun theLauncherAndTheDltSectionOpenTheirPages() {
        val (state, launcher) = appWithLauncher()
        try {
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            showLauncher(state, launcher)
            state.assertGuideOpens("capture-guide-open", CaptureGuidePage.OVERVIEW)
            state.assertGuideOpens("capture-guide-dlt", CaptureGuidePage.LOG_SOURCES)
            rule.onNodeWithTag("capture-guide-log-script").assertDoesNotExist()
        } finally {
            state.close()
        }
    }

    @Test
    fun theLogScriptPickerAndItsDialogOpenTheLogSourcesPage() {
        val (state, launcher) = appWithLauncher()
        try {
            val script = files.newFile("log.sh")
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "My logs", CaptureScript(script.path), "plain-text"))
            showLauncher(state, launcher)
            state.assertGuideOpens("capture-guide-open", CaptureGuidePage.OVERVIEW)
            state.assertGuideOpens("capture-guide-log-script", CaptureGuidePage.LOG_SOURCES)
            click("capture-edit-configuration")
            state.assertGuideOpens("capture-configuration-guide", CaptureGuidePage.LOG_SOURCES)
        } finally {
            state.close()
        }
    }

    @Test
    fun theVideoPickerAndItsDialogOpenTheVideoPage() {
        val (state, launcher) = appWithLauncher()
        try {
            val script = files.newFile("video.sh")
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            showLauncher(state, launcher)
            state.assertGuideOpens("capture-guide-video", CaptureGuidePage.VIDEO)
            click("capture-video-add")
            state.assertGuideOpens("capture-video-guide", CaptureGuidePage.VIDEO)
            enter("capture-video-name", "Camera")
            enter("capture-video-command-path", script.absolutePath)
            click("capture-video-save")
            state.assertGuideOpens("capture-guide-video", CaptureGuidePage.VIDEO)
        } finally {
            state.close()
        }
    }

    @Test
    fun theControlPickerAndItsDialogOpenTheControlPage() {
        val (state, launcher) = appWithLauncher()
        try {
            val script = files.newFile("control.sh")
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(script.path)))
            showLauncher(state, launcher)
            state.assertGuideOpens("capture-guide-control", CaptureGuidePage.CONTROL)
            click("capture-control-edit")
            state.assertGuideOpens("capture-control-guide", CaptureGuidePage.CONTROL)
        } finally {
            state.close()
        }
    }

    @Test
    fun aFailedControlTestOffersTroubleshootingAndASuccessfulOneDoesNot() {
        assumeTrue(File("/bin/sh").canExecute())
        val (state, launcher) = appWithLauncher()
        try {
            val failing = File(files.newFolder(), "fail.sh").apply { writeText("echo 'target is down' >&2\nexit 1\n") }
            val working = File(files.newFolder(), "work.sh").apply {
                writeText("""echo '{"screen":[10,10],"keys":["HOME"],"actions":["tap","key"]}'""" + "\n")
            }
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            showLauncher(state, launcher)
            click("capture-control-add")
            enter("capture-control-name", "HMI")
            enter("capture-control-command-path", failing.absolutePath)
            rule.onNodeWithTag("capture-control-test-troubleshooting").assertDoesNotExist()
            click("capture-control-test")
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("capture-control-test-result")).fetchSemanticsNodes().isNotEmpty() }
            state.assertGuideOpens("capture-control-test-troubleshooting", CaptureGuidePage.TROUBLESHOOTING)

            enter("capture-control-command-path", working.absolutePath)
            click("capture-control-test")
            rule.waitUntil(10_000) {
                rule.onAllNodes(hasTestTag("capture-control-test-troubleshooting")).fetchSemanticsNodes().isEmpty() &&
                    rule.onAllNodes(hasTestTag("capture-control-test-result")).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Works: screen 10×10 · actions: tap, key · keys: HOME").assertExists()
            rule.onNodeWithTag("capture-control-test-troubleshooting").assertDoesNotExist()
        } finally {
            state.close()
        }
    }

    @Test
    fun openingTheGuideThroughAppStateIsSessionOnly() {
        val state = AppState(autosaveFile = files.newFile(), autoExportNotes = false)
        try {
            assertNull(state.captureGuidePage)
            val settingsBefore = state.settings
            state.openCaptureGuide()
            assertEquals(CaptureGuidePage.OVERVIEW, state.captureGuidePage)
            state.openCaptureGuide(CaptureGuidePage.TROUBLESHOOTING)
            assertEquals(CaptureGuidePage.TROUBLESHOOTING, state.captureGuidePage)
            assertEquals(settingsBefore, state.settings)
        } finally {
            state.close()
        }
    }

    @Test
    fun theDialogSizeFitsTheWindowWithAMargin() {
        assertEquals(920.dp, captureGuideDialogSize(1600.dp, 1200.dp).width)
        assertEquals(700.dp, captureGuideDialogSize(1600.dp, 1200.dp).height)
        assertEquals(552.dp, captureGuideDialogSize(600.dp, 500.dp).width)
        assertEquals(452.dp, captureGuideDialogSize(600.dp, 500.dp).height)
    }
}
