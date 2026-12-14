package com.indagium.ui

import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.logcatRowLines
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.utils.TS_UNKNOWN
import com.indagium.utils.canonicalDltParsedTime
import com.indagium.utils.parseMillisOfDay
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1_000L

/**
 * A row's receive time on the host clock (epoch ms), or null when the row says none. Used to find the rows around a "Mark issue"
 * press in a DLT or script capture, whose markers live on the host clock like the rest of the recording.
 *
 * - DLT profile: the storage header time (for a DLT TCP capture that is the receive time).
 * - A text row with [timing]: the receipt of its physical line. Logcat omits blank lines and separators, so map the
 *   current snapshot of [rowCount] rows back to [recording] before looking up their receipts.
 * - Otherwise the row's parsed time. A Logcat-profile row carries none (only a bare time of day, no date and no zone), so its
 *   time of day is read as the host's local time on the day nearest [referenceEpochMs]: right for a device whose clock and zone
 *   agree with this computer's, and a miss (an empty window) for one that does not.
 */
internal fun streamRowEpochMs(
    profile: LogFormatProfile,
    timing: ScriptLogReceiptTiming?,
    referenceEpochMs: Long,
    recording: File? = null,
    rowCount: Int = 0,
): (Int, LogEntry) -> Long? {
    if (profile.engine == LogFormatEngine.DLT) return { _, entry -> canonicalDltParsedTime(entry)?.epochMillis }
    val logcat = profile.engine == LogFormatEngine.LOGCAT
    val lines = if (logcat && timing != null && recording != null) markerRowLines(recording, rowCount) else null
    val zone = ZoneId.systemDefault()
    return { position, entry ->
        val line = entry.sourceStartLine ?: lines?.getOrNull(position)
        val received = if (timing != null && line != null) timing.epochMillis(line) else null
        received ?: entry.parsedTime?.epochMillis ?: if (logcat) timeOfDayEpochMs(entry.ts, referenceEpochMs, zone) else null
    }
}

private fun markerRowLines(recording: File, rowCount: Int): LongArray? = try {
    logcatRowLines(recording, recording.length(), rowCount)
} catch (_: IOException) {
    // The recording may disappear during the trailing wait. Keep the parsed-time fallback.
    null
}

/** [ts] (`HH:MM:SS[.fraction]`) as local time on whichever day lies nearest [referenceEpochMs]; null when it is not a time of day. */
private fun timeOfDayEpochMs(ts: String, referenceEpochMs: Long, zone: ZoneId): Long? {
    val millisOfDay = parseMillisOfDay(ts)
    if (millisOfDay == TS_UNKNOWN) return null
    val dayStart = Instant.ofEpochMilli(referenceEpochMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
    return listOf(-1L, 0L, 1L).map { days -> dayStart + days * MILLIS_PER_DAY + millisOfDay }
        .minBy { candidate -> abs(candidate - referenceEpochMs) }
}
