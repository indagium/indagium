package com.indagium.testing.device

import com.indagium.debug.DeviceScreenCoordinateSpace
import com.indagium.testing.model.ScriptTarget
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.TestScript
import com.indagium.testing.script.AdbScriptTarget
import java.io.File

// What the run engine (testing/run) needs from the target of one lane, as a seam. TestDeviceSession drives an Android device through
// adb and has every capability; another kind of target (a DLT or script capture) offers fewer, and the engine reads
// [LaneDevice.capabilities] before it offers a tool, runs a check or reaches for evidence that the target cannot produce.
//
// The members of the first group are what every target has. The members of the second group are tied to one capability each and
// default to refusing with [LaneCapabilityMissing]; a target overrides the ones it has. Callers check the capability first (the lane
// tools are filtered by it, the checks answer with the reason) so the refusal is the safety net, not the normal path.

/** Where a DLT or script lane's screen comes from: the control script's own screenshot, or the newest frame of the live video (about a second behind). */
internal enum class StreamScreenSource { CONTROL_SCREENSHOT, LIVE_VIDEO }

/**
 * What the agent of a DLT or script lane is told about its target (see `streamLaneSystemPrompt`): the kind, how its screen is read
 * ([screenSource], null: no screen), the input it has and the keys it may press. Only a stream target has one; an Android device has null.
 */
internal data class StreamLaneGuidance(
    val kind: StreamTargetKind,
    val label: String,
    val screenSource: StreamScreenSource?,
    val capabilities: Set<LaneCapability>,
    val keys: List<String>,
)

/** What a lane target can do. A tool, a check or a piece of evidence that needs one is offered only when the target has it. */
internal enum class LaneCapability {
    /** The screen can be read as an image (screenshots, judge shots, samples). */
    SCREEN,

    /** The agent can tap the screen. */
    TAP,

    /** The agent can swipe the screen. */
    SWIPE,

    /** The agent can press a key from [LaneDevice.supportedKeys]. */
    KEYS,

    /** The agent can type text. */
    TEXT,

    /** Log rows can be read while the target records (markers, `wait_for_log`, log checks, `read_log_since_step`). */
    LIVE_LOG,

    /** An installed app can be launched by its package name (Android). */
    LAUNCH_APP,

    /** A URL can be opened on the target (Android). */
    OPEN_URL,

    /** The visible UI hierarchy can be read (Android uiautomator). */
    UI_TREE,

    /** A device property can be read for a `DeviceState` check (Android). */
    DEVICE_STATE,

    /** The notification shade and quick settings can be opened and closed (Android). */
    SYSTEM_PANEL,

    /** The display can be rotated (Android). */
    ROTATE,

    /** A timed multi-point finger path can be played (Android). */
    GESTURE,

    /** A short batch of tap, swipe and key actions can run under one input lock (Android). */
    INPUT_SEQUENCE,

    /** A recorded input list can be replayed (Android). */
    REPLAY,

    /** The target can be waited for until it is authorized and booted again (Android adb). */
    DEVICE_READY,

    /** A script of the `ADB_SHELL` target can run on the target (Android adb). */
    ADB_SHELL,

    /** The target's reset script can be run (a DLT or script capture target with a configured reset action; never an Android device). */
    RESET_TARGET,
}

/**
 * What an Android device does: every capability but the ones only a DLT or script target has. The tool list an Android lane offers is this
 * set's, so a capability that is added for streams alone must stay out of it.
 */
internal val ANDROID_LANE_CAPABILITIES: Set<LaneCapability> = LaneCapability.entries.toSet() - LaneCapability.RESET_TARGET

/** What running a target's reset script came to: its exit code (null when it did not finish), whether it timed out, and a short output tail. */
internal data class LaneResetResult(val exitCode: Int?, val timedOut: Boolean, val outputTail: String, val message: String)

/** A capability the target lacks was asked for. [message] is [LaneDevice.missingReason], a sentence a tool result or a check can show as is. */
internal class LaneCapabilityMissing(val capability: LaneCapability, message: String) : IllegalStateException(message)

internal const val LANE_DEFAULT_SWIPE_MS = 350
internal const val LANE_DEFAULT_LOG_READ_ROWS = 100
internal const val LANE_MAX_UI_TREE_READ_TIMEOUT_MS = 2_000L

internal interface LaneDevice {
    // ── Identity and recording ───────────────────────────────────────

    /** What a person calls the target: the serial for an Android device. */
    val targetLabel: String

    /** The folder of the lane in the run folder (`lanes/<laneId>/`). */
    val laneDir: File

    val capture: LaneCapture

    /** The recorded log of the lane. */
    val logFile: File get() = capture.logFile

    /** False once log recording ended (for example a fatal storage failure); recoverable device loss keeps it active. */
    val isRecording: Boolean get() = capture.isRecording

    /** The recorder's own diagnostics (video start failures, adb stderr lines), for a run report. */
    val diagnostics: List<String> get() = capture.diagnostics

    /**
     * Where the engine reads evidence rows from (a judge's log slice), by byte offset. It is resolved at each access: it reads the log the
     * capture offers at that moment, which is the manual capture's live source while one is borrowed.
     */
    val logSource: LaneLogSource

    // ── Capabilities ─────────────────────────────────────────────────

    val capabilities: Set<LaneCapability>

    /**
     * A sentence that says why [capability] is missing, for a tool result or a check's detail
     * (e.g. "This target has no control script, so it cannot be tapped.").
     */
    fun missingReason(capability: LaneCapability): String = defaultMissingReason(capability)

    /** The key names [pressKey] accepts, in the order they are listed to the agent. */
    val supportedKeys: List<String>

    /** How the agent is told about its target when it is not an Android device; null (the default) for an Android device. */
    val streamGuidance: StreamLaneGuidance? get() = null

    /**
     * The `DEVICE` value a script gets: the serial for an Android device, the target's own key for any other target. It is also what the
     * run's script context carries as `deviceSerial`.
     */
    val scriptDeviceId: String

    // ── Screen and input ─────────────────────────────────────────────

    suspend fun screenshot(): SessionScreenshot

    /** Private evidence for the run or judge. Stream lanes must keep gestures bound to the image the agent actually saw. */
    suspend fun evidenceScreenshot(): SessionScreenshot = screenshot()

    /** The coordinate space of the latest screenshot (one is taken first when there is none): what normalized positions are scaled into. */
    suspend fun screenSpace(): DeviceScreenCoordinateSpace

    suspend fun tap(x: Int, y: Int): GestureResult

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = LANE_DEFAULT_SWIPE_MS): GestureResult

    suspend fun pressKey(key: String): String

    suspend fun inputText(text: String)

    // ── Log ──────────────────────────────────────────────────────────

    /** The log's size right now, after flushing the recorder's buffers, as a marker to read from later. */
    suspend fun logMarker(): Long

    /** Starts a new attempt's evidence window. A reconnecting source also remembers its connection at this marker. */
    suspend fun stepLogMarker(): Long = logMarker()

    /** Complete rows written at or after [offset], at most [limit] (1..500), optionally only those matching [tag] and [regex]. */
    suspend fun readLogSince(offset: Long, limit: Int = LANE_DEFAULT_LOG_READ_ROWS, tag: String? = null, regex: String? = null): LogRead

    /** Waits up to [timeoutMs] for a row (written at or after [sinceOffset]) whose message matches [regex], optionally restricted to [tag]. */
    suspend fun waitForLog(regex: String, tag: String?, sinceOffset: Long, timeoutMs: Long): LogWaitResult

    /** Watches [forMs] from [sinceOffset]: fails as soon as a matching row appears, passes when none did for the whole window. */
    suspend fun ensureAbsent(regex: String, tag: String?, sinceOffset: Long, forMs: Long): LogAbsentResult

    // ── Lifecycle ────────────────────────────────────────────────────

    /** Stops the recording on an IO thread; interruptible, so a bounded caller can give up. Safe to call more than once. */
    suspend fun close()

    /** For callers that are already off the UI and request threads (an IO lane's own cleanup, tests). */
    fun closeBlocking()

    // ── Capability-gated operations (each refuses unless the target overrides it) ──

    /** [LaneCapability.RESET_TARGET]: runs the target's reset script while the recording continues; the caller has the person's confirmation. */
    suspend fun resetTarget(): LaneResetResult = throw missing(LaneCapability.RESET_TARGET)

    /** [LaneCapability.ADB_SHELL]: the adb an `ADB_SHELL` script runs through. */
    fun adbTarget(): AdbScriptTarget = throw missing(LaneCapability.ADB_SHELL)

    /** [LaneCapability.DEVICE_STATE]: one property of the device for a `DeviceState` check. */
    suspend fun readDeviceState(key: String): DeviceStateReading = throw missing(LaneCapability.DEVICE_STATE)

    /** [LaneCapability.DEVICE_READY]: waits until the original device is authorized, shell-responsive and fully booted. */
    suspend fun waitForDeviceReady(timeoutMs: Long, onProgress: (Map<String, Any?>) -> Unit = {}): Map<String, Any?> =
        throw missing(LaneCapability.DEVICE_READY)

    /** [LaneCapability.SYSTEM_PANEL]: opens the notification shade or quick settings, or closes them. */
    suspend fun openSystemPanel(panel: SystemPanel): Unit = throw missing(LaneCapability.SYSTEM_PANEL)

    /** [LaneCapability.ROTATE]: turns the display to [rotation] quarter turns. */
    suspend fun rotateDevice(rotation: Int): Unit = throw missing(LaneCapability.ROTATE)

    /** [LaneCapability.LAUNCH_APP]. */
    suspend fun launchApp(packageName: String): Unit = throw missing(LaneCapability.LAUNCH_APP)

    /** [LaneCapability.OPEN_URL]. */
    suspend fun openUrl(url: String): Unit = throw missing(LaneCapability.OPEN_URL)

    /** [LaneCapability.INPUT_SEQUENCE]: runs one already-parsed short input batch under one input lock, then takes a final screenshot. */
    suspend fun performInputSequence(
        actions: List<DeviceInputAction>,
        onActionResult: (index: Int, result: DeviceInputActionResult) -> Unit = { _, _ -> },
        onFinalCaptureAttempted: () -> Unit = {},
        onInterrupted: (nextActionIndex: Int, reason: String) -> Unit = { _, _ -> },
    ): DeviceInputSequenceResult = throw missing(LaneCapability.INPUT_SEQUENCE)

    /** [LaneCapability.REPLAY]: plays a recorded or planned input list in order, without a final screenshot. */
    suspend fun performReplay(
        actions: List<DeviceInputAction>,
        onActionResult: (index: Int, result: DeviceInputActionResult) -> Unit = { _, _ -> },
    ): List<DeviceInputActionResult> = throw missing(LaneCapability.REPLAY)

    /** [LaneCapability.GESTURE]: follows [points] (pixels of the latest screenshot, times in ms from touch-down) with their timing. */
    suspend fun gesture(points: List<GesturePoint>): GesturePlayResult = throw missing(LaneCapability.GESTURE)

    /** [LaneCapability.UI_TREE]: a bounded read of the UI hierarchy, as an answer that is never a crash. */
    suspend fun readUiTreeBounded(timeoutMs: Long = LANE_MAX_UI_TREE_READ_TIMEOUT_MS): UiTreeRead = throw missing(LaneCapability.UI_TREE)

    /** [LaneCapability.UI_TREE]: a separate, bounded hierarchy observation near a screenshot. */
    suspend fun readUiStructure(): Map<String, Any?> = throw missing(LaneCapability.UI_TREE)

    /** [LaneCapability.UI_TREE]: the visible UI as a compact node list, bounds and tap points in screenshot pixels. */
    suspend fun dumpUiTree(): UiTreeSnapshot = throw missing(LaneCapability.UI_TREE)

    /** [LaneCapability.UI_TREE]: maps a bounded-read node to the latest screenshot coordinate space. */
    suspend fun mapUiNodeToScreenshot(node: UiNode, treeWidth: Int, treeHeight: Int): UiTreeNodeView = throw missing(LaneCapability.UI_TREE)
}

private fun LaneDevice.missing(capability: LaneCapability): LaneCapabilityMissing = LaneCapabilityMissing(capability, missingReason(capability))

/** True when the target has [capability]. */
internal fun LaneDevice.has(capability: LaneCapability): Boolean = capability in capabilities

/** True when the target has every capability in [required] (always true for an empty set). */
internal fun LaneDevice.hasAll(required: Set<LaneCapability>): Boolean = capabilities.containsAll(required)

/**
 * The adb [script] needs: null for a script that runs on the computer, the device's adb for an `ADB_SHELL` script
 * (refused with [LaneCapabilityMissing] without [LaneCapability.ADB_SHELL]).
 */
internal fun LaneDevice.adbTargetFor(script: TestScript): AdbScriptTarget? =
    if (script.target == ScriptTarget.ADB_SHELL) adbTarget() else null

private fun defaultMissingReason(capability: LaneCapability): String = when (capability) {
    LaneCapability.SCREEN -> "This target has no screen the agent can see."
    LaneCapability.TAP -> "This target has no control script, so it cannot be tapped."
    LaneCapability.SWIPE -> "This target has no control script, so it cannot be swiped."
    LaneCapability.KEYS -> "This target has no control script, so it cannot receive key presses."
    LaneCapability.TEXT -> "This target has no control script, so it cannot receive typed text."
    LaneCapability.LIVE_LOG -> "This target's log rows are not readable while it records."
    LaneCapability.LAUNCH_APP -> "Only an Android device can launch an app."
    LaneCapability.OPEN_URL -> "Only an Android device can open a URL."
    LaneCapability.UI_TREE -> "Only an Android device has a UI tree."
    LaneCapability.DEVICE_STATE -> "Only an Android device has device state to read."
    LaneCapability.SYSTEM_PANEL -> "Only an Android device has system panels."
    LaneCapability.ROTATE -> "Only an Android device can be rotated."
    LaneCapability.GESTURE -> "Only an Android device can play a timed gesture."
    LaneCapability.INPUT_SEQUENCE -> "Only an Android device can run an input sequence."
    LaneCapability.REPLAY -> "Only an Android device can replay recorded input."
    LaneCapability.DEVICE_READY -> "Only an Android device can be waited for until it is ready."
    LaneCapability.ADB_SHELL -> "This target is not an Android device, so a script that runs on the device cannot run."
    LaneCapability.RESET_TARGET -> "This target has no reset script configured."
}
