package com.indagium.ui

import com.indagium.capture.CaptureRange
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.StreamCutSupport
import com.indagium.capture.StreamRecord
import com.indagium.capture.StreamRecordIndex
import com.indagium.capture.UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.LogRecordMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val STARTED = 1_000_000L
private const val MINUTE = 60_000L
private const val SECOND = 1_000L

/** How a popover choice becomes records: pure, against a hand-built index (records one second apart from the start, unless stated). */
class StreamSnapshotPlanTest {
    private fun manifest(
        cursor: Long? = null,
        ended: Long? = null,
        videoStart: Long? = null,
        cursorByte: Long? = null,
    ) = StreamCaptureManifest(
        kind = StreamCaptureKind.SCRIPT, title = "Plan", profileJson = "{}", recordingFileName = "plan.log", startedEpochMs = STARTED,
        endedEpochMs = ended, state = if (ended == null) StreamCaptureState.RECORDING else StreamCaptureState.STOPPED,
        videoStartEpochMs = videoStart, saveCursorEpochMs = cursor, saveCursorByte = cursorByte,
    )

    /** One record per entry of [secondsAfterStart], each one line long, line numbers 1, 2, 3 … */
    private fun index(vararg secondsAfterStart: Long, support: StreamCutSupport = StreamCutSupport.PARTIAL): StreamRecordIndex {
        val records = secondsAfterStart.mapIndexed { position, seconds ->
            StreamRecord(position * 10L, position * 10L + 10, STARTED + seconds * SECOND, position + 1L)
        }
        return StreamRecordIndex.of(records, cutSupport = support)
    }

    private fun context(
        index: StreamRecordIndex,
        manifest: StreamCaptureManifest = manifest(ended = STARTED + 100 * SECOND),
        live: Boolean = false,
        now: Long = STARTED + 100 * SECOND,
        playheadVideoMs: Long? = null,
        selection: StreamSelectedRows = StreamSelectedRows(null, null),
        dlt: Boolean = false,
    ) = StreamSnapshotContext(manifest, index, live, now, playheadVideoMs, selection, dlt)

    private fun plan(choice: StreamSnapshotChoice, context: StreamSnapshotContext): StreamSnapshotPlan =
        assertIs<StreamSnapshotPlan>(resolveStreamSnapshot(choice, context))

    private fun refusal(choice: StreamSnapshotChoice, context: StreamSnapshotContext): String =
        assertIs<StreamSnapshotRefusal>(resolveStreamSnapshot(choice, context)).message

    @Test
    fun allSavesAStoppedRecordingVerbatimAndALiveOneAsACut() {
        val index = index(0, 1, 2)
        val stopped = plan(StreamSnapshotChoice(SnapshotRangeChoice.ALL), context(index))
        assertEquals(CaptureRange.ALL, stopped.range)
        assertNull(stopped.records)

        val live = plan(StreamSnapshotChoice(SnapshotRangeChoice.ALL), context(index, live = true))
        assertEquals(0..2, live.records)
        assertEquals("Nothing to save in this range", refusal(StreamSnapshotChoice(SnapshotRangeChoice.ALL), context(index(), live = true)))
    }

    @Test
    fun scriptDltWithMissingOrMixedClockAnchorsCanOnlyBeSavedWhole() {
        val window = STARTED..STARTED + SECOND
        val withoutAnchor = index(-102, -101).onScriptDltHostClock(window, firstOutputEpochMs = null)
        val mixed = index(-100, 0).onScriptDltHostClock(window, firstOutputEpochMs = STARTED)
        for (unmapped in listOf(withoutAnchor, mixed)) {
            assertEquals(
                UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE,
                refusal(StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), context(unmapped, dlt = true)),
            )
            assertNull(plan(StreamSnapshotChoice(SnapshotRangeChoice.ALL), context(unmapped, dlt = true)).records)
        }
    }

    @Test
    fun aRangeThatReachesTheCapturesStartOrEndTakesTheFramesADeviceClockAFewSecondsOffPutOutsideIt() {
        // One frame every second of a 60.4 s capture, on a device whose clock is 3 s behind or ahead.
        val ended = STARTED + MINUTE + 400
        val stopped = manifest(ended = ended, videoStart = STARTED)

        fun recorded(skew: Long) = StreamRecordIndex.of(
            (0L until 60L).map { StreamRecord(it * 10, it * 10 + 10, STARTED + it * SECOND + 500 + skew, null) },
        ).onScriptDltHostClock(STARTED..ended, firstOutputEpochMs = STARTED + 500)

        fun explicit(start: Long, end: Long) = StreamSnapshotChoice(SnapshotRangeChoice.EXPLICIT, explicitStartMs = start, explicitEndMs = end)
        for (skew in listOf(-3 * SECOND, 0L, 3 * SECOND)) {
            val index = recorded(skew)
            assertEquals(0L, index.dltClockOffsetMs)
            val closed = context(index, stopped, dlt = true)
            assertEquals(0..59, plan(explicit(0, MINUTE), closed).records, "typed as 00:00 to 01:00, clock $skew ms off")
            assertEquals(0..59, plan(StreamSnapshotChoice(SnapshotRangeChoice.START_TO_PLAYHEAD), closed).records, "$skew")
            val live = context(index, manifest(), live = true, now = ended, dlt = true)
            assertEquals(0..59, plan(StreamSnapshotChoice(SnapshotRangeChoice.START_TO_PLAYHEAD), live).records, "live, $skew")
            val atTheEnd = context(index, stopped, playheadVideoMs = MINUTE + 400, dlt = true)
            for (range in listOf(SnapshotRangeChoice.LAST_MINUTES, SnapshotRangeChoice.SINCE_SAVE, SnapshotRangeChoice.AROUND_PLAYHEAD)) {
                assertEquals(0..59, plan(StreamSnapshotChoice(range), atTheEnd).records, "$range, $skew")
            }
        }
        // An edge inside the capture stays exact, and so does every edge of a recording whose times are this computer's own.
        val exact = context(recorded(0), stopped, dlt = true)
        assertEquals(10..19, plan(explicit(10 * SECOND, 20 * SECOND), exact).records)
        val text = context(index(-1, 0, 30, 61), manifest(ended = ended))
        assertEquals(1..2, plan(explicit(0, MINUTE), text).records)
    }

    @Test
    fun aDeviceClockAFewSecondsOffCountsAsTheCaptureClockAndALaterFrameMayArriveFasterThanTheFirst() {
        val now = STARTED + MINUTE
        val times = (1_000L..MINUTE step 100L).toList()

        fun recorded(shift: Long) = StreamRecordIndex.of(
            times.mapIndexed { position, time -> StreamRecord(position * 10L, position * 10L + 10, STARTED + time + shift, null) },
        )
        for (skew in listOf(-4_000L, -1_500L, -200L, 0L, 200L, 1_500L, 4_000L)) {
            val mapped = recorded(skew).onScriptDltHostClock(STARTED..now, firstOutputEpochMs = STARTED + 1_000L)
            assertEquals(0L, mapped.dltClockOffsetMs, "a clock $skew ms off")
            val all = plan(StreamSnapshotChoice(SnapshotRangeChoice.ALL), context(mapped, manifest(), live = true, now = now, dlt = true))
            assertEquals(0 until mapped.size, all.records)
        }
        // Every frame is from before the start: the exact shift is known, and it aligns the video better than the tolerance.
        val behind = index(-3, -2).onScriptDltHostClock(STARTED..now, firstOutputEpochMs = STARTED + 500L)
        assertEquals(3_500L, behind.dltClockOffsetMs)
        // A clock an hour off is shifted. Its first frame took 300 ms to arrive and the newest came at once, so that one lands after now.
        val hour = 60 * MINUTE
        val shifted = recorded(hour).onScriptDltHostClock(STARTED..now, firstOutputEpochMs = STARTED + 1_300L)
        assertEquals(300L - hour, shifted.dltClockOffsetMs)
        // Half a minute is no clock error this app can tell from mixed clocks.
        assertNull(recorded(MINUTE / 2).onScriptDltHostClock(STARTED..now, firstOutputEpochMs = STARTED + 1_000L).dltClockOffsetMs)
    }

    @Test
    fun lastMinutesCountBackFromNowWhileLiveAndNameTheRangeByItsMinutes() {
        val index = index(0, 60, 120, 180, 240, 300)
        val now = STARTED + 300 * SECOND
        val live = context(index, manifest(), live = true, now = now)

        val five = plan(StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES, customMinutes = 5), live)
        assertEquals(CaptureRange.LAST_FIVE, five.range)
        assertEquals(0..5, five.records)
        val two = plan(StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES, customMinutes = 2), live)
        assertEquals(CaptureRange.CUSTOM, two.range)
        assertEquals(3..5, two.records)
        assertEquals(CaptureRange.LAST_TEN, plan(StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES, customMinutes = 10), live).range)
        assertEquals("Enter a positive number of minutes", refusal(StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES, customMinutes = 0), live))
    }

    @Test
    fun lastMinutesOfAStoppedRecordingWithAVideoStopAtThePlayhead() {
        val index = index(0, 60, 120, 180, 240, 300)
        // The video starts with the recording; its playhead is at 3 minutes.
        val stopped = context(
            index, manifest(ended = STARTED + 300 * SECOND, videoStart = STARTED), playheadVideoMs = 3 * MINUTE,
        )

        val plan = plan(StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES, customMinutes = 2), stopped)

        assertEquals(1..3, plan.records, "minutes 1 to 3 around the playhead, not the end of the recording")
    }

    @Test
    fun sinceLastSaveContinuesAfterTheCursorAndTakesEverythingWithoutOne() {
        val index = index(0, 1, 2, 3, 4)
        val choice = StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE)

        val first = plan(choice, context(index, manifest(cursor = null), live = true))
        assertEquals(CaptureRange.SINCE_SAVE, first.range)
        assertEquals(0..4, first.records)
        assertEquals(3..4, plan(choice, context(index, manifest(cursor = STARTED + 2 * SECOND), live = true)).records)
        assertEquals("Nothing to save in this range", refusal(choice, context(index, manifest(cursor = STARTED + 4 * SECOND), live = true)))
    }

    @Test
    fun sinceLastSaveMapsLegacyScriptDltTimeCursorsAndStillPrefersBytes() {
        val choice = StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE)
        val end = STARTED + 10 * SECOND
        val firstOutput = STARTED + SECOND
        for (device in listOf(-100L, 100L)) {
            val mapped = index(device, device + 1, device + 2).onScriptDltHostClock(STARTED..end, firstOutput)
            val legacy = manifest(cursor = STARTED + (device + 1) * SECOND, ended = end)
            assertEquals(2..2, plan(choice, context(mapped, legacy, dlt = true)).records)
            val host = legacy.copy(saveCursorEpochMs = firstOutput + SECOND)
            assertEquals(2..2, plan(choice, context(mapped, host, dlt = true)).records)
            val withBytes = legacy.copy(saveCursorByte = 10L)
            assertEquals(1..2, plan(choice, context(mapped, withBytes, dlt = true)).records)
            val invalid = legacy.copy(saveCursorEpochMs = STARTED + 500 * SECOND)
            assertTrue(refusal(choice, context(mapped, invalid, dlt = true)).contains("last save time"))
        }
    }

    @Test
    fun sinceLastSaveWithAByteCursorResumesAtTheNextRecordEvenWhenItSharesTheSavedRecordsTime() {
        // Every record was received in the same millisecond; the cursor sits after the second one (record bytes are 10 per record).
        val index = index(0, 0, 0, 0, 0)
        val choice = StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE)
        val resumed = manifest(cursor = STARTED, cursorByte = 20)

        assertEquals(2..4, plan(choice, context(index, resumed, live = true)).records)
        // Without the byte cursor the time rule skips all of them: the old behaviour a manifest from before the byte cursor keeps.
        assertEquals("Nothing to save in this range", refusal(choice, context(index, manifest(cursor = STARTED), live = true)))
        assertEquals("Nothing to save in this range", refusal(choice, context(index, manifest(cursor = STARTED, cursorByte = 50), live = true)))
    }

    @Test
    fun sinceLastSaveWithAByteCursorStillStopsAtThePlayheadOfAStoppedRecording() {
        val index = index(0, 10, 20, 30, 40, 50)
        val stopped = manifest(ended = STARTED + 60 * SECOND, videoStart = STARTED, cursorByte = 10)
        val choice = StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE)

        assertEquals(1..2, plan(choice, context(index, stopped, playheadVideoMs = 25 * SECOND)).records)
        assertEquals(1..5, plan(choice, context(index, stopped)).records)
    }

    @Test
    fun anExplicitWindowIsInclusiveAtBothEndsAndCountsFromTheRecordingStart() {
        val index = index(0, 10, 20, 30, 40)
        val choice = StreamSnapshotChoice(SnapshotRangeChoice.EXPLICIT, explicitStartMs = 10 * SECOND, explicitEndMs = 30 * SECOND)

        val plan = plan(choice, context(index))

        assertEquals(CaptureRange.EXPLICIT, plan.range)
        assertEquals(1..3, plan.records)
        assertEquals(
            "Enter a non-empty range inside the capture duration.",
            refusal(choice.copy(explicitStartMs = 30 * SECOND, explicitEndMs = 30 * SECOND), context(index)),
        )
        assertEquals(
            "Enter a non-empty range inside the capture duration.",
            refusal(choice.copy(explicitStartMs = null), context(index)),
        )
    }

    @Test
    fun aroundThePlayheadAndStartToPlayheadUseThePlayheadsElapsedTime() {
        val index = index(0, 10, 20, 30, 40, 50)
        val context = context(index, manifest(ended = STARTED + 60 * SECOND, videoStart = STARTED - 5 * SECOND), playheadVideoMs = 25 * SECOND)
        // The video started 5 s before the recording: its 25 s mark is 20 s into the recording.

        val around = plan(StreamSnapshotChoice(SnapshotRangeChoice.AROUND_PLAYHEAD, beforeMs = 11 * SECOND, afterMs = 11 * SECOND), context)
        val toPlayhead = plan(StreamSnapshotChoice(SnapshotRangeChoice.START_TO_PLAYHEAD, offsetMs = 10 * SECOND), context)

        assertEquals(CaptureRange.EXPLICIT, around.range)
        assertEquals(1..3, around.records)
        assertEquals(0..3, toPlayhead.records)
    }

    @Test
    fun aRecordingThatCanOnlyBeSavedWholeRefusesEverythingButAllAndALiveSave() {
        val index = index(0, 1, 2, support = StreamCutSupport.ALL_ONLY)

        assertNull(plan(StreamSnapshotChoice(SnapshotRangeChoice.ALL), context(index)).records)
        assertEquals("This format can only be saved whole", refusal(StreamSnapshotChoice(SnapshotRangeChoice.LAST_MINUTES), context(index)))
        assertEquals("This format can be saved when the capture stops", refusal(StreamSnapshotChoice(SnapshotRangeChoice.ALL), context(index, live = true)))
    }

    @Test
    fun aTextSelectionSavesTheRecordsOfItsFirstAndLastSourceLine() {
        val index = index(0, 1, 2, 3, 4)
        val selection = StreamSelectedRows(firstLine = 4, lastLine = 2)

        val plan = plan(StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), context(index, selection = selection))

        assertEquals(CaptureRange.SELECTION, plan.range)
        assertEquals(1..3, plan.records)
        val none = StreamSelectedRows(null, null)
        assertEquals("Nothing to save in this range", refusal(StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), context(index, selection = none)))
        val outside = StreamSelectedRows(firstLine = 99, lastLine = 99)
        assertEquals("Nothing to save in this range", refusal(StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), context(index, selection = outside)))
    }

    @Test
    fun aDltSelectionSavesExactlyTheSelectedFramesEvenWhenOthersShareTheirMillisecond() {
        // Frames 1..3 were all received in the same millisecond; only frame 2 is selected.
        val index = index(0, 10, 10, 10, 40)
        val selection = StreamSelectedRows(null, null, firstFrame = 2, lastFrame = 2)

        val plan = plan(StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), context(index, selection = selection, dlt = true))

        assertEquals(2..2, plan.records)
        val none = StreamSelectedRows(null, null)
        val nothing = refusal(StreamSnapshotChoice(SnapshotRangeChoice.SELECTION), context(index, selection = none, dlt = true))
        assertEquals("Nothing to save in this range", nothing)
    }

    @Test
    fun selectedDltRowsAreReadAsFrameOrdinalsNotCountingTheSkippedBytesRows() {
        fun frame(id: Int) = LogEntry(id, "", LogLevel.I, "APP", "frame $id", dltEcuId = "ECU1")

        fun skipped(id: Int) = LogEntry(id, "", LogLevel.W, "RAW", "skipped")
        // Frame rows 1, 3, 4, 6 are frames 0, 1, 2, 3; rows 2 and 5 stand for bytes the parser skipped.
        val rows = listOf(frame(1), skipped(2), frame(3), frame(4), skipped(5), frame(6))

        val selected = streamSelectedRows(rows, setOf(4, 6, 5), dlt = true)

        assertEquals(2, selected.firstFrame)
        assertEquals(3, selected.lastFrame)
        assertNull(streamSelectedRows(rows, setOf(2, 5), dlt = true).firstFrame, "a skipped-bytes row is no frame")
        assertEquals(StreamSelectionState.AVAILABLE, streamSelectionState(rows, setOf(3), dlt = true))
        assertEquals(StreamSelectionState.NOTHING_SELECTED, streamSelectionState(rows, setOf(5), dlt = true))
    }

    @Test
    fun selectedRowsAreReadFromTheirSourceLines() {
        fun row(id: Int, line: Long?) = LogEntry(id, "", LogLevel.I, "T", "m$id", recordMetadata = line?.let { LogRecordMetadata(sourceStartLine = it) })
        val rows = listOf(row(1, 1), row(2, 4), row(3, 7), row(4, null))

        val selected = streamSelectedRows(rows, setOf(3, 2, 4), dlt = false)

        assertEquals(4L, selected.firstLine)
        assertEquals(7L, selected.lastLine)
        assertNull(selected.firstFrame)
        assertEquals(StreamSelectionState.AVAILABLE, streamSelectionState(rows, setOf(2), dlt = false))
        assertEquals(StreamSelectionState.NOTHING_SELECTED, streamSelectionState(rows, emptySet(), dlt = false))
        val logcatRows = listOf(row(1, null), row(2, null))
        assertEquals(StreamSelectionState.NEEDS_SOURCE_LINES, streamSelectionState(logcatRows, setOf(1), dlt = false))
        assertTrue(streamSelectedRows(rows, emptySet(), dlt = false).firstLine == null)
    }

    @Test
    fun aSelectedRawRowAmongTheHeaderLinesAddsNothingToTheSelection() {
        fun row(id: Int, line: Long) = LogEntry(id, "", LogLevel.I, "T", "m$id", recordMetadata = LogRecordMetadata(sourceStartLine = line))
        // Line 1 is a raw row the parser keeps before the CSV header on line 2; the records start on lines 3 and 4.
        val rows = listOf(row(1, 1), row(2, 3), row(3, 4))

        val selected = streamSelectedRows(rows, setOf(1, 3), dlt = false, firstRecordLine = 3L)

        // Every cut starts with the header lines anyway: the selection is the data row, which maps to a record.
        assertEquals(4L, selected.firstLine)
        assertEquals(4L, selected.lastLine)
        assertNull(streamSelectedRows(rows, setOf(1), dlt = false, firstRecordLine = 3L).firstLine, "the raw row alone selects no record")
    }

    @Test
    fun aSelectionOfOnlyHeaderLinesOffersNothingToSave() {
        fun row(id: Int, line: Long) = LogEntry(id, "", LogLevel.I, "T", "m$id", recordMetadata = LogRecordMetadata(sourceStartLine = line))
        // Line 1 is a raw row before the CSV header on line 2: the records start on line 3.
        val rows = listOf(row(1, 1), row(2, 3))

        assertEquals(StreamSelectionState.NOTHING_SELECTED, streamSelectionState(rows, setOf(1), dlt = false, firstRecordLine = 3L))
        assertEquals(StreamSelectionState.AVAILABLE, streamSelectionState(rows, setOf(1, 2), dlt = false, firstRecordLine = 3L))
    }

    @Test
    fun anOpenPopoverKeepsLookingUntilALiveRecordingsVideoArrives() {
        fun options(
            live: Boolean,
            videoAvailable: Boolean,
            videoPossible: Boolean = true,
            provisional: Boolean = false,
            videoStarting: Boolean = false,
        ) = StreamSnapshotOptions(
            manifest = manifest(ended = null, videoStart = null), live = live, cutSupport = StreamCutSupport.PARTIAL,
            videoAvailable = videoAvailable, videoIsMp4 = false, videoPossible = videoPossible, dlt = false, endEpochMs = null,
            provisional = provisional, videoStarting = videoStarting,
        )

        // The video script named its file but has not written it (or its start time) yet: Include video must still become available.
        assertFalse(streamSnapshotOptionsSettled(options(live = true, videoAvailable = false), tailing = true))
        assertTrue(streamSnapshotOptionsSettled(options(live = true, videoAvailable = true), tailing = true))
        assertTrue(streamSnapshotOptionsSettled(options(live = true, videoAvailable = false, videoPossible = false), tailing = true))
        // Opened before the video script started: the manifest does not name a video yet, but one is coming.
        assertFalse(
            streamSnapshotOptionsSettled(options(live = true, videoAvailable = false, videoPossible = false, videoStarting = true), tailing = true),
        )
        assertTrue(streamSnapshotOptionsSettled(options(live = false, videoAvailable = false), tailing = false), "a stopped one never gets one")
        assertFalse(streamSnapshotOptionsSettled(options(live = true, videoAvailable = true, provisional = true), tailing = true))
        assertFalse(streamSnapshotOptionsSettled(null, tailing = true))
        assertTrue(streamSnapshotOptionsSettled(null, tailing = false))
    }

    @Test
    fun anMp4WhoseScriptEndedIsNotPromisedForAfterStop() {
        fun options(videoLive: Boolean) = StreamSnapshotOptions(
            manifest = manifest(ended = null, videoStart = STARTED), live = true, cutSupport = StreamCutSupport.PARTIAL,
            videoAvailable = true, videoIsMp4 = true, videoPossible = true, dlt = false, endEpochMs = null, videoLive = videoLive,
        )
        assertTrue(streamVideoWaitsForStop(options(videoLive = true)), "a running MP4 has no index yet")
        assertFalse(streamVideoWaitsForStop(options(videoLive = false)), "the script finished the MP4 while the log goes on: it is cut now")
        // An open popover keeps looking while the hint shows, so it goes when the script finishes the MP4.
        assertFalse(streamSnapshotOptionsSettled(options(videoLive = true), tailing = true))
        assertTrue(streamSnapshotOptionsSettled(options(videoLive = false), tailing = true))
    }

    @Test
    fun thePopoverMeasuresPlayheadRangesFromTheOpenVideosPosition() {
        // A stopped ten-minute recording whose video starts with it, played to minute 2.
        val options = StreamSnapshotOptions(
            manifest = manifest(ended = STARTED + 10 * MINUTE, videoStart = STARTED), live = false, cutSupport = StreamCutSupport.PARTIAL,
            videoAvailable = true, videoIsMp4 = false, videoPossible = true, dlt = false, endEpochMs = STARTED + 10 * MINUTE,
        )
        val form = StreamSnapshotForm().apply {
            range = SnapshotRangeChoice.AROUND_PLAYHEAD
            beforeMinutesText = "0"
            afterMinutesText = "3"
        }
        val playhead = streamPlayheadElapsedMs(options, playheadVideoMs = 2 * 60_000L)
        val duration = streamDurationMs(options)

        assertEquals(2 * 60_000L, playhead)
        // Forward only from the playhead: valid there, though it would start at the end were the playhead taken at the end.
        assertTrue(streamWindowValid(form, duration, playhead))
        assertEquals(2 * 60_000L to 5 * 60_000L, streamWindowBounds(form, duration, playhead))
        assertFalse(streamWindowValid(form, duration, duration))
        // Without an open video the playhead is the end, as the save takes it.
        assertEquals(duration, streamPlayheadElapsedMs(options, playheadVideoMs = null))
    }

    @Test
    fun selectedRowsAreFoundByIdWhenIdsHaveGapsAndIgnoredWhenNoRowHasThem() {
        fun row(id: Int, line: Long) = LogEntry(id, "", LogLevel.I, "T", "m$id", recordMetadata = LogRecordMetadata(sourceStartLine = line))
        // Ids rise but skip (marker rows, a trimmed start), so an id is not its position.
        val rows = listOf(row(5, 10), row(9, 20), row(10, 30), row(40, 90), row(41, 95))

        val selected = streamSelectedRows(rows, setOf(41, 9, 7, 1_000), dlt = false)

        assertEquals(20L, selected.firstLine)
        assertEquals(95L, selected.lastLine)
        assertNull(streamSelectedRows(rows, setOf(6, 39), dlt = false).firstLine, "ids no row has select nothing")
    }
}
