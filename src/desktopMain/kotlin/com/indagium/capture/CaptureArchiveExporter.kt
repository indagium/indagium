package com.indagium.capture

import com.indagium.codec.annotationsToken
import com.indagium.generated.BuildInfo
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.VideoSource
import com.indagium.utils.CaptureZstd
import com.indagium.utils.MAX_ARCHIVE_ENTRY_BYTES
import com.indagium.utils.deleteTree
import com.indagium.utils.moveReplacingAtomically
import com.indagium.utils.moveWithoutReplacing
import com.indagium.utils.readTextShared
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.UUID

// Writing a capture session out: snapshot export, export preview and finalization in place.

private const val SPARSE_INDEX_RECORD_OVERHEAD_BYTES = 512L
private const val PREFLIGHT_OVERHEAD_BYTES = 16L * 1024L * 1024L
private const val RANGE_MINUTES = 60_000L
private const val LAST_FIVE_MINUTES = 5L
private const val LAST_TEN_MINUTES = 10L
private const val DEFAULT_VIDEO_COVERAGE_WAIT_POLL_MS = 200L
private const val DEFAULT_VIDEO_QUIET_AGE_MS = 10_000L
private const val DEFAULT_VIDEO_STABILITY_SAMPLE_MS = 500L
private const val VIDEO_COVERAGE_WAIT_POLL_MAX_MS = 1_000L
private const val VIDEO_COVERAGE_WAIT_POLL_BACKOFF_MULTIPLIER = 2

/** The real, production wait bound for [CaptureArchiveExporter]'s `videoCoverageWaitMs` — public so
 * the one production call site (TabCaptureController) can opt into it explicitly; see that
 * constructor parameter's doc for why the class itself defaults to disabled (0).
 *
 * Lowered from 8s: recording now writes `session.videoFile` directly via
 * [com.indagium.capture.mirror.EmbeddedDeviceSession]/[StreamingMkvWriter] instead of relying on
 * host `scrcpy --record`'s own Matroska muxer, which buffered clusters in memory badly enough that
 * a snapshot could wait the full 8s and still see 0 bytes of new video. StreamingMkvWriter closes
 * clusters every ~750ms (see its own doc), so a short bound is now enough to catch the ordinary
 * "video packet already in flight" case without making Save feel slow when video genuinely isn't
 * covering the request yet (e.g. recording just started, or the device stream reconnecting).
 */
const val DEFAULT_VIDEO_COVERAGE_WAIT_MS = 2_000L
private const val NANOS_PER_MILLISECOND = 1_000_000L

/**
 * Serializes exports per exporter instance. Interrupting the export thread cancels FFmpeg/copying
 * and leaves no destination or temporary archive behind.
 */
class CaptureArchiveExporter(
    private val videoExporter: CaptureVideoExporter = FfmpegCaptureVideoExporter(),
    // Bounded wait, at real-export time only, for the growing MKV's muxer/AVIO buffering lag to
    // catch up to the requested video end (see waitForVideoCoverage below). Deliberately OFF
    // (0 = disabled, see waitForVideoCoverage's early return) by default: every capture fixture in
    // this codebase's tests defaults CaptureSession.status to RECORDING (there was no prior reason
    // for a fixture to care), so an on-by-default wait would silently make dozens of existing
    // export tests poll for up to DEFAULT_VIDEO_COVERAGE_WAIT_MS against fakes that never satisfy
    // it (e.g. one that intentionally throws to test failure handling). TabCaptureController, the
    // one production call site, opts in explicitly with DEFAULT_VIDEO_COVERAGE_WAIT_MS.
    private val videoCoverageWaitMs: Long = 0L,
    private val videoCoverageWaitPollMs: Long = DEFAULT_VIDEO_COVERAGE_WAIT_POLL_MS,
    // How long a video file of an INTERRUPTED session must have been untouched, and how far apart
    // its two (length, mtime) samples are, before [export] trusts it as final (see [isVideoFinal]).
    // Tests shrink these; the clock is a seam for the same reason.
    private val videoQuietAgeMs: Long = DEFAULT_VIDEO_QUIET_AGE_MS,
    private val videoStabilitySampleMs: Long = DEFAULT_VIDEO_STABILITY_SAMPLE_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val compactVideoTranscoder: CaptureCompactVideoTranscoder = FfmpegAv1CompactVideoTranscoder(),
    // Test seam: whether Compact may store the log with zstd (falls back to DEFLATE when the native library can't load).
    private val zstdAvailable: () -> Boolean = { CaptureZstd.isAvailable },
) {
    /**
     * Cheap coverage-probe result cache keyed by source path+length so the popover's debounced
     * preview polling doesn't even pay for a fresh scan when the growing MKV hasn't changed since
     * the last tick. Read and written only from [probeCoverageEndMs], which is reached exclusively
     * through [previewVideoCoverage] (called by [preview]) and [waitForVideoCoverage] (called by
     * [export]) — both [preview] and [export] are themselves `@Synchronized`, i.e. both synchronize
     * on this same instance's monitor before either can touch this field, so a plain `private var`
     * is already safe here: there is no path to this field that isn't already serialized by one of
     * those two entry points, and adding a second, separate lock would just be redundant.
     */
    private var coverageProbeCache: Pair<CoverageProbeKey, Long?>? = null

    /** Serializes [finalizeSessionInPlace] with itself only; see its doc for why it must not share the export monitor. */
    private val finalizeLock = Any()

    private data class CoverageProbeKey(
        val sourcePath: String,
        val sourceLength: Long,
        val requestedStartMs: Long,
        val requestedEndMs: Long,
    )

    /** Checks that [session] is stopped with regular, size-bounded files, and returns its non-empty video file. */
    private fun requireFinalizableSession(session: CaptureSession): File? {
        val unfinalizable = when {
            session.status == CaptureStatus.RECORDING -> "Cannot finalize an active capture session"
            !session.directory.isDirectory -> "Capture session directory is missing: ${session.directory}"
            else -> null
        }
        if (unfinalizable != null) throw CaptureArchiveException(unfinalizable)
        requireRegularCaptureFile(session.logFile, "Capture log")
        if (session.storageVersion == CaptureStorageVersion.BLOCKS_V2) {
            requireRegularCaptureFile(session.blockIndexFile, "Capture block index")
            requireRegularCaptureFile(session.syncFile, "Capture sync metadata")
        } else {
            requireRegularCaptureFile(session.indexFile, "Capture index")
        }
        require(session.logFile.length() <= MAX_ARCHIVE_ENTRY_BYTES) {
            "Capture log exceeds the size limit"
        }
        val mappingLength = if (session.storageVersion == CaptureStorageVersion.BLOCKS_V2) {
            session.blockIndexFile.length()
        } else {
            session.indexFile.length()
        }
        require(mappingLength <= MAX_MAPPING_BYTES) {
            "Capture mapping exceeds the size limit"
        }

        val videoFile = session.videoFile.takeIf { it.isFile && it.length() > 0L }
        if (session.settings.recordVideo && session.videoFile.exists() && !session.videoFile.isFile) {
            throw CaptureArchiveException("Capture video is not a regular file: ${session.videoFile}")
        }
        if (videoFile != null) {
            require(videoFile.length() <= MAX_VIDEO_BYTES) {
                "Capture video exceeds the size limit"
            }
            require(session.videoStartElapsedMs != null) {
                "Capture video has no start-time reference"
            }
        }
        return videoFile
    }

    /**
     * Publishes the durable representation of a stopped capture beside its recorder output.
     *
     * This deliberately does not create a ZIP, remux the MKV, or copy any raw asset. The
     * recorder's files are already the canonical extracted capture; finalization only derives
     * the portable log-to-video mapping and descriptor, then re-opens that directory through the
     * normal reader so callers receive exactly the same validation as imported archives.
     *
     * Serialized on [finalizeLock], NOT on this exporter's monitor ([export]/[preview] hold that one for the
     * whole of a Compact encode, which can take minutes, and Stop must not wait for it). That is safe because
     * the two never write the same file: an export only reads the session's frozen log/index prefix, sync
     * metadata, video and screenshots and writes into its own temp/work directories next to the destination
     * (plus [coverageProbeCache], which finalization never touches), while finalization only reads those same
     * files and writes the session's own descriptor (`capture.indagium.json`, and for a legacy session
     * `timeline/rows.jsonl`, which no export reads) from a `.finalize-` staging directory of its own.
     */
    @Suppress("ThrowsCount", "TooGenericExceptionCaught")
    fun finalizeSessionInPlace(session: CaptureSession): ImportedCapture = synchronized(finalizeLock) {
        finalizeSessionInPlaceLocked(session)
    }

    @Suppress("ThrowsCount", "TooGenericExceptionCaught")
    private fun finalizeSessionInPlaceLocked(session: CaptureSession): ImportedCapture {
        val videoFile = requireFinalizableSession(session)

        if (session.storageVersion == CaptureStorageVersion.BLOCKS_V2) {
            return finalizeSparseSessionInPlace(session, videoFile)
        }

        val input = validateFinalizationInput(session)
        val staging = Files.createTempDirectory(session.directory.toPath(), ".finalize-").toFile()
        val stagingSelection = File(staging, ".selected-index.jsonl")
        val stagingDescriptor = File(staging, CAPTURE_DESCRIPTOR_NAME)
        val descriptorFile = File(session.directory, CAPTURE_DESCRIPTOR_NAME)
        try {
            val frozenRecordCount = freezeSelection(
                indexFile = session.indexFile,
                frozenBytes = session.indexFile.length(),
                frozenLogBytes = session.logFile.length(),
                destination = stagingSelection,
            )
            require(frozenRecordCount >= input.indexRecordCount) {
                "Capture index changed while finalizing"
            }
            // Archive v3: no row-by-row mapping file is published any more (see this file's module
            // doc and estimateCaptureSyncAnchor) — a stopped/finalized-in-place session references
            // the raw, unremuxed MKV, so there is no clip to bound the anchor's video coverage
            // (includeRawVideo=true, clip=null, same as the old writeMapping call this replaces).
            val syncAnchor = computeCaptureSyncAnchor(
                logFile = session.logFile,
                selectionIndex = stagingSelection,
                session = session,
                clip = null,
                includeRawVideo = videoFile != null,
            )
            val clippedAvailability = clipAvailabilityIntervals(
                session.availabilityIntervals,
                baseElapsedMs = 0L,
                endElapsedMs = session.elapsedMs.coerceAtLeast(0L),
            )
            val stagedTimeline = File(staging, "timeline/rows.jsonl").apply { parentFile?.mkdirs() }
            writeTimelineRows(
                session.indexFile,
                session.indexFile.length(),
                stagedTimeline,
                baseElapsedMs = 0L,
                durationMs = session.elapsedMs.coerceAtLeast(0L),
                availabilityIntervals = clippedAvailability,
            )
            val timelineAsset = asset("timeline/rows.jsonl", stagedTimeline)

            val logAsset = asset("logs/logcat.log", session.logFile)
            val videoAsset = videoFile?.let { asset("video/screen.mkv", it) }
            val videoStart = session.videoStartElapsedMs
            val videoActualStart = if (videoAsset != null && videoStart != null) {
                videoStart - session.manualOffsetMs
            } else {
                null
            }
            val descriptor = CaptureArchiveDescriptor(
                // Legacy retained sessions are never rewritten into the new layout just because
                // this build can emit v5. Keep their established v4 files and row timeline intact.
                formatVersion = 4,
                app = "Indagium ${BuildInfo.APP_VERSION}",
                sessionId = session.id,
                device = CaptureArchiveDevice(
                    session.device.serial,
                    session.device.state,
                    session.device.model,
                    session.device.emulator,
                ),
                sessionStartedEpochMs = session.startedEpochMs,
                exportedEpochMs = System.currentTimeMillis(),
                range = CaptureRange.ALL,
                manualOffsetMs = session.manualOffsetMs,
                interruptions = session.interruptions,
                log = logAsset,
                logStartMs = input.firstElapsedMs ?: 0L,
                logEndMs = input.lastElapsedMs ?: session.elapsedMs.coerceAtLeast(0L),
                mapping = null,
                video = videoAsset,
                videoStartMs = videoActualStart,
                videoEndMs = if (videoAsset != null) input.lastVideoElapsedMs else null,
                screenshots = emptyList(),
                // finalizeSessionInPlace publishes the recorder's own directory in place, never a
                // snapshot .zip — there's no "notes as of this snapshot" concept here, only the live
                // tab's own (unexported) Notes, which stay exactly where they already are.
                notes = null,
                markers = emptyList(),
                syncAnchor = syncAnchor,
                timeline = timelineAsset,
                availabilityIntervals = clippedAvailability,
                timelineBaseElapsedMs = 0L,
                timelineDurationMs = session.elapsedMs.coerceAtLeast(0L),
                availabilityFramesRendered = false,
                showUnavailableFrames = session.settings.showUnavailableFrames,
            )
            publishReplacing(stagedTimeline, File(session.directory, "timeline/rows.jsonl"))
            stagingDescriptor.writeText(descriptor.toJson(), Charsets.UTF_8)

            publishReplacing(stagingDescriptor, descriptorFile)

            return CaptureArchiveReader.open(descriptorFile, session.directory)
        } catch (failure: CaptureArchiveException) {
            throw failure
        } catch (failure: InterruptedException) {
            throw failure
        } catch (failure: Exception) {
            throw CaptureArchiveException(
                "Capture finalization failed: ${failure.message ?: failure::class.simpleName}",
                failure,
            )
        } finally {
            deleteTree(staging)
        }
    }

    /** Publishes the sparse recorder files directly; no per-row index or timeline is staged. */
    @Suppress("TooGenericExceptionCaught") // Filesystem and archive-reader failures become one contextual finalization error.
    private fun finalizeSparseSessionInPlace(session: CaptureSession, videoFile: File?): ImportedCapture {
        val descriptorFile = File(session.directory, CAPTURE_DESCRIPTOR_NAME)
        try {
            val input = validateFinalizationInput(session)
            val metadata = session.syncMetadataOverride ?: CaptureSyncMetadata.parse(readTextShared(session.syncFile))
            require(metadata.logBytes == session.logFile.length() && metadata.rowCount == input.rowCount) {
                "Capture sync metadata does not match the frozen recorder files"
            }
            val blocks = CaptureBlockIndex.read(
                session.blockIndexFile,
                session.logFile,
                maxIndexBytes = session.frozenBlockIndexBytes ?: session.blockIndexFile.length(),
                maxLogBytes = session.frozenLogBytes ?: session.logFile.length(),
            )
            require(blocks.indexedLogBytes == metadata.logBytes && blocks.indexedRows == metadata.rowCount) {
                "Capture block index does not match the sync metadata"
            }
            val clippedAvailability = clipAvailabilityIntervals(
                session.availabilityIntervals,
                baseElapsedMs = 0L,
                endElapsedMs = session.elapsedMs.coerceAtLeast(0L),
            )
            val logAsset = asset("logs/logcat.log", session.logFile)
            val blocksAsset = asset("mapping/blocks.jsonl", session.blockIndexFile)
            val syncAsset = asset("timeline/sync.json", session.syncFile)
            val videoAsset = videoFile?.let { asset("video/screen.mkv", it) }
            val videoActualStart = if (videoAsset != null) {
                session.videoStartElapsedMs?.minus(session.manualOffsetMs)
            } else {
                null
            }
            val descriptor = CaptureArchiveDescriptor(
                formatVersion = CAPTURE_LOGCAT_ARCHIVE_VERSION,
                app = "Indagium ${BuildInfo.APP_VERSION}",
                sessionId = session.id,
                device = CaptureArchiveDevice(session.device.serial, session.device.state, session.device.model, session.device.emulator),
                sessionStartedEpochMs = session.startedEpochMs,
                exportedEpochMs = System.currentTimeMillis(),
                range = CaptureRange.ALL,
                manualOffsetMs = session.manualOffsetMs,
                interruptions = session.interruptions,
                log = logAsset,
                logStartMs = input.firstElapsedMs ?: 0L,
                logEndMs = input.lastElapsedMs ?: session.elapsedMs.coerceAtLeast(0L),
                mapping = null,
                video = videoAsset,
                videoStartMs = videoActualStart,
                videoEndMs = if (videoAsset != null) input.lastVideoElapsedMs else null,
                screenshots = emptyList(),
                notes = null,
                markers = emptyList(),
                timeline = null,
                availabilityIntervals = clippedAvailability,
                timelineBaseElapsedMs = metadata.timelineBaseElapsedMs,
                timelineDurationMs = metadata.timelineDurationMs,
                availabilityFramesRendered = false,
                showUnavailableFrames = session.settings.showUnavailableFrames,
                blocks = blocksAsset,
                sparseSync = syncAsset,
            )
            descriptorFile.writeText(descriptor.toJson(), Charsets.UTF_8)
            return CaptureArchiveReader.open(descriptorFile, session.directory)
        } catch (failure: CaptureArchiveException) {
            throw failure
        } catch (failure: Exception) {
            throw CaptureArchiveException(
                "Capture finalization failed: ${failure.message ?: failure::class.simpleName}",
                failure,
            )
        }
    }

    /**
     * Computes the exact frozen range and current video coverage without publishing or changing
     * the session. The temporary index spool is deleted before returning; callers can therefore
     * use this as a preflight while the recorder keeps writing.
     */
    @Synchronized
    fun preview(session: CaptureSession, request: CaptureExportRequest): CaptureExportPreview {
        return previewSparseV5(session, request)
    }

    /**
     * Cheap by construction, because the popover asks again every second: block checksums are not verified here (export
     * still verifies them), blocks wholly inside the window and inside one reliable clock segment contribute their
     * recorded time envelope without being read, and the answer is memoized process-wide by everything it depends on
     * ([CaptureExportPreviewCache]) so a stopped session is only ever scanned once.
     */
    @Suppress("CyclomaticComplexMethod") // Coordinates the frozen log prefix with an independent video-coverage preview.
    private fun previewSparseV5(originalSession: CaptureSession, request: CaptureExportRequest): CaptureExportPreview {
        checkNotInterrupted()
        require(request.customMinutes > 0) { "Custom capture range must be positive" }
        val key = CaptureExportPreviewKey.of(originalSession, request, videoExporter)
        val destinationExists = request.destination.absoluteFile.exists()
        CaptureExportPreviewCache.get(key)?.let { return it.copy(destinationExists = destinationExists) }
        val lease = if (originalSession.storageVersion == CaptureStorageVersion.BLOCKS_V2) null
        else LegacySparseAdapterCache.acquire(originalSession)
        try {
            CapturePreviewDiagnostics.computations.incrementAndGet()
            val session = lease?.adapter?.session ?: originalSession
            val checkpoint = requireSnapshotCheckpoint(session, request)
            require(session.logFile.isFile && session.blockIndexFile.isFile) { "Capture log or block index is missing" }
            val frozenLogBytes = session.frozenLogBytes ?: session.logFile.length()
            val frozenBlockBytes = session.frozenBlockIndexBytes ?: session.blockIndexFile.length()
            require(frozenLogBytes in 0..session.logFile.length()) { "Capture log is shorter than its frozen boundary" }
            val metadata = mergeManualAnchors(
                session.syncMetadataOverride ?: CaptureSyncMetadata.parse(readTextShared(session.syncFile)),
                session.manualSegmentAnchors + request.captureSegmentAnchors,
            )
            require(metadata.logBytes == frozenLogBytes) { "Capture sync metadata does not match the frozen log boundary" }
            val index = CaptureBlockIndex.read(
                session.blockIndexFile,
                session.logFile,
                maxIndexBytes = frozenBlockBytes,
                maxLogBytes = frozenLogBytes,
                verifyByteRange = 0L..-1L,
            )
            require(index.indexedRows == metadata.rowCount && index.indexedLogBytes == metadata.logBytes) {
                "Capture block index does not match the frozen sync metadata"
            }
            val timing = sparseTimelineForSession(session, metadata)
            val selection = if (request.range == CaptureRange.SELECTION) {
                val first = requireNotNull(request.selectedFirstRowOrdinal) { "Selection export requires a first row" }
                val last = requireNotNull(request.selectedLastRowOrdinal) { "Selection export requires a last row" }
                require(first > 0 && first <= last && last <= metadata.rowCount) {
                    "Selection export row bounds must be positive, ordered, and inside the frozen capture"
                }
                findSparseSelectionBounds(session, metadata, timing, index, frozenBlockBytes, frozenLogBytes, first, last, verifyBlocks = false)
            } else {
                null
            }
            val start = selection?.firstElapsedMs ?: requestedRangeStartMs(request, checkpoint)
            val end = selection?.lastElapsedMs ?: requestedRangeEndMs(request)
            val cursorByte = session.logCheckpointByteOffset.takeIf {
                request.range == CaptureRange.SINCE_SAVE && it >= 0L
            }
            require(cursorByte == null || cursorByte <= frozenLogBytes) { "Saved byte cursor is beyond the frozen log boundary" }
            require(cursorByte == null || session.logCheckpointRowOrdinal <= metadata.rowCount) {
                "Saved row cursor is beyond the frozen capture"
            }
            val logBounds = selection ?: findSparseRangeBounds(
                SparseScanContext(session, metadata, timing, index, frozenBlockBytes, frozenLogBytes, verifyBlocks = false),
                SparseRangeQuery(
                    start, end, request.range == CaptureRange.SINCE_SAVE && checkpoint >= 0L,
                    cursorByte, session.logCheckpointRowOrdinal.takeIf { cursorByte != null },
                ),
                previewEnvelope = CapturePreviewDiagnostics.envelopeEnabled,
            )
            val videoStart = selection?.firstElapsedMs ?: requestedRangeStartMs(
                request,
                if (request.range == CaptureRange.SINCE_SAVE) session.effectiveVideoCheckpointMs else checkpoint,
            )
            val videoEnd = selection?.lastElapsedMs ?: end
            val includeVideo = session.settings.recordVideo && request.includeVideo
            val availabilityStart = videoStart.takeUnless { it == Long.MIN_VALUE } ?: 0L
            val renderAvailability = includeVideo && session.settings.showUnavailableFrames &&
                videoExporter is CaptureAvailabilityVideoExporter &&
                hasAvailabilityMetadataInRange(session, availabilityStart, videoEnd)
            val coverage = if (!includeVideo) {
                null
            } else if (renderAvailability) {
                PreviewVideoCoverage(videoEnd, 0L)
            } else {
                previewVideoCoverage(session, videoStart, videoEnd)
            }
            val preview = CaptureExportPreview(
                logStartMs = logBounds?.firstElapsedMs,
                logEndMs = logBounds?.lastElapsedMs,
                videoCoveredEndMs = coverage?.coveredEndMs,
                videoShortfallMs = coverage?.shortfallMs,
                selectedFirstRowOrdinal = request.selectedFirstRowOrdinal,
                selectedLastRowOrdinal = request.selectedLastRowOrdinal,
                destinationExists = destinationExists,
                includeVideo = includeVideo,
            )
            CaptureExportPreviewCache.put(key, preview)
            return preview
        } finally {
            lease?.close()
        }
    }

    /**
     * Uses the same growing-file snapshot and packet-window implementation as [export], but stages
     * its result in an unreferenced temporary file. The session and destination are untouched, so
     * this can safely run repeatedly while the recorder and its tailer remain active.
     */
    private fun previewVideoCoverage(
        session: CaptureSession,
        videoRangeStartMs: Long,
        selectedEndMs: Long,
        sourceStartOverrideMs: Long? = null,
        sourceEndOverrideMs: Long? = null,
    ): PreviewVideoCoverage? {
        val requestedElapsedStart = videoRangeStartMs.takeUnless { it == Long.MIN_VALUE } ?: 0L
        val expectedShortfall = (selectedEndMs - requestedElapsedStart).coerceAtLeast(0L)
        val videoStartElapsed = session.videoStartElapsedMs ?: return PreviewVideoCoverage(
            coveredEndMs = null,
            shortfallMs = expectedShortfall,
        )
        val videoAvailableStart = maxOf(videoRangeStartMs, videoStartElapsed - session.manualOffsetMs)
        val effectiveShortfall = (selectedEndMs - videoAvailableStart).coerceAtLeast(0L)
        val source = session.videoFile
        if (!source.isFile || source.length() <= 0L) {
            return PreviewVideoCoverage(coveredEndMs = null, shortfallMs = effectiveShortfall)
        }
        val requestedSourceStart = sourceStartOverrideMs?.coerceAtLeast(0L) ?: if (videoRangeStartMs == Long.MIN_VALUE) {
            0L
        } else {
            (videoRangeStartMs - videoStartElapsed + session.manualOffsetMs).coerceAtLeast(0L)
        }
        val requestedSourceEnd = sourceEndOverrideMs?.coerceAtLeast(requestedSourceStart)
            ?: (selectedEndMs - videoStartElapsed + session.manualOffsetMs).coerceAtLeast(requestedSourceStart)
        if (requestedSourceEnd <= requestedSourceStart) {
            return PreviewVideoCoverage(coveredEndMs = null, shortfallMs = effectiveShortfall)
        }
        checkNotInterrupted()
        val coveredEndSourceMs = probeCoverageEndMs(source, requestedSourceStart, requestedSourceEnd)
        checkNotInterrupted()
        return if (coveredEndSourceMs == null) {
            // A growing source may not contain a complete packet/window yet. Preflight reports that
            // gap and leaves the real export to surface the actionable exporter error on Save.
            PreviewVideoCoverage(coveredEndMs = null, shortfallMs = effectiveShortfall)
        } else {
            val coveredEndMs = coveredEndSourceMs + videoStartElapsed - session.manualOffsetMs
            PreviewVideoCoverage(
                coveredEndMs = coveredEndMs,
                shortfallMs = (selectedEndMs - coveredEndMs).coerceAtLeast(0L),
            )
        }
    }

    /**
     * Reports the covered end (source video PTS, ms) of [requestedStartMs]..[requestedEndMs] in the
     * live [source], using [CaptureVideoCoverageProbe] when [videoExporter] implements it (the real
     * [FfmpegCaptureVideoExporter] always does) and caching by (path, length, request) so a
     * debounced poll against an unchanged file costs nothing. Falls back to the heavier
     * export-and-discard path only for a [CaptureVideoExporter] that doesn't also implement the
     * cheap probe (e.g. a minimal test fake) — no production code path takes that branch.
     */
    private fun probeCoverageEndMs(source: File, requestedStartMs: Long, requestedEndMs: Long): Long? {
        val key = CoverageProbeKey(source.absolutePath, source.length(), requestedStartMs, requestedEndMs)
        coverageProbeCache?.let { (cachedKey, cachedResult) -> if (cachedKey == key) return cachedResult }
        val probe = videoExporter as? CaptureVideoCoverageProbe
        val result = if (probe != null) {
            runCatching { probe.coverageEndMs(source, requestedStartMs, requestedEndMs) }.getOrNull()
        } else {
            val temporaryDestination = Files.createTempFile("capture-preview-video-", ".mkv").toFile()
            try {
                runCatching { videoExporter.export(source, temporaryDestination, requestedStartMs, requestedEndMs).coveredEndMs }.getOrNull()
            } finally {
                temporaryDestination.delete()
            }
        }
        coverageProbeCache = key to result
        return result
    }

    private data class PreviewVideoCoverage(val coveredEndMs: Long?, val shortfallMs: Long)

    /**
     * Polls, bounded by [videoCoverageWaitMs], for a live recording's growing MKV to cover up to
     * [requestedEndMs] before [export] snapshots its prefix (see the call site's comment for why).
     * Never throws for "still not covered" — a bound that expires just means [export] proceeds and
     * reports whatever coverage genuinely exists, exactly as it did before this wait existed;
     * [checkNotInterrupted] is what makes the wait itself cancellable, same as every other step.
     */
    private fun waitForVideoCoverage(
        source: File,
        requestedStartMs: Long,
        requestedEndMs: Long,
        onWaitingForVideo: (() -> Unit)?,
    ) {
        if (videoCoverageWaitMs <= 0L) return
        val deadlineNanos = System.nanoTime() + videoCoverageWaitMs * NANOS_PER_MILLISECOND
        var notified = false
        // Backs off (doubling, capped) rather than polling at a flat interval for the whole wait:
        // each poll is cheap now (probeCoverageEndMs scans the live file directly — see
        // FfmpegCaptureVideoExporter.coverageEndMs — and the length-keyed cache skips the scan
        // entirely when the file hasn't grown), but a session stalled for the full 8s bound would
        // otherwise still pay for up to 40 of them.
        var pollMs = videoCoverageWaitPollMs
        while (true) {
            checkNotInterrupted()
            val coveredEndMs = probeCoverageEndMs(source, requestedStartMs, requestedEndMs)
            if (coveredEndMs != null && coveredEndMs >= requestedEndMs) return
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) return
            if (!notified) {
                notified = true
                runCatching { onWaitingForVideo?.invoke() }
            }
            val sleepMs = minOf(pollMs, remainingNanos / NANOS_PER_MILLISECOND).coerceAtLeast(1L)
            try {
                Thread.sleep(sleepMs)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            pollMs = (pollMs * VIDEO_COVERAGE_WAIT_POLL_BACKOFF_MULTIPLIER).coerceAtMost(VIDEO_COVERAGE_WAIT_POLL_MAX_MS)
        }
    }

    /**
     * Whether [session]'s video file may be read directly ([CaptureVideoExporter.exportFinal]) instead
     * of through a prefix snapshot. [CaptureSession.status] alone is not proof: it can be read from
     * disk, and `CaptureRecorder.recoverSessions()` (run by any other recorder's start, or another app
     * instance where single-instance is skipped) marks a still-recording session INTERRUPTED until its
     * owner persists again, while its MKV keeps growing. So:
     * - RECORDING is never final.
     * - A session this process is still recording ([LiveCaptureSessions]) is never final.
     * - STOPPED is final: only the owning recorder writes it, after it closed the MKV.
     * - INTERRUPTED is final only when the file is demonstrably quiet: untouched for
     *   [videoQuietAgeMs] and unchanged (length and mtime) across two samples [videoStabilitySampleMs]
     *   apart. Anything else falls back to the always-safe snapshot export.
     */
    private fun isVideoFinal(session: CaptureSession): Boolean = when {
        session.status == CaptureStatus.RECORDING -> false
        LiveCaptureSessions.isLive(session.directory) -> false
        session.status == CaptureStatus.STOPPED -> true
        else -> isVideoQuiet(session.videoFile)
    }

    private fun isVideoQuiet(file: File): Boolean {
        val first = FileStamp.of(file)
        if (first.lastModifiedMs <= 0L || clockMs() - first.lastModifiedMs < videoQuietAgeMs) return false
        try {
            Thread.sleep(videoStabilitySampleMs)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return FileStamp.of(file) == first
    }

    private data class FileStamp(val length: Long, val lastModifiedMs: Long) {
        companion object {
            fun of(file: File) = FileStamp(file.length(), file.lastModified())
        }
    }

    private fun isNoUsableVideoInterval(failure: Exception): Boolean {
        if (failure is IllegalArgumentException) return true
        val message = failure.message?.lowercase() ?: return false
        return "no readable video" in message ||
            "no readable keyframe" in message ||
            "no complete video" in message ||
            "no readable bytes" in message
    }

    /**
     * [onWaitingForVideo] fires at most once, only if [waitForVideoCoverage] actually starts
     * polling (i.e. the requested end wasn't already covered) — the UI uses it to swap the export
     * popover's generic busy message for one that explains the pause instead of looking stuck.
     */
    @Synchronized
    fun export(
        session: CaptureSession,
        request: CaptureExportRequest,
        onWaitingForVideo: (() -> Unit)? = null,
        notes: Annotations? = null,
        onStatus: ((String) -> Unit)? = null,
    ): CaptureExportResult = exportSparseV5(session, request, onWaitingForVideo, notes, onStatus)

    @Suppress("CyclomaticComplexMethod", "LongMethod", "TooGenericExceptionCaught")
    private fun exportSparseV5(
        originalSession: CaptureSession,
        request: CaptureExportRequest,
        onWaitingForVideo: (() -> Unit)?,
        notes: Annotations?,
        onStatus: ((String) -> Unit)?,
    ): CaptureExportResult {
        checkNotInterrupted()
        require(request.customMinutes > 0) { "Custom capture range must be positive" }
        val destination = request.destination.absoluteFile
        require(request.overwriteExisting || !destination.exists()) { "Capture destination already exists: $destination" }
        val parent = destination.parentFile ?: File(".").absoluteFile
        require(parent.mkdirs() || parent.isDirectory) { "Cannot create capture destination directory: $parent" }
        val adapter = if (originalSession.storageVersion == CaptureStorageVersion.BLOCKS_V2) null
        else buildLegacySparseAdapter(originalSession, parent)
        val session = adapter?.session ?: originalSession
        try {
            val snapshotCheckpoint = requireSnapshotCheckpoint(session, request)
            require(session.logFile.isFile) { "Capture log is missing: ${session.logFile}" }
            require(session.blockIndexFile.isFile) { "Capture block index is missing: ${session.blockIndexFile}" }
            val frozenLogBytes = session.frozenLogBytes ?: session.logFile.length()
            val frozenBlockBytes = session.frozenBlockIndexBytes ?: session.blockIndexFile.length()
            require(frozenLogBytes in 0..session.logFile.length()) { "Capture log is shorter than its frozen boundary" }
            val sourceMetadata = (session.syncMetadataOverride ?: CaptureSyncMetadata.parse(readTextShared(session.syncFile)))
            val metadata = mergeManualAnchors(sourceMetadata, session.manualSegmentAnchors + request.captureSegmentAnchors)
            require(metadata.logBytes == frozenLogBytes) { "Capture sync metadata does not match the frozen log boundary" }
            val blockIndex = CaptureBlockIndex.read(
                session.blockIndexFile,
                session.logFile,
                maxIndexBytes = frozenBlockBytes,
                maxLogBytes = frozenLogBytes,
                verifyByteRange = 0L..-1L,
            )
            require(blockIndex.indexedRows == metadata.rowCount && blockIndex.indexedLogBytes == metadata.logBytes) {
                "Capture block index does not match the frozen sync metadata"
            }
            val timing = sparseTimelineForSession(session, metadata)
            val selectionBounds = if (request.range == CaptureRange.SELECTION) {
                val first = requireNotNull(request.selectedFirstRowOrdinal) { "Selection export requires a first row" }
                val last = requireNotNull(request.selectedLastRowOrdinal) { "Selection export requires a last row" }
                require(first > 0 && first <= last && last <= metadata.rowCount) {
                    "Selection export row bounds must be positive, ordered, and inside the frozen capture"
                }
                findSparseSelectionBounds(session, metadata, timing, blockIndex, frozenBlockBytes, frozenLogBytes, first, last)
            } else {
                null
            }
            val requestedLogStartMs = selectionBounds?.firstElapsedMs ?: requestedRangeStartMs(request, snapshotCheckpoint)
            val selectedEndMs = selectionBounds?.lastElapsedMs ?: requestedRangeEndMs(request)
            val sourceCursorByteOffset = session.logCheckpointByteOffset.takeIf {
                request.range == CaptureRange.SINCE_SAVE && it >= 0L
            }
            val sourceCursorRowOrdinal = session.logCheckpointRowOrdinal.takeIf { sourceCursorByteOffset != null }
            require(sourceCursorByteOffset == null || sourceCursorByteOffset <= frozenLogBytes) {
                "Saved byte cursor is beyond the frozen log boundary"
            }
            require(sourceCursorByteOffset == null || requireNotNull(sourceCursorRowOrdinal) <= metadata.rowCount) {
                "Saved row cursor is beyond the frozen capture"
            }
            val logBounds = selectionBounds ?: findSparseRangeBounds(
                SparseScanContext(session, metadata, timing, blockIndex, frozenBlockBytes, frozenLogBytes),
                SparseRangeQuery(
                    requestedLogStartMs, selectedEndMs, request.range == CaptureRange.SINCE_SAVE && snapshotCheckpoint >= 0L,
                    sourceCursorByteOffset, sourceCursorRowOrdinal,
                ),
            )
            val logStartMs = logBounds?.firstElapsedMs ?: requestedLogStartMs
            val videoRangeStartMs = selectionBounds?.firstElapsedMs
                ?: requestedRangeStartMs(request, if (request.range == CaptureRange.SINCE_SAVE) session.effectiveVideoCheckpointMs else snapshotCheckpoint)
            val requestedTimelineBaseLocalMs = when {
                request.range == CaptureRange.ALL -> 0L
                request.range == CaptureRange.SELECTION -> selectionBounds?.firstElapsedMs ?: 0L
                request.range == CaptureRange.SINCE_SAVE -> sinceSaveTimelineBaseElapsedMs(
                    snapshotCheckpoint,
                    session.effectiveVideoCheckpointMs,
                    request.includeVideo,
                    session.settings.recordVideo,
                )
                requestedLogStartMs != Long.MIN_VALUE -> requestedLogStartMs
                else -> 0L
            }
            val timelineBaseLocalMs = if (sourceCursorByteOffset != null && logBounds != null) {
                minOf(requestedTimelineBaseLocalMs, logBounds.firstElapsedMs)
            } else {
                requestedTimelineBaseLocalMs
            }
            val videoConfigured = session.settings.recordVideo && request.includeVideo
            val videoStartElapsed = session.videoStartElapsedMs
            val requestedSourceStart = selectionBounds?.firstVideoMs?.coerceAtLeast(0L) ?: videoStartElapsed?.let {
                if (videoRangeStartMs == Long.MIN_VALUE) 0L else (videoRangeStartMs - it + session.manualOffsetMs).coerceAtLeast(0L)
            }
            val requestedSourceEnd = selectionBounds?.lastVideoMs?.coerceAtLeast(requestedSourceStart ?: 0L) ?: videoStartElapsed?.let {
                (selectedEndMs - it + session.manualOffsetMs).coerceAtLeast(requestedSourceStart ?: 0L)
            }
            val normalVideoRange = videoConfigured && videoStartElapsed != null && session.videoFile.isFile &&
                session.videoFile.length() > 0L && requestedSourceStart != null && requestedSourceEnd != null &&
                requestedSourceEnd > requestedSourceStart
            val availabilityStart = videoRangeStartMs.takeUnless { it == Long.MIN_VALUE } ?: 0L
            val renderAvailability = videoConfigured && session.settings.showUnavailableFrames &&
                videoExporter is CaptureAvailabilityVideoExporter &&
                hasAvailabilityMetadataInRange(session, availabilityStart, selectedEndMs)
            val hasOfflineMetadata = hasAvailabilityMetadataInRange(session, availabilityStart, selectedEndMs)
            val includeVideo = normalVideoRange || renderAvailability
            val screenshotStartMs = selectionBounds?.firstElapsedMs ?: requestedLogStartMs
            val screenshots = snapshotScreenshots(
                session,
                screenshotStartMs,
                selectedEndMs,
                timelineBaseElapsedMs = metadata.timelineBaseElapsedMs,
            )
            require(screenshots.sumOf { it.length } <= MAX_SCREENSHOTS_BYTES) { "Capture screenshots exceed the combined size limit" }
            val preflightCandidates = sparseCandidateBlocks(
                blockIndex = blockIndex,
                metadata = metadata,
                selectedStartMs = logStartMs,
                selectedEndMs = selectedEndMs,
                selectedFirstRowOrdinal = request.selectedFirstRowOrdinal.takeIf { request.range == CaptureRange.SELECTION },
                selectedLastRowOrdinal = request.selectedLastRowOrdinal.takeIf { request.range == CaptureRange.SELECTION },
                sourceCursorByteOffset = sourceCursorByteOffset,
            )
            val estimatedLogBytes = preflightCandidates.fold(0L) { total, block ->
                saturatingAdd(total, block.byteEnd - block.byteStart)
            }
            val estimatedIndexBytes = preflightCandidates.fold(metadata.toJson().toByteArray(Charsets.UTF_8).size.toLong()) { total, block ->
                saturatingAdd(
                    total,
                    block.toJson().toString().toByteArray(Charsets.UTF_8).size.toLong() + SPARSE_INDEX_RECORD_OVERHEAD_BYTES,
                )
            }
            preflight(
                destination = destination,
                reserveBytes = session.settings.freeSpaceReserveBytes,
                logBytes = estimatedLogBytes,
                videoBytes = if (includeVideo) session.videoFile.length() else 0L,
                screenshotsBytes = screenshots.sumOf { it.length },
                timelineBytes = estimatedIndexBytes,
                // Compact reserve: a second copy of the log plus a transcoded video. It also covers the zstd
                // temp file in `work` (zstd worst case is input + ~0.4%, and normally a small fraction of it).
                extraWorkingBytes = if (request.format == CaptureExportFormat.COMPACT) {
                    saturatingAdd(
                        saturatingAdd(estimatedLogBytes, if (includeVideo) session.videoFile.length() else 0L),
                        if (includeVideo) session.videoFile.length() else 0L,
                    )
                } else {
                    0L
                },
            )
            val work = Files.createTempDirectory(parent.toPath(), ".${safeStem(destination.name)}-export-").toFile()
            val archiveTemp = File(parent, ".${destination.name}.tmp-${UUID.randomUUID()}")
            var published = false
            try {
                val markerRanges = if (session.settings.markerNotesInSnapshot && notes != null) {
                    notes.blocks.filterIsInstance<AnnBlock.Note>().mapNotNull { note ->
                        parseMarkerHeader(note.text)?.copy(noteBlockId = note.id)
                    }
                } else {
                    emptyList()
                }
                val staged = stageSparseSelection(
                    SparseStageRequest(
                        scan = SparseScanContext(session, metadata, timing, blockIndex, frozenBlockBytes, frozenLogBytes),
                        filter = SparseLineFilter(
                            selectedStartMs = selectionBounds?.firstElapsedMs ?: requestedLogStartMs,
                            selectedEndMs = selectedEndMs,
                            selectedFirstRowOrdinal = request.selectedFirstRowOrdinal.takeIf { request.range == CaptureRange.SELECTION },
                            selectedLastRowOrdinal = request.selectedLastRowOrdinal.takeIf { request.range == CaptureRange.SELECTION },
                            sourceCursorByteOffset = sourceCursorByteOffset,
                            sourceCursorRowOrdinal = sourceCursorRowOrdinal,
                        ),
                        excludeStart = request.range == CaptureRange.SINCE_SAVE && snapshotCheckpoint >= 0,
                        timelineBaseLocalMs = timelineBaseLocalMs,
                        markerRanges = markerRanges,
                        work = work,
                    ),
                )
                require(staged.recordCount > 0 || (request.range == CaptureRange.SINCE_SAVE && includeVideo) || hasOfflineMetadata) {
                    "The selected capture range contains no complete log lines"
                }
                preflight(
                    destination = destination,
                    reserveBytes = session.settings.freeSpaceReserveBytes,
                    logBytes = staged.logBytes,
                    videoBytes = if (includeVideo) session.videoFile.length() else 0L,
                    screenshotsBytes = screenshots.sumOf { it.length },
                    timelineBytes = staged.blockIndexFile.length() + staged.syncFile.length(),
                    // Same Compact reserve as above, zstd log temp file included.
                    extraWorkingBytes = if (request.format == CaptureExportFormat.COMPACT) {
                        saturatingAdd(
                            saturatingAdd(staged.logBytes, if (includeVideo) session.videoFile.length() else 0L),
                            if (includeVideo) session.videoFile.length() else 0L,
                        )
                    } else {
                        0L
                    },
                )
                val clippedAvailability = clipAvailabilityIntervals(
                    session.availabilityIntervals,
                    baseElapsedMs = timelineBaseLocalMs,
                    endElapsedMs = selectedEndMs,
                )
                val requestedContainer = session.settings.videoContainer
                val capturesAudio = session.settings.audio || session.settings.microphoneDeviceId != MICROPHONE_OFF_ID
                val container = if (requestedContainer == CaptureVideoContainer.MP4 && capturesAudio) CaptureVideoContainer.MKV else requestedContainer
                val containerFellBackForAudio = container != requestedContainer
                val videoEntryName = "screen.${container.extension}"
                val stagedVideo = if (includeVideo) File(work, videoEntryName) else null
                var videoUnavailableForRange = videoConfigured && !includeVideo
                var availabilityFramesRendered = false
                val clip = if (stagedVideo != null && renderAvailability) {
                    try {
                        val source = session.videoFile.takeIf { it.isFile && it.length() > 0L }
                        if (source != null && session.status == CaptureStatus.RECORDING && requestedSourceStart != null && requestedSourceEnd != null) {
                            waitForVideoCoverage(source, requestedSourceStart, requestedSourceEnd, onWaitingForVideo)
                        }
                        (videoExporter as CaptureAvailabilityVideoExporter).exportWithAvailability(
                            source = source,
                            destination = stagedVideo,
                            timelineStartElapsedMs = availabilityStart,
                            timelineEndElapsedMs = selectedEndMs,
                            sourceElapsedOriginMs = (videoStartElapsed ?: timelineBaseLocalMs) - session.manualOffsetMs,
                            availabilityIntervals = session.availabilityIntervals,
                            sourceIsFinal = source != null && isVideoFinal(session),
                        ).also { availabilityFramesRendered = true }
                    } catch (failure: Exception) {
                        if (!isNoUsableVideoInterval(failure)) throw failure
                        videoUnavailableForRange = true
                        null
                    }
                } else if (stagedVideo != null && requestedSourceStart != null && requestedSourceEnd != null) {
                    try {
                        if (session.status == CaptureStatus.RECORDING) {
                            waitForVideoCoverage(session.videoFile, requestedSourceStart, requestedSourceEnd, onWaitingForVideo)
                        }
                        if (isVideoFinal(session)) videoExporter.exportFinal(session.videoFile, stagedVideo, requestedSourceStart, requestedSourceEnd)
                        else videoExporter.export(session.videoFile, stagedVideo, requestedSourceStart, requestedSourceEnd)
                    } catch (failure: Exception) {
                        if (!isNoUsableVideoInterval(failure)) throw failure
                        videoUnavailableForRange = true
                        null
                    }
                } else {
                    null
                }
                checkNotInterrupted()
                val videoAvailable = stagedVideo?.let { it.isFile && it.length() > 0L } == true
                val effectiveClip = clip.takeIf { videoAvailable }
                if (request.range == CaptureRange.SINCE_SAVE) {
                    val hasUsableVideo = effectiveClip?.durationMs?.let { it > 0L } == true
                    require(staged.rowCount > 0 || hasUsableVideo || hasOfflineMetadata) {
                        "Nothing new to save: this Since last save range has no complete log rows, usable video coverage, or device-availability records"
                    }
                }
                val isCompact = request.format == CaptureExportFormat.COMPACT
                // Only the video can differ in size between ZIP and Compact (every other entry is
                // identical), so the choice is made here, once, before any notes/descriptor are built.
                val liveSource = originalSession.status == CaptureStatus.RECORDING || LiveCaptureSessions.isLive(originalSession.directory)
                val compactChoice = if (isCompact) {
                    chooseCompactVideo(
                        compactVideoTranscoder, stagedVideo?.takeIf { videoAvailable }, work, COMPACT_VIDEO_ENTRY_NAME, onStatus, liveSource,
                    )
                } else {
                    null
                }
                val shippedVideoFile = if (compactChoice != null) compactChoice.file else stagedVideo?.takeIf { videoAvailable }
                val shippedVideoEntryName = if (compactChoice != null) compactChoice.entryName else videoEntryName.takeIf { videoAvailable }
                val outputVideoOrigin = when {
                    !videoAvailable -> null
                    availabilityFramesRendered -> Math.addExact(sourceMetadata.timelineBaseElapsedMs, availabilityStart)
                    else -> {
                        val sourceOrigin = Math.subtractExact(
                            Math.addExact(
                                session.videoStartElapsedMs ?: 0L,
                                sourceMetadata.timelineBaseElapsedMs,
                            ),
                            session.manualOffsetMs,
                        )
                        Math.addExact(sourceOrigin, effectiveClip?.actualStartMs ?: 0L)
                    }
                }
                val sourceVideoOrigin = if (videoAvailable) {
                    val sourceElapsedOrigin = Math.subtractExact(videoStartElapsed ?: timelineBaseLocalMs, session.manualOffsetMs)
                    Math.addExact(sourceMetadata.timelineBaseElapsedMs, sourceElapsedOrigin)
                } else {
                    null
                }
                val manualVideoShift = if (sourceVideoOrigin != null && outputVideoOrigin != null) {
                    Math.subtractExact(sourceVideoOrigin, outputVideoOrigin)
                } else {
                    null
                }
                if (manualVideoShift != null) {
                    val rebased = staged.metadata.copy(
                        segments = staged.metadata.segments.map { segment ->
                            val anchor = segment.manualAnchor ?: return@map segment
                            segment.copy(manualAnchor = anchor.copy(videoMs = Math.addExact(anchor.videoMs, manualVideoShift)))
                        },
                    )
                    staged.syncFile.writeText(rebased.toJson(), Charsets.UTF_8)
                }
                val stagedScreenshots = stageScreenshots(screenshots, work)
                val (notesAsset, markerAssets) = stageNotes(work, session, notes, effectiveClip, shippedVideoEntryName, staged.markerClips)
                val logCodec = if (isCompact && zstdAvailable()) CaptureArchiveLogCodec.ZSTD else CaptureArchiveLogCodec.DEFLATE
                writeCapturedWithIndagiumBlurb(work, compact = isCompact, zstdLog = logCodec == CaptureArchiveLogCodec.ZSTD)
                val logAsset = asset("logcat.log", staged.logFile)
                val videoAsset = shippedVideoFile?.let { asset(requireNotNull(shippedVideoEntryName), it) }
                val screenshotAssets = stagedScreenshots.map { (path, file) -> asset(path, file) }
                val descriptorBase = Math.addExact(sourceMetadata.timelineBaseElapsedMs, timelineBaseLocalMs)
                val descriptor = CaptureArchiveDescriptor(
                    formatVersion = CAPTURE_LOGCAT_ARCHIVE_VERSION,
                    app = "Indagium ${BuildInfo.APP_VERSION}",
                    sessionId = session.id,
                    device = CaptureArchiveDevice(session.device.serial, session.device.state, session.device.model, session.device.emulator),
                    sessionStartedEpochMs = session.startedEpochMs,
                    exportedEpochMs = System.currentTimeMillis(),
                    range = request.range,
                    manualOffsetMs = session.manualOffsetMs,
                    interruptions = session.interruptions,
                    log = logAsset,
                    logStartMs = staged.firstElapsedMs ?: timelineBaseLocalMs,
                    logEndMs = staged.lastElapsedMs ?: selectedEndMs,
                    mapping = null,
                    video = videoAsset,
                    videoStartMs = outputVideoOrigin,
                    videoEndMs = outputVideoOrigin?.let { origin ->
                        effectiveClip?.let { origin + it.durationMs }
                            ?: if (availabilityFramesRendered) origin + (selectedEndMs - availabilityStart) else null
                    },
                    screenshots = screenshotAssets,
                    notes = notesAsset,
                    markers = markerAssets,
                    syncAnchor = null,
                    timeline = null,
                    availabilityIntervals = clippedAvailability,
                    timelineBaseElapsedMs = descriptorBase,
                    timelineDurationMs = staged.metadata.timelineDurationMs,
                    availabilityFramesRendered = availabilityFramesRendered,
                    showUnavailableFrames = session.settings.showUnavailableFrames,
                    blocks = asset("mapping/blocks.jsonl", staged.blockIndexFile),
                    sparseSync = asset("timeline/sync.json", staged.syncFile),
                )
                File(work, CAPTURE_DESCRIPTOR_NAME).writeText(descriptor.toJson(), Charsets.UTF_8)
                writeZip(work, archiveTemp, descriptor, logCodec)
                checkNotInterrupted()
                runCatching { onStatus?.invoke(if (request.format == CaptureExportFormat.COMPACT) "Publishing Compact archive…" else "Publishing ZIP…") }
                checkNotInterrupted()
                if (request.overwriteExisting) publishReplacing(archiveTemp, destination) else publishWithoutOverwrite(archiveTemp, destination)
                published = true
                // The descriptor's video times sit on the archive's absolute time base (they include the
                // source session's timelineBaseElapsedMs), but the result feeds the source session's
                // local Since-last-save cursors, like logCoveredEndMs: report them session-local.
                val videoCoveredEndMs = descriptor.videoEndMs?.let { Math.subtractExact(it, sourceMetadata.timelineBaseElapsedMs) }
                // A held picture (see CaptureVideoClip.framesEndMs) is no proof of video: the cursor stays where the frames end.
                val heldMs = effectiveClip?.let { clip -> clip.coveredEndMs - clip.framesEndMs } ?: 0L
                return CaptureExportResult(
                    file = destination,
                    logCoveredEndMs = staged.lastElapsedMs ?: selectedEndMs,
                    videoCoveredEndMs = videoCoveredEndMs,
                    videoActualStartMs = descriptor.videoStartMs?.let { Math.subtractExact(it, sourceMetadata.timelineBaseElapsedMs) },
                    message = buildString {
                        append(
                            if (compactChoice != null) {
                                compactMessage(compactChoice.outcome, videoUnavailableForRange)
                            } else {
                                when {
                                    videoAsset != null -> "Capture exported with video"
                                    videoUnavailableForRange -> "Capture exported; video has no usable coverage for this range"
                                    else -> "Capture exported"
                                }
                            },
                        )
                        val originalVideoShips = videoAsset != null && (compactChoice == null || compactChoice.shipsOriginalVideo)
                        if (originalVideoShips && containerFellBackForAudio) {
                            append(" (used .mkv: audio export to .mp4 is not supported)")
                        }
                        if (isCompact && logCodec == CaptureArchiveLogCodec.DEFLATE) {
                            append(" (log stored with DEFLATE: zstd is unavailable on this system)")
                        }
                        if (staged.uncertainBoundary) {
                            append(". Some capture timing is uncertain; boundary log rows may extend beyond the requested time range.")
                        }
                    },
                    logCoveredEndByteOffset = staged.sourceEndByteOffset,
                    logCoveredEndRowOrdinal = staged.sourceEndRowOrdinal,
                    videoCheckpointMs = videoCoveredEndMs?.let { it - heldMs },
                )
            } finally {
                deleteTree(work)
                if (!published) archiveTemp.delete()
            }
        } finally {
            adapter?.directory?.let(::releaseLegacyAdapterDirectory)
        }
    }
}

/**
 * Writes `notes.ann` (gated on [CaptureSettings.markerNotesInSnapshot]) and returns each marker's
 * clipped [CaptureArchiveMarker] alongside it. Deliberately does NOT rewrite the ordinal numbering
 * on [notes]' blocks before serializing them — the shipped notes.ann keeps every marker's
 * Note/LogRef exactly as the live tab had them (ORIGINAL, session-wide ordinals and all), and it's
 * [markerClips] (this function's second return value) that carries the export-local translation. Import-
 * side reconciliation — dropping an out-of-range marker's jump, clipping a partially-covered one,
 * and clearing stale sourceEntries — all happens once, at re-open time, in
 * [reanchorImportedCaptureNotes]; duplicating that logic here (to also produce "clean" shipped
 * bytes) would just be two places for the same rule to drift apart.
 *
 * [AnnBlock.Image] video frames ARE rewritten here, though — see [rewriteExportedVideoFrames].
 * [clip] is the effective clip this export actually staged ([export]'s own `effectiveClip`, null
 * when no video was included), and [videoEntryName] is that clip's archive entry name (e.g.
 * `"screen.mp4"`), also null when no video was included.
 */
private fun stageNotes(
    work: File,
    session: CaptureSession,
    notes: Annotations?,
    clip: CaptureVideoClip?,
    videoEntryName: String?,
    markerClips: List<CaptureArchiveMarker>,
): Pair<CaptureArchiveAsset?, List<CaptureArchiveMarker>> {
    if (!session.settings.markerNotesInSnapshot || notes == null) return null to emptyList()
    val rewritten = rewriteExportedVideoFrames(notes, session, clip, videoEntryName)
    val target = File(work, "notes.ann")
    target.writeText(rewritten.annotationsToken(), Charsets.UTF_8)
    return asset("notes.ann", target) to markerClips
}

/**
 * Bug fix: a marker screenshot's [com.indagium.model.VideoFrameReference] used to keep pointing at
 * the SESSION's own raw recording (`VideoSource.LocalFile(session.videoFile.absolutePath)`) at a
 * SOURCE-VIDEO-relative position (see AppState.attachMarkerScreenshot/screenshotCapture). After
 * Save + reopen, the tab's attached video is instead this export's own CLIP, starting at [clip]'s
 * `actualStartMs`, and identified by a durable [VideoSource.ArchiveEntry] rather than that same raw
 * file path — so [AppState.navigateToVideoFrame]'s exact-source-identity check always rejected the
 * old frame, and even a looser check would have seeked to the wrong offset (never shifted by the
 * clip's own start).
 *
 * Every [AnnBlock.Image] whose frame is from THIS session's own video is rewritten here to a
 * PORTABLE marker — `VideoSource.ArchiveEntry("", videoEntryName, videoEntryName)`, empty
 * `archivePath` meaning "this same archive" — with [VideoFrameReference.positionMs] rebased to be
 * relative to the clip's own start. [AppState.repointPortableVideoFrames] (called from
 * `openCaptureFile`/`offerCaptureNotesReimportIfNeeded` at import time) re-points that portable
 * marker at whatever source the reopened tab's attached video actually resolves to (an
 * `ArchiveEntry(zipPath, …)` for a `.zip`, or a `LocalFile` for an extracted directory). A frame
 * that falls outside what was actually exported — or no video was exported at all — is DETACHED
 * (kept as a plain image, `videoFrame = null`) instead of shipped with a stale or out-of-range
 * position: a missing seek link is a much smaller surprise than one that silently lands on the
 * wrong moment.
 */
private fun rewriteExportedVideoFrames(
    notes: Annotations,
    session: CaptureSession,
    clip: CaptureVideoClip?,
    videoEntryName: String?,
): Annotations {
    val sessionVideoSources = buildSet {
        add(VideoSource.LocalFile(session.videoFile.absolutePath))
        session.snapshotVideoSource?.let(::add)
    }
    return rewriteVideoFramesToArchiveEntry(
        notes, sessionVideoSources, clip?.let { it.actualStartMs..it.coveredEndMs }, clip?.actualStartMs ?: 0L, videoEntryName,
    )
}

private fun rangeStartMs(range: CaptureRange, cutoffMs: Long, customMinutes: Int, checkpointMs: Long): Long = when (range) {
    CaptureRange.ALL -> Long.MIN_VALUE
    CaptureRange.LAST_FIVE -> cutoffMs - LAST_FIVE_MINUTES * RANGE_MINUTES
    CaptureRange.LAST_TEN -> cutoffMs - LAST_TEN_MINUTES * RANGE_MINUTES
    CaptureRange.CUSTOM -> cutoffMs - customMinutes.toLong() * RANGE_MINUTES
    CaptureRange.SINCE_SAVE -> if (checkpointMs >= 0) checkpointMs else Long.MIN_VALUE
    CaptureRange.SELECTION -> error("Selection range requires explicit row bounds")
    CaptureRange.EXPLICIT -> error("Explicit range requires elapsed-time bounds")
}

private fun requestedRangeStartMs(request: CaptureExportRequest, checkpointMs: Long): Long =
    if (request.range == CaptureRange.EXPLICIT) {
        val start = requireNotNull(request.explicitStartElapsedMs) { "Explicit range requires a start time" }
        val end = requireNotNull(request.explicitEndElapsedMs) { "Explicit range requires an end time" }
        require(start >= 0L && end > start) { "Explicit capture range must be non-negative and ordered" }
        start
    } else {
        rangeStartMs(request.range, request.cutoffElapsedMs, request.customMinutes, checkpointMs)
            .takeIf { it == Long.MIN_VALUE }
            ?: rangeStartMs(request.range, request.cutoffElapsedMs, request.customMinutes, checkpointMs).coerceAtLeast(0L)
    }

private fun requestedRangeEndMs(request: CaptureExportRequest): Long =
    if (request.range == CaptureRange.EXPLICIT) {
        val start = requireNotNull(request.explicitStartElapsedMs) { "Explicit range requires a start time" }
        val end = requireNotNull(request.explicitEndElapsedMs) { "Explicit range requires an end time" }
        require(start >= 0L && end > start) { "Explicit capture range must be non-negative and ordered" }
        val boundedEnd = minOf(end, request.cutoffElapsedMs.coerceAtLeast(0L))
        require(boundedEnd > start) { "Explicit capture range is empty at the current capture boundary" }
        boundedEnd
    } else {
        request.cutoffElapsedMs.coerceAtLeast(0L)
    }

private fun hasAvailabilityMetadataInRange(session: CaptureSession, startElapsedMs: Long, endElapsedMs: Long): Boolean {
    if (endElapsedMs <= startElapsedMs) return false
    val start = startElapsedMs.coerceAtLeast(0L)
    val end = minOf(endElapsedMs, session.elapsedMs.coerceAtLeast(0L))
    if (end <= start) return false
    return session.availabilityIntervals.any { interval ->
        val intervalEnd = interval.endElapsedMs ?: session.elapsedMs.coerceAtLeast(0L)
        start < intervalEnd && interval.startElapsedMs < end
    }
}

private fun requireSnapshotCheckpoint(session: CaptureSession, request: CaptureExportRequest): Long {
    val checkpoint = session.effectiveSnapshotCheckpointMs
    require(request.range != CaptureRange.SINCE_SAVE || checkpoint >= 0) {
        "Since last save is unavailable until the first successful snapshot"
    }
    val end = requestedRangeEndMs(request).coerceAtMost(session.elapsedMs.coerceAtLeast(0L))
    require(request.range != CaptureRange.SINCE_SAVE || checkpoint <= end) {
        "Since last save is unavailable because its saved endpoint is later than this capture range"
    }
    if (request.range == CaptureRange.SINCE_SAVE && checkpoint == end) {
        val videoCursor = session.effectiveVideoCheckpointMs
        val currentBytes = session.frozenLogBytes ?: session.logFile.length()
        val hasUncoveredLogBytes = session.logCheckpointByteOffset >= 0L && session.logCheckpointByteOffset < currentBytes
        require(hasUncoveredLogBytes || (request.includeVideo && session.settings.recordVideo && videoCursor < end)) {
            "Nothing new to save: the range ends at the saved endpoint"
        }
    }
    return checkpoint
}

private fun clipAvailabilityIntervals(
    intervals: List<CaptureAvailabilityInterval>,
    baseElapsedMs: Long,
    endElapsedMs: Long,
): List<CaptureAvailabilityInterval> {
    if (endElapsedMs <= baseElapsedMs) return emptyList()
    return intervals.mapNotNull { interval ->
        val start = maxOf(interval.startElapsedMs, baseElapsedMs)
        val end = minOf(interval.endElapsedMs ?: endElapsedMs, endElapsedMs)
        if (end <= start) null else interval.copy(
            startElapsedMs = start - baseElapsedMs,
            endElapsedMs = end - baseElapsedMs,
        )
    }
}

private fun preflight(
    destination: File,
    reserveBytes: Long,
    logBytes: Long,
    videoBytes: Long,
    screenshotsBytes: Long,
    timelineBytes: Long,
    extraWorkingBytes: Long = 0L,
) {
    val payload = saturatingAdd(saturatingAdd(saturatingAdd(logBytes, videoBytes), screenshotsBytes), timelineBytes)
    val workingAndArchive = saturatingAdd(saturatingAdd(payload, payload), extraWorkingBytes)
    val required = saturatingAdd(saturatingAdd(workingAndArchive, PREFLIGHT_OVERHEAD_BYTES), reserveBytes)
    val usable = destination.parentFile?.usableSpace ?: 0
    require(usable >= required) { "Not enough free space to export capture (need $required bytes, have $usable bytes)" }
}

private fun publishWithoutOverwrite(temp: File, destination: File) {
    require(!destination.exists()) { "Capture destination already exists: $destination" }
    moveWithoutReplacing(temp.toPath(), destination.toPath())
}

private fun publishReplacing(temp: File, destination: File) {
    destination.parentFile?.mkdirs()
    moveReplacingAtomically(temp.toPath(), destination.toPath())
}

private fun safeStem(name: String): String = sanitizeFilename(name.substringBeforeLast('.')).ifBlank { "capture" }
