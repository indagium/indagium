@file:Suppress("MagicNumber")

package com.indagium.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.indagium.capture.CaptureLogSource
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.dltTestFrame
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ScriptControlCaptureTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    private val describeJson = """{"screen":[1280,720],"keys":["HOME","BACK","ENTER"],"actions":["tap","swipe","key","text"]}"""

    /** A control script that logs each run's argv (joined by '|') to `argv.log` beside it and answers describe. */
    private fun controlScript(directory: File, describe: String = describeJson, body: String = ""): File {
        File(directory, "describe.json").writeText(describe)
        return File(directory, "control.sh").apply {
            writeText(
                "d=\$(dirname \"\$0\")\n" +
                    "line=''\nfor a in \"\$@\"; do line=\"\$line|\$a\"; done\n" +
                    "printf '%s\\n' \"\$line\" >> \"\$d/argv.log\"\n" +
                    "case \"\$*\" in *--action=describe*) cat \"\$d/describe.json\"; exit 0;; esac\n" +
                    body,
            )
        }
    }

    private fun argvLog(directory: File): List<String> = File(directory, "argv.log").takeIf(File::isFile)?.readLines().orEmpty()

    @Test
    fun savesControlOptionsAndRemembersParametersAcrossSourcesAndRestarts() {
        val autosave = files.newFile("workspace.cache")
        val script = files.newFile("control.sh")
        val state = AppState(autosaveFile = autosave, autoExportNotes = false)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "My logs", CaptureScript(script.path), "plain-text"))
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            state.openHomeTab()
            val launcher = requireNotNull(state.activeTab()).id
            rule.setContent { HomeCaptureSection(state, launcher, {}, pollDevices = false, retainedSessions = emptyList()) }

            rule.onNodeWithTag("capture-control-dropdown").assertTextEquals("No control")
            click("capture-control-add")
            enter("capture-control-name", "HMI")
            enter("capture-control-command-path", script.absolutePath)
            enter("capture-control-timeout", "30")
            click("capture-control-config-add-parameter")
            enter("capture-control-config-parameter-0", "panel")
            click("capture-control-config-parameter-0-required")
            click("capture-control-save")

            rule.onNodeWithTag("capture-control-dropdown").assertTextEquals("HMI")
            rule.onNodeWithTag("capture-start").assertIsNotEnabled()
            enter("capture-control-parameter-panel", "left")
            rule.onNodeWithTag("capture-start").assertIsEnabled()
            click("capture-source-dropdown")
            click("capture-source-logs")
            rule.onNodeWithTag("capture-control-parameter-panel").assertTextEquals("left")
            val id = requireNotNull(state.selectedScriptControl()).id
            click("capture-control-dropdown")
            click("capture-control-option-none")
            rule.onNodeWithTag("capture-control-parameter-panel").assertDoesNotExist()
            click("capture-control-dropdown")
            click("capture-control-option-$id")
        } finally {
            state.close()
        }
        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            val configuration = requireNotNull(restored.selectedScriptControl())
            assertEquals("HMI", configuration.name)
            assertEquals(30, configuration.timeoutSeconds)
            assertEquals(script.absolutePath, configuration.script.path)
            assertEquals(CaptureScriptParameter("panel", "left", required = true), configuration.parameters.single())
        } finally {
            restored.close()
        }
    }

    @Test
    fun theDialogRefusesReservedParameterNamesAndTestRunsDescribe() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = controlScript(directory)
        val state = AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false)
        try {
            state.selectBuiltInCapture(CaptureLogSource.DLT)
            state.openHomeTab()
            val launcher = requireNotNull(state.activeTab()).id
            rule.setContent { HomeCaptureSection(state, launcher, {}, pollDevices = false, retainedSessions = emptyList()) }
            click("capture-control-add")
            enter("capture-control-name", "HMI")
            enter("capture-control-command-path", script.absolutePath)
            click("capture-control-config-add-parameter")
            enter("capture-control-config-parameter-0", "key")
            rule.onNodeWithTag("capture-control-save").assertIsNotEnabled()
            rule.onNodeWithTag("capture-control-test").assertIsNotEnabled()
            enter("capture-control-config-parameter-0", "panel")
            rule.onNodeWithTag("capture-control-save").assertIsEnabled()
            click("capture-control-test")
            rule.waitUntil(10_000) { rule.onAllNodesWithTagCount("capture-control-test-result") > 0 }
            rule.onNodeWithTag("capture-control-test-result")
                .assertTextEquals("Works: screen 1280×720 · actions: tap, swipe, key, text · keys: HOME, BACK, ENTER")
            assertEquals("|--action=describe", argvLog(directory).first())
        } finally {
            state.close()
        }
    }

    @Test
    fun aDltCaptureDescribesItsControlSendsMappedTapsFromTheTileAndStopsSendingAtStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = controlScript(directory)
        val state = appForRecording(directory)
        try {
            state.saveScriptControlConfiguration(
                ScriptControlConfiguration("hmi", "HMI", CaptureScript(script.path), listOf(CaptureScriptParameter("panel", "left"))),
            )
            val address = InetAddress.getByName("127.0.0.1")
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    rule.waitUntil(5_000) { state.liveStreamControl(tabId)?.capabilities != null }
                    val capabilities = requireNotNull(state.liveStreamControl(tabId)?.capabilities)
                    assertEquals(1280 to 720, capabilities.screenWidth to capabilities.screenHeight)
                    assertEquals(listOf("HOME", "BACK", "ENTER"), capabilities.keys)
                    assertTrue(state.hasVideoTileContent(requireNotNull(state.tab(tabId))), "the Video tile has content for a control")
                    assertEquals(listOf("|--panel=left|--action=describe"), argvLog(directory))

                    rule.setContent {
                        val live = state.liveStreamControl(tabId)
                        if (live != null) {
                            Box(Modifier.size(400.dp)) {
                                StreamControlPicture(ImageBitmap(160, 90), live.capabilities, state.streamControlActions(tabId))
                            }
                        }
                    }
                    val density = rule.density.density
                    rule.onNodeWithTag("stream-control-picture").performTouchInput { click(Offset(100f * density, 143.75f * density)) }
                    rule.waitUntil(5_000) { argvLog(directory).size == 2 }
                    assertEquals("|--panel=left|--action=tap|--x=320|--y=180", argvLog(directory)[1])

                    assertTrue(state.streamControlKey(tabId, "HOME"))
                    assertFalse(state.streamControlKey(tabId, "POWER"), "an undeclared key is refused")
                    assertTrue(requireNotNull(state.liveStreamControl(tabId)?.lastError).contains("POWER"))
                    rule.waitUntil(5_000) { argvLog(directory).size == 3 }
                    assertEquals("|--panel=left|--action=key|--key=HOME", argvLog(directory)[2])
                    rule.waitUntil(5_000) { state.liveStreamControl(tabId)?.busy == false }

                    peer.getOutputStream().write(dltTestFrame("Row before stop"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
                    state.stopStreamCaptureTab(tabId)
                    assertNull(state.liveStreamControl(tabId), "Stop removes the control at once")
                    assertFalse(state.streamControlTap(tabId, 1, 1))
                    rule.waitUntil(8_000) { state.manualCaptureTabId == null }
                    assertFalse(state.streamControlTap(tabId, 1, 1))
                    assertEquals(3, argvLog(directory).size, "nothing is sent after Stop")
                    assertFalse(state.hasVideoTileContent(requireNotNull(state.tab(tabId))))
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aControlThatCannotDescribeItselfLeavesTheCaptureRunningAndSaysSo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = controlScript(directory, describe = "not json at all")
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(script.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.liveStreamControl(tabId)?.describing == false }
            val control = requireNotNull(state.liveStreamControl(tabId))
            assertNull(control.capabilities)
            // A parse message may quote the script's output: it is kept with what the script wrote, out of Indagium's message.
            assertEquals("The control script's describe output cannot be used.", control.error)
            assertTrue(requireNotNull(control.errorOutput).contains("not valid JSON"))
            assertTrue(requireNotNull(control.shownError).contains("not valid JSON"))
            rule.waitUntil(5_000) { state.tab(tabId)?.streamCaptureStatus.orEmpty().contains("Control script: ") }
            assertTrue(requireNotNull(state.tab(tabId)).tailing)
            assertFalse(state.streamControlTap(tabId, 1, 1))
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            assertNull(state.liveStreamControl(tabId))
        } finally {
            state.close()
        }
    }

    @Test
    fun aVideoWhoseScriptExitedIsNoLiveScreenAndATapUsesTheControlScreen() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        val script = controlScript(directory)
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("cp sample.mkv \"${'$'}{1#--output=}\"\nexit 0\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(script.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.liveStreamVideo(tabId)?.problemKind == LiveVideoProblemKind.EXITED }
            rule.waitUntil(5_000) { state.liveStreamControl(tabId)?.capabilities != null }

            // The exited video's last frame is not the screen now: nothing advertises it, and a tap maps through the control's 1280×720.
            assertNull(state.streamTabControl.liveVideoFile(tabId))
            assertFalse(state.streamTabControl.hasLiveScreen(tabId))
            assertNull(state.streamTabControl.screenSourceName(tabId, state.liveStreamControl(tabId)?.capabilities))
            assertEquals(640 to 360, state.streamTabControl.tap(tabId, 640, 360))
            assertTrue(argvLog(directory).last().contains("--action=tap"))
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    @Test
    fun aScreenReadOrATapFromAVideoThatEndsMeanwhileIsNeverTakenAsTheScreenNow() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        val script = controlScript(directory)
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        // The video script keeps running (its picture is live) until the test ends it.
        val video = File(directory, "video.sh").apply {
            writeText("echo \$\$ > video.pid\ncp sample.mkv \"${'$'}{1#--output=}\"\nexec sleep 30\n")
        }
        val state = appForRecording(directory)

        // Ends the video script and waits for its process only: the health poll (every half second) has not looked again yet.
        fun endTheVideo(@Suppress("UNUSED_PARAMETER") tabId: String) {
            ProcessHandle.of(File(directory, "video.pid").readText().trim().toLong()).ifPresent {
                it.destroy()
                it.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(script.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.streamTabControl.liveVideoFile(tabId) != null && File(directory, "video.pid").isFile }
            rule.waitUntil(5_000) { state.liveStreamControl(tabId)?.capabilities != null }
            val control = state.streamTabControl

            // A 640×360 frame of the live picture, then a tap in its pixels while the video still runs: mapped to the 1280×720 screen.
            val frame = java.io.ByteArrayOutputStream().also {
                javax.imageio.ImageIO.write(java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it)
            }.toByteArray()
            control.liveFrameReader = { _, _ -> frame }
            assertEquals(STREAM_FRAME_SOURCE_VIDEO, control.readScreen(tabId).raw.source)
            assertEquals(641 to 361, control.tap(tabId, 320, 180), "a pixel of the 640×360 frame is the middle of its 2×2 on screen")
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            assertTrue(state.streamVideoMayStillChange(recording), "a live snapshot holds the running video's last frame on screen")

            // The video ends while a read waits for its frame: the frame it got is the screen as it was, never the screen now.
            control.liveFrameReader = { id, _ -> frame.also { endTheVideo(id) } }
            val read = kotlin.test.assertFailsWith<IllegalStateException> { control.readRawScreen(tabId) }
            assertEquals(STREAM_VIDEO_ENDED_MESSAGE, read.message)
            control.liveFrameReader = null
            // The log goes on, the video ended: once the capture's monitor has looked that nothing writes the file any more (until
            // then it may still be written), a snapshot cuts it as final.
            rule.waitUntil(5_000) { !state.streamVideoMayStillChange(recording) }
            // A touch on the Video tile's frozen frame aims at what is gone: refused, the control script never runs it.
            assertFalse(state.streamControlTap(tabId, 5, 5))
            assertEquals(STREAM_VIDEO_ENDED_MESSAGE, state.liveStreamControl(tabId)?.lastError)

            // The coordinates of the frame shown before are refused once, saying what they are from now on; then they are the
            // control script's own 1280×720.
            val tap = kotlin.test.assertFailsWith<IllegalStateException> { control.tap(tabId, 320, 180) }
            assertEquals(streamShownVideoEndedMessage(1280, 720), tap.message)
            assertEquals(320 to 180, control.tap(tabId, 320, 180))
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    private fun runningControlAction(directory: File, state: AppState): Pair<String, Long> {
        val script = controlScript(directory, body = "echo \$\$ > \"\$d/action.pid\"\nexec sleep 60\n")
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
        state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(script.path), timeoutSeconds = 60))
        val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
        rule.waitUntil(5_000) { state.liveStreamControl(tabId)?.capabilities != null }
        assertTrue(state.streamControlTap(tabId, 5, 5))
        rule.waitUntil(5_000) { File(directory, "action.pid").isFile && File(directory, "action.pid").length() > 0 }
        val pid = File(directory, "action.pid").readText().trim().toLong()
        assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
        return tabId to pid
    }

    private fun assertDeadSoon(pid: Long, message: String) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) Thread.sleep(50)
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), message)
    }

    @Test
    fun stopKillsARunningControlAction() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            val (tabId, pid) = runningControlAction(directory, state)
            state.stopStreamCaptureTab(tabId)
            assertDeadSoon(pid, "the running control action is killed at Stop")
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    @Test
    fun closingTheAppKillsARunningControlActionAndDropsTheControl() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            val (tabId, pid) = runningControlAction(directory, state)
            state.close()
            assertDeadSoon(pid, "the running control action is killed when the app closes")
            assertNull(state.liveStreamControl(tabId))
        } finally {
            state.close()
        }
    }

    @Test
    fun theVideoTileOfAControlOnlyCaptureShowsTheHintAndTheBarUntilStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            state.videoPanelVisible = false
            val (tabId, _) = runningControlAction(directory, state)
            rule.setContent { state.tab(tabId)?.let { VideoTileBody(state, it) } }
            rule.waitUntil(5_000) { state.videoPanelVisible }
            rule.onNodeWithTag("stream-control-hint").assertTextEquals(STREAM_CONTROL_NO_PICTURE_HINT)
            rule.onNodeWithTag("stream-control-key-HOME").assertExists()
            rule.onNodeWithTag("stream-control-text").assertExists()
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            rule.onNodeWithTag("stream-control-bar").assertDoesNotExist()
        } finally {
            state.close()
        }
    }

    private fun appForRecording(directory: File) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
    ).apply {
        updateSettings { it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0)) }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size

    private fun click(tag: String) = rule.onNodeWithTag(tag).performClick()

    private fun enter(tag: String, value: String) = rule.onNodeWithTag(tag).performTextReplacement(value)
}
