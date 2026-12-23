package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.ai.acceptsImagesUpFront
import com.indagium.ai.normalizeAiProviderProfiles
import com.indagium.testing.model.TestRun
import com.indagium.testing.run.TestRunCoordinator
import com.indagium.testing.store.IssueStore

/**
 * AI test runs: the run coordinator, the Compose mirror of its runs, run overrides, deleting and sizing stored runs, the
 * draft and improve services, the issue store and the tracker status.
 *
 * Locks: testRunMirrorLock keeps the runs mirror on the freshest coordinator value. It is a leaf lock.
 */
internal class TestRunManager(private val appState: AppState) {
    // ── AI test runs ────────────────────────────────────────────────
    // The run coordinator (testing/run/TestRunCoordinator.kt) owns every run of this launch on its own scope; nothing
    // in it holds stateLock or touches the UI thread. [testRuns] mirrors its snapshot flow for Compose, refreshed from
    // the coordinator's change callback INSIDE testRunMirrorLock so the last assignment is the freshest one. The
    // coordinator is created on first use, after tests had the chance to set [testRunOverrides].
    internal var testRunOverrides: TestRunOverrides = TestRunOverrides()

    internal val testStepDraftService by lazy {
        com.indagium.testing.authoring.TestStepDraftService(
            library = { appState.testLibraryManager.testLibrary },
            preflight = appState.testRecordingManager::recordingTargetPreflight,
            generate = { profileId, prompt, model, effort -> appState.generateTestStepDraft(profileId, prompt, model, effort) },
            insert = { caseId, steps, index -> appState.testLibraryManager.createTestSteps(caseId, steps, index) },
            assetExists = { suiteId, assetPath -> appState.testLibraryManager.testGoldenImageFile(suiteId, assetPath)?.isFile == true },
            generateWithUsage = { profileId, prompt, model, effort, onUsage ->
                appState.generateTestStepDraft(profileId, prompt, model, effort, onUsage)
            },
            insertWithUsage = { caseId, steps, index, usage -> appState.testLibraryManager.createTestSteps(caseId, steps, index, usage) },
        )
    }

    internal val testScriptDraftService by lazy {
        com.indagium.testing.authoring.TestScriptDraftService(
            generate = { profileId, prompt, model, effort, onUsage -> appState.generateTestScriptDraft(profileId, prompt, model, effort, onUsage) },
        )
    }

    internal val testCaseImproveService by lazy {
        com.indagium.testing.authoring.TestCaseImproveService(
            library = { appState.testLibraryManager.testLibrary },
            preflight = appState.testRecordingManager::recordingTargetPreflight,
            generate = { request -> appState.generateTestCaseImprove(request) },
            runs = appState.improveRunSource(),
            goldenFile = appState.testLibraryManager::testGoldenImageFile,
            applyChanges = { caseId, changes, usage -> appState.testLibraryManager.testStoreOp { updateSteps(caseId, changes, usage) } },
            acceptsImagesUpFront = { profileId ->
                normalizeAiProviderProfiles(appState.settings.aiProviderProfiles).firstOrNull { it.id == profileId }?.kind?.acceptsImagesUpFront() ?: true
            },
        )
    }

    internal val testRunCoordinatorDelegate = lazy {
        appState.createTestRunCoordinator(testRunOverrides, { appState.testLibraryManager.activeTestRunsDir }, ::syncTestRuns)
    }

    internal val testRunCoordinator: TestRunCoordinator get() = testRunCoordinatorDelegate.value

    private val testRunMirrorLock = Any()

    /** Every test run of this launch, newest first; observe this from composables. */
    var testRuns by mutableStateOf<List<TestRun>>(emptyList())
        private set

    /** Bumped whenever the runs folder changed, so a screen that lists runs reloads. */
    var testRunsFolderEpoch by mutableStateOf(0)
        private set

    internal fun bumpTestRunsFolderEpoch() {
        testRunsFolderEpoch += 1
    }

    /**
     * Deletes the stored run [runId] (its whole folder) and refreshes every screen that lists runs. Refused while the run is queued or
     * running. Blocking disk work runs on the coordinator's IO dispatcher; safe to call from any coroutine. No lock is held.
     */
    internal suspend fun deleteTestRun(runId: String): com.indagium.testing.store.StoreResult<Unit> {
        val result = testRunCoordinator.deleteRun(runId)
        testRunsFolderEpoch += 1
        return result
    }

    /** Deletes each of [runIds] (see [deleteTestRun]) and tells how many went and the first reason for any that did not. */
    internal suspend fun deleteTestRuns(runIds: Collection<String>): RunsDeletion {
        var deleted = 0
        var failed = 0
        var firstError: String? = null
        for (id in runIds) {
            when (val result = testRunCoordinator.deleteRun(id)) {
                is com.indagium.testing.store.StoreResult.Ok -> deleted++
                else -> {
                    failed++
                    if (firstError == null) firstError = (result as? com.indagium.testing.store.StoreResult.Invalid)?.reason ?: "Run $id was not found."
                }
            }
        }
        testRunsFolderEpoch += 1
        return RunsDeletion(deleted, failed, firstError)
    }

    /** The size in bytes of every stored run folder, by run id (walks the disk: call off the UI thread). */
    internal suspend fun testRunSizes(): Map<String, Long> = testRunCoordinator.runSizes()

    private fun syncTestRuns() {
        if (!testRunCoordinatorDelegate.isInitialized()) return
        synchronized(testRunMirrorLock) { testRuns = testRunCoordinator.runsFlow.value }
        if (appState.testLibraryManager.testStorageSwitchPending) appState.testLibraryManager.reconcileTestStorage()
        appState.testLibraryManager.clearTestFolderChangeRefusal()
    }

    // The issues made from failed steps live in their own folders under the Issues folder (testing/store/IssueStore.kt).
    // The store has its own leaf lock (never held together with stateLock); the notes destination calls the annotation
    // mutators only after it released it (IssueNotes.kt). It reads the folder on every use, so a folder switch needs no new store.
    internal val issueStore = IssueStore({ appState.testLibraryManager.activeTestIssuesDir })

    /** What is known about the issue tracker's stored token (ui/TrackerWiring.kt refreshes it on IO). Never holds the token itself. */
    internal var trackerStatus by mutableStateOf(TrackerStatus())

    /** The serial of the device the live capture tab records, or null (no live capture, or one that is still starting). */
    internal fun liveCaptureSerial(): String? =
        appState.liveCaptureTabId?.let { appState.captureControllerFor(it)?.selectedSession?.value?.device?.serial }

    /** True while a test run of this launch is going, including its final write to disk. */
    internal fun isTestRunActive(): Boolean = testRunCoordinatorDelegate.isInitialized() && testRunCoordinator.hasActiveRun()

    /** Compose-observable "a run is going", for disabling the folder rows; [isTestRunActive] is the exact check. */
    internal val testRunInProgress: Boolean get() = testRuns.any { !it.isFinished }
}
