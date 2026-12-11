package com.indagium.testing.run

import com.indagium.edition.EditionLimits
import com.indagium.model.AiProviderProfile
import com.indagium.testing.limits.LimitDecision
import com.indagium.testing.model.HookItem
import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.LaneResult
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.RunCaseOutcomes
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.RunStatus
import com.indagium.testing.model.RunSummary
import com.indagium.testing.model.SUITE_HEALTH_RUN_LIMIT
import com.indagium.testing.model.SharedStep
import com.indagium.testing.model.TestLibrary
import com.indagium.testing.model.TestRun
import com.indagium.testing.model.TestSuite
import com.indagium.testing.model.caseOutcomes
import com.indagium.testing.model.driverLabel
import com.indagium.testing.model.judgeActive
import com.indagium.testing.model.label
import com.indagium.testing.model.newRunId
import com.indagium.testing.model.summary
import com.indagium.testing.model.targetKey
import com.indagium.testing.script.TestScriptRunner
import com.indagium.testing.store.IssueStore
import com.indagium.testing.store.RunPersister
import com.indagium.testing.store.StoreResult
import com.indagium.testing.store.StoredSuiteRunHistory
import com.indagium.testing.store.TestRunStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

// Owns every AI test run of this launch (the lanes of a run work in parallel across devices; see TestRunEngine). start()
// validates, freezes the suite into a TestRun and launches the engine on the coordinator's OWN scope (SupervisorJob + IO),
// so nothing here ever runs on the UI thread or holds a UI lock. The run's state is exposed as a StateFlow of immutable
// TestRun snapshots (AppState mirrors it into Compose state); what
// is live and not part of the stored run (pending confirmation cards, a paused lane) is read from the lane handles.
//
// Locks: [registryLock] only guards the check-and-register of targets in use (keyed by LaneConfig.targetKey), and the publish lock the snapshot
// assignment; both are leaves. Nothing here touches AppState.stateLock: the owner passes plain lambdas.

const val COORDINATOR_CLOSE_WAIT_MS = 4_000L
private const val COORDINATOR_FINAL_PERSIST_WAIT_MS = 2_000L
private const val MAX_FINISHED_RUNS_IN_MEMORY = 20

private class FinishStepCancellationException : CancellationException(
    "The lane is finishing this step; a still-running paid tool was stopped.",
)

private sealed interface DeviceReservationAttempt {
    data object Reserved : DeviceReservationAttempt

    data class Busy(val errors: List<String>) : DeviceReservationAttempt

    data class AwaitCleanup(val jobs: List<Job>, val errors: List<String>) : DeviceReservationAttempt
}

/** How a busy-target error names a lane's target: "Device <serial>" for an Android lane (as before), "Target <label>" otherwise. */
private fun LaneConfig.busyName(): String = when (target) {
    is LaneTarget.AndroidDevice -> "Device $deviceSerial"
    is LaneTarget.Stream -> "Target ${target.label()}"
}

/** What answering a manual step came to: [CHECKS_ONLY] means the step completes by its checks, so only failing or skipping it is possible. */
enum class ManualResolveResult { RESOLVED, NO_SUCH_LANE, NOT_WAITING, CHECKS_ONLY }

sealed interface StartRunResult {
    /** The run is under way. [laneIds] are the ids `test_lane_tool_call` and `resume_paused_step` take. */
    data class Started(val runId: String, val laneIds: List<String>, val warnings: List<String>) : StartRunResult

    /** Nothing started. [limit] is set when the edition limits refused the run. */
    data class Rejected(val errors: List<String>, val limit: LimitDecision.Refused? = null) : StartRunResult
}

/** The owner's view of the world, as lambdas so the coordinator knows nothing of AppState. */
@Suppress("LongParameterList") // The owner's whole view of the world, as lambdas; each has a default or a single use.
internal class CoordinatorDeps(
    val library: () -> TestLibrary,
    val limits: () -> EditionLimits,
    val store: TestRunStore,
    val profiles: () -> List<AiProviderProfile>,
    val apiKey: (profileId: String) -> String,
    /** Why a device cannot be used (not connected, held by the live capture), or null when it can. Runs on IO. */
    val deviceProblem: suspend (serial: String) -> String?,
    val openDevice: LaneDeviceOpener,
    val agentFactory: LaneAgentFactory,
    val scriptRunner: TestScriptRunner = TestScriptRunner(),
    val tuning: EngineTuning = EngineTuning(),
    val wallClock: () -> Long = System::currentTimeMillis,
    /** The image of a golden-screenshot example, for the judge. Blocking; called on IO. */
    val goldenImage: (suiteId: String, assetPath: String) -> ByteArray? = { _, _ -> null },
    /** Where the issues of this app live; null (tests) means runs create no draft issues and re-check none. */
    val issues: IssueStore? = null,
    /** The file of a golden-screenshot example, for the evidence of an issue. */
    val goldenFile: (suiteId: String, assetPath: String) -> java.io.File? = { _, _ -> null },
    /** The saved DLT and script capture configurations, to refuse a lane whose configuration is gone; null (tests) checks none. */
    val streamTargets: () -> StreamTargetCatalog? = { null },
)

private class RunEntry(
    val state: TestRunState,
    val handles: Map<String, LaneHandle>,
    val persister: RunPersister,
    val gate: RunPauseGate,
) {
    @Volatile var job: Job? = null

    /** The run's job is still going, or has not been started yet and the run is not finished. */
    fun isLive(): Boolean = job?.isActive ?: !state.current.isFinished

    private val externalCallLock = Any()

    private data class ExternalCall(
        val laneId: String,
        val toolName: String,
        val dispatchedStepId: String? = null,
        val dispatchedAttempt: Int? = null,
    )

    private val externalCalls = LinkedHashMap<Job, ExternalCall>()
    private var cancellationRequested = false
    private var naturalCompletionRequested = false

    fun registerExternalCall(call: Job, laneId: String, toolName: String): Boolean = synchronized(externalCallLock) {
        if (cancellationRequested || naturalCompletionRequested || state.current.isFinished) false
        else externalCalls.put(call, ExternalCall(laneId, toolName)) == null
    }

    fun unregisterExternalCall(call: Job) {
        synchronized(externalCallLock) { externalCalls.remove(call) }
    }

    fun markDispatched(call: Job?, stepId: String?, attempt: Int) {
        if (call == null) return
        synchronized(externalCallLock) {
            externalCalls[call]?.let {
                externalCalls[call] = it.copy(dispatchedStepId = stepId, dispatchedAttempt = attempt)
            }
        }
    }

    fun requestCancellation() {
        val calls = synchronized(externalCallLock) {
            cancellationRequested = true
            externalCalls.keys.toList()
        }
        calls.forEach { it.cancel(CancellationException("The test run is stopping.")) }
    }

    /** Stop any paid lane work still in flight after a natural finish, but preserve protocol replies such as finish_step. */
    fun requestNaturalCompletion() {
        val calls = synchronized(externalCallLock) {
            naturalCompletionRequested = true
            externalCalls.filterValues { it.toolName !in LANE_PROTOCOL_TOOL_NAMES }.keys.toList()
        }
        calls.forEach { it.cancel(CancellationException("The test run finished while this lane tool was still active.")) }
    }

    /** Wait for cancellation handlers and terminal protocol replies before persisting and releasing lane devices. */
    suspend fun drainExternalCalls(timeoutMs: Long): Boolean {
        val calls = synchronized(externalCallLock) { externalCalls.keys.toList() }
        return withTimeoutOrNull(timeoutMs) {
            calls.joinAll()
            true
        } ?: false
    }

    suspend fun cancelDispatchedPaidCallsBeforeFinish(laneId: String, stepId: String?, attempt: Int?): Boolean {
        val calls = synchronized(externalCallLock) {
            externalCalls.filterValues {
                it.laneId == laneId && it.dispatchedStepId == stepId && it.dispatchedAttempt == attempt &&
                    it.toolName !in LANE_PROTOCOL_TOOL_NAMES
            }.keys.toList()
        }
        calls.forEach { it.cancel(FinishStepCancellationException()) }
        return withTimeoutOrNull(COORDINATOR_CLOSE_WAIT_MS) {
            calls.joinAll()
            true
        } ?: false
    }
}

internal class TestRunCoordinator(
    private val deps: CoordinatorDeps,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Called (on any thread) after the snapshot flow changed. */
    private val onChanged: () -> Unit = {},
) : AutoCloseable {
    private val runs = ConcurrentHashMap<String, RunEntry>()
    private val registryLock = Any()
    private val publishLock = Any()
    private val devicesInUse = HashMap<String, String>()

    /** One stream capture records at a time: the lanes of every run that drive a DLT or script target share this one permit. */
    private val streamLanePermit = Semaphore(1)
    private val liveRuns = MutableStateFlow<List<TestRun>>(emptyList())

    /** Every run of this launch, newest first. */
    val runsFlow: StateFlow<List<TestRun>> = liveRuns.asStateFlow()

    private fun publish() {
        synchronized(publishLock) {
            liveRuns.value = runs.values.map { it.state.current }.sortedByDescending { it.createdAt }
        }
        onChanged()
    }

    // ── Starting ─────────────────────────────────────────────────────

    suspend fun start(config: RunConfig): StartRunResult {
        val library = deps.library()
        val profiles = deps.profiles()
        // The scripts the run is approved with: a stream lane that opens later (they run one at a time) never runs one edited since.
        val streamTargets = deps.streamTargets()
        val validation = validateRun(config, library, deps.limits(), profiles, streamTargets, deps.apiKey)
        val problems = ArrayList(validation.errors)
        // An external client's start was approved on the scripts the card showed: never run one edited while the card waited.
        currentCoroutineContext()[ApprovedStreamScripts]?.let { approved ->
            approved.refusal(config)?.let { problems += it }
            changedSinceApproval(config.lanes.map { it.target }, approved.fingerprints, streamTargets?.scriptFingerprints.orEmpty())
                ?.let { problems += it }
        }
        val suite = validation.suite
        if (problems.isEmpty() && suite != null) {
            // The device probe is Android-only (adb); a DLT or script lane's target was checked against the stream target catalogue above.
            for (serial in config.lanes.mapNotNull { (it.target as? LaneTarget.AndroidDevice)?.serial }.distinct()) {
                deps.deviceProblem(serial)?.let { problems += it }
            }
        }
        if (problems.isNotEmpty() || suite == null) return StartRunResult.Rejected(problems, validation.limit)
        val runId = newRunId()
        val busy = reserveDevices(runId, config.lanes.associate { it.targetKey to it.busyName() })
        if (busy.isNotEmpty()) return StartRunResult.Rejected(busy)
        launchRun(runId, suite, library, config, validation, profiles, streamTargets?.scriptFingerprints)
        return StartRunResult.Started(runId, config.lanes.map { it.id }, validation.warnings)
    }

    /**
     * A finished snapshot can be published just before the coordinator finishes draining calls and releases the device. Wait briefly
     * for that terminal owner's job, then recheck and reserve under the registry lock. Active owners are refused immediately.
     */
    private suspend fun reserveDevices(runId: String, targets: Map<String, String>): List<String> {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COORDINATOR_CLOSE_WAIT_MS)
        while (true) {
            when (val attempt = tryReserveDevices(runId, targets)) {
                DeviceReservationAttempt.Reserved -> return emptyList()
                is DeviceReservationAttempt.Busy -> return attempt.errors
                is DeviceReservationAttempt.AwaitCleanup -> {
                    val remainingNanos = deadline - System.nanoTime()
                    if (remainingNanos <= 0L) return attempt.errors
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
                    val cleanupFinished = withTimeoutOrNull(remainingMs) {
                        attempt.jobs.joinAll()
                        true
                    } ?: false
                    if (!cleanupFinished) return attempt.errors
                }
            }
        }
    }

    /** [targets] maps each lane's target key (the serial of an Android lane) to how an error names it. */
    private fun tryReserveDevices(runId: String, targets: Map<String, String>): DeviceReservationAttempt = synchronized(registryLock) {
        val taken = targets.keys.mapNotNull { key -> devicesInUse[key]?.let { key to it } }
        if (taken.isEmpty()) {
            targets.keys.forEach { devicesInUse[it] = runId }
            return@synchronized DeviceReservationAttempt.Reserved
        }
        val errors = taken.map { (key, owner) -> "${targets.getValue(key)} is already used by run $owner." }
        val owners = taken.map { it.second }.distinct()
        val cleanupJobs = owners.mapNotNull { owner ->
            runs[owner]?.takeIf { it.state.current.isFinished }?.job?.takeUnless { it.isCompleted }
        }
        if (owners.isNotEmpty() && cleanupJobs.size == owners.size) {
            DeviceReservationAttempt.AwaitCleanup(cleanupJobs, errors)
        } else {
            DeviceReservationAttempt.Busy(errors)
        }
    }

    @Suppress("LongParameterList")
    private fun launchRun(
        runId: String,
        suite: TestSuite,
        library: TestLibrary,
        config: RunConfig,
        validation: RunValidation,
        profiles: List<AiProviderProfile>,
        approvedStreamScripts: Map<String, String>?,
    ) {
        val frozenSuite = suite.truncatedAfter(config.stopAfterStepId)
        val plan = validation.plan.truncatedAfter(config.stopAfterStepId)
        val frozenConfig = config.withEffectiveModels(profiles)
        val initial = TestRun(
            id = runId,
            suite = frozenSuite,
            scripts = library.scripts,
            sharedSteps = referencedSharedSteps(frozenSuite, library),
            config = frozenConfig,
            lanes = frozenConfig.lanes.map { LaneResult(it.id, it) },
            createdAt = deps.wallClock(),
            warnings = validation.warnings,
        )
        val handles = config.lanes.associate { it.id to LaneHandle(runId, it.id) }
        lateinit var persister: RunPersister
        val state = TestRunState(initial) {
            persister.request()
            publish()
        }
        persister = RunPersister(deps.store, scope, { state.current }, deps.tuning.persistDebounceMs)
        val gate = RunPauseGate()
        val entry = RunEntry(state, handles, persister, gate)
        runs[runId] = entry
        publish() // The run is listed the moment start() returns, before its job has run a single instruction.
        val agents = config.lanes.filter { it.kind == LaneKind.AGENT_PROFILE }.associate { lane ->
            lane.id to profiles.profileOrNull(lane.profileId)?.let { profile ->
                profile.withRunOverrides(lane.model, lane.reasoningEffort) to deps.apiKey(profile.id)
            }
        }
        val laneLabels = frozenConfig.lanes.associate { lane ->
            val profile = profiles.profileOrNull(lane.profileId)
            lane.id to lane.driverLabel(profile?.displayName?.ifBlank { null } ?: profile?.kind?.label)
        }
        val engineDeps = EngineDeps(
            openDevice = deps.openDevice,
            agentFor = { lane ->
                val (profile, key) = checkNotNull(agents[lane.id]) { "The AI profile of lane ${lane.id} is gone." }
                deps.agentFactory.create(profile, key)
            },
            scriptRunner = deps.scriptRunner,
            store = deps.store,
            tuning = deps.tuning,
            wallClock = deps.wallClock,
            judgeAgent = judgeAgentFactory(config, profiles),
            goldenImage = deps.goldenImage,
            pauseGate = gate,
            issues = deps.issues,
            goldenFile = deps.goldenFile,
            externalDispatchAdmitted = entry::markDispatched,
            laneLabel = { lane -> laneLabels[lane.id] ?: lane.driverLabel().ifBlank { "agent" } },
            streamLanePermit = streamLanePermit,
            approvedStreamScripts = approvedStreamScripts,
        )
        // ATOMIC: a run cancelled before its first instruction must still reach the finally that frees its devices.
        val job = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                persister.flush()
                TestRunEngine(state, persister, engineDeps, plan, handles).execute()
            } finally {
                withContext(NonCancellable) {
                    try {
                        entry.requestNaturalCompletion()
                        entry.drainExternalCalls(COORDINATOR_CLOSE_WAIT_MS)
                        persister.flush()
                    } finally {
                        release(runId, config)
                    }
                }
            }
        }
        entry.job = job
        // The job is still active inside release(), so the owner is told once more when it is truly over (storage switches wait for this).
        job.invokeOnCompletion { onChanged() }
    }

    /** The judge's agent builder, or null when the run has no judge. The judge uses the same launchers as a lane, whatever its profile kind. */
    private fun judgeAgentFactory(config: RunConfig, profiles: List<AiProviderProfile>): (() -> LaneAgent)? {
        if (!config.judgeActive) return null
        val profile = profiles.profileOrNull(config.judgeProfileId) ?: return null
        val key = deps.apiKey(profile.id)
        val judgeProfile = profile.withRunOverrides(config.judgeModel, config.judgeReasoningEffort)
        return { deps.agentFactory.create(judgeProfile, key) }
    }

    private fun release(runId: String, config: RunConfig) {
        synchronized(registryLock) { config.lanes.forEach { if (devicesInUse[it.targetKey] == runId) devicesInUse.remove(it.targetKey) } }
        trimFinished()
        publish()
    }

    /** Keeps the last few finished runs in memory; older ones are still on disk and load from there. */
    private fun trimFinished() {
        val finished = runs.entries.filter { it.value.state.current.isFinished }.sortedByDescending { it.value.state.current.createdAt }
        finished.drop(MAX_FINISHED_RUNS_IN_MEMORY).forEach { runs.remove(it.key) }
    }

    private fun referencedSharedSteps(suite: TestSuite, library: TestLibrary): List<SharedStep> {
        val hooks = suite.setup + suite.teardown + suite.cases.flatMap { it.setup + it.teardown }
        val ids = hooks.filterIsInstance<HookItem.Shared>().map { it.sharedStepId }.distinct()
        return ids.mapNotNull { library.sharedStep(it) }
    }

    // ── Reading ──────────────────────────────────────────────────────

    fun run(runId: String): TestRun? = runs[runId]?.state?.current

    /** True while any run of this launch has not finished, including its final write to disk. */
    fun hasActiveRun(): Boolean = runs.values.any { it.isLive() }

    /**
     * Drops the finished runs from memory (their folders stay on disk). Used when the runs folder changes: those runs belong
     * to the old folder and must not be looked up in the new one. A run that is still active is kept.
     */
    fun forgetFinishedRuns() {
        runs.entries.removeIf { !it.value.isLive() }
        publish()
    }

    /** The run from memory, or from disk for a run of an earlier launch. */
    suspend fun loadRun(runId: String): TestRun? = run(runId) ?: withContext(Dispatchers.IO) { deps.store.load(runId) }

    /** The runs of this launch and the stored ones, newest first. Reads the disk on IO. */
    suspend fun listRuns(): List<RunSummary> {
        val live = runs.values.map { it.state.current.summary() }
        val stored = withContext(Dispatchers.IO) { deps.store.list() }
        return (live + stored.filter { s -> live.none { it.id == s.id } }).sortedByDescending { it.createdAt }
    }

    /** Full run snapshots for suite history. Disk records are loaded first, then the freshest in-memory copy wins per id. */
    suspend fun listRunRecords(): List<TestRun> {
        val stored = withContext(Dispatchers.IO) { deps.store.listRecords() }
        return mergeRunSnapshots(runs.values.map { it.state.current }, stored)
    }

    /** Same-suite history is selected before the bounded result window, independent of unrelated recent runs. */
    suspend fun listRunRecordsForSuite(suiteId: String): List<TestRun> {
        return loadSuiteRunHistory(suiteId).recentRecords
    }

    /** Full snapshots stay bounded while the Runs tab keeps the complete same-suite lightweight summary list. */
    suspend fun loadSuiteRunHistory(suiteId: String): StoredSuiteRunHistory {
        val stored = withContext(Dispatchers.IO) { deps.store.listSuiteHistory(suiteId) }
        val live = runs.values.map { it.state.current }.filter { it.config.suiteId == suiteId }
        val mergedRecords = mergeRunSnapshots(live, stored.recentRecords)
            .sortedWith(compareByDescending<TestRun> { it.createdAt }.thenByDescending { it.finishedAt ?: 0L })
        val records = (mergedRecords.take(5) + listOfNotNull(mergedRecords.firstOrNull { it.isFinished }))
            .distinctBy { it.id }
        val liveSummaries = live.map { it.summary() }
        val summaries = (liveSummaries + stored.summaries.filter { saved -> live.none { it.id == saved.id } })
            .sortedWith(compareByDescending<RunSummary> { it.createdAt }.thenByDescending { it.id })
        val finishedOutcomes = mergeFinishedOutcomes(stored.finishedOutcomes, live)
        return StoredSuiteRunHistory(records, summaries, finishedOutcomes)
    }

    suspend fun listRunSummariesForSuite(suiteId: String): List<RunSummary> = loadSuiteRunHistory(suiteId).summaries

    suspend fun previousTerminalRunOfSameSuite(current: TestRun): TestRun? {
        val previous = previousTerminalRunSummaryOfSameSuite(listRunSummariesForSuite(current.suite.id), current) ?: return null
        return loadRun(previous.id)
    }

    /**
     * Deletes the stored run [runId] (its folder and everything in it) and forgets it in memory. Refused while the run is queued or
     * running (cancel it first), so nothing is deleted under a writer. The in-memory snapshot is dropped first, so the list stops
     * showing the run even if a file could not be removed. Blocking disk work runs on IO.
     */
    suspend fun deleteRun(runId: String): StoreResult<Unit> {
        val refusal = synchronized(registryLock) {
            val entry = runs[runId]
            if (entry != null && (entry.isLive() || !entry.state.current.isFinished)) {
                StoreResult.Invalid("Run $runId is still queued or running. Stop it before deleting it.")
            } else {
                runs.remove(runId)
                null
            }
        }
        if (refusal != null) return refusal
        publish()
        return withContext(Dispatchers.IO) { deps.store.delete(runId) }
    }

    /** The size in bytes of every stored run folder, by run id (walks the disk on IO). */
    suspend fun runSizes(): Map<String, Long> = withContext(Dispatchers.IO) { deps.store.sizes() }

    /** The folder of [runId] (its screenshots, logs and transcript live under it). */
    fun runDir(runId: String): java.io.File = deps.store.runDir(runId)

    fun laneConfig(runId: String, laneId: String): LaneConfig? = run(runId)?.lane(laneId)?.config

    /**
     * How the lane's capture archive is exported while the lane is still recording (a live Save ZIP), or null when it is not
     * recording any more (its files are final and are exported from the run folder).
     */
    internal fun liveLaneArchiveExporter(runId: String, laneId: String): LiveLaneArchiveExporter? {
        val capture = runs[runId]?.handles?.get(laneId)?.session?.capture?.takeIf { it.isRecording } ?: return null
        return LiveLaneArchiveExporter { destination -> capture.exportArchive(destination) }
    }

    // ── Controlling ──────────────────────────────────────────────────

    /** Cancels the run; false when it is unknown or already over. The final state arrives asynchronously. */
    fun cancel(runId: String): Boolean {
        val entry = runs[runId] ?: return false
        if (entry.state.current.isFinished) return false
        entry.requestCancellation()
        entry.job?.cancel()
        return true
    }

    /** Pause all: lanes of the run stop at their next step boundary until [paused] is false again. False for an unknown or finished run. */
    fun setPaused(runId: String, paused: Boolean): Boolean {
        val entry = runs[runId] ?: return false
        if (entry.state.current.isFinished) return false
        entry.gate.setPaused(paused)
        entry.state.touch()
        return true
    }

    fun isPaused(runId: String): Boolean = runs[runId]?.gate?.isPaused ?: false

    /** The most recent tool calls of the lane's agent (newest last), as short lines for the live view. Empty when no agent is running. */
    fun recentToolCalls(runId: String, laneId: String, max: Int): List<String> =
        runs[runId]?.handles?.get(laneId)?.agentRun?.history?.let { toolCallLines(it, max) }.orEmpty()

    /**
     * Applies [transform] to a run, in memory when the run is held here (its persister then saves it) or, for a run of an
     * earlier launch, on disk. Null for an unknown run; otherwise the updated run. Runs on IO.
     */
    suspend fun updateRun(runId: String, transform: (TestRun) -> TestRun): TestRun? {
        val entry = runs[runId]
        if (entry != null) {
            entry.state.update(transform)
            entry.persister.flush()
            return entry.state.current
        }
        return withContext(Dispatchers.IO) {
            val stored = deps.store.load(runId) ?: return@withContext null
            transform(stored).also { deps.store.save(it) }
        }
    }

    /** Waits for the run to end (tests, and callers that want the final report). Null for an unknown run. */
    suspend fun awaitFinished(runId: String): TestRun? {
        val entry = runs[runId] ?: return loadRun(runId)
        entry.job?.join()
        return entry.state.current
    }

    fun pendingConfirmations(): List<PendingTestConfirmation> = runs.values.flatMap { entry -> entry.handles.values.flatMap { it.pendingConfirmations() } }

    /** Answers a confirmation card of an in-app agent run. False when it is not pending any more. */
    fun resolveConfirmation(runId: String, confirmationId: String, allow: Boolean): Boolean {
        val entry = runs[runId] ?: return false
        return entry.handles.values.any { it.resolveConfirmation(confirmationId, allow) }.also { if (it) publish() }
    }

    fun pausedSteps(): List<PausedStepInfo> = runs.values.flatMap { entry ->
        entry.handles.values.mapNotNull { handle -> handle.pausedStep()?.let { PausedStepInfo(handle.runId, handle.laneId, it) } }
    }

    /** Resumes a lane paused by a PAUSE_FOR_USER step. False when the lane is not paused. */
    fun resumePausedStep(runId: String, laneId: String, decision: PauseDecision): Boolean {
        val handle = runs[runId]?.handles?.get(laneId) ?: return false
        val paused = handle.pausedStep() ?: return false
        if (decision == PauseDecision.RETRY && !paused.retryAllowed) return false
        return handle.resolvePause(decision)
    }

    /** The lanes that wait for a tester to do a manual step (the "Waiting for you" cards). */
    fun waitingSteps(): List<WaitingLaneInfo> = runs.values.flatMap { entry ->
        entry.handles.values.mapNotNull { handle -> handle.waitingStep()?.let { WaitingLaneInfo(handle.runId, handle.laneId, it) } }
    }

    /** Answers the manual step a lane waits on: the tester did it ([ManualDecision.DONE]), it failed, or it is skipped. */
    fun resolveManualStep(runId: String, laneId: String, decision: ManualDecision, note: String = ""): ManualResolveResult {
        val handle = runs[runId]?.handles?.get(laneId) ?: return ManualResolveResult.NO_SUCH_LANE
        val waiting = handle.waitingStep() ?: return ManualResolveResult.NOT_WAITING
        if (decision == ManualDecision.DONE && !waiting.testerCanComplete) return ManualResolveResult.CHECKS_ONLY
        return if (handle.resolveManual(decision, note)) ManualResolveResult.RESOLVED else ManualResolveResult.NOT_WAITING
    }

    /**
     * Runs a lane tool of an EXTERNAL lane (what a client driving the lane over MCP does). The tool runs against the
     * lane's current case, behind the same per-step guard an agent has. Errors come back as `{ "error": ... }`.
     */
    @Suppress("ReturnCount") // Each branch returns a distinct actionable refusal before dispatching to an external lane.
    suspend fun laneToolCall(runId: String, laneId: String, tool: String, arguments: Map<String, Any?>): Any? {
        val entry = runs[runId] ?: return mapOf("error" to "Run '$runId' is not running in this session.")
        val handle = entry.handles[laneId] ?: return mapOf("error" to "Run '$runId' has no lane '$laneId'.")
        val lane = entry.state.current.lane(laneId)
        if (lane?.config?.kind != LaneKind.EXTERNAL) return mapOf("error" to "Lane '$laneId' is driven by an agent; only external lanes accept tool calls.")
        if (lane.status != RunStatus.RUNNING) return mapOf("error" to "Lane '$laneId' is ${lane.status.name.lowercase()}; it cannot take tool calls.")
        val sequence = handle.sequence ?: return mapOf("error" to NO_ACTIVE_CASE_MESSAGE)
        if (tool == "finish_step") {
            val (stepId, attempt) = sequence.currentAttemptIdentity() ?: (null to null)
            if (!entry.cancelDispatchedPaidCallsBeforeFinish(laneId, stepId, attempt)) {
                return mapOf("error" to "A paid tool is still stopping; retry finish_step after its cleanup completes.")
            }
        }
        return try {
            coroutineScope {
                val call = async(start = CoroutineStart.LAZY) { sequence.externalGateway().executeSuspending(tool, arguments) }
                if (!entry.registerExternalCall(call, laneId, tool)) {
                    // A lazy child still belongs to this scope. Cancel it before returning or coroutineScope would wait
                    // forever for a child that was deliberately never started.
                    call.cancel(CancellationException("The test run is stopping."))
                    return@coroutineScope mapOf("error" to "Run '$runId' is stopping; this lane call was not dispatched.")
                }
                try {
                    call.start()
                    call.await()
                } finally {
                    entry.unregisterExternalCall(call)
                }
            }
        } catch (cancelled: FinishStepCancellationException) {
            mapOf("error" to (cancelled.message ?: "A running tool was stopped to finish the step."))
        }
    }

    override fun close() {
        val entries = runs.values.toList()
        entries.forEach { it.requestCancellation() }
        val jobs = entries.mapNotNull { it.job }
        jobs.forEach { it.cancel() }
        runBlocking { withTimeoutOrNull(COORDINATOR_CLOSE_WAIT_MS + COORDINATOR_FINAL_PERSIST_WAIT_MS) { jobs.joinAll() } }
        scope.cancel()
    }

    private companion object {
        const val NO_ACTIVE_CASE_MESSAGE =
            "No case is active on this lane right now (it may be starting, running setup or teardown, or between cases). " +
                "Call get_test_run_status and retry."
    }
}

/**
 * [this] with the model and reasoning effort every agent lane and the judge will actually use written into it, so the stored run
 * says what ran even after the profile is edited. A lane without a usable profile (an external lane) is left as it is.
 */
internal fun RunConfig.withEffectiveModels(profiles: List<AiProviderProfile>): RunConfig {
    val lanes = lanes.map { lane ->
        val profile = profiles.profileOrNull(lane.profileId)?.takeIf { lane.kind == LaneKind.AGENT_PROFILE } ?: return@map lane
        val used = profile.withRunOverrides(lane.model, lane.reasoningEffort)
        lane.copy(model = used.model.takeIf { it.isNotBlank() }, reasoningEffort = used.reasoningEffort)
    }
    val judge = profiles.profileOrNull(judgeProfileId)?.takeIf { judgeActive }?.withRunOverrides(judgeModel, judgeReasoningEffort)
    return copy(
        lanes = lanes,
        judgeModel = judge?.model?.takeIf { it.isNotBlank() } ?: judgeModel,
        judgeReasoningEffort = judge?.reasoningEffort ?: judgeReasoningEffort,
    )
}

/**
 * The stored compact outcomes with the finished in-memory [live] runs on top (live wins per run id), newest first and capped at
 * [SUITE_HEALTH_RUN_LIMIT]. An unfinished live run is not an outcome yet.
 */
internal fun mergeFinishedOutcomes(stored: List<RunCaseOutcomes>, live: List<TestRun>): List<RunCaseOutcomes> {
    val byId = LinkedHashMap<String, RunCaseOutcomes>()
    stored.forEach { byId[it.runId] = it }
    live.filter { it.isFinished }.forEach { byId[it.id] = it.caseOutcomes() }
    return byId.values.sortedWith(compareByDescending<RunCaseOutcomes> { it.createdAt }.thenByDescending { it.runId })
        .take(SUITE_HEALTH_RUN_LIMIT)
}

/** Prefer a live snapshot when a disk read races the same run's latest persistence write. */
internal fun mergeRunSnapshots(live: List<TestRun>, stored: List<TestRun>): List<TestRun> {
    val byId = LinkedHashMap<String, TestRun>()
    (stored + live).forEach { byId[it.id] = it }
    return byId.values.sortedByDescending { it.createdAt }
}
