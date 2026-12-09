package com.indagium.testing.device

import com.indagium.model.LogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val LOG_POLL_INTERVAL_MS = 100L
private const val MAX_LOG_WAIT_MS = 10 * 60 * 1000L
private const val MAX_LOG_READ_ROWS = 500
private const val MAX_LOG_SCAN_BYTES = 16L * 1024 * 1024
private const val NANOS_PER_MILLI = 1_000_000L

/**
 * How long a check whose deadline found a matching record still held back waits for the source to release it whole: the source releases
 * one after [DEFAULT_QUIET_RELEASE_MS] of quiet, or as soon as the next record starts.
 */
internal const val HELD_RECORD_GRACE_MS = 5_000L

/** Why a log check has no verdict: its last matching record was still being written after [HELD_RECORD_GRACE_MS]. */
internal const val UNSETTLED_LOG_RECORD_REASON =
    "The last log record was still being written when the check ended, so it cannot be judged yet: only a whole record decides a log check."

/** Why an absence check cannot pass yet on a DLT script whose file has no first bytes. */
internal const val UNCLASSIFIED_LOG_ABSENCE_REASON =
    "This DLT script has written nothing yet, so the lane cannot tell whether its log can be read live: a row written only when the " +
        "capture ends would not have been seen. An absence check can pass once the script's first output has arrived."

/**
 * The read, wait and watch loops over a lane's recorded log, shared by every [LaneDevice] that has [LaneCapability.LIVE_LOG]. They
 * read complete rows from [source] by byte offset and match them with the source's [LaneLogSource.tagStyle].
 *
 * [flush] flushes the recorder's buffers and returns the log's size then (the device's `logMarker`): it runs once at the end of a wait,
 * so rows still in the recorder's buffer count. [isRecording] is read when a wait times out, to tell the agent whether more rows can
 * still arrive. [ensureLive] throws (a [LaneCapabilityMissing]) once the log cannot be read live any more (a DLT script's file that turned
 * out to be complete only at the end): it runs after every scan, so no read, wait or watch ends on rows it could not see.
 * [heldRecordGraceMs] is how long a check at its deadline waits for a matching held record to be released whole.
 */
internal class LaneLogWatcher(
    private val source: LaneLogSource,
    private val isRecording: () -> Boolean,
    private val ensureLive: () -> Unit = {},
    private val heldRecordGraceMs: Long = HELD_RECORD_GRACE_MS,
    private val flush: suspend () -> Long,
) {
    /** Complete rows written at or after [offset], at most [limit] (1..500), optionally only those matching [tag] and [regex]. */
    suspend fun readSince(offset: Long, limit: Int, tag: String?, regex: String?): LogRead =
        withContext(Dispatchers.IO) {
            val matcher = LogRowMatcher(regex, tag, source.tagStyle)
            val wanted = limit.coerceIn(1, MAX_LOG_READ_ROWS)
            val rows = ArrayList<LogEntry>()
            var cursor = offset
            var scanned = 0L
            while (rows.size < wanted && scanned < MAX_LOG_SCAN_BYTES) {
                val chunk = source.readRows(cursor)
                // A chunk without rows that still moves on (only blank lines or frames that are no rows) is skipped, not the end.
                if (chunk.rows.isEmpty() && chunk.endOffset <= cursor) break
                scanned += chunk.endOffset - cursor
                for (row in chunk.rows) {
                    // Never stops inside a group of rows that share an end (see LogRow): the next read would skip the rest of it.
                    if (!takesRow(row, rows.size, wanted, cursor)) break
                    cursor = row.endOffset
                    if (matcher.matches(row.entry)) rows += row.entry
                }
                if (rows.size < wanted) cursor = chunk.endOffset
            }
            ensureLive()
            val stoppedEarly = rows.size >= wanted || scanned >= MAX_LOG_SCAN_BYTES
            LogRead(rows, cursor, more = stoppedEarly && cursor < source.length())
        }

    /**
     * Waits up to [timeoutMs] for a row (written at or after [sinceOffset]) whose message matches [regex], optionally
     * restricted to [tag]. Rows already in the file count. Polls the log file; never blocks a thread while it waits.
     *
     * A last record the source still holds back (it may grow) was written in time, so at the deadline the wait looks there too. When it
     * matches as it stands, the wait goes on until the source releases that record and judges it whole (see [judgeHeldRecord]): a record
     * that grew into one that no longer matches is no match, and [LogWaitResult.Matched.endOffset] is always the end of a whole record.
     */
    suspend fun waitFor(regex: String, tag: String?, sinceOffset: Long, timeoutMs: Long): LogWaitResult {
        require(timeoutMs in 0..MAX_LOG_WAIT_MS) { "timeoutMs must be between 0 and $MAX_LOG_WAIT_MS" }
        val matcher = LogRowMatcher(regex, tag, source.tagStyle)
        val startedNanos = System.nanoTime()
        var cursor = sinceOffset
        var flushedAtDeadline = false
        while (true) {
            val scan = scanForMatch(matcher, cursor)
            cursor = scan.cursor
            scan.match?.let { return LogWaitResult.Matched(it.entry, it.endOffset, elapsedMs(startedNanos)) }
            ensureLive()
            if (scan.sawRows) continue
            val remaining = timeoutMs - elapsedMs(startedNanos)
            if (remaining <= 0) {
                // Rows still in the recorder's buffer must count; flush once, then do a last scan.
                if (flushedAtDeadline) {
                    val held = judgeHeldRecord(matcher, cursor)
                        ?: return LogWaitResult.TimedOut(cursor, elapsedMs(startedNanos), isRecording())
                    held.match?.let { return LogWaitResult.Matched(it.entry, it.endOffset, elapsedMs(startedNanos)) }
                    return LogWaitResult.TimedOut(cursor, elapsedMs(startedNanos), isRecording())
                }
                flush()
                flushedAtDeadline = true
                continue
            }
            delay(minOf(LOG_POLL_INTERVAL_MS, remaining))
        }
    }

    /**
     * Watches [forMs] from [sinceOffset]: fails as soon as a matching row appears, passes when none did for the whole window. At the end it
     * also judges a last record the source still holds back (it may grow, so a plain read does not return it yet), once it is whole (see
     * [judgeHeldRecord]), so a matching line written inside the window always counts and a part of a record never decides. It never passes
     * on a source that does not yet know whether its rows can be read live (a DLT script that has written nothing): that throws
     * [LaneCapabilityMissing] with [UNCLASSIFIED_LOG_ABSENCE_REASON].
     */
    suspend fun ensureAbsent(regex: String, tag: String?, sinceOffset: Long, forMs: Long): LogAbsentResult {
        require(forMs in 0..MAX_LOG_WAIT_MS) { "forMs must be between 0 and $MAX_LOG_WAIT_MS" }
        val matcher = LogRowMatcher(regex, tag, source.tagStyle)
        val startedNanos = System.nanoTime()
        var cursor = sinceOffset
        var flushedAtDeadline = false
        while (true) {
            val scan = scanForMatch(matcher, cursor)
            cursor = scan.cursor
            scan.match?.let { return LogAbsentResult.Found(it.entry, elapsedMs(startedNanos)) }
            // An empty scan of a log that is no longer live proves nothing: never "absent" on rows nobody could read.
            ensureLive()
            if (scan.sawRows) continue
            val remaining = forMs - elapsedMs(startedNanos)
            if (remaining <= 0) {
                if (flushedAtDeadline) {
                    judgeHeldRecord(matcher, cursor)?.let { held ->
                        held.match?.let { return LogAbsentResult.Found(it.entry, elapsedMs(startedNanos)) }
                        return LogAbsentResult.Absent(cursor, elapsedMs(startedNanos))
                    }
                    if (!source.knowsItReadsLive) throw LaneCapabilityMissing(LaneCapability.LIVE_LOG, UNCLASSIFIED_LOG_ABSENCE_REASON)
                    return LogAbsentResult.Absent(cursor, elapsedMs(startedNanos))
                }
                flush()
                flushedAtDeadline = true
                continue
            }
            delay(minOf(LOG_POLL_INTERVAL_MS, remaining))
        }
    }

    /** The verdict on the held record: its matching row, or null when the whole record does not match. */
    private class HeldVerdict(val match: LogRow?)

    /**
     * The held record at [cursor] (the first byte a plain read did not return) judged whole, or null when there is none or it does not
     * match even as it stands. When it does match as it stands, polls until the source releases it, at most [heldRecordGraceMs], and
     * judges only that record: rows written after it are past the deadline. A record still not released by then has no verdict: that
     * throws [UNSETTLED_LOG_RECORD_REASON] (a check reports it as an error, not a pass or a fail). A wait or watch that ends here keeps
     * [cursor]: a read from it gets the record whole.
     *
     * A held row the source marks [LogRow.settled] is whole already (a CRI stream's ended record behind another stream's open one): it
     * decides at once, unless the first record matches as it stands and is judged first.
     */
    private suspend fun judgeHeldRecord(matcher: LogRowMatcher, cursor: Long): HeldVerdict? {
        val held = withContext(Dispatchers.IO) { source.readRowsIncludingHeld(cursor).rows }
        val asItStands = firstRecord(held)
        val settledMatch = held.firstOrNull { it.settled && matcher.matchesWhole(it) }
        if (asItStands.none(matcher::matchesWhole)) return settledMatch?.let(::HeldVerdict)
        if (asItStands.all { it.settled }) return HeldVerdict(asItStands.first(matcher::matchesWhole))
        val graceStartedNanos = System.nanoTime()
        while (elapsedMs(graceStartedNanos) < heldRecordGraceMs) {
            val chunk = withContext(Dispatchers.IO) { source.readRows(cursor) }
            ensureLive()
            val record = firstRecord(chunk.rows)
            if (record.isNotEmpty()) return HeldVerdict(record.firstOrNull(matcher::matchesWhole) ?: settledMatch)
            // The held bytes turned out to hold no row at all (only lines a row is never made of).
            if (chunk.endOffset > cursor) return HeldVerdict(settledMatch)
            delay(LOG_POLL_INTERVAL_MS)
        }
        error(UNSETTLED_LOG_RECORD_REASON)
    }

    /** The rows of the first record of [rows]: rows of one record share an end (see [LogRow]). */
    private fun firstRecord(rows: List<LogRow>): List<LogRow> {
        val end = rows.firstOrNull()?.endOffset ?: return emptyList()
        return rows.takeWhile { it.endOffset == end }
    }

    private class MatchScan(val match: LogRow?, val cursor: Long, val sawRows: Boolean)

    /** Reads one chunk from [cursor]; [MatchScan.sawRows] says there may be more to read right away (it had rows, or it moved on). */
    private suspend fun scanForMatch(matcher: LogRowMatcher, cursor: Long): MatchScan = withContext(Dispatchers.IO) {
        val chunk = source.readRows(cursor)
        val hit = chunk.rows.firstOrNull(matcher::matchesWhole)
        MatchScan(hit, if (hit != null) hit.endOffset else chunk.endOffset, chunk.rows.isNotEmpty() || chunk.endOffset > cursor)
    }

    private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
}
