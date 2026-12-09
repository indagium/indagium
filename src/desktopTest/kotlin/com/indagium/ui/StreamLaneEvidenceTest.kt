@file:Suppress("MagicNumber")

package com.indagium.ui

import com.indagium.capture.CaptureArchiveReader
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.parseMarkerHeader
import com.indagium.debug.IndagiumToolActionPolicy
import com.indagium.model.AnnBlock
import com.indagium.model.TestLaneTabRef
import com.indagium.testing.device.LANE_NOTES_FILE_NAME
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneMarkerOutcome
import com.indagium.testing.device.LaneMarkerRequest
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.run.LaneStepBrief
import com.indagium.testing.run.LaneToolContext
import com.indagium.testing.run.buildLaneTools
import com.indagium.testing.script.ScriptRunContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_MS = 20_000L
private val TEST_WAITS = StreamLaneWaits(readyMs = 15_000L, describeMs = 10_000L, dltFirstBytesMs = 1_000L)
private val LANE_REF = TestLaneTabRef("run-1", "lane-1")

// Phase 4b: what a DLT or script lane leaves behind as evidence (markers, lane-notes.ann, the archive) and the reset tool, on a real
// script capture driven through AppState.
class StreamLaneEvidenceTest {
    @get:Rule val files = TemporaryFolder()

    private val describeAll = """{"screen":[1280,720],"keys":["HOME","BACK"],"actions":["tap","swipe","key","text","screenshot"]}"""

    private fun pngBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB), "png", out)
        return out.toByteArray()
    }

    private fun controlScript(directory: File): File {
        File(directory, "describe.json").writeText(describeAll)
        File(directory, "screen.png").writeBytes(pngBytes())
        return File(directory, "control.sh").apply {
            writeText(
                "d=\$(dirname \"\$0\")\n" +
                    "case \"\$*\" in\n" +
                    "*--action=describe*) cat \"\$d/describe.json\"; exit 0;;\n" +
                    "*--action=screenshot*) for a in \"\$@\"; do case \"\$a\" in\n" +
                    "--output=*) cp \"\$d/screen.png\" \"\${a#--output=}\";;\n" +
                    "esac; done; exit 0;;\n" +
                    "esac\n",
            )
        }
    }

    private fun appFor(directory: File) = AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false).apply {
        updateSettings {
            it.copy(
                captureSessionsDir = directory.absolutePath,
                captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0, markerPreMs = 400, markerPostMs = 300),
            )
        }
    }

    private fun target(control: Boolean = true) = LaneTarget.Stream(
        StreamTargetKind.SCRIPT, "logs", "Bench", null, videoConfigurationId = null, controlConfigurationId = if (control) "hmi" else null,
    )

    /** A script capture "logs" printing a numbered row every 50 ms; with [reset], a reset script that records its arguments. */
    private fun configure(state: AppState, directory: File, reset: Boolean = false, control: Boolean = true) {
        val logs = File(directory, "logs.sh").apply { writeText("i=0\nwhile true; do echo \"row \$i\"; i=\$((i+1)); sleep 0.05; done\n") }
        val resetScript = File(directory, "reset.sh").apply { writeText("printf '%s\\n' \"\$*\" >> \"\$(dirname \"\$0\")/reset.log\"\necho rebooted\n") }
        state.saveScriptCaptureConfiguration(
            ScriptCaptureConfiguration(
                "logs", "Live logs", CaptureScript(logs.path), "plain-text",
                parameters = listOf(CaptureScriptParameter("unit", "bench-7")),
                resetScript = if (reset) CaptureScript(resetScript.path) else CaptureScript(),
            ),
        )
        if (control) state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(controlScript(directory).path)))
    }

    private fun open(state: AppState, directory: File, target: LaneTarget.Stream = target()): StreamLaneSession {
        val laneDir = File(directory, "lanes/${LANE_REF.laneId}").also { it.mkdirs() }
        val start = StreamLaneStart(LANE_REF, target, File(laneDir, "capture"), "Test lane — ${target.name}")
        return runBlocking { withTimeout(WAIT_MS) { openStreamLane(state, start, laneDir, TEST_WAITS) } }
    }

    private fun laneDir(directory: File) = File(directory, "lanes/${LANE_REF.laneId}")

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    // ── Markers ─────────────────────────────────────────────────────

    @Test
    fun aFailedStepMarkerIsANoteWithTheStepScreenshotAndALogWindowAndTheLaneNotesAreWrittenAtTheEnd() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory)
            val session = open(state, directory)
            val tabId = assertNotNull(session.capture.tabId)
            waitFor("some rows") { (state.tab(tabId)?.logData?.size ?: 0) >= 6 }

            val outcome = runBlocking {
                session.capture.addMarker(LaneMarkerRequest("Case 1 · step 2 failed", "The settings title was missing.", pngBytes()))
            }
            val added = assertIs<LaneMarkerOutcome.Added>(outcome)
            assertTrue(added.screenshotAttached)
            assertEquals("m1", added.markerId)

            // The note and the picture are in the lane tab's notes at once; the log window follows once its trailing part has elapsed.
            val early = assertNotNull(state.laneTabNotes(tabId)).blocks
            val note = assertIs<AnnBlock.Note>(early.first())
            assertEquals(added.noteId, note.id)
            assertEquals("m1", assertNotNull(parseMarkerHeader(note.text)).id)
            assertTrue(note.text.contains("The settings title was missing."), note.text)
            assertIs<AnnBlock.Image>(early[1])

            runBlocking { session.capture.awaitMarkers(15_000L) }
            val full = assertNotNull(state.laneTabNotes(tabId)).blocks
            assertEquals(listOf("Note", "Image", "LogRef"), full.map { it::class.simpleName }, "the log window goes under the screenshot")
            assertTrue(assertIs<AnnBlock.LogRef>(full[2]).logIds.isNotEmpty())
            assertEquals(emptyList(), session.diagnostics.filter { it.startsWith("Marker:") })

            assertFalse(File(laneDir(directory), LANE_NOTES_FILE_NAME).exists(), "the notes file is written when the lane ends")
            runBlocking { session.close() }

            val written = assertNotNull(readLaneNotesFile(laneDir(directory)), "lane-notes.ann is written when the lane ends")
            assertEquals(listOf("Note", "Image", "LogRef"), written.blocks.map { it::class.simpleName })
            assertEquals(written.blocks.map { it.id }, full.map { it.id })
        } finally {
            state.close()
        }
    }

    @Test
    fun aMarkerWithoutAScreenshotIsJustTheNoteAndALaneWithoutMarkersWritesNoNotesFile() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory, control = false)
            val session = open(state, directory, target(control = false))
            waitFor("some rows") { (state.tab(assertNotNull(session.capture.tabId))?.logData?.size ?: 0) >= 3 }
            runBlocking { session.close() }
            assertNull(readLaneNotesFile(laneDir(directory)), "no markers, no notes file")
            waitFor("the first lane to end") { !state.streamLaneHoldsCapture && state.manualCaptureTabId == null }

            val second = open(state, directory, target(control = false))
            waitFor("some rows") { (state.tab(assertNotNull(second.capture.tabId))?.logData?.size ?: 0) >= 3 }
            val outcome = runBlocking { second.capture.addMarker(LaneMarkerRequest("Step failed", "Why.", null)) }
            assertFalse(assertIs<LaneMarkerOutcome.Added>(outcome).screenshotAttached)
            runBlocking { second.capture.awaitMarkers(15_000L) }
            runBlocking { second.close() }
            assertEquals(1, assertNotNull(readLaneNotesFile(laneDir(directory))).blocks.count { it is AnnBlock.Note })
        } finally {
            state.close()
        }
    }

    @Test
    fun closingTheLaneTabDuringTheRunKeepsItsMarkersForTheLanesNotesFile() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory)
            val session = open(state, directory)
            val tabId = assertNotNull(session.capture.tabId)
            waitFor("some rows") { (state.tab(tabId)?.logData?.size ?: 0) >= 3 }
            val added = assertIs<LaneMarkerOutcome.Added>(
                runBlocking { session.capture.addMarker(LaneMarkerRequest("Step failed", "Kept after close.", pngBytes())) },
            )
            runBlocking { session.capture.awaitMarkers(15_000L) }

            state.closeTab(tabId)
            runBlocking { withTimeout(WAIT_MS) { session.capture.lost.await() } }
            runBlocking { session.close() }

            val written = assertNotNull(readLaneNotesFile(laneDir(directory)), "the closed tab's notes are written when the lane ends")
            val note = assertIs<AnnBlock.Note>(written.blocks.first { it.id == added.noteId })
            assertTrue(note.text.contains("Kept after close."), note.text)
            assertTrue(written.blocks.any { it is AnnBlock.Image }, "the step screenshot is kept too")
        } finally {
            state.close()
        }
    }

    @Test
    fun aMarkerAfterTheRecordingStoppedIsSkippedWithAReasonAndNeverThrows() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory, control = false)
            val session = open(state, directory, target(control = false))
            waitFor("a row") { session.logFile.length() > 0L }
            runBlocking { session.close() }

            val outcome = runBlocking { session.capture.addMarker(LaneMarkerRequest("Late", "x", pngBytes())) }
            assertTrue(assertIs<LaneMarkerOutcome.Skipped>(outcome).reason.contains("stopped"), outcome.toString())
            runBlocking { session.capture.awaitMarkers(100L) }
        } finally {
            state.close()
        }
    }

    // ── Archive ─────────────────────────────────────────────────────

    @Test
    fun theLaneArchiveIsAValidStreamArchiveThatHoldsTheMarkerAfterStopAndWhileRecording() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory, control = false)
            val session = open(state, directory, target(control = false))
            val tabId = assertNotNull(session.capture.tabId)
            waitFor("some rows") { (state.tab(tabId)?.logData?.size ?: 0) >= 6 }
            assertIs<LaneMarkerOutcome.Added>(runBlocking { session.capture.addMarker(LaneMarkerRequest("Step failed", "Why.", pngBytes())) })
            runBlocking { session.capture.awaitMarkers(15_000L) }

            // While the lane records: like a live Save ZIP.
            val live = session.capture.exportArchive(File(directory, "archives/live.zip"))
            assertTrue(live.file.isFile && live.file.length() > 0L, live.message)
            val liveImport = CaptureArchiveReader.open(live.file, files.newFolder())
            assertEquals(6, liveImport.descriptor.formatVersion)
            assertTrue(assertNotNull(liveImport.notes).blocks.any { it is AnnBlock.Note && parseMarkerHeader(it.text) != null })

            runBlocking { session.close() }
            val whole = session.capture.exportArchive(File(directory, "archives/whole.zip"))
            val imported = CaptureArchiveReader.open(whole.file, files.newFolder())
            assertEquals(6, imported.descriptor.formatVersion)
            assertEquals(session.logFile.readText(), imported.logFile.readText(), "the stopped lane's recording is copied whole")
            val notes = assertNotNull(imported.notes).blocks
            assertEquals(listOf("Note", "Image", "LogRef"), notes.map { it::class.simpleName })
        } finally {
            state.close()
        }
    }

    // ── reset_target ────────────────────────────────────────────────

    @Test
    fun theResetCapabilityIsOfferedOnlyWithAResetScriptAndTheToolAsksFirst() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory, reset = false)
            val plain = open(state, directory)
            assertFalse(LaneCapability.RESET_TARGET in plain.capabilities)
            assertTrue(plain.missingReason(LaneCapability.RESET_TARGET).contains("no reset script"))
            assertFalse("reset_target" in toolNames(plain))
            runBlocking { plain.close() }
            waitFor("the first lane to end") { !state.streamLaneHoldsCapture && state.manualCaptureTabId == null }

            configure(state, directory, reset = true)
            val session = open(state, directory)
            assertTrue(LaneCapability.RESET_TARGET in session.capabilities)
            val lane = buildLaneTools(laneContext(session, directory))
            assertTrue("reset_target" in lane.gateway.tools.map { it.name })
            assertEquals(IndagiumToolActionPolicy.CONFIRMATION_REQUIRED, lane.gateway.actionPolicy("reset_target"), "it asks like an ASK script")
            assertTrue(lane.gateway.confirmationDescription("reset_target").orEmpty().contains("Bench"))
            runBlocking { session.close() }
        } finally {
            state.close()
        }
    }

    @Test
    fun theResetRunsTheConfiguredScriptWhileTheCaptureKeepsRecordingAndTheScreenIsForgotten() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory, reset = true)
            val session = open(state, directory)
            runBlocking {
                session.screenshot()
                val before = session.logMarker()
                val lane = buildLaneTools(laneContext(session, directory))
                val answer = lane.gateway.executeSuspending("reset_target", emptyMap()) as Map<*, *>
                assertEquals(true, answer["ok"], answer.toString())
                assertEquals(0, answer["exitCode"])
                // What the reset script printed reaches the agent as untrusted data only.
                assertEquals("rebooted", (answer["untrusted_data"] as Map<*, *>)["output"], answer.toString())

                assertEquals(listOf("--unit=bench-7"), File(directory, "reset.log").readLines())
                assertTrue(session.capture.isRecording, "the capture keeps recording through a reset")
                assertFalse(session.capture.lost.isCompleted)
                assertTrue(state.streamLaneHoldsCapture)
                waitFor("rows after the reset") { session.logFile.length() > before + 40 }
                assertFalse(state.captureResetRunning, "the reset slot is free again")
                assertFalse(state.streamTabControl.hasShown(assertNotNull(session.capture.tabId)), "the next tap needs a new screenshot")
                session.close()
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aLaneResetRefusesWhileAnotherResetRuns() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appFor(directory)
        try {
            configure(state, directory, reset = true)
            val session = open(state, directory)
            val action = assertNotNull(state.activeCaptureResetAction(assertNotNull(session.capture.tabId)))
            val slow = File(directory, "slow.sh").apply { writeText("sleep 2\n") }
            state.resetCaptureTarget(action.copy(script = CaptureScript(slow.path)))
            waitFor("the manual reset to start") { state.captureResetRunning }
            val failure = assertFailsWith<IllegalStateException> { runBlocking { session.resetTarget() } }
            assertTrue(failure.message.orEmpty().contains("already running"), failure.message)
            waitFor("the manual reset to end") { !state.captureResetRunning }
            runBlocking { session.close() }
        } finally {
            state.close()
        }
    }

    private fun toolNames(session: StreamLaneSession): List<String> {
        val runDir = session.laneDir.parentFile.parentFile
        return buildLaneTools(laneContext(session, runDir)).gateway.tools.map { it.name }
    }

    private fun laneContext(session: StreamLaneSession, directory: File) = LaneToolContext(
        session = session,
        currentStep = { LaneStepBrief("step-1", "Case", 1, 1, "Do it", "It is done") },
        stepLogOffset = { 0L },
        scripts = emptyList(),
        scriptContext = { ScriptRunContext(runDir = directory, caseId = "case-1", stepId = "step-1") },
    )
}
