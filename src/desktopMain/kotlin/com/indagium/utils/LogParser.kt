package com.indagium.utils

import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import java.io.File
import java.io.InputStream

// Threadtime:  MM-DD HH:MM:SS.mmm  PID  TID Level Tag: message
// Level accepts VDIWEA plus F (FATAL) — see androidLogLevelFrom() below for why F maps to
// LogLevel.A instead of getting its own enum constant.
private val RE_THREADTIME = Regex("""^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+)\s+(\d+)\s+(\d+)\s+([VDIWEAF])\s+([^:]+):\s*(.*)$""")

// Some bug-report/capture wrappers retain the source timezone between the timestamp and the
// thread columns. Also accept year-qualified timestamps from newer logcat exports. The offset is
// syntax, not part of LogEntry.ts (which intentionally stores local time-of-day only).
private val RE_THREADTIME_WITH_OFFSET = Regex(
    """^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+|\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}\.\d+)""" +
        """(?:\s*([+-]\d{2}:?\d{2}|Z))\s+(\d+)\s+(\d+)\s+([VDIWEAF])\s+([^:]+):\s*(.*)$""",
)

// Two RAW wrappers occur in captured files: Android's `I/RAW: ...` tag form (optionally with an
// outer pid) and the whitespace form `I RAW: ...`. Do not normalize unless the payload is itself
// a complete structured logcat row; the ordinary RAW fallback below remains authoritative.
private val RE_RAW_WRAPPER = Regex("""^I/RAW(?:\s*\(\s*\d+\s*\))?(?:[ \t]+|:[ \t]*)(.+)$|^I[ \t]+RAW\s*:[ \t]*(.+)$""")

// Time:        MM-DD HH:MM:SS.mmm Level/Tag( PID): message
private val RE_TIME       = Regex("""^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+)\s+([VDIWEAF])/([^(]+)\(\s*(\d+)\):\s*(.*)$""")

// Brief:       Level/Tag( PID): message
private val RE_BRIEF      = Regex("""^([VDIWEAF])/([^(]+)\(\s*(\d+)\):\s*(.*)$""")

// Bare time:   HH:MM:SS.mmm Level/Tag: message
private val RE_BARE       = Regex("""^(\d{2}:\d{2}:\d{2}\.\d+)\s+([VDIWEAF])/([^:]+):\s*(.*)$""")

private const val TEXT_SNIFF_BYTES = 8000

// Android also emits 'F' for FATAL (libc/DEBUG tombstone lines use it, e.g. "F libc  : Fatal
// signal 6"), one tier above 'E' in Android's own log-level tooling — the same tier as 'A'
// (ASSERT), which is how logcat's own `-v` formatter groups it. LogLevel is a persisted enum
// whose .key char round-trips through filter chips, AutosaveCodec, and FilterCodec, so adding an
// F-specific constant would mean teaching every one of those a level logcat itself doesn't have a
// separate filter flag for. Mapping to the existing A tier keeps a tombstone's severity visible
// and filterable without widening that surface; LogLevel.from() is left untouched (still V for any
// unrecognized char) so this mapping stays local to parsing Android's own level chars.
private fun androidLogLevelFrom(c: Char): LogLevel = if (c == 'F') LogLevel.A else LogLevel.from(c)

// Sniffs the first few KB for NUL bytes (the same heuristic git/most editors use to distinguish
// text from binary), while allowing an aligned UTF-16 layout, so files can be opened by content,
// not just by extension.
fun isLikelyTextFile(file: File): Boolean {
    if (!file.isFile) return false
    return runCatching { file.inputStream().use { isLikelyTextStream(it) } }.getOrDefault(false)
}

// Same content sniff as isLikelyTextFile, but for a stream that isn't backed by a File — e.g. a
// zip entry (see BugReportZip.kt), which can't be opened as a File without extracting it.
fun isLikelyTextStream(stream: InputStream): Boolean =
    runCatching { isLikelyTextSample(stream.readNBytes(TEXT_SNIFF_BYTES)) }.getOrDefault(false)

// Deliberately sequential even for multi-GB files: a byte-range-chunked parallel parse (and a
// batch-pipeline variant for archive streams) was implemented and benchmarked at ~1.7x SLOWER
// than this on a 1.5GB/10.6M-line fixture — parsing here is allocation/GC-bound, not CPU-bound,
// so extra threads just contend on the collector while the id fix-up pass doubles allocations.
fun parseLogcat(file: File): List<LogEntry> =
    file.inputStream().use { stream ->
        openLogTextReader(stream).useLines { lines -> parseLogcatLines(lines) }
    }

// Reusable core: parseLogcat(file) is the common case, but a bug-report zip entry (BugReportZip.kt)
// or a live-tailed file (future work) needs to parse a Sequence<String> without a backing File,
// optionally continuing a tab's existing id counter rather than restarting at 1.
fun parseLogcatLines(lines: Sequence<String>, startId: Int = 1): List<LogEntry> {
    var id = startId
    // A multi-GB logcat has millions of lines but only a handful of distinct tags — interning
    // them collapses millions of duplicate Strings into shared references (hundreds of MB saved).
    val tagCache = HashMap<String, String>()
    val internTag: (String) -> String = { tag -> tagCache.getOrPut(tag) { tag } }

    return lines.mapNotNull { raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("-----")) return@mapNotNull null

        parseStructuredLogcatLine(line, id, internTag)?.let { parsed ->
            id++
            return@mapNotNull parsed
        }
        val wrappedPayload = RE_RAW_WRAPPER.matchEntire(line)?.let { m ->
            m.groupValues.drop(1).firstOrNull(String::isNotEmpty)
        }
        wrappedPayload?.let { payload ->
            parseStructuredLogcatLine(payload, id, internTag)?.let { parsed ->
                id++
                return@mapNotNull parsed
            }
        }

        LogEntry(id++, "", LogLevel.I, "RAW", raw.trimEnd())
    }.toList()
}

// Each match* helper below owns exactly one regex alternative's LogEntry construction, so
// parseStructuredLogcatLine itself can chain them with `?:` instead of an early `return` per
// alternative (ReturnCount's guard-clause-style limit counts every one of those).
private fun matchThreadtimeWithOffset(line: String, id: Int, intern: (String) -> String): LogEntry? {
    val m = RE_THREADTIME_WITH_OFFSET.matchEntire(line) ?: return null
    val (tag, message) = splitLogcatTagAndMessage(line, m, tagGroup = 6)
    val dateAndTime = m.groupValues[1]
    val monthDayPrefixed = dateAndTime.length > DATE_PREFIX_LENGTH && dateAndTime[2] == '-'
    val ts = if (monthDayPrefixed) {
        stripDatePrefix(dateAndTime)
    } else {
        dateAndTime.substringAfterLast(' ').substringAfter('T')
    }
    // "MM-DD ..." or the year-qualified "YYYY-MM-DD..." — the year itself is deliberately dropped.
    val day = if (monthDayPrefixed) dayOfYearOf(dateAndTime, 0, 3) else dayOfYearOf(dateAndTime, 5, 8)
    return LogEntry(
        id, ts, androidLogLevelFrom(m.groupValues[5][0]), intern(tag.trim()), message,
        pid = m.groupValues[3].toIntOrNull() ?: 0,
        tid = m.groupValues[4].toIntOrNull() ?: 0,
        dayOfYear = day,
    )
}

private fun matchThreadtime(line: String, id: Int, intern: (String) -> String): LogEntry? {
    val m = RE_THREADTIME.matchEntire(line) ?: return null
    val (tag, message) = splitLogcatTagAndMessage(line, m, tagGroup = 5)
    return LogEntry(
        id, stripDatePrefix(m.groupValues[1]),
        androidLogLevelFrom(m.groupValues[4][0]), intern(tag.trim()), message,
        pid = m.groupValues[2].toIntOrNull() ?: 0,
        tid = m.groupValues[3].toIntOrNull() ?: 0,
        dayOfYear = dayOfYearOf(m.groupValues[1], 0, 3),
    )
}

private fun matchTime(line: String, id: Int, intern: (String) -> String): LogEntry? {
    val m = RE_TIME.matchEntire(line) ?: return null
    return LogEntry(
        id, stripDatePrefix(m.groupValues[1]),
        androidLogLevelFrom(m.groupValues[2][0]), intern(m.groupValues[3].trim()), m.groupValues[5],
        pid = m.groupValues[4].toIntOrNull() ?: 0,
        dayOfYear = dayOfYearOf(m.groupValues[1], 0, 3),
    )
}

private fun matchBare(line: String, id: Int, intern: (String) -> String): LogEntry? {
    val m = RE_BARE.matchEntire(line) ?: return null
    val (tag, message) = splitLogcatTagAndMessage(line, m, tagGroup = 3)
    return LogEntry(id, m.groupValues[1], androidLogLevelFrom(m.groupValues[2][0]), intern(tag.trim()), message)
}

private fun matchBrief(line: String, id: Int, intern: (String) -> String): LogEntry? {
    val m = RE_BRIEF.matchEntire(line) ?: return null
    return LogEntry(
        id, "", androidLogLevelFrom(m.groupValues[1][0]), intern(m.groupValues[2].trim()), m.groupValues[4],
        pid = m.groupValues[3].toIntOrNull() ?: 0,
    )
}

private fun splitLogcatTagAndMessage(line: String, match: MatchResult, tagGroup: Int): Pair<String, String> {
    val tag = checkNotNull(match.groups[tagGroup])
    val delimiter = logcatTagDelimiter(line, tag.range.first)
    if (delimiter == tag.range.last + 1) return tag.value to match.groupValues[tagGroup + 1]
    return line.substring(tag.range.first, delimiter) to line.substring(delimiter + 1).trimStart()
}

// Vendor tags can contain bracketed fields such as [18:50:55.795484], whose colons do not end the tag. Logcat writes
// ": " after the tag, so a colon followed by a space ends it even inside brackets: the '[' of a cut-off tag is never
// closed, and a ']' in the message must not count for it. Once a colon was skipped, the next one outside the brackets
// must be such a ": " too. Otherwise the brackets were not a field of the tag, and the first colon ends it.
private fun logcatTagDelimiter(line: String, tagStart: Int): Int {
    // Runs for every row, and the first colon almost always decides, so the brackets are only looked at when it does not.
    val firstColon = line.indexOf(':', tagStart)
    if (firstColon == -1 || endsLogcatTag(line, firstColon)) return firstColon
    var bracketDepth = 0
    for (index in tagStart until line.length) {
        when (line[index]) {
            '[' -> bracketDepth++
            ']' -> if (bracketDepth > 0) bracketDepth--
            ':' -> {
                if (endsLogcatTag(line, index)) return index
                if (bracketDepth == 0) return firstColon
            }
        }
    }
    return firstColon
}

private fun endsLogcatTag(line: String, colon: Int): Boolean = colon == line.lastIndex || line[colon + 1].isSeparator()

private fun parseStructuredLogcatLine(
    line: String,
    id: Int,
    intern: (String) -> String,
): LogEntry? {
    parseThreadtimeFast(line)?.let { p ->
        return LogEntry(id, p.ts, p.level, intern(p.tag), p.msg, pid = p.pid, tid = p.tid, dayOfYear = p.dayOfYear)
    }
    return matchThreadtimeWithOffset(line, id, intern)
        ?: matchThreadtime(line, id, intern)
        ?: matchTime(line, id, intern)
        ?: matchBare(line, id, intern)
        ?: matchBrief(line, id, intern)
}

// LogEntry.ts deliberately carries no date (see LogTime.parseMillisOfDay, which requires a bare
// "HH:MM:SS[.frac]" and rejects anything else outright). RE_THREADTIME/RE_TIME both capture
// "MM-DD<\s+>HH:MM:SS.frac" as one group, so the date has to come off here.
//
// This used to be `substringAfter(' ')`, which only works for a SINGLE space: dumpstate/bugreport
// logs that align the columns with two spaces left ts as " HH:MM:SS.frac" (leading space), and a
// tab separator left the date attached entirely. Both then failed parseMillisOfDay, so EVERY row
// became untimestamped — which silently disabled the whole video<->log time mapping (empty elapsed
// timeline => AppState.videoFollowMapping reports NO_ANCHOR) as well as the Δt column, while the
// rows themselves still displayed and filtered normally. The date is exactly the 5 chars the regex
// matched, so drop those and trim whatever whitespace the log used to separate the columns.
private fun stripDatePrefix(dateAndTime: String): String = dateAndTime.substring(DATE_PREFIX_LENGTH).trimStart()

private const val DATE_PREFIX_LENGTH = 5

// Decodes the two-digit month at [monthAt] and day at [dayAt] of a prefix the caller has already
// matched as digits (regex groups / digits() checks) into LogEntry.dayOfYear. NO_DATE for an
// out-of-range month or day (e.g. "13-45"), which then simply keeps that row on the undated path.
private fun dayOfYearOf(text: String, monthAt: Int, dayAt: Int): Short {
    val month = (text[monthAt] - '0') * 10 + (text[monthAt + 1] - '0')
    val day = (text[dayAt] - '0') * 10 + (text[dayAt + 1] - '0')
    return logDaySlot(month, day)
}

private class ThreadtimeParts(
    val ts: String,
    val level: LogLevel,
    val tag: String,
    val msg: String,
    val pid: Int,
    val tid: Int,
    val dayOfYear: Short,
)

private const val LEVEL_CHARS = "VDIWEAF"

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

// Space or tab only — deliberately narrower than regex \s (which also matches \n\r\f\x0B, chars
// that can't survive line splitting anyway); anything narrower just falls back to the regex.
private fun Char.isSeparator(): Boolean = this == ' ' || this == '\t'

// Hand-rolled equivalent of RE_THREADTIME for the format that realistically appears at >1GB —
// several times faster than four sequential Regex.matchEntire attempts per line. Deliberately
// accepts a subset of what the regex accepts and produces identical fields for those lines;
// anything it can't parse falls back to the regex chain, so behavior can only match, never
// diverge (e.g. digit/whitespace classes here are ASCII-only, stricter than \d/\s).
@Suppress("ReturnCount", "CyclomaticComplexMethod")
private fun parseThreadtimeFast(line: String): ThreadtimeParts? {
    val n = line.length
    var i = 0

    fun digits(from: Int, count: Int): Boolean {
        if (from + count > n) return false
        for (k in from until from + count) if (!line[k].isAsciiDigit()) return false
        return true
    }

    // MM-DD
    if (n < 5 || !digits(0, 2) || line[2] != '-' || !digits(3, 2)) return null
    i = 5
    val dateEnd = i
    while (i < n && line[i].isSeparator()) i++
    if (i == dateEnd) return null
    // HH:MM:SS.d+
    if (i + 8 >= n || !digits(i, 2) || !digits(i + 3, 2) || !digits(i + 6, 2)) return null
    if (line[i + 2] != ':' || line[i + 5] != ':' || line[i + 8] != '.') return null
    val timeStart = i
    i += 9
    val fracStart = i
    while (i < n && line[i].isAsciiDigit()) i++
    if (i == fracStart) return null
    // Sliced from the already-known time offset rather than stripping the date back off the whole
    // prefix — equivalent to the regex path's stripDatePrefix() for every separator the loop above
    // accepts (one space, several spaces, tabs), which a `substringAfter(' ')` here was not.
    val ts = line.substring(timeStart, i)

    fun spacesThenInt(start: Int): Pair<Int, Int>? {
        var p = start
        while (p < n && line[p].isSeparator()) p++
        if (p == start) return null
        val numStart = p
        var value = 0L
        var overflow = false
        while (p < n && line[p].isAsciiDigit()) {
            value = value * 10 + (line[p] - '0')
            if (value > Int.MAX_VALUE) {
                overflow = true
                value = 0
            }
            p++
        }
        if (p == numStart) return null
        // toIntOrNull-compatible: an overflowing pid/tid becomes 0, same as the regex path.
        return (if (overflow) 0 else value.toInt()) to p
    }

    val (pid, afterPid) = spacesThenInt(i) ?: return null
    val (tid, afterTid) = spacesThenInt(afterPid) ?: return null

    var p = afterTid
    while (p < n && line[p].isSeparator()) p++
    if (p == afterTid || p >= n || line[p] !in LEVEL_CHARS) return null
    val level = androidLogLevelFrom(line[p])
    p++
    val beforeTag = p
    while (p < n && line[p].isSeparator()) p++
    if (p == beforeTag) return null
    val tagStart = p
    val colon = logcatTagDelimiter(line, tagStart)
    if (colon <= tagStart) return null
    val tag = line.substring(tagStart, colon).trim()
    if (tag.isEmpty()) return null
    p = colon + 1
    while (p < n && line[p].isSeparator()) p++
    return ThreadtimeParts(ts, level, tag, line.substring(p), pid, tid, dayOfYearOf(line, 0, 3))
}
