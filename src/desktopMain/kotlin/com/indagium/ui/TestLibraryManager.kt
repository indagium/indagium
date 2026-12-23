package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.debug.AppLogger
import com.indagium.model.*
import com.indagium.testing.model.SharedStep
import com.indagium.testing.model.TestCase
import com.indagium.testing.model.TestLibrary
import com.indagium.testing.model.TestScript
import com.indagium.testing.model.TestStep
import com.indagium.testing.model.TestSuite
import com.indagium.testing.model.withFreshId
import com.indagium.testing.store.DEFAULT_TEST_ISSUES_FOLDER_NAME
import com.indagium.testing.store.DEFAULT_TEST_RUNS_FOLDER_NAME
import com.indagium.testing.store.DEFAULT_TEST_SUITES_FOLDER_NAME
import com.indagium.testing.store.ISSUES_DIR_NAME
import com.indagium.testing.store.LEGACY_TEST_RUNS_DIR_NAME
import com.indagium.testing.store.StoreResult
import com.indagium.testing.store.TestLibraryStore
import com.indagium.testing.store.TestStorageMigrationReport
import com.indagium.testing.store.importGoldenImage
import com.indagium.testing.store.migrateLegacyTestStorage
import com.indagium.testing.store.resolveTestAsset
import java.io.File

private const val TEST_FOLDER_CHANGE_REFUSED_MESSAGE =
    "A test run is in progress. Change the test folders after it has finished."
private const val TEST_FOLDER_SWITCH_DEFERRED_MESSAGE =
    "A test run is in progress; the test folders switch to the new location when it has finished."

/**
 * The AI test library: the [TestLibraryStore], its Compose mirror, the folders the test stores use and switching them, and every
 * suite, case, step, script and shared-step change.
 *
 * Locks: testLibraryMirrorLock keeps the mirror on the freshest store value; testStorageLock guards the active folders and the
 * store swap. Nothing that takes [AppState.stateLock] is called while holding either.
 */
internal class TestLibraryManager(private val appState: AppState) {
    // ── AI test suites ──────────────────────────────────────────────
    // The library is disk-backed by TestLibraryStore (its own leaf locks — never held together with stateLock, and the
    // store never calls back into AppState). [testLibrary] mirrors the store's StateFlow for Compose: it is refreshed
    // after every delegate below, reading the flow's value INSIDE testLibraryMirrorLock so the last assignment is always
    // the freshest one even when several threads (UI, MCP) mutate at once. No collector is involved, so there is no async
    // lag to test around. The store is created by initTestStorage() once the saved settings are restored (so it opens the
    // folder the user chose, never a default first) and replaced by reconcileTestStorage() when a folder setting changes.
    @Volatile internal lateinit var testLibraryStore: TestLibraryStore
        private set
    private val testLibraryMirrorLock = Any()

    // The folders the stores use RIGHT NOW. They follow the settings through reconcileTestStorage(), which never switches
    // them while a test run is active: a run writes under these folders until it is over. testStorageLock is a leaf lock
    // (nothing that takes stateLock is called while holding it).
    private val testStorageLock = Any()

    @Volatile private var activeTestSuitesDir: File = appState.testingDir

    @Volatile internal var activeTestRunsDir: File = File(appState.testingDir, LEGACY_TEST_RUNS_DIR_NAME)
        private set

    @Volatile internal var activeTestIssuesDir: File = File(appState.testingDir, ISSUES_DIR_NAME)
        private set

    @Volatile internal var testStorageSwitchPending = false
        private set

    /** The last thing worth telling the user about the test folders (a move that failed, a switch waiting for a run), or null. */
    var testStorageStatus by mutableStateOf<String?>(null)
        private set

    /** The test library in the user's order; observe this from composables. Mutate through the delegates below. */
    var testLibrary by mutableStateOf(TestLibrary())
        private set

    /** The last failure to write the test library to disk, or null. */
    val testLibraryPersistError: String? get() = testLibraryStore.persistError.value

    /** Files skipped while loading the test library (invalid, unreadable, mismatched name). */
    val testLibraryLoadIssues: List<String> get() = testLibraryStore.loadIssues

    private fun syncTestLibrary() {
        synchronized(testLibraryMirrorLock) { testLibrary = testLibraryStore.library.value }
    }

    internal inline fun <T> testStoreOp(op: TestLibraryStore.() -> StoreResult<T>): StoreResult<T> =
        testLibraryStore.op().also { syncTestLibrary() }

    fun createTestSuite(name: String, description: String = "", instructions: String = ""): StoreResult<TestSuite> =
        testStoreOp { createSuite(name, description, instructions) }

    fun updateTestSuite(suiteId: String, transform: (TestSuite) -> TestSuite): StoreResult<TestSuite> =
        testStoreOp { updateSuite(suiteId, transform) }

    fun deleteTestSuite(suiteId: String): StoreResult<Unit> = testStoreOp { deleteSuite(suiteId) }

    fun duplicateTestSuite(suiteId: String): StoreResult<TestSuite> = testStoreOp { duplicateSuite(suiteId) }

    fun moveTestSuite(suiteId: String, toIndex: Int): StoreResult<Unit> = testStoreOp { moveSuite(suiteId, toIndex) }

    fun importTestSuite(text: String): StoreResult<TestSuite> = testStoreOp { importSuite(text) }

    fun importTestSuiteFromFile(source: File): StoreResult<TestSuite> = testStoreOp { importSuiteFromFile(source) }

    fun exportTestSuite(suiteId: String): StoreResult<String> = testLibraryStore.exportSuite(suiteId)

    fun testSuiteRequiresExternalAssets(suiteId: String): Boolean = testLibraryStore.suiteRequiresExternalAssets(suiteId)

    /** Whether any step of the suite has stored recording evidence, which an export leaves out. */
    fun testSuiteHasRecordingEvidence(suiteId: String): Boolean = testLibraryStore.suiteHasRecordingEvidence(suiteId)

    fun exportTestSuiteToFile(suiteId: String, destination: File): StoreResult<File> =
        testLibraryStore.exportSuiteToFile(suiteId, destination)

    fun createTestCase(suiteId: String, case: TestCase, atIndex: Int? = null): StoreResult<TestCase> =
        testStoreOp { createCase(suiteId, case, atIndex) }

    fun updateTestCase(caseId: String, transform: (TestCase) -> TestCase): StoreResult<TestCase> =
        testStoreOp { updateCase(caseId, transform) }

    fun deleteTestCase(caseId: String): StoreResult<Unit> = testStoreOp { deleteCase(caseId) }

    fun duplicateTestCase(caseId: String): StoreResult<TestCase> = testStoreOp { duplicateCase(caseId) }

    fun moveTestCase(caseId: String, toIndex: Int, toSuiteId: String? = null): StoreResult<TestCase> =
        testStoreOp { moveCase(caseId, toIndex, toSuiteId) }

    fun createTestStep(caseId: String, step: TestStep, atIndex: Int? = null): StoreResult<TestStep> =
        testStoreOp { createStep(caseId, step, atIndex) }

    fun createTestSteps(
        caseId: String,
        steps: List<TestStep>,
        atIndex: Int? = null,
        creationUsage: com.indagium.model.AiUsageStats? = null,
    ): StoreResult<List<TestStep>> = testStoreOp { createSteps(caseId, steps, atIndex, creationUsage) }

    /** Resolves every referenced image through the suite asset service before inserting an independent copy. */
    fun insertSharedSteps(caseId: String, sharedStepId: String, atIndex: Int? = null): StoreResult<List<TestStep>> {
        val location = testLibrary.findCase(caseId) ?: return StoreResult.NotFound("case", caseId)
        val shared = testLibrary.sharedStep(sharedStepId) ?: return StoreResult.NotFound("shared step", sharedStepId)
        val missing = shared.steps.flatMap { it.examples }
            .filterIsInstance<com.indagium.testing.model.StepExample.GoldenScreenshot>()
            .firstOrNull { testGoldenImageFile(location.suite.id, it.assetPath)?.isFile != true }
        if (missing != null) return StoreResult.Invalid(
            "Shared step '${shared.name}' references missing image '${missing.assetPath}' in suite " +
                "'${location.suite.name}'. Copy the asset into this suite before inserting.",
        )
        return createTestSteps(caseId, shared.steps, atIndex)
    }

    /** Adds reviewed log checks to the selected step in one validated library update. */
    fun insertTestChecks(
        stepId: String,
        checks: List<com.indagium.testing.model.StepCheck>,
        atIndex: Int? = null,
    ): StoreResult<com.indagium.testing.model.TestStep> {
        if (checks.isEmpty()) return StoreResult.Invalid("At least one check is required.")
        val found = testLibrary.findStep(stepId) ?: return StoreResult.NotFound("step", stepId)
        val fresh = checks.map { it.withFreshId(emptyMap()) }
        val insertion = (atIndex ?: found.step.checks.size).coerceIn(0, found.step.checks.size)
        return updateTestStep(stepId) { old -> old.copy(checks = old.checks.toMutableList().apply { addAll(insertion, fresh) }) }
    }

    fun updateTestStep(stepId: String, transform: (TestStep) -> TestStep): StoreResult<TestStep> =
        testStoreOp { updateStep(stepId, transform) }

    fun deleteTestStep(stepId: String): StoreResult<Unit> = testStoreOp { deleteStep(stepId) }

    fun duplicateTestStep(stepId: String): StoreResult<TestStep> = testStoreOp { duplicateStep(stepId) }

    fun moveTestStep(stepId: String, toIndex: Int): StoreResult<Unit> = testStoreOp { moveStep(stepId, toIndex) }

    fun createTestScript(script: TestScript): StoreResult<TestScript> = testStoreOp { createScript(script) }

    internal fun duplicateTestScript(scriptId: String): StoreResult<TestScript> {
        val source = testLibrary.script(scriptId) ?: return StoreResult.NotFound("script", scriptId)
        return runCatching { com.indagium.testing.authoring.duplicateTestScript(source, testLibrary.scripts) }
            .fold({ createTestScript(it) }, { StoreResult.Invalid(it.message ?: "Could not duplicate script.") })
    }

    internal fun importTestScriptEnvelope(text: String): StoreResult<TestScript> {
        if (text.toByteArray(Charsets.UTF_8).size > com.indagium.testing.authoring.MAX_TEST_SCRIPT_FILE_BYTES) {
            return StoreResult.Invalid("Script JSON is limited to 2 MiB.")
        }
        val script = runCatching { com.indagium.testing.authoring.decodeTestScriptEnvelope(text, testLibrary.scripts) }
            .getOrElse { return StoreResult.Invalid(it.message ?: "Could not import script JSON.") }
        return createTestScript(script)
    }

    internal fun exportTestScriptEnvelope(scriptId: String): StoreResult<String> {
        val script = testLibrary.script(scriptId) ?: return StoreResult.NotFound("script", scriptId)
        return StoreResult.Ok(com.indagium.testing.authoring.encodeTestScriptEnvelope(script))
    }

    fun updateTestScript(scriptId: String, transform: (TestScript) -> TestScript): StoreResult<TestScript> =
        testStoreOp { updateScript(scriptId, transform) }

    fun deleteTestScript(scriptId: String): StoreResult<Unit> = testStoreOp { deleteScript(scriptId) }

    /** Revalidates a script after external approval, then executes the captured snapshot without resolving it by id. */
    internal suspend fun runApprovedExternalTestScript(
        approvedScript: TestScript,
        arguments: Map<String, String>,
        deviceSerial: String?,
    ): com.indagium.testing.script.ScriptRunOutcome {
        if (testLibrary.script(approvedScript.id) != approvedScript) {
            return com.indagium.testing.script.ScriptRunOutcome.Rejected(
                "The approved script changed or was deleted while awaiting approval. Request it again for fresh approval.",
            )
        }
        return appState.tryTestScript(approvedScript, arguments.toMap(), deviceSerial)
    }

    fun moveTestScript(scriptId: String, toIndex: Int): StoreResult<Unit> = testStoreOp { moveScript(scriptId, toIndex) }

    fun createSharedStep(shared: SharedStep): StoreResult<SharedStep> = testStoreOp { createSharedStep(shared) }

    fun updateSharedStep(sharedId: String, transform: (SharedStep) -> SharedStep): StoreResult<SharedStep> =
        testStoreOp { updateSharedStep(sharedId, transform) }

    fun deleteSharedStep(sharedId: String): StoreResult<Unit> = testStoreOp { deleteSharedStep(sharedId) }

    fun moveSharedStep(sharedId: String, toIndex: Int): StoreResult<Unit> = testStoreOp { moveSharedStep(sharedId, toIndex) }

    /** Copies [source] into the suite's asset folder (inside the Test suites folder); the returned name is the golden-screenshot example's `assetPath`. */
    internal fun importTestGoldenImage(suiteId: String, source: File): StoreResult<String> {
        if (testLibrary.suite(suiteId) == null) return StoreResult.NotFound("suite", suiteId)
        return importGoldenImage(activeTestSuitesDir, suiteId, source)
    }

    /** The image file a golden-screenshot example points at, or null when its path does not stay inside the asset folder. */
    internal fun testGoldenImageFile(suiteId: String, assetPath: String): File? = resolveTestAsset(activeTestSuitesDir, suiteId, assetPath)

    // ── AI test folders (Settings › Test runs) ──────────────────────────────
    // Same resolution as AppState's other save folders: the explicit setting, else a subfolder of the save root. With no save root known
    // (a bare test AppState) they fall back to the pre-setting layout under [AppState.testingDir], so nothing resolves to a real
    // user folder. The stores use the resolved folders through reconcileTestStorage() below, not these functions directly.
    internal fun effectiveTestSuitesDir(): File =
        appState.settings.testSuitesDir?.let(::File)
            ?: appState.effectiveSaveRootOrNull()?.let { File(it, DEFAULT_TEST_SUITES_FOLDER_NAME) }
            ?: appState.testingDir

    internal fun effectiveTestRunsDir(): File =
        appState.settings.testRunsDir?.let(::File)
            ?: appState.effectiveSaveRootOrNull()?.let { File(it, DEFAULT_TEST_RUNS_FOLDER_NAME) }
            ?: File(appState.testingDir, LEGACY_TEST_RUNS_DIR_NAME)

    internal fun effectiveTestIssuesDir(): File =
        appState.settings.testIssuesDir?.let(::File)
            ?: appState.effectiveSaveRootOrNull()?.let { File(it, DEFAULT_TEST_ISSUES_FOLDER_NAME) }
            ?: File(appState.testingDir, ISSUES_DIR_NAME)

    /** Display-only counterparts: what Settings shows, always under [AppState.effectiveSaveRootDir]. */
    internal fun effectiveTestSuitesDirForDisplay(): File =
        appState.settings.testSuitesDir?.let(::File) ?: File(appState.effectiveSaveRootDir, DEFAULT_TEST_SUITES_FOLDER_NAME)

    internal fun effectiveTestRunsDirForDisplay(): File =
        appState.settings.testRunsDir?.let(::File) ?: File(appState.effectiveSaveRootDir, DEFAULT_TEST_RUNS_FOLDER_NAME)

    internal fun effectiveTestIssuesDirForDisplay(): File =
        appState.settings.testIssuesDir?.let(::File) ?: File(appState.effectiveSaveRootDir, DEFAULT_TEST_ISSUES_FOLDER_NAME)

    /** The folders the test stores use right now (they trail the settings only while a run is active). */
    internal fun activeTestFolders(): Triple<File, File, File> = Triple(activeTestSuitesDir, activeTestRunsDir, activeTestIssuesDir)

    /** Opens the stores at the resolved folders once the saved settings are restored, after moving data an earlier build left behind. */
    internal fun initTestStorage() {
        val suites = effectiveTestSuitesDir()
        val runs = effectiveTestRunsDir()
        val issues = effectiveTestIssuesDir()
        runCatching { migrateLegacyTestStorage(appState.testingDir, suites, issues, runs) }
            .onSuccess(::reportTestStorageMigration)
            .onFailure { AppLogger.warn("test-storage", "Moving the old AI test data failed; it was left in ${appState.testingDir.path}", it) }
        synchronized(testStorageLock) {
            activeTestSuitesDir = suites
            activeTestRunsDir = runs
            activeTestIssuesDir = issues
            testLibraryStore = TestLibraryStore(suites, limits = { appState.editionService.limits() })
        }
        syncTestLibrary()
    }

    private fun reportTestStorageMigration(report: TestStorageMigrationReport) {
        report.moved.forEach { AppLogger.info("test-storage", "Moved $it") }
        report.kept.forEach { AppLogger.info("test-storage", it) }
        report.failed.forEach { AppLogger.warn("test-storage", "Could not move $it; it was left in place") }
        if (report.failed.isNotEmpty()) {
            testStorageStatus = "${report.failed.size} item(s) of the AI test data could not be moved out of ${appState.testingDir.path} " +
                "and were left there (details in the debug log)."
        }
    }

    /**
     * Points the test stores at the folders the settings now name, without a restart: the library is reloaded from the new
     * Test suites folder (and [testLibrary] re-mirrored), the run and issue stores follow their folders. Nothing is moved or
     * deleted in the old folders. While a test run is active nothing switches (a run writes under its folders until it is
     * over); the switch is remembered and applied when the run ends.
     */
    internal fun reconcileTestStorage() {
        val suites = effectiveTestSuitesDir()
        val runs = effectiveTestRunsDir()
        val issues = effectiveTestIssuesDir()
        var suitesChanged = false
        var runsChanged = false
        var issuesChanged = false
        synchronized(testStorageLock) {
            suitesChanged = !appState.sameFolder(suites, activeTestSuitesDir)
            runsChanged = !appState.sameFolder(runs, activeTestRunsDir)
            issuesChanged = !appState.sameFolder(issues, activeTestIssuesDir)
            if (!suitesChanged && !runsChanged && !issuesChanged) {
                testStorageSwitchPending = false
                if (testStorageStatus == TEST_FOLDER_SWITCH_DEFERRED_MESSAGE) testStorageStatus = null
                return
            }
            if (appState.testRunManager.isTestRunActive()) {
                testStorageSwitchPending = true
                testStorageStatus = TEST_FOLDER_SWITCH_DEFERRED_MESSAGE
                return
            }
            testStorageSwitchPending = false
            if (testStorageStatus == TEST_FOLDER_SWITCH_DEFERRED_MESSAGE) testStorageStatus = null
            if (suitesChanged) {
                activeTestSuitesDir = suites
                testLibraryStore = TestLibraryStore(suites, limits = { appState.editionService.limits() })
            }
            if (runsChanged && appState.testRunManager.testRunCoordinatorDelegate.isInitialized()) {
                // A folder switch also drops this launch's finished run snapshots. Publish that empty list before
                // exposing the new folder: callers use activeTestFolders() to observe when the switch is complete.
                appState.testRunManager.testRunCoordinator.forgetFinishedRuns()
            }
            if (runsChanged) activeTestRunsDir = runs
            if (issuesChanged) activeTestIssuesDir = issues
        }
        if (suitesChanged) syncTestLibrary()
        if (runsChanged) {
            appState.testRunManager.bumpTestRunsFolderEpoch()
        }
        if (issuesChanged) appState.testRunManager.issueStore.folderChanged()
        AppLogger.info("test-storage", "AI test folders now: suites=${suites.path} runs=${runs.path} issues=${issues.path}")
    }

    /** Records that a change of a test folder was refused because a test run is active. */
    internal fun refuseTestFolderChange() {
        testStorageStatus = TEST_FOLDER_CHANGE_REFUSED_MESSAGE
    }

    /** Drops that refusal once no test run is active any more. */
    internal fun clearTestFolderChangeRefusal() {
        if (testStorageStatus == TEST_FOLDER_CHANGE_REFUSED_MESSAGE && !appState.testRunManager.isTestRunActive()) testStorageStatus = null
    }

    internal fun testFolderSettingsChanged(prev: AppSettings, next: AppSettings): Boolean =
        prev.saveRootDir != next.saveRootDir || prev.testSuitesDir != next.testSuitesDir ||
            prev.testRunsDir != next.testRunsDir || prev.testIssuesDir != next.testIssuesDir
}
