package com.indagium.capture

import com.indagium.utils.readTextShared
import java.io.File
import java.nio.file.Files

// Checks and derived data for a stopped session before its descriptor is published.

internal data class FinalizationInput(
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
internal fun validateFinalizationInput(session: CaptureSession): FinalizationInput {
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
    return FinalizationInput(firstElapsed, lastElapsed, lastVideoElapsed, metadata.rowCount)
}
