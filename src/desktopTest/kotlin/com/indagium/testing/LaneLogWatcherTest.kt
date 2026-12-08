package com.indagium.testing

import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.ProfileTimestampKind
import com.indagium.testing.device.ANDROID_LANE_CAPABILITIES
import com.indagium.testing.device.DltLaneLogSource
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneCapabilityMissing
import com.indagium.testing.device.LaneLogWatcher
import com.indagium.testing.device.LogAbsentResult
import com.indagium.testing.device.LogWaitResult
import com.indagium.testing.device.PendingDltLaneLogSource
import com.indagium.testing.device.TextProfileLaneLogSource
import com.indagium.testing.device.UNCLASSIFIED_LOG_ABSENCE_REASON
import com.indagium.testing.run.LaneStepBrief
import com.indagium.testing.run.LaneToolContext
import com.indagium.testing.run.buildLaneTools
import com.indagium.testing.script.ScriptRunContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("MagicNumber")
class LaneLogWatcherTest {
    @get:Rule val files = TemporaryFolder()

    private fun frame(message: String, app: String = "NAV", ctx: String = "ROUT") =
        dltStorageHeader("ECU1") + dltTestFrame(message, appId = app, contextId = ctx)

    private fun watcher(file: File, recording: () -> Boolean = { true }) =
        LaneLogWatcher(DltLaneLogSource(file), recording) { file.length() }

    @Test
    fun waitForLogFindsADltFrameAppendedLaterByTrailingTag() = runBlocking<Unit> {
        val file = files.newFile()
        val watcher = watcher(file)
        val since = file.length()
        val result = coroutineScope {
            val waiting = async { watcher.waitFor("button A pressed", "NAV/ROUT", since, 5_000) }
            delay(250)
            file.appendBytes(frame("HMI input: other", app = "MED", ctx = "PLAY") + frame("HMI input: tap button A pressed"))
            waiting.await()
        }
        val matched = assertIs<LogWaitResult.Matched>(result)
        assertEquals("ECU1/NAV/ROUT", matched.entry.tag)
        assertEquals("HMI input: tap button A pressed", matched.entry.msg)
        assertEquals(file.length(), matched.endOffset)
    }

    @Test
    fun aTagFilterThatMatchesNoFrameTimesOutAndSaysWhetherTheCaptureIsStillRecording() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeBytes(frame("HMI input: tap button A pressed")) }
        val timedOut = assertIs<LogWaitResult.TimedOut>(watcher(file, recording = { false }).waitFor("button A", "PLAY", 0L, 300))
        assertFalse(timedOut.recording)
        assertEquals(file.length(), timedOut.endOffset)
        assertTrue(timedOut.waitedMs >= 300)
    }

    @Test
    fun ensureAbsentFailsOnAMatchingFrameAndPassesWhenNoneAppears() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeBytes(frame("started", app = "MED", ctx = "PLAY")) }
        val watcher = watcher(file)
        val absent = assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("crash", "ROUT", 0L, 300))
        assertEquals(file.length(), absent.endOffset)

        file.appendBytes(frame("crash in router"))
        val found = assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("crash", "ROUT", 0L, 1_000))
        assertEquals("crash in router", found.entry.msg)
        // The same text under another tag is not a match.
        assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("crash", "PLAY", 0L, 200))
    }

    // A multi-line regex profile: its last record may still grow, so a read holds it back while the capture records.
    private val multiLine = LogFormatProfile(
        id = "watch-multi", name = "Multi line", engine = LogFormatEngine.REGEX,
        regexPattern = "(?s)^(\\S+) ([A-Z]+) (\\S+): (.*)$",
        fieldMappings = mapOf(
            LogFieldRole.TIMESTAMP to "1", LogFieldRole.SEVERITY to "2", LogFieldRole.COMPONENT to "3", LogFieldRole.MESSAGE to "4",
        ),
        timestampKind = ProfileTimestampKind.ISO_8601,
        multilineStartPattern = "^\\d{4}-",
        joinUnmatchedLines = true,
    )

    private fun line(second: Int, message: String) = "2024-03-01T10:00:%02dZ INFO net: $message\n".format(second)

    @Test
    fun anAbsenceCheckSeesAMatchingLineStillHeldAsTheLastRecord() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText(line(0, "boot") + line(1, "crash in router")) }
        // The file is never quiet for long enough here, so a plain read keeps holding the last record back.
        val source = TextProfileLaneLogSource(file, multiLine, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        assertEquals(listOf("boot"), source.readRows(0L).rows.map { it.entry.msg })
        val watcher = LaneLogWatcher(source, { true }) { source.completeLength() }

        val found = assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("crash", null, 0L, 200))
        assertEquals("crash in router", found.entry.msg.trimEnd())
        // A pass leaves the cursor before the held record, so a later read still gets it whole.
        val absent = assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("panic", null, 0L, 200))
        assertEquals(line(0, "boot").length.toLong(), absent.endOffset)
    }

    @Test
    fun aWaitShorterThanTheQuietTimeFindsALineHeldAsTheLastRecordAndEndsAtTheWholeRecord() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText(line(0, "boot") + line(1, "crash in router")) }
        // Released only once the file has been quiet for 500 ms: longer than the wait's own 100 ms.
        val source = TextProfileLaneLogSource(file, multiLine, { true }, quietReleaseMs = 500L)
        assertTrue(source.readRows(0L).rows.none { it.entry.msg.startsWith("crash") }, "the last record is held at first")
        val watcher = LaneLogWatcher(source, { true }) { source.completeLength() }

        val matched = assertIs<LogWaitResult.Matched>(watcher.waitFor("crash", null, 0L, 100))
        assertEquals("crash in router", matched.entry.msg.trimEnd())
        // The end of the whole record, so a read from it starts at a record and finds nothing more.
        assertEquals(file.length(), matched.endOffset)
        assertTrue(source.readRows(matched.endOffset).rows.isEmpty())
    }

    @Test
    fun anAbsenceCheckNeverPassesOnADltScriptThatHasWrittenNothingYet() = runBlocking<Unit> {
        val file = files.newFile()
        val source = PendingDltLaneLogSource(file)
        val watcher = LaneLogWatcher(source, { true }) { source.completeLength() }

        val refused = assertFailsWith<LaneCapabilityMissing> { watcher.ensureAbsent("crash", null, 0L, 200) }
        assertEquals(LaneCapability.LIVE_LOG, refused.capability)
        assertEquals(UNCLASSIFIED_LOG_ABSENCE_REASON, refused.message)

        // Once its first bytes are storage-header frames, the log is read live and a quiet window passes.
        file.writeBytes(frame("started", app = "MED", ctx = "PLAY"))
        assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("crash", null, 0L, 200))
    }

    @Test
    fun readLogSinceFiltersDltRowsByTagAndRegexAndContinuesFromTheCursor() = runBlocking<Unit> {
        val file = files.newFile().also {
            it.writeBytes(frame("one") + frame("two", app = "MED", ctx = "PLAY") + frame("three") + frame("four"))
        }
        val watcher = watcher(file)
        val first = watcher.readSince(0L, 2, "NAV/ROUT", null)
        assertEquals(listOf("one", "three"), first.rows.map { it.msg })
        assertTrue(first.more)
        val rest = watcher.readSince(first.nextOffset, 10, "ROUT", "o")
        assertEquals(listOf("four"), rest.rows.map { it.msg })
        assertFalse(rest.more)
        assertEquals(file.length(), rest.nextOffset)
    }

    @Test
    fun theTagParameterOfTheLogToolsSaysHowADltTagIsWrittenAndAnAndroidTargetsDoesNotChange() {
        fun descriptions(device: FakeLaneDevice): Map<String, String> = buildLaneTools(
            LaneToolContext(
                session = device,
                currentStep = { LaneStepBrief("step-1", "Case", 1, 1, "Do", "Expect") },
                stepLogOffset = { 0L },
                scripts = emptyList(),
                scriptContext = { ScriptRunContext(packageName = "com.example", runDir = files.root, caseId = "case-1", stepId = "step-1") },
                allowedTools = null,
            ),
        ).gateway.tools.filter { it.name in setOf("wait_for_log", "read_log_since_step") }.associate { it.name to "${it.description}|${it.schema}" }

        val dlt = descriptions(FakeLaneDevice(files.newFolder(), ANDROID_LANE_CAPABILITIES, logSourceFor = { DltLaneLogSource(it) }))
        assertEquals(setOf("wait_for_log", "read_log_since_step"), dlt.keys)
        dlt.values.forEach { assertTrue(it.contains("ECU/APID/CTID"), it) }

        val android = descriptions(FakeLaneDevice(files.newFolder(), ANDROID_LANE_CAPABILITIES))
        android.values.forEach { assertFalse(it.contains("ECU/APID/CTID"), it) }
    }
}
