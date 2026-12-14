package com.indagium.testing

import com.indagium.capture.CaptureExportResult
import com.indagium.debug.DeviceScreenCoordinateSpace
import com.indagium.debug.encodeBoundedDeviceScreen
import com.indagium.testing.device.GestureResult
import com.indagium.testing.device.LANE_CAPTURE_DIRECTORY
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneCapabilityMissing
import com.indagium.testing.device.LaneCapture
import com.indagium.testing.device.LaneDevice
import com.indagium.testing.device.LaneLogSource
import com.indagium.testing.device.LaneLogWatcher
import com.indagium.testing.device.LaneMarkerOutcome
import com.indagium.testing.device.LaneMarkerRequest
import com.indagium.testing.device.LaneResetResult
import com.indagium.testing.device.LogAbsentResult
import com.indagium.testing.device.LogRead
import com.indagium.testing.device.LogWaitResult
import com.indagium.testing.device.LogcatLaneLogSource
import com.indagium.testing.device.NO_LANE_NOTES_REASON
import com.indagium.testing.device.SessionScreenshot
import com.indagium.testing.device.StreamLaneGuidance
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

// A lane target that is not an Android device: it offers exactly the capabilities a test hands it, drives nothing, and records every
// call it receives in [calls], so a test can show that the engine did not reach for something the target cannot do.

internal class FakeLaneCapture(override val logFile: File) : LaneCapture {
    override val sessionDirectory: File = logFile.parentFile
    override val isRecording: Boolean = true
    override val diagnostics: List<String> = emptyList()
    override val tabId: String? = null
    override val lost: Deferred<String> = CompletableDeferred()

    @Volatile
    var stopped = false

    override fun flushedLogLength(): Long = logFile.length()

    override fun readScreen(): ByteArray = fixturePng()

    override suspend fun addMarker(request: LaneMarkerRequest): LaneMarkerOutcome = LaneMarkerOutcome.Skipped(NO_LANE_NOTES_REASON)

    override suspend fun awaitMarkers(timeoutMs: Long) = Unit

    override fun stop() {
        stopped = true
    }

    override fun exportArchive(destination: File): CaptureExportResult = error("The fake capture exports nothing.")
}

internal class FakeLaneDevice(
    override val laneDir: File,
    override val capabilities: Set<LaneCapability>,
    override val supportedKeys: List<String> = listOf("HOME", "BACK"),
    private val logSourceFor: (File) -> LaneLogSource = { LogcatLaneLogSource(it) },
    /** True: the log methods read the real file through a [LaneLogWatcher], as a stream lane does; false: they only record the call. */
    private val readsLog: Boolean = false,
    /** Non-null makes it a DLT or script lane, as [com.indagium.ui.StreamLaneSession] is. */
    override val streamGuidance: StreamLaneGuidance? = null,
    /** Non-null: a tap never ends on its own, and once cancelled takes this long to clean up (a control script being killed). */
    private val hangingTapCleanupMs: Long? = null,
) : LaneDevice {
    /** Tap cleanups and log markers in the order they happened: a test checks no marker is taken while a tap still cleans up. */
    val timeline = CopyOnWriteArrayList<String>()

    private val file = File(File(laneDir, LANE_CAPTURE_DIRECTORY), "fake.log").also {
        it.parentFile.mkdirs()
        it.writeText("")
    }
    private val fakeCapture = FakeLaneCapture(file)
    override val capture: LaneCapture get() = fakeCapture
    override val targetLabel: String = "fake target"
    override val scriptDeviceId: String = "fake:1"
    private val source: LaneLogSource by lazy { logSourceFor(file) }
    private val watcher by lazy { LaneLogWatcher(source, { true }) { file.length() } }
    override val logSource: LaneLogSource get() = source

    /** The names of the operations the engine called on this device, in order. */
    val calls = CopyOnWriteArrayList<String>()

    override fun missingReason(capability: LaneCapability): String = "The fake target cannot do ${capability.name}."

    fun appendLog(text: String) = file.appendText(text)

    fun appendLogBytes(bytes: ByteArray) = file.appendBytes(bytes)

    var screenshotBytes: ByteArray? = null

    override suspend fun screenshot(): SessionScreenshot {
        calls += "screenshot"
        if (LaneCapability.SCREEN !in capabilities) throw LaneCapabilityMissing(LaneCapability.SCREEN, missingReason(LaneCapability.SCREEN))
        val bytes = screenshotBytes ?: fixturePng()
        val image = encodeBoundedDeviceScreen(bytes)
        return SessionScreenshot(bytes, image, DeviceScreenCoordinateSpace(image.width, image.height, image.sourceWidth, image.sourceHeight))
    }

    override suspend fun screenSpace(): DeviceScreenCoordinateSpace = screenshot().space

    override suspend fun tap(x: Int, y: Int): GestureResult {
        calls += "tap"
        hangingTapCleanupMs?.let { cleanupMs ->
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(cleanupMs) }
                timeline += "tap cleaned up"
            }
        }
        return GestureResult(listOf(x, y), listOf(x, y))
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): GestureResult {
        calls += "swipe"
        return GestureResult(listOf(x1, y1, x2, y2), listOf(x1, y1, x2, y2))
    }

    override suspend fun pressKey(key: String): String {
        calls += "pressKey"
        return key.uppercase()
    }

    override suspend fun inputText(text: String) {
        calls += "inputText"
    }

    override suspend fun logMarker(): Long = file.length().also { timeline += "marker" }

    override suspend fun readLogSince(offset: Long, limit: Int, tag: String?, regex: String?): LogRead {
        calls += "readLogSince"
        if (readsLog) return watcher.readSince(offset, limit, tag, regex)
        return LogRead(emptyList(), offset, more = false)
    }

    override suspend fun waitForLog(regex: String, tag: String?, sinceOffset: Long, timeoutMs: Long): LogWaitResult {
        calls += "waitForLog"
        if (readsLog) return watcher.waitFor(regex, tag, sinceOffset, timeoutMs)
        return LogWaitResult.TimedOut(sinceOffset, timeoutMs, recording = true)
    }

    override suspend fun ensureAbsent(regex: String, tag: String?, sinceOffset: Long, forMs: Long): LogAbsentResult {
        calls += "ensureAbsent"
        if (readsLog) return watcher.ensureAbsent(regex, tag, sinceOffset, forMs)
        return LogAbsentResult.Absent(sinceOffset, forMs)
    }

    override suspend fun resetTarget(): LaneResetResult {
        calls += "resetTarget"
        if (LaneCapability.RESET_TARGET !in capabilities) throw LaneCapabilityMissing(LaneCapability.RESET_TARGET, missingReason(LaneCapability.RESET_TARGET))
        return LaneResetResult(0, false, "rebooted", "Reset script finished.")
    }

    override suspend fun close() = closeBlocking()

    override fun closeBlocking() {
        fakeCapture.stop()
    }
}
