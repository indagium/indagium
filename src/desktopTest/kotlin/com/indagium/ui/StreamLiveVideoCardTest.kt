package com.indagium.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.LiveRecordingPreview
import com.indagium.capture.LiveRecordingPreviewState
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class StreamLiveVideoCardTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun theStatusWordFollowsThePreviewStateAndFinalizing() {
        assertEquals("Waiting for video…", streamLiveVideoStatus(LiveRecordingPreviewState.Waiting, finishing = false))
        assertEquals("Catching up…", streamLiveVideoStatus(LiveRecordingPreviewState.CatchingUp, finishing = false))
        assertEquals("Live", streamLiveVideoStatus(LiveRecordingPreviewState.Live, finishing = false))
        assertEquals("Finalizing video…", streamLiveVideoStatus(LiveRecordingPreviewState.Live, finishing = true))
        assertEquals("Preview unavailable", streamLiveVideoStatus(LiveRecordingPreviewState.Failed("x"), finishing = true))
    }

    @Test
    fun anMkvCardWaitsForTheFileAndStopsItsDecoderWhenItLeavesTheComposition() {
        val created = mutableListOf<LiveRecordingPreview>()
        var shown by mutableStateOf(true)
        val live = LiveStreamVideo(File(files.root, "never-written.mkv"), CaptureVideoContainer.MKV)
        rule.setContent {
            if (shown) StreamLiveVideoCard(live) { file -> LiveRecordingPreview(file, "card-test").also { created += it } }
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
        rule.setContent { StreamLiveVideoCard(live) { file -> LiveRecordingPreview(file, "card-test").also { created++ } } }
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
                LiveRecordingPreview(f, "card-test").also { created += it }
            }
        }
        finishing = true
        rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Finalizing video…")
        rule.waitUntil(10_000) { created.single().state.value == LiveRecordingPreviewState.Ended }
    }
}
