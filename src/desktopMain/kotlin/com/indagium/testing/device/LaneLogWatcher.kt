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
                if (flushedAtDeadline) return LogWaitResult.TimedOut(cursor, elapsedMs(startedNanos), isRecording())
                flush()
                flushedAtDeadline = true
                continue
            }
            delay(minOf(LOG_POLL_INTERVAL_MS, remaining))
        }
    }

    /** Watches [forMs] from [sinceOffset]: fails as soon as a matching row appears, passes when none did for the whole window. */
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
                if (flushedAtDeadline) return LogAbsentResult.Absent(cursor, elapsedMs(startedNanos))
                flush()
                flushedAtDeadline = true
                continue
            }
            delay(minOf(LOG_POLL_INTERVAL_MS, remaining))
        }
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
