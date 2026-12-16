package com.indagium.testing

import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.model.LogEntry
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.LogLevel
import com.indagium.model.ProfileTimestampKind
import com.indagium.testing.device.ANDROID_LANE_CAPABILITIES
import com.indagium.testing.device.DltLaneLogSource
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneCapabilityMissing
import com.indagium.testing.device.LaneLogSource
import com.indagium.testing.device.LaneLogWatcher
import com.indagium.testing.device.LogAbsentResult
import com.indagium.testing.device.LogChunk
import com.indagium.testing.device.LogRow
import com.indagium.testing.device.LogWaitResult
import com.indagium.testing.device.LogcatLaneLogSource
import com.indagium.testing.device.PendingDltLaneLogSource
import com.indagium.testing.device.TextProfileLaneLogSource
import com.indagium.testing.device.UNCLASSIFIED_LOG_ABSENCE_REASON
import com.indagium.testing.device.UNSETTLED_LOG_RECORD_REASON
import com.indagium.testing.run.LaneStepBrief
import com.indagium.testing.run.LaneToolContext
import com.indagium.testing.run.buildLaneTools
import com.indagium.testing.script.ScriptRunContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    @Test
    fun aGapInTheLogRefusesAnAbsencePassButNotAMatchThatWasRead() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeBytes(frame("crash in router")) }
        val watcher = watcher(file)
        assertFailsWith<LaneCapabilityMissing> { watcher.ensureAbsent("panic", null, 0L, 100) { false } }
        val found = assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("crash", null, 0L, 100) { false })
        assertEquals("crash in router", found.entry.msg)
    }

    /** A log that never goes quiet: 10-byte rows "row n", always with more to read than was ever asked for. Row [matchAt] / 10 says "boom". */
    private class EndlessSource : LaneLogSource {
        @Volatile var matchAt = -1L

        @Volatile private var size = 1_000L
        override val isAvailable = true

        override fun length(): Long = size

        override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk {
            val rows = (0 until 100).map { index ->
                val start = fromOffset + index * 10L
                LogRow(
                    LogEntry(firstEntryId + index, "", LogLevel.I, "T", if (start == matchAt) "boom" else "row ${start / 10}"), start + 10,
                    recordStartOffset = start,
                )
            }
            size = maxOf(size, fromOffset + 1_000L) + 500L
            return LogChunk(rows, fromOffset + 1_000L)
        }
    }

    @Test
    fun aCheckOnALogThatNeverGoesQuietEndsAtItsDeadline() = runBlocking<Unit> {
        val source = EndlessSource()
        var deadlineSize = 0L
        val watcher = LaneLogWatcher(source, { true }) {
            // The first row past the deadline matches: it decides nothing, and the next read still finds it.
            source.length().also { size -> deadlineSize = size; source.matchAt = size }
        }
        val absent = assertIs<LogAbsentResult.Absent>(withTimeout(10_000) { watcher.ensureAbsent("boom", null, 0L, 100) })
        assertEquals(deadlineSize, absent.endOffset)
        val timedOut = assertIs<LogWaitResult.TimedOut>(withTimeout(10_000) { watcher.waitFor("boom", null, absent.endOffset + 10, 100) })
        assertEquals(deadlineSize, timedOut.endOffset)
        assertEquals("boom", watcher.readSince(timedOut.endOffset, 1, null, null).rows.single().msg)
    }

    @Test
    fun theLastRowWrittenBeforeTheDeadlineOfABusyLogStillDecides() = runBlocking<Unit> {
        val source = EndlessSource()
        val watcher = LaneLogWatcher(source, { true }) { source.length().also { source.matchAt = it - 10 } }
        assertIs<LogAbsentResult.Found>(withTimeout(10_000) { watcher.ensureAbsent("boom", null, 0L, 100) })
        val matched = assertIs<LogWaitResult.Matched>(withTimeout(10_000) { watcher.waitFor("boom", null, source.matchAt + 10, 100) })
        assertEquals(source.matchAt + 10, matched.endOffset)
    }

    @Test
    fun theDeadlineFreezesTheLogWhileAPollIsStillReading() = runBlocking<Unit> {
        val file = files.newFile()
        val reader = DltLaneLogSource(file)
        val deadlineFrozen = CountDownLatch(1)
        val source = object : LaneLogSource by reader {
            override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk {
                assertTrue(deadlineFrozen.await(5, TimeUnit.SECONDS), "the deadline does not wait for this read")
                return reader.readRows(fromOffset, maxBytes, firstEntryId)
            }
        }
        val watcher = LaneLogWatcher(source, { true }) {
            file.length().also {
                file.appendBytes(frame("late"))
                deadlineFrozen.countDown()
            }
        }

        val timedOut = assertIs<LogWaitResult.TimedOut>(watcher.waitFor("late", null, 0L, 200))
        assertEquals("late", watcher.readSince(timedOut.endOffset, 1, null, null).rows.single().msg)
    }

    @Test
    fun aDeadlineInSkippedBytesDoesNotIncludeTheNextRecord() = runBlocking<Unit> {
        for (dlt in listOf(false, true)) {
            val file = files.newFile()
            val gap = if (dlt) "bytes between frames" else "--------- beginning of main\n\n"
            val late = if (dlt) frame("boom") else "01-02 03:04:09.006  100  101 I App: boom\n".toByteArray()
            val reader = if (dlt) DltLaneLogSource(file) else LogcatLaneLogSource(file)
            val watcher = LaneLogWatcher(reader, { true }) {
                file.appendText(gap)
                file.length().also { file.appendBytes(late) }
            }
            val absent = assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("boom", null, 0L, 0L))
            assertEquals("boom", watcher.readSince(absent.endOffset, 1, null, null).rows.single().msg)
        }
    }

    @Test
    fun aDeadlineInsideASkippedLineResumesAtTheLastRowsEnd() = runBlocking<Unit> {
        val file = files.newFile()
        val row = "01-02 03:04:05.006  100  101 I App: hello\n".toByteArray()
        file.writeBytes(row)
        val reader = LogcatLaneLogSource(file)
        // logcat is half way through a separator line when the deadline takes the log's size.
        val watcher = LaneLogWatcher(reader, { true }) {
            file.appendText("--------- begin")
            file.length().also { file.appendText("ning of crash\n") }
        }

        val absent = assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("crash", null, 0L, 0L))

        assertEquals(row.size.toLong(), absent.endOffset, "a read resumed there never starts inside the separator")
        assertEquals(emptyList(), watcher.readSince(absent.endOffset, 10, null, null).rows.map { it.msg })
    }

    private val json = LogFormatProfile(
        id = "watch-json", name = "JSON", engine = LogFormatEngine.JSON_LINES,
        fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
    )

    @Test
    fun aPackedJsonRecordStartingAtTheDeadlineCannotDecide() = runBlocking<Unit> {
        val file = files.newFile()
        val reader = TextProfileLaneLogSource(file, json, { true }, quietReleaseMs = 0L)
        var frozen = false
        val source = object : LaneLogSource by reader {
            override fun readRows(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk {
                assertTrue(frozen, "an expired check takes its boundary before reading")
                return reader.readRows(fromOffset, maxBytes, firstEntryId)
            }
        }
        val watcher = LaneLogWatcher(source, { true }) {
            file.writeText("{\"message\":\"déjà lancé 🚀\"} ")
            file.length().also {
                frozen = true
                file.appendText("{\"message\":\"boom\"}\n")
            }
        }

        val absent = assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("boom", null, 0L, 0L))
        assertEquals(listOf("déjà lancé 🚀", "boom"), watcher.readSince(absent.endOffset, 2, null, null).rows.map { it.msg })
    }

    @Test
    fun theSecondPackedJsonRecordStillMatchesWhenItsGroupIsReleasedDuringGrace() = runBlocking<Unit> {
        val file = files.newFile()
        var quiet = false
        val reader = TextProfileLaneLogSource(file, json, { true }, quietReleaseMs = 1_000L) {
            file.lastModified() + if (quiet) 1_000L else 0L
        }
        var heldReads = 0
        val source = object : LaneLogSource by reader {
            override fun readRowsIncludingHeld(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk =
                reader.readRowsIncludingHeld(fromOffset, maxBytes, firstEntryId).also {
                    if (it.rows.any { row -> row.held } && ++heldReads == 2) quiet = true
                }
        }
        val watcher = LaneLogWatcher(source, { true }) {
            file.writeText("{\"message\":\"boot\"} {\n  \"message\":\"boom\"\n}\n")
            file.length()
        }

        val found = assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("boom", null, 0L, 0L))
        assertEquals("boom", found.entry.msg)
        assertEquals(2, heldReads)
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
        // Released only once the file has been quiet for 400 ms: longer than the window, so the check judges it after its deadline.
        val source = TextProfileLaneLogSource(file, multiLine, { true }, quietReleaseMs = 400L)
        assertEquals(listOf("boot"), source.readRows(0L).rows.map { it.entry.msg.trimEnd() })
        val watcher = LaneLogWatcher(source, { true }) { source.length() }

        val found = assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("crash", null, 0L, 100))
        assertEquals("crash in router", found.entry.msg.trimEnd())
        // By now the file has been quiet, so the record is read whole and a pass moves past it.
        val absent = assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("panic", null, 0L, 100))
        assertEquals(file.length(), absent.endOffset)
    }

    @Test
    fun aPartLineStillBeingWrittenNeverDecidesALogCheck() = runBlocking<Unit> {
        // "crash in rou" is the first part of "crash in router": "rou$" matches the part, never the whole line.
        val file = files.newFile().also { it.writeText(line(0, "boot") + "2024-03-01T10:00:01Z INFO net: crash in rou") }
        val source = TextProfileLaneLogSource(file, multiLine, { true }, quietReleaseMs = 100L)
        val watcher = LaneLogWatcher(source, { true }) { source.length() }

        assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("rou$", null, 0L, 100))
        assertIs<LogWaitResult.TimedOut>(watcher.waitFor("rou$", null, 0L, 100))
        file.appendText("ter\n")
        assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("rou$", null, 0L, 300))
    }

    @Test
    fun aHeldRecordThatGrowsIntoOneThatNoLongerMatchesIsNoMatch() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText(line(0, "boot") + line(1, "crash in router")) }
        val source = TextProfileLaneLogSource(file, multiLine, { true }, quietReleaseMs = 600L)
        val watcher = LaneLogWatcher(source, { true }) { source.length() }
        // Matches the record as it stands, but not once its continuation line says it was handled.
        val regex = "(?s)crash in router(?!.*handled)"

        val (absent, wait) = coroutineScope {
            val absent = async { watcher.ensureAbsent(regex, null, 0L, 100) }
            val wait = async { watcher.waitFor(regex, null, 0L, 100) }
            delay(250)
            file.appendText("  handled by watchdog\n")
            absent.await() to wait.await()
        }
        assertIs<LogAbsentResult.Absent>(absent)
        assertIs<LogWaitResult.TimedOut>(wait)
        // Its whole record is one row: the continuation line belongs to it. On a slow machine that line can come before the deadline; the
        // checks then need not wait for the record, so the source may still hold it back here.
        val rows = withTimeout(5_000) {
            while (source.readRows(0L).rows.size < 2) delay(20)
            source.readRows(0L).rows
        }
        assertEquals(listOf("boot", "crash in router\n  handled by watchdog"), rows.map { it.entry.msg.trimEnd() })
    }

    @Test
    fun aMatchingRecordStillBeingWrittenAfterTheGraceIsAnErrorNotAVerdict() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText(line(0, "boot") + line(1, "crash in router")) }
        // The file is never quiet for long enough here, so the last record is never released.
        val source = TextProfileLaneLogSource(file, multiLine, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 300L) { source.length() }

        val absence = assertFailsWith<IllegalStateException> { watcher.ensureAbsent("crash", null, 0L, 100) }
        assertEquals(UNSETTLED_LOG_RECORD_REASON, absence.message)
        // A held record that does not match even as it stands needs no wait: the window passes, before that record.
        val absent = assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("panic", null, 0L, 100))
        assertEquals(line(0, "boot").length.toLong(), absent.endOffset)
        val wait = assertFailsWith<IllegalStateException> { watcher.waitFor("crash", null, 0L, 100) }
        assertEquals(UNSETTLED_LOG_RECORD_REASON, wait.message)
    }

    @Test
    fun aWaitShorterThanTheQuietTimeFindsALineHeldAsTheLastRecordAndEndsAtTheWholeRecord() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText(line(0, "boot") + line(1, "crash in router")) }
        // Released only once the file has been quiet for 500 ms: longer than the wait's own 100 ms.
        val source = TextProfileLaneLogSource(file, multiLine, { true }, quietReleaseMs = 500L)
        assertTrue(source.readRows(0L).rows.none { it.entry.msg.startsWith("crash") }, "the last record is held at first")
        val watcher = LaneLogWatcher(source, { true }) { source.length() }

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
        val watcher = LaneLogWatcher(source, { true }) { source.length() }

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

    @Test
    fun aWholeCriStderrRowBesideAnOpenStdoutFragmentDecidesALogCheckAtOnce() = runBlocking<Unit> {
        val cri = LogFormatProfile(
            id = "watch-cri", name = "CRI", engine = LogFormatEngine.CRI,
            fieldMappings = mapOf(LogFieldRole.TIMESTAMP to "time", LogFieldRole.STREAM to "stream", LogFieldRole.MESSAGE to "message"),
            timestampKind = ProfileTimestampKind.ISO_8601,
        )
        // stdout's record stays open (a P fragment) for the whole check; the stderr record after it is whole.
        val file = files.newFile().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P first half \n2024-01-01T00:00:00.100000000Z stderr F boom\n")
        }
        val source = TextProfileLaneLogSource(file, cri, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 300L) { source.length() }

        assertEquals("boom", assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("boom", null, 0L, 100)).entry.msg)
        val matched = assertIs<LogWaitResult.Matched>(watcher.waitFor("boom", null, 0L, 100))
        assertEquals("boom", matched.entry.msg)
        // The open stdout record started before the match: a read after the match starts with it, not past it.
        assertEquals(0L, matched.endOffset)
        // An open record that matches as it stands, held before the whole match, neither delays nor hides it.
        assertEquals("boom", assertIs<LogWaitResult.Matched>(watcher.waitFor("first|boom", null, 0L, 100)).entry.msg)
        assertEquals("boom", assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("first|boom", null, 0L, 100)).entry.msg)
        // The open stdout record itself still never decides a check.
        val open = assertFailsWith<IllegalStateException> { watcher.ensureAbsent("first", null, 0L, 100) }
        assertEquals(UNSETTLED_LOG_RECORD_REASON, open.message)
    }

    private val criProfile = LogFormatProfile(
        id = "watch-cri", name = "CRI", engine = LogFormatEngine.CRI,
        fieldMappings = mapOf(LogFieldRole.TIMESTAMP to "time", LogFieldRole.STREAM to "stream", LogFieldRole.MESSAGE to "message"),
        timestampKind = ProfileTimestampKind.ISO_8601,
    )

    @Test
    fun aSettledCriMatchSharingItsEndWithAnOpenRecordResumesWhereThatRecordStarts() = runBlocking<Unit> {
        // stdout's record (lines 1 and 3) is whole and matches; stderr's record opened inside it (line 2) is still open. Both rows end
        // at the same place: a read from the match's end would never see the rest of stderr's record.
        val file = files.newFile().also {
            it.writeText(
                "2024-01-01T00:00:00.000000000Z stdout P alpha \n" +
                    "2024-01-01T00:00:00.050000000Z stderr P open part \n" +
                    "2024-01-01T00:00:00.100000000Z stdout F omega\n",
            )
        }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 300L) { source.length() }

        val matched = assertIs<LogWaitResult.Matched>(watcher.waitFor("alpha omega", null, 0L, 100))
        assertEquals("alpha omega", matched.entry.msg)
        assertEquals(0L, matched.endOffset, "a read after the match starts with the open stderr record")
    }

    @Test
    fun anOpenCriRecordThatMatchesInALaterHeldGroupNeverGivesAnAbsencePass() = runBlocking<Unit> {
        // Two open records, one per stream: the second (stderr) matches as it stands, but it is not in the first held group.
        val file = files.newFile().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P first half \n2024-01-01T00:00:00.100000000Z stderr P boom \n")
        }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 300L) { source.length() }

        val absence = assertFailsWith<IllegalStateException> { watcher.ensureAbsent("boom", null, 0L, 100) }
        assertEquals(UNSETTLED_LOG_RECORD_REASON, absence.message)
        val wait = assertFailsWith<IllegalStateException> { watcher.waitFor("boom", null, 0L, 100) }
        assertEquals(UNSETTLED_LOG_RECORD_REASON, wait.message)
    }

    @Test
    fun aCriRecordThatEndsDuringTheGraceDecidesWhileTheOtherStreamStaysOpen() = runBlocking<Unit> {
        // At the deadline both streams have an open record and stderr's matches as it stands; stderr then ends it, stdout never does.
        val file = files.newFile().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P first half \n2024-01-01T00:00:00.100000000Z stderr P boom \n")
        }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 3_000L) { source.length() }

        val ender = kotlin.concurrent.thread {
            Thread.sleep(400)
            file.appendText("2024-01-01T00:00:00.200000000Z stderr F tail\n")
        }
        try {
            val found = assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("boom", null, 0L, 100))
            assertEquals("boom tail", found.entry.msg, "the whole stderr record decided, without waiting for stdout")
            val matched = assertIs<LogWaitResult.Matched>(watcher.waitFor("boom", null, 0L, 100))
            assertEquals(0L, matched.endOffset, "the still-open stdout record started before the match: a read after it starts there")
        } finally {
            ender.join()
        }
    }

    @Test
    fun aRecordThatCrossesTheStepMarkerDuringTheGraceNeverTakesTheMatchingRecordsPlace() = runBlocking<Unit> {
        // Before the step's marker stdout opened a record; after it stderr opened one that matches as it stands.
        val file = files.newFile().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P slow \n") }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val marker = source.completeLength()
        file.appendText("2024-01-01T00:00:00.100000000Z stderr P boom \n")
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 3_000L) { source.length() }

        // During the grace stdout's record ends first (it starts before stderr's, so it is read first from then on), then stderr's.
        val writer = kotlin.concurrent.thread {
            Thread.sleep(300)
            file.appendText("2024-01-01T00:00:00.200000000Z stdout F tail\n")
            Thread.sleep(500)
            file.appendText("2024-01-01T00:00:00.300000000Z stderr F !\n")
        }
        try {
            val found = assertIs<LogWaitResult.Matched>(watcher.waitFor("boom", null, marker, 100))
            assertEquals("boom !", found.entry.msg)
            assertTrue(watcher.readSince(found.endOffset, 10, null, null).rows.any { it.msg == "slow tail" })
        } finally {
            writer.join()
        }
    }

    @Test
    fun aCriRecordStillOpenFromBeforeTheStepNeverDecidesItsAbsenceCheck() = runBlocking<Unit> {
        // Before the step's marker stdout opened a record that matches as it stands; it never ends. The step writes one other record.
        val file = files.newFile().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P boom \n") }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val marker = source.completeLength()
        file.appendText("2024-01-01T00:00:00.100000000Z stderr F something else\n")
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 1_000L) { source.length() }

        // Nothing of it was written in the step: it is no record of the step's until it ends there.
        assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("boom", null, marker, 100))
    }

    @Test
    fun aCriRecordFromBeforeTheStepThatEndsAfterTheDeadlineNeverDecides() = runBlocking<Unit> {
        for (absence in listOf(true, false)) {
            // stdout opened a matching record before the step; the step writes nothing, and the record ends just after the deadline took
            // the log's size, before the check has read on. It is a later step's record, however soon its end arrives.
            val file = files.newFile().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P boom \n") }
            val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
            val marker = source.completeLength()
            val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 1_000L) {
                source.length().also { file.appendText("2024-01-01T00:00:00.500000000Z stdout F  done\n") }
            }

            val next = if (absence) {
                assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("boom", null, marker, 100)).endOffset
            } else {
                assertIs<LogWaitResult.TimedOut>(watcher.waitFor("boom", null, marker, 100)).endOffset
            }
            // The record is the next step's: a read from the offset the check returned still gets it.
            assertEquals(listOf("boom  done"), watcher.readSince(next, 10, null, null).rows.map { it.msg })
        }
    }

    @Test
    fun aCriRecordFromBeforeTheStepThatEndsInTheStepDecides() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P boom \n") }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val marker = source.completeLength()
        // The record ends inside the step: the step it was settled in.
        file.appendText("2024-01-01T00:00:00.500000000Z stdout F  done\n")
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 1_000L) { source.length() }

        assertEquals("boom  done", assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("boom", null, marker, 100)).entry.msg)
    }

    @Test
    fun aMatchLeavesAnExcludedCriRecordInTheSameGroupReadable() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P before \n") }
        val source = TextProfileLaneLogSource(file, criProfile, { true })
        val marker = source.completeLength()
        file.appendText("2024-01-01T00:00:00.100000000Z stderr P boom \n")
        val watcher = LaneLogWatcher(source, { true }) {
            source.length().also {
                file.appendText("2024-01-01T00:00:00.200000000Z stdout F tail\n2024-01-01T00:00:00.300000000Z stderr F done\n")
            }
        }

        val match = assertIs<LogWaitResult.Matched>(watcher.waitFor("boom", null, marker, 0))

        assertEquals("boom done", match.entry.msg)
        assertEquals(marker, match.endOffset)
        assertTrue(watcher.readSince(match.endOffset, 10, null, null).rows.any { it.msg == "before tail" })
    }

    @Test
    fun aWholeCriRecordHeldBehindAnOpenOneMatchesWithoutWaitingForTheDeadline() = runBlocking<Unit> {
        // stdout's record stays open; stderr's matching record is whole, held back behind it.
        val file = files.newFile().also {
            it.writeText("2024-01-01T00:00:00.000000000Z stdout P slow \n2024-01-01T00:00:00.100000000Z stderr F step error\n")
        }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 1_000L) { source.length() }

        val matched = assertIs<LogWaitResult.Matched>(watcher.waitFor("step error", null, 0L, 10_000))
        assertTrue(matched.waitedMs < 5_000, "found while it polls, not at the end of the wait: ${matched.waitedMs} ms")
        assertEquals(0L, matched.endOffset, "the open stdout record started before it: a read after it starts there")
        val found = assertIs<LogAbsentResult.Found>(watcher.ensureAbsent("step error", null, 0L, 10_000))
        assertEquals("step error", found.entry.msg)
        assertTrue(found.waitedMs < 5_000, "an absence check fails as soon as it sees it: ${found.waitedMs} ms")
    }

    @Test
    fun aRecordThatStartedAfterTheDeadlineNeverDecidesDuringTheGrace() = runBlocking<Unit> {
        // The deadline saw one open stdout record that matches as it stands; a whole matching stderr record is written only afterwards.
        val file = files.newFile().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P boom \n") }
        val source = TextProfileLaneLogSource(file, criProfile, { true }, quietReleaseMs = 60_000L) { file.lastModified() + 10L }
        val watcher = LaneLogWatcher(source, { true }, heldRecordGraceMs = 1_000L) { source.length() }

        val later = kotlin.concurrent.thread {
            Thread.sleep(300)
            file.appendText("2024-01-01T00:00:00.300000000Z stderr F boom later\n")
        }
        try {
            // Only the open stdout record can decide, and it never ends: no verdict, never the later stderr record's match.
            val absence = assertFailsWith<IllegalStateException> { watcher.ensureAbsent("boom", null, 0L, 100) }
            assertEquals(UNSETTLED_LOG_RECORD_REASON, absence.message)
        } finally {
            later.join()
        }
    }

    @Test
    fun stoppingDuringGraceNeverTurnsAPartialCriRecordIntoAMatch() = runBlocking<Unit> {
        val file = files.newFile().also { it.writeText("2024-01-01T00:00:00.000000000Z stdout P unfinished match\n") }
        var recording = true
        val reader = TextProfileLaneLogSource(file, criProfile, { recording })
        var heldReads = 0
        val source = object : LaneLogSource by reader {
            override fun readRowsIncludingHeld(fromOffset: Long, maxBytes: Int, firstEntryId: Int): LogChunk =
                reader.readRowsIncludingHeld(fromOffset, maxBytes, firstEntryId).also {
                    if (it.rows.any { row -> row.held } && ++heldReads == 2) recording = false
                }
        }
        val watcher = LaneLogWatcher(source, { recording }) { file.length() }

        assertIs<LogWaitResult.TimedOut>(watcher.waitFor("unfinished", null, 0L, 0L))
        assertFalse(recording)
        assertIs<LogAbsentResult.Absent>(watcher.ensureAbsent("unfinished", null, 0L, 0L))
        assertTrue(watcher.readSince(0L, 1, null, null).rows.single().msg.contains("unfinished"))
    }
}
