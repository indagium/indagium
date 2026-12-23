package com.indagium

import com.indagium.capture.CaptureRange
import com.indagium.capture.StreamCutSupport
import com.indagium.capture.StreamRangeWindow
import com.indagium.capture.StreamRecord
import com.indagium.capture.StreamRecordIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("MagicNumber")
class StreamRecordIndexTest {
    private val minute = 60_000L

    /** Five one-byte-per-line records received at minutes 0, 3, 6, 9 and 12. */
    private val index = indexAt(0, 3, 6, 9, 12)
    private val window = StreamRangeWindow(endEpochMs = 12 * minute)

    @Test
    fun allSelectsEveryRecord() {
        assertEquals(0..4, index.recordsForRange(CaptureRange.ALL, window))
    }

    @Test
    fun lastFiveAndLastTenCountBackFromTheWindowEnd() {
        // 12 - 5 = 7 minutes: records at 9 and 12.
        assertEquals(3..4, index.recordsForRange(CaptureRange.LAST_FIVE, window))
        // 12 - 10 = 2 minutes: everything but the first record.
        assertEquals(1..4, index.recordsForRange(CaptureRange.LAST_TEN, window))
        // A record exactly on the boundary counts.
        assertEquals(3..4, index.recordsForRange(CaptureRange.LAST_FIVE, StreamRangeWindow(endEpochMs = 14 * minute)))
        assertNull(index.recordsForRange(CaptureRange.LAST_FIVE, StreamRangeWindow(endEpochMs = 30 * minute)))
    }

    @Test
    fun customUsesItsOwnMinutesAndRejectsLessThanOne() {
        assertEquals(4..4, index.recordsForRange(CaptureRange.CUSTOM, window.copy(customMinutes = 1)))
        assertEquals(3..4, index.recordsForRange(CaptureRange.CUSTOM, window.copy(customMinutes = 3)))
        assertFailsWith<IllegalArgumentException> { index.recordsForRange(CaptureRange.CUSTOM, window.copy(customMinutes = 0)) }
        assertFailsWith<IllegalArgumentException> { index.recordsForRange(CaptureRange.CUSTOM, window.copy(customMinutes = -4)) }
        // The minutes only matter for CUSTOM.
        assertEquals(0..4, index.recordsForRange(CaptureRange.ALL, window.copy(customMinutes = 0)))
    }

    @Test
    fun sinceSaveTakesRecordsStrictlyAfterTheCursor() {
        assertEquals(3..4, index.recordsForRange(CaptureRange.SINCE_SAVE, window.copy(sinceEpochMs = 6 * minute)))
        assertEquals(2..4, index.recordsForRange(CaptureRange.SINCE_SAVE, window.copy(sinceEpochMs = 6 * minute - 1)))
        assertNull(index.recordsForRange(CaptureRange.SINCE_SAVE, window.copy(sinceEpochMs = 12 * minute)))
    }

    @Test
    fun recordsFromAByteStartAtTheFirstRecordBeginningThereWhateverTheirTimes() {
        // indexAt: record i spans bytes [2i+1, 2i+2); every record below shares minute 5.
        val shared = indexAt(5, 5, 5, 5)
        assertEquals(0..3, shared.recordsFromByte(0, Long.MAX_VALUE))
        assertEquals(2..3, shared.recordsFromByte(5, Long.MAX_VALUE))
        assertEquals(2..3, shared.recordsFromByte(4, Long.MAX_VALUE))
        assertNull(shared.recordsFromByte(8, Long.MAX_VALUE))
        // The time bound ends the range like the playhead cut-off does.
        assertEquals(1..2, index.recordsFromByte(3, 6 * minute))
        assertNull(index.recordsFromByte(7, 6 * minute))
        assertNull(StreamRecordIndex.of(emptyList()).recordsFromByte(0, Long.MAX_VALUE))
    }

    @Test
    fun sinceSaveWithoutACursorTakesEverything() {
        assertEquals(0..4, index.recordsForRange(CaptureRange.SINCE_SAVE, window))
    }

    @Test
    fun selectionIsClampedToTheValidIndices() {
        assertEquals(1..2, index.recordsForRange(CaptureRange.SELECTION, window.copy(selectedRecords = 1..2)))
        assertEquals(2..4, index.recordsForRange(CaptureRange.SELECTION, window.copy(selectedRecords = 2..99)))
        assertEquals(0..1, index.recordsForRange(CaptureRange.SELECTION, window.copy(selectedRecords = -3..1)))
        assertEquals(0..4, index.recordsForRange(CaptureRange.SELECTION, window.copy(selectedRecords = -3..99)))
    }

    @Test
    fun selectionOutOfRangeOrAbsentSelectsNothing() {
        assertNull(index.recordsForRange(CaptureRange.SELECTION, window.copy(selectedRecords = 5..9)))
        assertNull(index.recordsForRange(CaptureRange.SELECTION, window.copy(selectedRecords = -9..-1)))
        assertNull(index.recordsForRange(CaptureRange.SELECTION, window.copy(selectedRecords = IntRange(3, 1))))
        assertNull(index.recordsForRange(CaptureRange.SELECTION, window))
    }

    @Test
    fun explicitIsInclusiveOnBothBounds() {
        val span = window.copy(explicitStartEpochMs = 3 * minute, explicitEndEpochMs = 9 * minute)
        assertEquals(1..3, index.recordsForRange(CaptureRange.EXPLICIT, span))
        val between = window.copy(explicitStartEpochMs = 4 * minute, explicitEndEpochMs = 5 * minute)
        assertNull(index.recordsForRange(CaptureRange.EXPLICIT, between))
        val single = window.copy(explicitStartEpochMs = 6 * minute, explicitEndEpochMs = 6 * minute)
        assertEquals(2..2, index.recordsForRange(CaptureRange.EXPLICIT, single))
    }

    @Test
    fun explicitWithAMissingBoundSelectsNothing() {
        assertNull(index.recordsForRange(CaptureRange.EXPLICIT, window.copy(explicitStartEpochMs = 0)))
        assertNull(index.recordsForRange(CaptureRange.EXPLICIT, window.copy(explicitEndEpochMs = 99 * minute)))
        assertNull(index.recordsForRange(CaptureRange.EXPLICIT, window))
    }

    @Test
    fun anEmptyIndexSelectsNothingForEveryRange() {
        val empty = StreamRecordIndex.of(emptyList())
        assertEquals(0, empty.size)
        assertTrue(empty.ascending)
        val full = window.copy(
            selectedRecords = 0..3, sinceEpochMs = 0, explicitStartEpochMs = 0, explicitEndEpochMs = 99 * minute,
        )
        CaptureRange.entries.forEach { assertNull(empty.recordsForRange(it, full), it.name) }
        assertNull(empty.recordIndexForLine(1))
    }

    @Test
    fun anAllOnlyIndexAnswersOnlyAll() {
        val allOnly = StreamRecordIndex.of(index.records(), cutSupport = StreamCutSupport.ALL_ONLY)
        val full = window.copy(
            selectedRecords = 0..3, sinceEpochMs = 0, explicitStartEpochMs = 0, explicitEndEpochMs = 99 * minute,
        )
        assertEquals(StreamCutSupport.ALL_ONLY, allOnly.cutSupport)
        assertEquals(0..4, allOnly.recordsForRange(CaptureRange.ALL, full))
        CaptureRange.entries.filter { it != CaptureRange.ALL }.forEach { assertNull(allOnly.recordsForRange(it, full), it.name) }
    }

    @Test
    fun aNonAscendingIndexFallsBackToALinearScan() {
        val unordered = StreamRecordIndex.of(
            listOf(100L, 300L, 200L, 400L, 150L).mapIndexed { i, time -> StreamRecord(i * 2L, i * 2L + 2, time, null) },
        )
        assertFalse(unordered.ascending)
        val span = StreamRangeWindow(endEpochMs = 400, explicitStartEpochMs = 150, explicitEndEpochMs = 250)
        // 200 (index 2) through 150 (index 4): the contiguous range from the first to the last qualifying record.
        assertEquals(2..4, unordered.recordsForRange(CaptureRange.EXPLICIT, span))
        assertEquals(1..4, unordered.recordsForRange(CaptureRange.SINCE_SAVE, StreamRangeWindow(endEpochMs = 400, sinceEpochMs = 100)))
        assertNull(unordered.recordsForRange(CaptureRange.SINCE_SAVE, StreamRangeWindow(endEpochMs = 400, sinceEpochMs = 400)))
        // The highest index received at or before the time, not the latest time.
        assertEquals(4, unordered.lastSavedUpTo(160))
        assertEquals(0, unordered.lastSavedUpTo(120))
        assertNull(unordered.lastSavedUpTo(99))
    }

    @Test
    fun aCutUpToATimeBinarySearchesAnAscendingIndex() {
        assertTrue(index.ascending)
        assertNull(index.lastSavedUpTo(-1))
        assertEquals(0, index.lastSavedUpTo(0))
        assertEquals(1, index.lastSavedUpTo(5 * minute))
        assertEquals(2, index.lastSavedUpTo(6 * minute))
        assertEquals(4, index.lastSavedUpTo(Long.MAX_VALUE))
    }

    @Test
    fun equalTimesStayAscendingAndSelectTogether() {
        val flat = indexAt(5, 5, 5)
        assertTrue(flat.ascending)
        val span = window.copy(explicitStartEpochMs = 5 * minute, explicitEndEpochMs = 5 * minute)
        assertEquals(0..2, flat.recordsForRange(CaptureRange.EXPLICIT, span))
        assertEquals(2, flat.lastSavedUpTo(5 * minute))
    }

    @Test
    fun recordHandsBackWhatTheIndexWasBuiltFrom() {
        assertEquals(StreamRecord(3, 4, 3 * minute, null), index.record(1))
        assertEquals(5, index.size)
        assertFailsWith<IllegalArgumentException> { index.record(5) }
        assertFailsWith<IllegalArgumentException> { index.record(-1) }
    }

    @Test
    fun recordIndexForLineFindsTheRecordThatContainsIt() {
        val text = StreamRecordIndex.of(
            listOf(
                StreamRecord(0, 10, 1, 2),
                StreamRecord(10, 30, 2, 5),
                StreamRecord(30, 40, 3, 9),
            ),
            lastLine = 11,
        )
        assertNull(text.recordIndexForLine(1))
        assertEquals(0, text.recordIndexForLine(2))
        assertEquals(0, text.recordIndexForLine(4))
        assertEquals(1, text.recordIndexForLine(5))
        assertEquals(1, text.recordIndexForLine(8))
        assertEquals(2, text.recordIndexForLine(9))
        assertEquals(2, text.recordIndexForLine(11))
        assertNull(text.recordIndexForLine(12))
        // A binary index has no lines.
        assertNull(indexWithoutLines().recordIndexForLine(1))
    }

    private fun indexAt(vararg minutes: Long): StreamRecordIndex = StreamRecordIndex.of(
        minutes.mapIndexed { i, at -> StreamRecord(i * 2L + 1, i * 2L + 2, at * minute, null) },
    )

    private fun indexWithoutLines() = StreamRecordIndex.of(listOf(StreamRecord(0, 4, 1, null)))

    private fun StreamRecordIndex.records(): List<StreamRecord> = (0 until size).map { record(it) }

    /** The last record a cut from the start of the file takes when nothing received after [epochMs] may be saved. */
    private fun StreamRecordIndex.lastSavedUpTo(epochMs: Long): Int? = recordsFromByte(0, epochMs)?.last

    @Test
    fun aRecordThatGrewPastTheSaveCursorIsSavedAgainWhole() {
        // A live save took record 0 as bytes [0, 10); continuation lines have made it [0, 16) since.
        val grown = StreamRecordIndex.of(listOf(StreamRecord(0, 16, 1L, 1), StreamRecord(16, 20, 2L, 4)), lastLine = 4)

        assertEquals(0..1, grown.recordsFromByte(10, Long.MAX_VALUE))
        assertEquals(1..1, grown.recordsFromByte(16, Long.MAX_VALUE))
    }
}
