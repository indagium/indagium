package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.indagium.capture.CaptureArchiveReader
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.scanStreamRecordings
import com.indagium.capture.streamRecordingUseLeaseFile
import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.TabContentState
import com.indagium.model.VideoSource
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_MS = 15_000L

/** Stopped and interrupted DLT and script recordings under the launcher's "Unfinished sessions", with Open, Save and Discard. */
@OptIn(ExperimentalTestApi::class)
class UnfinishedStreamRecordingsUiTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aStoppedDltRecordingIsListedCountedAndOpensAsOneTabEvenWhenOpenedTwice() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = dltRecording(directory)
            showLauncher(state)

            waitForText("DLT — ecu.local · STOPPED")
            rule.onNodeWithText("Unfinished sessions · 1").assertExists()
            rule.onNodeWithText(recording.name).assertExists()
            rule.onNodeWithTag("unfinished-open-window").assertExists()

            rule.onNodeWithTag(rowTag(recording) + "-open").performClick()
            rule.waitUntil(WAIT_MS) { state.tabs.any { it.sourcePath == recording.absolutePath } }
            val tab = requireNotNull(state.tabs.single { it.sourcePath == recording.absolutePath })
            rule.waitUntil(WAIT_MS) { state.tab(tab.id)?.contentState == TabContentState.LOADED }
            assertEquals(listOf("one", "two"), requireNotNull(state.tab(tab.id)).logData.map { it.msg })
            assertEquals("automotive-dlt", state.pinnedLogFormatProfile(tab.id)?.id)

            // The launcher tab went away with the open; asking again activates the same tab.
            val entry = state.unfinishedStreamRecordings.single()
            assertEquals(tab.id, state.openStreamRecording(entry))
            assertEquals(1, state.tabs.count { it.sourcePath == recording.absolutePath })
        } finally {
            state.close()
        }
    }

    @Test
    fun anInterruptedScriptRecordingIsListedAsInterruptedAndOpensWithItsVideoLinked() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = seedStreamRecording(
                directory, "scripts", "take.log", "alpha\nbeta\n".toByteArray(), StreamCaptureKind.SCRIPT, "Camera logs", "plain-text",
                state = StreamCaptureState.RECORDING, videoFileName = "take-video.mp4", videoStartEpochMs = FIXTURE_STARTED_EPOCH_MS,
            )
            File(recording.parentFile, "take-video.mp4").writeBytes(ByteArray(32))
            showLauncher(state)

            waitForText("Camera logs · INTERRUPTED")
            rule.onNodeWithTag(rowTag(recording) + "-open").performClick()
            rule.waitUntil(WAIT_MS) { state.tabs.any { it.sourcePath == recording.absolutePath && it.attachedVideo != null } }
            val tab = requireNotNull(state.tabs.single { it.sourcePath == recording.absolutePath })
            val video = assertNotNull(tab.attachedVideo)
            assertEquals(File(recording.parentFile, "take-video.mp4").absolutePath, (video.source as VideoSource.LocalFile).path)
        } finally {
            state.close()
        }
    }

    @Test
    fun openingAnUnfinishedRecordingAsIsAfterAPromptPublishesItsVideoWithTheLog() {
        val directory = files.newFolder()
        val state = appFor(directory).apply { heapFreeBytesProvider = { 0L } }
        try {
            val recording = seedStreamRecording(
                directory, "scripts", "take.log", "alpha\nbeta\n".toByteArray(), StreamCaptureKind.SCRIPT, "Camera logs", "plain-text",
                videoFileName = "take-video.mp4", videoStartEpochMs = FIXTURE_STARTED_EPOCH_MS,
            )
            val video = recording.resolveSibling("take-video.mp4").apply { writeText("video fixture") }
            val entry = scanStreamRecordings(directory, activeRecording = null).single()
            assertNull(state.openStreamRecording(entry))
            val source = assertNotNull(state.pendingSplitPrompt).sources.single()

            state.confirmSplitPrompt(mapOf(source.id to SplitMode.OPEN_AS_IS), directory, "part", emptyMap())
            rule.waitUntil(WAIT_MS) { state.tabs.any { it.sourcePath == recording.absolutePath } }

            val tab = state.tabs.single { it.sourcePath == recording.absolutePath }
            assertEquals(listOf("alpha", "beta"), tab.logData.map { it.msg })
            assertEquals(VideoSource.LocalFile(video.absolutePath), assertNotNull(tab.attachedVideo).source)
        } finally {
            state.close()
        }
    }

    @Test
    fun saveZipAndSaveCompactWriteTheWholeRecordingWithNoTabAndShowTheNoticeUnderTheRow() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = scriptRecording(directory, "take.log", "alpha\nbeta\n")
            showLauncher(state)
            waitForText("Camera logs · STOPPED")

            rule.onNodeWithTag(rowTag(recording) + "-save-zip").performClick()
            rule.waitUntil(WAIT_MS) { !state.captureExportBusy && state.captureExportResult != null }
            val zip = requireNotNull(state.captureExportResult).file
            assertEquals(File(directory, "zips"), zip.parentFile)
            assertTrue(zip.isFile && zip.extension == "zip", zip.name)
            waitForText("Saved ${zip.name}")
            assertTrue(state.tabs.none { it.sourcePath == recording.absolutePath }, "no tab was needed")
            CaptureArchiveReader.open(zip, File(directory, "extracted")).use { imported ->
                assertEquals(listOf("alpha", "beta"), imported.logFile.readLines())
            }

            rule.onNodeWithTag(rowTag(recording) + "-save-compact").performClick()
            rule.waitUntil(WAIT_MS) { !state.captureExportBusy && state.captureExportResult?.file?.extension == "ind" }
            assertTrue(requireNotNull(state.captureExportResult).file.isFile)
        } finally {
            state.close()
        }
    }

    @Test
    fun discardAsksThenDeletesTheRecordingAndItsFilesAndTheRowGoes() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = scriptRecording(directory, "take.log", "alpha\n")
            val sidecar = File(recording.parentFile, "take.log.line-timing").apply { writeText("x") }
            val neighbour = scriptRecording(directory, "other.log", "beta\n")
            showLauncher(state)
            waitForText("Camera logs · STOPPED", count = 2)

            rule.onNodeWithTag(rowTag(recording) + "-discard").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Discard this recording? The recording and its files will be removed.").assertExists()
            rule.onNodeWithText("Cancel").performClick()
            rule.waitForIdle()
            assertTrue(recording.exists(), "cancel keeps the recording")

            rule.onNodeWithTag(rowTag(recording) + "-discard").performClick()
            rule.onNodeWithTag(rowTag(recording) + "-confirm-discard").performClick()
            rule.waitUntil(WAIT_MS) { !recording.exists() }
            rule.waitUntil(WAIT_MS) { rule.onAllNodesWithTag(rowTag(recording)).fetchSemanticsNodes().isEmpty() }
            assertFalse(StreamCaptureManifest.fileFor(recording).exists())
            assertFalse(sidecar.exists())
            assertTrue(neighbour.exists() && StreamCaptureManifest.fileFor(neighbour).exists())
            rule.onNodeWithText("Unfinished sessions · 1").assertExists()
        } finally {
            state.close()
        }
    }

    @Test
    fun discardReportsAnUnavailableLockAndLeavesTheRecordingIntact() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = scriptRecording(directory, "take.log", "alpha\n")
            scriptRecording(directory, "other.log", "beta\n")
            assertTrue(streamRecordingUseLeaseFile(recording).mkdir())
            showLauncher(state)
            waitForText("Camera logs · STOPPED", count = 2)

            rule.onNodeWithTag(rowTag(recording) + "-discard").performClick()
            rule.onNodeWithTag(rowTag(recording) + "-confirm-discard").performClick()
            val reason = "Could not lock the recording. Check access to the recording folder and its lock file."
            waitForText(reason)

            rule.onNodeWithTag(rowTag(recording) + "-select").performClick()
            rule.onNodeWithText("Delete selected (1)").performClick()
            rule.onNodeWithText("Delete").performClick()
            waitForText("Couldn't delete 1 session(s). $reason")
            assertTrue(recording.isFile)
            assertTrue(StreamCaptureManifest.fileFor(recording).isFile)
        } finally {
            state.close()
        }
    }

    @Test
    fun aRecordingShownInATabIsNotDiscardedUntilItsTabIsClosed() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val recording = scriptRecording(directory, "take.log", "alpha\n")
            val tabId = requireNotNull(state.openFile(recording))
            rule.waitUntil(WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
            showLauncher(state)
            waitForText("Camera logs · STOPPED")

            rule.onNodeWithTag(rowTag(recording) + "-discard").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Close its tab first. A tab shows this recording.").assertExists()
            rule.onAllNodesWithText("Confirm discard").assertCountIs(0)
            assertTrue(recording.exists())
        } finally {
            state.close()
        }
    }

    @Test
    fun deleteSelectedCoversStreamRecordingsAndNeedsTheTypedWordWhenEverythingIsSelected() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val first = scriptRecording(directory, "one.log", "a\n")
            val second = dltRecording(directory)
            showLauncher(state)
            waitForText("Unfinished sessions · 2")

            rule.onNodeWithText("Select all").performClick()
            rule.onNodeWithText("Delete selected (2)").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Delete all 2 sessions?").assertExists()
            rule.onNodeWithText("Type here").performTextInput("delete")
            rule.onNodeWithText("Delete").performClick()

            rule.waitUntil(WAIT_MS) { !first.exists() && !second.exists() }
            rule.waitUntil(WAIT_MS) { rule.onAllNodesWithText("No interrupted sessions").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("Unfinished sessions · 0").assertExists()
        } finally {
            state.close()
        }
    }

    private fun rowTag(recording: File) = "unfinished-stream-${recording.name}"

    private fun dltRecording(directory: File) = seedStreamRecording(
        directory, "dlt", "capture-dlt-1.dlt", dltStorageHeader() + dltTestFrame("one") + dltStorageHeader() + dltTestFrame("two"),
        StreamCaptureKind.DLT_TCP, "DLT — ecu.local", "automotive-dlt", endpoint = "ecu.local:3490",
    )

    private fun scriptRecording(directory: File, name: String, text: String) = seedStreamRecording(
        directory, "scripts", name, text.toByteArray(), StreamCaptureKind.SCRIPT, "Camera logs", "plain-text",
        startedEpochMs = FIXTURE_STARTED_EPOCH_MS + name.length,
    )

    private fun showLauncher(state: AppState) {
        rule.setContent { HomeCaptureSection(state, "home", onReclaimFocus = {}, pollDevices = false, retainedSessions = emptyList()) }
    }

    private fun waitForText(text: String, count: Int = 1) =
        rule.waitUntil(WAIT_MS) { rule.onAllNodesWithText(text).fetchSemanticsNodes().size >= count }

    private fun SemanticsNodeInteractionCollection.assertCountIs(count: Int) = assertEquals(count, fetchSemanticsNodes().size)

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
