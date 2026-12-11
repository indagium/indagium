package com.indagium.ui

import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.parseMarkerHeader
import com.indagium.debug.IndagiumToolGateway
import com.indagium.debug.IndagiumToolOperations
import com.indagium.dltTestFrame
import com.indagium.model.AnnBlock
import com.indagium.model.LogTab
import com.indagium.model.TabContentState
import com.indagium.utils.canonicalDltParsedTime
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val PRE_MS = 1_000L
private const val POST_MS = 500L
private const val WAIT_MS = 20_000L
private const val POLL_MS = 20L
private const val ACCEPT_WAIT_MS = 5_000
private const val GAP_MS = 600L
private const val EXPLICIT_MARGIN_MS = 200L
private const val LATER_FRAME_GAP_MS = 60L
private const val FRAME_GAP_MS = 80L

/** The AI/MCP tools `export_capture_snapshot`, `mark_device_issue` and `stop_device_capture` on DLT and script capture tabs, through the tool gateway. */
class StreamCaptureAiToolsTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun everyRangeExportsAStoppedDltCaptureWithTheKeysTheLogcatToolReturns() {
        withStoppedDltCapture(listOf(listOf("one", "two"), listOf("three", "four"))) { tools, state, tabId ->
            val since = tools.export(tabId, "range" to "since_last_save")
            assertEquals(setOf("path", "message", "includedVideo", "opened"), since.keys)
            assertEquals(false, since["includedVideo"])
            assertEquals(false, since["opened"])
            assertEquals(listOf("one", "two", "three", "four"), rowsOf(state, since), "no cursor yet: everything")
            val again = tools.run("export_capture_snapshot", mapOf("tabId" to tabId, "range" to "since_last_save"))
            assertEquals("failed", again["status"])
            assertEquals("Nothing to save in this range", again["error"], "everything up to the cursor was saved already")

            assertEquals(listOf("one", "two", "three", "four"), rowsOf(state, tools.export(tabId, "range" to "all")))
            assertEquals(listOf("one", "two", "three", "four"), rowsOf(state, tools.export(tabId, "range" to "last_minutes", "minutes" to 7)))
            val manifest = requireNotNull(state.streamCaptureManifestFor(requireNotNull(state.tab(tabId))))
            val times = requireNotNull(state.tab(tabId)).logData.map { requireNotNull(canonicalDltParsedTime(it)?.epochMillis) - manifest.startedEpochMs }
            val explicit = tools.export(
                tabId, "range" to "explicit",
                "startElapsedMs" to times[2] - EXPLICIT_MARGIN_MS, "endElapsedMs" to times[3] + EXPLICIT_MARGIN_MS,
            )
            assertEquals(listOf("three", "four"), rowsOf(state, explicit))
        }
    }

    @Test
    fun selectionNeedsSelectedRowsAndSavesTheirRecords() {
        // A DLT selection is mapped by the frames' storage times (milliseconds), so each frame needs its own millisecond.
        withStoppedDltCapture(listOf(listOf("one"), listOf("two"), listOf("three"), listOf("four")), gapMs = FRAME_GAP_MS) { tools, state, tabId ->
            val none = tools.run("export_capture_snapshot", mapOf("tabId" to tabId, "range" to "selection"))
            assertEquals("failed", none["status"])
            assertEquals("No rows are selected in this tab; select rows before requesting range=selection.", none["error"])

            val rows = requireNotNull(state.tab(tabId)).logData
            state.setSelectedRows(tabId, listOf(rows[1].id, rows[2].id))

            assertEquals(listOf("two", "three"), rowsOf(state, tools.export(tabId, "range" to "selection")))
        }
    }

    @Test
    fun theArgumentChecksAreTheLogcatToolsChecks() {
        withStoppedDltCapture(listOf(listOf("one"))) { tools, _, tabId ->
            assertEquals(
                "range=explicit requires startElapsedMs",
                tools.run("export_capture_snapshot", mapOf("tabId" to tabId, "range" to "explicit"))["error"],
            )
            assertEquals(
                "startElapsedMs and endElapsedMs are only valid with range=explicit",
                tools.run("export_capture_snapshot", mapOf("tabId" to tabId, "startElapsedMs" to 1))["error"],
            )
            assertEquals(
                "filename must be a valid archive basename",
                tools.run("export_capture_snapshot", mapOf("tabId" to tabId, "filename" to "a/b"))["error"],
            )
        }
    }

    @Test
    fun aFilenameTakenTwiceGivesTwoFilesAndNeverOverwritesOrRefuses() {
        withStoppedDltCapture(listOf(listOf("one", "two"))) { tools, _, tabId ->
            val first = tools.export(tabId, "filename" to "evidence")
            val second = tools.export(tabId, "filename" to "evidence.zip")

            assertEquals("evidence.zip", File(first["path"] as String).name)
            assertEquals("evidence-2.zip", File(second["path"] as String).name)
            assertEquals(File(first["path"] as String).parentFile, File(second["path"] as String).parentFile)
            assertTrue(File(first["path"] as String).isFile && File(second["path"] as String).isFile)
        }
    }

    @Test
    fun withoutAFilenameTwoSnapshotsOfOneRangeStillGetTwoFiles() {
        withStoppedDltCapture(listOf(listOf("one", "two"))) { tools, state, tabId ->
            val first = tools.export(tabId, "range" to "all")
            val second = tools.export(tabId, "range" to "all")

            assertNotEquals(first["path"], second["path"])
            assertEquals(listOf("one", "two"), rowsOf(state, second))
        }
    }

    @Test
    fun openTrueOpensTheArchiveInANewTab() {
        withStoppedDltCapture(listOf(listOf("one", "two"))) { tools, state, tabId ->
            val before = state.tabs.map { it.id }.toSet()

            val result = tools.export(tabId, "open" to true)

            assertEquals(true, result["opened"])
            waitFor { state.tabs.any { it.id !in before } }
            val opened = state.tabs.first { it.id !in before }
            waitFor { state.tab(opened.id)?.let { it.contentState == TabContentState.LOADED && it.logData.isNotEmpty() } == true }
            assertEquals(listOf("one", "two"), requireNotNull(state.tab(opened.id)).logData.map { it.msg })
        }
    }

    @Test
    fun aLiveSnapshotWithSinceLastSaveContinuesAfterTheFirst() {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = ACCEPT_WAIT_MS
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    val tools = Tools(IndagiumToolOperations(state).toolGateway)
                    send(peer, "early one", "early two")
                    waitFor { state.tab(tabId)?.logData?.size == 2 }

                    val first = tools.export(tabId, "range" to "since_last_save")
                    assertEquals(tabId, state.manualCaptureTabId, "the capture keeps running")
                    Thread.sleep(LATER_FRAME_GAP_MS)
                    send(peer, "late")
                    waitFor { state.tab(tabId)?.logData?.size == 3 }
                    val second = tools.export(tabId, "range" to "since_last_save")

                    assertEquals(listOf("early one", "early two"), rowsOf(state, first))
                    assertEquals(listOf("late"), rowsOf(state, second))
                    state.stopStreamCaptureTab(tabId)
                    waitFor { state.manualCaptureTabId == null }
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun anExportRightAfterMarkDeviceIssueWaitsForTheMarkerAndTheArchiveCarriesIt() {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = ACCEPT_WAIT_MS
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    val tools = Tools(IndagiumToolOperations(state).toolGateway)
                    send(peer, "before one", "before two")
                    waitFor { state.tab(tabId)?.logData?.size == 2 }

                    val mark = tools.start("mark_device_issue", mapOf("tabId" to tabId, "label" to "Crash seen", "note" to "Check the second frame"))
                    send(peer, "inside")
                    waitFor { state.tab(tabId)?.logData?.size == 3 }
                    val export = tools.start("export_capture_snapshot", mapOf("tabId" to tabId, "range" to "all"))

                    val exported = tools.await(export)
                    val marked = tools.await(mark)
                    assertEquals("completed", marked["status"], marked.toString())
                    assertEquals("completed", exported["status"], exported.toString())
                    val markResult = requireNotNull(marked["result"] as? Map<*, *>)
                    assertEquals(tabId, markResult["tabId"])
                    assertEquals(false, markResult["screenshotAttached"])
                    assertEquals("A marker in a DLT or script capture gets no screenshot.", markResult["warning"])
                    val liveNote = requireNotNull(state.tab(tabId)).annotations.blocks.filterIsInstance<AnnBlock.Note>().single()
                    assertEquals(liveNote.id, markResult["noteId"])
                    assertEquals(parseMarkerHeader(liveNote.text)?.id, markResult["markerId"])

                    val opened = openAndWait(state, File((exported["result"] as Map<*, *>)["path"] as String))
                    val note = opened.annotations.blocks.filterIsInstance<AnnBlock.Note>().single()
                    val marker = requireNotNull(parseMarkerHeader(note.text))
                    assertEquals("Crash seen", marker.label)
                    assertTrue(note.text.contains("Check the second frame"), note.text)
                    val logRef = opened.annotations.blocks.filterIsInstance<AnnBlock.LogRef>().single()
                    val byId = opened.logData.associateBy { it.id }
                    assertEquals(listOf("before one", "before two", "inside"), logRef.logIds.map { requireNotNull(byId[it]).msg })
                    state.stopStreamCaptureTab(tabId)
                    waitFor { state.manualCaptureTabId == null }
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun markDeviceIssueOnATabThatIsNotRecordingFailsLikeLogcat() {
        val state = appFor(files.newFolder())
        try {
            val tools = Tools(IndagiumToolOperations(state).toolGateway)

            val result = tools.run("mark_device_issue", mapOf("tabId" to "missing"))

            assertEquals("failed", result["status"])
            assertEquals("The bound capture tab is no longer live", result["error"])
        } finally {
            state.close()
        }
    }

    @Test
    fun stopDeviceCaptureStopsAScriptCaptureAndItsManifestIsStopped() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "plain.sh").apply { writeText("printf 'one\\ntwo\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("plain", "Plain logs", CaptureScript(script.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("plain"))
            waitFor { state.tab(tabId)?.logData?.size == 2 }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            assertEquals(StreamCaptureState.RECORDING, StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording))?.state)
            val tools = Tools(IndagiumToolOperations(state).toolGateway)

            val stopped = tools.await(tools.start("stop_device_capture", mapOf("tabId" to tabId)))

            assertEquals("completed", stopped["status"], stopped.toString())
            assertEquals(mapOf("tabId" to tabId, "status" to "stopped", "retained" to true), stopped["result"])
            assertEquals(null, state.manualCaptureTabId, "the run has finished")
            assertFalse(requireNotNull(state.tab(tabId)).tailing)
            val manifest = requireNotNull(StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording)))
            assertEquals(StreamCaptureState.STOPPED, manifest.state)
            assertNotNull(manifest.endedEpochMs)

            val again = tools.run("stop_device_capture", mapOf("tabId" to tabId))
            assertEquals("failed", again["status"])
            assertEquals("The bound capture tab is no longer live", again["error"])
        } finally {
            state.close()
        }
    }

    @Test
    fun anExternalClientIsAskedUnderTheCapturesNameOnlyForARealStreamTab() {
        withStoppedDltCapture(listOf(listOf("one"))) { _, state, tabId ->
            val approval = requireNotNull(state.streamCaptureApproval(tabId))

            assertTrue(approval.label.contains("DLT or script capture"), approval.label)
            assertTrue(approval.key.startsWith("stream-recording:"), approval.key)
            assertEquals(null, state.streamCaptureApproval("missing"))
        }
    }

    /** Records a DLT TCP capture that receives [groups] of frames, [gapMs] apart, stops it, and calls [block]. */
    private fun withStoppedDltCapture(groups: List<List<String>>, gapMs: Long = GAP_MS, block: (Tools, AppState, String) -> Unit) {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = ACCEPT_WAIT_MS
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    var sent = 0
                    groups.forEachIndexed { index, group ->
                        if (index > 0) Thread.sleep(gapMs)
                        send(peer, group)
                        sent += group.size
                        waitFor { state.tab(tabId)?.logData?.size == sent }
                    }
                    state.stopStreamCaptureTab(tabId)
                    waitFor { state.manualCaptureTabId == null }
                }
                block(Tools(IndagiumToolOperations(state).toolGateway), state, tabId)
            }
        } finally {
            state.close()
        }
    }

    /** The messages of the rows the archive in [result] holds when it is opened in [state]. */
    private fun rowsOf(state: AppState, result: Map<String, Any?>): List<String> =
        openAndWait(state, File(result["path"] as String)).logData.map { it.msg }

    private fun openAndWait(state: AppState, archive: File): LogTab {
        assertTrue(archive.isFile, "the archive exists: $archive")
        val openedId = state.openCaptureFile(archive)
        waitFor { state.tab(openedId)?.let { it.contentState == TabContentState.LOADED && it.logData.isNotEmpty() } == true }
        return requireNotNull(state.tab(openedId))
    }

    private fun send(peer: Socket, messages: List<String>) {
        messages.forEach { peer.getOutputStream().write(dltTestFrame(it)) }
        peer.getOutputStream().flush()
    }

    private fun send(peer: Socket, vararg messages: String) = send(peer, messages.toList())

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for a condition" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun appFor(directory: File) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
        archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
    ).apply {
        updateSettings {
            it.copy(
                captureSessionsDir = directory.absolutePath,
                captureZipDir = File(directory, "zips").absolutePath,
                captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0, markerPreMs = PRE_MS, markerPostMs = POST_MS),
            )
        }
    }

    /** The tool gateway the way an MCP client or the AI panel reaches it, with the device operations' polling folded in. */
    private class Tools(private val gateway: IndagiumToolGateway) {
        /** Starts [name] and returns its operation id without waiting. */
        fun start(name: String, arguments: Map<String, Any?>): String {
            val started = runBlocking { gateway.executeSuspending(name, arguments) } as Map<*, *>
            return requireNotNull(started["operationId"] as? String) { started.toString() }
        }

        /** Polls the operation [id] until it is no longer running and returns its status. */
        fun await(id: String): Map<String, Any?> {
            val deadline = System.currentTimeMillis() + WAIT_MS
            while (true) {
                val status = runBlocking { gateway.executeSuspending("get_capture_operation_status", mapOf("operationId" to id)) } as Map<*, *>
                if (status["status"] != "running") return status.entries.associate { it.key.toString() to it.value }
                check(System.currentTimeMillis() < deadline) { "Operation $id did not finish" }
                Thread.sleep(POLL_MS)
            }
        }

        /** Runs [name] to the end and returns the final status (`status`, `result` or `error`). */
        fun run(name: String, arguments: Map<String, Any?>): Map<String, Any?> = await(start(name, arguments))

        /** Runs `export_capture_snapshot` for [tabId] with [arguments], requires it to succeed and returns its result. */
        fun export(tabId: String, vararg arguments: Pair<String, Any?>): Map<String, Any?> {
            val status = run("export_capture_snapshot", mapOf("tabId" to tabId) + arguments)
            assertEquals("completed", status["status"], status.toString())
            return (status["result"] as Map<*, *>).entries.associate { it.key.toString() to it.value }
        }
    }
}
