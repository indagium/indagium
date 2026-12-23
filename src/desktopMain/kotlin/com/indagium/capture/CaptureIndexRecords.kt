package com.indagium.capture

import com.indagium.utils.MAX_ARCHIVE_ENTRY_BYTES
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.BufferedInputStream
import java.io.File

// The legacy per-row capture index: parsing its records and freezing a selection of them.

/** Spools the frozen legacy index to [destination] without retaining its rows in memory; returns its record count. */
internal fun freezeSelection(indexFile: File, frozenBytes: Long, frozenLogBytes: Long, destination: File): Long {
    val accumulator = FrozenSelectionAccumulator(frozenLogBytes)
    destination.bufferedWriter(Charsets.UTF_8).use { output ->
        indexFile.inputStream().use { base ->
            val input = LimitedInputStream(BufferedInputStream(base), frozenBytes)
            forEachCompleteLine(input, MAX_MAPPING_LINE_BYTES) { line ->
                checkNotInterrupted()
                accumulator.append(parseIndexRecord(line), line, output)
            }
        }
    }
    return accumulator.recordCount
}

private class FrozenSelectionAccumulator(private val frozenLogBytes: Long) {
    var recordCount = 0L
        private set
    private var mappingRecordCount = 0L
    private var logBytes = 0L
    private var spooledIndexBytes = 0L
    private var lastRecord: CaptureLogIndexRecord? = null

    fun append(record: CaptureLogIndexRecord, line: String, output: java.io.BufferedWriter) {
        validateRecord(record)
        lastRecord = record
        val encodedLineBytes = line.toByteArray(Charsets.UTF_8).size.toLong() + 1L
        require(spooledIndexBytes <= MAX_MAPPING_BYTES - encodedLineBytes) {
            "Selected capture mapping exceeds the size limit"
        }
        require(logBytes <= MAX_ARCHIVE_ENTRY_BYTES - record.byteLength) {
            "Selected capture log exceeds the size limit"
        }
        if (record.rowOrdinal != null) {
            require(mappingRecordCount < MAX_MAPPING_ROWS) { "Selected capture mapping has too many rows" }
            mappingRecordCount++
        }
        output.append(line)
        output.newLine()
        recordCount++
        logBytes += record.byteLength
        spooledIndexBytes += encodedLineBytes
    }

    private fun validateRecord(record: CaptureLogIndexRecord) {
        require(record.byteOffset >= 0 && record.byteLength >= 0) { "Capture index contains a negative byte range" }
        require(record.byteOffset <= frozenLogBytes - record.byteLength) {
            "Capture index points beyond the frozen log boundary"
        }
        val previous = lastRecord
        require(previous == null || record.byteOffset >= previous.byteOffset + previous.byteLength) {
            "Capture index byte ranges are not ordered"
        }
        require(previous == null || record.elapsedMs >= previous.elapsedMs) { "Capture index times are not ordered" }
    }
}

internal fun forEachSelectedRecord(indexFile: File, block: (CaptureLogIndexRecord) -> Unit) {
    indexFile.inputStream().use { input ->
        forEachCompleteLine(BufferedInputStream(input), MAX_MAPPING_LINE_BYTES, rejectTrailingPartial = true) { line ->
            block(parseIndexRecord(line))
        }
    }
}

// internal, not private: capture/CaptureMarkerWindow.kt's ordinalRangeForElapsedWindow and
// captureLogEntriesForOrdinals reuse this exact parser for the "Mark issue" window scan, per the
// restyle plan's Phase 3 — see that file's own header for why a second parser was not written.
internal fun parseIndexRecord(line: String): CaptureLogIndexRecord =
    parseIndexRecordFast(line) ?: parseIndexRecordJson(line)

private const val INDEX_KEY_OFFSET = "{\"byteOffset\":"
private const val INDEX_KEY_LENGTH = ",\"byteLength\":"
private const val INDEX_KEY_ELAPSED = ",\"elapsedMs\":"
private const val INDEX_KEY_ORDINAL = ",\"rowOrdinal\":"
private const val NO_NUMBER = Long.MIN_VALUE

/**
 * Allocation-free parse of the exact canonical line of a legacy `capture-index.jsonl`:
 * `{"byteOffset":N,"byteLength":N,"elapsedMs":N}` optionally followed by `,"rowOrdinal":N` before the
 * closing `}`. No whitespace, no other keys, no `null`; N is an optional `-` and decimal digits with
 * no leading zero. Returns null on ANY deviation (or a number out of range) so the caller falls back
 * to [parseIndexRecordJson], which keeps the original semantics and error messages.
 */
private fun parseIndexRecordFast(line: String): CaptureLogIndexRecord? {
    val end = line.length
    var pos = matchLiteral(line, 0, INDEX_KEY_OFFSET)
    val offsetEnd = canonicalNumberEnd(line, pos)
    val offset = parseCanonicalLong(line, pos, offsetEnd)
    pos = matchLiteral(line, offsetEnd, INDEX_KEY_LENGTH)
    val lengthEnd = canonicalNumberEnd(line, pos)
    val length = parseCanonicalLong(line, pos, lengthEnd)
    pos = matchLiteral(line, lengthEnd, INDEX_KEY_ELAPSED)
    val elapsedEnd = canonicalNumberEnd(line, pos)
    val elapsed = parseCanonicalLong(line, pos, elapsedEnd)
    var ordinal = NO_NUMBER
    var tail = elapsedEnd
    val ordinalStart = matchLiteral(line, tail, INDEX_KEY_ORDINAL)
    if (ordinalStart >= 0) {
        tail = canonicalNumberEnd(line, ordinalStart)
        ordinal = parseCanonicalLong(line, ordinalStart, tail)
        if (ordinal == NO_NUMBER) return null
    }
    val valid = offset != NO_NUMBER && length != NO_NUMBER && elapsed != NO_NUMBER &&
        length in Int.MIN_VALUE..Int.MAX_VALUE && (ordinalStart < 0 || ordinal in Int.MIN_VALUE..Int.MAX_VALUE) &&
        tail >= 0 && tail == end - 1 && line[tail] == '}'
    if (!valid) return null
    return CaptureLogIndexRecord(offset, length.toInt(), elapsed, if (ordinalStart < 0) null else ordinal.toInt())
}

/** Index just past [literal] when it matches [line] at [from], else -1 (also when [from] is already -1). */
private fun matchLiteral(line: String, from: Int, literal: String): Int =
    if (from >= 0 && line.startsWith(literal, from)) from + literal.length else -1

/** End index of `-?(0|[1-9][0-9]*)` starting at [from], or -1 when there is no canonical number there. */
private fun canonicalNumberEnd(line: String, from: Int): Int {
    if (from < 0) return -1
    var i = from
    val negative = i < line.length && line[i] == '-'
    if (negative) i++
    val digitsStart = i
    while (i < line.length && line[i] in '0'..'9') i++
    val digits = i - digitsStart
    val leadingZero = digits > 0 && line[digitsStart] == '0' && (digits > 1 || negative)
    return if (digits == 0 || leadingZero) -1 else i
}

/** Parses the canonical number in [from, to) into a Long; [NO_NUMBER] on a miss or overflow. */
private fun parseCanonicalLong(line: String, from: Int, to: Int): Long {
    if (to < 0) return NO_NUMBER
    val negative = line[from] == '-'
    val limit = if (negative) Long.MIN_VALUE else -Long.MAX_VALUE
    val multMin = limit / 10
    var acc = 0L
    for (i in (if (negative) from + 1 else from) until to) {
        val d = line[i] - '0'
        // Accumulate negatively so Long.MIN_VALUE is representable; overflow => fall back.
        if (acc < multMin) return NO_NUMBER
        acc *= 10
        if (acc < limit + d) return NO_NUMBER
        acc -= d
    }
    return if (negative) acc else -acc
}

internal fun parseIndexRecordJson(line: String): CaptureLogIndexRecord {
    val root = Json.parseToJsonElement(line).jsonObject
    val offset = root.long("byteOffset") ?: error("Capture index row is missing byteOffset")
    val length = root.int("byteLength") ?: error("Capture index row is missing byteLength")
    val elapsed = root.long("elapsedMs") ?: error("Capture index row is missing elapsedMs")
    val ordinalElement = root["rowOrdinal"]
    val ordinal = if (ordinalElement == null || ordinalElement is JsonNull) null else (ordinalElement as? JsonPrimitive)?.content?.toIntOrNull()
        ?: error("Capture index row has an invalid rowOrdinal")
    return CaptureLogIndexRecord(offset, length, elapsed, ordinal)
}
