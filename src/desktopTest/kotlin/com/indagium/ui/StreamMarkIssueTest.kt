package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.indagium.capture.CaptureArchiveReader
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.parseMarkerHeader
import com.indagium.dltTestFrame
import com.indagium.model.AnnBlock
import com.indagium.model.LogTab
import com.indagium.model.TabContentState
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Fixture frames use real receipt times. Leave room for socket reads, Compose polling, and the
// marker's IO coroutine to be scheduled independently on the shared macOS runner.
private const val PRE_MS = 3_000L
private const val POST_MS = 1_500L
private const val RECORD_WAIT_MS = 8_000L
private const val STOP_WAIT_MS = 10_000L
private const val SAVE_WAIT_MS = 20_000L
private const val OPEN_WAIT_MS = 20_000L
private const val UI_WAIT_MS = 5_000L
private const val ACCEPT_WAIT_MS = 5_000

/** "Mark issue" in DLT and script captures, from the press to the reopened archive. */
@OptIn(ExperimentalTestApi::class)
class StreamMarkIssueTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aLiveDltMarkerHoldsExactlyTheFramesOfItsWindowAndUndoRemovesIt() {
        withMarkedDltCapture(stop = false) { state, tabId ->
            val blocks = requireNotNull(state.tab(tabId)).annotations.blocks
            val note = blocks.filterIsInstance<AnnBlock.Note>().single()
            val logRef = blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(listOf(note.id, logRef.id), blocks.map { it.id }, "the LogRef sits right under its Note")
            assertEquals(WINDOW_MESSAGES, messagesOf(state.tab(tabId), logRef.logIds))
            val marker = requireNotNull(parseMarkerHeader(note.text))
            assertEquals(logRef.logIds.first(), marker.firstOrdinal)
            assertEquals(logRef.logIds.last(), marker.lastOrdinal)
            assertNull(marker.screenshotPath)
            assertTrue(requireNotNull(state.tab(tabId)).tailing, "the capture keeps running")

            state.undoMarkIssue(tabId)

            assertTrue(requireNotNull(state.tab(tabId)).annotations.blocks.isEmpty(), "Undo removes the Note and its LogRef")
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
        }
    }

    @Test
    fun aSavedZipReopensWithTheMarkerNoteAndALogRefOnTheSameRows() {
        withMarkedDltCapture(stop = true) { state, tabId ->
            val zip = saveWhole(state, tabId)

            val opened = openAndWait(state, zip)

            val blocks = opened.annotations.blocks
            assertNotNull(blocks.filterIsInstance<AnnBlock.Note>().firstNotNullOfOrNull { parseMarkerHeader(it.text) })
            val logRef = blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(WINDOW_MESSAGES, messagesOf(opened, logRef.logIds))
        }
    }

    @Test
    fun aSnapshotThatContainsTheWindowPointsTheLogRefAtTheReopenedRows() {
        withMarkedDltCapture(stop = true) { state, tabId ->
            val rows = requireNotNull(state.tab(tabId)).logData
            // The first frame ("ancient") is out of the marker's window; keeping everything after it renumbers every row.
            state.setSelectedRows(tabId, rows.drop(1).map { it.id })

            val zip = snapshot(state, tabId, SnapshotRangeChoice.SELECTION)

            val opened = openAndWait(state, zip)
            assertEquals(rows.drop(1).map { it.msg }, opened.logData.map { it.msg })
            val logRef = opened.annotations.blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(listOf(1, 2, 3), logRef.logIds, "the ids are the ones of the reopened rows, not of the live tab")
            assertEquals(WINDOW_MESSAGES, messagesOf(opened, logRef.logIds))
            val marker = opened.annotations.blocks.filterIsInstance<AnnBlock.Note>().firstNotNullOf { parseMarkerHeader(it.text) }
            assertEquals(1, marker.firstOrdinal)
            assertEquals(3, marker.lastOrdinal)
        }
    }

    @Test
    fun aSnapshotThatExcludesTheWindowKeepsTheNoteButNotItsLogRef() {
        withMarkedDltCapture(stop = true) { state, tabId ->
            val rows = requireNotNull(state.tab(tabId)).logData
            state.setSelectedRows(tabId, listOf(rows.first().id))

            val zip = snapshot(state, tabId, SnapshotRangeChoice.SELECTION)

            val opened = openAndWait(state, zip)
            assertEquals(listOf("ancient"), opened.logData.map { it.msg })
            assertTrue(opened.annotations.blocks.none { it is AnnBlock.LogRef })
            val marker = opened.annotations.blocks.filterIsInstance<AnnBlock.Note>().firstNotNullOf { parseMarkerHeader(it.text) }
            assertNull(marker.firstOrdinal)
            assertNull(marker.lastOrdinal)
        }
    }

    @Test
    fun withNotesKeptOutOfSnapshotsTheArchiveCarriesNeitherNotesNorMarkersAsALogcatSnapshotDoesNot() {
        withMarkedDltCapture(stop = true) { state, tabId ->
            state.updateSettings { it.copy(captureSettings = it.captureSettings.copy(markerNotesInSnapshot = false)) }

            val zip = saveWhole(state, tabId)

            CaptureArchiveReader.open(zip, File(files.newFolder(), "cache")).use { imported ->
                assertNull(imported.descriptor.notes)
                assertTrue(imported.descriptor.markers.isEmpty())
            }
            assertTrue(openAndWait(state, zip).annotations.blocks.isEmpty())
        }
    }

    @Test
    fun aLogcatProfileScriptMarksItsWindowFromTheRowsTimeOfDayAndACutKeepsTheLogRef() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "logcat.sh").apply {
            writeText(
                "printf '01-01 %s.000  100  200 I Tag: first\\n' \"\$(date +%H:%M:%S)\"\n" +
                    "sleep 1\n" +
                    "printf '01-01 %s.000  100  200 I Tag: second\\n' \"\$(date +%H:%M:%S)\"\n" +
                    "exec sleep 30\n",
            )
        }
        val state = appFor(directory, preMs = 4_000L, postMs = 300L)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logcat", "Logcat text", CaptureScript(script.path), "android-logcat"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logcat"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 2 }

            state.markStreamIssue(tabId)
            rule.waitUntil(RECORD_WAIT_MS) { blocksOf(state, tabId).any { it is AnnBlock.LogRef } }

            assertEquals(listOf("first", "second"), messagesOf(state.tab(tabId), blocksOf(state, tabId).filterIsInstance<AnnBlock.LogRef>().single().logIds))
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }

            val whole = openAndWait(state, saveWhole(state, tabId))
            assertEquals(listOf("first", "second"), messagesOf(whole, whole.annotations.blocks.filterIsInstance<AnnBlock.LogRef>().single().logIds))

            val cut = openAndWait(state, snapshot(state, tabId, SnapshotRangeChoice.LAST_MINUTES))
            assertEquals(2, cut.logData.size)
            val cutRef = cut.annotations.blocks.filterIsInstance<AnnBlock.LogRef>().single()
            assertEquals(listOf("first", "second"), messagesOf(cut, cutRef.logIds), "a cut keeps the marked rows of a Logcat-profile log")
            assertTrue(cut.annotations.blocks.any { it is AnnBlock.Note }, "the Note is kept")
        } finally {
            state.close()
        }
    }

    @Test
    fun aMarkerInABusyScriptCaptureHoldsEveryRowUpToTheEndOfItsWindow() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "busy.sh").apply { writeText("i=0\nwhile :; do i=$((i+1)); echo \"line ${'$'}i\"; sleep 0.02; done\n") }
        val state = appFor(directory, preMs = 0L, postMs = BUSY_POST_MS)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("busy", "Busy text", CaptureScript(script.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("busy"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData.orEmpty().isNotEmpty() }
            assertTheMarkerHoldsItsWholeWindow(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun aMarkerInABusyDltCaptureHoldsEveryRowUpToTheEndOfItsWindow() {
        val state = appFor(files.newFolder(), preMs = 0L, postMs = BUSY_POST_MS)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = ACCEPT_WAIT_MS
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    val sender = kotlin.concurrent.thread(isDaemon = true) {
                        runCatching { generateSequence(1) { it + 1 }.forEach { send(peer, "frame $it"); Thread.sleep(BUSY_FRAME_MS) } }
                    }
                    rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData.orEmpty().isNotEmpty() }
                    assertTheMarkerHoldsItsWholeWindow(state, tabId)
                    sender.interrupt()
                }
            }
        } finally {
            state.close()
        }
    }

    /** Presses Mark issue three times and compares each LogRef with the rows the recording says were received in its window. */
    private fun assertTheMarkerHoldsItsWholeWindow(state: AppState, tabId: String) {
        val recording = File(requireNotNull(requireNotNull(state.tab(tabId)).sourcePath))
        val presses = (1..3).map { count ->
            state.markStreamIssue(tabId)
            rule.waitUntil(RECORD_WAIT_MS) { blocksOf(state, tabId).count { it is AnnBlock.LogRef } == count }
            blocksOf(state, tabId).filterIsInstance<AnnBlock.LogRef>().last().logIds
        }
        state.stopStreamCaptureTab(tabId)
        rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
        val manifest = requireNotNull(StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording)))
        val time = streamRowEpochMs(
            requireNotNull(state.pinnedLogFormatProfile(tabId)), streamLineTiming(recording, manifest, allowPartialTail = false), System.currentTimeMillis(),
        )
        val markers = blocksOf(state, tabId).filterIsInstance<AnnBlock.Note>().map { requireNotNull(parseMarkerHeader(it.text)) }.sortedBy { it.elapsedMs }
        markers.zip(presses).forEach { (marker, held) ->
            val pressedAt = manifest.startedEpochMs + marker.elapsedMs
            val expected = requireNotNull(state.tab(tabId)).logData.filter { row -> time(row)?.let { it in pressedAt..pressedAt + BUSY_POST_MS } == true }
            assertEquals(expected.map { it.id }, held)
        }
    }

    @Test
    fun theStripMarksAnIssueAndOffersUndoOnlyWhileItIsUndoable() {
        withMarkedDltCapture(stop = false, press = false) { state, tabId ->
            rule.setContent { state.tab(tabId)?.let { StreamCaptureStrip(state, it, {}) } }

            rule.onNodeWithTag("capture-stream-mark-issue").performClick()
            rule.waitUntil(UI_WAIT_MS) { blocksOf(state, tabId).any { it is AnnBlock.Note } }
            rule.waitUntil(UI_WAIT_MS) { nodeCount("capture-stream-marker-undo") == 1 }

            rule.onNodeWithTag("capture-stream-marker-undo").performClick()
            rule.waitUntil(UI_WAIT_MS) { blocksOf(state, tabId).isEmpty() }
            rule.waitUntil(UI_WAIT_MS) { nodeCount("capture-stream-marker-undo") == 0 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
        }
    }

    @Test
    fun aPressOnATabThatIsNotRecordingSaysSo() {
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            state.markStreamIssue("missing")

            assertEquals("Mark issue failed: capture has already stopped", state.captureScreenshotStatus)
        } finally {
            state.close()
        }
    }

    /**
     * Records a DLT TCP capture: an "ancient" frame, then (after the window before a press has passed) two frames before the press,
     * the press itself and one frame after it. With [press] false it stops after the frames before the press. Calls [block] with the
     * marker's LogRef in place and, with [stop], the capture stopped.
     */
    private fun withMarkedDltCapture(stop: Boolean, press: Boolean = true, block: (AppState, String) -> Unit) {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = ACCEPT_WAIT_MS
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    send(peer, "ancient")
                    rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
                    Thread.sleep(PRE_MS + SETTLE_MS)
                    send(peer, "before one")
                    send(peer, "before two")
                    rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 3 }
                    if (press) {
                        state.markStreamIssue(tabId)
                        rule.waitUntil(RECORD_WAIT_MS) { blocksOf(state, tabId).any { it is AnnBlock.Note } }
                        send(peer, "inside")
                        rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 4 }
                        rule.waitUntil(RECORD_WAIT_MS) { blocksOf(state, tabId).any { it is AnnBlock.LogRef } }
                        // The header is re-stamped with the whole window right after the LogRef is added: wait for that step too.
                        rule.waitUntil(RECORD_WAIT_MS) {
                            blocksOf(state, tabId).filterIsInstance<AnnBlock.Note>()
                                .firstNotNullOfOrNull { parseMarkerHeader(it.text) }?.lastOrdinal == WINDOW_LAST_ROW
                        }
                    }
                    if (stop) {
                        state.stopStreamCaptureTab(tabId)
                        rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
                    }
                    block(state, tabId)
                }
            }
        } finally {
            state.close()
        }
    }

    private fun send(peer: Socket, message: String) {
        peer.getOutputStream().write(dltTestFrame(message))
        peer.getOutputStream().flush()
    }

    private fun blocksOf(state: AppState, tabId: String) = state.tab(tabId)?.annotations?.blocks.orEmpty()

    private fun messagesOf(tab: LogTab?, ids: List<Int>): List<String> {
        val byId = requireNotNull(tab).logData.associateBy { it.id }
        return ids.map { requireNotNull(byId[it]).msg }
    }

    private fun nodeCount(tag: String): Int = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun saveWhole(state: AppState, tabId: String): File {
        state.saveStreamCaptureWhole(tabId, CaptureExportFormat.ZIP)
        return awaitExport(state)
    }

    private fun snapshot(state: AppState, tabId: String, range: SnapshotRangeChoice): File {
        state.saveStreamCaptureSnapshot(tabId, StreamSnapshotChoice(range, customMinutes = 1), openAfter = false)
        return awaitExport(state)
    }

    private fun awaitExport(state: AppState): File {
        rule.waitUntil(SAVE_WAIT_MS) { !state.captureExportBusy && (state.captureExportResult != null || state.captureExportError != null) }
        assertNull(state.captureExportError)
        return requireNotNull(state.captureExportResult).file.also { assertTrue(it.isFile, "the archive exists: $it") }
    }

    private fun openAndWait(state: AppState, archive: File): LogTab {
        val openedId = state.openCaptureFile(archive)
        rule.waitUntil(OPEN_WAIT_MS) { state.tab(openedId)?.let { it.contentState == TabContentState.LOADED && it.logData.isNotEmpty() } == true }
        return requireNotNull(state.tab(openedId))
    }

    private fun appFor(directory: File, preMs: Long = PRE_MS, postMs: Long = POST_MS) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
        archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
    ).apply {
        updateSettings {
            it.copy(
                captureSessionsDir = directory.absolutePath,
                captureZipDir = File(directory, "zips").absolutePath,
                captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0, markerPreMs = preMs, markerPostMs = postMs),
            )
        }
    }

    private companion object {
        const val SETTLE_MS = 200L
        const val BUSY_POST_MS = 600L
        const val BUSY_FRAME_MS = 10L

        /** The row id of the "inside" frame: the fourth row of the tab. */
        const val WINDOW_LAST_ROW = 4
        val WINDOW_MESSAGES = listOf("before one", "before two", "inside")
    }
}
