package com.indagium.ui

import com.indagium.capture.CaptureResetAction
import com.indagium.capture.StreamCaptureKind
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.TestLaneTabRef
import com.indagium.testing.device.StreamLaneLogKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    override fun flush() = Unit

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
