package com.indagium.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.dltTestFrame
import com.indagium.model.LogTab
import com.indagium.model.TabContentState
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipMethod
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SAVE_COMPACT_TAG = "capture-stream-save-compact"
private const val SAVE_ZIP_TAG = "capture-stream-save-zip"
private const val COMPACT_SAVE_WAIT_MS = 90_000L
private const val COMPACT_OPEN_WAIT_MS = 30_000L
private const val COMPACT_UI_WAIT_MS = 15_000L

/** Save Compact of a stopped DLT or script recording from its strip and from the snapshot popover, and that the `.ind` reopens. */
@OptIn(ExperimentalTestApi::class)
class StreamCaptureSaveCompactTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aStoppedDltCaptureIsSavedAsCompactThatReopensWithTheSameRows() {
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
            rule.waitUntil(COMPACT_UI_WAIT_MS) { rule.onAllNodesWithTag(SAVE_COMPACT_TAG).fetchSemanticsNodes().isNotEmpty() }
            rule.onAllNodesWithText("Save Compact").assertCountIs(1)
            rule.onNodeWithTag(SAVE_ZIP_TAG).assertIsEnabled()

            val compact = clickAndWait(state, SAVE_COMPACT_TAG)

            assertEquals(File(directory, "zips"), compact.parentFile)
            assertTrue(compact.name.endsWith(".ind"), compact.name)
            assertEquals("Saved ${compact.name}", requireNotNull(state.captureExportResult).message.substringBefore(" · Compact"))
            ZipFile.builder().setFile(compact).get().use { zip ->
                val log = zip.entries.asSequence().first { it.name.startsWith("logs/") }
                assertEquals(ZipMethod.ZSTD.code, log.method)
            }
            val opened = openAndWait(state, compact)
            assertEquals(source.logData.map { it.msg }, opened.logData.map { it.msg })
            assertEquals(source.logData.map { it.dltEcuId }, opened.logData.map { it.dltEcuId })
            assertEquals(source.logFormat, opened.logFormat)

            // A ZIP of the same recording sits beside it: "Already saved" is per file.
            val zip = clickAndWait(state, SAVE_ZIP_TAG)
            assertTrue(zip.name.endsWith(".zip"), zip.name)
            assertEquals(compact.nameWithoutExtension, zip.nameWithoutExtension)
        } finally {
            state.close()
        }
    }

    @Test
    fun theSnapshotPopoverSavesAStoppedScriptRecordingWithVideoAsCompact() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        File(directory, "video.sh").writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n")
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
            rule.waitUntil(COMPACT_UI_WAIT_MS) { rule.onAllNodesWithTag("stream-snapshot-open").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("stream-snapshot-open").performClick()
            rule.waitUntil(COMPACT_UI_WAIT_MS) { rule.onAllNodesWithTag("stream-snapshot-save").fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(COMPACT_UI_WAIT_MS) { runCatching { rule.onNodeWithTag("stream-snapshot-range-all").assertIsEnabled() }.isSuccess }
            rule.onAllNodesWithText("ZIP · original video").assertCountIs(1)
            rule.onAllNodesWithText("Indagium Compact (.ind) · zstd log + AV1").assertCountIs(1)
            // The strip's own Save ZIP and Save Compact buttons carry the same labels as the popover's primary button.
            rule.onAllNodesWithText("Save ZIP").assertCountIs(2)
            rule.onAllNodesWithText("Save Compact").assertCountIs(1)

            rule.onNodeWithTag("stream-snapshot-format-compact").performClick()
            rule.onAllNodesWithText("Save ZIP").assertCountIs(1)
            rule.onAllNodesWithText("Save Compact").assertCountIs(2)
            rule.onAllNodesWithText(COMPACT_HINT_START, substring = true).assertCountIs(1)
            rule.waitUntil(COMPACT_UI_WAIT_MS) { runCatching { rule.onNodeWithTag("stream-snapshot-save").assertIsEnabled() }.isSuccess }
            rule.onNodeWithTag("stream-snapshot-save").performClick()
            rule.waitUntil(COMPACT_SAVE_WAIT_MS) { !state.captureExportBusy && (state.captureExportResult != null || state.captureExportError != null) }
            assertNull(state.captureExportError)
            val compact = requireNotNull(state.captureExportResult).file

            assertTrue(compact.name.endsWith(".ind"), compact.name)
            assertEquals(File(directory, "zips"), compact.parentFile)
            assertTrue(requireNotNull(state.captureExportResult).message.contains("Compact capture exported"), state.captureExportResult?.message)
            val opened = openAndWait(state, compact)
            assertEquals(source.logData.map { it.msg }, opened.logData.map { it.msg })
            assertNotNull(opened.attachedVideo)
            assertEquals(listOf(compact.name), compact.parentFile.list().orEmpty().toList(), "no staging folder is left")
        } finally {
            state.close()
        }
    }

    private fun clickWhenReady(tag: String) {
        rule.waitUntil(COMPACT_UI_WAIT_MS) {
            rule.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsActions.OnClick) == true
        }
        rule.onNodeWithTag(tag).performClick()
    }

    /** Clicks the strip button [tag], waits for the export to finish and returns the saved archive. */
    private fun clickAndWait(state: AppState, tag: String): File {
        clickWhenReady(tag)
        rule.waitUntil(COMPACT_SAVE_WAIT_MS) { !state.captureExportBusy && (state.captureExportResult != null || state.captureExportError != null) }
        assertNull(state.captureExportError)
        val result = requireNotNull(state.captureExportResult)
        assertTrue(result.file.isFile, "the archive exists: ${result.file}")
        return result.file
    }

    private fun openAndWait(state: AppState, archive: File): LogTab {
        val openedId = state.openCaptureFile(archive)
        rule.waitUntil(COMPACT_OPEN_WAIT_MS) { state.tab(openedId)?.let { it.contentState == TabContentState.LOADED && it.logData.isNotEmpty() } == true }
        return requireNotNull(state.tab(openedId))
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

    private companion object {
        const val COMPACT_HINT_START = "Smaller log (zstd) and AV1 video when it is smaller"
    }
}
