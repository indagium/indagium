package com.indagium.testing.run

import com.indagium.debug.IndagiumToolGateway
import com.indagium.model.AiUsageStats
import com.indagium.testing.device.DeviceInputAction
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneDevice
import com.indagium.testing.device.SessionScreenshot
import com.indagium.testing.device.has
import com.indagium.testing.model.CaseAttemptRecord
import com.indagium.testing.model.CheckResult
import com.indagium.testing.model.CheckStatus
import com.indagium.testing.model.EvidenceFlags
import com.indagium.testing.model.JudgeClassification
import com.indagium.testing.model.JudgeInconclusivePolicy
import com.indagium.testing.model.JudgeMode
import com.indagium.testing.model.JudgeTiming
import com.indagium.testing.model.JudgeVerdict
import com.indagium.testing.model.LaneToolCall
import com.indagium.testing.model.LaneToolCallStatus
import com.indagium.testing.model.OnFailure
import com.indagium.testing.model.StepAttemptRecord
import com.indagium.testing.model.StepCheck
import com.indagium.testing.model.StepCompletion
import com.indagium.testing.model.StepJudgement
import com.indagium.testing.model.StepKind
import com.indagium.testing.model.StepResult
import com.indagium.testing.model.StepStatus
import com.indagium.testing.model.TestScript
import com.indagium.testing.model.TestStep
import com.indagium.testing.model.VerificationState
import com.indagium.testing.model.compactDescription
import com.indagium.testing.model.isDriverStep
import com.indagium.testing.script.ScriptRunContext
import com.indagium.testing.script.TestScriptRunner
import com.indagium.testing.script.untrustedData
import com.indagium.testing.store.TranscriptWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal const val CASE_BUDGET_EXHAUSTED_NOTE = "The case tool-call budget was exhausted. Increase the case budget and run again."

// The step protocol of one sequence of steps (a case, or the steps of a shared step used as a hook). The lane's agent
// (or an external client) sees ONLY the current step; `finish_step` is what moves the sequence on:
//   1. it takes a screenshot and the log range of the step, then runs the deterministic checks;
//   2. PASS (the agent claimed pass and every check passed) advances; anything else is retried while attempts remain
//      ("redo"), and then the step's onFailure decides: STOP_CASE ends the sequence, CONTINUE and
//      CREATE_ISSUE_AND_CONTINUE advance (the latter flags issueRequested), PAUSE_FOR_USER waits for the user's
//      decision (retry / continue / stop) through the listener;
//   3. the answer names the next step, a redo, or that the case is over.
// A step that outlives its timeout reaches a verification checkpoint: a judge-confirmed AI action with satisfied checks can
// recover as PASS (executionStatus remains TIMEOUT). Otherwise onFailure applies. The old agent is replaced before the next step.
//
// With a judge (see StepJudging.kt for the rules) finish_step also asks it, inline, after the deterministic checks; the
// judge sees the evidence only, never the agent's claim. While the run is paused (RunPauseGate) finish_step holds its
// answer, after the step is recorded, until the run is resumed; the step timer is frozen and restarted meanwhile.
//
// A MANUAL, SCRIPT or REPLAY step is performed by the RUN, not by the agent (see DriverStepRunner.kt): the lane driver sees [driverStep]
// and runs it, then reports the outcome through finishDriverStep. While such a step is current the agent's tools and finish_step are refused,
// the watchdog leaves it alone (the driver owns its deadline) and the agent is told, when its finish_step moves the sequence onto
// one, that the next step is not its own: the driver then restarts an agent segment at the next AGENT step.
//
// All state changes happen under [mutex]; `finishing` makes finish_step and the watchdog mutually exclusive, so the
// timer never fires while a step is being finished and a second finish_step cannot start in parallel.

private const val NANOS_PER_MILLI = 1_000_000L
private const val PLAYBACK_SAMPLE_COUNT = 3
private const val PLAYBACK_SAMPLE_INTERVAL_MS = 500L
private val PLAYBACK_RELEVANCE = Regex("\\b(play(?:back|ing|ed)?|pause(?:d)?|video|stream(?:ing)?|media)\\b", RegexOption.IGNORE_CASE)
private const val DRIVER_STEP_MESSAGE =
    "The app is performing this step itself (a manual, script or replay step); wait for the next step before using device or script tools."
private const val HANDOFF_MESSAGE =
    "Recorded. The next step is performed by the app, not by you (it is a manual, script or replay step). Stop now and do not call any more " +
        "tools; you will be started again for the step after it."
private const val STEP_PAUSED_MESSAGE = "The run is paused until the user decides what to do with this step; wait."
private const val CASE_OVER_MESSAGE = "The case is finished. Stop now and do not call any more tools."
private const val SETUP_OVER_MESSAGE = "This setup is finished. Stop now and do not call any more tools."
internal const val STEP_BUDGET_EXHAUSTED_MESSAGE = "step budget exhausted — call finish_step"
private const val REPLACED_RUN_MESSAGE = "This agent run was replaced by a new one; stop now."
private const val TIMEOUT_OBSERVATION = "No result was reported before the step timed out."
private const val MAX_AGENT_EXAMPLE_SOURCE_BYTES = 16 * 1024 * 1024
private const val MAX_AGENT_EXAMPLE_CAPTION_CHARS = 300
private const val MAX_DEFERRED_EVIDENCE_BYTES = 16L * 1024 * 1024
private const val BYTES_PER_MEBIBYTE = 1_048_576

/** Read an asset with a hard cap that remains effective if the file changes after library validation. */
internal fun readBoundedExampleAsset(file: File?): ByteArray? {
    if (file == null || !file.isFile || file.length() !in 1..MAX_AGENT_EXAMPLE_SOURCE_BYTES.toLong()) return null
    return runCatching {
        file.inputStream().use { input ->
            val bytes = input.readNBytes(MAX_AGENT_EXAMPLE_SOURCE_BYTES + 1)
            bytes.takeIf { it.isNotEmpty() && it.size <= MAX_AGENT_EXAMPLE_SOURCE_BYTES }
        }
    }.getOrNull()
}

internal sealed interface SequenceEvent {
    /** The sequence is over: every step ran, a step stopped the case, or the sequence was aborted. */
    data object Ended : SequenceEvent

    /** The current step timed out; the driver may pause for user choice before it restarts the agent. */
    data class TimedOut(val deferAgentCancel: Boolean = false) : SequenceEvent

    /** The sequence moved to step [index] without the agent finishing the current one (a timeout or the user's retry). */
    data class Moved(val index: Int) : SequenceEvent
}

internal enum class PauseDecision { RETRY, CONTINUE, STOP }

/** What a paused lane shows the user: the step that did not pass and how it failed. */
internal data class PausedStep(
    val caseName: String,
    val stepNumber: Int,
    val action: String,
    val status: StepStatus,
    val observation: String,
    val failedChecks: List<String>,
    val attempt: Int = 1,
    val retryAllowed: Boolean = true,
)

/** What a sequence reports to its owner: progress for the status views, finished steps, and the pause. */
internal interface SequenceListener {
    fun stepStarted(stepNumber: Int, action: String, attempt: Int)

    fun stepRecorded(result: StepResult)

    fun toolCallStarted(call: LaneToolCall) = Unit

    fun toolCallFinished(call: LaneToolCall) = Unit

    fun judgeUsage(usage: AiUsageStats) = Unit

    /** Replaces one provisional result after its deferred judge finishes; implementations must match full attempt identity. */
    fun stepUpdated(result: StepResult) = Unit

    /** Replaces a provisional result whose judgement will never run (the run was cancelled); only its note changed. */
    fun stepUnjudged(result: StepResult) = Unit

    suspend fun awaitUser(paused: PausedStep): PauseDecision

    /** The lane started or stopped waiting for a tester or a script confirmation (something the status views show, not stored in the run). */
    fun waitStateChanged() = Unit
}

/** [evidencePrefix] makes screenshot file names unique across cases and iterations. */
internal data class SequenceSpec(
    val caseId: String,
    val caseName: String,
    val steps: List<TestStep>,
    val setup: Boolean,
    val allowedTools: Set<String>?,
    val evidencePrefix: String,
    val caseBudget: CaseBudget? = null,
    val iteration: Int = 1,
    val caseAttempt: Int = 1,
    val priorCaseAttempts: List<CaseAttemptRecord> = emptyList(),
)

/** What every sequence of a lane shares. [nanoTime] and [wallClock] are test seams. */
@Suppress("LongParameterList") // Everything a lane's sequences share, built once per lane.
internal class SequenceEnv(
    val session: LaneDevice,
    val scriptRunner: TestScriptRunner,
    val scripts: List<TestScript>,
    val runDir: File,
    val laneDir: File,
    val packageName: String,
    val evidence: EvidenceFlags,
    val transcript: TranscriptWriter?,
    val listener: SequenceListener,
    val nanoTime: () -> Long = System::nanoTime,
    val wallClock: () -> Long = System::currentTimeMillis,
    /** The lane's judge, or null. */
    val judge: StepJudge? = null,
    val judgeMode: JudgeMode = JudgeMode.OFF,
    val judgeInconclusivePolicy: JudgeInconclusivePolicy = JudgeInconclusivePolicy.BLOCK,
    val judgeTiming: JudgeTiming = JudgeTiming.INLINE,
    val judgeLimiter: JudgeConcurrencyLimiter = JudgeConcurrencyLimiter(),
    val laneId: String = "",
    val stepRetriesOverride: Int? = null,
    /** True when the run requested a judge, even if startup failed before a [judge] instance became available. */
    val judgeRequested: Boolean = false,
    val pauseGate: RunPauseGate? = null,
    val suiteId: String = "",
    val goldenImage: (suiteId: String, assetPath: String) -> ByteArray? = { _, _ -> null },
    val goldenFile: (suiteId: String, assetPath: String) -> File? = { _, _ -> null },
    val externalDispatchAdmitted: (Job?, String?, Int) -> Unit = { _, _, _ -> },
)

/** The sentence a timed-out step gets from an advisory judge verdict. */
private fun advisoryJudgeNote(judgement: StepJudgement): String = when (judgement.verdict) {
    JudgeVerdict.PASS -> "$ADVISORY_PREFIX the expected result looks met, so the action may have succeeded. $STAYS_A_TIMEOUT"
    JudgeVerdict.FAIL -> "$ADVISORY_PREFIX the expected result was not met. $STAYS_A_TIMEOUT"
    JudgeVerdict.INCONCLUSIVE -> "$ADVISORY_PREFIX inconclusive. $STAYS_A_TIMEOUT"
}

private const val ADVISORY_PREFIX = "Advisory judge:"
private const val STAYS_A_TIMEOUT = "The step stays a timeout."

private const val TIMEOUT_NOTE_TOOL_RUNS = 6
private const val TIMEOUT_EVIDENCE_MS = 10_000L
private const val TIMEOUT_STATE_RECHECK_MS = 2_000L

/** "60 s", "2.5 s" or "250 ms". */
private fun formatTimeoutLabel(timeoutMs: Long): String = when {
    timeoutMs < MILLIS_PER_SECOND -> "$timeoutMs ms"
    timeoutMs % MILLIS_PER_SECOND == 0L -> "${timeoutMs / MILLIS_PER_SECOND} s"
    else -> "%.1f s".format(java.util.Locale.ROOT, timeoutMs.toDouble() / MILLIS_PER_SECOND)
}

private const val MILLIS_PER_SECOND = 1_000L

/** What a step's screenshot became: the file kept as evidence (relative to the run folder) and the image the judge looks at. */
private class Shot(val path: String?, val jpeg: ByteArray?, val capturedAtMs: Long, val uiStructure: Map<String, Any?>? = null)

private class TimeoutEvidence(val shot: Shot, val fresh: Boolean)

private class Evaluation(
    val step: TestStep,
    var status: StepStatus,
    var result: StepResult,
    val failedChecks: List<String>,
    val stepIndex: Int,
    val attemptNumber: Int,
) {
    var deferredJudge: FrozenJudge? = null
}

private data class FrozenJudge(
    val step: TestStep,
    val stepIndex: Int,
    val attemptNumber: Int,
    val claim: LaneStepStatus,
    val driver: DriverReport?,
    val submittedObservation: String,
    @Volatile var evidence: JudgeEvidence?,
    val site: JudgeSite,
    val unavailableReason: String? = null,
    val retainedBytes: Long = 0L,
    val executionCompletedAtMs: Long? = null,
    val evidenceReleased: AtomicBoolean = AtomicBoolean(false),
    /** The step already timed out: the verdict is advice for the reader and never changes the step's status or checks. */
    val advisory: Boolean = false,
)

private class DeferredJudgeWork(
    val evaluation: Evaluation,
    val frozen: FrozenJudge,
    val queuedAtNanos: Long,
    val result: CompletableDeferred<JudgementOutcome> = CompletableDeferred(),
)

/** A run-wide two-request cap that lets inline checkpoints take the next available slot. */
internal class JudgeConcurrencyLimiter(maxConcurrent: Int = 2) {
    private val permits = Semaphore(maxConcurrent.coerceAtLeast(1))
    private val laneLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val inlineWaiters = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val globalInlineWaiters = AtomicInteger(0)

    suspend fun <T> inline(laneId: String, block: suspend () -> T): T {
        val waiters = inlineWaiters.computeIfAbsent(laneId) { AtomicInteger() }
        waiters.incrementAndGet()
        globalInlineWaiters.incrementAndGet()
        val lock = laneLocks.computeIfAbsent(laneId) { Mutex() }
        try {
            lock.lock()
            try {
                permits.acquire()
                try {
                    return block()
                } finally {
                    permits.release()
                }
            } finally {
                lock.unlock()
            }
        } finally {
            waiters.decrementAndGet()
            globalInlineWaiters.decrementAndGet()
        }
    }

    suspend fun <T> background(laneId: String, block: suspend () -> T): T {
        val waiters = inlineWaiters.computeIfAbsent(laneId) { AtomicInteger() }
        val lock = laneLocks.computeIfAbsent(laneId) { Mutex() }
        var result: Box<T>? = null
        while (result == null) {
            while (waiters.get() > 0 || globalInlineWaiters.get() > 0) delay(10)
            lock.lock()
            try {
                if (waiters.get() == 0 && globalInlineWaiters.get() == 0 && permits.tryAcquire()) {
                    if (waiters.get() == 0 && globalInlineWaiters.get() == 0) {
                        try {
                            result = Box(block())
                        } finally {
                            permits.release()
                        }
                    } else {
                        permits.release()
                    }
                }
            } finally {
                lock.unlock()
            }
            if (result == null) delay(10)
        }
        return result.value
    }

    private class Box<T>(val value: T)
}

private class ActionEvidence(
    val shot: Shot,
    val samples: List<Shot>,
    val checks: List<CheckResult>,
    val automaticFailed: Boolean,
    val logEnd: Long?,
    val evidenceNanos: Long,
    val checksNanos: Long,
)

private data class JudgementOutcome(val judgement: StepJudgement?, val durationNanos: Long?, val queueWaitNanos: Long? = null)

/**
 * What the run learned performing a MANUAL or SCRIPT step. [claim] is the verdict before the checks (PASS: it was done, FAIL: it
 * was not or it failed, BLOCKED: it could not be done); [checks] is which of the step's checks to evaluate (null: all of them).
 */
internal class DriverReport(
    val claim: LaneStepStatus,
    val observation: String,
    /** Who finished the step; null when nobody did (it was not confirmed in time). */
    val completion: StepCompletion?,
    val checks: List<StepCheck>? = null,
    val note: String? = null,
    /** False for permission, library, or configuration failures that cannot improve on an automatic retry. */
    val retryable: Boolean = true,
)

private data class ToolAdmission(
    val refusal: String?,
    val paid: Boolean,
    val activity: LaneToolCall?,
    val identity: LaneStepIdentity?,
    val reservedCost: Int = 0,
)

private data class AdmittedToolResult(val value: Any?)

private sealed interface Flow {
    data object End : Flow

    data class Next(val index: Int) : Flow

    data object Redo : Flow
}

internal class StepSequence(private val env: SequenceEnv, val spec: SequenceSpec) : LaneCallbacks {
    private val mutex = Mutex()
    private val deviceMutationLock = Mutex()
    private val finishing = AtomicBoolean(false)
    private val epoch = AtomicLong(0)
    private val toolCalls = AtomicInteger(0)
    private val attemptPaidCalls = AtomicInteger(0)
    private val recorded = CopyOnWriteArrayList<StepResult>()
    private val attemptHistory = ArrayList<StepAttemptRecord>()
    private val deferredJudges = CopyOnWriteArrayList<DeferredJudgeWork>()
    private val deferredEvidenceBytes = AtomicLong(0L)
    private val deferredQueue = Channel<DeferredJudgeWork>(capacity = 8)
    private val deferredScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var deferredWorker: Job? = null
    private val observations = CopyOnWriteArrayList<String>()
    private val attemptNotes = ArrayList<String>()
    private val checks = DeterministicChecks(env.session, env.scriptRunner, { id -> env.scripts.firstOrNull { it.id == id } }, ::scriptContext)

    /** Paid gateway handlers admitted for the current step and still executing. Guarded by [mutex]. */
    private var activePaidDispatches = 0
    private var uiRecoveryAttempts = 0
    private var startCaptureAttempted = false
    private var previousAttemptFailure: Map<String, Any?>? = null

    @Volatile private var submittedReportStepId: String? = null

    @Volatile private var submittedReportAttempt = 0

    @Volatile private var submittedReportClaim: String? = null

    @Volatile private var submittedReportObservation: String? = null

    @Volatile private var lastAttemptShot: Shot? = null

    /**
     * The screen the current attempt started from: the end-of-step screenshot of the step (or failed attempt) before it, which the
     * lane already holds for its own judge. Nothing else is more reliable: it is the very state the device was left in, taken by the
     * run itself, and costs no extra capture. Null for the first step of a case and after a step that kept no screenshot.
     */
    @Volatile private var attemptStartShot: Shot? = null

    @Volatile private var attemptPlaybackSamples: List<Shot> = emptyList()

    @Volatile private var lastAttemptChecks: List<CheckResult> = emptyList()

    /** The tools admitted during the current attempt, in order, for the note of a step that times out. */
    private val attemptToolNames = CopyOnWriteArrayList<String>()

    /** Ended / Moved notifications for whoever drives this sequence. Unbounded: a sender never waits. */
    val events = Channel<SequenceEvent>(Channel.UNLIMITED)

    @Volatile private var index = -1

    @Volatile private var attempt = 1

    @Volatile private var attemptStartNanos = 0L

    @Volatile private var attemptLogOffset = 0L

    @Volatile private var attemptTranscriptOffset = 0L

    @Volatile private var lastKnownLogEnd: Long? = null

    @Volatile private var attemptStartedWallMs = 0L

    @Volatile private var active = false

    @Volatile private var awaitingUser = false

    @Volatile var ended = false
        private set

    /** The log marker taken when the current attempt began: the base of wait_for_log and read_log_since_step. */
    val stepLogOffset: Long get() = attemptLogOffset

    @Volatile private var builtTools: Pair<Set<LaneCapability>, LaneTools>? = null

    /**
     * The lane tools of this sequence; the case's allowed-tool list narrows them. Built again when the device's capabilities changed (a
     * live video that ended takes the screen away), so the next agent segment and the next external call are offered what it has now.
     */
    val tools: LaneTools
        get() {
            val capabilities = env.session.capabilities
            builtTools?.let { (builtFor, built) -> if (builtFor == capabilities) return built }
            return buildTools().also { builtTools = capabilities to it }
        }

    private fun buildTools(): LaneTools =
        buildLaneTools(
            LaneToolContext(
                session = env.session,
                currentStep = ::brief,
                stepLogOffset = { attemptLogOffset },
                scripts = env.scripts,
                scriptContext = ::scriptContext,
                callbacks = this,
                scriptRunner = env.scriptRunner,
                allowedTools = spec.allowedTools,
                currentExamples = { spec.steps.getOrNull(index)?.examples.orEmpty() },
                loadGoldenImage = { example ->
                    withContext(Dispatchers.IO) { readBoundedExampleAsset(env.goldenFile(env.suiteId, example.assetPath)) }
                },
                inputSequence = InputSequenceCallbacks(
                    releaseBudget = { identity, reserved, consumed ->
                        val unused = (reserved - consumed).coerceAtLeast(0)
                        if (unused > 0) {
                            spec.caseBudget?.releaseDispatch(unused)
                            mutex.withLock {
                                if (identity != null && isCurrentLocked(identity)) {
                                    toolCalls.updateAndGet { current -> (current - unused).coerceAtLeast(0) }
                                }
                            }
                        }
                    },
                    onAction = { identity, actionIndex, action ->
                        env.transcript?.append(
                            "input_sequence_action",
                            mapOf("step" to identity?.stepId, "attempt" to identity?.attempt, "epoch" to identity?.epoch,
                                "actionIndex" to actionIndex,
                                "tool" to action.action, "succeeded" to action.succeeded, "detail" to action.detail),
                        )
                    },
                    onCapture = { identity ->
                        env.transcript?.append("input_sequence_capture_started", mapOf(
                            "step" to identity?.stepId, "attempt" to identity?.attempt, "epoch" to identity?.epoch,
                        ))
                    },
                    onInterrupted = { identity, nextActionIndex, reason ->
                        env.transcript?.append("input_sequence_interrupted", mapOf(
                            "step" to identity?.stepId, "attempt" to identity?.attempt, "epoch" to identity?.epoch,
                            "nextActionIndex" to nextActionIndex, "reason" to reason,
                        ))
                    },
                    onFinished = { identity, durationMs, consumedCost ->
                        env.transcript?.append("input_sequence_finished", mapOf(
                            "step" to identity?.stepId, "attempt" to identity?.attempt, "epoch" to identity?.epoch,
                            "durationMs" to durationMs, "consumedCost" to consumedCost,
                        ))
                    },
                    remainingExecutionMs = ::remainingExecutionMs,
                ),
            ),
        )

    private val externalGateway: IndagiumToolGateway get() = gateway(null)

    /** What an external client's `test_lane_tool_call` runs against. */
    fun externalGateway(): IndagiumToolGateway = externalGateway

    /** Results of the steps that ended, in step order. */
    fun results(): List<StepResult> = recorded.toList()

    /** Finalizes deferred ordinary-step judgments at the case boundary, after execution and teardown. */
    suspend fun finishDeferredJudgements() {
        deferredJudges.forEach { work ->
            if (env.judgeTiming == JudgeTiming.AFTER_CASE) {
                work.result.complete(evaluateFrozenJudge(work.frozen, background = true, queuedAtNanos = work.queuedAtNanos))
            }
            applyDeferredOutcome(work, work.result.await())
            releaseDeferredEvidence(work)
        }
        deferredQueue.close()
        deferredWorker?.join()
        deferredScope.cancel()
    }

    /** Stops unfinished deferred work and preserves any verdict that already completed. */
    suspend fun cancelDeferredJudgements() {
        deferredQueue.close()
        deferredScope.cancel()
        withContext(NonCancellable) { deferredWorker?.join() }
        deferredJudges.forEach { work ->
            if (work.result.isCompleted && !work.result.isCancelled) {
                runCatching { work.result.await() }.getOrNull()?.let { applyDeferredOutcome(work, it) }
            } else {
                markUnjudged(work)
            }
            releaseDeferredEvidence(work)
        }
    }

    /** A judgement that never ran because the run was cancelled: the recorded step says so instead of promising a verdict. */
    private fun markUnjudged(work: DeferredJudgeWork) {
        val frozen = work.frozen
        val position = recorded.indexOfFirst { row ->
            row.caseId == spec.caseId && row.iteration == spec.iteration && row.caseAttempt == spec.caseAttempt && row.stepId == frozen.step.id
        }
        if (position < 0) return
        val old = recorded[position]

        fun relabel(note: String?): String =
            if (note == null) NOT_JUDGED_CANCELLED_NOTE else note.replace(VERIFICATION_PENDING_NOTE, NOT_JUDGED_CANCELLED_NOTE)
        val pendingHistory = old.attemptHistory.any { isPendingAttempt(it, old, frozen.attemptNumber) }
        val pendingTop = old.attempts == frozen.attemptNumber && old.verificationState == VerificationState.PENDING
        if (!pendingTop && !pendingHistory) return
        val updated = old.copy(
            note = if (pendingTop) relabel(old.note) else old.note,
            attemptHistory = old.attemptHistory.map { attempt ->
                if (isPendingAttempt(attempt, old, frozen.attemptNumber)) attempt.copy(note = relabel(attempt.note)) else attempt
            },
        )
        if (updated == old) return
        recorded[position] = updated
        work.evaluation.result = updated
        env.listener.stepUnjudged(updated)
    }

    /** The attempt number of the current step (1 for the first try). */
    val currentAttempt: Int get() = attempt

    /** Index of the step the sequence is on; the number of steps once it is over. */
    val currentIndex: Int get() = if (ended) spec.steps.size else index

    fun scriptContext() = ScriptRunContext(
        deviceSerial = env.session.scriptDeviceId,
        packageName = env.packageName,
        runDir = env.laneDir,
        caseId = spec.caseId,
        stepId = spec.steps.getOrNull(index)?.id.orEmpty(),
    )

    fun brief(): LaneStepBrief? {
        if (!active) return null
        val step = spec.steps.getOrNull(index)?.takeUnless { it.isDriverStep } ?: return null
        val allowedExampleTools = tools.gateway.tools.map { it.name }.filter { it == "list_step_examples" || it == "get_step_example" }
        return LaneStepBrief(
            step.id,
            spec.caseName,
            index + 1,
            spec.steps.size,
            step.action,
            step.expected,
            attempt,
            step.examples.map { example ->
                LaneStepExampleBrief(
                    exampleId = example.id,
                    kind = if (example is com.indagium.testing.model.StepExample.GoldenScreenshot) "goldenScreenshot" else "referenceLog",
                    caption = example.caption.take(MAX_AGENT_EXAMPLE_CAPTION_CHARS),
                )
            },
            allowedExampleTools,
            optional = step.optional,
            condition = step.condition,
            intent = step.intent.wire,
            precondition = step.precondition,
            gestureHint = step.gestureHints.compactDescription().takeIf(String::isNotBlank),
            dispatchEpoch = epoch.get(),
            recordedInput = step.recordedInput,
        )
    }

    // ── Gateway guard ────────────────────────────────────────────────

    /** A new agent run is about to take over: tools of any earlier run are refused from now on. */
    fun newEpoch(): Long = epoch.incrementAndGet()

    suspend fun currentAttemptIdentity(): Pair<String, Int>? = mutex.withLock {
        if (!active || ended) null else spec.steps.getOrNull(index)?.id?.let { it to attempt }
    }

    private fun isCurrentLocked(identity: LaneStepIdentity): Boolean =
        active && !ended && epoch.get() == identity.epoch && attempt == identity.attempt &&
            spec.steps.getOrNull(index)?.id == identity.stepId

    /** Direct engine callbacks omit identity; admitted tool callbacks must still belong to this attempt. */
    private fun acceptsProtocolIdentityLocked(identity: LaneStepIdentity?): Boolean =
        identity == null || isCurrentLocked(identity)

    private suspend fun isCurrent(identity: LaneStepIdentity?): Boolean =
        identity != null && mutex.withLock { isCurrentLocked(identity) }

    private suspend fun remainingExecutionMs(identity: LaneStepIdentity?): Long = mutex.withLock {
        if (identity == null || !isCurrentLocked(identity)) return@withLock 0L
        (spec.steps[index].timeoutMs - elapsedMs()).coerceAtLeast(0L)
    }

    /** The lane tools behind the sequence's guard: the per-step call cap and, for an agent run, its epoch. */
    fun gateway(runEpoch: Long?): IndagiumToolGateway = cappedGateway(tools.gateway) { name, arguments, execute ->
        dispatchTool(name, arguments, runEpoch, execute)
    }

    /** Serializes paid dispatch admission with finish/abort, and keeps finish from overtaking an admitted action. */
    private suspend fun dispatchTool(tool: String, arguments: Map<String, Any?>, runEpoch: Long?, execute: suspend () -> Any?): Any? {
        // A tool list handed out before a capability went away still names its tools: such a call is refused for free, with the reason.
        tools.requirements[tool]?.firstOrNull { it !in env.session.capabilities }?.let { missing ->
            return mapOf("error" to env.session.missingReason(missing))
        }
        val admission = mutex.withLock { admitToolLocked(tool, arguments, runEpoch) }
        admission.refusal?.let { return mapOf("error" to it) }
        if (admission.paid) attemptPaidCalls.incrementAndGet()
        val initial = admission.activity
        if (admission.paid) env.externalDispatchAdmitted(currentCoroutineContext()[Job], initial?.stepId, initial?.attempt ?: 0)
        if (initial != null) {
            attemptToolNames += tool
            runCatching { env.listener.toolCallStarted(initial) }
        }
        return executeAdmittedTool(admission, initial, execute)
    }

    @Suppress("CyclomaticComplexMethod") // Budget, identity and timeout checks must be admitted atomically under the sequence lock.
    private suspend fun admitToolLocked(tool: String, arguments: Map<String, Any?>, runEpoch: Long?): ToolAdmission {
        var paidDispatch = false
        var reservedCost = 0
        var activity: LaneToolCall? = null
        val argumentsPreview = laneToolPreview(arguments)
        var plannedDurationMs = 0L
        val refusal = when {
            runEpoch != null && runEpoch != epoch.get() -> REPLACED_RUN_MESSAGE
            ended -> overMessage()
            tool == FINISH_STEP_TOOL -> null
            else -> {
                val step = spec.steps.getOrNull(index)
                when {
                    step == null -> null
                    step.isDriverStep -> DRIVER_STEP_MESSAGE
                    finishing.get() || awaitingUser -> "The step is finishing or paused; wait for the next step before using device or script tools."
                    elapsedMs() >= step.timeoutMs -> "The step execution allowance has expired; do not start another tool call."
                    tool in LANE_REFERENCE_TOOL_NAMES -> {
                        // Keep usage/activity accounting and finish ordering, but reference reads spend no action budget.
                        activePaidDispatches++
                        paidDispatch = true
                        null
                    }
                    tool in LANE_PROTOCOL_TOOL_NAMES && tool != FINISH_STEP_TOOL && toolCalls.get() >= step.maxToolCalls ->
                        STEP_BUDGET_EXHAUSTED_MESSAGE
                    tool in LANE_PROTOCOL_TOOL_NAMES -> null
                    toolCalls.get() >= step.maxToolCalls -> STEP_BUDGET_EXHAUSTED_MESSAGE
                    tool == "wait_for_ui" && uiRecoveryAttempts >= MAX_UI_RECOVERY_ATTEMPTS ->
                        "This step already used its $MAX_UI_RECOVERY_ATTEMPTS bounded UI-recovery attempts."
                    else -> {
                        val gestureMs = if (tool == "gesture") plannedGestureMs(arguments) else null
                        if (gestureMs != null && gestureMs > (step.timeoutMs - elapsedMs()).coerceAtLeast(0L)) {
                            return ToolAdmission("The requested gesture duration exceeds this step's remaining execution allowance.", false, null, null)
                        }
                        val cost = if (tool == "perform_input_sequence") {
                            try {
                                val actions = parseInputSequence(arguments, spec.allowedTools)
                                plannedDurationMs = actions.sumOf { action ->
                                    action.delayMs + when (action) {
                                        is DeviceInputAction.Swipe -> action.durationMs.toLong()
                                        is DeviceInputAction.Gesture -> action.points.lastOrNull()?.tMs ?: 0L
                                        else -> 0L
                                    }
                                }
                                if (plannedDurationMs > (step.timeoutMs - elapsedMs()).coerceAtLeast(0L)) {
                                    return ToolAdmission(
                                        "The requested input sequence durations exceed this step's remaining execution allowance.",
                                        false, null, null,
                                    )
                                }
                                actions.size + 1
                            } catch (invalid: IllegalArgumentException) {
                                return ToolAdmission(invalid.message ?: "Invalid input sequence.", false, null, null)
                            }
                        } else {
                            1
                        }
                        reservedCost = cost
                        if (toolCalls.addAndGet(cost) > step.maxToolCalls) {
                            toolCalls.addAndGet(-cost)
                            STEP_BUDGET_EXHAUSTED_MESSAGE
                        } else if (spec.caseBudget?.tryDispatch(cost) == false) {
                            toolCalls.addAndGet(-cost)
                            withContext(NonCancellable) { abortLocked(StepStatus.ERROR, CASE_BUDGET_EXHAUSTED_NOTE) }
                            CASE_BUDGET_EXHAUSTED_MESSAGE
                        } else {
                            if (tool == "wait_for_ui") uiRecoveryAttempts++
                            activePaidDispatches++
                            paidDispatch = true
                            null
                        }
                    }
                }
            }
        }
        if (refusal == null) {
            spec.steps.getOrNull(index)?.let { step ->
                activity = LaneToolCall(
                    id = UUID.randomUUID().toString(),
                    caseId = spec.caseId,
                    stepId = step.id,
                    iteration = spec.iteration,
                    attempt = attempt,
                    toolName = tool,
                    argumentsPreview = argumentsPreview,
                    startedAt = env.wallClock(),
                )
            }
        }
        val identity = activity?.let { LaneStepIdentity(it.stepId, it.attempt, epoch.get()) }
        return ToolAdmission(refusal, paidDispatch, activity, identity, if (paidDispatch) reservedCost else 0)
    }

    @Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod") // Preserve identity, refunds and failure status across suspending dispatch.
    private suspend fun executeAdmittedTool(
        admission: ToolAdmission,
        initial: LaneToolCall?,
        execute: suspend () -> Any?,
    ): Any? {
        val startNanos = env.nanoTime()
        var completed = initial
        var executionStarted = false
        var reservationRefunded = false
        return try {
            val tool = initial?.toolName.orEmpty()
            val identity = admission.identity
            if (!admission.paid) {
                // Protocol tools are free, but their admission still belongs to one step attempt. Carry that
                // identity through the callback so a held finish/report cannot affect the successor.
                val result = if (identity == null) execute() else withContext(LaneDispatchIdentityElement(identity)) { execute() }
                completed = initial?.completed(
                    if (laneToolResultError(result) == null) LaneToolCallStatus.SUCCEEDED else LaneToolCallStatus.FAILED,
                    laneToolPreview(result), elapsedMs(startNanos),
                )
                return result
            }

            suspend fun refundUnstarted() {
                if (!executionStarted && !reservationRefunded) {
                    reservationRefunded = true
                    refundStaleAdmission(admission)
                }
            }
            val remainingMs = remainingExecutionMs(identity)
            val enforceAttemptDeadline = enforcesAttemptDeadline(tool, streamLane = env.session.streamGuidance != null)

            suspend fun executeWithinAdmission(): AdmittedToolResult {
                val value = if (mutatesDevice(tool)) {
                    deviceMutationLock.withLock {
                        if (!isCurrent(identity)) {
                            refundUnstarted()
                            mapOf("error" to "This step attempt ended before the device action could start; inspect the current step.")
                        } else {
                            ensureAttemptStartShot(identity)
                            if (!isCurrent(identity)) {
                                refundUnstarted()
                                mapOf("error" to "This step attempt ended before the device action could start; inspect the current step.")
                            } else {
                                executionStarted = true
                                if (identity == null) execute() else withContext(LaneDispatchIdentityElement(identity)) { execute() }
                            }
                        }
                    }
                } else {
                    executionStarted = true
                    if (identity == null) execute() else withContext(LaneDispatchIdentityElement(identity)) { execute() }
                }
                return AdmittedToolResult(value)
            }
            val outcome = if (remainingMs <= 0L) {
                null
            } else if (enforceAttemptDeadline) {
                // Cut at the allowance, and as soon as the attempt ends for any other reason: it never runs on into the next attempt.
                withTimeoutOrNull(remainingMs) { whileAttemptCurrent(identity) { executeWithinAdmission() } ?: ATTEMPT_ENDED_RESULT }
            } else {
                executeWithinAdmission()
            }
            val result = if (outcome == null || outcome === ATTEMPT_ENDED_RESULT) {
                refundUnstarted()
                outcome?.value ?: mapOf("error" to "The step execution allowance expired before this tool completed.")
            } else {
                outcome.value
            }
            result.also { result ->
                val status = if (laneToolResultError(result) == null) LaneToolCallStatus.SUCCEEDED else LaneToolCallStatus.FAILED
                completed = initial?.completed(status, laneToolPreview(result), elapsedMs(startNanos))
            }
        } catch (cancelled: CancellationException) {
            if (admission.paid && !executionStarted && !reservationRefunded) {
                reservationRefunded = true
                withContext(NonCancellable) { refundStaleAdmission(admission) }
            }
            completed = initial?.completed(LaneToolCallStatus.CANCELLED, "Cancelled while the tool was running.", elapsedMs(startNanos))
            throw cancelled
        } catch (failure: Exception) {
            completed = initial?.completed(
                LaneToolCallStatus.FAILED,
                laneToolPreview(mapOf("error" to (failure.message ?: failure::class.simpleName.orEmpty()))),
                elapsedMs(startNanos),
            )
            throw failure
        } finally {
            withContext(NonCancellable) {
                if (admission.paid) mutex.withLock { activePaidDispatches = (activePaidDispatches - 1).coerceAtLeast(0) }
                completed?.let { call -> runCatching { env.listener.toolCallFinished(call) } }
            }
        }
    }

    /**
     * Runs [block] while the attempt [identity] is current (checked every [ATTEMPT_WATCH_MS]): cancelled, with null, once it is not. A
     * caller without an identity (a direct engine callback) runs [block] as it is.
     */
    private suspend fun <T : Any> whileAttemptCurrent(identity: LaneStepIdentity?, block: suspend () -> T): T? {
        if (identity == null) return block()
        return coroutineScope {
            val work = async { block() }
            val watch = launch {
                while (isCurrent(identity)) delay(ATTEMPT_WATCH_MS)
                work.cancel()
            }
            try {
                work.await()
            } catch (cancelled: CancellationException) {
                if (!work.isCancelled || !isActive) throw cancelled
                null
            } finally {
                watch.cancel()
            }
        }
    }

    /** Refund an admission that became stale while waiting for the device lock, without touching a later step's cap. */
    private suspend fun refundStaleAdmission(admission: ToolAdmission) {
        val unused = admission.reservedCost
        if (unused <= 0) return
        spec.caseBudget?.releaseDispatch(unused)
        val identity = admission.identity ?: return
        mutex.withLock {
            if (isCurrentLocked(identity)) toolCalls.updateAndGet { current -> (current - unused).coerceAtLeast(0) }
        }
    }

    private fun LaneToolCall.completed(status: LaneToolCallStatus, preview: String, durationMs: Long): LaneToolCall = copy(
        resultPreview = preview,
        status = status,
        durationMs = durationMs,
    )

    private fun elapsedMs(startNanos: Long): Long = ((env.nanoTime() - startNanos) / NANOS_PER_MILLI).coerceAtLeast(0L)

    private fun laneToolResultError(result: Any?): Any? = (result as? Map<*, *>)?.get("error")?.takeIf { it.toString().isNotBlank() }

    // ── Starting steps ───────────────────────────────────────────────

    /** Starts step [stepIndex] (attempt 1); an index past the last step ends the sequence. */
    suspend fun begin(stepIndex: Int) = mutex.withLock { beginLocked(stepIndex) }

    /** Gives the current step a fresh timeout after a user pause. */
    fun resetStepTimer() {
        attemptStartNanos = env.nanoTime()
    }

    private suspend fun beginLocked(stepIndex: Int) {
        if (stepIndex >= spec.steps.size) {
            endLocked()
            return
        }
        index = stepIndex
        attempt = 1
        attemptNotes.clear()
        attemptHistory.clear()
        previousAttemptFailure = null
        submittedReportStepId = null
        submittedReportAttempt = 0
        submittedReportClaim = null
        submittedReportObservation = null
        startAttemptLocked()
    }

    private suspend fun startAttemptLocked() {
        attemptStartedWallMs = env.wallClock()
        attemptLogOffset = runCatching { env.session.stepLogMarker() }.getOrDefault(attemptLogOffset)
        lastKnownLogEnd = attemptLogOffset
        attemptTranscriptOffset = env.transcript?.sizeBytes ?: 0L
        attemptStartNanos = env.nanoTime()
        toolCalls.set(0)
        attemptPaidCalls.set(0)
        attemptStartShot = null
        attemptPlaybackSamples = emptyList()
        attemptToolNames.clear()
        startCaptureAttempted = false
        uiRecoveryAttempts = 0
        lastAttemptShot = null
        lastAttemptChecks = emptyList()
        observations.clear()
        submittedReportStepId = null
        submittedReportAttempt = 0
        submittedReportClaim = null
        submittedReportObservation = null
        active = true
        env.listener.stepStarted(index + 1, spec.steps[index].action, attempt)
    }

    /** How long a `gesture` call will take, or null when its arguments are not a gesture (the tool itself then explains why). */
    private fun plannedGestureMs(arguments: Map<String, Any?>): Long? = runCatching { parseGesturePoints(arguments).last().tMs }.getOrNull()

    private fun mutatesDevice(tool: String): Boolean = tool in setOf(
        "tap", "swipe", "gesture", "press_key", "open_system_panel", "rotate_device", "input_text", "launch_app", "open_url",
        "perform_input_sequence", RESET_TARGET_TOOL,
    ) || env.scripts.any { it.toolName == tool }

    /** Capture the actual current screen immediately before the attempt's first device mutation. */
    suspend fun beforeDeviceMutation() {
        deviceMutationLock.withLock { ensureAttemptStartShot() }
    }

    @Suppress("CyclomaticComplexMethod") // Start capture validates attempt identity across a suspended device read.
    private suspend fun ensureAttemptStartShot(identity: LaneStepIdentity? = null, stateLocked: Boolean = false) {
        suspend fun markCaptureStarted(): Pair<Int, Int>? {
            if (identity != null && !isCurrentLocked(identity)) return null
            if (startCaptureAttempted) return null
            startCaptureAttempted = true
            return index to attempt
        }
        val capturedFor = (if (stateLocked) markCaptureStarted() else mutex.withLock { markCaptureStarted() }) ?: return
        if (!env.evidence.screenshots && env.judge == null) return

        suspend fun resetCaptureFlag() {
            if (index == capturedFor.first && attempt == capturedFor.second && (identity == null || isCurrentLocked(identity))) {
                startCaptureAttempted = false
            }
        }
        val captured = try {
            val current = env.session.evidenceScreenshot()
            val capturedAtMs = env.wallClock()
            val path = if (env.evidence.screenshots) saveScreenshot(current, "start", capturedFor.first, capturedFor.second) else null
            val structure = captureUiStructure(spec.steps[capturedFor.first], path)
            Shot(path, current.image.bytes.takeIf { env.judge != null }, capturedAtMs, structure)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (stateLocked) resetCaptureFlag() else mutex.withLock { resetCaptureFlag() }
            }
            throw cancelled
        } catch (_: Exception) {
            null
        }

        fun saveCaptured() {
            val stillSameAttempt = index == capturedFor.first && attempt == capturedFor.second &&
                (identity == null || isCurrentLocked(identity))
            if (stillSameAttempt) attemptStartShot = captured
        }
        if (stateLocked) saveCaptured() else mutex.withLock { saveCaptured() }
    }

    private fun endLocked() {
        active = false
        ended = true
        events.trySend(SequenceEvent.Ended)
    }

    private fun elapsedMs(): Long = (env.nanoTime() - attemptStartNanos) / NANOS_PER_MILLI

    private fun playbackRelated(step: TestStep): Boolean =
        PLAYBACK_RELEVANCE.containsMatchIn(listOfNotNull(step.action, step.expected, step.precondition).joinToString(" "))

    // ── Steps the run performs itself ────────────────────────────────

    /** The current step when the RUN performs it (a manual, script or replay step), else null. Such a step is closed through the methods below. */
    val driverStep: TestStep? get() = if (ended || !active) null else spec.steps.getOrNull(index)?.takeIf { it.isDriverStep }

    /** What this sequence works with (the device, the script runner, the clock), for whoever performs its driver steps. */
    val environment: SequenceEnv get() = env

    /** Closes the current driver step as done or failed: runs [report]'s checks, judges when it has judge checks, records the result and moves on. */
    suspend fun finishDriverStep(report: DriverReport) {
        val evaluation = mutex.withLock {
            val step = driverStep ?: return@withLock null
            // A script's (or a replay's) action and deterministic checks share the step allowance. User confirmation
            // and manual waiting have their own boundary, so their post-confirmation checks start fresh.
            if (report.completion != StepCompletion.SCRIPT && report.completion != StepCompletion.REPLAY) resetStepTimer()
            val completed = evaluateLocked(report.claim, report.observation, report)
            completed ?: timeoutEvaluationLocked(step.id, index, attempt, verifyDeadline = false, submittedObservation = report.observation)
        } ?: return
        decideFlow(evaluation)
    }

    /**
     * Reports one input the run injected itself (a replay) in the current step's tool activity, like a tool call of an agent: it is
     * listed, bounded and redacted the same way. The call is already finished when this is called.
     */
    fun reportDriverToolCall(toolName: String, argumentsPreview: String, resultPreview: String, succeeded: Boolean, durationMs: Long) {
        val step = spec.steps.getOrNull(index) ?: return
        val started = LaneToolCall(
            id = UUID.randomUUID().toString(),
            caseId = spec.caseId,
            stepId = step.id,
            iteration = spec.iteration,
            attempt = attempt,
            toolName = toolName,
            argumentsPreview = argumentsPreview,
            startedAt = (env.wallClock() - durationMs).coerceAtLeast(0L),
        )
        attemptToolNames += toolName
        runCatching { env.listener.toolCallStarted(started) }
        val status = if (succeeded) LaneToolCallStatus.SUCCEEDED else LaneToolCallStatus.FAILED
        runCatching { env.listener.toolCallFinished(started.completed(status, resultPreview, durationMs)) }
    }

    /** Closes the current driver step as skipped (the tester skipped it, or the run skips manual steps) and continues with the next one. */
    suspend fun skipDriverStep(report: DriverReport) {
        mutex.withLock {
            val step = driverStep ?: return@withLock
            val evaluation = skippedEvaluationLocked(step, report.observation, report) ?: return@withLock
            settleLocked(evaluation, Flow.Next(index + 1), issue = false)
        }
    }

    /**
     * Closes the current driver step as not confirmed (a manual step nobody completed in time, or whose script could not even start):
     * recorded as a timeout that is the step's or the run's problem, never an app defect, then the step's onFailure applies.
     */
    suspend fun failDriverStep(report: DriverReport, status: StepStatus) {
        val evaluation = mutex.withLock {
            val step = driverStep ?: return@withLock null
            val shot = captureScreenshot()
            val logEnd = runCatching { env.session.logMarker() }.getOrNull().also { if (it != null) lastKnownLogEnd = it }
            val result = buildResult(step, status, null, report.observation, emptyList(), shot.path, logEnd, driver = report)
                .copy(classification = JudgeClassification.AGENT_OR_STEP_PROBLEM)
            Evaluation(step, status, result, emptyList(), index, attempt)
        } ?: return
        decideFlow(evaluation)
    }

    // ── LaneCallbacks ────────────────────────────────────────────────

    override suspend fun reportObservation(text: String) {
        reportObservation(null, text)
    }

    override suspend fun reportObservation(identity: LaneStepIdentity?, text: String): Boolean = mutex.withLock {
        if (!active || !acceptsProtocolIdentityLocked(identity)) return@withLock false
        val bounded = text.take(MAX_OBSERVATION_CHARS)
        observations += bounded
        env.transcript?.append(
            "step_observation",
            mapOf("step" to spec.steps.getOrNull(index)?.id, "attempt" to attempt, "text" to bounded),
        )
        true
    }

    override suspend fun finishStep(status: LaneStepStatus, observation: String): Map<String, Any?> =
        finishStep(null, status, observation)

    @Suppress("ReturnCount") // Distinct protocol guards refuse without settling a stale step.
    override suspend fun finishStep(identity: LaneStepIdentity?, status: LaneStepStatus, observation: String): Map<String, Any?> {
        finishRefusal()?.let { return mapOf("error" to it) }
        if (!finishing.compareAndSet(false, true)) return mapOf("error" to "finish_step is already running; wait for its answer.")
        try {
            if (mutex.withLock { activePaidDispatches > 0 }) {
                return mapOf("error" to "A device or script tool is still running; wait for its result before finishing the step.")
            }
            var timedOut = false
            var skipRefusal: String? = null
            var staleRefusal = false
            val evaluation = mutex.withLock {
                if (!acceptsProtocolIdentityLocked(identity)) {
                    staleRefusal = true
                    return@withLock null
                }
                val step = spec.steps.getOrNull(index) ?: return@withLock null
                if (status == LaneStepStatus.SKIPPED) {
                    if (!step.optional) {
                        skipRefusal = "A required step cannot be skipped."
                        return@withLock null
                    }
                    if (observation.isBlank()) {
                        skipRefusal = "Explain what you checked before skipping this optional step."
                        return@withLock null
                    }
                }
                val stepIndex = index
                val attemptNumber = attempt
                val completed = if (status == LaneStepStatus.SKIPPED) skippedEvaluationLocked(step, observation) else evaluateLocked(status, observation)
                if (completed == null) timedOut = true
                completed ?: timeoutEvaluationLocked(
                    step.id, stepIndex, attemptNumber, verifyDeadline = false,
                    submittedClaim = status.name.lowercase(), submittedObservation = observation,
                )
            }
            if (staleRefusal) return mapOf("error" to "This step attempt ended before finish_step was accepted; inspect the current step.")
            skipRefusal?.let { return mapOf("error" to it) }
            val currentEvaluation = evaluation ?: return mapOf("error" to "No step is active.")
            scheduleDeferredJudge(currentEvaluation)
            val answer = when {
                timedOut -> respond(settleTimeout(currentEvaluation, cancelAgentBeforePause = false))
                status == LaneStepStatus.SKIPPED -> {
                    val flow = mutex.withLock { settleLocked(currentEvaluation, Flow.Next(index + 1), issue = false) }
                    announceHandoff(flow)
                    respond(flow)
                }
                else -> decide(currentEvaluation)
            }
            if (!ended) holdWhilePaused()
            return answer
        } finally {
            finishing.set(false)
        }
    }

    /** Why finish_step cannot start now: the case is over, the app performs the current step itself, or the user is deciding. */
    private fun finishRefusal(): String? = when {
        ended -> overMessage()
        driverStep != null -> DRIVER_STEP_MESSAGE
        awaitingUser -> STEP_PAUSED_MESSAGE
        else -> null
    }

    private suspend fun decide(evaluation: Evaluation): Map<String, Any?> {
        val flow = decideFlow(evaluation) ?: return mapOf("error" to overMessage())
        announceHandoff(flow)
        return respond(flow)
    }

    /** Where the sequence goes after [evaluation]: the next step on a pass, a retry, or what the step's onFailure says. Null when the step is stale. */
    private suspend fun decideFlow(evaluation: Evaluation): Flow? {
        if (!mutex.withLock { isCurrentLocked(evaluation) }) return null
        val step = evaluation.step
        if (evaluation.status == StepStatus.PASS) return mutex.withLock { settleLocked(evaluation, Flow.Next(index + 1), issue = false) }
        if (canRetryStep(evaluation, timeout = evaluation.status == StepStatus.TIMEOUT)) {
            return mutex.withLock { retryLocked(evaluation) }
        }
        return when (step.onFailure) {
            OnFailure.PAUSE_FOR_USER -> pauseFlow(evaluation)
            OnFailure.STOP_CASE -> mutex.withLock { settleLocked(evaluation, Flow.End, issue = false) }
            OnFailure.CONTINUE -> mutex.withLock { settleLocked(evaluation, Flow.Next(index + 1), issue = false) }
            OnFailure.CREATE_ISSUE_AND_CONTINUE -> mutex.withLock { settleLocked(evaluation, Flow.Next(index + 1), issue = true) }
        }
    }

    private fun canRetryStep(evaluation: Evaluation, timeout: Boolean): Boolean {
        if (spec.caseBudget?.exhausted() == true) return false
        if (evaluation.status !in setOf(StepStatus.FAIL, StepStatus.BLOCKED, StepStatus.TIMEOUT) || evaluation.result.automaticRetryExcluded) return false
        // Execution timeouts opt into reruns only through an explicit positive run-level override.
        if (timeout && (env.stepRetriesOverride ?: 0) <= 0) return false
        val manualTesterStep = evaluation.step.kind == StepKind.MANUAL && evaluation.result.completedBy != StepCompletion.SCRIPT
        if (manualTesterStep) return false
        val retries = env.stepRetriesOverride ?: evaluation.step.retries
        return attempt < retries + 1
    }

    /**
     * The agent's finish_step moved the sequence onto a step the run performs itself: make the agent's gateway stale and tell the lane
     * driver, which then closes that agent run, performs the step and starts a new agent run at the next agent step.
     */
    private fun announceHandoff(flow: Flow) {
        if (flow is Flow.Next && driverStep != null) {
            epoch.incrementAndGet()
            events.trySend(SequenceEvent.Moved(flow.index))
        }
    }

    /** Pause all: the step is recorded, the next one started; the agent hears about it only once the run is resumed. */
    private suspend fun holdWhilePaused() {
        val gate = env.pauseGate ?: return
        if (!gate.isPaused) return
        awaitingUser = true
        try {
            gate.awaitResumed()
        } finally {
            awaitingUser = false
        }
        resetStepTimer()
    }

    private fun overMessage(): String = if (spec.setup) SETUP_OVER_MESSAGE else CASE_OVER_MESSAGE

    /** Turns the outcome of a settled step into the tool answer. The next step has already been started. */
    private fun respond(flow: Flow): Map<String, Any?> = when (flow) {
        Flow.End -> mapOf("result" to "case_finished", "message" to overMessage())
        is Flow.Next ->
            if (driverStep != null) {
                mapOf("result" to "handoff", "message" to HANDOFF_MESSAGE)
            } else {
                mapOf("result" to "next_step", "message" to "Recorded. Continue with the next step.", "step" to stepMap())
            }
        Flow.Redo -> mapOf(
            "result" to "redo",
            "message" to "Attempt ${attempt - 1} did not pass. Inspect the current screen before acting because the previous action may " +
                "have succeeded even if verification failed. Do not blindly repeat a toggle. This is attempt $attempt.",
            "step" to stepMap(),
        ) + previousAttemptFailure?.let { untrustedData("previous_attempt_result", it) }.orEmpty()
    }

    private fun stepMap(): Map<String, Any?> {
        val brief = brief() ?: return emptyMap()
        return mapOf(
            "stepNumber" to brief.stepNumber,
            "stepCount" to brief.stepCount,
            "action" to brief.action,
            "expected" to brief.expected,
            "intent" to brief.intent,
            "precondition" to brief.precondition,
            "optional" to brief.optional,
            "condition" to brief.condition,
            "attempt" to brief.attempt,
        ) + brief.exampleMetadata() + brief.recordedGestureContext() + brief.optionalGuidance()
    }

    // ── Evaluating a step ────────────────────────────────────────────

    /** A condition-unmet optional action advances without checks, judging, retries or a screenshot capture. */
    private suspend fun skippedEvaluationLocked(step: TestStep, observation: String, driver: DriverReport? = null): Evaluation? {
        if (!active || ended) return null
        val logEnd = runCatching { env.session.logMarker() }.getOrNull().also { if (it != null) lastKnownLogEnd = it }
        val reported = (observations + observation).filter(String::isNotBlank).joinToString("\n")
        val result = buildResult(step, StepStatus.SKIPPED, "skipped".takeIf { driver == null }, reported, emptyList(), null, logEnd, driver = driver)
        return Evaluation(step, StepStatus.SKIPPED, result, emptyList(), index, attempt)
    }

    /** Called only after releasing [mutex]; a full queue may wait without blocking worker callbacks. */
    @Suppress("TooGenericExceptionCaught") // A deferred judge failure becomes inconclusive and never interrupts case execution.
    private suspend fun scheduleDeferredJudge(evaluation: Evaluation) {
        val frozen = evaluation.deferredJudge ?: return
        val work = DeferredJudgeWork(evaluation, frozen, env.nanoTime())
        deferredJudges += work
        env.transcript?.append(
            "deferred_judgment_queued",
            mapOf(
                "caseId" to spec.caseId, "iteration" to spec.iteration, "caseAttempt" to spec.caseAttempt,
                "stepId" to frozen.site.stepId, "stepAttempt" to frozen.site.attempt,
                "schedule" to env.judgeTiming.name.lowercase(),
            ),
        )
        if (env.judgeTiming == JudgeTiming.BACKGROUND) {
            if (deferredWorker == null) {
                deferredWorker = deferredScope.launch {
                    for (queued in deferredQueue) {
                        try {
                            queued.result.complete(evaluateFrozenJudge(queued.frozen, background = true, queuedAtNanos = queued.queuedAtNanos))
                            releaseDeferredEvidence(queued)
                        } catch (stop: CancellationException) {
                            queued.result.cancel(stop)
                            releaseDeferredEvidence(queued)
                            throw stop
                        } catch (failure: Exception) {
                            releaseDeferredEvidence(queued)
                            queued.result.complete(
                                JudgementOutcome(
                                    StepJudgement(
                                        verdict = JudgeVerdict.INCONCLUSIVE,
                                        judgedAt = env.wallClock(),
                                        error = "The judge failed: ${failure.message ?: failure::class.simpleName}",
                                    ),
                                    null,
                                ),
                            )
                        }
                    }
                }
            }
            // Backpressure is applied here, after the sequence lock has been released.
            deferredQueue.send(work)
        }
    }

    private fun releaseDeferredEvidence(work: DeferredJudgeWork) {
        val frozen = work.frozen
        if (!frozen.evidenceReleased.compareAndSet(false, true)) return
        frozen.evidence = null
        if (frozen.retainedBytes > 0L) deferredEvidenceBytes.addAndGet(-frozen.retainedBytes)
        work.evaluation.deferredJudge = null
    }

    private fun shouldCreateDeferredIssue(status: StepStatus, onFailure: OnFailure): Boolean =
        status in setOf(StepStatus.FAIL, StepStatus.BLOCKED) && onFailure == OnFailure.CREATE_ISSUE_AND_CONTINUE

    private fun isPendingAttempt(attempt: StepAttemptRecord, step: StepResult, attemptNumber: Int): Boolean =
        attempt.caseId == step.caseId && attempt.iteration == step.iteration && attempt.caseAttempt == step.caseAttempt &&
            attempt.stepId == step.stepId && attempt.attempt == attemptNumber && attempt.verificationState == VerificationState.PENDING

    /** The sentence a settled deferred verdict adds to the step's note; it names a disagreement between the agent and the judge. */
    private fun deferredVerdictNote(frozen: FrozenJudge, judgement: StepJudgement): String {
        val agentSaid = frozen.claim.takeIf { frozen.driver == null }
        return when {
            frozen.advisory -> advisoryJudgeNote(judgement)
            judgement.verdict == JudgeVerdict.PASS && agentSaid != null && agentSaid != LaneStepStatus.PASS -> JUDGE_PASSED_AGENT_FAIL_NOTE
            judgement.verdict == JudgeVerdict.PASS -> "Independent judge confirmed the expected result."
            judgement.verdict == JudgeVerdict.FAIL && agentSaid == LaneStepStatus.PASS -> JUDGE_FAILED_AGENT_PASS_NOTE
            judgement.verdict == JudgeVerdict.FAIL -> "Independent judge failed the expected result."
            else -> "Independent judgment was inconclusive; verification remains unresolved."
        }
    }

    @Suppress("CyclomaticComplexMethod") // One identity-guarded update must settle either the current or an earlier retry record atomically.
    private fun applyDeferredOutcome(work: DeferredJudgeWork, outcome: JudgementOutcome) {
        val judgement = outcome.judgement ?: return
        val frozen = work.frozen
        val currentIndex = recorded.indexOfFirst { row ->
            row.caseId == spec.caseId && row.iteration == spec.iteration && row.caseAttempt == spec.caseAttempt &&
                row.stepId == frozen.step.id
        }
        if (currentIndex < 0) return
        val old = recorded[currentIndex]
        val verification = when (judgement.verdict) {
            JudgeVerdict.PASS -> VerificationState.VERIFIED
            JudgeVerdict.FAIL -> VerificationState.FAILED
            JudgeVerdict.INCONCLUSIVE -> VerificationState.INCONCLUSIVE
        }

        fun noteFor(existing: String?) = listOfNotNull(
            existing?.replace(VERIFICATION_PENDING_NOTE, "")?.trim()?.takeIf(String::isNotEmpty),
            deferredVerdictNote(frozen, judgement),
            judgement.error,
        ).joinToString(" ")
        val updated: StepResult
        if (old.attempts == frozen.attemptNumber && old.verificationState == VerificationState.PENDING) {
            val checks = if (frozen.advisory) old.checks else applyJudgementToChecks(old.checks, judgement)
            val base = old.executionStatus ?: old.status
            val settled = settleWithJudge(base, judgement, requiresVerdict = false, inconclusivePolicy = env.judgeInconclusivePolicy)
            updated = old.copy(
                status = settled.status,
                checks = checks,
                judge = judgement,
                judgeInconclusive = judgement.verdict == JudgeVerdict.INCONCLUSIVE && !frozen.advisory,
                executionStatus = base,
                verificationState = verification,
                judgeQueueWaitMs = outcome.queueWaitNanos?.div(NANOS_PER_MILLI),
                judgmentDurationMs = outcome.durationNanos?.div(NANOS_PER_MILLI),
                issueRequested = old.issueRequested || shouldCreateDeferredIssue(settled.status, frozen.step.onFailure),
                note = noteFor(old.note),
                attemptHistory = old.attemptHistory.map { attempt ->
                    if (isPendingAttempt(attempt, old, frozen.attemptNumber)) {
                        attempt.copy(
                            status = settled.status,
                            checks = checks,
                            judge = judgement,
                            judgeUsage = judgement.usage,
                            executionStatus = base,
                            verificationState = verification,
                            judgeQueueWaitMs = outcome.queueWaitNanos?.div(NANOS_PER_MILLI),
                            judgmentDurationMs = outcome.durationNanos?.div(NANOS_PER_MILLI),
                        )
                    } else {
                        attempt
                    }
                },
            )
        } else {
            val historyIndex = old.attemptHistory.indexOfFirst { attempt ->
                attempt.caseId == old.caseId && attempt.iteration == old.iteration && attempt.caseAttempt == old.caseAttempt &&
                    attempt.stepId == old.stepId && attempt.attempt == frozen.attemptNumber && attempt.verificationState == VerificationState.PENDING
            }
            if (historyIndex < 0) return
            val attempt = old.attemptHistory[historyIndex]
            val checks = if (frozen.advisory) attempt.checks else applyJudgementToChecks(attempt.checks, judgement)
            val base = attempt.executionStatus ?: attempt.status
            val settled = settleWithJudge(base, judgement, requiresVerdict = false, inconclusivePolicy = env.judgeInconclusivePolicy)
            updated = old.copy(
                attemptHistory = old.attemptHistory.mapIndexed { index, saved ->
                    if (index == historyIndex) {
                        saved.copy(
                            status = settled.status,
                            checks = checks,
                            judge = judgement,
                            judgeUsage = judgement.usage,
                            executionStatus = base,
                            verificationState = verification,
                            judgeQueueWaitMs = outcome.queueWaitNanos?.div(NANOS_PER_MILLI),
                            judgmentDurationMs = outcome.durationNanos?.div(NANOS_PER_MILLI),
                        )
                    } else {
                        saved
                    }
                },
            )
        }
        val finalized = updated.copy(
            flaky = updated.status == StepStatus.PASS && updated.attemptHistory.dropLast(1).any { it.status != StepStatus.PASS },
        )
        recorded[currentIndex] = finalized
        work.evaluation.result = finalized
        env.listener.stepUpdated(finalized)
        env.transcript?.append(
            "deferred_judgment_applied",
            mapOf(
                "caseId" to old.caseId, "iteration" to old.iteration, "caseAttempt" to old.caseAttempt,
                "stepId" to old.stepId, "stepAttempt" to frozen.attemptNumber,
                "verificationState" to verification.name,
                "attemptIsFinal" to (old.attempts == frozen.attemptNumber),
            ),
        )
    }

    private suspend fun evaluateLocked(claim: LaneStepStatus, observation: String, driver: DriverReport? = null): Evaluation? {
        if (!active || ended) return null
        val step = spec.steps[index]
        val evaluationStart = env.nanoTime()
        val submittedObservation = (observations + observation).filter(String::isNotBlank).joinToString("\n").take(MAX_OBSERVATION_CHARS)
        submittedReportStepId = step.id
        submittedReportAttempt = attempt
        submittedReportClaim = claimText(claim, driver)
        submittedReportObservation = submittedObservation
        env.transcript?.append(
            "step_report_submitted",
            mapOf(
                "step" to step.id,
                "stepNumber" to index + 1,
                "attempt" to attempt,
                "source" to if (driver == null) "agent" else "driver",
                "claim" to claim.name.lowercase(),
                "observation" to submittedObservation,
                "finalObservation" to observation.take(MAX_OBSERVATION_CHARS),
                "reportedObservations" to observations.toList(),
            ),
        )
        val remaining = (step.timeoutMs - elapsedMs()).coerceAtLeast(0L)
        val actionEvidence = collectActionEvidence(step, driver, evaluationStart, remaining) ?: return null
        val executionCompletedAtMs = env.wallClock()
        val judgeRequested = shouldJudge(env.judgeMode, step, claim, actionEvidence.automaticFailed) &&
            (env.judgeRequested || env.judge != null)
        val canDefer = judgeRequested && driver == null && !spec.setup && !hasJudgeChecks(step) &&
            step.onFailure != OnFailure.PAUSE_FOR_USER && env.judgeTiming != JudgeTiming.INLINE
        if (canDefer) {
            val frozen = freezeDeferredJudge(step, claim, driver, submittedObservation, actionEvidence, executionCompletedAtMs)
            val provisional = settleEvaluation(
                step, claim, driver, submittedObservation, actionEvidence, null,
                executionCompletedAtMs = executionCompletedAtMs,
            )
            appendStepTiming(step, actionEvidence.evidenceNanos, actionEvidence.checksNanos, null, executionCompletedAtMs)
            provisional.deferredJudge = frozen
            provisional.result = provisional.result.copy(
                executionStatus = provisional.result.status,
                verificationState = VerificationState.PENDING,
            )
            return provisional
        }
        val judgeOutcome = evaluateJudgement(step, claim, driver, actionEvidence)
        val verificationCompletedAtMs = env.wallClock().takeIf { judgeOutcome.judgement != null }
        appendStepTiming(
            step,
            actionEvidence.evidenceNanos,
            actionEvidence.checksNanos,
            judgeOutcome.durationNanos,
            executionCompletedAtMs,
            verificationCompletedAtMs,
            judgeOutcome.queueWaitNanos,
        )
        return settleEvaluation(
            step,
            claim,
            driver,
            submittedObservation,
            actionEvidence,
            judgeOutcome.judgement,
            judgeOutcome.queueWaitNanos,
            judgeOutcome.durationNanos,
            executionCompletedAtMs,
        )
    }

    private suspend fun collectActionEvidence(
        step: TestStep,
        driver: DriverReport?,
        evaluationStart: Long,
        remainingMs: Long,
    ): ActionEvidence? = withTimeoutOrNull(remainingMs) {
        if (!startCaptureAttempted) ensureAttemptStartShot(stateLocked = true)
        lastAttemptChecks = emptyList()
        attemptPlaybackSamples = emptyList()
        val samples = mutableListOf<Shot>()
        if (playbackRelated(step) && (env.judge != null || env.evidence.screenshots)) {
            repeat(PLAYBACK_SAMPLE_COUNT) { sampleIndex ->
                if (sampleIndex > 0) delay(PLAYBACK_SAMPLE_INTERVAL_MS)
                samples += captureScreenshot("sample-${sampleIndex + 1}")
                // Keep every successful sample immediately. If the next delay/capture reaches the
                // execution deadline, timeout and retry evidence still retain the frames already taken.
                attemptPlaybackSamples = samples.toList()
            }
        }
        val shot = samples.lastOrNull() ?: captureScreenshot()
        val evidenceDone = env.nanoTime()
        val checksStarted = env.nanoTime()
        val automatic = checks.evaluateAll(
            driver?.checks ?: step.checks, attemptLogOffset,
            onProgress = ::retainCheckResult, onResult = ::retainCheckResult,
        )
        val automaticFailed = automatic.any { it.status == CheckStatus.FAIL || it.status == CheckStatus.ERROR }
        val checksDone = env.nanoTime()
        val logEnd = runCatching { env.session.logMarker() }.getOrNull().also { if (it != null) lastKnownLogEnd = it }
        ActionEvidence(
            shot,
            samples.toList(),
            automatic,
            automaticFailed,
            logEnd,
            evidenceDone - evaluationStart,
            checksDone - checksStarted,
        )
    }

    private fun retainCheckResult(result: CheckResult) {
        lastAttemptChecks = lastAttemptChecks.filterNot { it.checkId == result.checkId } + result
    }

    private fun freezeDeferredJudge(
        step: TestStep,
        claim: LaneStepStatus,
        driver: DriverReport?,
        submittedObservation: String,
        actionEvidence: ActionEvidence,
        executionCompletedAtMs: Long,
        advisory: Boolean = false,
    ): FrozenJudge {
        val images = listOfNotNull(actionEvidence.shot.jpeg, attemptStartShot?.jpeg) + actionEvidence.samples.mapNotNull { it.jpeg }
        val bytes = images.sumOf { it.size.toLong() }
        val hasImages = images.isNotEmpty()
        val retainImages = hasImages && reserveDeferredEvidence(bytes)
        val unavailable = when {
            hasImages && !retainImages ->
                "The per-case deferred evidence limit of ${MAX_DEFERRED_EVIDENCE_BYTES / BYTES_PER_MEBIBYTE} MiB was reached; " +
                    "independent verification is inconclusive."
            else -> null
        }
        return FrozenJudge(
            step = step,
            stepIndex = index,
            attemptNumber = attempt,
            claim = claim,
            driver = driver,
            submittedObservation = submittedObservation,
            evidence = judgeEvidence(
                step, actionEvidence.checks, actionEvidence.shot, actionEvidence.logEnd, actionEvidence.samples, includeImages = retainImages,
            ),
            site = JudgeSite(spec.caseId, spec.evidencePrefix, step.id, index + 1, attempt, spec.iteration, spec.caseAttempt),
            unavailableReason = unavailable,
            retainedBytes = bytes.takeIf { retainImages } ?: 0L,
            executionCompletedAtMs = executionCompletedAtMs,
            advisory = advisory,
        )
    }

    private fun reserveDeferredEvidence(bytes: Long): Boolean {
        while (true) {
            val current = deferredEvidenceBytes.get()
            if (current + bytes > MAX_DEFERRED_EVIDENCE_BYTES) return false
            if (deferredEvidenceBytes.compareAndSet(current, current + bytes)) return true
        }
    }

    private suspend fun evaluateJudgement(
        step: TestStep,
        claim: LaneStepStatus,
        driver: DriverReport?,
        evidence: ActionEvidence,
    ): JudgementOutcome {
        val requested = judgeable(step, driver) && shouldJudge(env.judgeMode, step, claim, evidence.automaticFailed)
        if (!requested || (!env.judgeRequested && env.judge == null)) return JudgementOutcome(null, null)
        val frozen = FrozenJudge(
            step,
            index,
            attempt,
            claim,
            driver,
            submittedObservation = "",
            evidence = judgeEvidence(step, evidence.checks, evidence.shot, evidence.logEnd, evidence.samples),
            site = JudgeSite(spec.caseId, spec.evidencePrefix, step.id, index + 1, attempt, spec.iteration, spec.caseAttempt),
        )
        val outcome = evaluateFrozenJudge(frozen, background = false)
        return outcome
    }

    private suspend fun evaluateFrozenJudge(
        frozen: FrozenJudge,
        background: Boolean,
        queuedAtNanos: Long = env.nanoTime(),
    ): JudgementOutcome {
        val queuedAt = queuedAtNanos
        var started = queuedAt
        val evaluate: suspend () -> JudgementOutcome = {
            started = env.nanoTime()
            val judgement = if (frozen.unavailableReason != null) {
                StepJudgement(verdict = JudgeVerdict.INCONCLUSIVE, judgedAt = env.wallClock(), error = frozen.unavailableReason)
            } else if (env.judgeRequested && env.judge == null) {
                StepJudgement(
                    verdict = JudgeVerdict.INCONCLUSIVE,
                    judgedAt = env.wallClock(),
                    error = "The configured judge could not be prepared; independent verification is unavailable.",
                )
            } else {
                withTimeoutOrNull(JUDGE_TIMEOUT_MS) {
                    judgeAttempt(frozen.site, checkNotNull(frozen.evidence), reportUsage = !background)
                } ?: StepJudgement(
                    verdict = JudgeVerdict.INCONCLUSIVE,
                    judgedAt = env.wallClock(),
                    error = "The judge did not answer within ${JUDGE_TIMEOUT_MS / 1_000} s.",
                )
            }
            JudgementOutcome(judgement, env.nanoTime() - started, (started - queuedAt).coerceAtLeast(0L))
        }
        val outcome = if (background) {
            env.judgeLimiter.background(laneId = env.laneId, block = evaluate)
        } else {
            env.judgeLimiter.inline(laneId = env.laneId, block = evaluate)
        }
        env.transcript?.append(
            if (background) "deferred_judgment_finished" else "inline_judgment_finished",
            mapOf(
                "caseId" to frozen.site.caseId,
                "iteration" to frozen.site.iteration,
                "caseAttempt" to frozen.site.caseAttempt,
                "stepId" to frozen.site.stepId,
                "stepNumber" to frozen.site.stepNumber,
                "stepAttempt" to frozen.site.attempt,
                "executionCompletedAtMs" to frozen.executionCompletedAtMs,
                "verificationCompletedAtMs" to outcome.judgement?.judgedAt,
                "queueWaitMs" to ((outcome.queueWaitNanos ?: 0L) / NANOS_PER_MILLI),
                "judgmentMs" to (outcome.durationNanos ?: 0L) / NANOS_PER_MILLI,
                "verification" to outcome.judgement?.verdict?.name?.lowercase(),
                "evidenceUnavailableReason" to frozen.unavailableReason,
            ),
        )
        return outcome
    }

    @Suppress("CyclomaticComplexMethod") // Execution outcome, verification state, and user-facing note are settled as one result.
    private suspend fun settleEvaluation(
        step: TestStep,
        claim: LaneStepStatus,
        driver: DriverReport?,
        submittedObservation: String,
        actionEvidence: ActionEvidence,
        judgement: StepJudgement?,
        judgeQueueWaitNanos: Long? = null,
        judgmentDurationNanos: Long? = null,
        executionCompletedAtMs: Long? = null,
    ): Evaluation {
        val results = applyJudgementToChecks(actionEvidence.checks, judgement)
        val failed = results.filter { it.status == CheckStatus.FAIL || it.status == CheckStatus.ERROR }
        val base = deterministicBaseStatus(claim, failed.isNotEmpty())
        val executionStatus = deterministicBaseStatus(claim, actionEvidence.automaticFailed)
        val settled = settleWithJudge(
            base,
            judgement,
            requiresVerdict = hasJudgeChecks(step),
            inconclusivePolicy = env.judgeInconclusivePolicy,
        )
        if (driver == null && judgement != null && base == StepStatus.PASS && settled.status == StepStatus.FAIL) {
            attemptNotes += JUDGE_FAILED_AGENT_PASS_NOTE
        }
        val unresolved = hasJudgeChecks(step) && (judgement == null || judgement.verdict == JudgeVerdict.INCONCLUSIVE)
        val judgeRequested = judgeable(step, driver) && shouldJudge(env.judgeMode, step, claim, actionEvidence.automaticFailed) &&
            (env.judgeRequested || env.judge != null)
        val verificationNote = when {
            judgement?.verdict == JudgeVerdict.PASS && driver == null && claim != LaneStepStatus.PASS -> JUDGE_PASSED_AGENT_FAIL_NOTE
            judgement?.verdict == JudgeVerdict.PASS -> "Independent judge confirmed the expected result."
            judgement?.verdict == JudgeVerdict.INCONCLUSIVE && settled.status == StepStatus.PASS ->
                "Independent judgment was inconclusive; the execution pass was retained by policy. Verification remains unresolved."
            judgement?.verdict == JudgeVerdict.INCONCLUSIVE && settled.status == StepStatus.BLOCKED ->
                "Independent judgment was inconclusive; the run policy blocks this pass. Verification remains unresolved."
            judgement == null && judgeRequested -> VERIFICATION_PENDING_NOTE
            judgement == null && settled.status == StepStatus.PASS && driver?.completion == StepCompletion.REPLAY ->
                "Recorded input was injected and deterministic checks passed; the expected screen result was not independently judged."
            judgement == null && settled.status == StepStatus.PASS ->
                "Passed by the agent and deterministic checks; no independent judge was requested."
            else -> null
        }
        val result = buildResult(
            step, settled.status, claimText(claim, driver), submittedObservation, results, actionEvidence.shot.path, actionEvidence.logEnd, judgement,
            settled.inconclusive, driver, startScreenshotPath = attemptStartShot?.path,
            sampleScreenshotPaths = actionEvidence.samples.mapNotNull { it.path },
            executionCompletedAtMs = executionCompletedAtMs,
        )
            .let { result ->
                result.copy(
                    executionStatus = executionStatus,
                    verificationState = when {
                        !judgeRequested -> VerificationState.NOT_REQUESTED
                        judgement == null -> VerificationState.PENDING
                        judgement.verdict == JudgeVerdict.PASS -> VerificationState.VERIFIED
                        judgement.verdict == JudgeVerdict.FAIL -> VerificationState.FAILED
                        else -> VerificationState.INCONCLUSIVE
                    },
                    note = listOfNotNull(result.note, verificationNote).joinToString(" ").ifBlank { null },
                    judgeQueueWaitMs = judgeQueueWaitNanos?.div(NANOS_PER_MILLI),
                    judgmentDurationMs = judgmentDurationNanos?.div(NANOS_PER_MILLI),
                )
            }
            .let {
                if (!unresolved) it else it.copy(
                    note = listOfNotNull(
                        it.note,
                        if (settled.status == StepStatus.BLOCKED) "Explicit judge checks remain unresolved; the step is blocked."
                        else "Explicit judge checks remain unresolved; deterministic failures still determine the step result.",
                    ).joinToString(" "),
                )
            }
        return Evaluation(step, settled.status, result, failed.map { it.checkId }, index, attempt)
    }

    /** Execution evidence/check work shares the step allowance; the independent judge duration is recorded separately. */
    private fun appendStepTiming(
        step: TestStep,
        evidenceNanos: Long,
        checksNanos: Long,
        judgeNanos: Long?,
        executionCompletedAtMs: Long,
        verificationCompletedAtMs: Long? = null,
        queueWaitNanos: Long? = null,
    ) {
        val transcript = env.transcript ?: return
        val evidenceMs = evidenceNanos / NANOS_PER_MILLI
        val checksMs = checksNanos / NANOS_PER_MILLI
        val judgeMs = judgeNanos?.let { it / NANOS_PER_MILLI }
        val queueWaitMs = queueWaitNanos?.div(NANOS_PER_MILLI)
        val executionDurationMs = (executionCompletedAtMs - attemptStartedWallMs).coerceAtLeast(0L)
        transcript.append(
            "finish_step_timing",
            mapOf(
                "step" to step.id,
                "stepNumber" to index + 1,
                "attempt" to attempt,
                "intent" to step.intent.wire,
                "evidenceCaptureMs" to evidenceMs,
                "deterministicChecksMs" to checksMs,
                "judgeMs" to judgeMs,
                "evidenceAndChecksMs" to evidenceMs + checksMs,
                "executionDurationMs" to executionDurationMs,
                "queueWaitMs" to queueWaitMs,
                "verificationDurationMs" to judgeMs,
                "totalMs" to (executionDurationMs + (queueWaitMs ?: 0L) + (judgeMs ?: 0L)),
                "executionCompletedAtMs" to executionCompletedAtMs,
                "verificationCompletedAtMs" to verificationCompletedAtMs,
                "startCapturedAtMs" to attemptStartShot?.capturedAtMs,
                "endCapturedAtMs" to lastAttemptShot?.capturedAtMs,
                "playbackEvidenceRequired" to playbackRelated(step),
                "playbackSampleCount" to attemptPlaybackSamples.size,
                "playbackSamples" to attemptPlaybackSamples.mapIndexed { sampleIndex, shot ->
                    mapOf("moment" to "sample_${sampleIndex + 1}", "capturedAtMs" to shot.capturedAtMs, "screenshotPath" to shot.path)
                },
            ),
        )
    }

    /**
     * A manual or script step is only judged for the judge checks it is evaluated with: a tester's "failed" or a script's
     * verdict needs no second opinion. A REPLAY step is the opposite: the run only injected input, so what it did to the screen is
     * judged exactly like an AI step's (the run's judge mode and the step's judge checks).
     */
    private fun judgeable(step: TestStep, driver: DriverReport?): Boolean =
        driver == null || driver.completion == StepCompletion.REPLAY ||
            (driver.checks ?: step.checks).any { it is StepCheck.ScreenJudge || it is StepCheck.AskJudge }

    /** What the agent said about the step; nobody said anything about a step the run performed. */
    private fun claimText(claim: LaneStepStatus, driver: DriverReport?): String? = claim.name.lowercase().takeIf { driver == null }

    private fun deterministicBaseStatus(claim: LaneStepStatus, hasFailures: Boolean): StepStatus = when {
        claim == LaneStepStatus.PASS && !hasFailures -> StepStatus.PASS
        hasFailures -> StepStatus.FAIL
        claim == LaneStepStatus.BLOCKED -> StepStatus.BLOCKED
        else -> StepStatus.FAIL
    }

    /** Runs only frozen evidence; no mutable current-step or conversation state is read here. */
    @Suppress("TooGenericExceptionCaught") // A judge must never decide the step by throwing; whatever it throws is inconclusive.
    private suspend fun judgeAttempt(site: JudgeSite, evidence: JudgeEvidence, reportUsage: Boolean): StepJudgement {
        val judge = env.judge ?: return StepJudgement(
            verdict = JudgeVerdict.INCONCLUSIVE,
            judgedAt = env.wallClock(),
            error = "The configured judge could not be prepared; independent verification is unavailable.",
        )
        return try {
            if (judge is UsageReportingStepJudge) {
                val usageReporter: (AiUsageStats) -> Unit = if (reportUsage) env.listener::judgeUsage else { _ -> }
                judge.judge(site, evidence, usageReporter)
            } else {
                val judgement = judge.judge(site, evidence)
                if (reportUsage) judgement.usage?.let(env.listener::judgeUsage)
                judgement
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            StepJudgement(
                verdict = JudgeVerdict.INCONCLUSIVE, judgedAt = env.wallClock(),
                error = "The judge failed: ${failure.message ?: failure::class.simpleName}",
            )
        }
    }

    private fun judgeEvidence(
        step: TestStep,
        automatic: List<CheckResult>,
        shot: Shot,
        logEnd: Long?,
        samples: List<Shot>,
        includeImages: Boolean = true,
    ): JudgeEvidence {
        val start = attemptLogOffset
        val logSource = env.session.logSource
        val startShot = attemptStartShot
        val endImage = shot.jpeg?.takeIf { includeImages }
        val startImage = startShot?.jpeg?.takeIf { includeImages }
        val frozenSamples = samples.map { sample ->
            Triple(sample.capturedAtMs, sample.jpeg?.takeIf { includeImages }, sample.path)
        }
        val lane = JudgeLaneEvidence(
            label = JUDGE_LANE_LABEL,
            laneId = "",
            deterministic = deterministicOnly(automatic),
            screenshot = { endImage?.let { JudgeImage(it, SCREEN_MIME_TYPE) } },
            log = { offset, limit -> withContext(Dispatchers.IO) { readStepLogSlice(logSource, start, logEnd, offset, limit) } },
            logBytes = logEnd?.minus(start),
            startScreenshot = { startImage?.let { JudgeImage(it, SCREEN_MIME_TYPE) } },
            startScreenshotCapturedAtMs = startShot?.capturedAtMs,
            screenshotCapturedAtMs = shot.capturedAtMs,
            startUiStructure = startShot?.uiStructure,
            endUiStructure = shot.uiStructure,
            targetKind = env.session.streamGuidance?.kind,
            samples = frozenSamples.mapIndexed { index, sample ->
                JudgeScreenshotSample(index + 1, sample.first) { sample.second?.let { JudgeImage(it, SCREEN_MIME_TYPE) } }
            },
        )
        return JudgeEvidence(
            spec.caseName, index + 1, spec.steps.size, step.action, step.expected, judgeChecksOf(step), step.examples, listOf(lane),
            step.intent, step.precondition,
            attemptIdentity = JudgeAttemptIdentity(spec.caseId, spec.iteration, spec.caseAttempt, step.id, attempt),
            optional = step.optional,
            condition = step.condition,
        )
    }

    @Suppress("LongParameterList") // Preserve each independent source needed to build a saved step result without a mutable builder.
    private suspend fun buildResult(
        step: TestStep,
        status: StepStatus,
        claim: String?,
        observation: String,
        results: List<CheckResult>,
        screenshotPath: String?,
        knownLogEnd: Long? = null,
        judgement: StepJudgement? = null,
        judgeInconclusive: Boolean = false,
        driver: DriverReport? = null,
        startScreenshotPath: String? = attemptStartShot?.path,
        sampleScreenshotPaths: List<String> = emptyList(),
        executionCompletedAtMs: Long? = null,
    ): StepResult {
        val logEnd = knownLogEnd ?: runCatching { env.session.logMarker() }.getOrNull()
        return StepResult(
            stepId = step.id,
            stepNumber = index + 1,
            action = step.action,
            expected = step.expected,
            setup = spec.setup,
            status = status,
            attempts = attempt,
            agentClaim = claim,
            observation = observation,
            checks = results,
            screenshotPath = screenshotPath,
            logStartOffset = attemptLogOffset,
            logEndOffset = logEnd,
            transcriptStartOffset = attemptTranscriptOffset,
            transcriptEndOffset = env.transcript?.sizeBytes,
            startedAt = attemptStartedWallMs,
            durationMs = ((executionCompletedAtMs ?: env.wallClock()) - attemptStartedWallMs).coerceAtLeast(0L),
            note = (attemptNotes + listOfNotNull(driver?.note)).takeIf { it.isNotEmpty() }?.joinToString(" "),
            judge = judgement,
            judgeInconclusive = judgeInconclusive,
            kind = step.kind,
            completedBy = driver?.completion,
            manualCompletion = step.manualCompletion.takeIf { step.kind == StepKind.MANUAL },
            startScreenshotPath = startScreenshotPath,
            sampleScreenshotPaths = sampleScreenshotPaths,
            executionStatus = status,
            caseId = spec.caseId,
            iteration = spec.iteration,
            caseAttempt = spec.caseAttempt,
            automaticRetryExcluded = driver?.retryable == false,
        )
    }

    /**
     * Takes the screen: saved as evidence when asked for (path relative to the run folder) and kept in memory for the judge
     * (which needs it even when screenshots are not kept as evidence). Never fails the step.
     */
    @Suppress("TooGenericExceptionCaught") // Evidence is best effort: whatever adb throws must not decide a step's outcome.
    private suspend fun captureScreenshot(suffix: String? = null): Shot {
        val keep = env.evidence.screenshots
        if (!keep && env.judge == null) return Shot(null, null, env.wallClock())
        return try {
            val shot = env.session.evidenceScreenshot()
            val path = if (keep) saveScreenshot(shot, suffix) else null
            val capturedAtMs = env.wallClock()
            val structure = captureUiStructure(spec.steps[index], path)
            Shot(path, shot.image.bytes.takeIf { env.judge != null }, capturedAtMs, structure).also { lastAttemptShot = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            attemptNotes += "Screenshot failed: ${failure.message ?: failure::class.simpleName}."
            Shot(null, null, env.wallClock())
        }
    }

    private suspend fun captureUiStructure(step: TestStep, screenshotPath: String?): Map<String, Any?>? {
        if (env.judge == null || !env.session.has(LaneCapability.UI_TREE)) return null
        if (!com.indagium.testing.device.needsUiStructure(step.action, step.expected, step.condition)) return null
        val structure = env.session.readUiStructure()
        screenshotPath?.let { path ->
            runCatching { File(env.runDir, "$path.ui.json").writeText(com.indagium.debug.Json.encode(structure)) }
        }
        return structure
    }

    private fun saveScreenshot(shot: SessionScreenshot, suffix: String? = null, stepIndex: Int = index, attemptNumber: Int = attempt): String {
        val tagged = suffix?.let { "-$it" }.orEmpty()
        val name = "${spec.evidencePrefix}-s${stepIndex + 1}-a$attemptNumber$tagged.${shot.evidenceExtension}"
        val file = File(File(env.laneDir, SCREENS_DIR), name)
        file.parentFile?.mkdirs()
        file.writeBytes(shot.evidenceBytes)
        return file.relativeTo(env.runDir).invariantSeparatorsPath
    }

    // ── Deciding what comes next ─────────────────────────────────────

    private suspend fun retryLocked(evaluation: Evaluation): Flow {
        if (!isCurrentLocked(evaluation)) return Flow.End
        previousAttemptFailure = recordRetryEvidence(evaluation, "automatic")
        attemptHistory += evaluation.result.toAttemptRecord(evaluation.attemptNumber, "automatic_retry")
        attemptNotes += "Attempt $attempt ${evaluation.status.name.lowercase()}" +
            (if (evaluation.failedChecks.isNotEmpty()) " (a check failed)" else "") + "."
        attempt++
        startAttemptLocked()
        return Flow.Redo
    }

    /** Records [evaluation] as the step's final result, then moves according to [flow]. Returns where the sequence went. */
    private suspend fun settleLocked(evaluation: Evaluation, flow: Flow, issue: Boolean, afterRecord: (() -> Unit)? = null): Flow {
        if (!isCurrentLocked(evaluation)) return Flow.End
        val history = attemptHistory + evaluation.result.toAttemptRecord(evaluation.attemptNumber, "final")
        val recovered = evaluation.result.status == StepStatus.PASS && history.dropLast(1).any { it.status != StepStatus.PASS }
        val result = evaluation.result.copy(issueRequested = issue, attemptHistory = history, flaky = recovered)
        recorded += result
        // A skipped step did nothing to the device: the next step starts from the screen this one started from.
        if (result.status == StepStatus.SKIPPED) lastAttemptShot = lastAttemptShot ?: attemptStartShot
        env.listener.stepRecorded(result)
        afterRecord?.invoke()
        return when (flow) {
            Flow.End -> flow.also { endLocked() }
            is Flow.Next -> {
                beginLocked(flow.index)
                if (ended) Flow.End else flow
            }
            Flow.Redo -> flow
        }
    }

    private suspend fun pauseFlow(evaluation: Evaluation, onPauseEntered: (() -> Unit)? = null): Flow {
        val current = mutex.withLock {
            if (!isCurrentLocked(evaluation)) {
                false
            } else {
                awaitingUser = true
                onPauseEntered?.invoke()
                true
            }
        }
        if (!current) return Flow.End
        val decision = try {
            env.listener.awaitUser(
                PausedStep(
                    spec.caseName,
                    index + 1,
                    evaluation.step.action,
                    evaluation.status,
                    evaluation.result.observation,
                    evaluation.failedChecks,
                    attempt = evaluation.attemptNumber,
                    retryAllowed = evaluation.attemptNumber < com.indagium.testing.model.MAX_STEP_RETRIES + 1,
                ),
            )
        } finally {
            awaitingUser = false
        }
        // A Retry or Continue right after a timeout: the old attempt's device action (already made stale) finishes its cleanup first.
        return afterStreamMutationsSettled(evaluation, staleFirst = false) { decideAfterPause(evaluation, decision) }
    }

    private suspend fun decideAfterPause(evaluation: Evaluation, decision: PauseDecision): Flow =
        mutex.withLock {
            if (!isCurrentLocked(evaluation)) return@withLock Flow.End
            when (decision) {
                PauseDecision.RETRY -> {
                    if (attempt >= com.indagium.testing.model.MAX_STEP_RETRIES + 1) {
                        evaluation.result = evaluation.result.copy(
                            note = listOfNotNull(
                                evaluation.result.note,
                                "The maximum of ${com.indagium.testing.model.MAX_STEP_RETRIES} retries for this step has been reached.",
                            ).joinToString(" "),
                        )
                        return@withLock settleLocked(evaluation, Flow.End, issue = false)
                    }
                    previousAttemptFailure = recordRetryEvidence(evaluation, "user_requested")
                    attemptHistory += evaluation.result.toAttemptRecord(evaluation.attemptNumber, "user_requested_retry")
                    attemptNotes += "Attempt $attempt ${evaluation.status.name.lowercase()}; the user asked for another attempt."
                    attempt++
                    startAttemptLocked()
                    Flow.Redo
                }
                PauseDecision.CONTINUE -> settleLocked(evaluation, Flow.Next(index + 1), issue = false)
                PauseDecision.STOP -> {
                    evaluation.result = evaluation.result.copy(userRejected = true)
                    settleLocked(evaluation, Flow.End, issue = false)
                }
            }
        }

    /** Keeps each failed attempt in the saved lane transcript, with bounded references instead of nested StepResult copies. */
    private fun StepResult.toAttemptRecord(number: Int, retryReason: String): StepAttemptRecord = StepAttemptRecord(
        caseId = spec.caseId,
        iteration = spec.iteration,
        caseAttempt = spec.caseAttempt,
        stepId = stepId,
        attempt = number,
        retryReason = retryReason,
        status = status,
        agentClaim = agentClaim,
        observation = observation,
        checks = checks,
        judge = judge,
        startedAt = startedAt,
        durationMs = durationMs,
        screenshotPath = screenshotPath,
        startScreenshotPath = startScreenshotPath,
        sampleScreenshotPaths = sampleScreenshotPaths,
        logStartOffset = logStartOffset,
        logEndOffset = logEndOffset,
        transcriptStartOffset = transcriptStartOffset,
        transcriptEndOffset = transcriptEndOffset,
        note = note,
        agentUsage = attemptPaidCalls.get().takeIf { it > 0 }?.let { AiUsageStats(toolCalls = it.toLong(), partial = true) },
        judgeUsage = judge?.usage,
        userRejected = userRejected,
        executionStatus = executionStatus,
        verificationState = verificationState,
        automaticRetryExcluded = automaticRetryExcluded,
        judgeQueueWaitMs = judgeQueueWaitMs,
        judgmentDurationMs = judgmentDurationMs,
    )

    /** Keeps each failed attempt in the saved lane transcript, with bounded references instead of nested StepResult copies. */
    private fun recordRetryEvidence(evaluation: Evaluation, retryReason: String): Map<String, Any?> {
        val result = evaluation.result
        val failures = result.checks.filter { it.status == CheckStatus.FAIL || it.status == CheckStatus.ERROR }
        val entry = mapOf(
            "step" to evaluation.step.id,
            "stepNumber" to evaluation.stepIndex + 1,
            "attempt" to evaluation.attemptNumber,
            "retryReason" to retryReason,
            "status" to result.status.name.lowercase(),
            "agentClaim" to result.agentClaim,
            "observation" to result.observation.take(MAX_OBSERVATION_CHARS),
            "failedChecks" to failures.map { mapOf("checkId" to it.checkId, "kind" to it.kind, "detail" to it.detail.take(MAX_OBSERVATION_CHARS)) },
            "judge" to result.judge?.let {
                mapOf(
                    "verdict" to it.verdict.name.lowercase(),
                    "reasoning" to it.reasoning.take(MAX_OBSERVATION_CHARS),
                    "error" to it.error,
                )
            },
            "screenshotPath" to result.screenshotPath,
            "startScreenshotPath" to result.startScreenshotPath,
            "sampleScreenshotPaths" to result.sampleScreenshotPaths,
            "logStartOffset" to result.logStartOffset,
            "logEndOffset" to result.logEndOffset,
            "transcriptStartOffset" to result.transcriptStartOffset,
            "transcriptEndOffset" to result.transcriptEndOffset,
            "durationMs" to elapsedMs(),
            "capturedAt" to env.wallClock(),
        )
        env.transcript?.append("step_attempt", entry)
        return entry
    }

    // ── Watchdog ─────────────────────────────────────────────────────

    /** Polls the step timer until cancelled; closes a step that outlives its timeout. */
    suspend fun watchdog(pollMs: Long) {
        while (!ended) {
            delay(pollMs)
            checkTimeout()
        }
    }

    /** Closes the current step as TIMEOUT when it is due and nothing else is working on it. True when it did. */
    @Suppress("ReturnCount") // Timeout admission has distinct stale, paused, and in-budget exits under the sequence lock.
    suspend fun checkTimeout(): Boolean {
        if (!active || ended || awaitingUser) return false
        if (spec.caseBudget?.exhausted() == true && finishing.compareAndSet(false, true)) {
            try {
                abort(StepStatus.ERROR, CASE_BUDGET_EXHAUSTED_NOTE)
                return true
            } finally {
                finishing.set(false)
            }
        }
        val expectedIndex = index
        val expectedAttempt = attempt
        val step = spec.steps.getOrNull(expectedIndex) ?: return false
        if (step.isDriverStep || elapsedMs() < step.timeoutMs) return false
        if (!finishing.compareAndSet(false, true)) return false
        try {
            val evaluation = mutex.withLock {
                timeoutEvaluationLocked(step.id, expectedIndex, expectedAttempt, verifyDeadline = true)
            } ?: return false
            scheduleDeferredJudge(evaluation)
            settleTimeout(evaluation, cancelAgentBeforePause = true)
            return true
        } finally {
            finishing.set(false)
        }
    }

    private suspend fun timeoutEvaluationLocked(
        expectedStepId: String,
        expectedIndex: Int,
        expectedAttempt: Int,
        verifyDeadline: Boolean,
        submittedClaim: String? = null,
        submittedObservation: String? = null,
    ): Evaluation? {
        if (!active || ended || index != expectedIndex || attempt != expectedAttempt) return null
        val step = spec.steps.getOrNull(index) ?: return null
        if (step.id != expectedStepId || (verifyDeadline && elapsedMs() < step.timeoutMs)) return null
        val hasCurrentSubmittedReport = submittedReportStepId == expectedStepId && submittedReportAttempt == expectedAttempt
        val screenshotPath = lastAttemptShot?.path
        val explicitObservation = submittedObservation?.let { (observations + it).filter(String::isNotBlank).joinToString("\n") }
        val reportObservation = explicitObservation ?: submittedReportObservation.takeIf { hasCurrentSubmittedReport }
        val reported = (reportObservation ?: observations.joinToString("\n")).ifBlank { TIMEOUT_OBSERVATION }
        val reportClaim = submittedClaim ?: submittedReportClaim.takeIf { hasCurrentSubmittedReport }
        val timedChecks = lastAttemptChecks.map { result ->
            if (result.status == CheckStatus.NOT_EVALUATED) {
                result.copy(detail = "${result.detail} Evaluation stopped when the step deadline expired.")
            } else {
                result
            }
        }
        val completedIds = timedChecks.mapTo(HashSet()) { it.checkId }
        val pending = step.checks.filterNot { it.id in completedIds }.map { check ->
            CheckResult(check.id, check.kindName(), CheckStatus.NOT_EVALUATED, "Evaluation stopped when the step deadline expired.", 0)
        }
        val advised = timeoutAdviceRequested(step)
        // The device is still on whatever the agent left: take the end screenshot now so the advice (and the reader) can see it.
        val timeoutEvidence = if (advised) captureTimeoutShot() else null
        val endShot = timeoutEvidence?.shot
        val result = buildResult(
            step, StepStatus.TIMEOUT, reportClaim, reported, timedChecks + pending, endShot?.path ?: screenshotPath,
            knownLogEnd = lastKnownLogEnd, startScreenshotPath = attemptStartShot?.path,
            sampleScreenshotPaths = attemptPlaybackSamples.mapNotNull { it.path },
        )
            .copy(note = (attemptNotes + timeoutNote(step, advised)).joinToString(" "))
        val evaluation = Evaluation(step, StepStatus.TIMEOUT, result, emptyList(), expectedIndex, expectedAttempt)
        if (endShot != null) resolveTimeoutLocked(evaluation, endShot, freshEndEvidence = timeoutEvidence.fresh)
        return evaluation
    }

    /**
     * Whether a judge gives its opinion on a step that timed out: when the run's judge would have judged the step had the agent
     * finished it. A conclusive pass can recover an AI step once all explicit checks are satisfied.
     */
    private fun timeoutAdviceRequested(step: TestStep): Boolean =
        (env.judgeRequested || env.judge != null) && judgeable(step, null) && shouldJudge(env.judgeMode, step, LaneStepStatus.FAIL, false)

    /** "The agent did not finish the step within 60 s (last tool calls: wait_for_ui ×2, tap). The action may have succeeded …" */
    private fun timeoutNote(step: TestStep, advised: Boolean): String {
        val tools = recentToolSummary()
        val phase = if (submittedReportStepId == step.id && submittedReportAttempt == attempt) {
            "Step verification did not finish"
        } else {
            "The agent did not finish the step"
        }
        return "$phase within ${formatTimeoutLabel(step.timeoutMs)}" +
            (if (tools.isEmpty()) "" else " (last tool calls: $tools)") +
            ". The action may have succeeded — see the screenshot" + (if (advised) " and the judge's verdict." else ".")
    }

    /** The last few device and script tools of the attempt, runs of the same tool collapsed ("wait_for_ui ×2"). */
    private fun recentToolSummary(): String {
        val runs = ArrayList<Pair<String, Int>>()
        attemptToolNames.filter { it !in LANE_PROTOCOL_TOOL_NAMES }.forEach { name ->
            val last = runs.lastOrNull()
            if (last != null && last.first == name) runs[runs.lastIndex] = name to last.second + 1 else runs += name to 1
        }
        return runs.takeLast(TIMEOUT_NOTE_TOOL_RUNS).joinToString(", ") { (name, count) -> if (count > 1) "$name ×$count" else name }
    }

    /** Bounded fresh evidence; an older fallback is useful for advice but cannot recover the timeout. */
    private suspend fun captureTimeoutShot(): TimeoutEvidence {
        val taken = withTimeoutOrNull(TIMEOUT_EVIDENCE_MS) { captureScreenshot("timeout") }
        if (taken?.jpeg != null) return TimeoutEvidence(taken, fresh = true)
        val fallback = taken?.takeIf { it.path != null } ?: lastAttemptShot ?: Shot(null, null, env.wallClock())
        return TimeoutEvidence(fallback, fresh = false)
    }

    /**
     * A timeout is a verification checkpoint, even with deferred judging: decide before stopping or moving the device.
     * Explicit checks still govern success, and an old screenshot or an input still running cannot recover the timeout.
     */
    private suspend fun resolveTimeoutLocked(evaluation: Evaluation, shot: Shot, freshEndEvidence: Boolean) {
        val step = evaluation.step
        // Only current-state reads are safe to repeat. Do not rerun scripts or shorten a log-observation window.
        withTimeoutOrNull(TIMEOUT_STATE_RECHECK_MS) {
            step.checks.filterIsInstance<StepCheck.DeviceState>().forEach { check ->
                val previous = evaluation.result.checks.firstOrNull { it.checkId == check.id }
                if (previous?.status == CheckStatus.NOT_EVALUATED) {
                    val reading = checks.evaluate(check.copy(withinMs = 0L), attemptLogOffset)
                    evaluation.result = evaluation.result.copy(checks = evaluation.result.checks.map {
                        if (it.checkId == check.id) reading else it
                    })
                }
            }
        }
        val logEnd = runCatching { env.session.logMarker() }.getOrNull().also { if (it != null) lastKnownLogEnd = it } ?: lastKnownLogEnd
        val frozen = FrozenJudge(
            step, index, attempt, LaneStepStatus.FAIL, null, submittedObservation = "",
            evidence = judgeEvidence(step, evaluation.result.checks, shot, logEnd, attemptPlaybackSamples),
            site = JudgeSite(spec.caseId, spec.evidencePrefix, step.id, index + 1, attempt, spec.iteration, spec.caseAttempt),
        )
        val outcome = evaluateFrozenJudge(frozen, background = false)
        val judgement = outcome.judgement ?: return
        val recovered = freshEndEvidence && shot.jpeg != null && spec.caseBudget?.exhausted() != true &&
            canRecoverTimeout(step, evaluation.result.checks, judgement, inputsIdle = activePaidDispatches == 0)
        val judgeCheckIds = step.checks.filter { it is StepCheck.ScreenJudge || it is StepCheck.AskJudge }.mapTo(HashSet()) { it.id }
        val judgedChecks = applyJudgementToChecks(evaluation.result.checks.filter { it.checkId in judgeCheckIds }, judgement).associateBy { it.checkId }
        evaluation.status = if (recovered) StepStatus.PASS else StepStatus.TIMEOUT
        evaluation.result = evaluation.result.copy(
            status = evaluation.status,
            checks = evaluation.result.checks.map { judgedChecks[it.checkId] ?: it },
            judge = judgement,
            executionStatus = StepStatus.TIMEOUT,
            verificationState = when (judgement.verdict) {
                JudgeVerdict.PASS -> VerificationState.VERIFIED
                JudgeVerdict.FAIL -> VerificationState.FAILED
                JudgeVerdict.INCONCLUSIVE -> VerificationState.INCONCLUSIVE
            },
            judgeQueueWaitMs = outcome.queueWaitNanos?.div(NANOS_PER_MILLI),
            judgmentDurationMs = outcome.durationNanos?.div(NANOS_PER_MILLI),
            note = listOfNotNull(
                evaluation.result.note,
                if (recovered) {
                    "Recovered after timeout: the judge confirmed the expected result and all explicit checks are satisfied. " +
                        "Continuing with the next step."
                } else {
                    advisoryJudgeNote(judgement)
                },
                judgement.error,
            ).joinToString(" "),
        )
    }

    /** Finishes the timeout outcome before notifying the lane driver that its current agent is stale. */
    private suspend fun settleTimeout(evaluation: Evaluation, cancelAgentBeforePause: Boolean): Flow {
        val step = evaluation.step
        if (canRetryStep(evaluation, timeout = true)) {
            return withContext(NonCancellable) {
                afterStreamMutationsSettled(evaluation) { mutex.withLock {
                    if (!isCurrentLocked(evaluation)) return@withLock Flow.End
                    // Stale the timed-out agent before reopening the step for its fresh attempt.
                    epoch.incrementAndGet()
                    val retried = retryLocked(evaluation)
                    events.trySend(SequenceEvent.TimedOut())
                    events.trySend(SequenceEvent.Moved(index))
                    retried
                } }
            }
        }
        if (evaluation.status != StepStatus.PASS && step.onFailure == OnFailure.PAUSE_FOR_USER) {
            val flow = pauseFlow(evaluation) {
                // Invalidate the current lane agent in the same critical section that accepts
                // the timeout. It may otherwise dispatch against the next step before the
                // driver receives TimedOut and starts a replacement segment.
                epoch.incrementAndGet()
                events.trySend(SequenceEvent.TimedOut(deferAgentCancel = !cancelAgentBeforePause))
            }
            when (flow) {
                is Flow.Next -> events.trySend(SequenceEvent.Moved(flow.index))
                Flow.Redo -> events.trySend(SequenceEvent.Moved(index))
                Flow.End -> Unit
            }
            return flow
        }
        return withContext(NonCancellable) {
            afterStreamMutationsSettled(evaluation) { mutex.withLock {
                if (!isCurrentLocked(evaluation)) return@withLock Flow.End
                val requested = if (evaluation.status == StepStatus.PASS) Flow.Next(index + 1) else when (step.onFailure) {
                    OnFailure.PAUSE_FOR_USER -> error("Pause policy is handled above")
                    OnFailure.STOP_CASE -> Flow.End
                    OnFailure.CONTINUE, OnFailure.CREATE_ISSUE_AND_CONTINUE -> Flow.Next(index + 1)
                }
                // This transition happens before LaneDriver can close the old segment. Make its
                // gateway stale before beginLocked exposes the following step.
                epoch.incrementAndGet()
                val settled = settleLocked(
                    evaluation,
                    requested,
                    issue = evaluation.status != StepStatus.PASS && step.onFailure == OnFailure.CREATE_ISSUE_AND_CONTINUE,
                    afterRecord = { events.trySend(SequenceEvent.TimedOut()) },
                )
                when (settled) {
                    is Flow.Next -> events.trySend(SequenceEvent.Moved(settled.index))
                    Flow.Redo -> events.trySend(SequenceEvent.Moved(index))
                    Flow.End -> Unit
                }
                settled
            } }
        }
    }

    /**
     * Runs [block] once no device action of the timed-out [evaluation] is still running, on a stream lane: the next attempt's evidence
     * window (its log marker, its first screenshot) must not start while the old action still acts on the target, and killing its process
     * (a control or reset script) takes a moment. The attempt is made stale first, so an action still running sees it ended and stops; an
     * action holds [deviceMutationLock] until its cleanup is done, and [block] runs holding it, at most [STREAM_MUTATION_SETTLE_MS] later
     * (a script tool that runs to its own end is not waited for longer). An Android lane runs [block] at once, as before. [staleFirst]
     * false is for a caller that has already made the attempt stale (a paused timeout).
     */
    private suspend fun <T> afterStreamMutationsSettled(evaluation: Evaluation, staleFirst: Boolean = true, block: suspend () -> T): T {
        if (env.session.streamGuidance == null) return block()
        if (staleFirst) mutex.withLock { if (isCurrentLocked(evaluation)) epoch.incrementAndGet() }
        return deviceMutationLock.withLockWithin(STREAM_MUTATION_SETTLE_MS, block)
    }

    // ── Aborting ─────────────────────────────────────────────────────

    /** Closes the current step with [status] (the agent could not be kept alive) and ends the sequence. */
    suspend fun abort(status: StepStatus, note: String, interrupted: Boolean = false) = mutex.withLock { abortLocked(status, note, interrupted) }

    private suspend fun abortLocked(status: StepStatus, note: String, interrupted: Boolean = false) {
        if (ended) return
        val step = spec.steps.getOrNull(index)
        if (active && step != null) {
            val hasCurrentSubmittedReport = submittedReportStepId == step.id && submittedReportAttempt == attempt
            val reportObservation = submittedReportObservation.takeIf { hasCurrentSubmittedReport }
                ?: observations.joinToString("\n")
            val result = buildResult(
                step, status, submittedReportClaim.takeIf { hasCurrentSubmittedReport }, reportObservation, lastAttemptChecks,
                lastAttemptShot?.path, knownLogEnd = lastKnownLogEnd, startScreenshotPath = attemptStartShot?.path,
                sampleScreenshotPaths = attemptPlaybackSamples.mapNotNull { it.path },
            ).copy(note = note, interrupted = interrupted)
            recorded += result
            env.listener.stepRecorded(result)
        }
        endLocked()
    }

    private fun isCurrentLocked(evaluation: Evaluation): Boolean =
        !ended && active && index == evaluation.stepIndex && attempt == evaluation.attemptNumber &&
            spec.steps.getOrNull(index)?.id == evaluation.step.id

    private companion object {
        const val VERIFICATION_PENDING_NOTE = "Independent verification is pending."
        const val JUDGE_FAILED_AGENT_PASS_NOTE = "The judge failed a step the agent reported as passed."
        const val JUDGE_PASSED_AGENT_FAIL_NOTE =
            "The agent reported a failure, but the judge found the expected result met. Review this step."
        const val NOT_JUDGED_CANCELLED_NOTE = "Not judged: the run was cancelled before the judge ran."
        const val FINISH_STEP_TOOL = "finish_step"
        const val SCREENS_DIR = "screens"
        const val JUDGE_LANE_LABEL = "Lane"
        const val SCREEN_MIME_TYPE = "image/jpeg"
        const val MAX_OBSERVATION_CHARS = 2_000
        const val CASE_BUDGET_EXHAUSTED_MESSAGE = "The case's paid tool-call limit is exhausted; no further device or script tools may run."
    }
}

/**
 * Whether [tool] is cancelled when its step attempt's execution allowance runs out or the attempt ends, rather than run to its own end.
 * On a [streamLane] its device actions are too: `reset_target` (always the built-in reset there) and the input the control script
 * performs run scripts that can take long, and are killed so they never run on into the next attempt. On an Android lane a library
 * script named `reset_target` runs to its own end, as every script does.
 */
internal fun enforcesAttemptDeadline(tool: String, streamLane: Boolean): Boolean =
    tool in DEADLINE_BOUND_TOOLS || (streamLane && tool in STREAM_DEVICE_ACTIONS)

private val DEADLINE_BOUND_TOOLS = setOf("perform_input_sequence", "wait_for_ui", "wait_for_device_ready", "gesture")

private val STREAM_DEVICE_ACTIONS = setOf(RESET_TARGET_TOOL, "tap", "swipe", "press_key", "input_text")

private const val ATTEMPT_WATCH_MS = 100L

// How long a timed-out stream attempt's device action is given to finish its cleanup before the next attempt starts anyway.
private const val STREAM_MUTATION_SETTLE_MS = 10_000L

/** What a tool bound to its attempt returns when the attempt ended before it did. */
private val ATTEMPT_ENDED_RESULT =
    AdmittedToolResult(mapOf("error" to "This step attempt ended before this tool completed; inspect the current step."))

/**
 * Runs [block] holding this lock once it can be taken within [timeoutMs], else without it. The lock is never left held, whatever ends
 * the call: it is taken inside the `try` its release is in, so a cancelled caller (which may learn of it only as the wait that took the
 * lock returns, after the lock is already its own) or a timeout that wins right after the lock was taken still releases it.
 */
internal suspend fun <T> Mutex.withLockWithin(timeoutMs: Long, block: suspend () -> T): T {
    // Set right after lock() returns, with no suspension between.
    var locked = false
    try {
        withTimeoutOrNull(timeoutMs) {
            lock()
            locked = true
        }
        return block()
    } finally {
        if (locked) unlock()
    }
}
