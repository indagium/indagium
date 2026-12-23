package com.indagium

import com.indagium.capture.CaptureClockReference
import com.indagium.capture.CaptureSyncReliability
import com.indagium.capture.CaptureSyncSegment
import com.indagium.capture.CaptureTimeline
import com.indagium.capture.CaptureTimelineIndex
import com.indagium.capture.CaptureTimingResolver
import com.indagium.model.Filter
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.LogTab
import com.indagium.model.VideoAttachment
import com.indagium.ui.AppState
import com.indagium.ui.FollowMappingStatus
import com.indagium.ui.VideoMappingKind
import com.indagium.ui.summarizeItems
import com.indagium.utils.computeItems
import com.indagium.utils.parseMillisOfDay
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CaptureVideoMappingTest {
    private fun entry(id: Int, ts: String): LogEntry = LogEntry(id, ts, LogLevel.I, "Tag", "row $id")

    private fun clockText(ms: Long): String = "10:00:%02d.%03d".format(ms / 1_000, ms % 1_000)

    private fun entriesFor(videoMs: List<Long?>): List<LogEntry> =
        videoMs.mapIndexed { index, video -> entry((index + 1) * 10, clockText(video ?: (index * 1_000L))) }

    /**
     * A timeline whose row N shows at video position `videoMs[N - 1]`. Each run of positions is one
     * clock segment anchored on its first row, and a null is a row in a segment with no usable clock.
     */
    private fun timeline(videoMs: List<Long?>, entries: List<LogEntry>): CaptureTimeline {
        val segments = mutableListOf<CaptureSyncSegment>()
        var first = 0
        while (first < videoMs.size) {
            val mapped = videoMs[first] != null
            var end = first + 1
            while (end < videoMs.size && (videoMs[end] != null) == mapped) end++
            val clock = parseMillisOfDay(entries[first].ts)
            segments += if (mapped) {
                CaptureSyncSegment(
                    id = segments.size,
                    firstRow = first + 1,
                    lastRowExclusive = end + 1,
                    anchorLogTimeMs = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() + clock,
                    anchorCaptureElapsedMs = videoMs[first],
                    reliability = CaptureSyncReliability.RELIABLE,
                    clockReference = CaptureClockReference(clock, null, 2026),
                )
            } else {
                CaptureSyncSegment(segments.size, first + 1, end + 1, null, null, CaptureSyncReliability.UNCERTAIN)
            }
            first = end
        }
        return CaptureTimeline(
            quality = "estimated",
            uncertaintyMs = 120L,
            timelineDurationMs = 10_000,
            videoOriginElapsedMs = 0L,
            syncSegments = segments,
        )
    }

    private fun tab(
        videoMs: List<Long?>,
        entries: List<LogEntry> = entriesFor(videoMs),
        offsetMs: Long = 0L,
    ): LogTab = LogTab(
        id = "capture",
        filename = "capture.log",
        logData = entries,
        rmap = entries.associateBy { it.id },
        attachedVideo = VideoAttachment(
            path = "/tmp/capture.mkv",
            sourceLabel = "capture.mkv",
            captureSourcePath = "/tmp/capture.zip",
            captureOffsetMs = offsetMs,
            doubleClickSeekEnabled = true,
        ),
        captureTimeline = timeline(videoMs, entries),
    )

    @Test
    fun forwardAndInverseFollowTheClockAcrossMidnight() {
        val entries = listOf(
            entry(41, "23:59:59.500"),
            entry(99, "00:00:00.500"),
            entry(120, "00:00:01.500"),
        )
        val tab = tab(listOf(100L, 1_100L, 2_100L), entries)
        val state = AppState()

        assertEquals(1_100L, state.logIdToVideoMs(tab, 99))
        state.tabs = listOf(tab)
        assertEquals(99, state.followTargetVisibleLogId(tab.id, 1_900))
        assertEquals(120, state.followTargetVisibleLogId(tab.id, 2_100))
    }

    @Test
    fun unmappedRowsAndVideoGapsAreNeverInterpolated() {
        val tab = tab(listOf(0L, 1_000L, null, 4_000L, 5_000L))
        val state = AppState().also {
            it.tabs = listOf(tab)
            it.noteVisibleItems(tab.id, summarizeItems(computeItems(tab, applyFilter = true)))
        }

        assertNull(state.logIdToVideoMs(tab, 30))
        assertNull(state.followTargetVisibleLogId(tab.id, 2_500))
        assertEquals(FollowMappingStatus.UNMAPPED_GAP, state.videoFollowMapping(tab.id, 2_500).status)
        assertEquals(40, state.followTargetVisibleLogId(tab.id, 4_000))
    }

    @Test
    fun duplicateVideoPositionsResolveToTheLastCapturedRowForFollow() {
        val tab = tab(listOf(0L, 1_000L, 1_000L, 2_000L))
        val state = AppState().also {
            it.tabs = listOf(tab)
            it.noteVisibleItems(tab.id, summarizeItems(computeItems(tab, applyFilter = true)))
        }

        assertEquals(30, state.followTargetVisibleLogId(tab.id, 1_000))
    }

    @Test
    fun sharedVideoBoundaryUsesEarlierSegmentWhileTheGapStaysUnmapped() {
        val videoMs = listOf(0L, 1_000L, null, 1_000L, 2_000L)
        val entries = entriesFor(videoMs)
        val timeline = timeline(videoMs, entries)
        val index = CaptureTimelineIndex(timeline, entries.size, CaptureTimingResolver.forTimeline(entries, timeline))

        assertEquals(2, index.floor(1_000).point?.ordinal)
        assertEquals(CaptureTimelineIndex.CapturePositionKind.GAP, index.floor(1_500).kind)
    }

    @Test
    fun filteredSecondSegmentDoesNotClampFollowAcrossAnUnmappedGap() {
        val entries = listOf(
            LogEntry(10, "10:00:00.000", LogLevel.I, "early", "one"),
            LogEntry(20, "10:00:01.000", LogLevel.I, "early", "two"),
            LogEntry(30, "10:00:02.000", LogLevel.I, "gap", "three"),
            LogEntry(40, "10:00:03.000", LogLevel.I, "later", "four"),
        )
        val tab = tab(listOf(0L, 1_000L, null, 4_000L), entries).copy(filter = Filter(excludeTags = setOf("later")))
        val state = AppState().also {
            it.tabs = listOf(tab)
            it.noteVisibleItems(tab.id, summarizeItems(computeItems(tab, applyFilter = true)))
        }

        assertNull(state.followTargetVisibleLogId(tab.id, 4_000))
        assertEquals(FollowMappingStatus.NO_VISIBLE_ROW, state.videoFollowMapping(tab.id, 4_000).status)
    }

    @Test
    fun persistedOffsetShiftsBothDirections() {
        val initial = tab(listOf(0L, 1_000L), offsetMs = 500)
        val state = AppState().also { it.tabs = listOf(initial) }

        assertEquals(1_500L, state.logIdToVideoMs(initial, 20))
        assertEquals(20, state.followTargetVisibleLogId(initial.id, 1_500))
    }

    @Test
    fun captureFollowReportsEstimatedMappingWithoutLegacyAnchor() {
        val tab = tab(listOf(100L))
        val state = AppState().also {
            it.tabs = listOf(tab)
            it.noteVisibleItems(tab.id, summarizeItems(computeItems(tab, applyFilter = true)))
        }

        val mapping = state.videoFollowMapping(tab.id, 100)
        assertEquals(VideoMappingKind.CAPTURE, mapping.mappingKind)
        assertEquals("estimated", mapping.captureQuality)
        assertEquals(120L, mapping.captureUncertaintyMs)
        assertNull(mapping.anchorVideoMs)
        assertEquals(10, mapping.mappedNearestLogId)
    }
}
