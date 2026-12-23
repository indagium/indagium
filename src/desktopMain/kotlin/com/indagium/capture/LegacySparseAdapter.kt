package com.indagium.capture

import com.indagium.utils.parseLogcatLines
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

// Converts a legacy per-row capture index into a temporary sparse index, so one export path serves both.

internal data class LegacySparseAdapter(val session: CaptureSession, val directory: File)

/** Converts an old retained per-row index into a temporary sparse index without creating another
 *  per-row cache. The old per-row elapsed values are used only as transient estimator input; the
 *  resulting portable metadata keeps one compact anchor per continuous clock segment. */
internal fun buildLegacySparseAdapter(session: CaptureSession, parent: File): LegacySparseAdapter {
    require(session.logFile.isFile && session.indexFile.isFile) { "Legacy capture log or index is missing" }
    val directory = Files.createTempDirectory(parent.toPath(), LEGACY_ADAPTER_DIRECTORY_PREFIX).toFile()
    registerLegacyAdapterDirectory(directory)
    val blockFile = File(directory, "mapping/blocks.jsonl")
    val syncFile = File(directory, "timeline/sync.json")
    val tracker = CaptureSyncRecorder(session.startedEpochMs)
    val checkpointMs = session.effectiveSnapshotCheckpointMs
    val indexBytes = session.frozenBlockIndexBytes ?: session.indexFile.length()
    val logBytes = session.frozenLogBytes ?: session.logFile.length()
    require(indexBytes in 0..session.indexFile.length()) { "Legacy capture index is shorter than its frozen boundary" }
    require(logBytes in 0..session.logFile.length()) { "Legacy capture log is shorter than its frozen boundary" }
    var completed = false
    try {
        val conversion = convertLegacySparseIndex(session, blockFile, indexBytes, logBytes, checkpointMs, tracker)
        val rowCount = conversion.rowCount
        val tracked = tracker.snapshot(
            logBytes = logBytes,
            rowCount = rowCount,
            elapsedMs = maxOf(session.elapsedMs, conversion.lastElapsedMs),
            finalize = true,
        )
        val metadata = legacyConversionMetadata(tracked, conversion.driftedSegments)
        syncFile.parentFile?.mkdirs()
        syncFile.writeText(metadata.toJson(), Charsets.UTF_8)
        val adapter = LegacySparseAdapter(
            session.copy(
                storageVersion = CaptureStorageVersion.BLOCKS_V2,
                blockIndexFileOverride = blockFile,
                syncMetadataOverride = metadata,
                manualSegmentAnchors = emptyList(),
                frozenLogBytes = logBytes,
                frozenBlockIndexBytes = blockFile.length(),
                logCheckpointByteOffset = session.logCheckpointByteOffset.takeIf { it >= 0L }
                    ?: conversion.inferredCursorByteOffset,
                logCheckpointRowOrdinal = if (session.logCheckpointByteOffset >= 0L) {
                    session.logCheckpointRowOrdinal
                } else {
                    conversion.inferredCursorRowOrdinal
                },
            ),
            directory,
        )
        completed = true
        return adapter
    } finally {
        if (!completed) releaseLegacyAdapterDirectory(directory)
    }
}

private data class LegacySparseConversion(
    val rowCount: Int,
    val lastElapsedMs: Long,
    val inferredCursorByteOffset: Long,
    val inferredCursorRowOrdinal: Int,
    val driftedSegments: Set<Int>,
)

private class LegacySparseConversionState(
    private val session: CaptureSession,
    private val checkpointMs: Long,
    private val tracker: CaptureSyncRecorder,
) {
    var expectedByte = 0L
        private set
    var nextRow = 1
        private set
    var lastElapsedMs = 0L
        private set
    var inferredCursorByteOffset = -1L
        private set
    var inferredCursorRowOrdinal = 0
        private set
    private var crossedLegacyCheckpoint = false
    val driftedSegments = HashSet<Int>()

    fun append(record: CaptureLogIndexRecord, log: RandomAccessFile, writer: CaptureBlockWriter, logBytes: Long) {
        validateLegacyIndexRecord(record, expectedByte, nextRow, logBytes)
        val raw = ByteArray(record.byteLength)
        log.seek(record.byteOffset)
        log.readFully(raw)
        observeLegacyIndexRecord(record, raw, writer)
        updateLegacyCursor(record)
        lastElapsedMs = maxOf(lastElapsedMs, record.elapsedMs)
        expectedByte += record.byteLength
    }

    private fun observeLegacyIndexRecord(record: CaptureLogIndexRecord, raw: ByteArray, writer: CaptureBlockWriter) {
        val text = raw.toString(Charsets.UTF_8)
        val row = record.rowOrdinal
        val parsed = row?.let { parseLogcatLines(sequenceOf(text), startId = it).singleOrNull() }
        val synthetic = text.contains("IndagiumCapture:")
        val segmentId = if (row != null) {
            tracker.observe(row, text, record.elapsedMs, eligibleForAnchor = parsed != null && !synthetic)
        } else {
            (nextRow - 1).takeIf { it > 0 }?.let(tracker::segmentIdForRow)
        }
        val timing = tracker.rowTiming(text, record.elapsedMs, resolvable = row != null && parsed != null && !synthetic)
        val resolved = timing.resolvedElapsedMs
        if (resolved != null && segmentId != null && captureTimingsDiffer(resolved, record.elapsedMs)) {
            driftedSegments += segmentId
        }
        writer.append(record.byteOffset, raw, row, record.elapsedMs, segmentId, resolved, envelopeSettled = timing.settled)
        if (row != null) nextRow++
    }

    private fun updateLegacyCursor(record: CaptureLogIndexRecord) {
        if (session.logCheckpointByteOffset >= 0L || checkpointMs < 0L) return
        if (!crossedLegacyCheckpoint && record.elapsedMs <= checkpointMs) {
            inferredCursorByteOffset = record.byteOffset + record.byteLength
            inferredCursorRowOrdinal = nextRow - 1
        } else if (record.elapsedMs > checkpointMs) {
            crossedLegacyCheckpoint = true
        }
    }

    fun result(): LegacySparseConversion = LegacySparseConversion(
        rowCount = nextRow - 1,
        lastElapsedMs = lastElapsedMs,
        inferredCursorByteOffset = inferredCursorByteOffset,
        inferredCursorRowOrdinal = inferredCursorRowOrdinal,
        driftedSegments = driftedSegments,
    )
}

private fun convertLegacySparseIndex(
    session: CaptureSession,
    blockFile: File,
    indexBytes: Long,
    logBytes: Long,
    checkpointMs: Long,
    tracker: CaptureSyncRecorder,
): LegacySparseConversion {
    val state = LegacySparseConversionState(session, checkpointMs, tracker)
    RandomAccessFile(session.logFile, "r").use { log ->
        CaptureBlockWriter(blockFile).use { writer ->
            session.indexFile.inputStream().use { base ->
                val input = LimitedInputStream(BufferedInputStream(base), indexBytes)
                forEachCompleteLine(input, MAX_MAPPING_LINE_BYTES, rejectTrailingPartial = true) { line ->
                    checkNotInterrupted()
                    state.append(parseIndexRecord(line), log, writer, logBytes)
                }
            }
            writer.freeze()
        }
    }
    require(state.expectedByte == logBytes) { "Legacy capture index does not cover the complete log" }
    return state.result()
}

private fun validateLegacyIndexRecord(record: CaptureLogIndexRecord, expectedByte: Long, nextRow: Int, logBytes: Long) {
    require(record.byteOffset == expectedByte && record.byteLength > 0) {
        "Legacy capture index has a gap or invalid byte range"
    }
    require(record.byteOffset <= logBytes - record.byteLength) { "Legacy capture index exceeds the log boundary" }
    require(record.rowOrdinal == null || record.rowOrdinal == nextRow) { "Legacy capture row bounds are invalid" }
}

private fun legacyConversionMetadata(
    tracked: CaptureSyncMetadata,
    driftedSegments: Set<Int>,
): CaptureSyncMetadata = if (driftedSegments.isEmpty()) {
    tracked
} else {
    tracked.copy(
        segments = tracked.segments.map { segment ->
            if (segment.id in driftedSegments) segment.copy(reliability = CaptureSyncReliability.UNCERTAIN) else segment
        },
        uncertainBoundary = true,
    )
}
