package com.indagium.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.FakeAudioLines
import com.indagium.capture.LiveRecordingPreview
import com.indagium.capture.LiveRecordingPreviewState
import com.indagium.capture.ScriptControlAction
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.capture.StreamingMkvWriter
import com.indagium.capture.SyntheticH264Fixture
import com.indagium.capture.SyntheticOpusFixture
import com.indagium.capture.feedRecording
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val JOIN_MS = 10_000L

@OptIn(ExperimentalTestApi::class)
class StreamLiveVideoCardTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    private fun leaseOf(preview: LiveRecordingPreview) = LivePreviewLease(preview, preview::close)

    @Test
    fun aVideoStopIsStillFinishingIsStillChangingButNoLongerTheScreen() {
        val file = File(files.root, "video.mkv")
        val finishing = LiveStreamVideo(file, CaptureVideoContainer.MKV, finishing = true, writing = { false })
        assertTrue(finishing.fileMayStillChange, "Stop is finishing it: a cut now is still a live one (an MP4 has no index yet)")
        assertFalse(finishing.stillRecording, "its picture is not the screen now")
        val ended = LiveStreamVideo(file, CaptureVideoContainer.MKV, writing = { false })
        assertFalse(ended.fileMayStillChange, "nothing writes it any more: it is final")
        assertFalse(ended.stillRecording)
        val writing = LiveStreamVideo(file, CaptureVideoContainer.MKV, problemKind = LiveVideoProblemKind.EXITED, writing = { true })
        assertTrue(writing.fileMayStillChange, "the wrapper exited, a process it started still writes the file")
    }

    @Test
    fun aScriptThatEndedWhileAWriterItLeftMayResumeIsNotEndedForGood() {
        val file = File(files.root, "video.mkv")
        val paused = LiveStreamVideo(
            file, CaptureVideoContainer.MKV, problem = "Video script ended before Stop.", problemKind = LiveVideoProblemKind.EXITED,
            writing = { false }, mayStillWrite = { true }, writersMayResume = true,
        )
        assertFalse(paused.stillRecording, "its picture is not the screen while nothing writes it")
        assertFalse(paused.endedForGood, "a writer the script left (its Windows job still runs) may write again: the picture keeps following")
        assertTrue(paused.copy(writersMayResume = false).endedForGood, "once nothing can write it, no more is coming")
        assertTrue(paused.copy(problem = null, problemKind = null, writersMayResume = false, writing = { true }).stillRecording)
        assertTrue(paused.copy(mayStillWrite = { false }).endedForGood)
        assertTrue(paused.copy(finishing = true).endedForGood)
    }

    @Test
    fun theStatusWordFollowsThePreviewStateAndFinalizing() {
        assertEquals("Waiting for video…", streamLiveVideoStatus(LiveRecordingPreviewState.Waiting, finishing = false))
        assertEquals("Catching up…", streamLiveVideoStatus(LiveRecordingPreviewState.CatchingUp, finishing = false))
        assertEquals("Live", streamLiveVideoStatus(LiveRecordingPreviewState.Live, finishing = false))
        assertEquals("Finalizing video…", streamLiveVideoStatus(LiveRecordingPreviewState.Live, finishing = true))
        assertEquals("Preview unavailable", streamLiveVideoStatus(LiveRecordingPreviewState.Failed("x"), finishing = true))
    }

    @Test
    fun theStatusWordNamesAScriptThatStoppedOrHasWrittenNothing() {
        val live = LiveRecordingPreviewState.Waiting
        assertEquals("Video script stopped", streamLiveVideoStatus(live, finishing = false, LiveVideoProblemKind.EXITED))
        assertEquals("No video yet", streamLiveVideoStatus(live, finishing = false, LiveVideoProblemKind.NO_OUTPUT))
        assertEquals("Finalizing video…", streamLiveVideoStatus(live, finishing = true, LiveVideoProblemKind.EXITED))
    }

    @Test
    fun aProblemTakesThePlaceOfTheEmptyPictureAndChangesTheStatus() {
        var video by mutableStateOf(LiveStreamVideo(File(files.root, "never-written.mkv"), CaptureVideoContainer.MKV))
        rule.setContent { StreamLiveVideoCard(video) { file -> leaseOf(LiveRecordingPreview(file, "card-test")) } }
        rule.onNodeWithTag("stream-live-video-problem").assertDoesNotExist()
        rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Waiting for video…")

        video = video.copy(problem = "Video script exited with code 3. camera not found", problemKind = LiveVideoProblemKind.EXITED)
        rule.onNodeWithTag("stream-live-video-problem").assertTextEquals("Video script exited with code 3. camera not found")
        rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Video script stopped")

        val hint = "No video yet: the video script has written nothing for 10 s. Run it in a terminal with the same parameters to see why."
        video = video.copy(problem = hint, problemKind = LiveVideoProblemKind.NO_OUTPUT)
        rule.onNodeWithTag("stream-live-video-problem").assertTextEquals(hint)
        rule.onNodeWithTag("stream-live-video-status").assertTextEquals("No video yet")

        video = video.copy(problem = null, problemKind = null)
        rule.onNodeWithTag("stream-live-video-problem").assertDoesNotExist()
        rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Waiting for video…")
    }

    @Test
    fun aLaterExitShowsTheTextInAStripAboveTheLastFrame() {
        val recording = LiveAudioRecording()
        val created = mutableListOf<LiveRecordingPreview>()
        var video by mutableStateOf(LiveStreamVideo(recording.file, CaptureVideoContainer.MKV))
        try {
            rule.setContent {
                StreamLiveVideoCard(video) { f -> leaseOf(LiveRecordingPreview(f, "card-test").also { created += it }) }
            }
            rule.waitUntil(10_000) { created.singleOrNull()?.frame?.value != null }
            rule.onNodeWithTag("stream-live-video-problem-strip").assertDoesNotExist()
            video = video.copy(problem = "Video script exited with code 1.", problemKind = LiveVideoProblemKind.EXITED)
            rule.onNodeWithTag("stream-live-video-problem-strip").assertTextEquals("Video script exited with code 1.")
            rule.onNodeWithTag("stream-live-video-problem").assertDoesNotExist()
            rule.onNodeWithTag("stream-control-picture").assertExists()
        } finally {
            recording.end()
        }
    }

    @Test
    fun anEndedDecoderLeavesTheLastFrameVisibleWithoutTouchControls() {
        val recording = LiveAudioRecording()
        val preview = LiveRecordingPreview(recording.file, "card-test")
        val video = LiveStreamVideo(recording.file, CaptureVideoContainer.MKV)
        val control = StreamControlState("control", ScriptControlCapabilities(1280, 720, emptyList(), setOf(ScriptControlAction.TAP)))
        var taps = 0
        val actions = StreamControlActions(tap = { _, _ -> taps++; true })
        try {
            rule.setContent { StreamLiveVideoCard(video, control, actions) { leaseOf(preview) } }
            rule.waitUntil(JOIN_MS) { preview.state.value == LiveRecordingPreviewState.Live }
            rule.onNodeWithTag("stream-control-picture").performTouchInput { click() }
            assertEquals(1, taps)
            preview.finish()
            rule.waitUntil(JOIN_MS) { preview.state.value == LiveRecordingPreviewState.Ended }
            rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Preview ended")
            rule.onNodeWithTag("stream-control-picture").performTouchInput { click() }
            assertEquals(1, taps)
        } finally {
            preview.close()
            recording.end()
        }
    }

    @Test
    fun anMkvCardWaitsForTheFileAndStopsItsDecoderWhenItLeavesTheComposition() {
        val created = mutableListOf<LiveRecordingPreview>()
        var shown by mutableStateOf(true)
        val live = LiveStreamVideo(File(files.root, "never-written.mkv"), CaptureVideoContainer.MKV)
        rule.setContent {
            if (shown) StreamLiveVideoCard(live) { file -> leaseOf(LiveRecordingPreview(file, "card-test").also { created += it }) }
        }
        rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Waiting for video…")
        assertEquals(1, created.size)
        shown = false
        rule.waitForIdle()
        assertTrue(created.single().awaitStopped(10_000), "a hidden tile decodes nothing")
    }

    @Test
    fun anMp4CardCreatesNoDecoder() {
        var created = 0
        val live = LiveStreamVideo(File(files.root, "x.mp4"), CaptureVideoContainer.MP4)
        rule.setContent { StreamLiveVideoCard(live) { file -> leaseOf(LiveRecordingPreview(file, "card-test").also { created++ }) } }
        rule.onNodeWithTag("stream-live-video-hint").assertTextEquals(STREAM_LIVE_VIDEO_MP4_HINT)
        assertEquals(0, created)
    }

    @Test
    fun finishingEndsThePreviewAndSaysSo() {
        val created = mutableListOf<LiveRecordingPreview>()
        var finishing by mutableStateOf(false)
        val file = File(files.root, "growing.mkv")
        rule.setContent {
            StreamLiveVideoCard(LiveStreamVideo(file, CaptureVideoContainer.MKV, finishing)) { f ->
                leaseOf(LiveRecordingPreview(f, "card-test").also { created += it })
            }
        }
        finishing = true
        rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Finalizing video…")
        rule.waitUntil(10_000) { created.single().state.value == LiveRecordingPreviewState.Ended }
    }

    /** A growing MKV with a picture and a sound track (the sound stays silent for a second, then beeps), written at its own speed. */
    private inner class LiveAudioRecording {
        val video = SyntheticH264Fixture(frameCount = 75, gop = 10)
        val audio = SyntheticOpusFixture(packetCount = 150, toneFromPacket = 50, toneUntilPacket = 80)
        val file = File(files.root, "with-audio.mkv")
        val writer = StreamingMkvWriter(file, clusterTimeLimitMs = 100, clusterSizeLimitBytes = 2_048).also {
            it.start(video.width, video.height, video.extradata)
            it.addAudio(48_000, 2, audio.extradata)
        }
        val failed = AtomicBoolean()
        val feeder = feedRecording(writer, video, audio, 0, video.samples.size, failed)

        fun end() {
            feeder.join(JOIN_MS)
            writer.finish()
            writer.close()
        }
    }

    @Test
    fun theSpeakerButtonShowsOnlyForARecordingWithSoundAndFlipsTheSetting() {
        val recording = LiveAudioRecording()
        var enabled by mutableStateOf(false)
        val created = mutableListOf<LiveRecordingPreview>()
        try {
            rule.setContent {
                StreamLiveVideoCard(
                    LiveStreamVideo(recording.file, CaptureVideoContainer.MKV),
                    liveAudioEnabled = enabled,
                    onToggleLiveAudio = { enabled = !enabled },
                ) { f -> leaseOf(LiveRecordingPreview(f, "card-test", audioLineFactory = FakeAudioLines()::open).also { created += it }) }
            }
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("stream-live-audio-toggle").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("stream-live-audio-toggle").performClick()
            assertTrue(enabled, "the click asks for the live-audio setting to turn on")
            rule.onNodeWithTag("stream-live-audio-toggle").performClick()
            assertFalse(enabled)
        } finally {
            recording.end()
        }
    }

    @Test
    fun aRecordingWithoutSoundHasNoSpeakerButton() {
        val live = LiveStreamVideo(File(files.root, "never-written.mkv"), CaptureVideoContainer.MKV)
        rule.setContent { StreamLiveVideoCard(live) { file -> leaseOf(LiveRecordingPreview(file, "card-test")) } }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag("stream-live-audio-toggle").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun soundPlaysOnlyWhileTheCardIsComposedAndTheSettingIsOn() {
        val recording = LiveAudioRecording()
        val lines = FakeAudioLines()
        var shown by mutableStateOf(true)
        var enabled by mutableStateOf(true)
        val created = mutableListOf<LiveRecordingPreview>()
        try {
            rule.setContent {
                if (shown) {
                    StreamLiveVideoCard(
                        LiveStreamVideo(recording.file, CaptureVideoContainer.MKV),
                        liveAudioEnabled = enabled,
                    ) { f -> leaseOf(LiveRecordingPreview(f, "card-test", audioLineFactory = lines::open).also { created += it }) }
                }
            }
            rule.waitUntil(10_000) { lines.bytesWritten > 0 }
            // The card leaves the composition (the tile is gone) while the capture goes on: the sound stops and the line is released.
            shown = false
            rule.waitUntil(10_000) { lines.closed == lines.opened }
            val written = lines.bytesWritten
            Thread.sleep(300)
            assertEquals(written, lines.bytesWritten, "nothing plays once the card is gone")
            assertTrue(created.single().awaitStopped(10_000), "its decoder stops with the card too")
        } finally {
            recording.end()
        }
    }

    @Test
    fun aPreviewNobodyEnabledSoundOnMakesNoSoundOnItsOwn() {
        val recording = LiveAudioRecording()
        val lines = FakeAudioLines()
        // The AI's hold on the picture: a preview with no card that switched sound on.
        val preview = LiveRecordingPreview(recording.file, "ai-hold-test", audioLineFactory = lines::open)
        try {
            rule.waitUntil(10_000) { preview.state.value == LiveRecordingPreviewState.Live }
            assertTrue(preview.hasAudio.value)
            Thread.sleep(500)
            assertEquals(0, lines.opened)
        } finally {
            preview.close()
            recording.end()
        }
    }
}
