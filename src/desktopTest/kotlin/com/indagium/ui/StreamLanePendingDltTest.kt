package com.indagium.ui

import com.indagium.capture.StreamCaptureKind
import com.indagium.dltTestFrame
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.testing.device.COMPLETE_FILE_LOG_REASON
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneCapabilityMissing
import com.indagium.testing.device.StreamLaneLogKind
import com.indagium.testing.device.streamLaneLogKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.StreamTargetKind
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A DLT script lane whose script is quiet when the lane opens keeps its live log until the script's first bytes decide what the file is. */
class StreamLanePendingDltTest {
    @get:Rule val files = TemporaryFolder()

    private val dltProfile = LogFormatProfile(id = "automotive-dlt", name = "DLT", engine = LogFormatEngine.DLT)

    @Test
    fun aQuietDltScriptKeepsItsLiveLogUntilItsFirstBytesSayItIsACompleteFile() {
        val app = AppState(autosaveFile = File(files.newFolder(), "workspace.cache"), autoExportNotes = false)
        try {
            val handle = FakeStreamLaneHandle(StreamCaptureKind.SCRIPT, dltProfile)
            val recording = File(files.newFolder(), "bench.dlt")
            val kind = streamLaneLogKind(handle.kind, handle.profile, recording)
            assertEquals(StreamLaneLogKind.PendingDlt, kind)
            val abilities = decideStreamLaneAbilities("script Bench", null, liveVideo = false, logKind = kind)
            val target = LaneTarget.Stream(StreamTargetKind.SCRIPT, "bench", "Bench", null, videoConfigurationId = null, controlConfigurationId = null)
            val capture = StreamLaneCapture(app, handle, recording, kind, files.newFolder())
            val session = StreamLaneSession(app, handle, files.newFolder(), target, capture, abilities)

            // Quiet at the start: the live log is there, with nothing to read yet.
            assertTrue(LaneCapability.LIVE_LOG in session.capabilities)
            assertTrue(runBlocking { session.readLogSince(0L, limit = 10, tag = null, regex = null) }.rows.isEmpty())

            // The script's first bytes are raw frames, not storage-header frames: from now on the file is complete only at the end.
            recording.writeBytes(dltTestFrame("raw"))
            assertFalse(LaneCapability.LIVE_LOG in session.capabilities)
            assertEquals(COMPLETE_FILE_LOG_REASON, session.missingReason(LaneCapability.LIVE_LOG))
            val missing = assertFailsWith<LaneCapabilityMissing> { runBlocking { session.readLogSince(0L, limit = 10, tag = null, regex = null) } }
            assertEquals(COMPLETE_FILE_LOG_REASON, missing.message)
        } finally {
            app.close()
        }
    }

    @Test
    fun aLogAbsentCheckRunningWhenTheLogStopsBeingLiveFailsInsteadOfPassing() {
        val app = AppState(autosaveFile = File(files.newFolder(), "workspace.cache"), autoExportNotes = false)
        try {
            val handle = FakeStreamLaneHandle(StreamCaptureKind.SCRIPT, dltProfile)
            val recording = File(files.newFolder(), "bench.dlt")
            val kind = streamLaneLogKind(handle.kind, handle.profile, recording)
            val abilities = decideStreamLaneAbilities("script Bench", null, liveVideo = false, logKind = kind)
            val target = LaneTarget.Stream(StreamTargetKind.SCRIPT, "bench", "Bench", null, videoConfigurationId = null, controlConfigurationId = null)
            val capture = StreamLaneCapture(app, handle, recording, kind, files.newFolder())
            val session = StreamLaneSession(app, handle, files.newFolder(), target, capture, abilities)

            // The check starts while the log is live; the script's first bytes then say the file is complete only at the end.
            val missing = assertFailsWith<LaneCapabilityMissing> {
                runBlocking {
                    val check = async { session.ensureAbsent("error", tag = null, sinceOffset = 0L, forMs = 2_000L) }
                    delay(300L)
                    recording.writeBytes(dltTestFrame("raw"))
                    check.await()
                }
            }
            assertEquals(COMPLETE_FILE_LOG_REASON, missing.message, "an absence nobody could read for is never a pass")
        } finally {
            app.close()
        }
    }
}
