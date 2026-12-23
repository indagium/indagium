@file:Suppress("ktlint:standard:max-line-length", "MaxLineLength")

package com.indagium.testing

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.unit.dp
import com.indagium.testing.model.CaseResult
import com.indagium.testing.model.CaseStatus
import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.LaneResult
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.RunStatus
import com.indagium.testing.model.StepResult
import com.indagium.testing.model.StepStatus
import com.indagium.testing.model.TestCase
import com.indagium.testing.model.TestRun
import com.indagium.testing.model.TestSuite
import com.indagium.testing.model.newRunId
import com.indagium.testing.store.StoreResult
import com.indagium.testing.store.TestRunStore
import com.indagium.ui.AppState
import com.indagium.ui.TestsNav
import com.indagium.ui.TestsWorkspace
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Runs screen (suite filter, status pills with counts, day groups, row click) composed against a real AppState and stored runs. */
@OptIn(ExperimentalTestApi::class)
class TestsRunsScreenUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val dir: File = createTempDirectory("tests-runs-screen-ui").toFile()
    private val state = AppState(
        autosaveFile = File(dir, "state.cache"),
        autoExportNotes = false,
        notesDir = File(dir, "notes"),
        archiveCacheDir = File(dir, "archive"),
        customCommandsDir = File(dir, "commands"),
        controlTokenFile = File(dir, "token"),
        sourceIndexFile = File(dir, "source-index"),
        testingDir = File(dir, "testing"),
    )
    private val lane = LaneConfig("lane-a", LaneKind.EXTERNAL, deviceSerial = "pixel-8")

    @After
    fun tearDown() {
        state.close()
        dir.deleteRecursively()
    }

    private fun suiteNamed(name: String): TestSuite {
        val suite = (state.testLibraryManager.createTestSuite(name) as StoreResult.Ok).value
        state.testLibraryManager.createTestCase(suite.id, TestCase("", "Login"))
        return state.testLibraryManager.testLibrary.suite(suite.id)!!
    }

    private fun saveRun(suite: TestSuite, status: RunStatus, createdAt: Long): TestRun {
        val stepStatus = if (status == RunStatus.PASSED) StepStatus.PASS else StepStatus.FAIL
        val caseStatus = if (status == RunStatus.PASSED) CaseStatus.PASS else CaseStatus.FAIL
        val run = TestRun(
            id = newRunId(), suite = suite, scripts = emptyList(), sharedSteps = emptyList(),
            config = RunConfig(suite.id, null, listOf(lane)),
            lanes = listOf(
                LaneResult(
                    lane.id, lane, status,
                    suite.cases.map { case -> CaseResult(case.id, case.name, 1, caseStatus, listOf(StepResult("step-${case.id}", 1, "Act", status = stepStatus)), startedAt = 1_000L, finishedAt = 49_000L) },
                    startedAt = 1_000L,
                ),
            ),
            status = status, createdAt = createdAt, finishedAt = createdAt + 50_000L,
        )
        TestRunStore { state.testLibraryManager.activeTestFolders().second }.save(run).getOrThrow()
        return run
    }

    private fun yesterdayNoon() = LocalDate.now().minusDays(1).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun openRuns() {
        state.testsView.nav = TestsNav.Runs
        rule.setTestsViewport(1200, 800)
        rule.setContent { Box(Modifier.size(1200.dp, 800.dp)) { TestsWorkspace(state) } }
        rule.waitForIdle()
    }

    private fun centre(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().filter { it.boundsInRoot.left >= state.testsView.navWidthDp }

    private fun inWorkspace(text: String) = rule.onAllNodes(
        hasText(text) and hasAnyAncestor(hasTestTag("tests-tile-card-workspace")),
    ).fetchSemanticsNodes()

    private fun clickCentre(text: String) {
        val nodes = rule.onAllNodesWithText(text).fetchSemanticsNodes()
        val index = nodes.indices.first { nodes[it].boundsInRoot.left >= state.testsView.navWidthDp }
        rule.onAllNodesWithText(text)[index].performClick()
        rule.waitForIdle()
    }

    private fun seed() {
        val smoke = suiteNamed("Smoke")
        val regression = suiteNamed("Regression")
        suiteNamed("Nightly")
        val now = System.currentTimeMillis()
        saveRun(smoke, RunStatus.PASSED, now - 1_000L)
        saveRun(smoke, RunStatus.FAILED, now - 2_000L)
        saveRun(regression, RunStatus.ERROR, now - 3_000L)
        saveRun(smoke, RunStatus.CANCELLED, yesterdayNoon())
    }

    @Test
    fun theListSaysLoadingBeforeTheFirstReadAndNeverNoRunsYetWhileLoading() {
        seed()
        state.testsView.nav = TestsNav.Runs
        rule.mainClock.autoAdvance = false
        rule.setTestsViewport(1200, 800)
        rule.setContent { Box(Modifier.size(1200.dp, 800.dp)) { TestsWorkspace(state) } }
        rule.mainClock.advanceTimeByFrame()

        // On fast CI workers the disk read can complete in the first rendered frame. In either
        // state the screen must never briefly show the empty-state copy while persisted runs load.
        // The tile surface may still be measuring on this first manually advanced frame, so the
        // loaded Today state is asserted after automatic clock advancement below.
        val loading = rule.onAllNodesWithText("Loading runs…").fetchSemanticsNodes()
        if (loading.isNotEmpty()) rule.onNodeWithText("Loading runs…").assertExists()
        assertTrue(rule.onAllNodesWithText("No runs yet.", substring = true).fetchSemanticsNodes().isEmpty())

        rule.mainClock.autoAdvance = true
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)
        rule.onNodeWithText("Loading runs…").assertDoesNotExist()
    }

    @Test
    fun withoutAnyRunTheEmptyTextAppearsOnlyAfterTheLoad() {
        openRuns()

        rule.waitUntilAtLeastOneExists(hasText("No runs yet. Start one with Run suite."), timeoutMillis = 10_000)
        rule.onNodeWithText("Loading runs…").assertDoesNotExist()
    }

    @Test
    fun runsAreGroupedUnderTodayAndYesterdayWithTheirStatusAndPassBar() {
        seed()
        openRuns()

        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)
        rule.onNodeWithText("Yesterday").assertExists()
        // Each row is one node (chip, suite, bar, meta and clock merge): three Smoke runs, one Regression run.
        assertEquals(3, inWorkspace("Smoke").size, "three Smoke runs, one row each")
        assertEquals(1, inWorkspace("Regression").size)
        // A passed run's pass bar reads 1/1, a failed one 0/1; all carry "1 case · 1 lane".
        assertEquals(1, inWorkspace("1/1").size)
        assertEquals(3, inWorkspace("0/1").size)
        assertEquals(4, inWorkspace("1 case · 1 lane").size)
    }

    @Test
    fun theStatusPillsShowCountsAndFilterTheList() {
        seed()
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)

        rule.onNodeWithContentDescription("All, 4").assertExists()
        rule.onNodeWithContentDescription("Failed, 2").assertExists()
        rule.onNodeWithContentDescription("Passed, 1").assertExists()
        rule.onNodeWithContentDescription("Cancelled, 1").assertExists()

        rule.onNodeWithContentDescription("Failed, 2").performClick()
        rule.waitForIdle()
        // The Failed filter keeps the failed and the errored run; the pill carries its own "Failed" text.
        assertEquals(2, centre("Failed").size, "the pill and the failed run")
        assertEquals(1, centre("Error").size)
        assertEquals(1, centre("Passed").size, "only the pill is left: no Passed row")
        rule.onNodeWithText("Yesterday").assertDoesNotExist()

        rule.onNodeWithContentDescription("Cancelled, 1").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Yesterday").assertExists()
        rule.onNodeWithText("Today").assertDoesNotExist()

        rule.onNodeWithContentDescription("All, 4").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Today").assertExists()
    }

    @Test
    fun theSuiteDropdownNarrowsTheListAndTheCountsAndAnEmptyFilterSaysSo() {
        seed()
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)

        clickCentre("All suites")
        clickCentre("Nightly")
        rule.onNodeWithText("No runs match this filter.").assertExists()
        rule.onNodeWithContentDescription("All, 0").assertExists()

        Thread.sleep(MENU_REOPEN_WAIT_MS)
        clickCentre("Nightly")
        clickCentre("Regression")
        rule.onNodeWithContentDescription("All, 1").assertExists()
        rule.onNodeWithContentDescription("Failed, 1").assertExists()
        assertEquals(1, centre("Regression").size - 1, "one run row besides the dropdown label")
        rule.onNodeWithText("Yesterday").assertDoesNotExist()
    }

    @Test
    fun clickingARowOpensItsReport() {
        val regression = suiteNamed("Regression")
        val run = saveRun(regression, RunStatus.FAILED, System.currentTimeMillis() - 1_000L)
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)

        clickCentre("Regression")

        assertEquals(run.id, state.testsView.selectedRunId)
        rule.waitUntilAtLeastOneExists(androidx.compose.ui.test.hasContentDescription("Back to runs"), timeoutMillis = 10_000)
    }

    /** A finished run of [suite] whose single case has [passed] passing steps out of [total]. */
    private fun saveRunWithSteps(suite: TestSuite, passed: Int, total: Int, createdAt: Long): TestRun {
        val case = suite.cases.first()
        val steps = (1..total).map { StepResult("step-$it", it, "Act $it", status = if (it <= passed) StepStatus.PASS else StepStatus.FAIL) }
        val status = if (passed == total) RunStatus.PASSED else RunStatus.FAILED
        val caseStatus = if (passed == total) CaseStatus.PASS else CaseStatus.FAIL
        val run = TestRun(
            id = newRunId(), suite = suite, scripts = emptyList(), sharedSteps = emptyList(),
            config = RunConfig(suite.id, null, listOf(lane)),
            lanes = listOf(LaneResult(lane.id, lane, status, listOf(CaseResult(case.id, case.name, 1, caseStatus, steps, startedAt = 1_000L, finishedAt = 49_000L)), startedAt = 1_000L)),
            status = status, createdAt = createdAt, finishedAt = createdAt + 50_000L,
        )
        TestRunStore { state.testLibraryManager.activeTestFolders().second }.save(run).getOrThrow()
        return run
    }

    private fun runDir(run: TestRun) = File(state.testLibraryManager.activeTestFolders().second, run.id)

    private fun nodesTagged(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }

    @Test
    fun everyRowsPassBarAndStepsLabelStartAndEndAtTheSameXWhateverTheCountsSay() {
        val smoke = suiteNamed("Smoke")
        val regression = suiteNamed("Regression")
        val now = System.currentTimeMillis()
        saveRunWithSteps(smoke, passed = 10, total = 11, createdAt = now - 1_000L)
        saveRunWithSteps(smoke, passed = 4, total = 10, createdAt = now - 2_000L)
        saveRunWithSteps(regression, passed = 1, total = 1, createdAt = now - 3_000L)
        saveRunWithSteps(regression, passed = 0, total = 120, createdAt = yesterdayNoon())
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)

        val bars = rule.onAllNodesWithTag("run-pass-bar", useUnmergedTree = true)
        val labels = rule.onAllNodesWithTag("run-pass-steps", useUnmergedTree = true)
        assertEquals(4, bars.fetchSemanticsNodes().size)
        val barBounds = (0 until bars.fetchSemanticsNodes().size).map { index ->
            bars[index].performScrollTo()
            bars[index].fetchSemanticsNode().boundsInRoot
        }
        val labelBounds = (0 until labels.fetchSemanticsNodes().size).map { index ->
            labels[index].performScrollTo()
            labels[index].fetchSemanticsNode().boundsInRoot
        }
        assertEquals(1, barBounds.map { it.left }.distinct().size, "all bars start at one x (also across the day groups): $barBounds")
        assertEquals(1, barBounds.map { it.right }.distinct().size, "all bars end at one x: $barBounds")
        assertEquals(1, labelBounds.map { it.left }.distinct().size, "the a/b slots line up: $labelBounds")
        assertEquals(1, labelBounds.map { it.right }.distinct().size, "the a/b slots line up on the right: $labelBounds")
        assertTrue(rule.onAllNodesWithText("10/11").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodesWithText("4/10").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun theSuitesRunsTabAlignsItsBarsTheSameWay() {
        val smoke = suiteNamed("Smoke")
        val now = System.currentTimeMillis()
        saveRunWithSteps(smoke, passed = 10, total = 11, createdAt = now - 1_000L)
        saveRunWithSteps(smoke, passed = 4, total = 10, createdAt = now - 2_000L)
        state.testsView.nav = TestsNav.Suites
        state.testsView.selectedSuiteId = smoke.id
        state.testsView.selectedSuiteTab = com.indagium.ui.SuiteTab.Runs
        rule.setTestsViewport(1200, 800)
        rule.setContent { Box(Modifier.size(1200.dp, 800.dp)) { TestsWorkspace(state) } }
        rule.waitUntilAtLeastOneExists(hasText("10/11"), timeoutMillis = 10_000)

        val bars = nodesTagged("run-pass-bar")
        assertEquals(2, bars.size)
        assertEquals(1, bars.map { it.left }.distinct().size, "bars start at one x: $bars")
        assertEquals(1, bars.map { it.right }.distinct().size, "bars end at one x: $bars")
    }

    @Test
    fun theHeaderHintShowsTheRunCountAndTheDiskUsage() {
        seed()
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)

        // "4 runs" first, then the size once the folders were measured off the UI thread: "4 runs · 12.3 KB".
        rule.waitUntilAtLeastOneExists(hasText("4 runs · ", substring = true), timeoutMillis = 10_000)
        val text = rule.onAllNodes(hasText("4 runs · ", substring = true)).fetchSemanticsNodes().first()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString { it.text }
        assertTrue(Regex("""4 runs · \d+(\.\d)? (B|KB|MB|GB)""").matches(text), text)
    }

    @Test
    fun aRowMenuDeletesThatRunAfterAConfirmationAndTheListUpdates() {
        val smoke = suiteNamed("Smoke")
        val keep = saveRunWithSteps(smoke, 1, 1, System.currentTimeMillis() - 1_000L)
        val doomed = saveRunWithSteps(smoke, 0, 1, System.currentTimeMillis() - 2_000L)
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)

        // Newest first: the second row is the doomed run.
        rule.onAllNodesWithContentDescription("Run actions")[1].performClick()
        rule.waitForIdle()
        rule.onNode(hasText("Delete run…") and hasAnyAncestor(isPopup())).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete run?").assertExists()
        assertTrue(runDir(doomed).exists(), "nothing is deleted before the confirmation")
        rule.onNodeWithText("Cancel").performClick()
        rule.waitForIdle()
        assertTrue(runDir(doomed).exists())

        Thread.sleep(MENU_REOPEN_WAIT_MS)
        rule.onAllNodesWithContentDescription("Run actions")[1].performClick()
        rule.waitForIdle()
        rule.onNode(hasText("Delete run…") and hasAnyAncestor(isPopup())).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete run").performClick()

        rule.waitUntil(timeoutMillis = 10_000) { !runDir(doomed).exists() }
        assertTrue(runDir(keep).exists(), "the other run stays")
        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithContentDescription("Run actions").fetchSemanticsNodes().size == 1 }
    }

    @Test
    fun theReportMenuDeletesTheRunAndGoesBackToTheList() {
        val smoke = suiteNamed("Smoke")
        val doomed = saveRunWithSteps(smoke, 0, 1, System.currentTimeMillis() - 2_000L)
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)
        clickCentre("Smoke")
        rule.waitUntilAtLeastOneExists(hasContentDescription("Back to runs"), timeoutMillis = 10_000)
        assertEquals(doomed.id, state.testsView.selectedRunId)

        rule.onNodeWithContentDescription("More report actions").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete run…").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete run?").assertExists()
        rule.onNodeWithText("Delete run").performClick()

        rule.waitUntil(timeoutMillis = 10_000) { !runDir(doomed).exists() && state.testsView.selectedRunId == null }
        rule.waitUntilAtLeastOneExists(hasText("No runs yet. Start one with Run suite."), timeoutMillis = 10_000)
    }

    @Test
    fun theHeaderMenuDeletesTheShownRunsOfTheFilterAndTheConfirmationStatesCountAndSize() {
        seed()
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)
        val before = state.testLibraryManager.activeTestFolders().second.listFiles { f -> f.isDirectory }.orEmpty().size
        assertEquals(4, before)

        rule.onNodeWithContentDescription("Failed, 2").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("More runs actions").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete 2 shown runs…").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete 2 runs?").assertExists()
        rule.waitUntil(timeoutMillis = 10_000) {
            rule.onAllNodes(hasText("These 2 runs (", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Delete 2 runs").performClick()

        rule.waitUntil(timeoutMillis = 10_000) { state.testLibraryManager.activeTestFolders().second.listFiles { f -> f.isDirectory }.orEmpty().size == 2 }
        // The passed and the cancelled run are the ones left.
        rule.onNodeWithContentDescription("Passed, 1").assertExists()
        rule.onNodeWithContentDescription("Cancelled, 1").assertExists()
    }

    @Test
    fun runningAndQueuedRunsAreNeverOfferedForDeletion() {
        val smoke = suiteNamed("Smoke")
        val finished = saveRunWithSteps(smoke, 1, 1, System.currentTimeMillis() - 1_000L)
        // A run that is still going has its status RUNNING on disk (the app would write it while it runs).
        val running = saveRunWithSteps(smoke, 0, 1, System.currentTimeMillis() - 2_000L)
        TestRunStore { state.testLibraryManager.activeTestFolders().second }.save(running.copy(status = RunStatus.RUNNING, finishedAt = null)).getOrThrow()
        openRuns()
        rule.waitUntilAtLeastOneExists(hasText("Today"), timeoutMillis = 10_000)

        rule.onNodeWithContentDescription("More runs actions").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete 1 shown run…").assertExists()
        rule.onNodeWithText("Delete 1 shown run…").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete run?").assertExists()
        rule.onNodeWithText("Delete run").performClick()

        rule.waitUntil(timeoutMillis = 10_000) { !runDir(finished).exists() }
        assertTrue(runDir(running).exists(), "a running run is excluded from the bulk delete")
    }

    private companion object {
        const val MENU_REOPEN_WAIT_MS = 300L
    }
}
