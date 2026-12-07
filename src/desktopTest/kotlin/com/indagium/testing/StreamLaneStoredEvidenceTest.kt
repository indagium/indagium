@file:Suppress("MagicNumber")

package com.indagium.testing

import com.indagium.capture.CaptureExportResult
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFormatEngine
import com.indagium.testing.model.IssueAttachmentKind
import com.indagium.testing.model.IssueDraft
import com.indagium.testing.model.IssueEnvironment
import com.indagium.testing.model.IssueSource
import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.isPendingCaptureArchive
import com.indagium.testing.run.AndroidBugreportCollector
import com.indagium.testing.run.ComparisonTarget
import com.indagium.testing.run.IssueDraftContext
import com.indagium.testing.run.LaneStepResult
import com.indagium.testing.run.STREAM_LANE_NO_STEP_CLIP
import com.indagium.testing.run.StreamLaneArchiveExporter
import com.indagium.testing.run.buildIssueDraft
import com.indagium.testing.run.collectAndroidBugreport
import com.indagium.testing.run.comparisonEvidence
import com.indagium.testing.run.defaultIssueStepClipWindow
import com.indagium.testing.run.exportIssueCaptureArchive
import com.indagium.testing.run.exportIssueStepClip
import com.indagium.testing.run.storedLaneLogSource
import com.indagium.testing.run.toMarkdown
import com.indagium.testing.store.IssueStore
import com.indagium.testing.store.StoreResult
import com.indagium.utils.logFormatProfileJson
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Phase 4b: what a finished DLT or script lane leaves in its run folder, read back by the issue draft, the capture archive, the step
// clip, the bug report and a comparison judge. Synthetic frames only.
class StreamLaneStoredEvidenceTest {
    private lateinit var root: File

    @BeforeTest
    fun setUp() {
        root = createTempDirectory("stream-lane-stored").toFile()
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun frame(message: String, ctx: String = "ROUT") = dltStorageHeader("ECU1") + dltTestFrame(message, appId = "NAV", contextId = ctx)

    private class Streamed(val fixture: IssueRunFixture, val recording: File, val before: Long)

    private fun dltTarget() = LaneTarget.Stream(StreamTargetKind.DLT, null, "10.0.0.5:3490", "10.0.0.5:3490", null, null)

    private fun scriptTarget() = LaneTarget.Stream(StreamTargetKind.SCRIPT, "cfg-1", "Bench", null, null, null)

    /** The issue fixture with its one lane turned into a stream lane that recorded a DLT file (and a manifest beside it) under capture/. */
    private fun streamed(target: LaneTarget.Stream = dltTarget(), withManifest: Boolean = true): Streamed {
        val base = issueRunFixture(root, crash = false, withVideo = false)
        val captureDir = File(base.runDir, "lanes/$ISSUE_LANE_ID/capture").apply { mkdirs() }
        val recording = File(captureDir, "lane.dlt")
        val early = frame("ignition on")
        recording.writeBytes(early + frame("route lost") + frame("recalculating", ctx = "CALC"))
        if (withManifest) {
            val dlt = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
            StreamCaptureManifest(
                kind = StreamCaptureKind.DLT_TCP, title = "DLT — 10.0.0.5", endpoint = "10.0.0.5:3490", profileJson = logFormatProfileJson(dlt),
                recordingFileName = recording.name, startedEpochMs = 1L, state = StreamCaptureState.STOPPED,
            ).write(StreamCaptureManifest.fileFor(recording))
        }
        val failing = base.failingStep.copy(logStartOffset = early.size.toLong(), logEndOffset = recording.length())
        val config = LaneConfig(ISSUE_LANE_ID, LaneKind.AGENT_PROFILE, "profile-1", target)
        val lane = base.run.lanes.single().let { old ->
            old.copy(
                config = config,
                logPath = recording.relativeTo(base.runDir).invariantSeparatorsPath,
                cases = old.cases.map { it.copy(steps = listOf(it.steps.first(), failing)) },
            )
        }
        val run = base.run.copy(lanes = listOf(lane), config = base.run.config.copy(lanes = listOf(config)))
        return Streamed(IssueRunFixture(base.runDir, run, base.caseId, failing, base.steps, base.goldenFile), recording, early.size.toLong())
    }

    private fun draftOf(fixture: IssueRunFixture) =
        buildIssueDraft(IssueDraftContext(fixture.run, fixture.runDir), fixture.laneId, fixture.caseId, 1, fixture.failingStep).getOrThrow()

    // ── Issue drafts ────────────────────────────────────────────────

    @Test
    fun aDltLaneIssueNamesTheTargetHasNoSerialAndReadsItsLogRangeAsRows() {
        val stream = streamed()
        val draft = draftOf(stream.fixture).draft

        assertEquals("", draft.environment.deviceSerial)
        assertEquals("DLT · 10.0.0.5:3490", draft.environment.target)
        val markdown = draft.toMarkdown()
        assertTrue(markdown.contains("- Target: DLT · 10.0.0.5:3490"), markdown)
        assertFalse(markdown.contains("- Device:"), markdown)

        val range = draft.attachments.single { it.kind == IssueAttachmentKind.LOG_RANGE }.text.orEmpty()
        assertTrue(range.contains("route lost") && range.contains("recalculating"), range)
        assertTrue(range.contains("ECU1/NAV/ROUT"), range)
        assertFalse(range.contains("ignition on"), "only the rows of the failed step: $range")
    }

    @Test
    fun aScriptLaneIssueSaysScriptCaptureAndAnAndroidIssueStaysAsItWas() {
        val script = draftOf(streamed(scriptTarget()).fixture).draft
        assertEquals("Script capture · Bench", script.environment.target)

        val android = draftOf(issueRunFixture(File(root, "android").apply { mkdirs() })).draft
        assertEquals("", android.environment.target)
        assertEquals(FIXTURE_SERIAL, android.environment.deviceSerial)
        assertTrue(android.toMarkdown().contains("- Device: $FIXTURE_SERIAL"))
        assertFalse(android.toMarkdown().contains("- Target:"))
    }

    @Test
    fun aStreamLaneDraftOffersTheCaptureArchiveAndTheEnvironmentTargetSurvivesTheIssueStore() {
        val stream = streamed()
        val draft = draftOf(stream.fixture)
        val pending = draft.draft.attachments.first { it.isPendingCaptureArchive }
        assertTrue(pending.sizeBytes >= stream.recording.length(), "the estimate covers the recording")

        val store = IssueStore(File(root, "issues"))
        val created = assertIs<StoreResult.Ok<com.indagium.testing.model.IssueRecord>>(store.create(draft.draft, draft.source)).value
        assertEquals("DLT · 10.0.0.5:3490", assertNotNull(store.load(created.id)).draft.environment.target)
    }

    // ── Bug report and step clip ────────────────────────────────────

    @Test
    fun aBugReportNeedsAnAndroidDeviceAndNeverCallsAdbForAStreamLane() = runBlocking {
        val store = IssueStore(File(root, "issues"))
        val draft = IssueDraft(title = "DLT issue", environment = IssueEnvironment(target = "DLT · 10.0.0.5:3490"))
        val issue = assertIs<StoreResult.Ok<com.indagium.testing.model.IssueRecord>>(
            store.create(draft, IssueSource("run-1", "lane-1", "suite-1", "case-1", "step-1")),
        ).value
        var called = false
        val result = collectAndroidBugreport(store, issue.id, AndroidBugreportCollector { _, _, _ -> called = true })

        assertTrue(result.isFailure)
        assertEquals("Bug reports need an Android device.", result.exceptionOrNull()?.message)
        assertFalse(called, "adb is not asked")
    }

    @Test
    fun aStepClipIsRefusedForAStreamLaneWithItsReason() = runBlocking {
        val stream = streamed()
        val draft = draftOf(stream.fixture)
        val store = IssueStore(File(root, "issues"))
        val issue = assertIs<StoreResult.Ok<com.indagium.testing.model.IssueRecord>>(store.create(draft.draft, draft.source)).value

        val clip = exportIssueStepClip(store, issue.id, stream.fixture.run, stream.fixture.runDir)
        assertEquals(STREAM_LANE_NO_STEP_CLIP, clip.exceptionOrNull()?.message)
        val window = defaultIssueStepClipWindow(stream.fixture.run, stream.fixture.runDir, draft.source)
        assertEquals(STREAM_LANE_NO_STEP_CLIP, window.exceptionOrNull()?.message)
    }

    // ── The capture archive of an issue ─────────────────────────────

    @Test
    fun theIssueArchiveOfAFinishedStreamLaneIsMadeFromItsRecordingAndNotes() = runBlocking {
        val stream = streamed()
        val draft = draftOf(stream.fixture)
        val store = IssueStore(File(root, "issues"))
        val issue = assertIs<StoreResult.Ok<com.indagium.testing.model.IssueRecord>>(store.create(draft.draft, draft.source)).value
        var exportedFrom: File? = null
        val exporter = StreamLaneArchiveExporter { recording, _, destination ->
            exportedFrom = recording
            destination.parentFile.mkdirs()
            destination.writeBytes(byteArrayOf(80, 75, 3, 4))
            CaptureExportResult(destination, 0L, null, null, "Saved")
        }

        val result = exportIssueCaptureArchive(
            store, issue.id, stream.fixture.run, stream.fixture.runDir, liveExport = null, notes = { null }, streamExport = exporter,
            freeSpace = { Long.MAX_VALUE },
        )

        val export = result.getOrThrow()
        assertEquals(stream.recording.canonicalFile, exportedFrom?.canonicalFile)
        val archive = export.issue.draft.attachments.single { it.kind == IssueAttachmentKind.CAPTURE_ARCHIVE && it.storedPath != null }
        assertEquals(4L, archive.sizeBytes)
        assertNull(export.issue.draft.attachments.firstOrNull { it.isPendingCaptureArchive }, "the pending wish was replaced")
    }

    @Test
    fun aStreamLaneWhoseRecordingIsGoneHasNoArchiveToOfferOrExport() = runBlocking {
        val stream = streamed(withManifest = false)
        val draft = draftOf(stream.fixture)
        assertTrue(draft.draft.attachments.none { it.isPendingCaptureArchive }, "without its manifest the recording cannot be exported as a stream archive")
        assertNull(storedLaneLogSource(stream.fixture.runDir, stream.fixture.run.lanes.single()), "and cannot be read with the right parser")
    }

    // ── Stored runs: comparisons and judge re-runs ──────────────────

    @Test
    fun aStoredStreamLaneIsReadByItsRecordingsOwnParserForTheJudge() = runBlocking {
        val stream = streamed()
        val run = stream.fixture.run
        val lane = run.lanes.single()
        val case = run.suite.cases.single()
        val target = ComparisonTarget(case, 1, case.steps[1], 2, listOf(LaneStepResult(lane, 1, stream.fixture.failingStep)))

        val evidence = comparisonEvidence(stream.fixture.runDir, target)
        val slice = assertNotNull(evidence.lanes.single().log(0L, 50))

        assertEquals(2, slice.rows.size)
        assertTrue(slice.rows[0].contains("route lost") && slice.rows[0].contains("ECU1/NAV/ROUT"), slice.rows.toString())
        assertTrue(slice.rows[1].contains("recalculating"), slice.rows.toString())
        assertEquals(stream.recording.length() - stream.before, slice.totalBytes)
        assertFalse(slice.more)
    }
}
