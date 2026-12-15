package com.indagium.capture

/** Whether a recording can be cut at record boundaries ([PARTIAL]) or only saved whole ([ALL_ONLY]). */
enum class StreamCutSupport { PARTIAL, ALL_ONLY }

internal const val UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE =
    "The script's DLT timestamps could not be mapped to the capture clock. Save the whole recording instead."

/** How far a device's clock may be from this computer's, and one frame's delay from another's, and still count as the capture clock. */
internal const val SCRIPT_DLT_CLOCK_TOLERANCE_MS = 5_000L

/** This capture window with [SCRIPT_DLT_CLOCK_TOLERANCE_MS] added at both ends. */
internal fun LongRange.withClockTolerance(): LongRange = first - SCRIPT_DLT_CLOCK_TOLERANCE_MS..last + SCRIPT_DLT_CLOCK_TOLERANCE_MS

/** A summary of the raw times needed to map script DLT frames to the capture clock. */
internal class ScriptDltClock(val startedEpochMs: Long) {
    private var firstTime: Long? = null
    private var earliestTime = Long.MAX_VALUE
    private var latestTime = Long.MIN_VALUE
    private var earliestHostCandidate: Long? = null

    fun add(time: Long) {
        if (firstTime == null) firstTime = time
        earliestTime = minOf(earliestTime, time)
        latestTime = maxOf(latestTime, time)
        val candidate = earliestHostCandidate
        if (time >= startedEpochMs && (candidate == null || time < candidate)) earliestHostCandidate = time
    }

    /** 0 when the frames carry the capture clock, the shift to it when they carry another one, null when neither can be told. */
    fun offset(endEpochMs: Long, firstOutputEpochMs: Long?): Long? {
        val first = firstTime ?: return 0L
        val window = startedEpochMs..endEpochMs
        val accepted = window.withClockTolerance()
        // One host-clock frame mixed with device-clock frames rules out shifting the entire stream.
        val mixed = earliestHostCandidate?.let { it in window } == true
        return when {
            fits(window) -> 0L
            // Exact, so it goes before the tolerance even for a small difference: a cut's video is aligned by it.
            !mixed && firstOutputEpochMs != null && firstOutputEpochMs in window && fits(accepted, shift = firstOutputEpochMs - first) ->
                firstOutputEpochMs - first
            fits(accepted) -> 0L
            else -> null
        }
    }

    private fun fits(window: LongRange, shift: Long = 0L): Boolean = earliestTime + shift in window && latestTime + shift in window
}

/** One complete record: bytes [byteStart, byteEnd) of the recording and when it arrived (host epoch ms). */
data class StreamRecord(val byteStart: Long, val byteEnd: Long, val receivedEpochMs: Long, val firstLine: Long?)

/** The caller's context for turning a [CaptureRange] into records. */
data class StreamRangeWindow(
    /** Now while recording; the manifest's `endedEpochMs` when stopped. */
    val endEpochMs: Long,
    /** [CaptureRange.CUSTOM] minutes. */
    val customMinutes: Int = DEFAULT_CUSTOM_MINUTES,
    /** [CaptureRange.SINCE_SAVE] cursor; null means everything. */
    val sinceEpochMs: Long? = null,
    /** [CaptureRange.SELECTION]: 0-based record indices chosen by the caller. */
    val selectedRecords: IntRange? = null,
    /** [CaptureRange.EXPLICIT] bounds, both inclusive. */
    val explicitStartEpochMs: Long? = null,
    val explicitEndEpochMs: Long? = null,
)

private const val DEFAULT_CUSTOM_MINUTES = 5
private const val MILLIS_PER_MINUTE = 60_000L
private const val LAST_FIVE_MINUTES = 5
private const val LAST_TEN_MINUTES = 10
private const val INITIAL_RECORD_CAPACITY = 256

/**
 * The complete records of one recording, kept in primitive arrays (no per-record objects). Keyed by bytes,
 * source lines and receive time, never by the tab's row ordinals: the parsers add marker rows and skip lines,
 * so row ordinals and record indices do not line up.
 */
@Suppress("LongParameterList")
class StreamRecordIndex internal constructor(
    private val byteStarts: LongArray,
    private val byteEnds: LongArray,
    private val receivedTimes: LongArray,
    private val firstLines: LongArray?,
    /** The last source line covered by the last record; meaningful only for text indexes. */
    private val lastLine: Long,
    /** Bytes `[0, headerBytes)` are copied before every cut (a CSV header); 0 means none. */
    val headerBytes: Long,
    /** End of the last complete record, or of the header when there is none. */
    val indexedBytes: Long,
    val cutSupport: StreamCutSupport,
    /** The source lines `[0, headerBytes)` holds: the header lines a cut starts with. */
    val headerLines: Int = 0,
    /**
     * The receipt times the records were timed with (a text index of a recording with a `.line-timing` file): an export of this index
     * times its lines with the same read, never a later one that holds more events.
     */
    val timing: ScriptLogReceiptTiming? = null,
    /**
     * The records were timed from a read of the receipts ([timing], null when that read found none, an empty file of a capture that has
     * just started): the export uses that read as it was, not one taken later. False for an index without lines (DLT).
     */
    val timingPlanned: Boolean = false,
    /** Shift from script DLT storage time to host time. Null if a requested mapping is unavailable. */
    internal val dltClockOffsetMs: Long? = 0L,
) {
    val size: Int get() = byteStarts.size

    private val clockShiftMs = dltClockOffsetMs ?: 0L

    /** True when receive times never decrease, which allows binary search. */
    val ascending: Boolean = (1 until receivedTimes.size).none { receivedTimes[it] < receivedTimes[it - 1] }

    fun record(index: Int): StreamRecord {
        require(index in 0 until size) { "Record $index is outside 0 until $size" }
        return StreamRecord(byteStarts[index], byteEnds[index], receivedAt(index), firstLines?.get(index))
    }

    /**
     * Script DLT can carry the device's clock. Keep a host clock as-is, or use the same first-output anchor as playback
     * when all times use a different clock and one offset fits the capture window. Refuse cuts on mixed or unanchored times.
     * The mapped index shares its frame arrays with the original.
     */
    internal fun onScriptDltHostClock(window: LongRange, firstOutputEpochMs: Long?): StreamRecordIndex {
        val offset = scriptDltClockOffset(window, firstOutputEpochMs)
        if (offset == 0L) return this
        return StreamRecordIndex(
            byteStarts, byteEnds, receivedTimes, firstLines, lastLine, headerBytes, indexedBytes,
            if (offset == null) StreamCutSupport.ALL_ONLY else cutSupport, headerLines, timing, timingPlanned,
            dltClockOffsetMs = offset,
        )
    }

    internal fun scriptDltClockOffset(window: LongRange, firstOutputEpochMs: Long?): Long? {
        val clock = ScriptDltClock(window.first)
        receivedTimes.forEach(clock::add)
        return clock.offset(window.last, firstOutputEpochMs)
    }

    private fun receivedAt(index: Int): Long = receivedTimes[index] + clockShiftMs

    /**
     * The contiguous 0-based record range a [range] selects, from the first to the last record whose time
     * qualifies; null when none does. A recording that is [StreamCutSupport.ALL_ONLY] answers only
     * [CaptureRange.ALL].
     */
    fun recordsForRange(range: CaptureRange, window: StreamRangeWindow): IntRange? {
        if (size == 0) return null
        if (range == CaptureRange.ALL) return 0 until size
        if (cutSupport == StreamCutSupport.ALL_ONLY) return null
        return when (range) {
            CaptureRange.ALL -> 0 until size
            CaptureRange.LAST_FIVE -> lastMinutes(window, LAST_FIVE_MINUTES)
            CaptureRange.LAST_TEN -> lastMinutes(window, LAST_TEN_MINUTES)
            CaptureRange.CUSTOM -> {
                require(window.customMinutes >= 1) { "Custom minutes must be at least 1, was ${window.customMinutes}" }
                lastMinutes(window, window.customMinutes)
            }
            CaptureRange.SINCE_SAVE -> {
                val since = window.sinceEpochMs
                if (since == null) 0 until size else timeSpan(since + 1, Long.MAX_VALUE)
            }
            CaptureRange.SELECTION -> clampedSelection(window.selectedRecords)
            CaptureRange.EXPLICIT -> {
                val start = window.explicitStartEpochMs
                val end = window.explicitEndEpochMs
                if (start == null || end == null) null else timeSpan(start, end)
            }
        }
    }

    /**
     * The contiguous record range that ends after byte [fromByte] and was received no later than [untilEpochMs]; null when none
     * qualifies. This is "since last save" with a byte cursor: records are never skipped for sharing the last saved record's receive
     * time, and a record the cursor falls inside (a live save took it as it stood, and continuation lines have joined it since) is saved
     * again whole, so its new lines are not lost. A recording that is [StreamCutSupport.ALL_ONLY] answers null.
     */
    fun recordsFromByte(fromByte: Long, untilEpochMs: Long): IntRange? {
        if (size == 0 || cutSupport == StreamCutSupport.ALL_ONLY) return null
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (byteEnds[middle] > fromByte) high = middle else low = middle + 1
        }
        val last = if (ascending) partitionPoint { it > untilEpochMs } - 1 else receivedTimes.indices.lastOrNull { receivedAt(it) <= untilEpochMs } ?: -1
        return if (low <= last) low..last else null
    }

    /** The record whose lines contain the 1-based source [line]; null for a binary index or an uncovered line. */
    fun recordIndexForLine(line: Long): Int? {
        val lines = firstLines ?: return null
        if (size == 0 || line < lines[0] || line > lastLine) return null
        var low = 0
        var high = size - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (lines[middle] <= line) low = middle else high = middle - 1
        }
        return low
    }

    /**
     * The last source line of record [index]: the line before the next record's first, or the last line the index covers for the last
     * record. Null for a binary index.
     */
    fun lastLineOf(index: Int): Long? {
        val lines = firstLines ?: return null
        require(index in 0 until size) { "Record $index is outside 0 until $size" }
        return if (index + 1 < size) lines[index + 1] - 1 else maxOf(lines[index], lastLine)
    }

    /** The last record received at or before [epochMs]; null when every record is later. */
    fun lastRecordAtOrBefore(epochMs: Long): Int? {
        if (ascending) {
            val after = partitionPoint { it > epochMs }
            return if (after == 0) null else after - 1
        }
        return (size - 1 downTo 0).firstOrNull { receivedAt(it) <= epochMs }
    }

    private fun lastMinutes(window: StreamRangeWindow, minutes: Int): IntRange? =
        timeSpan(window.endEpochMs - minutes * MILLIS_PER_MINUTE, Long.MAX_VALUE)

    private fun clampedSelection(selected: IntRange?): IntRange? {
        if (selected == null || selected.isEmpty()) return null
        val first = maxOf(selected.first, 0)
        val last = minOf(selected.last, size - 1)
        return if (first > last) null else first..last
    }

    /** First to last record received within [fromEpochMs]..[toEpochMs], both inclusive. */
    private fun timeSpan(fromEpochMs: Long, toEpochMs: Long): IntRange? {
        val inSpan = { time: Long -> time in fromEpochMs..toEpochMs }
        val first: Int
        val last: Int
        if (ascending) {
            first = partitionPoint { it >= fromEpochMs }
            last = partitionPoint { it > toEpochMs } - 1
        } else {
            first = receivedTimes.indices.firstOrNull { inSpan(receivedAt(it)) } ?: -1
            last = receivedTimes.indices.lastOrNull { inSpan(receivedAt(it)) } ?: -1
        }
        return if (first in 0..last) first..last else null
    }

    /** First index whose time satisfies [predicate], which must be false then true along an ascending index. */
    private fun partitionPoint(predicate: (Long) -> Boolean): Int {
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (predicate(receivedAt(middle))) high = middle else low = middle + 1
        }
        return low
    }

    companion object {
        /** An index over [records], for tests and callers that already hold the records. */
        internal fun of(
            records: List<StreamRecord>,
            headerBytes: Long = 0,
            indexedBytes: Long = records.lastOrNull()?.byteEnd ?: headerBytes,
            cutSupport: StreamCutSupport = StreamCutSupport.PARTIAL,
            lastLine: Long = records.lastOrNull()?.firstLine ?: 0,
            headerLines: Int = 0,
        ): StreamRecordIndex {
            val builder = StreamRecordBuilder(withLines = records.all { it.firstLine != null } && records.isNotEmpty())
            records.forEach { builder.add(it.byteStart, it.byteEnd, it.receivedEpochMs, it.firstLine) }
            return builder.build(headerBytes, indexedBytes, cutSupport, lastLine, headerLines)
        }
    }
}

/** Growable primitive storage shared by the scanners. */
internal class StreamRecordBuilder(private val withLines: Boolean) {
    private var starts = LongArray(INITIAL_RECORD_CAPACITY)
    private var ends = LongArray(INITIAL_RECORD_CAPACITY)
    private var times = LongArray(INITIAL_RECORD_CAPACITY)
    private var lines = if (withLines) LongArray(INITIAL_RECORD_CAPACITY) else null
    var count = 0
        private set
    val lastTime: Long? get() = if (count == 0) null else times[count - 1]
    val lastEnd: Long? get() = if (count == 0) null else ends[count - 1]

    fun add(byteStart: Long, byteEnd: Long, receivedEpochMs: Long, firstLine: Long?) {
        if (count == starts.size) grow()
        starts[count] = byteStart
        ends[count] = byteEnd
        times[count] = receivedEpochMs
        lines?.set(count, requireNotNull(firstLine) { "A text record needs its first line" })
        count++
    }

    fun build(
        headerBytes: Long,
        indexedBytes: Long,
        cutSupport: StreamCutSupport,
        lastLine: Long,
        headerLines: Int = 0,
        timing: ScriptLogReceiptTiming? = null,
        timingPlanned: Boolean = false,
    ): StreamRecordIndex = StreamRecordIndex(
        starts.copyOf(count), ends.copyOf(count), times.copyOf(count), lines?.copyOf(count),
        lastLine, headerBytes, indexedBytes, cutSupport, headerLines, timing, timingPlanned,
    )

    private fun grow() {
        val capacity = starts.size * 2
        starts = starts.copyOf(capacity)
        ends = ends.copyOf(capacity)
        times = times.copyOf(capacity)
        lines = lines?.copyOf(capacity)
    }
}
