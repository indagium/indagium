package com.indagium.ui

import com.indagium.capture.CaptureExportResult
import com.indagium.capture.CaptureResetAction
import com.indagium.capture.StreamCaptureKind
import com.indagium.codec.annotationsToken
import com.indagium.model.Annotations
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.TestLaneTabRef
import com.indagium.testing.device.LANE_NOTES_FILE_NAME
import com.indagium.testing.device.LaneCapture
import com.indagium.testing.device.LaneLogSource
import com.indagium.testing.device.LaneMarkerOutcome
import com.indagium.testing.device.LaneMarkerRequest
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.device.streamLaneLogKind
import com.indagium.testing.device.streamLaneLogSource
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.label
import com.indagium.testing.run.LANE_STOP_WAIT_MS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

// How an AI test lane records a DLT or script target: through the SAME capture plan, recorder and tab a manual stream capture uses
// (AppState.beginStreamLaneCapture; see the "Stream-capture lanes" note there). This file adapts what AppState hands back to the engine's
// LaneCapture seam, and opens a lane (starts the capture, waits for its video and control scripts to come up, decides what the target can
// do). StreamLaneSession.kt is the LaneDevice on top.

/** What the launcher says on a disabled Start while an AI test lane holds the running capture. */
internal const val STREAM_LANE_HOLDS_CAPTURE_HINT = "A capture is in use by an AI test lane"

/** The line under a failed step's screenshot in a lane's marker. */
private const val STREAM_MARKER_SCREENSHOT_PROVENANCE = "Screenshot at the end of the step (AI test lane)"

private const val OPEN_POLL_MS = 50L
private const val DLT_MAGIC_BYTES = 4L

/** What a stream lane asks AppState for when it starts recording. */
internal class StreamLaneStart(
    val lane: TestLaneTabRef,
    val target: LaneTarget.Stream,
    /** The folder that holds the lane's recording (`<run>/lanes/<laneId>/capture`). */
    val captureRoot: File,
    /** The title of the lane's capture tab. */
    val title: String,
    /** The capture-script fingerprints the run started with; the lane refuses a script changed since. Null checks none (tests). */
    val approvedScripts: Map<String, String>? = null,
)

/** What a lane holds of its running stream capture, as the engine's capture adapter needs it (AppState implements it over its private run state). */
internal interface StreamLaneCaptureHandle {
    val lane: TestLaneTabRef
    val tabId: String
    val kind: StreamCaptureKind
    val profile: LogFormatProfile
    val hasVideo: Boolean
    val hasControl: Boolean

    /** What the target's reset script runs, or null when the capture has none. */
    val reset: CaptureResetAction?

    /** The recording file once it exists, else null. */
    val recording: File?

    /** Completes when the capture has started its tab, video and control, or ended without doing so. */
    val ready: Deferred<Unit>

    /** Completes when the capture is over and its files are finished. */
    val ended: Deferred<Unit>

    /**
     * Completes as soon as the capture stops recording, before its files are finished; [endReason] and [endedOnItsOwn] are final by
     * then. The default is [ended] (a fake in a test).
     */
    val stoppedRecording: Deferred<Unit> get() = ended

    /** The transport's or storage's own message for why the capture ended without Stop, or null. */
    val endReason: String?

    /** True when nobody stopped the capture: the connection dropped, the log script exited, a limit was reached. */
    val endedOnItsOwn: Boolean

    /** Set by the lane before it stops its capture, so that the end is not reported as lost. */
    var stopRequested: Boolean

    /** Flushes buffered rows and returns the frozen raw boundary when the receiver has its own input queue. */
    fun flush(): Long?

    /** Changes after a DLT reconnect and is null throughout the gap. */
    val liveLogGeneration: Long?

    /**
     * Opens, until [untilEpochMs] (wall clock), the window in which a target reset may drop the log connection: a DLT capture retries and
     * keeps recording into the same file. A script capture has no transport to retry, so only [resetWindowOpen] changes. A time in the past
     * closes it. The default does nothing (a fake in a test).
     */
    fun openResetWindow(untilEpochMs: Long) {}

    /** True while the window of [openResetWindow] is open. */
    val resetWindowOpen: Boolean get() = false

    /** Blocks up to [waitMs] until the capture's files are finished; true when they are. IO threads only. */
    fun awaitStopped(waitMs: Long): Boolean
}

/** True once the capture records no more (its files may still be being finished; see [StreamLaneCaptureHandle.stoppedRecording]). */
internal val StreamLaneCaptureHandle.hasStoppedRecording: Boolean get() = stoppedRecording.isCompleted

/** How long a lane waits for each part of opening a stream target; tests shorten them. */
internal data class StreamLaneWaits(
    /** For the capture to connect or start its script and bring its video and control scripts up. */
    val readyMs: Long = 30_000L,
    /** For the control script to answer `describe`; its answer decides which input tools the lane has. */
    val describeMs: Long = 15_000L,
    /** For a script that records DLT to write its first bytes; they tell stored frames from DLT Viewer text. */
    val dltFirstBytesMs: Long = 3_000L,
)

/** The recording of one stream lane for the engine. */
internal class StreamLaneCapture(
    private val app: AppState,
    private val handle: StreamLaneCaptureHandle,
    override val logFile: File,
    logKind: StreamLaneLogKind,
    private val laneDir: File,
) : LaneCapture {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lostSignal = CompletableDeferred<String>()
    private val stopped = AtomicBoolean(false)
    private val windowJobs = CopyOnWriteArrayList<Job>()
    private val markerProblems = CopyOnWriteArrayList<String>()
    private val tabNotes = LaneTabNotes(app, handle.tabId)

    /**
     * What the lane reads rows with: frames, live text or nothing (a complete file). Always over this capture's recording, which is
     * final only once the capture stopped recording: after Stop is asked ([isRecording] is false) its last bytes may still come, and a
     * step must not end in the middle of one of its lines.
     */
    val logSource: LaneLogSource = streamLaneLogSource(logKind, logFile) { !handle.hasStoppedRecording }

    override val readLogFile: File get() = logFile
    override val sessionDirectory: File = logFile.absoluteFile.parentFile ?: logFile.absoluteFile
    override val tabId: String get() = handle.tabId
    override val lost: Deferred<String> get() = lostSignal

    /** False once Stop was asked (by the lane or by anyone) or the capture is over: rows stop arriving. */
    override val isRecording: Boolean get() = !handle.stopRequested && !handle.hasStoppedRecording

    override val diagnostics: List<String>
        get() = buildList {
            app.liveStreamControl(handle.tabId)?.let { control ->
                control.shownError?.let { add("Control script: $it") }
                control.shownLastError?.let { add("Control script: $it") }
            }
            app.liveStreamVideo(handle.tabId)?.problem?.let { add("Video script: $it") }
            if (handle.hasStoppedRecording) handle.endReason?.let { add("Capture: $it") }
            markerProblems.forEach { add("Marker: $it") }
        }

    init {
        // The capture ending without our asking (Stop on the lane's tab, its tab closed, the DLT connection dropped, the log script
        // exited) ends the lane: nobody records any more, so its evidence would silently stop. Signalled on the capture's own thread the
        // moment it stops recording, before it finishes its files (seconds with a video), so the step running then is never judged on a
        // recording that has already ended.
        handle.stoppedRecording.invokeOnCompletion {
            if (!handle.stopRequested) lostSignal.complete(lostReason())
        }
    }

    private fun lostReason(): String {
        val label = if (handle.kind == StreamCaptureKind.DLT_TCP) "DLT" else "script"
        val reason = handle.endReason
        return when {
            reason != null -> "The lane's $label capture ended: $reason"
            handle.endedOnItsOwn && handle.kind != StreamCaptureKind.DLT_TCP && handle.resetWindowOpen ->
                "The lane's script capture ended: the log script exited during the target reset."
            handle.endedOnItsOwn -> "The lane's $label capture ended: the log script exited."
            else -> "The lane's $label capture was stopped."
        }
    }

    /** The recording's size at a record boundary, after the receiver's buffer was written out. Blocking file work. */
    override fun flushedLogLength(): Long {
        handle.flush()
        return logSource.completeLength()
    }

    /** The byte boundary for a log check, including any record that is still being written. */
    fun flushedRawLogLength(): Long = handle.flush() ?: logSource.length()

    override fun readScreen(): ByteArray = app.streamTabControl.readRawScreen(handle.tabId).bytes

    /**
     * Writes the marker the Mark issue button writes on the lane's tab: the Note with its header, the step's screenshot (stored in the notes,
     * under the Note) when there is one, and, once the trailing window has elapsed (in the background, [awaitMarkers] waits for it), the
     * LogRef to the rows around the press. A press that cannot be made (the recording is not on disk yet, or already over) is a
     * [LaneMarkerOutcome.Skipped] with the reason and is also listed in [diagnostics]; this never throws.
     */
    override suspend fun addMarker(request: LaneMarkerRequest): LaneMarkerOutcome = withContext(Dispatchers.IO) {
        if (!isRecording) return@withContext LaneMarkerOutcome.Skipped("The lane's recording already stopped.")
        var failure: String? = null
        val status = MarkerStatusSink {
            failure = it
            markerProblems += it
        }
        val begun = StreamMarkIssue(app, status, undoable = false).begin(handle.tabId, request.label, request.noteText)
            ?: return@withContext LaneMarkerOutcome.Skipped(failure ?: "The capture could not give a position for the marker.")
        val afterId = request.screenshotPng
            ?.let { begun.writer.attachScreenshot(begun.context, it, STREAM_MARKER_SCREENSHOT_PROVENANCE) } ?: begun.context.noteId
        windowJobs += scope.launch {
            @Suppress("TooGenericExceptionCaught") // The trailing window is a bonus: the note and screenshot are already in place.
            try {
                begun.writer.finishWindow(begun.context, afterId)
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                // Ignored: see the suppression above.
            }
        }
        LaneMarkerOutcome.Added(begun.context.marker.id, begun.context.noteId, screenshotAttached = afterId != begun.context.noteId)
    }

    override suspend fun awaitMarkers(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { windowJobs.toList().joinAll() }
    }

    /** Stops the capture (the strip's Stop, then a bounded wait for its files), writes the lane's notes next to its other files and ends the lane's jobs. */
    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        try {
            app.finishStreamLaneCapture(handle, LANE_STOP_WAIT_MS)
        } finally {
            persistNotes()
            tabNotes.release()
            scope.cancel()
        }
    }

    /** The lane's current notes: its tab's while the tab is open (or what it held when the user closed it), else what the lane wrote at its end. */
    private fun currentNotes(): Annotations? = tabNotes.current() ?: readLaneNotesFile(laneDir)

    /** Writes `lane-notes.ann` (the lane's tab's notes with every marker), or removes it when there are none: what the report and a reopen read. */
    private fun persistNotes() {
        val notes = runCatching { currentNotes() }.getOrNull()
        val file = File(laneDir, LANE_NOTES_FILE_NAME)
        if (notes == null || notes.blocks.isEmpty()) {
            runCatching { file.delete() }
        } else {
            runCatching { file.writeText(notes.annotationsToken()) }
        }
    }

    /**
     * The whole recording as the v6 stream ZIP (log, video, the lane's notes with every marker). While the lane still records it is saved
     * like a live Save ZIP (every complete record so far); after the capture stopped, from its finished files (waiting, bounded, for the
     * capture to finish writing them first). Blocking: call on IO. Throws with a sentence for the caller when it cannot be saved.
     */
    override fun exportArchive(destination: File): CaptureExportResult {
        val live = isRecording
        // Until the capture has finished, its manifest still names the video being written, which is not playable yet.
        if (!live) {
            check(handle.awaitStopped(LANE_STOP_WAIT_MS)) {
                "The lane's recording is still being finished (its video is being finalized). Try again in a moment."
            }
        }
        return app.exportStreamLaneArchive(
            recording = logFile,
            destination = destination,
            notes = currentNotes(),
            rows = app.tab(handle.tabId)?.logData,
            live = live,
            pinned = app.pinnedLogFormatProfile(handle.tabId),
        )
    }
}

/**
 * Starts a stream lane's capture, waits for it to come up and decides what its target can do. Blocking in steps (the waits are
 * [waits]): call on IO. On any failure the lane's capture is stopped again and the failure is rethrown with a sentence for the lane's error.
 */
@Suppress("TooGenericExceptionCaught") // Whatever fails while opening must stop the half-started capture first.
internal suspend fun openStreamLane(
    app: AppState,
    start: StreamLaneStart,
    laneDir: File,
    waits: StreamLaneWaits = StreamLaneWaits(),
): StreamLaneSession {
    val handle = app.beginStreamLaneCapture(start)
    try {
        val kind = start.target.label()
        checkNotNull(withTimeoutOrNull(waits.readyMs) { handle.ready.await() }) {
            "The $kind capture did not start within ${waits.readyMs / MILLIS_PER_SECOND} s."
        }
        val recording = checkNotNull(handle.recording?.takeUnless { handle.hasStoppedRecording }) {
            handle.endReason ?: "The $kind capture ended before it started recording."
        }
        if (handle.hasControl) awaitControlDescribed(app, handle, waits.describeMs)
        if (handle.kind == StreamCaptureKind.SCRIPT && handle.profile.engine == LogFormatEngine.DLT) awaitFirstBytes(handle, recording, waits.dltFirstBytesMs)
        val logKind = streamLaneLogKind(handle.kind, handle.profile, recording)
        val abilities = decideStreamLaneAbilities(
            label = kind,
            control = if (handle.hasControl) app.liveStreamControl(handle.tabId) else null,
            liveVideo = app.streamTabControl.liveVideoFile(handle.tabId) != null,
            logKind = logKind,
            resettable = handle.reset != null,
        )
        return StreamLaneSession(app, handle, laneDir, start.target, StreamLaneCapture(app, handle, recording, logKind, laneDir), abilities)
    } catch (failure: Throwable) {
        runCatching { app.finishStreamLaneCapture(handle, LANE_STOP_WAIT_MS) }
        throw failure
    }
}

private const val MILLIS_PER_SECOND = 1_000L

/** Waits for the control script's `describe` to answer (or fail), up to [waitMs]; what it said decides the lane's input tools. */
private suspend fun awaitControlDescribed(app: AppState, handle: StreamLaneCaptureHandle, waitMs: Long) {
    withTimeoutOrNull(waitMs) {
        while (!handle.hasStoppedRecording && app.liveStreamControl(handle.tabId)?.describing != false) delay(OPEN_POLL_MS)
    }
}

/** Waits for a script that records DLT to write its first bytes, up to [waitMs]; without them its file stays a complete file. */
private suspend fun awaitFirstBytes(handle: StreamLaneCaptureHandle, recording: File, waitMs: Long) {
    withTimeoutOrNull(waitMs) {
        while (!handle.hasStoppedRecording && (!recording.isFile || recording.length() < DLT_MAGIC_BYTES)) delay(OPEN_POLL_MS)
    }
}
