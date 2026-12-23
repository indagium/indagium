package com.indagium.capture

/**
 * Writes [session]'s raw log, block index and `timeline/sync.json` the way the recorder leaves a stopped capture. Each
 * pair of [rows] is one log line and the capture-elapsed time it arrived at, and every row with a timestamp resolves to
 * exactly that time: rows that keep the same distance between their clock and the capture clock share a sync segment,
 * and a row that does not starts a new one. A `-----` line is written and indexed but takes no row ordinal.
 */
internal fun writeSparseCapture(session: CaptureSession, rows: List<Pair<String, Long>>, maxRows: Int = 1_024) {
    session.logFile.parentFile.mkdirs()
    // The block writer appends, so a second write over the same session starts from an empty index.
    session.blockIndexFile.delete()
    val segments = ArrayList<CaptureSyncSegment>()
    var anchorElapsedMs = 0L
    var offset = 0L
    var rowCount = 0
    CaptureBlockWriter(session.blockIndexFile, maxRows = maxRows).use { writer ->
        session.logFile.outputStream().use { log ->
            rows.forEach { (line, elapsedMs) ->
                val text = line.removeSuffix("\n")
                val bytes = "$text\n".toByteArray()
                log.write(bytes)
                if (text.startsWith("-----")) {
                    writer.append(offset, bytes, null, elapsedMs, segments.lastOrNull()?.id)
                    offset += bytes.size
                    return@forEach
                }
                val ordinal = ++rowCount
                val reference = parseCaptureClockReference(text, session.startedEpochMs + elapsedMs)
                val anchor = segments.lastOrNull()?.clockReference
                val expected = if (reference == null || anchor == null) {
                    null
                } else {
                    clockDeltaMs(anchor, reference)?.let { anchorElapsedMs + it }
                }
                val continues = segments.isNotEmpty() && (reference == null || expected == elapsedMs)
                if (continues) {
                    segments[segments.lastIndex] = segments.last().copy(lastRowExclusive = ordinal + 1)
                } else {
                    anchorElapsedMs = elapsedMs
                    segments += CaptureSyncSegment(
                        id = segments.size,
                        firstRow = ordinal,
                        lastRowExclusive = ordinal + 1,
                        anchorLogTimeMs = reference?.let { session.startedEpochMs + elapsedMs },
                        anchorCaptureElapsedMs = reference?.let { elapsedMs },
                        reliability = if (reference != null) CaptureSyncReliability.RELIABLE else CaptureSyncReliability.UNCERTAIN,
                        clockReference = reference,
                    )
                }
                writer.append(offset, bytes, ordinal, elapsedMs, segments.last().id, resolvedCaptureElapsedMs = elapsedMs)
                offset += bytes.size
            }
        }
        writer.freeze()
    }
    val durationMs = maxOf(session.elapsedMs, rows.maxOfOrNull { it.second } ?: 0L)
    session.syncFile.parentFile.mkdirs()
    session.syncFile.writeText(CaptureSyncMetadata(offset, rowCount, 0L, durationMs, segments).toJson())
}
