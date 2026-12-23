package com.indagium.capture

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** Counters the tests read to prove a preview was answered without rescanning anything. */
internal object CapturePreviewDiagnostics {
    /** Previews computed from scratch (cache misses). */
    val computations = AtomicInteger()

    /** Raw-log blocks read by a sparse scan, preview and export alike. */
    val blockReads = AtomicInteger()

    /** Test switch: false makes previews read every candidate block, the reference the envelope shortcut must match. */
    @Volatile var envelopeEnabled = true
}

/**
 * Everything [CaptureArchiveExporter.preview] reads, so an equal key always means an equal answer: the whole session
 * value and request (minus fields that do not affect the answer), plus the stat of every file the answer is derived
 * from (a stopped session's never change; a recording's grow, which is what invalidates a live entry), and the kind
 * of video exporter, whose coverage probe is part of the answer.
 */
internal data class CaptureExportPreviewKey(
    val session: CaptureSession,
    val request: CaptureExportRequest,
    val canonicalLog: String,
    val logStamp: CaptureFileStamp,
    val mappingStamp: CaptureFileStamp,
    val syncStamp: CaptureFileStamp,
    val videoStamp: CaptureFileStamp,
    val exporter: Class<*>,
) {
    companion object {
        private val IGNORED_DESTINATION = File("")

        fun of(session: CaptureSession, request: CaptureExportRequest, exporter: Any): CaptureExportPreviewKey =
            CaptureExportPreviewKey(
                session = session,
                // The destination only feeds destinationExists, which is re-evaluated on every call.
                request = request.copy(destination = IGNORED_DESTINATION, overwriteExisting = false, format = CaptureExportFormat.ZIP),
                canonicalLog = runCatching { session.logFile.canonicalPath }.getOrDefault(session.logFile.absolutePath),
                logStamp = CaptureFileStamp.of(session.logFile),
                mappingStamp = CaptureFileStamp.of(session.blockIndexFile),
                syncStamp = CaptureFileStamp.of(session.syncFile),
                videoStamp = CaptureFileStamp.of(session.videoFile),
                exporter = exporter.javaClass,
            )
    }
}

internal data class CaptureFileStamp(val length: Long, val lastModifiedMs: Long) {
    companion object {
        fun of(file: File) = CaptureFileStamp(file.length(), file.lastModified())
    }
}

/**
 * Process-wide memo of recent previews. The popover re-asks every second and a stopped session's answer never
 * changes, yet each stopped-session preview builds a fresh exporter, so the memo cannot live on the instance.
 * Bounded and access-ordered; a recording session's key changes with every flush, so its entries simply age out.
 */
internal object CaptureExportPreviewCache {
    private const val MAX_ENTRIES = 8
    private const val INITIAL_CAPACITY = 16
    private const val LOAD_FACTOR = 0.75f

    private val entries = object : LinkedHashMap<CaptureExportPreviewKey, CaptureExportPreview>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CaptureExportPreviewKey, CaptureExportPreview>): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(key: CaptureExportPreviewKey): CaptureExportPreview? = entries[key]

    @Synchronized
    fun put(key: CaptureExportPreviewKey, value: CaptureExportPreview) {
        entries[key] = value
    }

    @Synchronized
    fun clear() = entries.clear()
}

internal const val SPARSE_SOURCE_DIRECTORY_PREFIX = ".sparse-source-"
internal const val DEFAULT_STALE_SPARSE_SOURCE_AGE_MS = 60L * 60 * 1000

/**
 * Removes `.sparse-source-*` work folders that an export of an older release left directly in a capture [root], once
 * nothing in them has changed for [graceMs] (an older app running beside this one may still be using a newer one).
 * Only direct children of [root] are examined, so no session directory is ever entered. Returns the number removed.
 */
internal fun sweepStaleSparseSourceFolders(
    root: File,
    nowMs: Long = System.currentTimeMillis(),
    graceMs: Long = DEFAULT_STALE_SPARSE_SOURCE_AGE_MS,
): Int = root.listFiles().orEmpty().count { directory ->
    directory.isDirectory && !Files.isSymbolicLink(directory.toPath()) &&
        directory.name.startsWith(SPARSE_SOURCE_DIRECTORY_PREFIX) &&
        nowMs - newestModification(directory) >= graceMs &&
        run { directory.deleteRecursively(); !directory.exists() }
}

private fun newestModification(directory: File): Long =
    runCatching { directory.walkTopDown().maxOf(File::lastModified) }.getOrDefault(directory.lastModified())

/**
 * Whether [block] can stand for all of its rows in a preview: it holds rows, they were all resolved through their
 * segment's final anchor when written ([CaptureBlock.envelopeSettled]), they all belong to one reliable segment with no
 * manual correction (so every row resolves through that anchor), and its whole recorded time envelope lies inside the
 * requested window, so every row is selected.
 */
internal fun sparseBlockUsesEnvelope(
    metadata: CaptureSyncMetadata,
    block: CaptureBlock,
    selectedStartMs: Long,
    selectedEndMs: Long,
    excludeStart: Boolean,
): Boolean {
    if (block.lastRowExclusive <= block.firstRow) return false
    // An unsettled envelope holds arrival times of rows the final anchor places elsewhere: it proves nothing about them.
    if (block.envelopeSettled != true) return false
    val segment = metadata.segmentContaining(block.firstRow) ?: return false
    if (segment.reliability != CaptureSyncReliability.RELIABLE || segment.manualAnchor != null) return false
    if (!segment.contains(block.lastRowExclusive - 1)) return false
    val startsInside = selectedStartMs == Long.MIN_VALUE ||
        if (excludeStart) block.firstElapsedMs > selectedStartMs else block.firstElapsedMs >= selectedStartMs
    return startsInside && block.lastElapsedMs <= selectedEndMs
}
