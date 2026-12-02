package com.indagium.ui

import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The strip's pure rules: what the chip, timer, status line, video pill and storage meter say for a DLT or script recording. */
class StreamCaptureStripModelTest {
    @get:Rule val files = TemporaryFolder()

    private fun manifest(
        kind: StreamCaptureKind = StreamCaptureKind.SCRIPT,
        state: StreamCaptureState = StreamCaptureState.STOPPED,
        videoFileName: String? = null,
        endedEpochMs: Long? = 5_000L,
    ) = StreamCaptureManifest(
        kind = kind, title = "Camera logs", endpoint = if (kind == StreamCaptureKind.DLT_TCP) "ecu.local:3490" else null,
        profileJson = "{}", recordingFileName = "r.log", startedEpochMs = 1_000L, endedEpochMs = endedEpochMs, state = state,
        videoFileName = videoFileName,
    )

    @Test
    fun theChipNamesTheSourceTheWayTheLogcatChipNamesADevice() {
        assertEquals(StreamSourceChip("DLT", "ecu.local:3490"), streamSourceChip(manifest(StreamCaptureKind.DLT_TCP), "DLT — ecu.local"))
        assertEquals(StreamSourceChip("Camera logs", "Script"), streamSourceChip(manifest(), "tab title"))
        assertEquals(StreamSourceChip("tab title", ""), streamSourceChip(null, "tab title"))
    }

    @Test
    fun theTimerRunsToNowWhileRecordingAndStopsAtTheRecordingsEnd() {
        val stopped = manifest()
        assertEquals(10_000L, streamElapsedMs(StreamStripPhase.RECORDING, manifest(endedEpochMs = null), 11_000L, null))
        assertEquals(4_000L, streamElapsedMs(StreamStripPhase.STOPPED, stopped, 99_000L, 77_000L))
        assertEquals(76_000L, streamElapsedMs(StreamStripPhase.STOPPED, manifest(endedEpochMs = null), 99_000L, 77_000L))
        assertEquals(0L, streamElapsedMs(StreamStripPhase.STOPPED, manifest(endedEpochMs = null), 99_000L, null))
        assertEquals(0L, streamElapsedMs(StreamStripPhase.RECORDING, null, 99_000L, null))
        assertEquals(0L, streamElapsedMs(StreamStripPhase.RECORDING, manifest(), 500L, null))
    }

    @Test
    fun aManifestStillMarkedRecordingOnATabThatIsNotRecordingIsInterrupted() {
        assertEquals(StreamStripPhase.RECORDING, streamStripPhase(true, manifest(state = StreamCaptureState.RECORDING)))
        assertEquals(StreamStripPhase.INTERRUPTED, streamStripPhase(false, manifest(state = StreamCaptureState.RECORDING)))
        assertEquals(StreamStripPhase.STOPPED, streamStripPhase(false, manifest()))
        assertEquals(StreamStripPhase.STOPPED, streamStripPhase(false, null))
    }

    @Test
    fun theStatusLineKeepsOnlyWhatTheClusterDoesNotSay() {
        assertNull(streamStatusDetail(null))
        assertNull(streamStatusDetail("Receiving DLT"))
        assertNull(streamStatusDetail("Receiving script output · Video script started"))
        assertNull(streamStatusDetail("Recording saved · Video saved"))
        assertEquals("Recording output. Rows will load when capture ends.", streamStatusDetail("Recording output. Rows will load when capture ends."))
        assertEquals("Could not start video. no camera", streamStatusDetail("Receiving script output · Could not start video. no camera"))
        assertEquals("Capture reached the session storage limit.", streamStatusDetail("Capture reached the session storage limit. · Recording saved"))
        assertEquals("No log rows received", streamStatusDetail("No log rows received"))
    }

    @Test
    fun theVideoPillAppearsOnlyForARecordingWithAVideoScript() {
        val withVideo = manifest(videoFileName = "r-video.mp4")
        assertNull(streamVideoPill(StreamStripPhase.RECORDING, false, manifest(), "Receiving DLT"))
        assertEquals(StreamVideoPill.RECORDING, streamVideoPill(StreamStripPhase.RECORDING, true, withVideo, "Receiving script output · Video script started"))
        assertEquals(
            StreamVideoPill.FAILED,
            streamVideoPill(StreamStripPhase.RECORDING, true, manifest(), "Receiving script output · $STREAM_VIDEO_START_FAILED. no camera"),
        )
        assertNull(streamVideoPill(StreamStripPhase.RECORDING, true, manifest(), "Receiving script output"), "a video still starting shows nothing yet")
        assertEquals(StreamVideoPill.SAVED, streamVideoPill(StreamStripPhase.STOPPED, false, withVideo, null))
        assertNull(streamVideoPill(StreamStripPhase.STOPPED, false, manifest(), null))
        assertNull(streamVideoPill(StreamStripPhase.INTERRUPTED, false, withVideo, null))
        assertEquals("Video REC", StreamVideoPill.RECORDING.label)
    }

    @Test
    fun theMeterAddsTheVideoToTheRecordingAndMeasuresItAgainstTheSessionLimit() {
        val directory = files.newFolder()
        File(directory, "r.log").writeBytes(ByteArray(100))
        File(directory, "r-video.mp4").writeBytes(ByteArray(400))
        val path = File(directory, "r.log").path

        assertEquals(500L, streamDiskStats(path, "r-video.mp4").bytes)
        assertEquals(100L, streamDiskStats(path, null).bytes)
        assertEquals(100L, streamDiskStats(path, "../r-video.mp4").bytes, "a video name with a path is ignored")
        assertEquals(StreamDiskStats(), streamDiskStats(null, null))
        assertEquals(StreamDiskStats(), streamDiskStats("/archive.zip!entry.log", null))
        assertNull(streamStorageLimitBytes(0L))
        assertNull(streamStorageLimitBytes(-1L))
        assertEquals(1_000L, streamStorageLimitBytes(1_000L))
    }

    @Test
    fun theCompactTooltipMentionsAv1OnlyWithAVideo() {
        assertEquals("Save the complete recording as Indagium Compact (.ind, zstd log)", streamSaveCompactTooltip(false))
        assertEquals("Save the complete recording as Indagium Compact (.ind, zstd log + AV1)", streamSaveCompactTooltip(true))
    }
}
