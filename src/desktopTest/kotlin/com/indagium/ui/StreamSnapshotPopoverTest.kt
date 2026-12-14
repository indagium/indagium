package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.indagium.capture.CaptureArchiveReader
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFormatEngine
import com.indagium.model.TabContentState
import com.indagium.streamDltBytes
import com.indagium.utils.logFormatProfileJson
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val UI_WAIT_MS = 15_000L
private const val RECORDED_AGO_MS = 60_000L
private const val OPEN_TAG = "stream-snapshot-open"
private const val SAVE_TAG = "stream-snapshot-save"
private val ALL_RANGE_TAGS = listOf(
    "all", "last-minutes", "since-save", "selection", "around-playhead", "start-to-playhead", "explicit",
).map { "stream-snapshot-range-$it" }

/** The snapshot popover of a DLT or script recording: what it offers, what it disables and why, and that Save writes the archive. */
@OptIn(ExperimentalTestApi::class)
class StreamSnapshotPopoverTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aStoppedPlainRecordingOffersTheTimeRangesAndDisablesSelectionPlayheadAndVideo() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val tabId = openStoppedRecording(state, directory, "alpha\nbeta\ngamma\n", "plain-text")
            showStrip(state, tabId)
            openPopover()

            // No video and none coming: the playhead choices and every video row and sentence are gone.
            ALL_RANGE_TAGS.filterNot { it.endsWith("playhead") }.forEach { rule.onNodeWithTag(it).assertExists() }
            listOf("around-playhead", "start-to-playhead").forEach { rule.onNodeWithTag("stream-snapshot-range-$it").assertDoesNotExist() }
            listOf("all", "last-minutes", "since-save", "explicit").forEach { rule.onNodeWithTag("stream-snapshot-range-$it").assertIsEnabled() }
            rule.onNodeWithTag("stream-snapshot-range-selection").assertIsNotEnabled()
            rule.onNodeWithTag("stream-snapshot-include-video").assertDoesNotExist()
            rule.onAllNodesWithText("This recording has no video. The archive will contain the log only.").assertCountIs(0)
            rule.onAllNodesWithText("Playhead choices need the recording's video, after Stop").assertCountIs(0)
            rule.onAllNodesWithText("ZIP").assertCountIs(1) // the format row; the buttons read "Save ZIP"
            rule.onAllNodesWithText("Nothing saved yet; saves everything").assertCountIs(1)
            rule.onNodeWithTag(SAVE_TAG).assertIsEnabled()
        } finally {
            state.close()
        }
    }

    @Test
    fun theMinutesFieldGuardsSaveAndSaveWritesTheArchiveIntoTheZipFolder() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val tabId = openStoppedRecording(state, directory, "alpha\nbeta\n", "plain-text")
            showStrip(state, tabId)
            openPopover()

            rule.onNodeWithTag("stream-snapshot-range-last-minutes").performClick()
            rule.onNodeWithTag("stream-snapshot-minutes").performTextReplacement("0")
            rule.onAllNodesWithText("Enter a positive number").assertCountIs(1)
            rule.onNodeWithTag(SAVE_TAG).assertIsNotEnabled()
            rule.onNodeWithTag("stream-snapshot-minutes").performTextReplacement("30")
            rule.onNodeWithTag(SAVE_TAG).assertIsEnabled()
            rule.onNodeWithTag(SAVE_TAG).performClick()

            rule.waitUntil(UI_WAIT_MS) { !state.captureExportBusy && state.captureExportResult != null }
            val saved = requireNotNull(state.captureExportResult).file
            assertEquals(File(directory, "zips"), saved.parentFile)
            assertTrue(saved.name.contains("custom"), "the 30 minute range names its archive: ${saved.name}")
            val opened = state.openCaptureFile(saved)
            rule.waitUntil(UI_WAIT_MS) { state.tab(opened)?.contentState == TabContentState.LOADED }
            assertEquals(listOf("alpha", "beta"), requireNotNull(state.tab(opened)).logData.map { it.msg })
        } finally {
            state.close()
        }
    }

    @Test
    fun aRootArrayJsonRecordingCanOnlyBeSavedWholeEvenAfterStop() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val tabId = openStoppedRecording(state, directory, "[\n{\"message\":\"a\"},\n{\"message\":\"b\"}\n]\n", "json-lines", name = "array.json")
            showStrip(state, tabId)
            openPopover()

            rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled()
            ALL_RANGE_TAGS.drop(1).filterNot { it.endsWith("playhead") }.forEach { rule.onNodeWithTag(it).assertIsNotEnabled() }
            rule.onAllNodesWithText("This format can only be saved whole.").assertCountIs(1)
            rule.onNodeWithTag(SAVE_TAG).assertIsEnabled()
        } finally {
            state.close()
        }
    }

    @Test
    fun aStoppedScriptDltWholeSaveUsesHostCursorTimeAndPreservesStorageClockCoverage() {
        val directory = files.newFolder()
        val state = appFor(directory)
        val started = System.currentTimeMillis() - RECORDED_AGO_MS
        val deviceStart = started + RECORDED_AGO_MS
        val firstOutput = started + 6_000L
        val gap = 4_000L
        val recording = File(directory, "scripts/device.dlt").apply {
            parentFile.mkdirs()
            writeBytes(streamDltBytes(Instant.ofEpochMilli(deviceStart), 0L to "First", gap to "Second"))
        }
        val manifestFile = StreamCaptureManifest.fileFor(recording)
        val profile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
        StreamCaptureManifest(
            kind = StreamCaptureKind.SCRIPT, title = "Device log", profileJson = logFormatProfileJson(profile),
            recordingFileName = recording.name, startedEpochMs = started, endedEpochMs = started + RECORDED_AGO_MS / 2L,
            state = StreamCaptureState.STOPPED, firstLogOutputEpochMs = firstOutput,
            saveCursorEpochMs = deviceStart + gap, saveCursorByte = recording.length(),
        ).write(manifestFile)
        try {
            val tabId = requireNotNull(state.openFile(recording))
            rule.waitUntil(UI_WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
            showStrip(state, tabId)
            openPopover()
            rule.onAllNodesWithText("Saves everything received after 00:10").assertCountIs(1)

            rule.onNodeWithTag(SAVE_TAG).performClick()
            rule.waitUntil(UI_WAIT_MS) { state.captureExportResult != null }
            val saved = requireNotNull(StreamCaptureManifest.read(manifestFile))
            assertEquals(firstOutput + gap, saved.saveCursorEpochMs)
            assertEquals(recording.length(), saved.saveCursorByte)
            val archive = requireNotNull(state.captureExportResult).file
            CaptureArchiveReader.open(archive, File(directory, "check")).use { imported ->
                assertEquals(deviceStart + gap, imported.descriptor.logEndEpochMs)
                assertTrue(recording.readBytes().contentEquals(imported.logFile.readBytes()))
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aLogcatProfileScriptDisablesSelectionAndSaysWhy() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logcat.sh").apply { writeText("printf '05-01 10:00:00.000  100  200 I Tag: hello\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Logcat text", CaptureScript(logs.path), "android-logcat"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(UI_WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
            state.setSelectedRows(tabId, listOf(requireNotNull(state.tab(tabId)).logData.single().id))
            showStrip(state, tabId)
            openPopover()

            rule.onNodeWithTag("stream-snapshot-range-selection").assertIsNotEnabled()
            rule.onAllNodesWithText("Selection needs a profile that records source lines").assertCountIs(1)
            rule.onNodeWithTag("stream-snapshot-range-last-minutes").assertIsEnabled()
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun aJsonMetadataRecordingCannotBeSnapshotLiveAndOffersOnlyAllAfterStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "json.sh").apply { writeText("printf '{\"message\":\"hello\"}\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("json", "JSON logs", CaptureScript(logs.path), "metadata-json"))
            val tabId = requireNotNull(state.startScriptCaptureTab("json"))
            rule.waitUntil(UI_WAIT_MS) { state.tab(tabId)?.sourcePath?.let { File(it).length() > 0 } == true }
            showStrip(state, tabId)
            openPopover()

            rule.onAllNodesWithText("This format can be saved when the capture stops.").assertCountIs(1)
            rule.onNodeWithTag(SAVE_TAG).assertIsNotEnabled()
            rule.onNodeWithTag("stream-snapshot-range-last-minutes").assertIsNotEnabled()

            // Stop with the popover open: it follows the recording from live to stopped.
            stop(state, tabId)
            rule.waitUntil(UI_WAIT_MS) { rule.onAllNodesWithText("This format can only be saved whole.").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled()
            rule.onNodeWithTag("stream-snapshot-range-since-save").assertIsNotEnabled()
            rule.onNodeWithTag(SAVE_TAG).assertIsEnabled()
        } finally {
            state.close()
        }
    }

    @Test
    fun aScriptDltRecordingWithMixedClocksCanOnlyBeSavedWholeAfterStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "device.dlt").writeBytes(streamDltBytes(Instant.parse("2023-01-01T00:00:00Z"), 0L to "Device clock"))
        val logs = File(directory, "dlt.sh").apply {
            writeText("cat device.dlt\nuntil test -f host.ready; do sleep 0.1; done\ncat host.dlt\nexec sleep 30\n")
        }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("dlt", "Script DLT", CaptureScript(logs.path), "automotive-dlt"))
            val tabId = requireNotNull(state.startScriptCaptureTab("dlt"))
            val recording = File(waitForPath(state, tabId))
            rule.waitUntil(UI_WAIT_MS) {
                recording.length() > 0L && StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording))?.firstLogOutputEpochMs != null
            }
            showStrip(state, tabId)
            openPopover()
            rule.waitUntil(UI_WAIT_MS) {
                runCatching { rule.onNodeWithTag("stream-snapshot-range-last-minutes").assertIsEnabled() }.isSuccess
            }

            File(directory, "host.dlt").writeBytes(streamDltBytes(Instant.now(), 0L to "Host clock"))
            File(directory, "host.ready").createNewFile()
            val liveHint = "The script's DLT timestamps could not be mapped to the capture clock. Save the whole recording after Stop."
            rule.waitUntil(UI_WAIT_MS) { rule.onAllNodesWithText(liveHint).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("stream-snapshot-range-last-minutes").assertIsNotEnabled()
            rule.onNodeWithTag(SAVE_TAG).assertIsNotEnabled()

            stop(state, tabId)
            rule.waitUntil(UI_WAIT_MS) {
                rule.onAllNodesWithText(UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled()
            ALL_RANGE_TAGS.drop(1).filterNot { it.endsWith("playhead") }.forEach { rule.onNodeWithTag(it).assertIsNotEnabled() }
            rule.onNodeWithTag(SAVE_TAG).assertIsEnabled()
        } finally {
            state.close()
        }
    }

    @Test
    fun aLiveMp4RecordingSaysItsVideoIsIncludedAfterStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        File(directory, "video.sh").writeText("cp sample.mkv \"${'$'}{1#--output=}\"\nIFS= read -r stop\n")
        val logs = File(directory, "rows.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(
                ScriptVideoConfiguration("camera", "Camera", CaptureScript(File(directory, "video.sh").path), container = CaptureVideoContainer.MP4),
            )
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath ?: waitForPath(state, tabId)))
            rule.waitUntil(UI_WAIT_MS) {
                val name = StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording))?.videoFileName
                name != null && File(recording.parentFile, name).length() > 0
            }
            showStrip(state, tabId)
            openPopover()

            rule.onAllNodesWithText("Video is included after Stop").assertCountIs(1)
            rule.onNodeWithTag("stream-snapshot-include-video").assertIsEnabled()
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    private fun waitForPath(state: AppState, tabId: String): String {
        rule.waitUntil(UI_WAIT_MS) { state.tab(tabId)?.sourcePath != null }
        return requireNotNull(state.tab(tabId)?.sourcePath)
    }

    private fun stop(state: AppState, tabId: String) {
        state.stopStreamCaptureTab(tabId)
        rule.waitUntil(UI_WAIT_MS) { state.manualCaptureTabId == null }
    }

    private fun showStrip(state: AppState, tabId: String) {
        rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }
    }

    private fun openPopover() {
        rule.waitUntil(UI_WAIT_MS) { rule.onAllNodesWithTag(OPEN_TAG).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(OPEN_TAG).performClick()
        rule.waitUntil(UI_WAIT_MS) { rule.onAllNodesWithTag(SAVE_TAG).fetchSemanticsNodes().isNotEmpty() }
        // The options are read off the UI thread: wait until the range choices know what the recording can be cut to.
        rule.waitUntil(UI_WAIT_MS) {
            runCatching { rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled() }.isSuccess
        }
    }

    /** A recording of [text] with a hand-written STOPPED manifest, opened as a tab. */
    private fun openStoppedRecording(state: AppState, directory: File, text: String, profileId: String, name: String = "recording.log"): String {
        val recording = File(directory, "scripts/$name").apply {
            parentFile.mkdirs()
            writeText(text)
        }
        val profile = BUILTIN_LOG_FORMAT_PROFILES.first { it.id == profileId }
        val started = System.currentTimeMillis() - RECORDED_AGO_MS
        StreamCaptureManifest(
            kind = StreamCaptureKind.SCRIPT, title = "Hand-made logs", profileJson = logFormatProfileJson(profile),
            recordingFileName = recording.name, startedEpochMs = started, endedEpochMs = started + RECORDED_AGO_MS / 2, state = StreamCaptureState.STOPPED,
        ).write(StreamCaptureManifest.fileFor(recording))
        val tabId = requireNotNull(state.openFile(recording))
        rule.waitUntil(UI_WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
        assertNotNull(state.tab(tabId))
        assertTrue(profile.engine != LogFormatEngine.DLT)
        return tabId
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountIs(count: Int) =
        assertEquals(count, fetchSemanticsNodes().size)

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
