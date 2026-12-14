package com.indagium.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.indagium.capture.CaptureArchiveReader
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.CaptureExportResult
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.ScriptLogReceiptWriter
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamCaptureArchiveExporter
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.StreamRecordingEntry
import com.indagium.dltTestFrame
import com.indagium.model.LogEntry
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.LogTab
import com.indagium.model.TabContentState
import com.indagium.video.VideoPlayerController
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SAVE_WAIT_MS = 20_000L
private const val OPEN_WAIT_MS = 20_000L
private const val RECORD_WAIT_MS = 8_000L
private const val STOP_WAIT_MS = 10_000L
private const val LATER_FRAME_GAP_MS = 60L
private const val PLAYHEAD_WINDOW_MS = 300L
private const val STARTED_AT_MS = 1_700_000_000_000L

/** Saving a range of a DLT or script recording, live and stopped, without the popover: what the archive holds and what the manifest keeps. */
@OptIn(ExperimentalTestApi::class)
class StreamSnapshotTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun stoppedWholeExportsRejectOversizedLogsBeforeIndexingButASelectionCanStillFit() {
        val directory = files.newFolder()
        val recording = seedStreamRecording(
            directory, "scripts", "large.log", "one\ntwo\n".toByteArray(), StreamCaptureKind.SCRIPT, "Large", "plain-text",
        )
        val manifestFile = StreamCaptureManifest.fileFor(recording)
        val manifest = requireNotNull(StreamCaptureManifest.read(manifestFile))
        val state = appFor(directory)
        try {
            val saves = StreamCaptureSaves(state, StreamCaptureArchiveExporter(logLimitBytes = 4L))
            val unreadableRows = object : AbstractList<LogEntry>() {
                override val size: Int get() = error("Oversized whole saves must never index the rows")

                override fun get(index: Int): LogEntry = error("Unexpected row access")
            }
            val request = StreamSnapshotRequest(
                recording, StreamSnapshotChoice(SnapshotRangeChoice.ALL), live = false, openAfter = false, notes = null,
                rows = unreadableRows, selected = emptySet(), pinnedProfile = null, playheadVideoMs = null,
            )
            val refused = assertFailsWith<IOException> {
                StreamSnapshotSave(state, saves, request).saveStreamSnapshot { error("Unexpected scan: $it") }
            }
            assertTrue("shorter range" in refused.message.orEmpty())
            assertFailsWith<IOException> { saves.exportLaneArchive(recording, File(directory, "lane.zip"), null, unreadableRows, live = false) }
            for (format in CaptureExportFormat.entries) {
                saves.saveWholeRecording(StreamRecordingEntry(recording, manifest, interrupted = false), format)
                rule.waitUntil(SAVE_WAIT_MS) { !state.captureExportBusy }
                assertEquals(refused.message, state.captureExportError)
            }
            assertEquals(manifest, StreamCaptureManifest.read(manifestFile))
            val rows = state.parseStreamRecordingRows(recording, requireNotNull(com.indagium.utils.logFormatProfileFromJson(manifest.profileJson)))
            val cut = request.copy(choice = StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), rows = rows, selected = setOf(rows.first().id))
            val saved = StreamSnapshotSave(state, saves, cut).saveStreamSnapshot { }
            CaptureArchiveReader.open(saved.file, File(directory, "check")).use { assertEquals("one\n", it.logFile.readText()) }
        } finally {
            state.close()
        }
    }

    @Test
    fun aLiveDltSnapshotHoldsExactlyTheFramesSoFarAndTheCaptureKeepsRunning() {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    peer.getOutputStream().write(dltTestFrame("Frame one") + dltTestFrame("Frame two") + dltTestFrame("Frame three"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 3 }

                    val zip = save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.ALL)).file

                    assertEquals(tabId, state.manualCaptureTabId, "the capture is still running")
                    assertTrue(requireNotNull(state.tab(tabId)).tailing)
                    assertEquals(listOf("Frame one", "Frame two", "Frame three"), openAndWait(state, zip).logData.map { it.msg })
                    peer.getOutputStream().write(dltTestFrame("Frame four"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 4 }
                    assertEquals("Frame four", requireNotNull(state.tab(tabId)).logData.last().msg)
                    state.stopStreamCaptureTab(tabId)
                    rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun sinceLastSaveTwiceLiveSavesOnlyTheFramesThatArrivedAfterTheFirstSave() {
        val directory = files.newFolder()
        val state = appFor(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    peer.getOutputStream().write(dltTestFrame("Early one") + dltTestFrame("Early two"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 2 }
                    val choice = StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE)

                    val first = save(state, tabId, choice).file
                    Thread.sleep(LATER_FRAME_GAP_MS)
                    peer.getOutputStream().write(dltTestFrame("Late one") + dltTestFrame("Late two"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 4 }
                    val second = save(state, tabId, choice).file

                    assertNotEquals(first.name, second.name)
                    assertEquals(listOf("Early one", "Early two"), openAndWait(state, first).logData.map { it.msg })
                    assertEquals(listOf("Late one", "Late two"), openAndWait(state, second).logData.map { it.msg })
                    val manifest = requireNotNull(StreamCaptureManifest.read(StreamCaptureManifest.fileFor(File(requireNotNull(state.tab(tabId)?.sourcePath)))))
                    assertEquals(2, manifest.exportCounter)
                    assertNotNull(manifest.saveCursorEpochMs)
                    state.stopStreamCaptureTab(tabId)
                    rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aStoppedCsvRecordingSavesTheRecordsOfTheSelectedRows() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "csv.sh").apply { writeText("printf 'time,message\\n1,alpha\\n2,bravo\\n3,charlie\\n4,delta\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            val csv = LogFormatProfile(
                id = "snapshot-csv", name = "Snapshot CSV", engine = LogFormatEngine.CSV, hasHeader = true,
                fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
            )
            state.updateSettings { it.copy(customLogFormatProfiles = it.customLogFormatProfiles + csv) }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("csv", "CSV logs", CaptureScript(logs.path), csv.id))
            val tabId = requireNotNull(state.startScriptCaptureTab("csv"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 4 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            val rows = requireNotNull(state.tab(tabId)).logData
            state.setSelectedRows(tabId, listOf(rows[1].id, rows[2].id))

            val zip = save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.SELECTION)).file

            val opened = openAndWait(state, zip)
            assertEquals(listOf("bravo", "charlie"), opened.logData.map { it.msg })
            assertEquals("snapshot-csv", opened.logFormatProfileId)
        } finally {
            state.close()
        }
    }

    @Test
    fun aLiveSnapshotStopsWhereTheViewersRowsStopEvenWhenTheFileIsAhead() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "csv.sh").apply { writeText("printf 'time,message\\n1,alpha\\n2,bravo\\n3,charlie\\n4,delta\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            val csv = LogFormatProfile(
                id = "snapshot-csv", name = "Snapshot CSV", engine = LogFormatEngine.CSV, hasHeader = true,
                fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
            )
            state.updateSettings { it.copy(customLogFormatProfiles = it.customLogFormatProfiles + csv) }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("csv", "CSV logs", CaptureScript(logs.path), csv.id))
            val tabId = requireNotNull(state.startScriptCaptureTab("csv"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 4 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            val recording = File(requireNotNull(tab.sourcePath))
            // The file runs ahead of the rows: a complete record the viewer has not shown yet, then a quoted record that is still being written.
            recording.appendText("5,echo\n6,\"foxtrot,\nstill going")

            val rows = tab.logData
            val saves = StreamCaptureSaves(state)

            fun snapshot(choice: StreamSnapshotChoice, selected: Set<Int>): File {
                val request = StreamSnapshotRequest(
                    recording = recording, choice = choice, live = true, openAfter = false, notes = null, rows = rows,
                    selected = selected, pinnedProfile = null, playheadVideoMs = null,
                )
                return StreamSnapshotSave(state, saves, request).saveStreamSnapshot { }.file
            }

            val selection = snapshot(StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), setOf(rows.last().id))
            assertEquals(listOf("delta"), openAndWait(state, selection).logData.map { it.msg })
            val everything = snapshot(StreamSnapshotChoice(SnapshotRangeChoice.ALL), emptySet())
            assertEquals(listOf("alpha", "bravo", "charlie", "delta"), openAndWait(state, everything).logData.map { it.msg })
        } finally {
            state.close()
        }
    }

    @Test
    fun selectingARowThatAnotherRowInterleavesWithSavesTheWholeMergedRecord() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // CRI joins stdout's partial and final fragments across the stderr row between them: the stdout row spans lines 1..3.
        val cri = "2024-01-01T00:00:00.000000000Z stdout P hello \\n2024-01-01T00:00:01.000000000Z stderr F oops\\n" +
            "2024-01-01T00:00:02.000000000Z stdout F world\\n"
        val logs = File(directory, "cri.sh").apply { writeText("printf '$cri'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("cri", "CRI logs", CaptureScript(logs.path), "kubernetes-cri"))
            val tabId = requireNotNull(state.startScriptCaptureTab("cri"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 2 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            val rows = requireNotNull(state.tab(tabId)).logData
            val stdoutRow = rows.single { it.sourceEndLine == 3L }
            state.setSelectedRows(tabId, listOf(stdoutRow.id))

            val zip = save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.SELECTION)).file

            CaptureArchiveReader.open(zip, File(directory, "reader")).use { imported ->
                assertEquals(File(requireNotNull(state.tab(tabId)?.sourcePath)).readText(), imported.logFile.readText(), "all three lines, none cut mid-row")
            }
            val opened = openAndWait(state, zip)
            assertEquals(2, opened.logData.size)
            assertTrue(opened.logData.any { "hello" in it.msg && "world" in it.msg }, "the stdout row is joined")
            assertTrue(opened.logData.any { "oops" in it.msg }, "the interleaved stderr row is saved with it")
        } finally {
            state.close()
        }
    }

    @Test
    fun aLiveSnapshotOfATextCaptureWithNoRowsYetSavesNothingInsteadOfAnUnfinishedRecord() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "csv.sh").apply { writeText("printf 'time,message\\n1,alpha\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            val csv = LogFormatProfile(
                id = "snapshot-csv", name = "Snapshot CSV", engine = LogFormatEngine.CSV, hasHeader = true,
                fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
            )
            state.updateSettings { it.copy(customLogFormatProfiles = it.customLogFormatProfiles + csv) }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("csv", "CSV logs", CaptureScript(logs.path), csv.id))
            val tabId = requireNotNull(state.startScriptCaptureTab("csv"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            // The viewer has parsed nothing yet, and the file holds only the header and an unfinished quoted record.
            recording.writeText("time,message\n1,\"alpha,\nstill going")
            val request = StreamSnapshotRequest(
                recording = recording, choice = StreamSnapshotChoice(SnapshotRangeChoice.ALL), live = true, openAfter = false, notes = null,
                rows = emptyList(), selected = emptySet(), pinnedProfile = null, playheadVideoMs = null,
            )

            val save = StreamSnapshotSave(state, StreamCaptureSaves(state), request)
            val refused = assertFailsWith<StreamSnapshotRefusedException> { save.saveStreamSnapshot { } }

            assertEquals("Nothing to save in this range", refused.message)
            assertTrue(zipFolder(directory).list().orEmpty().isEmpty(), "no archive or staging folder is left")
        } finally {
            state.close()
        }
    }

    @Test
    fun aLiveSnapshotOfALogcatProfileCaptureWithNoSourceLinesStillSavesItsLines() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logcat.sh").apply { writeText("printf 'first line\\nsecond line\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logcat", "Logcat text", CaptureScript(logs.path), "android-logcat"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logcat"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.sourcePath?.let { File(it).length() >= "first line\nsecond line\n".length } == true }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            val request = StreamSnapshotRequest(
                recording = recording, choice = StreamSnapshotChoice(SnapshotRangeChoice.ALL), live = true, openAfter = false, notes = null,
                rows = emptyList(), selected = emptySet(), pinnedProfile = null, playheadVideoMs = null,
            )

            val result = StreamSnapshotSave(state, StreamCaptureSaves(state), request).saveStreamSnapshot { }

            CaptureArchiveReader.open(result.file, File(directory, "reader")).use { imported ->
                assertEquals("first line\nsecond line\n", imported.logFile.readText())
            }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    @Test
    fun sinceLastSaveResumesFromTheBytePositionEvenWhenTheRecordsShareOneReceiveTime() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val text = "time,message\n1,alpha\n2,bravo\n3,charlie\n4,delta\n"
        val logs = File(directory, "csv.sh").apply { writeText("printf 'time,message\\n1,alpha\\n2,bravo\\n3,charlie\\n4,delta\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            val csv = LogFormatProfile(
                id = "snapshot-csv", name = "Snapshot CSV", engine = LogFormatEngine.CSV, hasHeader = true,
                fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
            )
            state.updateSettings { it.copy(customLogFormatProfiles = it.customLogFormatProfiles + csv) }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("csv", "CSV logs", CaptureScript(logs.path), csv.id))
            val tabId = requireNotNull(state.startScriptCaptureTab("csv"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 4 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            // One stdout read delivered every line: all four records carry the same receive time.
            assertEquals(text, recording.readText())
            ScriptLogReceiptWriter(ScriptLogReceiptTiming.fileFor(recording)).use { it.record(text.toByteArray(), text.length, STARTED_AT_MS) }
            val rows = requireNotNull(state.tab(tabId)).logData
            state.setSelectedRows(tabId, listOf(rows[0].id, rows[1].id))

            val first = save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.SELECTION)).file
            assertEquals(listOf("alpha", "bravo"), openAndWait(state, first).logData.map { it.msg })
            val second = save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE)).file
            assertEquals(listOf("charlie", "delta"), openAndWait(state, second).logData.map { it.msg })

            state.saveStreamCaptureSnapshot(tabId, StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE), openAfter = false)
            rule.waitUntil(SAVE_WAIT_MS) { !state.captureExportBusy && state.captureExportError != null }
            assertEquals("Nothing to save in this range", state.captureExportError)
        } finally {
            state.close()
        }
    }

    @Test
    fun aroundThePlayheadOfAStoppedRecordingWithVideoKeepsOnlyTheRowsInTheWindowAndAClip() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        writeVideoScripts(directory, waitForStop = true)
        val logs = File(directory, "rows.sh").apply {
            writeText("printf 'row one\\n'\nsleep 1.2\nprintf 'row two\\n'\nsleep 1.2\nprintf 'row three\\n'\nexec sleep 30\n")
        }
        val player = PositionedVideoController()
        val state = appFor(directory, player)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Timed rows", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(File(directory, "video.sh").path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 3 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            assertNotNull(tab.attachedVideo)
            val manifest = requireNotNull(state.streamCaptureManifestFor(tab))
            val timingFile = File(File(requireNotNull(tab.sourcePath)).parentFile, requireNotNull(manifest.lineTimingFileName))
            val timing = requireNotNull(ScriptLogReceiptTiming.read(timingFile))
            // The player sits on the second row.
            player.positionMs = requireNotNull(timing.epochMillis(2)) - requireNotNull(manifest.videoStartEpochMs)
            assertNotNull(state.videoController(tabId))

            val choice = StreamSnapshotChoice(SnapshotRangeChoice.AROUND_PLAYHEAD, beforeMs = PLAYHEAD_WINDOW_MS, afterMs = PLAYHEAD_WINDOW_MS)
            val zip = save(state, tabId, choice).file

            assertEquals(listOf("row two"), openAndWait(state, zip).logData.map { it.msg })
            CaptureArchiveReader.open(zip, File(directory, "reader-cache")).use { imported ->
                assertNotNull(imported.descriptor.video, "the clip around the second row is in the archive")
                assertTrue(requireNotNull(imported.videoFile).length() > 0)
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aLiveSnapshotOfAnMp4RecordingIsLogOnlyAndSaysWhy() {
        val (zip, result) = liveVideoSnapshot(CaptureVideoContainer.MP4)

        assertTrue(result.message.contains("Video is included after Stop"), result.message)
        CaptureArchiveReader.open(zip, File(zip.parentFile.parentFile, "reader-cache")).use { assertNull(it.descriptor.video) }
    }

    @Test
    fun aLiveSnapshotOfAnMkvRecordingContainsAClipOfTheGrowingVideo() {
        val (zip, result) = liveVideoSnapshot(CaptureVideoContainer.MKV)

        assertTrue(!result.message.contains("Video"), result.message)
        CaptureArchiveReader.open(zip, File(zip.parentFile.parentFile, "reader-cache")).use { imported ->
            assertNotNull(imported.descriptor.video)
            assertTrue(requireNotNull(imported.videoFile).length() > 0)
        }
    }

    @Test
    fun aLiveSnapshotCutsTheVideoFromTheFirstFrameTimeTheScriptReportedNotTheLaunchTime() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        // The video exists at once, but the script reports its first frame only two seconds after it was launched: well after the test
        // has read the provisional launch time from the manifest, so the storage monitor cannot have replaced it yet.
        File(directory, "video.sh").writeText(
            "cp sample.mkv \"\${1#--output=}\"\nsleep 2\n" +
                "printf '%s' \"\$(( \$(date +%s) * 1000 ))\" > \"\$INDAGIUM_VIDEO_START_TIME_FILE\"\nIFS= read -r stop\n",
        )
        val logs = File(directory, "rows.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(File(directory, "video.sh").path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            val manifestFile = StreamCaptureManifest.fileFor(recording)
            val launched = requireNotNull(waitForManifest(manifestFile) { it.videoStartEpochMs != null }.videoStartEpochMs)
            val reportedFile = File(recording.parentFile, requireNotNull(StreamCaptureManifest.read(manifestFile)?.videoFileName) + ".start-time")
            rule.waitUntil(RECORD_WAIT_MS) { reportedFile.isFile && reportedFile.readText().trim().toLongOrNull() != null }
            val reported = reportedFile.readText().trim().toLong()
            assertNotEquals(launched, reported, "the reported first-frame time is later than the launch time")

            save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.ALL))

            assertEquals(reported, StreamCaptureManifest.read(manifestFile)?.videoStartEpochMs, "the live snapshot used the reported time")
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            assertEquals(reported, StreamCaptureManifest.read(manifestFile)?.videoStartEpochMs, "and so does the stopped recording")
        } finally {
            state.close()
        }
    }

    @Test
    fun theStoppedManifestKeepsTheCursorAndCounterALiveSnapshotSet() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "plain.sh").apply { writeText("printf 'one\\ntwo\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("plain", "Plain logs", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("plain"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 2 }
            val manifestFile = StreamCaptureManifest.fileFor(File(requireNotNull(state.tab(tabId)?.sourcePath)))
            save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.ALL))
            val live = requireNotNull(StreamCaptureManifest.read(manifestFile))
            assertEquals(1, live.exportCounter)
            val cursor = requireNotNull(live.saveCursorEpochMs)

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }

            val stopped = requireNotNull(StreamCaptureManifest.read(manifestFile))
            assertEquals(StreamCaptureState.STOPPED, stopped.state)
            assertEquals(1, stopped.exportCounter)
            assertEquals(cursor, stopped.saveCursorEpochMs)
        } finally {
            state.close()
        }
    }

    @Test
    fun aSnapshotThatSelectsNothingReportsItAndWritesNoFile() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "plain.sh").apply { writeText("printf 'one\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("plain", "Plain logs", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("plain"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 1 }

            state.saveStreamCaptureSnapshot(tabId, StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), openAfter = false)
            rule.waitUntil(SAVE_WAIT_MS) { !state.captureExportBusy && state.captureExportError != null }

            assertEquals("Nothing to save in this range", state.captureExportError)
            assertTrue(zipFolder(directory).list().orEmpty().isEmpty(), "no archive or staging folder is left")
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    @Test
    fun aLiveSnapshotOfAJsonMetadataRecordingIsRefusedUntilStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "json.sh").apply { writeText("printf '{\"message\":\"hello\"}\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("json", "JSON logs", CaptureScript(logs.path), "metadata-json"))
            val tabId = requireNotNull(state.startScriptCaptureTab("json"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.sourcePath?.let { File(it).length() > 0 } == true }

            state.saveStreamCaptureSnapshot(tabId, StreamSnapshotChoice(SnapshotRangeChoice.ALL), openAfter = false)
            rule.waitUntil(SAVE_WAIT_MS) { !state.captureExportBusy && state.captureExportError != null }

            assertEquals("This format can be saved when the capture stops", state.captureExportError)
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            val zip = save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.ALL)).file
            assertTrue(zip.isFile)
        } finally {
            state.close()
        }
    }

    /** Records a plain-text capture whose video script writes its file at once, snapshots it live, stops, and returns the archive. */
    private fun liveVideoSnapshot(container: CaptureVideoContainer): Pair<File, CaptureExportResult> {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        writeVideoScripts(directory, waitForStop = false)
        // Two rows a second apart: a video window has to span at least one frame to hold any video.
        val logs = File(directory, "rows.sh").apply { writeText("printf 'live row\\n'\nsleep 1\nprintf 'second live row\\n'\nexec sleep 30\n") }
        val state = appFor(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("rows", "Live rows", CaptureScript(logs.path), "plain-text"))
            val video = CaptureScript(File(directory, "video.sh").path)
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", video, container = container))
            val tabId = requireNotNull(state.startScriptCaptureTab("rows"))
            rule.waitUntil(RECORD_WAIT_MS) { state.tab(tabId)?.logData?.size == 2 }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            // The manifest names the video while recording, and the script has written it.
            rule.waitUntil(RECORD_WAIT_MS) {
                val name = StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording))?.videoFileName
                name != null && File(recording.parentFile, name).length() > 0
            }

            val result = save(state, tabId, StreamSnapshotChoice(SnapshotRangeChoice.ALL))

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(STOP_WAIT_MS) { state.manualCaptureTabId == null }
            return result.file to result
        } finally {
            state.close()
        }
    }

    private fun waitForManifest(file: File, condition: (StreamCaptureManifest) -> Boolean): StreamCaptureManifest {
        rule.waitUntil(RECORD_WAIT_MS) { StreamCaptureManifest.read(file)?.let(condition) == true }
        return requireNotNull(StreamCaptureManifest.read(file))
    }

    private fun writeVideoScripts(directory: File, waitForStop: Boolean) {
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        val copy = "cp sample.mkv \"${'$'}{1#--output=}\"\n"
        File(directory, "video.sh").writeText(if (waitForStop) "IFS= read -r stop\n$copy" else "${copy}IFS= read -r stop\n")
    }

    /** Saves [choice] from the live or stopped tab and returns the finished export. */
    private fun save(state: AppState, tabId: String, choice: StreamSnapshotChoice): CaptureExportResult {
        state.saveStreamCaptureSnapshot(tabId, choice, openAfter = false)
        rule.waitUntil(SAVE_WAIT_MS) { !state.captureExportBusy && (state.captureExportResult != null || state.captureExportError != null) }
        assertNull(state.captureExportError)
        val result = requireNotNull(state.captureExportResult)
        assertTrue(result.file.isFile, "the archive exists: ${result.file}")
        return result
    }

    private fun openAndWait(state: AppState, zip: File): LogTab {
        val openedId = state.openCaptureFile(zip)
        rule.waitUntil(OPEN_WAIT_MS) { state.tab(openedId)?.let { it.contentState == TabContentState.LOADED && it.logData.isNotEmpty() } == true }
        return requireNotNull(state.tab(openedId))
    }

    private fun zipFolder(directory: File) = File(directory, "zips")

    private fun appFor(directory: File, player: VideoPlayerController? = null) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
        archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
        videoControllerFactory = { path -> player ?: com.indagium.video.defaultVideoPlayerController(path) },
    ).apply {
        updateSettings {
            it.copy(
                captureSessionsDir = directory.absolutePath,
                captureZipDir = zipFolder(directory).absolutePath,
                captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0),
            )
        }
    }
}

/** A player that reports whatever position a test sets and decodes nothing. */
private class PositionedVideoController : VideoPlayerController {
    override val currentFrame: ImageBitmap? = null
    override var positionMs: Long = 0L
    override val durationMs: Long = 6_000L
    override val isPlaying: Boolean = false
    override val volume: Float = 1f
    override val isMuted: Boolean = false
    override val error: String? = null

    override fun play() = Unit

    override fun pause() = Unit

    override fun seek(ms: Long) {
        positionMs = ms
    }

    override fun setRate(rate: Float) = Unit

    override fun setVolume(volume: Float) = Unit

    override fun setMuted(muted: Boolean) = Unit

    override fun grabCurrentFrame(): ByteArray? = null

    override fun grabFrameAt(ms: Long): ByteArray? = null

    override fun close() = Unit
}
