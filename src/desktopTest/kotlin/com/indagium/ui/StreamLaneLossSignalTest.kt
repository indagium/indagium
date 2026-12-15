package com.indagium.ui

import com.indagium.capture.CaptureResetAction
import com.indagium.capture.StreamCaptureKind
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.TestLaneTabRef
import com.indagium.testing.device.LaneCapabilityMissing
import com.indagium.testing.device.LogAbsentResult
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A stream lane capture handle with no capture behind it: a test completes its signals and sets its fields itself. */
internal class FakeStreamLaneHandle(
    override val kind: StreamCaptureKind = StreamCaptureKind.DLT_TCP,
    override val profile: LogFormatProfile = LogFormatProfile(id = "automotive-dlt", name = "DLT", engine = LogFormatEngine.DLT),
) : StreamLaneCaptureHandle {
    override val lane = TestLaneTabRef("run-1", "lane-1")
    override val tabId = "t-lane"
    override val hasVideo = true
    override val hasControl = false
    override val reset: CaptureResetAction? = null
    override val recording: File? = null
    override val ready: Deferred<Unit> = CompletableDeferred(Unit)
    override val ended = CompletableDeferred<Unit>()
    override val stoppedRecording = CompletableDeferred<Unit>()
    override var endReason: String? = null
    override var endedOnItsOwn = false
    override var stopRequested = false

    override var liveLogGeneration: Long? = 0L

    /** What [flush] does: null reads the file's size; a test makes it throw. */
    var onFlush: () -> Long? = { null }

    override fun flush(): Long? = onFlush()

    override fun awaitStopped(waitMs: Long) = ended.isCompleted
}

/** When a stream lane learns that its recording is over: the moment the capture stops recording, not once its files are finished. */
class StreamLaneLossSignalTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun aStepEndTakenWhileTheCaptureStopsIsTheEndOfAWholeLine() {
        val app = AppState(autosaveFile = File(files.newFolder(), "workspace.cache"), autoExportNotes = false)
        try {
            val profile = LogFormatProfile(id = "lane-cri", name = "CRI", engine = LogFormatEngine.CRI)
            val handle = FakeStreamLaneHandle(StreamCaptureKind.SCRIPT, profile)
            val whole = "2024-01-01T00:00:00.000000000Z stdout F ready\n"
            val log = files.newFile("lane.log").also { it.writeText(whole + "2024-01-01T00:00:01.000000000Z stdout F login fai") }
            val capture = StreamLaneCapture(app, handle, log, StreamLaneLogKind.Text(profile), files.newFolder())

            handle.stopRequested = true
            assertFalse(capture.isRecording)
            assertEquals(whole.length.toLong(), capture.flushedLogLength(), "the script may still finish the last line")

            handle.stoppedRecording.complete(Unit)
            assertEquals(log.length(), capture.flushedLogLength(), "nothing more is written")
        } finally {
            app.close()
        }
    }

    private fun laneCapture(app: AppState, handle: FakeStreamLaneHandle) =
        StreamLaneCapture(app, handle, files.newFile("lane.dlt"), StreamLaneLogKind.Dlt, files.newFolder())

    @Test
    fun absenceRequiresContinuousDltCoverageFromTheStepMarkerEvenWhenTheFileDidNotGrow() {
        val app = AppState(autosaveFile = File(files.newFolder(), "workspace.cache"), autoExportNotes = false)
        try {
            val handle = FakeStreamLaneHandle()
            val target = LaneTarget.Stream(StreamTargetKind.DLT, null, "Bench", "127.0.0.1:3490", null, null)
            val abilities = decideStreamLaneAbilities("Bench", null, liveVideo = false, logKind = StreamLaneLogKind.Dlt)
            val session = StreamLaneSession(app, handle, files.newFolder(), target, laneCapture(app, handle), abilities)
            runBlocking {
                val start = session.stepLogMarker()
                handle.liveLogGeneration = null
                assertFailsWith<LaneCapabilityMissing> { session.ensureAbsent("error", null, start, 0L) }
                handle.liveLogGeneration = 1L
                assertEquals(start, session.logMarker(), "an intermediate marker must not erase the outage")
                assertFailsWith<LaneCapabilityMissing> { session.ensureAbsent("error", null, start, 0L) }
                val next = session.stepLogMarker()
                assertEquals(start, next)
                assertIs<LogAbsentResult.Absent>(session.ensureAbsent("error", null, next, 0L))
            }
        } finally {
            app.close()
        }
    }

    @Test
    fun aStepWhoseStartMarkerCouldNotBeTakenHasNoLogEvidenceUntilTheNextMarker() {
        val app = AppState(autosaveFile = File(files.newFolder(), "workspace.cache"), autoExportNotes = false)
        try {
            val handle = FakeStreamLaneHandle()
            val target = LaneTarget.Stream(StreamTargetKind.DLT, null, "Bench", "127.0.0.1:3490", null, null)
            val abilities = decideStreamLaneAbilities("Bench", null, liveVideo = false, logKind = StreamLaneLogKind.Dlt)
            val session = StreamLaneSession(app, handle, files.newFolder(), target, laneCapture(app, handle), abilities)
            runBlocking {
                handle.onFlush = { throw IOException("the writer is stuck") }
                assertFailsWith<IOException> { session.stepLogMarker() }
                handle.onFlush = { null }
                // The step falls back to the previous attempt's offset: none of what that covers may decide this one.
                assertFailsWith<LaneCapabilityMissing> { session.ensureAbsent("error", null, 0L, 0L) }
                assertFailsWith<LaneCapabilityMissing> { session.waitForLog("error", null, 0L, 0L) }
                assertFailsWith<LaneCapabilityMissing> { session.readLogSince(0L, 10, null, null) }

                val next = session.stepLogMarker()
                assertIs<LogAbsentResult.Absent>(session.ensureAbsent("error", null, next, 0L))
            }
        } finally {
            app.close()
        }
    }

    @Test
    fun aConnectionThatDropsIsALossBeforeTheCaptureHasFinishedItsVideo() {
        val app = AppState(autosaveFile = File(files.newFolder(), "workspace.cache"), autoExportNotes = false)
        try {
            val handle = FakeStreamLaneHandle()
            val capture = laneCapture(app, handle)
            assertFalse(capture.lost.isCompleted)

            handle.endReason = "The connection dropped."
            handle.endedOnItsOwn = true
            handle.stoppedRecording.complete(Unit)

            // No wait: the video is still being finished (ended is not complete), and the lane already knows.
            assertFalse(handle.ended.isCompleted)
            assertTrue(capture.lost.isCompleted)
            @Suppress("OPT_IN_USAGE")
            assertEquals("The lane's DLT capture ended: The connection dropped.", capture.lost.getCompleted())
        } finally {
            app.close()
        }
    }

    @Test
    fun aStopTheLaneAskedForIsNeverALoss() {
        val app = AppState(autosaveFile = File(files.newFolder(), "workspace.cache"), autoExportNotes = false)
        try {
            val handle = FakeStreamLaneHandle()
            val capture = laneCapture(app, handle)

            handle.stopRequested = true
            handle.stoppedRecording.complete(Unit)
            handle.ended.complete(Unit)

            assertFalse(capture.lost.isCompleted)
        } finally {
            app.close()
        }
    }
}
