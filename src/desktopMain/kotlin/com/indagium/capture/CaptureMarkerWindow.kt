package com.indagium.capture

import com.indagium.model.LogEntry
import com.indagium.utils.parseLogcatLines
import com.indagium.utils.readTextShared
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile

// Read-only helpers behind AppState.markIssue's "Mark issue" press. Both scan only the blocks of the frozen sparse
// index that can hold a wanted row, within the flushed lengths the session boundary reports, so a press mid-write can
// never race the recorder's own in-flight append. A failure returns nothing rather than throwing: this backs an
// optional UI action, not an export users depend on for data integrity.

private const val MAX_MARKER_SYNC_BYTES = 16L * 1024 * 1024

/**
 * The first and last row ordinal whose capture time falls in [startMs, endMs], which Mark issue turns into a LogRef
 * block; null when no row does.
 */
fun ordinalRangeForElapsedWindow(session: CaptureSession, startMs: Long, endMs: Long): IntRange? {
    if (endMs < startMs || endMs < 0L) return null
    return runCatching {
        val source = sparseMarkerSource(session)
        var first: Int? = null
        var last: Int? = null
        val windowStart = startMs.coerceAtLeast(0L)
        // Blocks whose recorded envelope cannot be trusted for the final anchors (rows logged before the anchor existed,
        // manual corrections) are scanned too: their rows can resolve inside the window from outside the envelope.
        val candidates = source.index.candidateBlocksForResolvedElapsed(source.metadata, windowStart, endMs)
        candidates.forEach { block ->
            val envelopeInWindow = block.overlapsElapsed(windowStart, endMs)
            forEachSparseMarkerEntry(session.logFile, block) { ordinal, entry ->
                val elapsed = CaptureTimingResolver.sparsePoint(entry, ordinal, source.metadata)?.captureElapsedMs
                // A missing/uncertain timestamp cannot narrow a capture-time block further, so it counts only where the
                // block's own envelope overlaps the window.
                val inWindow = if (elapsed == null) envelopeInWindow else elapsed in startMs..endMs
                if (inWindow) {
                    first = minOf(first ?: ordinal, ordinal)
                    last = maxOf(last ?: ordinal, ordinal)
                }
            }
        }
        first?.let { it..requireNotNull(last) }
    }.getOrNull()
}

/**
 * Reads exact source ordinals, including untimestamped rows, within the frozen log boundary; each returned
 * [LogEntry.id] is its capture ordinal. A live tab may not have caught up with rows the recorder already flushed, so
 * callers merge this with what the tab has. A wanted ordinal that cannot be read is simply absent from the result.
 */
fun captureLogEntriesForOrdinals(session: CaptureSession, wantedOrdinals: Set<Int>): List<LogEntry> {
    val wanted = wantedOrdinals.filterTo(java.util.TreeSet()) { it in 1 until Int.MAX_VALUE }
    if (wanted.isEmpty()) return emptyList()
    return runCatching {
        val source = sparseMarkerSource(session)
        val hits = ArrayList<LogEntry>(wanted.size)
        source.index.candidateBlocksForRows(wanted.first(), wanted.last() + 1).forEach { block ->
            if (wanted.ceiling(block.firstRow)?.let { it < block.lastRowExclusive } != true) return@forEach
            forEachSparseMarkerEntry(session.logFile, block) { ordinal, entry ->
                if (ordinal in wanted) hits += entry
            }
        }
        hits
    }.getOrDefault(emptyList())
}

private data class SparseMarkerSource(val metadata: CaptureSyncMetadata, val index: CaptureBlockIndex)

private fun sparseMarkerSource(session: CaptureSession): SparseMarkerSource {
    val metadata = session.syncMetadataOverride ?: run {
        require(session.syncFile.length() in 1..MAX_MARKER_SYNC_BYTES) { "Capture timing metadata is missing or too large" }
        CaptureSyncMetadata.parse(readTextShared(session.syncFile))
    }
    val logBytes = session.frozenLogBytes ?: metadata.logBytes
    require(logBytes == metadata.logBytes) { "Capture timing metadata does not match the frozen log" }
    val anchors = session.manualSegmentAnchors.associateBy { it.segmentId }
    val corrected = if (anchors.isEmpty()) metadata else metadata.copy(
        segments = metadata.segments.map { segment ->
            anchors[segment.id]?.let { segment.copy(manualAnchor = it) } ?: segment
        },
    )
    val index = CaptureBlockIndex.read(
        indexFile = session.blockIndexFile,
        logFile = session.logFile,
        maxIndexBytes = session.frozenBlockIndexBytes ?: session.blockIndexFile.length(),
        maxLogBytes = logBytes,
        verifyByteRange = LongRange.EMPTY,
    )
    require(index.indexedRows == metadata.rowCount) { "Capture block row bounds do not match timing metadata" }
    return SparseMarkerSource(corrected, index)
}

private fun forEachSparseMarkerEntry(logFile: File, block: CaptureBlock, action: (Int, LogEntry) -> Unit) {
    CaptureBlockIndex.verifyBlock(logFile, block)
    RandomAccessFile(logFile, "r").use { input ->
        input.seek(block.byteEnd - 1L)
        require(input.read() == '\n'.code) { "Capture block ends inside a log row" }
    }
    logFile.inputStream().use { input ->
        input.channel.position(block.byteStart)
        val bounded = LimitedWindowInputStream(input, block.byteEnd - block.byteStart)
        var ordinal = block.firstRow
        bounded.bufferedReader(Charsets.UTF_8).forEachLine { raw ->
            val text = raw.trim()
            if (text.isNotEmpty() && !text.startsWith("-----")) {
                require(ordinal < block.lastRowExclusive) { "Capture block contains too many log rows" }
                val entry = parseLogcatLines(sequenceOf(raw), startId = ordinal).singleOrNull()
                requireNotNull(entry) { "Capture block row could not be parsed" }
                action(ordinal, entry)
                ordinal++
            }
        }
        require(ordinal == block.lastRowExclusive) { "Capture block row bounds do not match its log rows" }
    }
}

/** File-local duplicate of CaptureArchiveIo.kt's `LimitedInputStream`, so this window scan carries
 *  its own tiny copy of a two-method helper. */
private class LimitedWindowInputStream(delegate: InputStream, private var remaining: Long) : FilterInputStream(delegate) {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = super.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0) return -1
        val count = super.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count > 0) remaining -= count
        return count
    }
}
