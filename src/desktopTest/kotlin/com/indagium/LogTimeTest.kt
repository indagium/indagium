package com.indagium

import com.indagium.model.LogEntry
import com.indagium.model.LogItem
import com.indagium.model.LogLevel
import com.indagium.ui.widestVisibleTimeDeltaMagnitudeMs
import com.indagium.utils.LogTimelinePoint
import com.indagium.utils.TS_UNKNOWN
import com.indagium.utils.deltaAnchorId
import com.indagium.utils.deltaMillis
import com.indagium.utils.elapsedMillisOfDay
import com.indagium.utils.formatDelta
import com.indagium.utils.formatDuration
import com.indagium.utils.formatSignedDelta
import com.indagium.utils.parseMillisOfDay
import com.indagium.utils.unrollLogTimeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LogTimeTest {
    // Only ts matters for these fixtures, everything else is a filler value.
    private fun rowsWithTs(vararg ts: String): List<LogItem> =
        ts.mapIndexed { i, t -> LogItem.Row(LogEntry(i + 1, t, LogLevel.I, "Tag", "msg"), 0) }

    @Test
    fun parsesAValidThreeDigitFractionTimestamp() {
        // 1h 2m 3s .456 = ((1*3600)+(2*60)+3)*1000 + 456
        assertEquals(3_723_456L, parseMillisOfDay("01:02:03.456"))
    }

    @Test
    fun blankTsFromBriefOrRawRowsIsUnknown() {
        assertEquals(TS_UNKNOWN, parseMillisOfDay(""))
    }

    @Test
    fun malformedTsIsUnknown() {
        assertEquals(TS_UNKNOWN, parseMillisOfDay("not-a-time"))
        assertEquals(TS_UNKNOWN, parseMillisOfDay("25:00:00.000")) // hour out of range
        assertEquals(TS_UNKNOWN, parseMillisOfDay("12:60:00.000")) // minute out of range
        assertEquals(TS_UNKNOWN, parseMillisOfDay("12:00:00.")) // trailing dot, no fraction digits
    }

    @Test
    fun bareTimeWithoutAFractionIsStillValid() {
        // RE_BARE-style inputs always carry a fraction in practice, but the parser tolerates a
        // bare HH:MM:SS defensively rather than rejecting it.
        assertEquals(43_200_000L, parseMillisOfDay("12:00:00"))
    }

    @Test
    fun oneFractionDigitIsPaddedToMilliseconds() {
        assertEquals(100L, parseMillisOfDay("00:00:00.1"))
    }

    @Test
    fun threeFractionDigitsAreExact() {
        assertEquals(123L, parseMillisOfDay("00:00:00.123"))
    }

    @Test
    fun sixFractionDigitsAreTruncatedToMilliseconds() {
        assertEquals(123L, parseMillisOfDay("00:00:00.123456"))
    }

    @Test
    fun deltaMillisReturnsNullWhenEitherSideIsUnparseable() {
        assertNull(deltaMillis("", "10:00:00.000"))
        assertNull(deltaMillis("10:00:00.000", ""))
        assertNull(deltaMillis("garbage", "10:00:00.000"))
    }

    @Test
    fun deltaMillisComputesTheOrdinaryForwardGap() {
        assertEquals(2_651L, deltaMillis("10:00:00.000", "10:00:02.651"))
    }

    @Test
    fun deltaMillisAppliesMidnightRolloverCorrection() {
        // 23:59:59.900 -> 00:00:00.100 is a 200ms gap across the rollover, not a ~24h jump backward.
        assertEquals(200L, deltaMillis("23:59:59.900", "00:00:00.100"))
    }

    @Test
    fun deltaMillisRendersASmallNegativeDeltaAsIsRatherThanClamping() {
        // Out-of-order rows (e.g. a merged tab) can go slightly backward — this must NOT trigger
        // the rollover heuristic (well under the 12h threshold) and must NOT be clamped to zero.
        assertEquals(-500L, deltaMillis("10:00:01.000", "10:00:00.500"))
    }

    @Test
    fun elapsedMillisOfDayComputesTheOrdinaryForwardGap() {
        assertEquals(2_651L, elapsedMillisOfDay(parseMillisOfDay("10:00:00.000"), parseMillisOfDay("10:00:02.651")))
    }

    @Test
    fun elapsedMillisOfDayAppliesMidnightRolloverCorrection() {
        // Same fixture as deltaMillisAppliesMidnightRolloverCorrection, but exercised directly
        // against the extracted function rather than through the string-parsing deltaMillis
        // wrapper: 23:59:59.900 -> 00:00:00.100 is a 200ms gap across the rollover, not a ~24h
        // jump backward.
        assertEquals(200L, elapsedMillisOfDay(parseMillisOfDay("23:59:59.900"), parseMillisOfDay("00:00:00.100")))
    }

    @Test
    fun elapsedMillisOfDayRendersAGenuineSmallNegativeAsIsRatherThanClamping() {
        // Load-bearing: deltaMillis' own doc says a small negative (out-of-order merged sources)
        // must survive as real data, not get clamped to zero. The refactor moved that contract
        // from deltaMillis into this function, so assert it here directly rather than only
        // through the deltaMillis wrapper.
        assertEquals(-500L, elapsedMillisOfDay(parseMillisOfDay("10:00:01.000"), parseMillisOfDay("10:00:00.500")))
    }

    @Test
    fun unrollLogTimelineAcceptsPersistedEntryIdAndTimePoints() {
        val timeline = unrollLogTimeline(
            listOf(
                LogTimelinePoint(17, parseMillisOfDay("23:59:59.900")),
                LogTimelinePoint(42, parseMillisOfDay("00:00:00.100")),
            ),
        )

        assertEquals(86_399_900L, timeline.byId[17])
        assertEquals(86_400_100L, timeline.byId[42])
    }

    @Test
    fun formatDeltaSubSecond() {
        assertEquals("+0.140", formatDelta(140))
        assertEquals("-0.050", formatDelta(-50))
    }

    @Test
    fun formatDeltaSeconds() {
        assertEquals("+2.651", formatDelta(2_651))
    }

    @Test
    fun formatDeltaMinutes() {
        assertEquals("+1m02s", formatDelta(62_000))
    }

    @Test
    fun formatDeltaHours() {
        assertEquals("+1h02m03s", formatDelta(3_723_000))
    }

    @Test
    fun formatSignedDeltaOmitsTheSignOnlyAtExactlyZero() {
        // The selected row itself: bare "0.000", not "+0.000" — it's the anchor ("you are here"),
        // not a tiny forward gap.
        assertEquals("0.000", formatSignedDelta(0))
    }

    @Test
    fun formatSignedDeltaMatchesFormatDeltaAwayFromZero() {
        assertEquals(formatDelta(4_291), formatSignedDelta(4_291))
        assertEquals("-4.291", formatSignedDelta(-4_291))
        assertEquals("+0.001", formatSignedDelta(1))
    }

    @Test
    fun formatDurationSubSecondBand() {
        assertEquals("0ms", formatDuration(0))
        assertEquals("999ms", formatDuration(999))
    }

    @Test
    fun formatDurationSecondsBandBoundary() {
        // At exactly 1000ms, the sub-second band's `<` comparison no longer holds — falls into
        // the seconds band rather than reading "1000ms".
        assertEquals("1.0s", formatDuration(1_000))
        assertEquals("4.2s", formatDuration(4_200))
    }

    @Test
    fun formatDurationMinutesBandBoundary() {
        // Just below 60s stays in the seconds band; %.1f rounds 59.999 up to "60.0s" rather than
        // truncating — a slightly odd-looking but correct edge of the seconds band.
        assertEquals("60.0s", formatDuration(59_999))
        // At exactly 60_000ms, the seconds band's `<` comparison no longer holds — falls into the
        // minutes band, zero-padded seconds included.
        assertEquals("1m 00s", formatDuration(60_000))
        assertEquals("3m 05s", formatDuration(185_000)) // zero-padded seconds, not "3m 5s"
    }

    @Test
    fun formatDurationHoursBandBoundary() {
        // Just below 1h stays in the minutes band.
        assertEquals("59m 59s", formatDuration(3_599_000))
        // At exactly 3_600_000ms, the minutes band's `<` comparison no longer holds — falls into
        // the hours band, zero-padded minutes included.
        assertEquals("1h 00m", formatDuration(3_600_000))
        assertEquals("2h 00m", formatDuration(7_200_000)) // the WP13 motivating case: no "120m 0s"
        assertEquals("1h 02m", formatDuration(3_723_000))
    }

    @Test
    fun deltaAnchorIdIsNullWhenNothingIsSelected() {
        assertNull(deltaAnchorId(emptySet()))
    }

    @Test
    fun deltaAnchorIdPicksTheLowestSelectedId() {
        // Deterministic anchor rule: lowest id wins regardless of set iteration/insertion order.
        assertEquals(3, deltaAnchorId(setOf(9, 3, 7)))
        assertEquals(1, deltaAnchorId(setOf(1)))
    }

    @Test
    fun widestVisibleDeltaBoundsEveryDistanceFromASelectedRow() {
        // With a row selected the column shows that row's distance to every other one; the first-to-last span bounds them all.
        val rows = rowsWithTs("10:00:00.000", "10:00:01.000", "12:00:00.000")
        assertEquals(7_200_000L, widestVisibleTimeDeltaMagnitudeMs(rows))
    }

    @Test
    fun widestVisibleDeltaIsZeroWhenTimestampsDontParse() {
        assertEquals(0L, widestVisibleTimeDeltaMagnitudeMs(rowsWithTs("", "")))
        assertEquals(0L, widestVisibleTimeDeltaMagnitudeMs(rowsWithTs("garbage", "10:00:00.000")))
    }

    @Test
    fun widestVisibleDeltaTakesAnAdjacentGapThatExceedsTheSpan() {
        // Out-of-order rows: the 250 ms neighbours are further apart than the first and last row.
        assertEquals(250L, widestVisibleTimeDeltaMagnitudeMs(rowsWithTs("10:00:00.000", "10:00:00.250", "10:00:00.005")))
    }

    @Test
    fun widestVisibleDeltaCoversTheWholeVisibleSpan() {
        val hours = rowsWithTs("10:00:00.000", "10:00:00.005", "10:00:00.010", "10:00:00.015", "12:13:45.000")
        assertEquals(8_025_000L, widestVisibleTimeDeltaMagnitudeMs(hours))

        val allNarrowGaps = rowsWithTs("10:00:00.000", "10:00:00.005", "10:00:00.010", "10:00:00.015", "10:00:00.020")
        assertEquals(20L, widestVisibleTimeDeltaMagnitudeMs(allNarrowGaps))
    }

    @Test
    fun widestVisibleDeltaIsZeroWithFewerThanTwoRows() {
        assertEquals(0L, widestVisibleTimeDeltaMagnitudeMs(emptyList()))
        assertEquals(0L, widestVisibleTimeDeltaMagnitudeMs(rowsWithTs("10:00:00.000")))
    }
}
