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

/** How long a wait that matched a held record waits for it to be released: the source releases one after [DEFAULT_QUIET_RELEASE_MS] of quiet. */
internal const val HELD_RECORD_GRACE_MS = 5_000L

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
 */
internal class LaneLogWatcher(
    private val source: LaneLogSource,
    private val isRecording: () -> Boolean,
    private val ensureLive: () -> Unit = {},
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
     * A matching line in a last record the source still holds back (it may grow) was written in time, so at the deadline the wait looks
     * there too. When it matches, the wait goes on until the source releases that record (once the file is quiet or the next record
     * starts), so [LogWaitResult.Matched.endOffset] is the end of the whole record and a read from it starts at a record. If the record
     * is still not released after [HELD_RECORD_GRACE_MS], the match is returned with the end of the record as it stood.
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
                    val held = heldMatch(matcher, cursor) ?: return LogWaitResult.TimedOut(cursor, elapsedMs(startedNanos), isRecording())
                    return awaitHeldRelease(matcher, cursor, held, startedNanos)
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
     * also judges a last record the source still holds back (it may grow, so a plain read does not return it yet), so a matching line
     * written inside the window always counts. It never passes on a source that does not yet know whether its rows can be read live (a
     * DLT script that has written nothing): that throws [LaneCapabilityMissing] with [UNCLASSIFIED_LOG_ABSENCE_REASON].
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
                    heldMatch(matcher, cursor)?.let { return LogAbsentResult.Found(it.entry, elapsedMs(startedNanos)) }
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

    /** Polls until the held record that [held] matched is read as a whole row, at most [HELD_RECORD_GRACE_MS]. */
    private suspend fun awaitHeldRelease(matcher: LogRowMatcher, from: Long, held: LogRow, startedNanos: Long): LogWaitResult.Matched {
        val graceStartedNanos = System.nanoTime()
        var cursor = from
        while (elapsedMs(graceStartedNanos) < HELD_RECORD_GRACE_MS) {
            val scan = scanForMatch(matcher, cursor)
            scan.match?.let { return LogWaitResult.Matched(it.entry, it.endOffset, elapsedMs(startedNanos)) }
            ensureLive()
            cursor = scan.cursor
            if (!scan.sawRows) delay(LOG_POLL_INTERVAL_MS)
        }
        return LogWaitResult.Matched(held.entry, held.endOffset, elapsedMs(startedNanos))
    }

    /** A matching row from [cursor] on, held records included; the scan does not move the caller's cursor (held records may still grow). */
    private suspend fun heldMatch(matcher: LogRowMatcher, cursor: Long): LogRow? = withContext(Dispatchers.IO) {
        var from = cursor
        var scanned = 0L
        var found: LogRow? = null
        while (found == null && scanned < MAX_LOG_SCAN_BYTES) {
            val chunk = source.readRowsIncludingHeld(from)
            found = chunk.rows.firstOrNull { matcher.matches(it.entry) }
            if (chunk.endOffset <= from) break
            scanned += chunk.endOffset - from
            from = chunk.endOffset
        }
        found
    }

    private class MatchScan(val match: LogRow?, val cursor: Long, val sawRows: Boolean)

    /** Reads one chunk from [cursor]; [MatchScan.sawRows] says there may be more to read right away (it had rows, or it moved on). */
    private suspend fun scanForMatch(matcher: LogRowMatcher, cursor: Long): MatchScan = withContext(Dispatchers.IO) {
        val chunk = source.readRows(cursor)
        val hit = chunk.rows.firstOrNull { matcher.matches(it.entry) }
        MatchScan(hit, if (hit != null) hit.endOffset else chunk.endOffset, chunk.rows.isNotEmpty() || chunk.endOffset > cursor)
    }

    private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
}
