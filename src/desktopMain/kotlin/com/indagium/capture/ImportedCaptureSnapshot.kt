package com.indagium.capture

import com.indagium.model.VideoSource
import com.indagium.utils.moveReplacingAtomically
import com.indagium.utils.sha256Hex
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.UUID

/** A range-exportable view over immutable archive assets plus its app-local, source-keyed cursor. */
internal data class ImportedCaptureSnapshot(
    val identity: String,
    val session: CaptureSession,
    val checkpointFile: File,
    /**
     * Its own claim on the archive's extraction directory (the session reads the log, video, screenshots and block
     * index from there): whoever stores the snapshot owns it and closes it when the snapshot is dropped. Appended last.
     */
    val extractionUse: CaptureExtractionUse? = null,
    /** Where "Extract from this archive" reads the archive's decoded assets; null when the opener gave no root. Appended last. */
    val extractSource: CaptureExtractSource? = null,
) : AutoCloseable {
    override fun close() {
        extractionUse?.close()
    }
}

private data class ImportedSnapshotCursors(
    val logMs: Long = -1L,
    val videoMs: Long = -1L,
    val exportCount: Int = 0,
    val byteOffset: Long = -1L,
    val rowOrdinal: Int = 0,
)

/**
 * Builds the session the ordinary snapshot exporter expects over an opened Logcat archive, without copying its
 * log, video or sparse block index.
 */
internal fun importedCaptureSnapshot(
    imported: ImportedCapture,
    source: File,
    checkpointDirectory: File,
): ImportedCaptureSnapshot {
    val identity = importedCaptureSnapshotIdentity(source, imported.descriptor)
    require(checkpointDirectory.mkdirs() || checkpointDirectory.isDirectory) { "Cannot create imported capture cursor store" }
    val checkpointFile = File(checkpointDirectory, "$identity.properties")
    val timeline = imported.timeline
    val baseElapsed = imported.descriptor.timelineBaseElapsedMs
    val duration = imported.descriptor.timelineDurationMs.coerceAtLeast(0L)
    val sparseMetadata = requireNotNull(imported.sparseSyncMetadata) { "Capture archive has no sync metadata" }
    // Descriptor paths are relative to the archive root, not to the log's folder: an in-place capture folder keeps
    // its log in logs/, so logFile.parentFile/mapping/blocks.jsonl would be logs/mapping/blocks.jsonl.
    val blockIndexFile = File(imported.root ?: imported.logFile.parentFile ?: File("."), requireNotNull(imported.descriptor.blocks).path)

    val savedCursors = readImportedSnapshotCursors(checkpointFile)
    val localVideoOrigin = timeline?.videoOriginElapsedMs?.let { it - baseElapsed }
        ?: imported.descriptor.videoStartMs?.minus(baseElapsed)
    val video = imported.videoFile
    val settings = CaptureSettings(
        recordVideo = video?.isFile == true,
        videoContainer = if (video?.extension.equals("mkv", ignoreCase = true)) CaptureVideoContainer.MKV
        else CaptureVideoContainer.MP4,
        showUnavailableFrames = imported.descriptor.showUnavailableFrames ?: true,
        writeDeviceAvailabilityMarkers = true,
    )
    val snapshotVideoSource = video?.takeIf { it.isFile }?.let { localVideo ->
        if (source.isDirectory || source.name == CAPTURE_DESCRIPTOR_NAME) {
            VideoSource.LocalFile(localVideo.absolutePath)
        } else {
            VideoSource.ArchiveEntry(source.absolutePath, imported.descriptor.video!!.path, localVideo.name)
        }
    }
    val session = CaptureSession(
        id = "imported-$identity",
        directory = imported.logFile.parentFile ?: File("."),
        device = CaptureDevice(
            imported.descriptor.device.serial,
            imported.descriptor.device.state,
            imported.descriptor.device.model,
            imported.descriptor.device.emulator,
        ),
        settings = settings,
        startedEpochMs = imported.descriptor.sessionStartedEpochMs,
        elapsedMs = duration,
        status = CaptureStatus.STOPPED,
        videoStartElapsedMs = localVideoOrigin,
        snapshotCheckpointMs = savedCursors.logMs,
        logCheckpointMs = savedCursors.logMs,
        videoCheckpointMs = savedCursors.videoMs,
        exportCounter = savedCursors.exportCount,
        interruptions = imported.descriptor.interruptions,
        manualOffsetMs = 0L,
        availabilityIntervals = imported.descriptor.availabilityIntervals,
        logFileOverride = imported.logFile,
        videoFileOverride = video,
        snapshotVideoSource = snapshotVideoSource,
        screenshotsOverride = importedScreenshots(imported),
        blockIndexFileOverride = blockIndexFile,
        syncMetadataOverride = sparseMetadata,
        manualSegmentAnchors = sparseMetadata.segments.mapNotNull(CaptureSyncSegment::manualAnchor),
        frozenLogBytes = sparseMetadata.logBytes,
        frozenBlockIndexBytes = blockIndexFile.length(),
        logCheckpointByteOffset = savedCursors.byteOffset,
        logCheckpointRowOrdinal = savedCursors.rowOrdinal,
    )
    val extractSource = imported.root?.let { CaptureExtractSource(it, imported.descriptor, source) }
    return ImportedCaptureSnapshot(identity, session, checkpointFile, imported.extractionUse?.retain(), extractSource)
}

private val EXPORTED_SCREENSHOT_NAME = Regex("(?:\\d+-)?screenshot-(\\d+)\\.[A-Za-z0-9]{1,8}")

/**
 * The archive's screenshots on the imported session's local time base. An exported entry is named
 * `<index>-screenshot-<elapsed>.<ext>` where `<elapsed>` is on the exporting session's time base, i.e.
 * [CaptureArchiveDescriptor.timelineBaseElapsedMs] ahead of this session's local zero. Screenshots
 * whose name carries no elapsed time (or that precede the base) cannot be placed and are omitted.
 */
private fun importedScreenshots(imported: ImportedCapture): List<CaptureSessionScreenshot> {
    val base = imported.descriptor.timelineBaseElapsedMs
    return imported.screenshotFiles.mapNotNull { file ->
        val original = EXPORTED_SCREENSHOT_NAME.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull()
        original?.minus(base)?.takeIf { it >= 0L }?.let { CaptureSessionScreenshot(file, it) }
    }
}

/** Refreshes the app-local cursors while holding the same source lock used through export. */
internal fun refreshImportedCaptureSnapshotCursors(source: ImportedCaptureSnapshot): ImportedCaptureSnapshot =
    synchronized(CaptureSnapshotCheckpointLocks.forSession(source.session)) {
        val cursors = readImportedSnapshotCursors(source.checkpointFile)
        val old = source.session
        val sparseCursorAdvanced = cursors.byteOffset > old.logCheckpointByteOffset
        source.copy(
            session = old.copy(
                snapshotCheckpointMs = maxOf(old.effectiveSnapshotCheckpointMs, cursors.logMs),
                // Legacy mirror of snapshotCheckpointMs, kept for source compatibility.
                logCheckpointMs = @Suppress("DEPRECATION") maxOf(old.logCheckpointMs, cursors.logMs),
                videoCheckpointMs = maxOf(old.videoCheckpointMs, cursors.videoMs),
                exportCounter = maxOf(old.exportCounter, cursors.exportCount),
                logCheckpointByteOffset = if (sparseCursorAdvanced) cursors.byteOffset else old.logCheckpointByteOffset,
                logCheckpointRowOrdinal = if (sparseCursorAdvanced) cursors.rowOrdinal else old.logCheckpointRowOrdinal,
            ),
        )
    }

/** [persistImportedCaptureSnapshotCursors] past what [result] saved; the video cursor is [CaptureExportResult.videoCheckpointMs]. */
internal fun persistImportedCaptureSnapshotCursors(source: ImportedCaptureSnapshot, result: CaptureExportResult): ImportedCaptureSnapshot =
    persistImportedCaptureSnapshotCursors(
        source,
        result.logCoveredEndMs,
        result.videoCheckpointMs,
        result.logCoveredEndByteOffset,
        result.logCoveredEndRowOrdinal,
    )

internal fun persistImportedCaptureSnapshotCursors(
    source: ImportedCaptureSnapshot,
    logCheckpointMs: Long,
    videoCheckpointMs: Long?,
    logCheckpointByteOffset: Long? = null,
    logCheckpointRowOrdinal: Int? = null,
): ImportedCaptureSnapshot = synchronized(CaptureSnapshotCheckpointLocks.forSession(source.session)) {
    val disk = readImportedSnapshotCursors(source.checkpointFile)
    val old = source.session
    val durableByteOffset = maxOf(old.logCheckpointByteOffset, disk.byteOffset)
    val nextByteOffset = logCheckpointByteOffset?.takeIf { it > durableByteOffset } ?: durableByteOffset
    val nextRowOrdinal = when {
        logCheckpointByteOffset != null && logCheckpointByteOffset > durableByteOffset -> logCheckpointRowOrdinal ?: old.logCheckpointRowOrdinal
        durableByteOffset == disk.byteOffset && disk.byteOffset > old.logCheckpointByteOffset -> disk.rowOrdinal
        else -> old.logCheckpointRowOrdinal
    }
    val updated = old.copy(
        snapshotCheckpointMs = maxOf(old.effectiveSnapshotCheckpointMs, disk.logMs, logCheckpointMs),
        // Legacy mirror of snapshotCheckpointMs, kept for source compatibility.
        logCheckpointMs = @Suppress("DEPRECATION") maxOf(old.logCheckpointMs, disk.logMs, logCheckpointMs),
        videoCheckpointMs = maxOf(old.videoCheckpointMs, disk.videoMs, videoCheckpointMs ?: -1L),
        exportCounter = maxOf(old.exportCounter, disk.exportCount) + 1,
        logCheckpointByteOffset = nextByteOffset,
        logCheckpointRowOrdinal = nextRowOrdinal,
    )
    val properties = Properties().apply {
        setProperty("logCheckpointMs", updated.effectiveSnapshotCheckpointMs.toString())
        setProperty("videoCheckpointMs", updated.videoCheckpointMs.toString())
        setProperty("exportCounter", updated.exportCounter.toString())
        updated.logCheckpointByteOffset.takeIf { it >= 0L }?.let { setProperty("logCheckpointByteOffset", it.toString()) }
        if (updated.logCheckpointRowOrdinal > 0) setProperty("logCheckpointRowOrdinal", updated.logCheckpointRowOrdinal.toString())
    }
    source.checkpointFile.parentFile?.mkdirs()
    val temp = File(source.checkpointFile.parentFile, ".${source.checkpointFile.name}.${UUID.randomUUID()}.tmp")
    try {
        FileOutputStream(temp).use { output ->
            properties.store(output, "Imported capture snapshot cursors; source archive is immutable")
            output.fd.sync()
        }
        moveReplacingAtomically(temp.toPath(), source.checkpointFile.toPath())
    } finally {
        temp.delete()
    }
    source.copy(session = updated)
}

private fun importedCaptureSnapshotIdentity(source: File, descriptor: CaptureArchiveDescriptor): String {
    val stable = buildString {
        append(source.canonicalFile.path).append('\u0000')
        append(descriptor.formatVersion).append('\u0000')
        append(descriptor.sessionId).append('\u0000')
        append(descriptor.exportedEpochMs).append('\u0000')
        listOfNotNull(
            descriptor.log, descriptor.video, descriptor.notes, descriptor.blocks, descriptor.sparseSync,
        )
            .plus(descriptor.screenshots)
            .sortedBy { it.path }
            .forEach { asset ->
                append(asset.path).append(':').append(asset.sha256).append('\u0000')
            }
    }
    return sha256Hex(stable)
}

private fun readImportedSnapshotCursors(file: File): ImportedSnapshotCursors {
    if (!file.isFile) return ImportedSnapshotCursors()
    return runCatching {
        val properties = Properties().apply { file.inputStream().use { load(it) } }
        ImportedSnapshotCursors(
            logMs = properties.getProperty("logCheckpointMs")?.toLongOrNull()?.coerceAtLeast(-1L) ?: -1L,
            videoMs = properties.getProperty("videoCheckpointMs")?.toLongOrNull()?.coerceAtLeast(-1L) ?: -1L,
            exportCount = properties.getProperty("exportCounter")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            byteOffset = properties.getProperty("logCheckpointByteOffset")?.toLongOrNull()?.coerceAtLeast(-1L) ?: -1L,
            rowOrdinal = properties.getProperty("logCheckpointRowOrdinal")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
    }.getOrDefault(ImportedSnapshotCursors())
}
