package com.indagium.capture

import com.indagium.utils.MAX_ARCHIVE_ENTRY_BYTES
import com.indagium.utils.parseLogcatLines
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

// Range and row selection over the sparse block index, and staging the selected log for an export.

internal data class SparseExportStage(
    val logFile: File,
    val blockIndexFile: File,
    val syncFile: File,
    val metadata: CaptureSyncMetadata,
    val recordCount: Long,
    val rowCount: Int,
    val logBytes: Long,
    val firstElapsedMs: Long?,
    val lastElapsedMs: Long?,
    val uncertainBoundary: Boolean,
    val markerClips: List<CaptureArchiveMarker>,
    val sourceEndByteOffset: Long?,
    val sourceEndRowOrdinal: Int?,
)

private data class SparseCandidateLine(
    val raw: ByteArray,
    val sourceByteOffset: Long,
    val rowOrdinal: Int?,
    val block: CaptureBlock,
    val entry: com.indagium.model.LogEntry?,
    val point: CaptureTimingPoint?,
)

internal data class SparseScanContext(
    val session: CaptureSession,
    val metadata: CaptureSyncMetadata,
    val timing: CaptureTimeline,
    val blockIndex: CaptureBlockIndex,
    val frozenBlockBytes: Long,
    val frozenLogBytes: Long,
    /** Export always verifies each block's SHA-256 before trusting its bytes; the preview skips it (it never publishes them). */
    val verifyBlocks: Boolean = true,
)

internal data class SparseLineFilter(
    val selectedStartMs: Long,
    val selectedEndMs: Long,
    val selectedFirstRowOrdinal: Int? = null,
    val selectedLastRowOrdinal: Int? = null,
    val sourceCursorByteOffset: Long? = null,
    val sourceCursorRowOrdinal: Int? = null,
)

internal data class SparseStageRequest(
    val scan: SparseScanContext,
    val filter: SparseLineFilter,
    val excludeStart: Boolean,
    val timelineBaseLocalMs: Long,
    val markerRanges: List<CaptureMarker>,
    val work: File,
)

private class SparseCursorPrefix(private val endElapsedMs: Long) {
    private var ended = false
    val isEnded: Boolean get() = ended

    fun includes(candidate: SparseCandidateLine): Boolean {
        if (ended) return false
        val elapsed = candidate.point?.captureElapsedMs
        val withinCutoff = elapsed?.let { it <= endElapsedMs } ?: (candidate.block.firstElapsedMs <= endElapsedMs)
        if (!withinCutoff) ended = true
        return withinCutoff
    }
}

internal fun mergeManualAnchors(
    metadata: CaptureSyncMetadata,
    anchors: List<CaptureSegmentManualAnchor>,
): CaptureSyncMetadata {
    val unique = LinkedHashMap<Int, CaptureSegmentManualAnchor>()
    anchors.forEach { unique[it.segmentId] = it }
    require(unique.keys.all { id -> metadata.segments.any { it.id == id } }) {
        "Manual capture anchor references an unknown sync segment"
    }
    if (unique.isEmpty()) return metadata
    return metadata.copy(segments = metadata.segments.map { segment ->
        unique[segment.id]?.let { segment.copy(manualAnchor = it) } ?: segment
    })
}

internal fun sparseTimelineForSession(session: CaptureSession, metadata: CaptureSyncMetadata): CaptureTimeline = CaptureTimeline(
    rows = emptyList(),
    quality = if (metadata.segments.any { it.reliability == CaptureSyncReliability.RELIABLE }) "estimated" else "uncertain",
    manualOffsetMs = 0L,
    availabilityIntervals = session.availabilityIntervals,
    timelineBaseElapsedMs = metadata.timelineBaseElapsedMs,
    timelineDurationMs = metadata.timelineDurationMs,
    videoOriginElapsedMs = session.videoStartElapsedMs?.let {
        runCatching { Math.addExact(it, metadata.timelineBaseElapsedMs) }.getOrNull()?.minus(session.manualOffsetMs)
    },
    sparseTiming = true,
    sourceStartedEpochMs = session.startedEpochMs,
)

internal fun findSparseSelectionBounds(
    session: CaptureSession,
    metadata: CaptureSyncMetadata,
    timing: CaptureTimeline,
    blockIndex: CaptureBlockIndex,
    frozenBlockBytes: Long,
    frozenLogBytes: Long,
    firstOrdinal: Int,
    lastOrdinal: Int,
    verifyBlocks: Boolean = true,
): SelectionBounds {
    var first: Long? = null
    var last: Long? = null
    var firstVideo: Long? = null
    var lastVideo: Long? = null
    forEachSparseCandidateLine(
        SparseScanContext(session, metadata, timing, blockIndex, frozenBlockBytes, frozenLogBytes, verifyBlocks),
        SparseLineFilter(Long.MIN_VALUE, Long.MAX_VALUE, firstOrdinal, lastOrdinal),
    ) { candidate ->
        val ordinal = candidate.rowOrdinal ?: return@forEachSparseCandidateLine
        if (ordinal !in firstOrdinal..lastOrdinal) return@forEachSparseCandidateLine
        val elapsed = candidate.point?.captureElapsedMs ?: candidate.block.firstElapsedMs
        first = first?.let { minOf(it, elapsed) } ?: elapsed
        last = last?.let { maxOf(it, elapsed) } ?: elapsed
        candidate.point?.videoMs?.let { videoMs ->
            firstVideo = firstVideo?.let { minOf(it, videoMs) } ?: videoMs
            lastVideo = lastVideo?.let { maxOf(it, videoMs) } ?: videoMs
        }
    }
    return SelectionBounds(
        requireNotNull(first) { "The first selected capture row does not exist" },
        requireNotNull(last) { "The last selected capture row does not exist" },
        firstVideo,
        lastVideo,
    )
}

/** The range part of a bounds query: what [findSparseRangeBounds] selects from the scanned blocks. */
internal data class SparseRangeQuery(
    val selectedStartMs: Long,
    val selectedEndMs: Long,
    val excludeStart: Boolean,
    val sourceCursorByteOffset: Long?,
    val sourceCursorRowOrdinal: Int?,
)

internal fun findSparseRangeBounds(scan: SparseScanContext, query: SparseRangeQuery, previewEnvelope: Boolean = false): SelectionBounds? {
    val bounds = SparseBoundsAccumulator()
    val filter = SparseLineFilter(
        query.selectedStartMs,
        query.selectedEndMs,
        sourceCursorByteOffset = query.sourceCursorByteOffset,
        sourceCursorRowOrdinal = query.sourceCursorRowOrdinal,
    )
    val cursorPrefix = query.sourceCursorByteOffset?.let { SparseCursorPrefix(query.selectedEndMs) }
    // Preview only: an interior block of one reliable clock segment adds its recorded envelope instead of being read.
    // Its rows' resolved times sit within milliseconds of it (the rows' own log clock, mapped through the segment anchor),
    // and the first and last candidate blocks, where buffered or boundary rows can differ more, are always read.
    val envelope: ((CaptureBlock, Boolean) -> Boolean)? = if (previewEnvelope && cursorPrefix == null) {
        { block, isEdge ->
            val interior = !isEdge && sparseBlockUsesEnvelope(
                scan.metadata, block, query.selectedStartMs, query.selectedEndMs, query.excludeStart,
            )
            if (interior) bounds.addElapsed(block.firstElapsedMs, block.lastElapsedMs)
            interior
        }
    } else {
        null
    }
    forEachSparseCandidateLine(
        scan,
        filter,
        stopAfterCurrentBlock = { cursorPrefix?.isEnded == true },
        envelope = envelope,
    ) { candidate ->
        if (cursorPrefix?.includes(candidate) == false) return@forEachSparseCandidateLine
        if (!sparseCandidateMatchesRange(candidate, filter, query.excludeStart)) return@forEachSparseCandidateLine
        val resolved = candidate.point?.captureElapsedMs ?: candidate.block.firstElapsedMs
        bounds.addElapsed(resolved, resolved)
        candidate.point?.videoMs?.let(bounds::addVideo)
    }
    return bounds.toBounds()
}

/** Running minimum and maximum of the elapsed (and video) times of the selected rows. */
private class SparseBoundsAccumulator {
    private var first: Long? = null
    private var last: Long? = null
    private var firstVideo: Long? = null
    private var lastVideo: Long? = null

    fun addElapsed(low: Long, high: Long) {
        first = first?.let { minOf(it, low) } ?: low
        last = last?.let { maxOf(it, high) } ?: high
    }

    fun addVideo(videoMs: Long) {
        firstVideo = firstVideo?.let { minOf(it, videoMs) } ?: videoMs
        lastVideo = lastVideo?.let { maxOf(it, videoMs) } ?: videoMs
    }

    fun toBounds(): SelectionBounds? = first?.let { SelectionBounds(it, requireNotNull(last), firstVideo, lastVideo) }
}

private fun sparseCandidateMatchesRange(
    candidate: SparseCandidateLine,
    filter: SparseLineFilter,
    excludeStart: Boolean,
): Boolean {
    if (candidate.rowOrdinal == null) return false
    val elapsed = candidate.point?.captureElapsedMs
    if (filter.sourceCursorByteOffset != null) return true
    if (elapsed != null && candidate.point.reliable) {
        val afterStart = if (excludeStart) elapsed > filter.selectedStartMs else elapsed >= filter.selectedStartMs
        return afterStart && elapsed <= filter.selectedEndMs
    }
    return sparseBlockOverlapsRange(candidate.block, filter.selectedStartMs, filter.selectedEndMs, excludeStart)
}

private fun sparseBlockOverlapsRange(
    block: CaptureBlock,
    selectedStartMs: Long,
    selectedEndMs: Long,
    excludeStart: Boolean,
): Boolean {
    val start = selectedStartMs.coerceAtLeast(0L)
    val startsBeforeEnd = block.firstElapsedMs <= selectedEndMs
    val extendsAfterStart = if (excludeStart) block.lastElapsedMs > start else block.lastElapsedMs >= start
    return startsBeforeEnd && extendsAfterStart
}

private fun forEachSparseCandidateLine(
    scan: SparseScanContext,
    filter: SparseLineFilter,
    stopAfterCurrentBlock: () -> Boolean = { false },
    // Preview only: (block, isFirstOrLastCandidate) -> true when the block was accounted for without being read.
    envelope: ((CaptureBlock, Boolean) -> Boolean)? = null,
    block: (SparseCandidateLine) -> Unit,
) {
    val candidates = sparseCandidateBlocks(
        scan.blockIndex,
        scan.metadata,
        filter.selectedStartMs,
        filter.selectedEndMs,
        filter.selectedFirstRowOrdinal,
        filter.selectedLastRowOrdinal,
        filter.sourceCursorByteOffset,
    )
    requireSparseCandidates(scan.metadata, filter, candidates)
    var expectedBlockStart: Long? = null
    for ((position, candidateBlock) in candidates.withIndex()) {
        if (stopAfterCurrentBlock()) break
        checkNotInterrupted()
        if (envelope?.invoke(candidateBlock, position == 0 || position == candidates.lastIndex) == true) {
            expectedBlockStart = candidateBlock.byteEnd
            continue
        }
        val bytes = readSparseCandidateBlock(scan, candidateBlock, expectedBlockStart)
        SparseCandidateBlockScanner(scan, filter, candidateBlock, bytes, block).scan()
        expectedBlockStart = candidateBlock.byteEnd
    }
}

private fun requireSparseCandidates(
    metadata: CaptureSyncMetadata,
    filter: SparseLineFilter,
    candidates: List<CaptureBlock>,
) {
    val cursorAtEnd = filter.sourceCursorByteOffset != null && filter.sourceCursorByteOffset == metadata.logBytes
    val emptyIsExpected = metadata.rowCount == 0 || cursorAtEnd || filter.sourceCursorByteOffset != null
    require(candidates.isNotEmpty() || emptyIsExpected) { "No indexed capture blocks overlap the requested range" }
}

private fun readSparseCandidateBlock(
    scan: SparseScanContext,
    candidateBlock: CaptureBlock,
    expectedStart: Long?,
): ByteArray {
    require(candidateBlock.byteEnd <= scan.frozenLogBytes && candidateBlock.byteEnd > candidateBlock.byteStart) {
        "Capture block exceeds the frozen log boundary"
    }
    CapturePreviewDiagnostics.blockReads.incrementAndGet()
    if (scan.verifyBlocks) CaptureBlockIndex.verifyBlock(scan.session.logFile, candidateBlock)
    require(expectedStart == null || candidateBlock.byteStart >= expectedStart) {
        "Capture candidate blocks are out of order"
    }
    require(candidateBlock.byteEnd <= scan.session.logFile.length() && scan.frozenBlockBytes >= 0L) {
        "Capture block is outside the frozen source"
    }
    val blockLength = candidateBlock.byteEnd - candidateBlock.byteStart
    require(blockLength <= MAX_ARCHIVE_ENTRY_BYTES && blockLength <= Int.MAX_VALUE) {
        "Capture block exceeds the supported scan size"
    }
    return ByteArray(blockLength.toInt()).also { bytes ->
        RandomAccessFile(scan.session.logFile, "r").use { input ->
            input.seek(candidateBlock.byteStart)
            input.readFully(bytes)
        }
    }
}

private class SparseCandidateBlockScanner(
    private val scan: SparseScanContext,
    private val filter: SparseLineFilter,
    private val candidateBlock: CaptureBlock,
    private val bytes: ByteArray,
    private val consume: (SparseCandidateLine) -> Unit,
) {
    private var rowOrdinal = candidateBlock.firstRow
    private var lineStart = 0

    fun scan() {
        for (index in bytes.indices) {
            if (bytes[index] == '\n'.code.toByte()) emitLine(index + 1)
        }
        if (lineStart < bytes.size) {
            require(candidateBlock.byteEnd == scan.frozenLogBytes) { "Capture block ends with a partial raw log line" }
            emitLine(bytes.size)
        }
        require(lineStart == bytes.size) { "Capture block ends with a partial raw log line" }
        require(rowOrdinal == candidateBlock.lastRowExclusive) {
            "Capture block row bounds do not match its raw log bytes"
        }
    }

    private fun emitLine(endExclusive: Int) {
        val raw = bytes.copyOfRange(lineStart, endExclusive)
        val sourceByteOffset = candidateBlock.byteStart + lineStart
        val text = raw.toString(Charsets.UTF_8)
        val currentOrdinal = nextRowOrdinal(text)
        val entry = currentOrdinal?.let { parseLogcatLines(sequenceOf(text)).singleOrNull() }
        val point = if (entry != null) {
            sparseCaptureTimingPoint(entry, currentOrdinal, scan.metadata, scan.timing)
        } else {
            null
        }
        if (lineIsAfterCursor(sourceByteOffset, currentOrdinal)) {
            consume(SparseCandidateLine(raw, sourceByteOffset, currentOrdinal, candidateBlock, entry, point))
        }
        lineStart = endExclusive
    }

    private fun nextRowOrdinal(text: String): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("-----")) return null
        return rowOrdinal++
    }

    private fun lineIsAfterCursor(sourceByteOffset: Long, currentOrdinal: Int?): Boolean {
        val cursor = filter.sourceCursorByteOffset ?: return true
        if (sourceByteOffset < cursor) return false
        val cursorRow = filter.sourceCursorRowOrdinal ?: return true
        return currentOrdinal == null || currentOrdinal > cursorRow
    }
}

internal fun sparseCandidateBlocks(
    blockIndex: CaptureBlockIndex,
    metadata: CaptureSyncMetadata,
    selectedStartMs: Long,
    selectedEndMs: Long,
    selectedFirstRowOrdinal: Int?,
    selectedLastRowOrdinal: Int?,
    sourceCursorByteOffset: Long?,
): List<CaptureBlock> = when {
    selectedFirstRowOrdinal != null && selectedLastRowOrdinal != null ->
        blockIndex.candidateBlocksForRows(selectedFirstRowOrdinal, selectedLastRowOrdinal + 1)
    // A block can span clock segments, and manual corrections can move its rows before its
    // original time envelope. The shared cursor-prefix state stops at the first future row.
    sourceCursorByteOffset != null -> blockIndex.blocks.filter { it.byteEnd > sourceCursorByteOffset }
    selectedStartMs == Long.MIN_VALUE -> blockIndex.blocks
    // A block's recorded envelope only brackets its rows when they were resolved through their segment's final anchor
    // (a row logged before the anchor existed, or re-timed by a manual correction, can resolve outside it), so blocks
    // whose envelope cannot be trusted are always scanned and the per-row filter decides.
    else -> blockIndex.candidateBlocksForResolvedElapsed(metadata, selectedStartMs, selectedEndMs)
}

internal fun stageSparseSelection(request: SparseStageRequest): SparseExportStage {
    val scan = request.scan
    val logFile = File(request.work, "logcat.log")
    val outputBlocks = File(request.work, "mapping/blocks.jsonl")
    val syncFile = File(request.work, "timeline/sync.json")
    outputBlocks.parentFile?.mkdirs()
    val accumulator = SparseStageAccumulator(scan.metadata, request)
    val writer = CaptureBlockWriter(outputBlocks)
    try {
        logFile.outputStream().buffered().use { logOutput ->
            forEachSparseCandidateLine(
                scan,
                request.filter,
                stopAfterCurrentBlock = { accumulator.cursorPrefixEnded },
            ) { candidate ->
                accumulator.append(candidate, logOutput, writer)
            }
        }
        val blockSnapshot = writer.freeze()
        require(blockSnapshot.indexedLogBytes == accumulator.outputBytes && blockSnapshot.indexedRows == accumulator.outputRows) {
            "Sparse export block index does not cover the staged log"
        }
    } finally {
        writer.close()
    }
    val outputMetadata = accumulator.toMetadata()
    syncFile.parentFile?.mkdirs()
    syncFile.writeText(outputMetadata.toJson(), Charsets.UTF_8)
    return SparseExportStage(
        logFile,
        outputBlocks,
        syncFile,
        outputMetadata,
        accumulator.outputRecords,
        accumulator.outputRows,
        accumulator.outputBytes,
        accumulator.firstElapsed,
        accumulator.lastElapsed,
        accumulator.uncertainBoundary,
        accumulator.markerClips(),
        accumulator.sourceEndByteOffset,
        accumulator.sourceEndRowOrdinal,
    )
}

private class SparseStageAccumulator(
    private val metadata: CaptureSyncMetadata,
    private val request: SparseStageRequest,
) {
    private val markerBounds = LinkedHashMap<String, Pair<Int, Int>>()
    private val outputSegments = ArrayList<CaptureSyncSegment>()
    private val selectedMarkers = request.markerRanges.mapNotNull { marker ->
        val noteId = marker.noteBlockId ?: return@mapNotNull null
        val first = marker.firstOrdinal ?: return@mapNotNull null
        val last = marker.lastOrdinal ?: return@mapNotNull null
        Triple(noteId, first, last)
    }
    private val cursorPrefix = request.filter.sourceCursorByteOffset?.let {
        SparseCursorPrefix(request.filter.selectedEndMs)
    }
    val cursorPrefixEnded: Boolean get() = cursorPrefix?.isEnded == true
    private var selectionStarted = request.filter.selectedFirstRowOrdinal == null
    private var selectionEnded = false
    var outputRows = 0
        private set
    var outputRecords = 0L
        private set
    var outputBytes = 0L
        private set
    var uncertainBoundary = metadata.uncertainBoundary
        private set
    var firstElapsed: Long? = null
        private set
    var lastElapsed: Long? = null
        private set
    var sourceEndByteOffset: Long? = null
        private set
    var sourceEndRowOrdinal: Int? = null
        private set
    private var maximumOutputElapsedMs = 0L

    fun append(candidate: SparseCandidateLine, logOutput: java.io.OutputStream, writer: CaptureBlockWriter) {
        if (!shouldSelect(candidate)) return
        require(outputBytes <= MAX_ARCHIVE_ENTRY_BYTES - candidate.raw.size) {
            "Selected capture log exceeds the size limit"
        }
        candidate.rowOrdinal?.let { recordSelectedRow(it, candidate) }
        val sourceElapsed = candidate.point?.captureElapsedMs ?: candidate.block.firstElapsedMs
        val outputElapsed = rebaseElapsed(sourceElapsed)
        val outputBlockFirstElapsed = minOf(rebaseElapsed(candidate.block.firstElapsedMs), outputElapsed)
        val outputBlockLastElapsed = maxOf(rebaseElapsed(candidate.block.lastElapsedMs), outputElapsed)
        maximumOutputElapsedMs = maxOf(maximumOutputElapsedMs, outputElapsed)
        logOutput.write(candidate.raw)
        writer.append(
            byteOffset = outputBytes,
            rawLine = candidate.raw,
            rowOrdinal = candidate.rowOrdinal?.let { outputRows },
            elapsedMs = outputBlockFirstElapsed,
            segmentId = candidate.rowOrdinal?.let { row -> metadata.segmentContaining(row)?.id },
            resolvedCaptureElapsedMs = outputBlockLastElapsed,
        )
        outputBytes += candidate.raw.size
        outputRecords++
        sourceEndByteOffset = maxOf(sourceEndByteOffset ?: 0L, candidate.sourceByteOffset + candidate.raw.size)
    }

    private fun shouldSelect(candidate: SparseCandidateLine): Boolean {
        val filter = request.filter
        cursorPrefix?.let { return it.includes(candidate) }
        val first = filter.selectedFirstRowOrdinal
        val last = filter.selectedLastRowOrdinal
        if (first != null && last != null) return isSelectedOrdinal(candidate.rowOrdinal, first, last)
        val row = candidate.rowOrdinal ?: return sparseBlockOverlapsRange(
            candidate.block,
            filter.selectedStartMs,
            filter.selectedEndMs,
            request.excludeStart,
        )
        val elapsed = candidate.point?.captureElapsedMs
        if (elapsed == null) {
            uncertainBoundary = true
            return sparseBlockOverlapsRange(
                candidate.block,
                filter.selectedStartMs,
                filter.selectedEndMs,
                request.excludeStart,
            )
        }
        val afterStart = if (request.excludeStart) elapsed > filter.selectedStartMs else elapsed >= filter.selectedStartMs
        return afterStart && elapsed <= filter.selectedEndMs
    }

    private fun isSelectedOrdinal(rowOrdinal: Int?, first: Int, last: Int): Boolean = when {
        selectionEnded -> false
        rowOrdinal == null -> selectionStarted
        rowOrdinal < first -> false
        rowOrdinal > last -> {
            selectionEnded = selectionStarted
            false
        }
        else -> {
            selectionStarted = true
            if (rowOrdinal == last) selectionEnded = true
            true
        }
    }

    private fun recordSelectedRow(row: Int, candidate: SparseCandidateLine) {
        require(outputRows < MAX_MAPPING_ROWS) { "Selected capture has too many rows" }
        outputRows++
        val sourceSegment = metadata.segmentContaining(row)
        if (sourceSegment == null) {
            uncertainBoundary = true
        } else {
            appendSegmentRow(sourceSegment)
        }
        if (candidate.point?.reliable != true) uncertainBoundary = true
        rememberMarkerRows(row)
        val elapsed = candidate.point?.captureElapsedMs ?: candidate.block.firstElapsedMs
        firstElapsed = firstElapsed?.let { minOf(it, elapsed) } ?: elapsed
        lastElapsed = lastElapsed?.let { maxOf(it, elapsed) } ?: elapsed
        sourceEndRowOrdinal = maxOf(sourceEndRowOrdinal ?: 0, row)
    }

    private fun appendSegmentRow(segment: CaptureSyncSegment) {
        val previous = outputSegments.lastOrNull()
        if (previous?.id == segment.id) {
            outputSegments[outputSegments.lastIndex] = previous.copy(lastRowExclusive = outputRows + 1)
        } else {
            outputSegments += segment.copy(firstRow = outputRows, lastRowExclusive = outputRows + 1)
        }
    }

    private fun rememberMarkerRows(row: Int) {
        selectedMarkers.forEach { (id, first, last) ->
            if (row in first..last) {
                val old = markerBounds[id]
                markerBounds[id] = if (old == null) outputRows to outputRows else old.first to outputRows
            }
        }
    }

    private fun rebaseElapsed(sourceElapsedMs: Long): Long = runCatching {
        Math.subtractExact(sourceElapsedMs, request.timelineBaseLocalMs)
    }.getOrDefault(0L).coerceAtLeast(0L)

    fun toMetadata(): CaptureSyncMetadata = CaptureSyncMetadata(
        logBytes = outputBytes,
        rowCount = outputRows,
        timelineBaseElapsedMs = Math.addExact(metadata.timelineBaseElapsedMs, request.timelineBaseLocalMs),
        timelineDurationMs = maxOf(
            (request.filter.selectedEndMs - request.timelineBaseLocalMs).coerceAtLeast(0L),
            maximumOutputElapsedMs,
        ),
        segments = outputSegments,
        uncertainBoundary = uncertainBoundary,
    )

    fun markerClips(): List<CaptureArchiveMarker> = markerBounds.mapNotNull { (id, ordinals) ->
        if (ordinals.first <= ordinals.second) CaptureArchiveMarker(id, ordinals.first, ordinals.second) else null
    }
}

internal data class SelectionBounds(
    val firstElapsedMs: Long,
    val lastElapsedMs: Long,
    val firstVideoMs: Long? = null,
    val lastVideoMs: Long? = null,
)
