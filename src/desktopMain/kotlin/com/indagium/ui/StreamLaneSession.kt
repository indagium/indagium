package com.indagium.ui

import com.indagium.capture.ScriptControlAction
import com.indagium.debug.DeviceScreenCoordinateSpace
import com.indagium.testing.device.COMPLETE_FILE_LOG_REASON
import com.indagium.testing.device.GestureResult
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneCapabilityMissing
import com.indagium.testing.device.LaneDevice
import com.indagium.testing.device.LaneLogSource
import com.indagium.testing.device.LaneLogWatcher
import com.indagium.testing.device.LaneResetResult
import com.indagium.testing.device.LogAbsentResult
import com.indagium.testing.device.LogRead
import com.indagium.testing.device.LogWaitResult
import com.indagium.testing.device.PendingDltLaneLogSource
import com.indagium.testing.device.SessionScreenshot
import com.indagium.testing.device.StreamLaneGuidance
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.device.StreamScreenSource
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.key
import com.indagium.testing.model.label
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File

// The LaneDevice of a lane whose target is a DLT or script capture (see StreamLaneCaptures.kt for how it is opened). The screen is the
// capture's control-script screenshot, or the newest frame of its live video; taps, swipes, keys and text go through its control script
// with the coordinate mapping the AI tools use ([StreamTabControl]); logs are read from the recording by [LaneLogWatcher]. There is no adb
// behind it: every Android-only operation refuses with [LaneCapabilityMissing].

/** What a stream target can do, decided once when the lane opens (see [decideStreamLaneAbilities]) and why it cannot do the rest. */
internal class StreamLaneAbilities(
    val capabilities: Set<LaneCapability>,
    val keys: List<String>,
    private val reasons: Map<LaneCapability, String>,
    /** Where the screen comes from, null without one. */
    val screenSource: StreamScreenSource? = null,
) {
    /** The sentence that says why [capability] is missing, or null when the target has it or the reason is the general one. */
    fun reasonFor(capability: LaneCapability): String? = reasons[capability]
}

/**
 * Decides the capabilities of a stream lane from what its capture has brought up. [control] is the state of the capture's control script
 * (null: none is configured; still `describing` after the wait: it did not answer in time; an `error`: it cannot be used), [liveVideo] says
 * a video script records an MKV (a live picture to read), [logKind] what the recording's rows are.
 *
 * - **SCREEN:** the control declares `screenshot`, or [liveVideo].
 * - **TAP, SWIPE, KEYS, TEXT:** the control declares the action (KEYS also needs at least one declared key; TAP and SWIPE a screen size).
 * - **LIVE_LOG:** the log is not a complete file.
 * - **RESET_TARGET:** the capture has a reset script ([resettable]).
 * - Nothing Android-only.
 */
@Suppress("CyclomaticComplexMethod") // One decision per capability, each from the control script's declared actions.
internal fun decideStreamLaneAbilities(
    label: String,
    control: StreamControlState?,
    liveVideo: Boolean,
    logKind: StreamLaneLogKind,
    resettable: Boolean = false,
): StreamLaneAbilities {
    val described = control?.takeIf { !it.describing && it.error == null }?.capabilities
    val block = when {
        control == null -> "This target has no control script"
        control.describing -> "The control script did not answer describe in time"
        control.error != null -> "The control script cannot be used (${control.error})"
        else -> null
    }
    val capabilities = LinkedHashSet<LaneCapability>()
    val reasons = HashMap<LaneCapability, String>()

    fun decide(capability: LaneCapability, has: Boolean, action: String, whyNot: () -> String) {
        if (has) capabilities += capability else reasons[capability] = block?.let { "$it, so it cannot $action." } ?: whyNot()
    }
    val controlScreenshot = described?.supports(ScriptControlAction.SCREENSHOT) == true
    val screen = controlScreenshot || liveVideo
    if (screen) {
        capabilities += LaneCapability.SCREEN
    } else {
        reasons[LaneCapability.SCREEN] = "This target has no screen: no control screenshot${block?.let { " ($it)" }.orEmpty()} and no live MKV video script."
    }
    decide(LaneCapability.TAP, described?.supports(ScriptControlAction.TAP) == true && described.canTouch, "be tapped") {
        if (described?.supports(ScriptControlAction.TAP) == true) NO_SCREEN_SIZE else "The control script does not declare 'tap'."
    }
    decide(LaneCapability.SWIPE, described?.supports(ScriptControlAction.SWIPE) == true && described.canTouch, "be swiped") {
        if (described?.supports(ScriptControlAction.SWIPE) == true) NO_SCREEN_SIZE else "The control script does not declare 'swipe'."
    }
    val keys = described?.takeIf { it.supports(ScriptControlAction.KEY) }?.keys.orEmpty()
    decide(LaneCapability.KEYS, keys.isNotEmpty(), "receive key presses") {
        if (described?.supports(ScriptControlAction.KEY) == true) "The control script declares no keys." else "The control script does not declare 'key'."
    }
    decide(LaneCapability.TEXT, described?.supports(ScriptControlAction.TEXT) == true, "receive typed text") {
        "The control script does not declare 'text'."
    }
    decideLogAndReset(capabilities, reasons, logKind, resettable)
    val source = when {
        controlScreenshot -> StreamScreenSource.CONTROL_SCREENSHOT
        liveVideo -> StreamScreenSource.LIVE_VIDEO
        else -> null
    }
    return StreamLaneAbilities(capabilities, keys, reasons + androidOnlyReasons(label), source)
}

private fun decideLogAndReset(
    capabilities: MutableSet<LaneCapability>,
    reasons: MutableMap<LaneCapability, String>,
    logKind: StreamLaneLogKind,
    resettable: Boolean,
) {
    if (logKind == StreamLaneLogKind.CompleteFile) reasons[LaneCapability.LIVE_LOG] = COMPLETE_FILE_LOG_REASON else capabilities += LaneCapability.LIVE_LOG
    if (resettable) capabilities += LaneCapability.RESET_TARGET else reasons[LaneCapability.RESET_TARGET] = "This target has no reset script configured."
}

private const val NO_SCREEN_SIZE = "The control script declares no screen size."

/** How long after a target reset finishes a DLT lane keeps retrying a dropped connection (a target that reboots needs time to come back). */
private const val RESET_RECONNECT_WINDOW_MS = 120_000L

private fun androidOnlyReasons(label: String): Map<LaneCapability, String> {
    val reason = "This tool needs an Android device; the lane drives $label."
    return listOf(
        LaneCapability.LAUNCH_APP, LaneCapability.OPEN_URL, LaneCapability.UI_TREE, LaneCapability.DEVICE_STATE, LaneCapability.SYSTEM_PANEL,
        LaneCapability.ROTATE, LaneCapability.GESTURE, LaneCapability.INPUT_SEQUENCE, LaneCapability.REPLAY, LaneCapability.DEVICE_READY,
        LaneCapability.ADB_SHELL,
    ).associateWith { reason }
}

internal class StreamLaneSession(
    private val app: AppState,
    private val handle: StreamLaneCaptureHandle,
    override val laneDir: File,
    private val target: LaneTarget.Stream,
    override val capture: StreamLaneCapture,
    private val abilities: StreamLaneAbilities,
) : LaneDevice {
    private val tabId: String get() = handle.tabId

    /** The connection the current attempt began on ([StreamLaneCaptureHandle.liveLogGeneration]): a check needs the same one at its end. */
    @Volatile private var stepGeneration = handle.liveLogGeneration

    /** False when the attempt's log marker could not be taken: its log evidence would start at an older attempt's offset. */
    @Volatile private var stepMarkerValid = true

    private val logWatcher = LaneLogWatcher(
        capture.logSource, { capture.isRecording }, { needs(LaneCapability.LIVE_LOG) },
        flushAtDeadline = capture::flushedRawLogLength,
    )

    @Volatile
    private var space: DeviceScreenCoordinateSpace? = null

    override val targetLabel: String = target.label()

    /** The `DEVICE` value scripts get: the target's own key (`dlt:<host>:<port>` or `script:<configurationId>`). */
    override val scriptDeviceId: String = target.key()

    /**
     * The capabilities decided at open, less the live log once a DLT script's first bytes said its file is complete only at the end, and
     * less the screen once the live video it came from has ended (its script exited): its last frame is not the screen now.
     */
    override val capabilities: Set<LaneCapability>
        get() {
            var current = abilities.capabilities
            if (logTurnedComplete) current = current - LaneCapability.LIVE_LOG
            if (videoScreenEnded) current = current - LaneCapability.SCREEN
            return current
        }

    private val videoScreenEnded: Boolean
        get() = abilities.screenSource == StreamScreenSource.LIVE_VIDEO && !app.streamTabControl.hasLiveScreen(tabId)

    private val logTurnedComplete: Boolean get() = (capture.logSource as? PendingDltLaneLogSource)?.isCompleteFile == true

    override val supportedKeys: List<String> = abilities.keys

    /**
     * What the agent is told about this target, as it is now: once the live video its screen came from has ended, it has no screen (the
     * system prompt of the next agent segment says so, and the take_screenshot tool is no longer offered, see StepSequence.tools).
     */
    override val streamGuidance: StreamLaneGuidance
        get() = StreamLaneGuidance(
            target.kind, target.label(), abilities.screenSource.takeUnless { videoScreenEnded }, capabilities, abilities.keys,
        )

    override val logSource: LaneLogSource get() = capture.logSource

    override fun missingReason(capability: LaneCapability): String = when {
        capability == LaneCapability.LIVE_LOG && logTurnedComplete -> COMPLETE_FILE_LOG_REASON
        capability == LaneCapability.SCREEN && videoScreenEnded ->
            if (app.liveStreamVideo(tabId)?.stillRecording == true) {
                app.streamLivePreviews.screenProblem(tabId) ?: STREAM_NO_SCREEN_MESSAGE
            } else {
                STREAM_VIDEO_ENDED_MESSAGE
            }
        else -> abilities.reasonFor(capability) ?: super.missingReason(capability)
    }

    private fun needs(capability: LaneCapability) {
        if (capability == LaneCapability.LIVE_LOG && !stepMarkerValid) {
            throw LaneCapabilityMissing(capability, "Could not flush the log at the start of this step.")
        }
        if (capability !in capabilities) throw LaneCapabilityMissing(capability, missingReason(capability))
    }

    // ── Screen ───────────────────────────────────────────────────────

    override suspend fun screenshot(): SessionScreenshot = captureScreen(rememberForGestures = true)

    override suspend fun evidenceScreenshot(): SessionScreenshot = captureScreen(rememberForGestures = false)

    private suspend fun captureScreen(rememberForGestures: Boolean): SessionScreenshot {
        needs(LaneCapability.SCREEN)
        val screen = runInterruptible(Dispatchers.IO) { app.streamTabControl.readScreen(tabId, rememberForGestures) }
        val image = screen.image
        val control = app.liveStreamControl(tabId)?.capabilities
        val current = DeviceScreenCoordinateSpace(
            image.width, image.height, control?.screenWidth ?: image.sourceWidth, control?.screenHeight ?: image.sourceHeight,
        )
        if (rememberForGestures) space = current
        return SessionScreenshot(screen.raw.bytes, image, current)
    }

    /** The coordinate space of the last screenshot, taking one first when the agent has not looked yet (or, with no screen, the control's own). */
    override suspend fun screenSpace(): DeviceScreenCoordinateSpace = space ?: if (hasScreenNow()) {
        screenshot().space
    } else {
        controlScreenSpace()
    }

    private fun controlScreenSpace(): DeviceScreenCoordinateSpace {
        val control = app.liveStreamControl(tabId)?.capabilities
        val width = control?.screenWidth
        val height = control?.screenHeight
        if (width == null || height == null) throw LaneCapabilityMissing(LaneCapability.SCREEN, missingReason(LaneCapability.SCREEN))
        return DeviceScreenCoordinateSpace(width, height, width, height).also { space = it }
    }

    /** Coordinates are pixels of an image the agent was shown; without one yet, a screenshot (or the control's own screen size) is the image. */
    private suspend fun ensureImage() {
        if (app.streamTabControl.hasShown(tabId)) return
        if (hasScreenNow()) {
            screenshot()
        } else {
            runInterruptible(Dispatchers.IO) { app.streamTabControl.assumeControlScreen(tabId) }
            controlScreenSpace()
        }
    }

    /** A screen to look at now: the lane has one, and it is still live (a video whose script exited is not; the control's size is used). */
    private fun hasScreenNow(): Boolean = LaneCapability.SCREEN in capabilities && app.streamTabControl.hasLiveScreen(tabId)

    // ── Input ────────────────────────────────────────────────────────

    override suspend fun tap(x: Int, y: Int): GestureResult {
        needs(LaneCapability.TAP)
        ensureImage()
        val (screenX, screenY) = runInterruptible(Dispatchers.IO) { app.streamTabControl.tap(tabId, x, y) }
        return GestureResult(listOf(x, y), listOf(screenX, screenY))
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): GestureResult {
        needs(LaneCapability.SWIPE)
        ensureImage()
        val screen = runInterruptible(Dispatchers.IO) { app.streamTabControl.swipe(tabId, x1, y1, x2, y2, durationMs) }
        return GestureResult(listOf(x1, y1, x2, y2), screen)
    }

    override suspend fun pressKey(key: String): String {
        needs(LaneCapability.KEYS)
        return runInterruptible(Dispatchers.IO) { app.streamTabControl.key(tabId, key) }
    }

    override suspend fun inputText(text: String) {
        needs(LaneCapability.TEXT)
        runInterruptible(Dispatchers.IO) { app.streamTabControl.text(tabId, text) }
    }

    // ── Log ──────────────────────────────────────────────────────────

    /**
     * The recording's size at the end of its last complete record, after the receiver's write buffer was pushed to the file: rows written
     * after this call have offsets at or beyond it. Both buffered DLT frames and queued script output are flushed here.
     * A complete-file target has no rows to mark: its marker is always 0.
     */
    override suspend fun logMarker(): Long = withContext(Dispatchers.IO) { capture.flushedLogLength() }

    override suspend fun stepLogMarker(): Long {
        // StepSequence falls back to the previous offset on a failed marker. Never judge this attempt on that stale evidence.
        stepMarkerValid = false
        stepGeneration = handle.liveLogGeneration
        return logMarker().also { stepMarkerValid = true }
    }

    override suspend fun readLogSince(offset: Long, limit: Int, tag: String?, regex: String?): LogRead {
        needs(LaneCapability.LIVE_LOG)
        return logWatcher.readSince(offset, limit, tag, regex)
    }

    override suspend fun waitForLog(regex: String, tag: String?, sinceOffset: Long, timeoutMs: Long): LogWaitResult {
        needs(LaneCapability.LIVE_LOG)
        return logWatcher.waitFor(regex, tag, sinceOffset, timeoutMs)
    }

    override suspend fun ensureAbsent(regex: String, tag: String?, sinceOffset: Long, forMs: Long): LogAbsentResult {
        needs(LaneCapability.LIVE_LOG)
        val generation = stepGeneration
        return logWatcher.ensureAbsent(regex, tag, sinceOffset, forMs) {
            generation != null && generation == handle.liveLogGeneration
        }
    }

    // ── Reset ────────────────────────────────────────────────────────

    /**
     * Runs the target's reset script (the capture's own reset action: the same script and parameters as the strip's Reset button) while the
     * lane's capture keeps recording; it is not stopped or restarted. The confirmation is the tool's (the caller asked the person). The
     * screen the agent saw is from before the reset, so the next tap needs a new screenshot.
     */
    override suspend fun resetTarget(): LaneResetResult {
        needs(LaneCapability.RESET_TARGET)
        val action = checkNotNull(handle.reset) { missingReason(LaneCapability.RESET_TARGET) }
        // A reset may drop the log connection (a reboot): a DLT capture retries it, with no end while the script runs and for
        // RESET_RECONNECT_WINDOW_MS after it, and keeps recording into the same file.
        handle.openResetWindow(Long.MAX_VALUE)
        try {
            val outcome = withContext(Dispatchers.IO) { app.resetStreamLaneTarget(action) }
            return LaneResetResult(outcome.exitCode, outcome.timedOut, outcome.outputTail, outcome.message)
        } finally {
            handle.openResetWindow(System.currentTimeMillis() + RESET_RECONNECT_WINDOW_MS)
            space = null
            app.streamTabControl.forget(tabId)
        }
    }

    // ── Lifecycle ────────────────────────────────────────────────────

    /** Stops the lane's capture on an IO thread (the strip's Stop, then a bounded wait for its files); interruptible. Safe to call more than once. */
    override suspend fun close() {
        runInterruptible(Dispatchers.IO) { closeBlocking() }
    }

    /** For callers that are already off the UI and request threads (an IO lane's own cleanup, tests). Never call it on the UI thread. */
    override fun closeBlocking() {
        capture.stop()
    }
}
