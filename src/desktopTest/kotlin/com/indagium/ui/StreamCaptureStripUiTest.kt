package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureState
import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.TabContentState
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val WAIT_MS = 15_000L
private const val MANIFEST_READ_MS = 500L
private const val OPEN_TAG = "stream-snapshot-open"
private const val SAVE_TAG = "stream-snapshot-save"
private const val INCLUDE_VIDEO_TAG = "stream-snapshot-include-video"

/** The DLT and script capture strip next to the Logcat one: chip, timer, meter, follow badges, video pill, and the no-video popover. */
@OptIn(ExperimentalTestApi::class)
class StreamCaptureStripUiTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aLiveDltCaptureShowsTheChipTimerMeterAndFollowBadgesAndNoVideoPill() {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    rule.waitUntil(WAIT_MS) { state.tab(tabId)?.tailing == true }
                    peer.getOutputStream().apply {
                        write(dltTestFrame("First message"))
                        flush()
                    }
                    rule.waitUntil(WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
                    showStrip(state, tabId)
                    waitForNode("capture-stream-chip")

                    rule.onAllNodesWithText("DLT").assertCountIs(1)
                    rule.onAllNodesWithText("${address.hostAddress}:${server.localPort}").assertCountIs(1)
                    rule.onAllNodesWithText(" / ", substring = true).assertCountAtLeast(1) // the meter, against the session limit
                    rule.onAllNodesWithText("↓ Filtered").assertCountIs(1)
                    rule.onAllNodesWithText("Video REC").assertCountIs(0)
                    rule.onAllNodesWithText("Video saved").assertCountIs(0)
                    rule.onAllNodesWithText("Receiving DLT").assertCountIs(0)
                    rule.onAllNodesWithTag("capture-stream-status-detail").assertCountIs(0)
                    rule.onNodeWithTag("capture-stream-mark-issue").assertIsEnabled()
                    rule.onNodeWithTag(OPEN_TAG).assertIsEnabled()
                    rule.onNodeWithTag("capture-stream-stop").performClick()

                    rule.waitUntil(WAIT_MS) { state.manualCaptureTabId == null }
                    waitForText("Stopped · ", substring = true)
                    rule.onAllNodesWithText("↓ Filtered").assertCountIs(0)
                    rule.onAllNodesWithText("Save ZIP").assertCountAtLeast(1)
                    rule.onAllNodesWithText("Video saved").assertCountIs(0)
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aScriptCaptureWithAVideoScriptShowsVideoRecThenVideoSaved() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        File(directory, "video.sh").writeText("cp sample.mkv \"${'$'}{1#--output=}\"\nIFS= read -r stop\n")
        val logs = File(directory, "rows.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(
                ScriptVideoConfiguration("camera", "Camera", CaptureScript(File(directory, "video.sh").path), container = CaptureVideoContainer.MKV),
            )
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            showStrip(state, tabId)
            waitForText("Video REC")
            rule.onAllNodesWithText("Live rows").assertCountIs(1)
            rule.onAllNodesWithText("Script").assertCountIs(1)

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(WAIT_MS) { state.manualCaptureTabId == null }
            waitForText("Video saved")
            rule.onAllNodesWithText("Video REC").assertCountIs(0)
        } finally {
            state.close()
        }
    }

    @Test
    fun aStoppedDltRecordingsSnapshotPopoverNeverMentionsVideo() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = seedStreamRecording(
                directory, "dlt", "capture.dlt", dltStorageHeader() + dltTestFrame("one") + dltStorageHeader() + dltTestFrame("two"),
                StreamCaptureKind.DLT_TCP, "DLT — host", "automotive-dlt", endpoint = "host:3490",
            )
            val tabId = requireNotNull(state.openFile(recording))
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
            showStrip(state, tabId)
            waitForNode("capture-stream-chip")
            rule.onAllNodesWithText("host:3490").assertCountIs(1)
            rule.onAllNodesWithText("Stopped · 01:30").assertCountIs(1)

            rule.onNodeWithTag(OPEN_TAG).performClick()
            rule.waitUntil(WAIT_MS) { rule.onAllNodesWithTag(SAVE_TAG).fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(WAIT_MS) { runCatching { rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled() }.isSuccess }
            rule.onNodeWithTag("stream-snapshot-range-explicit").assertIsEnabled()
            listOf("around-playhead", "start-to-playhead").forEach { rule.onAllNodesWithTag("stream-snapshot-range-$it").assertCountIs(0) }
            rule.onAllNodesWithTag("stream-snapshot-include-video").assertCountIs(0)
            rule.onAllNodesWithText("ZIP").assertCountIs(1)
            rule.onAllNodesWithText("Indagium Compact (.ind) · zstd log").assertCountIs(1)
            rule.onAllNodesWithText("ZIP · original video").assertCountIs(0)
            rule.onAllNodesWithText("This recording has no video", substring = true).assertCountIs(0)
            rule.onAllNodesWithText("Playhead choices", substring = true).assertCountIs(0)
            rule.onNodeWithTag("stream-snapshot-format-compact").performClick()
            rule.onAllNodesWithText("Smaller log (zstd). Opens in Indagium; use ZIP for other tools.").assertCountIs(1)
            rule.onAllNodesWithText("AV1", substring = true).assertCountIs(0)
        } finally {
            state.close()
        }
    }

    @Test
    fun aRecordingWithAVideoKeepsTheVideoWordingAndThePlayheadChoices() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = seedStreamRecording(
                directory, "scripts", "rows.log", "alpha\nbeta\n".toByteArray(), StreamCaptureKind.SCRIPT, "Camera logs", "plain-text",
                videoFileName = "rows-video.mp4", videoStartEpochMs = FIXTURE_STARTED_EPOCH_MS,
            )
            File(recording.parentFile, "rows-video.mp4").writeBytes(ByteArray(64))
            val tabId = requireNotNull(state.openFile(recording))
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
            showStrip(state, tabId)
            waitForText("Video saved")

            rule.onNodeWithTag(OPEN_TAG).performClick()
            rule.waitUntil(WAIT_MS) { runCatching { rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled() }.isSuccess }
            listOf("around-playhead", "start-to-playhead").forEach { rule.onAllNodesWithTag("stream-snapshot-range-$it").assertCountIs(1) }
            rule.onAllNodesWithTag("stream-snapshot-include-video").assertCountIs(1)
            rule.onAllNodesWithText("ZIP · original video").assertCountIs(1)
            rule.onAllNodesWithText("Indagium Compact (.ind) · zstd log + AV1").assertCountIs(1)
            rule.onAllNodesWithText("Playhead choices need the recording's video, after Stop").assertCountIs(1)
        } finally {
            state.close()
        }
    }

    @Test
    fun aCaptureThatStopsTailingBeforeItsFilesAreFinishedIsNotLeftAsInterrupted() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "rows.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            showStrip(state, tabId)
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
            waitForText("Live rows")

            holdBetweenTailingAndFiles(state, tabId)
            rule.onAllNodesWithText("Interrupted").assertCountIs(0)

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(WAIT_MS) { state.manualCaptureTabId == null }
            waitForText("Stopped · ", substring = true)
            rule.onNodeWithTag("capture-stream-save-zip").assertIsEnabled()
        } finally {
            state.close()
        }
    }

    @Test
    fun liveWatchingAStoppedRecordingKeepsItsStoppedStripAndItsSaves() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "rows.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            showStrip(state, tabId)
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(WAIT_MS) { state.manualCaptureTabId == null }
            waitForEnabled("capture-stream-save-zip")

            state.startTailing(tabId)
            assertTrue(requireNotNull(state.tab(tabId)).tailing)
            rule.waitForIdle()
            Thread.sleep(MANIFEST_READ_MS)
            rule.waitForIdle()
            rule.onAllNodesWithText("Stopped · ", substring = true).assertCountIs(1)
            rule.onAllNodesWithTag("capture-stream-stop").assertCountIs(0)
            rule.onNodeWithTag("capture-stream-save-zip").assertIsEnabled()

            rule.onNodeWithTag(OPEN_TAG).performClick()
            waitForEnabled(SAVE_TAG)
            rule.onNodeWithTag(SAVE_TAG).performClick()
            rule.waitUntil(WAIT_MS) { File(directory, "zips").listFiles().orEmpty().any { it.extension == "zip" } }
        } finally {
            state.close()
        }
    }

    @Test
    fun aSnapshotPopoverOpenWhileTheCaptureStopsDropsAVideoThatWasNotKept() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        File(directory, "video.sh").writeText("cp sample.mkv \"${'$'}{1#--output=}\"\nIFS= read -r stop\nexit 3\n")
        val logs = File(directory, "rows.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(
                ScriptVideoConfiguration("camera", "Camera", CaptureScript(File(directory, "video.sh").path), container = CaptureVideoContainer.MKV),
            )
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            showStrip(state, tabId)
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
            waitForText("Video REC")
            rule.onNodeWithTag(OPEN_TAG).performClick()
            waitForEnabled(INCLUDE_VIDEO_TAG)

            holdBetweenTailingAndFiles(state, tabId)
            waitForEnabled(INCLUDE_VIDEO_TAG)
            rule.onNodeWithTag(SAVE_TAG).assertIsNotEnabled()

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(WAIT_MS) { state.manualCaptureTabId == null }
            waitForEnabled(SAVE_TAG)
            rule.waitUntil(WAIT_MS) { rule.onAllNodesWithTag(INCLUDE_VIDEO_TAG).fetchSemanticsNodes().isEmpty() }
            rule.onNodeWithTag(SAVE_TAG).assertIsEnabled()
        } finally {
            state.close()
        }
    }

    @Test
    fun theStorageMeterFollowsACaptureUntilItsFilesAreFinished() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val more = File(directory, "more")
        val logs = File(directory, "rows.sh").apply {
            writeText(
                "printf 'live row\\n'\nwhile [ ! -f '${more.path}' ]; do sleep 0.1; done\n" +
                    "head -c 3000000 /dev/zero | tr '\\0' x | fold -w 1000\necho\nexec sleep 30\n",
            )
        }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            showStrip(state, tabId)
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
            waitForText("Live rows")

            holdBetweenTailingAndFiles(state, tabId)
            more.createNewFile()
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            rule.waitUntil(WAIT_MS) { recording.length() > 3_000_000 }
            waitForText(formatCaptureBytes(recording.length()), substring = true)

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(WAIT_MS) { state.manualCaptureTabId == null }
            waitForText("Stopped · ", substring = true)
            waitForText(formatCaptureBytes(recording.length()), substring = true)
        } finally {
            state.close()
        }
    }

    @Test
    fun aStoppedRecordingWhoseManifestCouldNotBeReadAtFirstStillGetsItsSaves() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = seedStreamRecording(
                directory, "scripts", "rows.log", "alpha\nbeta\n".toByteArray(), StreamCaptureKind.SCRIPT, "Camera logs", "plain-text",
                videoFileName = "rows-video.mp4", videoStartEpochMs = FIXTURE_STARTED_EPOCH_MS,
            )
            File(recording.parentFile, "rows-video.mp4").writeBytes(ByteArray(64))
            val tabId = requireNotNull(state.openFile(recording))
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
            val repair = breakStreamManifest(recording)
            showStrip(state, tabId)
            rule.waitForIdle()
            // Long enough for the first read to fail. The retries wait on the test clock, which stands still meanwhile.
            Thread.sleep(MANIFEST_READ_MS)
            rule.onAllNodesWithTag(OPEN_TAG).assertCountIs(0)

            repair()
            waitForText("Video saved")
            rule.onNodeWithTag(OPEN_TAG).assertIsEnabled()
        } finally {
            state.close()
        }
    }

    @Test
    fun anInterruptedRecordingSaysInterruptedAndShowsNoFollowBadges() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = seedStreamRecording(
                directory, "scripts", "rows.log", "alpha\n".toByteArray(), StreamCaptureKind.SCRIPT, "Camera logs", "plain-text",
                state = StreamCaptureState.RECORDING,
            )
            val tabId = requireNotNull(state.openFile(recording))
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
            showStrip(state, tabId)
            waitForText("Interrupted")
            rule.onAllNodesWithText("Camera logs").assertCountIs(1)
            rule.onAllNodesWithText("Script").assertCountIs(1)
            rule.onAllNodesWithText("↓ Filtered").assertCountIs(0)
        } finally {
            state.close()
        }
    }

    private fun showStrip(state: AppState, tabId: String) {
        rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }
    }

    /** Stop ends the tailing first; the manifest says RECORDING until the files are finished. Holds the capture in between, for a read. */
    private fun holdBetweenTailingAndFiles(state: AppState, tabId: String) {
        state.upTab(tabId) { it.copy(tailing = false) }
        rule.waitForIdle()
        Thread.sleep(MANIFEST_READ_MS)
        rule.waitForIdle()
    }

    private fun waitForEnabled(tag: String) =
        rule.waitUntil(WAIT_MS) { runCatching { rule.onNodeWithTag(tag).assertIsEnabled() }.isSuccess }

    private fun waitForNode(tag: String) = rule.waitUntil(WAIT_MS) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForText(text: String, substring: Boolean = false) =
        rule.waitUntil(WAIT_MS) { rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }

    private fun SemanticsNodeInteractionCollection.assertCountIs(count: Int) = assertEquals(count, fetchSemanticsNodes().size)

    private fun SemanticsNodeInteractionCollection.assertCountAtLeast(count: Int) =
        assertTrue(fetchSemanticsNodes().size >= count, "expected at least $count nodes")

    private fun appFor(directory: File) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
        archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
    ).apply {
        updateSettings {
            it.copy(
                captureSessionsDir = directory.absolutePath,
                captureZipDir = File(directory, "zips").absolutePath,
                captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0),
            )
        }
    }
}
