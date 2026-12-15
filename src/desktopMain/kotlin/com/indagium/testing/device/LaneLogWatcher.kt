package com.indagium.testing.device

import com.indagium.model.LogEntry
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
 * [flushAtDeadline] flushes the recorder's buffers and returns the raw byte length. It runs once if the check reaches its deadline,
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
    private val flushAtDeadline: () -> Long,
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
     * that grew into one that no longer matches is no match. [LogWaitResult.Matched.endOffset] preserves any skipped records for a
     * subsequent read.
     */
    suspend fun waitFor(regex: String, tag: String?, sinceOffset: Long, timeoutMs: Long): LogWaitResult {
        require(timeoutMs in 0..MAX_LOG_WAIT_MS) { "timeoutMs must be between 0 and $MAX_LOG_WAIT_MS" }
        val matcher = LogRowMatcher(regex, tag, source.tagStyle)
        val startedNanos = System.nanoTime()
        val end = watch(matcher, sinceOffset, timeoutMs, startedNanos)
        val waitedMs = elapsedMs(startedNanos)
        return end.match?.let { LogWaitResult.Matched(it.entry, end.resumeAt, waitedMs) } ?: LogWaitResult.TimedOut(end.resumeAt, waitedMs, isRecording())
    }

    /**
     * Watches [forMs] from [sinceOffset]: fails as soon as a matching row appears, passes when none did for the whole window. At the end it
     * also judges a last record the source still holds back (it may grow, so a plain read does not return it yet), once it is whole (see
     * [judgeHeldRecord]), so a matching line written inside the window always counts and a part of a record never decides. It never passes
     * on a source that does not yet know whether its rows can be read live (a DLT script that has written nothing): that throws
     * [LaneCapabilityMissing] with [UNCLASSIFIED_LOG_ABSENCE_REASON].
     */
    suspend fun ensureAbsent(
        regex: String,
        tag: String?,
        sinceOffset: Long,
        forMs: Long,
        continuousAtDeadline: () -> Boolean = { true },
    ): LogAbsentResult {
        require(forMs in 0..MAX_LOG_WAIT_MS) { "forMs must be between 0 and $MAX_LOG_WAIT_MS" }
        val matcher = LogRowMatcher(regex, tag, source.tagStyle)
        val startedNanos = System.nanoTime()
        // Sample coverage at the deadline, before any slow tail scan. A real match still takes precedence over a gap.
        var continuous = true
        val end = watch(matcher, sinceOffset, forMs, startedNanos) { continuous = continuousAtDeadline() }
        end.match?.let { return LogAbsentResult.Found(it.entry, elapsedMs(startedNanos)) }
        if (!continuous) {
            throw LaneCapabilityMissing(LaneCapability.LIVE_LOG, "The DLT connection dropped during the check window. Log absence cannot be verified.")
        }
        if (!source.knowsItReadsLive) throw LaneCapabilityMissing(LaneCapability.LIVE_LOG, UNCLASSIFIED_LOG_ABSENCE_REASON)
        return LogAbsentResult.Absent(end.resumeAt, elapsedMs(startedNanos))
    }

    /** How a watch ended: its [match] (null: none in time) and where a read after it goes on. */
    private class WatchEnd(val match: LogRow?, val resumeAt: Long)

    /**
     * Looks for a matching row from [sinceOffset] for [windowMs]. When the time is up it flushes the recorder once (rows still in its
     * buffer count) and takes the log's size: the records that start before it are read and judged, one still held back included (see
     * [judgeHeldRecord]), and nothing after it, so a log that never goes quiet cannot keep the check past its deadline.
     */
    private suspend fun watch(
        matcher: LogRowMatcher,
        sinceOffset: Long,
        windowMs: Long,
        startedNanos: Long,
        onDeadline: () -> Unit = {},
    ): WatchEnd = coroutineScope {
        // A slow scan must not delay the snapshot or determine the result after the deadline.
        val deadlineSize = async(Dispatchers.IO) {
            delay(windowMs - elapsedMs(startedNanos))
            onDeadline()
            flushAtDeadline()
        }
        try {
            watchUntilMatch(matcher, sinceOffset, windowMs, startedNanos, deadlineSize)
        } finally {
            deadlineSize.cancel()
        }
    }

    private suspend fun watchUntilMatch(
        matcher: LogRowMatcher,
        sinceOffset: Long,
        windowMs: Long,
        startedNanos: Long,
        deadlineSize: Deferred<Long>,
    ): WatchEnd {
        var cursor = sinceOffset
        var limit: Long? = null
        // A read from here still gets every later step's record a scan left out ([MatchScan.keepFrom]): no verdict's offset passes it.
        var keepFrom = Long.MAX_VALUE
        while (true) {
            val scan = withContext(Dispatchers.IO) {
                if (limit == null && elapsedMs(startedNanos) >= windowMs) limit = deadlineSize.await()
                scanForMatch(matcher, cursor, sinceOffset, limit ?: Long.MAX_VALUE)
            }
            val frozen = limit
            // If a live scan crossed the deadline, reread from the same cursor against the frozen boundary.
            if (frozen == null && elapsedMs(startedNanos) >= windowMs) continue
            cursor = scan.cursor
            scan.match?.let { return WatchEnd(it, minOf(cursor, keepFrom)) }
            scan.keepFrom?.let { keepFrom = minOf(keepFrom, it) }
            // An empty scan of a log that is no longer live proves nothing: never "absent" on rows nobody could read.
            ensureLive()
            if (frozen != null) {
                if (scan.sawRows) continue
                val held = judgeHeldRecord(matcher, cursor, sinceOffset, frozen)?.takeIf { it.match != null }
                return WatchEnd(held?.match, minOf(held?.resumeAt ?: cursor, keepFrom))
            }
            if (!scan.sawRows) delay(minOf(LOG_POLL_INTERVAL_MS, windowMs - elapsedMs(startedNanos)))
        }
    }

    /**
     * The verdict on the held record: its matching row, or null when the whole record does not match. [resumeAt] is where a read after
     * the match goes on: the match's group end, or the start of the read when moving past the group would skip a record that is
     * still open or outside the check's window.
     */
    private class HeldVerdict(val match: LogRow?, val resumeAt: Long)

    /**
     * The held record at [cursor] (the first byte a plain read did not return) judged whole, or null when there is none or it does not
     * match even as it stands. When it does match as it stands, polls until the source releases it, at most [heldRecordGraceMs], and
     * judges only that record: rows written after it are past the deadline. A record still not released by then has no verdict: that
     * throws [UNSETTLED_LOG_RECORD_REASON] (a check reports it as an error, not a pass or a fail). A wait or watch that ends here keeps
     * [cursor]: a read from it gets the record whole.
     *
     * A held row the source marks [LogRow.settled] is whole already (a CRI stream's ended record behind another stream's open one): a
     * matching one decides at once, whichever held record it is in, so an open record before it never delays or hides it. Every held
     * row counts, not only the first record's: an open record of the other stream that matches as it stands, in a later held group, is
     * waited for like the first (the rows up to it were all written by the deadline; the source releases them in order). Records that start
     * at or after [limit], the log's size at the deadline, are past it.
     */
    private suspend fun judgeHeldRecord(matcher: LogRowMatcher, cursor: Long, since: Long, limit: Long): HeldVerdict? {
        val held = withContext(Dispatchers.IO) { source.readRowsIncludingHeld(cursor).rows }
        // A record still open from before the step can only end after the deadline: a later step's (see [ofTheStep]).
        val candidates = held.filter { it.canDecide(since, limit) }
        candidates.firstOrNull { it.settled && matcher.matchesWhole(it) }
            ?.let { return HeldVerdict(it, resumeAfter(held, it, cursor, since, limit)) }
        // The held rows up to the last one that matches as it stands are the ones written by the deadline that can decide.
        val judged = candidates.indexOfLast(matcher::matchesAsItStands) + 1
        if (judged == 0) return null
        val deadline = DeadlineRecords(candidates.take(judged))
        val graceStartedNanos = System.nanoTime()
        while (elapsedMs(graceStartedNanos) < heldRecordGraceMs) {
            // A record the deadline saw that ended meanwhile decides as soon as it is whole, even while the source still holds it back
            // behind another stream's open record (CRI). The deadline's records are found by where they start, so a record read only
            // now (one that crossed the step's marker, or started after the deadline) never takes the place of one of them.
            val again = withContext(Dispatchers.IO) { source.readRowsIncludingHeld(cursor).rows }
            ensureLive()
            val records = deadline.among(again)
            records.firstOrNull { it.settled && matcher.matchesWhole(it) }
                ?.let { return HeldVerdict(it, resumeAfter(again, it, cursor, since, limit)) }
            if (records.size == deadline.size && records.all { it.settled }) return NO_MATCH
            val chunk = withContext(Dispatchers.IO) { source.readRows(cursor) }
            ensureLive()
            // Released and whole: once every record the deadline saw is out, those are judged whole.
            val released = deadline.among(chunk.rows)
            if (released.size == deadline.size) {
                return released.firstOrNull(matcher::matchesWhole)
                    ?.let { HeldVerdict(it, resumeAfter(chunk.rows, it, cursor, since, limit)) } ?: NO_MATCH
            }
            // The held bytes turned out to hold no row at all (only lines a row is never made of).
            if (chunk.rows.isEmpty() && chunk.endOffset > cursor) return NO_MATCH
            delay(LOG_POLL_INTERVAL_MS)
        }
        error(UNSETTLED_LOG_RECORD_REASON)
    }

    /**
     * The records a check saw at its deadline, found again in a later read by where each starts ([LogRow.recordStartOffset]). A
     * [LogRow.fragment] never decides and is read again from another start, so it is not one of them.
     */
    private class DeadlineRecords(rows: List<LogRow>) {
        private val starts = rows.filterNot { it.fragment }.map { it.recordStartOffset }
        val size = starts.size

        fun among(rows: List<LogRow>): List<LogRow> {
            val byStart = buildMap {
                for (row in rows) {
                    if (!row.fragment) putIfAbsent(row.recordStartOffset, row)
                }
            }
            return starts.mapNotNull(byStart::get)
        }
    }

    /** Keep rows outside the check's window or still open when a reader could skip them by advancing past [match]'s group. */
    private fun resumeAfter(rows: List<LogRow>, match: LogRow, cursor: Long, since: Long, limit: Long): Long {
        var beforeMatch = true
        for (row in rows) {
            if (row === match) beforeMatch = false
            val skipped = beforeMatch || row.endOffset <= match.endOffset
            val open = row.held && !row.settled
            if (skipped && (open || !row.canDecide(since, limit))) return cursor
        }
        return match.endOffset
    }

    private fun List<LogRow>.startingBefore(limit: Long): List<LogRow> =
        if (limit == Long.MAX_VALUE) this else filter { it.recordStartOffset < limit }

    /**
     * Whether a row read for a check of the step that starts at [since] can decide it, with [limit] the log's size at its deadline. A
     * record that started in the step counts, even one that ends after the deadline. A CRI record that started before the step is the
     * step's only if it ended in it ([LogRow.stepOffset]) and is whole: one that ends after the deadline is a later step's, so the
     * verdict never depends on whether its end arrived before the check finished reading.
     */
    private fun LogRow.ofTheStep(since: Long, limit: Long): Boolean =
        recordStartOffset >= since || ((!held || settled) && stepOffset < limit)

    private fun LogRow.canDecide(since: Long, limit: Long): Boolean = recordStartOffset < limit && ofTheStep(since, limit)

    /**
     * [cursor]: where the next scan or a read after [match] goes on. [keepFrom]: where the scan
     * started when it left out a later step's record (one from before the step that ends after the deadline, see [ofTheStep]) and
     * read on past it: a read from there gets that record again. Null when it left none out.
     */
    private class MatchScan(
        val match: LogRow?,
        val cursor: Long,
        val sawRows: Boolean,
        val keepFrom: Long? = null,
    )

    /**
     * Reads one chunk from [cursor]; [MatchScan.sawRows] says there may be more to read right away (it had rows, or it moved on). Records
     * that start at or after [limit] are left out, and a chunk that has one is the last: those before it have been read. Only rows of the
     * step that starts at [since] can match ([ofTheStep]); the others still move the read on. Caught up
     * with what the source releases, it also looks at the rows it still holds back: a whole one ([LogRow.settled], a CRI record held
     * behind the other stream's open one) that matches decides now, not only at the deadline, which a step may not live to see.
     */
    private fun scanForMatch(matcher: LogRowMatcher, cursor: Long, since: Long, limit: Long): MatchScan {
        val chunk = source.readRows(cursor)
        val rows = chunk.rows.startingBefore(limit)
        val hit = rows.firstOrNull { it.ofTheStep(since, limit) && matcher.matchesWhole(it) }
        if (hit != null) return MatchScan(hit, resumeAfter(chunk.rows, hit, cursor, since, limit), sawRows = true)
        val keepFrom = cursor.takeIf { rows.any { !it.ofTheStep(since, limit) } }
        if (rows.size < chunk.rows.size) {
            // A read from here on starts with the first row left out, and takes its whole group (rows that share its end).
            val firstOut = chunk.rows.first { it.recordStartOffset >= limit }
            val resumeAt = rows.lastOrNull { it.endOffset < firstOut.endOffset }?.endOffset ?: cursor
            return MatchScan(null, resumeAt, sawRows = false, keepFrom = keepFrom)
        }
        // Skipped separators or frame gaps do not move the verdict past its deadline. A record that started in time may end later.
        // Past the deadline the read stops after the last row it took, never at the deadline itself: the log's size then can fall
        // inside a line, and a read resumed there (the result's offset) would start on a broken row.
        val scanEnd = if (chunk.endOffset <= limit) {
            chunk.endOffset
        } else {
            minOf(chunk.endOffset, maxOf(cursor, rows.maxOfOrNull { it.endOffset } ?: cursor))
        }
        val sawRows = rows.isNotEmpty() || scanEnd > cursor
        if (sawRows) return MatchScan(null, scanEnd, sawRows = true, keepFrom = keepFrom)
        val held = source.readRowsIncludingHeld(cursor).rows
        val settled = held.firstOrNull { it.held && it.settled && it.canDecide(since, limit) && matcher.matchesWhole(it) }
            ?: return MatchScan(null, scanEnd, sawRows = false)
        return MatchScan(settled, resumeAfter(held, settled, cursor, since, limit), sawRows = false)
    }

    private companion object {
        val NO_MATCH = HeldVerdict(null, 0L)
    }

    private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
}
