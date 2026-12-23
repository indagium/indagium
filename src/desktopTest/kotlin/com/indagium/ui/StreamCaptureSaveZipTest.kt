package com.indagium.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.StreamRecordingLockFailure
import com.indagium.capture.useStreamRecording
import com.indagium.dltTestFrame
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogTab
import com.indagium.model.TabContentState
import com.indagium.utils.logFormatProfileJson
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SAVE_ZIP_TAG = "capture-stream-save-zip"
private const val OPEN_FOLDER_TAG = "capture-stream-open-folder"
private const val STOP_TAG = "capture-stream-stop"
private const val SAVE_WAIT_MS = 15_000L
private const val OPEN_WAIT_MS = 20_000L
private const val RECORD_WAIT_MS = 8_000L
private const val BUTTON_WAIT_MS = 5_000L

/** Save ZIP of a stopped DLT or script recording from its strip, and that the saved archive reopens like the recording. */
@OptIn(ExperimentalTestApi::class)
class StreamCaptureSaveZipTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aScriptRecordingWithVideoIsSavedAsAZipThatReopensWithTheSameRowsAndVideoSync() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        writeVideoScripts(directory)
        val logs = File(directory, "logs.sh").apply { writeText("printf 'first row\\n'\nsleep 1\nprintf 'second row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Logs with video", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(File(directory, "video.sh").path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.tab(tabId)?.logData?.size == 2 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
            val source = requireNotNull(state.tab(tabId))
            assertNotNull(source.attachedVideo)
            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }

            val zip = saveFromStrip(state)
            assertEquals(zipFolder(directory), zip.parentFile)
            val opened = openAndWait(state, zip)

            assertEquals(source.logData.map { it.msg }, opened.logData.map { it.msg })
            assertNotNull(opened.attachedVideo)
            assertEquals(videoGapMs(state, source), videoGapMs(state, opened), "the same two rows are the same distance apart on the video")
            assertTrue(videoGapMs(state, opened) > 0)
        } finally {
            state.close()
        }
    }

    @Test
    fun aDltCaptureIsSavedAsAZipThatReopensWithTheSameRows() {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            val tabId: String
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    peer.getOutputStream().write(dltTestFrame("First message", ecu = "ECU1", timestamp = 50) + dltTestFrame("Second message"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 2 }
                    state.stopStreamCaptureTab(tabId)
                    rule.waitUntil(5_000) { state.tab(tabId)?.tailing == false && state.manualCaptureTabId == null }
                }
            }
            val source = requireNotNull(state.tab(tabId))
            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }

            val zip = saveFromStrip(state)
            val opened = openAndWait(state, zip)

            assertEquals(source.logData.map { it.msg }, opened.logData.map { it.msg })
            assertEquals(source.logData.map { it.dltEcuId }, opened.logData.map { it.dltEcuId })
            assertEquals(source.logFormat, opened.logFormat)
        } finally {
            state.close()
        }
    }

    @Test
    fun aSecondSaveReportsAlreadySavedAndLeavesTheArchiveUntouched() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val tabId = recordPlainScript(state, directory, "twice")
            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }
            val zip = saveFromStrip(state)
            val bytes = zip.readBytes()
            val modified = zip.lastModified()

            clickSaveZip()
            rule.waitUntil(SAVE_WAIT_MS) { state.captureExportWarning != null && !state.captureExportBusy }

            assertEquals("Already saved: ${zip.name}", state.captureExportWarning?.message)
            assertEquals(zip, state.captureExportWarning?.file)
            assertNull(state.captureExportError)
            assertContentEquals(bytes, zip.readBytes())
            assertEquals(modified, zip.lastModified())
            assertEquals(listOf(zip.name), zip.parentFile.list().orEmpty().toList(), "no staging folder is left")
        } finally {
            state.close()
        }
    }

    /** A "!" in a path also separates an archive from its entry; in a folder's name it is just a letter. */
    @Test
    fun aRecordingInAFolderWithABangInItsNameIsSavedLikeAnyOther() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = File(files.newFolder(), "new!").apply { mkdirs() }
        val state = appFor(directory)
        try {
            val tabId = recordPlainScript(state, directory, "bang")
            val source = requireNotNull(state.tab(tabId))
            val recording = File(requireNotNull(source.sourcePath))
            assertTrue(recording.isFile && "new!" in recording.path)
            assertNotNull(state.streamCaptureManifestFor(source))
            assertTrue(requireNotNull(state.streamCaptureApproval(tabId)).key.endsWith(recording.canonicalPath), "approved as this recording")
            assertEquals(recording.length(), streamDiskStats(source.plainFilePath(), null).bytes)

            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }
            rule.waitUntil(BUTTON_WAIT_MS) { rule.onAllNodesWithTag("stream-snapshot-open").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("stream-snapshot-open").performClick()
            rule.waitUntil(BUTTON_WAIT_MS) { runCatching { rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled() }.isSuccess }
            rule.onNodeWithTag("stream-snapshot-open").performClick()

            val opened = openAndWait(state, saveFromStrip(state))
            assertEquals(source.logData.map { it.msg }, opened.logData.map { it.msg })
        } finally {
            state.close()
        }
    }

    @Test
    fun aRestartOffersSaveZipAgainFromTheManifest() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        val tabId: String
        val rows: List<String>
        try {
            tabId = recordPlainScript(state, directory, "restart")
            rows = requireNotNull(state.tab(tabId)).logData.map { it.msg }
            state.autosaveNow()
        } finally {
            state.close()
        }
        val restored = AppState(
            autosaveFile = File(directory, "workspace.cache"), restoreOnCreate = true, autoExportNotes = false,
            archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
        ).apply { configureFolders(directory) }
        try {
            assertNotNull(restored.tab(tabId))
            rule.setContent { restored.tab(tabId)?.let { StreamCaptureStrip(restored, it, {}) } }

            val zip = saveFromStrip(restored)
            val opened = openAndWait(restored, zip)

            assertEquals(rows, opened.logData.map { it.msg })
        } finally {
            restored.close()
        }
    }

    @Test
    fun anInterruptedRecordingIsSavedAsItStandsAndItsManifestIsLeftAlone() {
        val directory = files.newFolder()
        val recording = File(directory, "scripts/interrupted.log").apply {
            parentFile.mkdirs()
            writeText("alpha\nbeta\n")
        }
        val plain = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT }
        val manifestFile = StreamCaptureManifest.fileFor(recording)
        StreamCaptureManifest(
            kind = StreamCaptureKind.SCRIPT, title = "Crashed logs", profileJson = logFormatProfileJson(plain),
            recordingFileName = recording.name, startedEpochMs = System.currentTimeMillis(), state = StreamCaptureState.RECORDING,
        ).write(manifestFile)
        val manifestText = manifestFile.readText()
        val state = appFor(directory)
        try {
            val tabId = requireNotNull(state.openFile(recording))
            rule.waitUntil(OPEN_WAIT_MS) { state.tab(tabId)?.contentState == TabContentState.LOADED }
            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }

            val zip = saveFromStrip(state)
            val opened = openAndWait(state, zip)

            assertEquals(listOf("alpha", "beta"), opened.logData.map { it.msg })
            assertEquals(manifestText, manifestFile.readText(), "the manifest is not rewritten")
        } finally {
            state.close()
        }
    }

    @Test
    fun aRecordingInAReadOnlyFolderIsSavedWholeAndAsASnapshotIntoTheZipFolder() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        var folder: File? = null
        try {
            val tabId = recordPlainScript(state, directory, "kept")
            folder = File(requireNotNull(state.tab(tabId)?.sourcePath)).parentFile
            assumeTrue(folder.setWritable(false) && !Files.isWritable(folder.toPath()))
            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }

            val whole = saveFromStrip(state)
            state.saveStreamCaptureSnapshot(tabId, StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES), openAfter = false)
            rule.waitUntil(SAVE_WAIT_MS) {
                !state.captureExportBusy && (state.captureExportError != null || state.captureExportResult?.file.let { it != null && it != whole })
            }

            assertNull(state.captureExportError)
            for (zip in listOf(whole, requireNotNull(state.captureExportResult).file)) {
                assertEquals(listOf("one", "two"), openAndWait(state, zip).logData.map { it.msg })
            }
        } finally {
            folder?.setWritable(true)
            state.close()
        }
    }

    @Test
    fun aCaptureThatNeverPrintedAnythingLeavesNoFileEvenAfterASnapshotWasTried() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            val logs = File(directory, "silent.sh").apply { writeText("exec sleep 30\n") }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("silent", "Silent", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("silent"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.sourcePath?.let { File(it).isFile } == true }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            assertEquals("tried", useStreamRecording(recording, onFailure = StreamRecordingLockFailure::message) { "tried" })

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(RECORD_WAIT_MS) { state.manualCaptureTabId == null }

            assertEquals(emptyList(), recording.parentFile.list().orEmpty().toList(), "hidden files included")
        } finally {
            state.close()
        }
    }

    @Test
    fun saveZipIsNotOfferedWhileTheCaptureIsRunningButAppearsAfterStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'running\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(STOP_TAG).fetchSemanticsNodes().isNotEmpty() }

            assertEquals(0, rule.onAllNodesWithTag(SAVE_ZIP_TAG).fetchSemanticsNodes().size)
            assertEquals(0, rule.onAllNodesWithTag(OPEN_FOLDER_TAG).fetchSemanticsNodes().size)

            rule.onNodeWithTag(STOP_TAG).performClick()
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(SAVE_ZIP_TAG).fetchSemanticsNodes().isNotEmpty() }

            assertEquals(0, rule.onAllNodesWithTag(STOP_TAG).fetchSemanticsNodes().size)
            assertEquals(1, rule.onAllNodesWithTag(OPEN_FOLDER_TAG).fetchSemanticsNodes().size)
        } finally {
            state.close()
        }
    }

    /** Records a two-line plain-text script capture, stops it and returns its tab id. */
    private fun recordPlainScript(state: AppState, directory: File, name: String): String {
        val logs = File(directory, "$name.sh").apply { writeText("printf 'one\\ntwo\\n'\nexec sleep 30\n") }
        state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration(name, "Plain logs", CaptureScript(logs.path), "plain-text"))
        val tabId = requireNotNull(state.startScriptCaptureTab(name))
        rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 2 }
        state.stopStreamCaptureTab(tabId)
        rule.waitUntil(RECORD_WAIT_MS) { state.manualCaptureTabId == null }
        return tabId
    }

    private fun writeVideoScripts(directory: File) {
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        File(directory, "video.sh").writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n")
    }

    private fun clickSaveZip() {
        rule.waitUntil(BUTTON_WAIT_MS) {
            rule.onAllNodesWithTag(SAVE_ZIP_TAG).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsActions.OnClick) == true
        }
        rule.onNodeWithTag(SAVE_ZIP_TAG).performClick()
    }

    /** Clicks Save ZIP, waits for the export to finish and returns the saved archive. */
    private fun saveFromStrip(state: AppState): File {
        clickSaveZip()
        rule.waitUntil(SAVE_WAIT_MS) { state.captureExportBusy.not() && (state.captureExportResult != null || state.captureExportError != null) }
        assertNull(state.captureExportError)
        val result = requireNotNull(state.captureExportResult)
        assertTrue(result.file.isFile, "the archive exists: ${result.file}")
        return result.file
    }

    private fun openAndWait(state: AppState, zip: File): LogTab {
        val openedId = state.openCaptureFile(zip)
        rule.waitUntil(OPEN_WAIT_MS) { state.tab(openedId)?.let { it.contentState == TabContentState.LOADED && it.logData.isNotEmpty() } == true }
        return requireNotNull(state.tab(openedId))
    }

    private fun videoGapMs(state: AppState, tab: LogTab): Long {
        val (first, second) = tab.logData.map { it.id }
        return requireNotNull(state.logIdToVideoMs(tab, second)) - requireNotNull(state.logIdToVideoMs(tab, first))
    }

    private fun zipFolder(directory: File) = File(directory, "zips")

    private fun AppState.configureFolders(directory: File) = updateSettings {
        it.copy(
            captureSessionsDir = directory.absolutePath,
            captureZipDir = zipFolder(directory).absolutePath,
            captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0),
        )
    }

    private fun appFor(directory: File) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
        archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
    ).apply { configureFolders(directory) }
}
