package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.indagium.capture.CaptureLogSource
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.LiveRecordingPreviewState
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamCaptureManifest
import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.TabContentState
import com.indagium.model.VideoSource
import com.indagium.utils.AppLogger
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val COMPLETE_FILE_VIDEO_WAIT_MS = 5_000L

@OptIn(ExperimentalTestApi::class)
class ScriptVideoCaptureTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun savesVideoOptionsAndRemembersParametersAcrossSourcesAndRestarts() {
        val autosave = files.newFile("workspace.cache")
        val script = files.newFile("video.sh")
        val state = AppState(autosaveFile = autosave, autoExportNotes = false)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "My logs", CaptureScript(script.path), "plain-text"))
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            state.openHomeTab()
            val launcher = requireNotNull(state.activeTab()).id
            rule.setContent { HomeCaptureSection(state, launcher, {}, pollDevices = false, retainedSessions = emptyList()) }

            rule.onNodeWithTag("capture-video-dropdown").assertTextEquals("No video")
            click("capture-video-add")
            enter("capture-video-name", "Camera")
            enter("capture-video-command-path", script.absolutePath)
            click("capture-video-format")
            click("capture-video-format-option-0")
            enter("capture-video-stop-input", "finish")
            click("capture-video-config-add-parameter")
            enter("capture-video-config-parameter-0", "camera")
            click("capture-video-config-parameter-0-required")
            click("capture-video-save")

            rule.onNodeWithTag("capture-video-dropdown").assertTextEquals("Camera")
            rule.onNodeWithTag("capture-start").assertIsNotEnabled()
            enter("capture-video-parameter-camera", "front camera")
            rule.onNodeWithTag("capture-start").assertIsEnabled()
            click("capture-source-dropdown")
            click("capture-source-logs")
            rule.onNodeWithTag("capture-video-parameter-camera").assertTextEquals("front camera")
            val id = requireNotNull(state.selectedScriptVideo()).id
            click("capture-video-dropdown")
            click("capture-video-option-none")
            rule.onNodeWithTag("capture-video-parameter-camera").assertDoesNotExist()
            click("capture-video-dropdown")
            click("capture-video-option-$id")
        } finally {
            state.close()
        }
        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            val configuration = requireNotNull(restored.selectedScriptVideo())
            assertEquals(CaptureVideoContainer.MP4, configuration.container)
            assertEquals("finish", configuration.stopInput)
            assertEquals(script.absolutePath, configuration.script.path)
            assertEquals(CaptureScriptParameter("camera", "front camera", required = true), configuration.parameters.single())
        } finally {
            restored.close()
        }
    }

    @Test
    fun theSessionLimitStopsVideoAndAnIdleCustomLogSource() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        val logs = File(directory, "logs.sh").apply { writeText("printf 'idle log source\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply {
            writeText(
                """
                cp sample.mkv "${'$'}{1#--output=}" || exit 7
                if IFS= read -r stop; then exit 8; fi
                """.trimIndent(),
            )
        }
        val state = appForRecording(directory)
        try {
            state.updateSettings { it.copy(captureSettings = it.captureSettings.copy(sessionLimitBytes = fixture.size.toLong())) }
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Custom logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path), stopInput = ""))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            val recording = File(assertIs<VideoSource.LocalFile>(tab.attachedVideo?.source).path)
            assertContentEquals(fixture, recording.readBytes())
            assertEquals("idle log source", tab.logData.single().msg)
            assertTrue(tab.streamCaptureStatus.orEmpty().contains("Capture reached the session storage limit."))
        } finally {
            state.close()
        }
    }

    @Test
    fun dltStaysLiveWhileTheVideoScriptRunsAndStopAttachesItsFinalizedVideo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder("recording folder")
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        val script = File(directory, "capture video.sh").apply {
            writeText(
                """
                [ "$1" = '--camera=front camera' ] || exit 7
                [ "${'$'}{2#--output=}" != "$2" ] || exit 8
                printf 'started\n' > video-started
                printf 'video progress on stdout\n'
                IFS= read -r stop
                [ "${'$'}stop" = 'finish' ] || exit 9
                cp sample.mkv "${'$'}{2#--output=}"
                """.trimIndent(),
            )
        }
        val state = appForRecording(directory)
        try {
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration(
                "camera", "Front camera", CaptureScript(script.path),
                listOf(CaptureScriptParameter("camera", "front camera", required = true)), stopInput = "finish",
            ))
            val address = InetAddress.getByName("127.0.0.1")
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    rule.waitUntil(5_000) { File(directory, "video-started").isFile }
                    peer.getOutputStream().write(dltTestFrame("Live DLT row"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(5_000) { state.tab(tabId)?.logData?.singleOrNull()?.msg == "Live DLT row" }
                    assertNull(state.tab(tabId)?.attachedVideo)
                    state.openHomeTab()
                    state.stopStreamCaptureTab(tabId)
                    rule.waitUntil(8_000) { state.manualCaptureTabId == null }
                    val tab = requireNotNull(state.tab(tabId))
                    val video = File(assertIs<VideoSource.LocalFile>(tab.attachedVideo?.source).path)
                    assertEquals(File(requireNotNull(tab.sourcePath)).parentFile, video.parentFile)
                    assertEquals("mkv", video.extension)
                    assertContentEquals(fixture, video.readBytes())
                    assertEquals("Live DLT row", tab.logData.single().msg)
                    assertTrue(tab.streamCaptureStatus.orEmpty().contains("Video saved"))
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aRunningVideoScriptShowsALiveTileUntilStopAttachesTheFinishedVideo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply {
            writeText("IFS= read -r stop\nsleep 3\ncp sample.mkv \"${'$'}{1#--output=}\"\n")
        }
        val state = appForRecording(directory)
        try {
            state.videoPanelVisible = false
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.setContent {
                val tab = state.tab(tabId)
                if (tab != null && state.liveStreamVideo(tabId) != null && tab.attachedVideo == null) VideoTileBody(state, tab)
            }
            rule.waitUntil(5_000) { state.liveStreamVideo(tabId) != null }
            val live = requireNotNull(state.liveStreamVideo(tabId))
            assertEquals(CaptureVideoContainer.MKV, live.container)
            assertTrue(live.file.name.endsWith("-video.mkv"))
            assertTrue(!live.finishing)
            assertTrue(state.hasVideoTileContent(requireNotNull(state.tab(tabId))), "the Video tile has content while recording")
            rule.waitUntil(5_000) { state.videoPanelVisible }
            rule.onNodeWithTag("stream-live-video-card").assertExists()

            state.stopStreamCaptureTab(tabId)
            // Stop is finalizing the video (the script sleeps): the tile stays, and nothing is attached yet.
            rule.waitUntil(5_000) { state.liveStreamVideo(tabId)?.finishing == true }
            assertNull(state.tab(tabId)?.attachedVideo)
            assertTrue(state.hasVideoTileContent(requireNotNull(state.tab(tabId))))
            rule.onNodeWithTag("stream-live-video-status").assertTextEquals("Finalizing video…")

            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            assertNull(state.liveStreamVideo(tabId), "the entry goes once the finished video is attached")
            assertContentEquals(fixture, File(assertIs<VideoSource.LocalFile>(tab.attachedVideo?.source).path).readBytes())
            assertTrue(state.hasVideoTileContent(tab))
        } finally {
            state.close()
        }
    }

    @Test
    fun aVideoScriptThatExitsBeforeStopIsReportedOnTheTileAndLoggedOnceWhileTheCaptureKeepsRunning() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("echo 'camera not found' >&2\nexit 3\n") }
        val diagnostics = File(directory, "diagnostics.log")
        val state = appForRecording(directory)
        try {
            AppLogger.configure(enabled = true, path = diagnostics.path)
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.liveStreamVideo(tabId)?.problem != null }
            val live = requireNotNull(state.liveStreamVideo(tabId))
            assertEquals("Video script exited with code 3. camera not found", live.problem)
            assertEquals(LiveVideoProblemKind.EXITED, live.problemKind)
            assertEquals(tabId, state.manualCaptureTabId, "the log capture keeps running")
            // The monitor looks again every half second: the message is logged once, not on every look.
            Thread.sleep(1_600)
            assertEquals(1, logLines(diagnostics, "Video script exited with code 3"))

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
            assertEquals(2, logLines(diagnostics, "Video script exited with code 3"), "Stop logs the failed result too")
            assertNull(state.liveStreamVideo(tabId))
            assertNull(state.tab(tabId)?.attachedVideo)
        } finally {
            AppLogger.configure(enabled = false, path = null)
            state.close()
        }
    }

    @Test
    fun aVideoScriptThatEndsWithoutAFileBeforeStopSaysSo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("exit 0\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.liveStreamVideo(tabId)?.problem != null }
            assertEquals("Video script ended before Stop.", requireNotNull(state.liveStreamVideo(tabId)).problem)
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    @Test
    fun aVideoScriptThatFinishesItsVideoBeforeStopEndsTheLivePreview() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("cp sample.mkv \"${'$'}{1#--output=}\"\nexit 0\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.liveStreamVideo(tabId)?.problem != null }
            val live = requireNotNull(state.liveStreamVideo(tabId))
            // A clean exit with a video is still the end of the live picture: the tile says so instead of Live.
            assertEquals("Video script ended before Stop. The video so far is kept.", live.problem)
            assertEquals(LiveVideoProblemKind.EXITED, live.problemKind)
            assertEquals("Video script stopped", streamLiveVideoStatus(LiveRecordingPreviewState.Live, live.finishing, live.problemKind))
            // The exit is still the status when the rest of the picture cannot be read.
            assertEquals("Video script stopped", streamLiveVideoStatus(LiveRecordingPreviewState.Failed("bad"), live.finishing, live.problemKind))
            // The shared picture reads what the file holds and ends; the AI never gets its last frame as the screen now.
            val lease = requireNotNull(state.acquireLivePreview(tabId))
            try {
                rule.waitUntil(8_000) { lease.preview.state.value == LiveRecordingPreviewState.Ended }
            } finally {
                lease.release()
            }
            // The Video tile shown again later starts a new decoder: it too reads the rest and ends, never waiting for more.
            val reopened = state.acquireLivePreview(tabId, live.file)
            try {
                rule.waitUntil(8_000) { reopened.preview.state.value == LiveRecordingPreviewState.Ended }
            } finally {
                reopened.release()
            }
            val read = assertFailsWith<IllegalStateException> { state.streamTabControl.readRawScreen(tabId) }
            assertEquals(STREAM_VIDEO_ENDED_MESSAGE, read.message)
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    @Test
    fun aVideoOnlyDltCaptureKeepsItsRecordingSoItCanBeSavedAndReopened() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        val script = File(directory, "video.sh").apply { writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path)))
            val address = InetAddress.getByName("127.0.0.1")
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use {
                    rule.waitUntil(5_000) { state.liveStreamVideo(tabId) != null }
                    // No DLT frame ever arrives: the video is the only evidence.
                    state.stopStreamCaptureTab(tabId)
                    rule.waitUntil(10_000) { state.manualCaptureTabId == null }
                }
                val tab = requireNotNull(state.tab(tabId))
                val recording = File(requireNotNull(tab.sourcePath) { "the tab keeps the kept recording's path" })
                assertTrue(recording.isFile)
                assertEquals(0L, recording.length())
                assertNotNull(tab.attachedVideo)

                state.saveStreamCaptureZip(tabId)
                rule.waitUntil(20_000) { !state.captureExportBusy && (state.captureExportResult != null || state.captureExportError != null) }
                assertNull(state.captureExportError)
                val zip = requireNotNull(state.captureExportResult).file
                val openedId = state.openCaptureFile(zip)
                rule.waitUntil(20_000) { state.tab(openedId)?.contentState == TabContentState.LOADED || state.openError != null }
                val opened = requireNotNull(state.tab(openedId)) { "the archive with an empty DLT log opens: ${state.openError}" }
                assertTrue(opened.logData.isEmpty())
                assertNotNull(opened.attachedVideo)
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aRunningVideoScriptThatWritesNothingGetsAHintThatClearsWhenTheFileGrows() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply {
            writeText("sleep 4\nprintf 'x' > \"${'$'}{1#--output=}\"\nIFS= read -r stop\n")
        }
        val diagnostics = File(directory, "diagnostics.log")
        val state = appForRecording(directory)
        try {
            state.videoNoOutputHintMs = 1_000
            AppLogger.configure(enabled = true, path = diagnostics.path)
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path), stopInput = "stop"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.liveStreamVideo(tabId)?.problemKind == LiveVideoProblemKind.NO_OUTPUT }
            val problem = requireNotNull(state.liveStreamVideo(tabId)?.problem)
            assertTrue(problem.startsWith("No video yet: the video script has written nothing for 1 s."), problem)
            assertTrue(problem.endsWith("Run it in a terminal with the same parameters to see why."), problem)
            assertEquals(1, logLines(diagnostics, "No video yet"))
            rule.waitUntil(10_000) { state.liveStreamVideo(tabId)?.problem == null }
            assertEquals(1, logLines(diagnostics, "No video yet"), "logged once, and clearing logs nothing")

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
        } finally {
            AppLogger.configure(enabled = false, path = null)
            state.close()
        }
    }

    @Test
    fun anMp4VideoScriptShowsTheMkvHintInsteadOfALivePicture() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(
                ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path), container = CaptureVideoContainer.MP4),
            )
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.setContent {
                val tab = state.tab(tabId)
                if (tab != null && state.liveStreamVideo(tabId) != null) VideoTileBody(state, tab)
            }
            rule.waitUntil(5_000) { state.liveStreamVideo(tabId) != null }
            assertEquals(CaptureVideoContainer.MP4, requireNotNull(state.liveStreamVideo(tabId)).container)
            rule.onNodeWithTag("stream-live-video-hint").assertTextEquals(STREAM_LIVE_VIDEO_MP4_HINT)
            rule.onNodeWithTag("stream-live-video-status").assertDoesNotExist()
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
            assertNull(state.liveStreamVideo(tabId))
        } finally {
            state.close()
        }
    }

    @Test
    fun quittingDuringACaptureKeepsItsVideoLinkForTheNextStart() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        val logs = File(directory, "logs.sh").apply { writeText("printf 'row before quit\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply {
            writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n")
        }
        val autosave = File(directory, "workspace.cache")
        val state = AppState(autosaveFile = autosave, autoExportNotes = false).apply {
            updateSettings {
                it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0))
            }
        }
        val tabId: String
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Untimed logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
            // The window's close request, in order.
            state.finishStreamCaptureForQuit()
            state.autosaveNow()
            state.close()
            val tab = requireNotNull(state.tab(tabId))
            assertNull(state.manualCaptureTabId)
            assertTrue(!tab.tailing)
            assertTrue(tab.attachedVideo?.usesScriptLogReceiptTiming == true)
        } finally {
            state.close()
        }
        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            restored.startPendingRestoredTabLoads()
            rule.waitUntil(5_000) { restored.tab(tabId)?.logData?.size == 1 }
            val tab = requireNotNull(restored.tab(tabId))
            assertContentEquals(fixture, File(assertIs<VideoSource.LocalFile>(tab.attachedVideo?.source).path).readBytes())
            assertTrue(tab.scriptLogReceiptTiming != null)
            assertTrue(restored.logIdToVideoMs(tab, tab.logData.single().id) != null)
        } finally {
            restored.close()
        }
    }

    @Test
    fun quittingDuringACompleteFileCaptureRestoresTheVideoLinkAfterLoadingItsRows() {
        assumeTrue(File("/bin/sh").canExecute())
        val message = "row before quit"
        val metadata = """[{"metadata":{"identity":"Event","system_time":1700000000000000000},"Summary":{"Note":"$message"}}]"""
        val inputs = mapOf(
            "automotive-dlt" to (dltStorageHeader() + dltTestFrame(message)),
            "metadata-json" to metadata.toByteArray(),
        )
        for ((profile, data) in inputs) assertQuitRestoresCompleteFileVideoLink(profile, data)
    }

    private fun assertQuitRestoresCompleteFileVideoLink(profile: String, logBytes: ByteArray) {
        val directory = files.newFolder()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        File(directory, "capture-input").writeBytes(logBytes)
        val logs = File(directory, "logs.sh").apply { writeText("cat capture-input\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n") }
        val autosave = File(directory, "workspace.cache")
        val state = AppState(autosaveFile = autosave, autoExportNotes = false).apply {
            updateSettings {
                it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0))
            }
        }
        val tabId: String
        val expectedVideoMs: Long
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Complete file", CaptureScript(logs.path), profile))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(COMPLETE_FILE_VIDEO_WAIT_MS) {
                state.tab(tabId)?.sourcePath?.let { File(it).length() == logBytes.size.toLong() } == true
            }
            state.finishStreamCaptureForQuit()
            state.autosaveNow()
            val tab = requireNotNull(state.tab(tabId))
            assertTrue(tab.logData.isEmpty(), profile)
            assertNull(assertNotNull(tab.attachedVideo).anchor, profile)
            val recording = File(assertNotNull(tab.sourcePath))
            val manifest = assertNotNull(StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording)))
            expectedVideoMs = assertNotNull(manifest.firstLogOutputEpochMs) - assertNotNull(manifest.videoStartEpochMs)
        } finally {
            state.close()
        }
        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            restored.startPendingRestoredTabLoads()
            rule.waitUntil(COMPLETE_FILE_VIDEO_WAIT_MS) { restored.tab(tabId)?.attachedVideo?.anchor != null }
            val tab = requireNotNull(restored.tab(tabId))
            val row = tab.logData.single()
            val attachment = assertNotNull(tab.attachedVideo)
            assertContentEquals(fixture, File(assertIs<VideoSource.LocalFile>(attachment.source).path).readBytes())
            assertEquals(row.id, attachment.anchor?.logId, profile)
            assertEquals(expectedVideoMs, attachment.anchor?.videoMs, profile)
            assertNotNull(restored.logIdToVideoMs(tab, row.id), profile)
        } finally {
            restored.close()
        }
    }

    @Test
    fun anUntimedScriptLogFollowsTheVideoByReceiptTimeAndKeepsItAfterRestart() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        val logs = File(directory, "logs.sh").apply {
            writeText("printf 'first untimed row\\n'\nsleep 1\nprintf 'second untimed row\\n'\nexec sleep 30\n")
        }
        val video = File(directory, "video.sh").apply {
            writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n")
        }
        val autosave = File(directory, "workspace.cache")
        val state = AppState(autosaveFile = autosave, autoExportNotes = false).apply {
            updateSettings {
                it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0))
            }
        }
        val tabId: String
        val firstToSecondMs: Long
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Untimed logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 2 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            assertTrue(tab.attachedVideo?.usesScriptLogReceiptTiming == true)
            assertTrue(tab.logData.all { it.parsedTime == null }, "The fixture must have no parsed timestamps")
            val (first, second) = tab.logData.map { it.id }
            val firstMs = requireNotNull(state.logIdToVideoMs(tab, first))
            firstToSecondMs = requireNotNull(state.logIdToVideoMs(tab, second)) - firstMs
            assertTrue(firstMs >= 0, "The first row arrived after the video started: $firstMs")
            assertTrue(firstToSecondMs in 800L..5_000L, "The rows arrived about a second apart: $firstToSecondMs")
            assertEquals(second, state.followTargetVisibleLogId(tab.id, firstMs + firstToSecondMs))
            assertTrue(File("${tab.sourcePath}.line-timing").isFile)
            state.autosaveNow()
        } finally {
            state.close()
        }
        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            restored.startPendingRestoredTabLoads()
            rule.waitUntil(5_000) { restored.tab(tabId)?.logData?.size == 2 }
            val tab = requireNotNull(restored.tab(tabId))
            assertTrue(tab.scriptLogReceiptTiming != null)
            val (first, second) = tab.logData.map { it.id }
            val restoredMs = requireNotNull(restored.logIdToVideoMs(tab, second)) - requireNotNull(restored.logIdToVideoMs(tab, first))
            assertEquals(firstToSecondMs, restoredMs)
        } finally {
            restored.close()
        }
    }

    @Test
    fun aFailedVideoScriptLeavesTheCustomLogCaptureRunning() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'custom log row\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply {
            writeText("printf 'Camera unavailable\n' >&2\ntouch video-exited\nexit 7\n")
        }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Custom logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) {
                File(directory, "video-exited").isFile && state.tab(tabId)?.logData?.singleOrNull()?.msg == "custom log row"
            }
            assertTrue(requireNotNull(state.tab(tabId)).tailing)
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            assertNull(tab.attachedVideo)
            assertEquals("custom log row\n", File(requireNotNull(tab.sourcePath)).readText())
            assertTrue(tab.streamCaptureStatus.orEmpty().contains("Video script exited with code 7. Camera unavailable"))
        } finally {
            state.close()
        }
    }

    private fun appForRecording(directory: File) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
    ).apply {
        updateSettings { it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0)) }
    }

    private fun logLines(file: File, text: String) = if (file.isFile) file.readLines().count { it.contains(text) } else 0

    private fun click(tag: String) = rule.onNodeWithTag(tag).performClick()

    private fun enter(tag: String, value: String) = rule.onNodeWithTag(tag).performTextReplacement(value)
}
