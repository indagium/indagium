@file:Suppress("MagicNumber")

package com.indagium.ui

import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlAction
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.dltTestFrame
import com.indagium.model.TestLaneTabRef
import com.indagium.testing.device.COMPLETE_FILE_LOG_REASON
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneCapabilityMissing
import com.indagium.testing.device.LogWaitResult
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.run.streamScriptFingerprints
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_MS = 20_000L
private val TEST_WAITS = StreamLaneWaits(readyMs = 15_000L, describeMs = 10_000L, dltFirstBytesMs = 1_000L)

private val LANE_REF = TestLaneTabRef("run-1", "lane-1")

// Phase 4a: a lane starts a real DLT or script capture through AppState, drives it through the shared tab control and ends it.
class StreamLaneSessionTest {
    @get:Rule val files = TemporaryFolder()

    private val describeAll = """{"screen":[1280,720],"keys":["HOME","BACK"],"actions":["tap","swipe","key","text","screenshot"]}"""
    private val describeTapOnly = """{"screen":[1280,720],"keys":[],"actions":["tap"]}"""

    /** A control script that logs argv (joined by '|') to argv.log, answers describe and copies a PNG for screenshot. */
    private fun controlScript(directory: File, describe: String): File {
        File(directory, "describe.json").writeText(describe)
        java.awt.image.BufferedImage(200, 100, java.awt.image.BufferedImage.TYPE_INT_RGB)
            .also { javax.imageio.ImageIO.write(it, "png", File(directory, "screen.png")) }
        return File(directory, "control.sh").apply {
            writeText(
                "d=\$(dirname \"\$0\")\n" +
                    "line=''\nfor a in \"\$@\"; do line=\"\$line|\$a\"; done\n" +
                    "printf '%s\\n' \"\$line\" >> \"\$d/argv.log\"\n" +
                    "case \"\$*\" in\n" +
                    "*--action=describe*) cat \"\$d/describe.json\"; exit 0;;\n" +
                    "*--action=screenshot*) for a in \"\$@\"; do case \"\$a\" in\n" +
                    "--output=*) cp \"\$d/screen.png\" \"\${a#--output=}\";;\n" +
                    "esac; done; exit 0;;\n" +
                    "esac\n",
            )
        }
    }

    private fun argvLog(directory: File) = File(directory, "argv.log").takeIf(File::isFile)?.readLines().orEmpty()

    private fun appForRecording(directory: File) = AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false).apply {
        updateSettings { it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0)) }
    }

    private fun scriptTarget(control: Boolean) = LaneTarget.Stream(
        kind = StreamTargetKind.SCRIPT,
        configurationId = "logs",
        name = "Bench",
        endpoint = null,
        videoConfigurationId = null,
        controlConfigurationId = if (control) "hmi" else null,
    )

    /** A script capture "logs" whose script prints a numbered row every 50 ms, and (optionally) a control script "hmi". */
    private fun configure(state: AppState, directory: File, describe: String?) {
        val logs = File(directory, "logs.sh").apply { writeText("i=0\nwhile true; do echo \"row \$i\"; i=\$((i+1)); sleep 0.05; done\n") }
        state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
        if (describe != null) {
            state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(controlScript(directory, describe).path)))
        }
    }

    private fun open(
        state: AppState,
        directory: File,
        target: LaneTarget.Stream,
        lane: TestLaneTabRef = LANE_REF,
        approved: Map<String, String>? = null,
    ): StreamLaneSession {
        val laneDir = File(directory, "lanes/${lane.laneId}").also { it.mkdirs() }
        val start = StreamLaneStart(lane, target, File(laneDir, "capture"), "Test lane — ${target.name}", approved)
        return runBlocking { withTimeout(WAIT_MS) { openStreamLane(state, start, laneDir, TEST_WAITS) } }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    // ── Opening ─────────────────────────────────────────────────────

    @Test
    fun aScriptLaneRecordsInItsLaneFolderAsAQuietTestLaneTab() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describeAll)
            state.openHomeTab()
            val before = state.activeTab()?.id
            val session = open(state, directory, scriptTarget(control = true))
            val tabId = assertNotNull(session.capture.tabId)

            val tab = assertNotNull(state.tab(tabId))
            assertEquals(LANE_REF, tab.testLane)
            assertEquals(before, state.activeTab()?.id, "a lane's capture tab does not take over the window")
            assertTrue(session.capture.sessionDirectory.canonicalPath.startsWith(File(directory, "lanes/lane-1/capture").canonicalPath))
            assertTrue(session.logFile.canonicalPath.startsWith(File(directory, "lanes/lane-1/capture").canonicalPath), session.logFile.path)
            assertTrue(state.streamLaneHoldsCapture)
            assertEquals("script:logs", session.scriptDeviceId)
            runBlocking { session.close() }
        } finally {
            state.close()
        }
    }

    @Test
    fun aLaneNeverRunsACaptureScriptThatWasEditedAfterItsRunStarted() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describeTapOnly)
            // What the run was approved with; a new name runs nothing new, so the lane still opens.
            val approved = streamScriptFingerprints(state.settings)
            val control = state.settings.scriptControlConfigurations.single()
            state.saveScriptControlConfiguration(control.copy(name = "HMI (renamed)"))
            runBlocking { open(state, directory, scriptTarget(control = true), approved = approved).close() }

            // The control script now runs another file: the lane refuses it by name, before any capture starts.
            val other = File(directory, "other-control.sh").apply { writeText("exit 0\n") }
            state.saveScriptControlConfiguration(control.copy(script = CaptureScript(other.path)))
            val refused = assertFailsWith<IllegalStateException> { open(state, directory, scriptTarget(control = true), approved = approved) }
            assertEquals(
                "The control script 'HMI' was changed after this run started, so the lane does not run it. " +
                    "Start the run again to use the changed script.",
                refused.message,
            )
            assertFalse(refused.message.orEmpty().contains(other.path))
            assertFalse(state.streamLaneHoldsCapture)

            // So does the log script itself.
            state.saveScriptControlConfiguration(control)
            val logs = state.settings.scriptCaptureConfigurations.single()
            state.saveScriptCaptureConfiguration(logs.copy(parameters = listOf(CaptureScriptParameter("mode", "verbose"))))
            val changedLogs = assertFailsWith<IllegalStateException> { open(state, directory, scriptTarget(control = true), approved = approved) }
            assertTrue(changedLogs.message.orEmpty().startsWith("The script capture 'Bench' was changed after this run started"), changedLogs.message)
        } finally {
            state.close()
        }
    }

    @Test
    fun theCapabilitiesAreWhatTheControlScriptDeclared() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describeAll)
            val full = open(state, directory, scriptTarget(control = true))
            assertEquals(
                setOf(LaneCapability.SCREEN, LaneCapability.TAP, LaneCapability.SWIPE, LaneCapability.KEYS, LaneCapability.TEXT, LaneCapability.LIVE_LOG),
                full.capabilities,
            )
            assertEquals(listOf("HOME", "BACK"), full.supportedKeys)
            runBlocking { full.close() }
            waitFor("the first lane to end") { !state.streamLaneHoldsCapture && state.manualCaptureTabId == null }

            state.saveScriptControlConfiguration(
                ScriptControlConfiguration("hmi", "HMI", CaptureScript(controlScript(File(directory, "tap").also { it.mkdirs() }, describeTapOnly).path)),
            )
            val tapOnly = open(state, directory, scriptTarget(control = true), TestLaneTabRef("run-1", "lane-2"))
            assertEquals(setOf(LaneCapability.TAP, LaneCapability.LIVE_LOG), tapOnly.capabilities)
            assertTrue(tapOnly.missingReason(LaneCapability.SCREEN).contains("no screen"), tapOnly.missingReason(LaneCapability.SCREEN))
            assertFailsWith<LaneCapabilityMissing> { runBlocking { tapOnly.pressKey("HOME") } }
            assertTrue(tapOnly.missingReason(LaneCapability.ADB_SHELL).contains("needs an Android device"))
            runBlocking { tapOnly.close() }
        } finally {
            state.close()
        }
    }

    @Test
    fun aTargetWithoutAControlScriptOffersOnlyTheLog() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describe = null)
            val session = open(state, directory, scriptTarget(control = false))
            assertEquals(setOf(LaneCapability.LIVE_LOG), session.capabilities)
            assertTrue(session.missingReason(LaneCapability.TAP).contains("no control script"), session.missingReason(LaneCapability.TAP))
            runBlocking { session.close() }
        } finally {
            state.close()
        }
    }

    @Test
    fun aLaneWhoseOnlyScreenIsTheLiveVideoLosesItWhenTheVideoScriptExits() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "sample.mkv").writeBytes(requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() })
        // The video script writes its file, then runs until the test tells it to end (before Stop: it exits on its own).
        val video = File(directory, "video.sh").apply {
            writeText(
                "d='${directory.path}'\nfor a in \"${'$'}@\"; do case \"${'$'}a\" in\n" +
                    "--output=*) cp \"${'$'}d/sample.mkv\" \"${'$'}{a#--output=}\";;\nesac; done\n" +
                    "while [ ! -f \"${'$'}d/end-video\" ]; do sleep 0.05; done\nexit 0\n",
            )
        }
        val state = appForRecording(directory)
        try {
            configure(state, directory, describe = null)
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val session = open(state, directory, scriptTarget(control = false).copy(videoConfigurationId = "camera"))
            assertTrue(LaneCapability.SCREEN in session.capabilities, "the running video is the lane's screen")

            File(directory, "end-video").writeText("")
            val tabId = assertNotNull(session.capture.tabId)
            waitFor("the video script to end") { state.liveStreamVideo(tabId)?.problemKind == LiveVideoProblemKind.EXITED }

            // Its last frame is the screen as it was then: the lane no longer offers a screen, and says why.
            assertFalse(LaneCapability.SCREEN in session.capabilities)
            assertEquals(STREAM_VIDEO_ENDED_MESSAGE, session.missingReason(LaneCapability.SCREEN))
            // What the next agent segment is told follows it: no screen, so no live-video screenshot guidance.
            val guidance = assertNotNull(session.streamGuidance)
            assertEquals(null, guidance.screenSource)
            assertFalse(LaneCapability.SCREEN in guidance.capabilities)
            runBlocking { session.close() }
        } finally {
            state.close()
        }
    }

    // ── Driving ─────────────────────────────────────────────────────

    @Test
    fun aTapReachesTheControlScriptThroughTheScreenMapping() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describeAll)
            val session = open(state, directory, scriptTarget(control = true))
            runBlocking {
                val screen = session.screenshot()
                assertEquals(200, screen.space.imageWidth)
                assertEquals("png", screen.evidenceExtension)
                // The automatic evidence read sees a different image, but the agent still uses the original pixels.
                val screenshotFile = File(directory, "screen.png")
                java.awt.image.BufferedImage(400, 200, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    .also { javax.imageio.ImageIO.write(it, "jpeg", screenshotFile) }
                val evidence = session.evidenceScreenshot()
                assertEquals("jpg", evidence.evidenceExtension)
                assertContentEquals(screenshotFile.readBytes(), evidence.evidenceBytes)
                assertEquals(400, evidence.space.imageWidth)
                assertEquals(200, session.screenSpace().imageWidth)
                // The image's (100, 50) is the screen's (643, 363), as for the AI tools on a manual capture.
                val result = session.tap(100, 50)
                assertEquals(listOf(643, 363), result.deviceCoordinates)
                session.close()
            }
            assertTrue(argvLog(directory).contains("|--action=tap|--x=643|--y=363"), argvLog(directory).toString())
        } finally {
            state.close()
        }
    }

    @Test
    fun aTapWorksAfterThePreviewStoppedBecauseNobodyLookedForAWhile() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describeTapOnly)
            val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\nexit 0\n") }
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val session = open(state, directory, scriptTarget(control = true).copy(videoConfigurationId = "camera"))
            val tabId = assertNotNull(session.capture.tabId)
            state.streamTabControl.liveFrameReader = { _, _ -> File(directory, "screen.png").readBytes() }
            val looking = assertNotNull(state.acquireLivePreview(tabId))
            try {
                runBlocking { session.screenshot() }
            } finally {
                looking.release()
            }
            assertTrue(looking.preview.awaitStopped(10_000L), "the last holder let go, as the AI's hold does when it expires")
            runBlocking {
                assertEquals(listOf(643, 363), session.tap(100, 50).deviceCoordinates)
                session.close()
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun evidenceFromANewPreviewCannotAuthorizeATapOnThePreviousFrame() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describeTapOnly)
            val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\nexit 0\n") }
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val session = open(state, directory, scriptTarget(control = true).copy(videoConfigurationId = "camera"))
            val tabId = assertNotNull(session.capture.tabId)
            state.streamTabControl.liveFrameReader = { _, _ -> File(directory, "screen.png").readBytes() }
            val first = assertNotNull(state.acquireLivePreview(tabId))
            try {
                runBlocking { session.screenshot() }
            } finally {
                first.release()
            }
            val replacement = assertNotNull(state.acquireLivePreview(tabId))
            try {
                runBlocking {
                    session.evidenceScreenshot()
                    val refusal = assertFailsWith<IllegalStateException> { session.tap(100, 50) }
                    assertTrue(refusal.message.orEmpty().contains("preview changed"))
                    assertFalse(argvLog(directory).any { "--action=tap" in it })
                    session.screenshot()
                    assertEquals(listOf(643, 363), session.tap(100, 50).deviceCoordinates)
                }
            } finally {
                replacement.release()
                runBlocking { session.close() }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun theLogMarkerGrowsAndAWaitFindsARowWrittenAfterIt() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describe = null)
            val session = open(state, directory, scriptTarget(control = false))
            runBlocking {
                val first = session.logMarker()
                waitFor("more log") { session.logFile.length() > first + 40 }
                val second = session.logMarker()
                assertTrue(second > first, "the marker follows the recording: $first -> $second")
                val found = session.waitForLog("^row [0-9]+$", null, second, 5_000L)
                assertIs<LogWaitResult.Matched>(found)
                session.close()
            }
        } finally {
            state.close()
        }
    }

    // ── Ending ──────────────────────────────────────────────────────

    @Test
    fun closeStopsTheCaptureAndLeavesTheLaneTabBehindAsAStoppedCapture() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describe = null)
            val session = open(state, directory, scriptTarget(control = false))
            val tabId = assertNotNull(session.capture.tabId)
            waitFor("the first row") { session.logFile.length() > 0L }
            runBlocking { session.close() }

            assertFalse(state.streamLaneHoldsCapture)
            assertNull(state.manualCaptureTabId)
            assertEquals(LANE_REF, assertNotNull(state.tab(tabId)).testLane)
            assertFalse(session.capture.lost.isCompleted, "a stop the lane asked for is not a loss")
            assertTrue(session.logFile.length() > 0L)
        } finally {
            state.close()
        }
    }

    @Test
    fun aCaptureStoppedByTheUserCompletesLostWithTheReason() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describe = null)
            val session = open(state, directory, scriptTarget(control = false))
            state.stopStreamCaptureTab(assertNotNull(session.capture.tabId))

            val reason = runBlocking { withTimeout(WAIT_MS) { session.capture.lost.await() } }
            assertTrue(reason.contains("was stopped"), reason)
            assertFalse(session.capture.isRecording)
            runBlocking { session.close() }
        } finally {
            state.close()
        }
    }

    // ── Sharing the one capture slot ────────────────────────────────

    @Test
    fun aManualCaptureIsRefusedWhileALaneRecordsAndALaneFailsWhileAManualOneRuns() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describe = null)
            val session = open(state, directory, scriptTarget(control = false))
            assertNull(state.startScriptCaptureTab("logs"), "the launcher refuses while a lane's capture runs")
            val blocked = captureStartBlockedHint(null, session.capture.tabId, startInProgress = false, laneHoldsCapture = state.streamLaneHoldsCapture)
            assertTrue(blocked.orEmpty().contains("AI test lane"), blocked.toString())
            runBlocking { session.close() }
            waitFor("the lane to end") { state.manualCaptureTabId == null }

            val manual = assertNotNull(state.startScriptCaptureTab("logs"))
            waitFor("the manual capture to start") { !state.captureStartInProgress }
            val failure = assertFailsWith<IllegalStateException> { open(state, directory, scriptTarget(control = false), TestLaneTabRef("run-2", "lane-9")) }
            assertTrue(failure.message.orEmpty().contains("already recording"), failure.message)
            state.stopStreamCaptureTab(manual)
            waitFor("the manual capture to stop") { state.manualCaptureTabId == null }
        } finally {
            state.close()
        }
    }

    @Test
    fun theStreamDeviceToolsRefuseALanesTab() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            configure(state, directory, describeAll)
            val session = open(state, directory, scriptTarget(control = true))
            val tabId = assertNotNull(session.capture.tabId)
            val tools = state.streamDeviceTools
            val refusals = listOf(
                tools.screen(tabId), tools.tap(tabId, 1, 1), tools.swipe(tabId, 0, 0, 5, 5, 300), tools.key(tabId, "HOME"), tools.text(tabId, "x"),
            )
            for (answer in refusals) assertEquals(STREAM_LANE_TAB_REFUSAL, answer["error"], answer.toString())
            assertEquals(STREAM_LANE_TAB_REFUSAL, assertFailsWith<IllegalStateException> { tools.screenshotToNotes(tabId) }.message)
            assertNull(tools.guidance(tabId))
            assertEquals(1, argvLog(directory).size, "only the lane's own describe reached the control script: ${argvLog(directory)}")
            runBlocking { session.close() }
        } finally {
            state.close()
        }
    }

    // ── DLT ─────────────────────────────────────────────────────────

    @Test
    fun aDltLaneFlushesItsBufferNeverSavesTheConnectionAndReadsRowsByContextId() {
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            val address = InetAddress.getByName("127.0.0.1")
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 10_000
                val target = LaneTarget.Stream(
                    StreamTargetKind.DLT, null, "Head unit", "127.0.0.1:${server.localPort}", videoConfigurationId = null, controlConfigurationId = null,
                )
                val savedBefore = state.settings.dltCaptureHost to state.settings.dltCapturePort
                val session = open(state, directory, target)
                server.accept().use { peer ->
                    assertEquals(setOf(LaneCapability.LIVE_LOG), session.capabilities)
                    assertEquals(savedBefore, state.settings.dltCaptureHost to state.settings.dltCapturePort, "a lane never saves the DLT connection")
                    assertEquals("dlt:127.0.0.1:${server.localPort}", session.scriptDeviceId)

                    // A DLT daemon sends bare frames; the recording stores them with a storage header.
                    val frame = dltTestFrame("route ready", appId = "NAV", contextId = "ROUT")
                    runBlocking {
                        val start = session.logMarker()
                        peer.getOutputStream().write(frame)
                        peer.getOutputStream().flush()
                        // The recorder buffers: the wait flushes it, so a row still in the buffer is found.
                        val found = session.waitForLog("route ready", "ROUT", start, 10_000L)
                        assertIs<LogWaitResult.Matched>(found)
                        val marker = session.logMarker()
                        assertTrue(marker > start, "the marker moved past the frame: $start -> $marker")
                        assertEquals(session.logFile.length(), marker, "the marker is flushed to the end of the whole frame")
                    }
                    runBlocking { session.close() }
                }
            }
        } finally {
            state.close()
        }
    }

    // ── Deciding the abilities (pure) ───────────────────────────────

    private fun described(vararg actions: ScriptControlAction, keys: List<String> = emptyList(), screen: Boolean = true) = StreamControlState(
        "HMI",
        ScriptControlCapabilities(if (screen) 1280 else null, if (screen) 720 else null, keys, actions.toSet()),
        describing = false,
    )

    @Test
    fun theAbilitiesFollowTheDeclaredActionsTheLiveVideoAndTheLogKind() {
        val text = StreamLaneLogKind.Dlt
        val everything = described(
            ScriptControlAction.TAP, ScriptControlAction.SWIPE, ScriptControlAction.KEY, ScriptControlAction.TEXT, ScriptControlAction.SCREENSHOT,
            keys = listOf("HOME"),
        )
        val all = decideStreamLaneAbilities("script Bench", everything, liveVideo = false, logKind = text)
        assertTrue(
            all.capabilities.containsAll(
                setOf(LaneCapability.SCREEN, LaneCapability.TAP, LaneCapability.SWIPE, LaneCapability.KEYS, LaneCapability.TEXT, LaneCapability.LIVE_LOG),
            ),
        )
        assertEquals(listOf("HOME"), all.keys)

        val noScreenSize = decideStreamLaneAbilities("script Bench", described(ScriptControlAction.TAP, screen = false), liveVideo = false, logKind = text)
        assertFalse(LaneCapability.TAP in noScreenSize.capabilities)
        assertEquals("The control script declares no screen size.", noScreenSize.reasonFor(LaneCapability.TAP))

        val keysWithoutList = decideStreamLaneAbilities("script Bench", described(ScriptControlAction.KEY), liveVideo = false, logKind = text)
        assertFalse(LaneCapability.KEYS in keysWithoutList.capabilities)

        val videoOnly = decideStreamLaneAbilities("script Bench", null, liveVideo = true, logKind = text)
        assertEquals(setOf(LaneCapability.SCREEN, LaneCapability.LIVE_LOG), videoOnly.capabilities)

        val describing = decideStreamLaneAbilities("script Bench", StreamControlState("HMI"), liveVideo = false, logKind = text)
        assertTrue(describing.reasonFor(LaneCapability.TAP).orEmpty().contains("did not answer describe in time"), describing.reasonFor(LaneCapability.TAP))

        val broken = StreamControlState("HMI", describing = false, error = "exit 3")
        val failed = decideStreamLaneAbilities("script Bench", broken, liveVideo = false, logKind = text)
        assertTrue(failed.reasonFor(LaneCapability.TAP).orEmpty().contains("exit 3"))

        val complete = decideStreamLaneAbilities("script Bench", null, liveVideo = false, logKind = StreamLaneLogKind.CompleteFile)
        assertFalse(LaneCapability.LIVE_LOG in complete.capabilities)
        assertEquals(COMPLETE_FILE_LOG_REASON, complete.reasonFor(LaneCapability.LIVE_LOG))
        assertNotEquals(null, complete.reasonFor(LaneCapability.ADB_SHELL))
    }
}
