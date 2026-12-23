package com.indagium.capture

import com.indagium.utils.openLogTextReader
import com.indagium.utils.parseLogcat
import com.indagium.utils.readTextShared
import com.indagium.utils.unrollLogTimeline
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.File
import java.nio.file.Files

// Checks and derived data for a stopped session: recorder output validation, row timeline and sync anchor.

internal data class FinalizationInput(
    val indexRecordCount: Long,
    val firstElapsedMs: Long?,
    val lastElapsedMs: Long?,
    val lastVideoElapsedMs: Long?,
    val rowCount: Int,
)

internal fun requireRegularCaptureFile(file: File, label: String) {
    if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
        throw CaptureArchiveException("$label is missing or is not a regular file: $file")
    }
}

/** Validates the recorder's complete output before derived files are published. */
internal fun validateFinalizationInput(session: CaptureSession): FinalizationInput =
    if (session.storageVersion == CaptureStorageVersion.BLOCKS_V2) {
        validateSparseFinalizationInput(session)
    } else {
        validateLegacyFinalizationInput(session)
    }

private fun validateSparseFinalizationInput(session: CaptureSession): FinalizationInput {
    val metadata = session.syncMetadataOverride ?: CaptureSyncMetadata.parse(readTextShared(session.syncFile))
    val blocks = CaptureBlockIndex.read(
        session.blockIndexFile,
        session.logFile,
        maxIndexBytes = session.frozenBlockIndexBytes ?: session.blockIndexFile.length(),
        maxLogBytes = session.frozenLogBytes ?: session.logFile.length(),
    )
    require(metadata.logBytes == blocks.indexedLogBytes && metadata.rowCount == blocks.indexedRows) {
        "Capture block index does not match the sync metadata"
    }
    require(metadata.logBytes == session.logFile.length()) { "Capture sync metadata does not cover the capture log" }
    val firstElapsed = blocks.blocks.minOfOrNull(CaptureBlock::firstElapsedMs)
    val lastElapsed = blocks.blocks.maxOfOrNull(CaptureBlock::lastElapsedMs)
    val lastVideoElapsed = lastElapsed?.takeIf { elapsed ->
        session.videoStartElapsedMs?.let { videoStart -> elapsed - videoStart + session.manualOffsetMs >= 0L } == true
    }
    return FinalizationInput(blocks.blocks.size.toLong(), firstElapsed, lastElapsed, lastVideoElapsed, metadata.rowCount)
}

@Suppress("TooGenericExceptionCaught") // Normalize legacy file and parser failures into one finalization error.
private fun validateLegacyFinalizationInput(session: CaptureSession): FinalizationInput {
    val logBytes = session.logFile.length()
    val parsedLogCount = countLegacyLogRows(session.logFile)
    val state = LegacyFinalizationScanState(session, logBytes)
    try {
        session.indexFile.inputStream().use { base ->
            val input = LimitedInputStream(BufferedInputStream(base), session.indexFile.length())
            forEachCompleteLine(input, MAX_MAPPING_LINE_BYTES, rejectTrailingPartial = true) { line ->
                state.accept(parseIndexRecord(line))
            }
        }
    } catch (failure: CaptureArchiveException) {
        throw failure
    } catch (failure: Exception) {
        throw CaptureArchiveException(
            "Capture index could not be validated during finalization: ${failure.message ?: failure::class.simpleName}",
            failure,
        )
    }
    require(state.rowCount == parsedLogCount) {
        "Capture mapping row count ${state.rowCount} does not match parsed log row count $parsedLogCount"
    }
    return state.result()
}

@Suppress("TooGenericExceptionCaught") // Legacy text decoding and parser adapters can fail through different exception types.
private fun countLegacyLogRows(logFile: File): Long = try {
    logFile.inputStream().use { input ->
        openLogTextReader(input).useLines { lines ->
            lines.fold(0L) { count, line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("-----")) count + 1 else count
            }
        }
    }
} catch (failure: Exception) {
    throw CaptureArchiveException(
        "Capture log could not be parsed during finalization: ${failure.message ?: failure::class.simpleName}",
        failure,
    )
}

private class LegacyFinalizationScanState(private val session: CaptureSession, private val logBytes: Long) {
    private var indexRecordCount = 0L
    private var nextOrdinal = 1
    private var firstElapsedMs: Long? = null
    private var lastElapsedMs: Long? = null
    private var lastVideoElapsedMs: Long? = null
    private var previous: CaptureLogIndexRecord? = null

    val rowCount: Long get() = nextOrdinal - 1L

    fun accept(record: CaptureLogIndexRecord) {
        validateLegacyFinalizationRecord(record, previous, logBytes, nextOrdinal)
        previous = record
        indexRecordCount++
        record.rowOrdinal?.let { ordinal ->
            nextOrdinal++
            if (firstElapsedMs == null) firstElapsedMs = record.elapsedMs
            lastElapsedMs = record.elapsedMs
            if (isVideoElapsed(record.elapsedMs)) lastVideoElapsedMs = record.elapsedMs
        }
    }

    private fun isVideoElapsed(elapsedMs: Long): Boolean = session.videoStartElapsedMs?.let { videoStart ->
        elapsedMs - videoStart + session.manualOffsetMs >= 0L
    } == true

    fun result(): FinalizationInput = FinalizationInput(
        indexRecordCount,
        firstElapsedMs,
        lastElapsedMs,
        lastVideoElapsedMs,
        rowCount.toInt(),
    )
}

private fun validateLegacyFinalizationRecord(
    record: CaptureLogIndexRecord,
    previous: CaptureLogIndexRecord?,
    logBytes: Long,
    nextOrdinal: Int,
) {
    require(record.byteOffset >= 0 && record.byteLength >= 0) { "Capture index contains a negative byte range" }
    require(record.byteOffset <= logBytes - record.byteLength) { "Capture index points beyond the capture log boundary" }
    require(previous == null || record.byteOffset >= previous.byteOffset + previous.byteLength) {
        "Capture index byte ranges are not ordered"
    }
    require(previous == null || record.elapsedMs >= previous.elapsedMs) { "Capture index times are not ordered" }
    record.rowOrdinal?.let { ordinal ->
        require(ordinal == nextOrdinal) { "Capture index row ordinals are not contiguous at $ordinal (expected $nextOrdinal)" }
    }
}

/** Stream one export-local elapsed time for each parsed log row; no mapping row is retained in memory. */
internal fun writeTimelineRows(
    indexFile: File,
    frozenBytes: Long,
    destination: File,
    baseElapsedMs: Long,
    durationMs: Long,
    availabilityIntervals: List<CaptureAvailabilityInterval>,
) {
    require(indexFile.length() <= MAX_TIMELINE_BYTES) { "Capture timeline source exceeds the size limit" }
    require(baseElapsedMs >= 0L && durationMs >= 0L) { "Capture timeline has invalid bounds" }
    var rows = 0
    var previousElapsedMs: Long? = null
    destination.parentFile?.mkdirs()
    indexFile.inputStream().use { base ->
        val input = LimitedInputStream(BufferedInputStream(base), frozenBytes)
        destination.bufferedWriter(Charsets.UTF_8).use { output ->
            fun writeLine(line: String) {
                require(line.length <= MAX_MAPPING_LINE_BYTES) { "Capture timeline metadata line exceeds the size limit" }
                output.append(line).append('\n')
                require(destination.length() <= MAX_TIMELINE_BYTES) { "Capture timeline exceeds the size limit" }
            }
            writeLine(
                buildJsonObject {
                    put("type", "captureTimeline")
                    put("baseElapsedMs", baseElapsedMs)
                    put("durationMs", durationMs)
                }.toString(),
            )
            availabilityIntervals.forEach { interval ->
                require(interval.endElapsedMs != null && interval.endElapsedMs > interval.startElapsedMs) {
                    "Capture timeline contains an open or empty availability interval"
                }
                require(interval.startElapsedMs >= 0L && interval.endElapsedMs <= durationMs) {
                    "Capture timeline availability is outside its declared duration"
                }
                writeLine(
                    buildJsonObject {
                        put("type", "availability")
                        put("startMs", interval.startElapsedMs)
                        nullableLong("endMs", interval.endElapsedMs)
                        nullableString("bootIdBefore", interval.bootIdBefore)
                        nullableString("bootIdAfter", interval.bootIdAfter)
                        if (interval.rebootConfirmed == null) put("rebootConfirmed", JsonNull)
                        else put("rebootConfirmed", interval.rebootConfirmed)
                    }.toString(),
                )
            }
            forEachCompleteLine(input, MAX_MAPPING_LINE_BYTES) { line ->
                checkNotInterrupted()
                val record = parseIndexRecord(line)
                if (record.rowOrdinal != null) {
                    require(++rows <= MAX_MAPPING_ROWS) { "Capture timeline contains too many rows" }
                    require(record.elapsedMs >= baseElapsedMs) { "Capture timeline row precedes its export base" }
                    require(previousElapsedMs == null || record.elapsedMs >= previousElapsedMs!!) {
                        "Capture timeline times are not ordered"
                    }
                    previousElapsedMs = record.elapsedMs
                    writeLine(
                        buildJsonObject {
                            put("row", rows)
                            put("elapsedMs", record.elapsedMs - baseElapsedMs)
                        }.toString(),
                    )
                }
            }
        }
    }
}

/**
 * Archive v3's replacement for the old per-row `writeMapping` writer: reduces the same per-row
 * (elapsedMs, video position) evidence that function used to serialize wholesale into ONE sync
 * anchor (see [estimateCaptureSyncAnchor] and this file's own module doc).
 *
 * [logFile] is reopened and reparsed with [parseLogcat] rather than threading `ts` values through
 * [selectionIndex] (which only ever carried the host's own `elapsedMs`, never the row's own
 * device-embedded timestamp) — this guarantees the "log time" fed into the offset estimate is
 * produced by the EXACT SAME code path ([parseLogcat] + [unrollLogTimeline]) that AppState runs
 * over this same file at import time to build a manual anchor's elapsed timeline, so the two can
 * never disagree. For [export], [logFile] is the just-staged, already-selected `logcat.log`
 * (ordinals 1..N in export-local numbering); for [finalizeSessionInPlace], it is the session's own
 * full, never-restaged log (finalization keeps every row, so export-local ordinal == session
 * ordinal there). [selectionIndex] must be the SAME frozen, already-filtered index the caller used
 * to stage/select that same log: this ordinal
 * counter (one increment per row that carries a `rowOrdinal`) must stay in lockstep with the one
 * LogParser reproduces when the shipped log is reopened.
 */
internal fun computeCaptureSyncAnchor(
    logFile: File,
    selectionIndex: File,
    session: CaptureSession,
    clip: CaptureVideoClip?,
    includeRawVideo: Boolean = false,
): CaptureSyncAnchor? = computeCaptureSyncAnchor(
    logFile, selectionIndex, session.videoStartElapsedMs, session.manualOffsetMs, clip, includeRawVideo,
)

internal fun computeCaptureSyncAnchor(
    logFile: File,
    selectionIndex: File,
    videoStart: Long?,
    manualOffsetMs: Long,
    clip: CaptureVideoClip?,
    includeRawVideo: Boolean = false,
): CaptureSyncAnchor? {
    val logTimeByOrdinal = unrollLogTimeline(parseLogcat(logFile)).byId
    var ordinal = 0
    val samples = ArrayList<CaptureSyncSample>()
    forEachSelectedRecord(selectionIndex) { record ->
        if (record.rowOrdinal == null) return@forEachSelectedRecord
        ordinal += 1
        val sourceVideoMs = videoStart?.let { record.elapsedMs - it + manualOffsetMs }
        val exportedVideoMs = when {
            clip != null && sourceVideoMs != null && sourceVideoMs in clip.actualStartMs..clip.coveredEndMs ->
                sourceVideoMs - clip.actualStartMs
            includeRawVideo && sourceVideoMs != null && sourceVideoMs >= 0 -> sourceVideoMs
            else -> null
        }
        samples += CaptureSyncSample(ordinal, logTimeByOrdinal[ordinal], exportedVideoMs)
    }
    return estimateCaptureSyncAnchor(samples, videoDurationMs = clip?.durationMs)
}
