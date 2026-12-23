package com.indagium.capture

import com.indagium.codec.annotationsToken
import com.indagium.generated.BuildInfo
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.LogFormatProfile
import com.indagium.model.VideoSource
import com.indagium.utils.CaptureZstd
import com.indagium.utils.MAX_ARCHIVE_ENTRY_BYTES
import com.indagium.utils.logFormatProfileJson
import com.indagium.utils.moveWithoutReplacing
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.UUID

/*
 * Saving a DLT or script recording as a v6 "stream" capture archive (see CaptureArchiveStream.kt for the format), as a ZIP or as
 * Indagium Compact (`.ind`: a zstd log and, when it is smaller, AV1 video; see CompactVideoChoice.kt).
 * Without a record range the whole recording is saved: the recording, its `.line-timing` file and its video are copied
 * verbatim, with no cut, no line renumbering and no remux, and the record index only supplies the coverage fields. With a
 * record range ([StreamArchiveRequest.records]) the archive is a cut at record boundaries (StreamCaptureCut.kt): the selected
 * records' bytes, renumbered line timing and a remuxed video clip.
 */

private const val STREAM_LOG_ENTRY_STEM = "logs/capture"
private const val STREAM_PROFILE_ENTRY = "profile.json"
private const val STREAM_TIMING_ENTRY = "timing/lines.bin"
private const val STREAM_VIDEO_ENTRY_STEM = "video/screen"
private const val STREAM_NOTES_ENTRY = "notes.ann"
private const val COMPACT_STREAM_VIDEO_ENTRY = "$STREAM_VIDEO_ENTRY_STEM.mkv"
private const val ZSTD_UNAVAILABLE_NOTE = " (log stored with DEFLATE: zstd is unavailable on this system)"
private const val DEFAULT_LOG_EXTENSION = "log"
private const val DEFAULT_VIDEO_EXTENSION = "mkv"
private const val MAX_LOG_EXTENSION_LENGTH = 8
private const val STREAM_DEVICE_STATE = "stream"
private const val STAGING_PREFIX = ".stream-export-"
private const val BYTES_PER_MEGABYTE = 1024L * 1024L
private const val ARCHIVE_TEMP_NAME = "archive.zip.tmp"
private const val EXPORT_RESERVE_BYTES = 64L * 1024L * 1024L
private val VIDEO_EXTENSIONS = setOf("mkv", "mp4")
private val LOG_EXTENSION = Regex("[A-Za-z0-9]{1,$MAX_LOG_EXTENSION_LENGTH}")

/** What to save. [index] is built by the caller over [recording] (and over the length it had then, for a recording still growing). */
data class StreamArchiveRequest(
    val recording: File,
    val manifest: StreamCaptureManifest,
    /**
     * The profile the save was planned with: the tab's pinned profile (a reparse may have changed it) or the recording's own. A cut
     * reads its header line count, and the archive carries it as `profile.json`, so it reopens into the rows the save was mapped from.
     */
    val profile: LogFormatProfile,
    val index: StreamRecordIndex,
    val destination: File,
    /** Already prepared for saving by the caller. */
    val notes: Annotations? = null,
    val format: CaptureExportFormat = CaptureExportFormat.ZIP,
    /** Written into the descriptor; without [records] it must be [CaptureRange.ALL]. */
    val range: CaptureRange = CaptureRange.ALL,
    /** The 0-based record indices to save; null saves the whole recording verbatim (a stopped capture's "All"). */
    val records: IntRange? = null,
    /** The recording is still being written: a cut only, video snapshots the growing file, and an MP4 is not cut yet. */
    val live: Boolean = false,
    /**
     * The video script still writes the video: a live cut holds the frame written last on screen to the requested end. False once the
     * video ended while the log goes on (the script exited): the video is cut as final, as it stands.
     */
    val videoLive: Boolean = live,
    val includeVideo: Boolean = true,
    val videoExporter: CaptureVideoExporter = FfmpegCaptureVideoExporter(),
    /** Compact only: turns the video into AV1; the reduced live variant is used while [live]. */
    val compactTranscoder: CaptureCompactVideoTranscoder = FfmpegAv1CompactVideoTranscoder(),
    /** The markers among [notes] ([streamMarkerWindows]); they are written only when the archive has a notes asset. */
    val markers: StreamMarkers = StreamMarkers.NONE,
)

/**
 * Writes a stream recording to a v6 archive. Blocking and interruptible: run it on an IO thread. [zstdAvailable] is a test seam:
 * whether a Compact archive may store its log with zstd (DEFLATE when the native library cannot load). [nowEpochMs] comes last so
 * `StreamCaptureArchiveExporter { clock }` keeps working.
 */
class StreamCaptureArchiveExporter(
    private val zstdAvailable: () -> Boolean = { CaptureZstd.isAvailable },
    /** Test seam: the largest log the reader opens ([MAX_ARCHIVE_ENTRY_BYTES]); a larger recording or cut is refused before anything is staged. */
    private val logLimitBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
    /** Test seam: the reader's own limit for one staged asset of [CaptureArchiveDescriptor]; an archive with a larger one is never written. */
    private val assetLimitOf: (CaptureArchiveDescriptor, CaptureArchiveAsset) -> Long = ::assetLimit,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) {
    /**
     * Saves the recording, or the [StreamArchiveRequest.records] cut of it, as a ZIP or Compact archive at
     * [StreamArchiveRequest.destination], which must not exist. The archive is built in a hidden staging folder beside the
     * destination and moved into place only when complete, so a failure or an interrupt leaves neither the destination nor
     * temporary files behind. An archive the reader would refuse to open (a log or another asset over its size limit) is refused
     * with an [IOException] too, before it is published.
     */
    fun export(request: StreamArchiveRequest, onStatus: ((String) -> Unit)? = null): CaptureExportResult {
        val records = request.records
        val destination = request.destination.absoluteFile
        requireExportable(request, destination)
        val inputs = StreamExportInputs.of(request.recording, request.manifest, request.live, request.index)
        // The receipts, read once (by StreamExportInputs): they time every copied line, and the last one ends the span the video is cut to.
        val receipts = if (records == null) null else inputs.receipts
        val span = records?.let { request.index.spanOf(it, receipts) }
        val logBytes = span?.byteCount ?: request.recording.length()
        requireLogWithinLimit(logBytes)
        val parent = destination.parentFile ?: throw IOException("The capture destination has no folder: $destination")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("Could not create the folder $parent")
        // A finished video whose container states no duration counts until its frames are read, which is done only when counting it
        // would refuse a save that fits without it.
        val videoStaged = videoTakesRoom(request, inputs, span, CaptureVideoEndProbe::containerEndMs) &&
            (hasRoom(parent, request, inputs, logBytes, videoStaged = true) || !hasRoom(parent, request, inputs, logBytes, videoStaged = false) ||
                videoTakesRoom(request, inputs, span, CaptureVideoEndProbe::framesEndMs))
        requireFreeSpace(parent, inputs.payloadBytes(logBytes, videoStaged), transcodeBytes(request, inputs, videoStaged))
        val staging = File(parent, "$STAGING_PREFIX${UUID.randomUUID()}")
        Files.createDirectory(staging.toPath())
        try {
            val work = File(staging, "work").also { it.mkdirs() }
            val raw = if (records != null && span != null) {
                stageCut(request, inputs, records, span, receipts, work, onStatus)
            } else {
                stageWhole(request, inputs, work, onStatus)
            }
            val staged = finishStaging(request, inputs, raw, work, onStatus)
            val compact = request.format == CaptureExportFormat.COMPACT
            val logCodec = if (compact && zstdAvailable()) CaptureArchiveLogCodec.ZSTD else CaptureArchiveLogCodec.DEFLATE
            val descriptor = describe(request, staged)
            requireAssetsWithinLimits(descriptor)
            File(work, CAPTURE_DESCRIPTOR_NAME).writeText(descriptor.toJson(), Charsets.UTF_8)
            writeCapturedWithIndagiumBlurb(work, compact = compact, zstdLog = logCodec == CaptureArchiveLogCodec.ZSTD, logEntryName = descriptor.log.path)
            onStatus?.invoke(if (compact) "Writing Compact archive…" else "Writing ZIP…")
            val temp = File(staging, ARCHIVE_TEMP_NAME)
            CaptureArchiveZipWriter.write(work, temp, descriptor, logCodec)
            checkNotInterrupted()
            publish(temp, destination)
            return CaptureExportResult(
                file = destination, logCoveredEndMs = descriptor.logEndMs, videoCoveredEndMs = null, videoActualStartMs = null,
                message = resultMessage(destination, records, staged, videoOffered = request.includeVideo && inputs.video != null, logCodec),
                // What was written, not what the manifest names: a video left out (not wanted, unusable, a failed cut) is not claimed.
                videoIncluded = staged.video != null,
            )
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun requireExportable(request: StreamArchiveRequest, destination: File) {
        if (!request.live) streamRecordingLeaseError(request.recording)?.let { error(it) }
        val records = request.records
        if (records == null) {
            require(request.range == CaptureRange.ALL && !request.live) { "A range or a live recording is saved as a cut of its records" }
        } else {
            requireCuttable(request.index, records)
        }
        require(!destination.exists()) { "Capture destination already exists: $destination" }
        require(request.recording.isFile) { "The recording is no longer on disk: ${request.recording.name}" }
    }

    /**
     * "Saved <name> · <n> records", then for Compact what happened to the video (the Logcat wording), then why a video is missing.
     * [videoOffered]: the recording has a video the user wanted in the archive.
     */
    private fun resultMessage(
        destination: File,
        records: IntRange?,
        staged: StagedStream,
        videoOffered: Boolean,
        logCodec: CaptureArchiveLogCodec,
    ): String {
        val saved = if (records == null) {
            "Saved ${destination.name}"
        } else {
            val count = records.count()
            "Saved ${destination.name} · $count ${if (count == 1) "record" else "records"}"
        }
        val outcome = staged.compactOutcome
        // A video that is missing for a stated reason (a live MP4, a failed cut) is not also "without usable coverage".
        val compactNote = outcome?.let { compactMessage(it, videoUnavailableForRange = videoOffered && staged.video == null && staged.notices.isEmpty()) }
        val message = (listOfNotNull(saved, compactNote) + staged.notices).joinToString(" · ")
        return if (outcome != null && logCodec == CaptureArchiveLogCodec.DEFLATE) message + ZSTD_UNAVAILABLE_NOTE else message
    }

    /**
     * Compact: replaces the staged video with the one that ships ([chooseCompactVideo]). Then writes the notes, so their video
     * frames point at the entry that ships. AV1 keeps the frame timestamps, so no time or position changes.
     */
    private fun finishStaging(
        request: StreamArchiveRequest,
        inputs: StreamExportInputs,
        staged: StagedStream,
        work: File,
        onStatus: ((String) -> Unit)?,
    ): StagedStream {
        var result = staged
        if (request.format == CaptureExportFormat.COMPACT) {
            val original = staged.video
            val choice = chooseCompactVideo(
                request.compactTranscoder, original?.let { resolveSafe(work, it.path) }, work, COMPACT_STREAM_VIDEO_ENTRY, onStatus, request.live,
            )
            checkNotInterrupted()
            val shipped = when {
                choice.file == null || choice.entryName == null -> null
                choice.shipsOriginalVideo -> original
                else -> asset(choice.entryName, choice.file)
            }
            result = result.copy(video = shipped, compactOutcome = choice.outcome)
        }
        return result.copy(notes = writeNotes(request.notes, inputs, result.video?.path, result.noteWindow, result.noteOffsetMs, work))
    }

    private fun publish(temp: File, destination: File) {
        try {
            moveWithoutReplacing(temp.toPath(), destination.toPath())
        } catch (_: FileAlreadyExistsException) {
            throw IllegalArgumentException("Capture destination already exists: $destination")
        }
    }

    /** The whole recording, its timing and its video copied verbatim. */
    private fun stageWhole(request: StreamArchiveRequest, inputs: StreamExportInputs, work: File, onStatus: ((String) -> Unit)?): StagedStream {
        onStatus?.invoke("Copying the recording…")
        val log = copyAsset(request.recording, work, "$STREAM_LOG_ENTRY_STEM.${logExtension(request.recording)}")
        val profile = writeProfile(request.profile, work)
        val timing = inputs.timing?.let { copyAsset(it, work, STREAM_TIMING_ENTRY) }
        val videoSource = inputs.video?.takeIf { request.includeVideo }
        val videoEntry = videoSource?.let { "$STREAM_VIDEO_ENTRY_STEM.${videoExtension(it)}" }
        val video = videoSource?.let { source ->
            onStatus?.invoke("Copying the video…")
            copyAsset(source, work, requireNotNull(videoEntry))
        }
        return StagedStream(
            log = log, profile = profile, timing = timing, video = video, notes = null, recordCount = request.index.size,
            coverage = StreamCoverage.of(request.index), videoStartEpochMs = request.manifest.videoStartEpochMs.takeIf { video != null },
            videoDurationMs = null, notices = emptyList(), noteWindow = if (video == null) null else 0L..Long.MAX_VALUE, noteOffsetMs = 0L,
        )
    }

    /** Only the selected [records]: their bytes, their renumbered timing, and the video clip that covers them. */
    private fun stageCut(
        request: StreamArchiveRequest,
        inputs: StreamExportInputs,
        records: IntRange,
        span: StreamCutSpan,
        receipts: ScriptLogReceiptTiming?,
        work: File,
        onStatus: ((String) -> Unit)?,
    ): StagedStream {
        val manifest = request.manifest
        onStatus?.invoke("Copying the selected records…")
        val logEntry = "$STREAM_LOG_ENTRY_STEM.${logExtension(request.recording)}"
        val logTarget = resolveSafe(work, logEntry)
        copyCutLog(request.recording, request.index, records, logTarget)
        val log = asset(logEntry, logTarget)
        val profile = writeProfile(request.profile, work)
        val timing = if (inputs.timing == null) null else writeCutTiming(request, records, receipts, work)
        val videoEntry = inputs.video?.takeIf { request.includeVideo }?.let { "$STREAM_VIDEO_ENTRY_STEM.${videoExtension(it)}" }
        var videoCut = StreamVideoCut(null, null)
        val videoSource = inputs.video
        val videoStart = manifest.videoStartEpochMs
        if (videoEntry != null && videoSource != null && videoStart != null) {
            onStatus?.invoke("Cutting the video…")
            videoCut = cutVideo(request.videoExporter, videoSource, resolveSafe(work, videoEntry), videoStart, span, request.videoLive)
        }
        val clip = videoCut.clip
        val video = if (clip != null && videoEntry != null) asset(videoEntry, resolveSafe(work, videoEntry)) else null
        return StagedStream(
            log = log, profile = profile, timing = timing, video = video, notes = null, recordCount = records.count(),
            coverage = StreamCoverage(span.startEpochMs, span.endEpochMs),
            videoStartEpochMs = if (clip != null && videoStart != null) videoStart + clip.actualStartMs else null,
            videoDurationMs = clip?.durationMs, notices = listOfNotNull(videoCut.note),
            noteWindow = clip?.let { it.actualStartMs..it.coveredEndMs }, noteOffsetMs = clip?.actualStartMs ?: 0L,
        )
    }

    private fun writeCutTiming(
        request: StreamArchiveRequest,
        records: IntRange,
        source: ScriptLogReceiptTiming?,
        work: File,
    ): CaptureArchiveAsset? {
        val target = resolveSafe(work, STREAM_TIMING_ENTRY)
        val written = writeCutLineTiming(request.index, records, request.index.headerLines, source, target)
        return if (written) asset(STREAM_TIMING_ENTRY, target) else null
    }

    private fun describe(request: StreamArchiveRequest, staged: StagedStream): CaptureArchiveDescriptor {
        val markers = if (staged.notes == null) emptyList() else archiveMarkersFor(request.markers, request.records)
        val manifest = request.manifest
        val coverage = staged.coverage
        val videoStartMs = staged.videoStartEpochMs?.let { it - manifest.startedEpochMs }
        val wholeVideo = request.records == null && staged.video != null
        val captureEnd = if (wholeVideo) maxOf(manifest.endedEpochMs ?: request.recording.lastModified(), manifest.startedEpochMs) else null
        val firstOutput = if (wholeVideo) manifest.firstLogOutputEpochMs else request.records
            ?.takeIf { staged.video != null && (request.index.dltClockOffsetMs ?: 0L) != 0L }
            ?.let { request.index.record(it.first).receivedEpochMs }
        return CaptureArchiveDescriptor(
            formatVersion = CAPTURE_STREAM_ARCHIVE_VERSION,
            app = "Indagium ${BuildInfo.APP_VERSION}",
            sessionId = request.recording.nameWithoutExtension.ifBlank { "stream-capture" },
            device = CaptureArchiveDevice(serial = manifest.endpoint ?: manifest.title, state = STREAM_DEVICE_STATE, model = manifest.title, emulator = false),
            sessionStartedEpochMs = manifest.startedEpochMs,
            exportedEpochMs = nowEpochMs(),
            range = request.range,
            manualOffsetMs = 0L,
            interruptions = emptyList(),
            log = staged.log,
            logStartMs = coverage.startOffsetMs(manifest.startedEpochMs),
            logEndMs = coverage.endOffsetMs(manifest.startedEpochMs),
            mapping = null,
            video = staged.video,
            videoStartMs = videoStartMs,
            videoEndMs = videoStartMs?.let { start -> staged.videoDurationMs?.let { start + it } },
            screenshots = emptyList(),
            notes = staged.notes,
            markers = markers,
            kind = CaptureArchiveKind.STREAM,
            logProfile = staged.profile,
            lineTiming = staged.timing,
            streamSource = CaptureArchiveStreamSource(manifest.kind, manifest.title, manifest.endpoint),
            videoStartEpochMs = staged.videoStartEpochMs,
            recordCount = staged.recordCount,
            logStartEpochMs = coverage.startEpochMs,
            logEndEpochMs = coverage.endEpochMs,
            streamCaptureEndedEpochMs = captureEnd,
            firstLogOutputEpochMs = firstOutput,
        )
    }

    private fun copyAsset(source: File, work: File, entry: String): CaptureArchiveAsset {
        checkNotInterrupted()
        val target = resolveSafe(work, entry)
        target.parentFile?.mkdirs()
        source.inputStream().use { input -> target.outputStream().buffered().use { output -> copyInterruptibly(input, output) } }
        return asset(entry, target)
    }

    /**
     * `profile.json`: the profile the save was planned with ([StreamArchiveRequest.profile], the tab's pinned one after a reparse), so
     * the archive reopens into the same rows its records, selection and markers were mapped from.
     */
    private fun writeProfile(profile: LogFormatProfile, work: File): CaptureArchiveAsset {
        val bytes = logFormatProfileJson(profile).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_PROFILE_BYTES) { "The log format profile is too large to save" }
        val target = File(work, STREAM_PROFILE_ENTRY)
        target.writeBytes(bytes)
        return asset(STREAM_PROFILE_ENTRY, target)
    }

    /**
     * `notes.ann`, with every frame of the recording's own video pointed at [videoEntry] (positions moved by [startOffsetMs], the
     * clip's start) when it lies inside [window], and detached otherwise; no asset for empty notes.
     */
    private fun writeNotes(
        notes: Annotations?,
        inputs: StreamExportInputs,
        videoEntry: String?,
        window: LongRange?,
        startOffsetMs: Long,
        work: File,
    ): CaptureArchiveAsset? {
        if (notes == null || notes.isEmpty()) return null
        val rewritten = rewriteVideoFramesToArchiveEntry(notes, inputs.videoSources, window, startOffsetMs, videoEntry)
        val target = File(work, STREAM_NOTES_ENTRY)
        target.writeText(rewritten.annotationsToken(), Charsets.UTF_8)
        return asset(STREAM_NOTES_ENTRY, target)
    }

    /** Whole saves check before indexing. Export checks again for the actual payload, including the header of a cut. */
    internal fun requireLogWithinLimit(logBytes: Long) {
        if (logBytes > logLimitBytes) {
            throw IOException(
                "This recording is ${megabytes(logBytes)} MB, more than the ${megabytes(logLimitBytes)} MB a saved capture can hold, " +
                    "so it could not be opened again. Select a shorter range and save that.",
            )
        }
    }

    /** Every staged asset must fit the reader's own limit for it, or the saved file could not be reopened. */
    private fun requireAssetsWithinLimits(descriptor: CaptureArchiveDescriptor) {
        for (asset in descriptor.assets()) {
            if (asset.sizeBytes > assetLimitOf(descriptor, asset)) {
                throw IOException(
                    "${asset.path} is ${megabytes(asset.sizeBytes)} MB, more than a saved capture can hold. Select a shorter range and save that.",
                )
            }
        }
    }

    private fun megabytes(bytes: Long): Long = bytes / BYTES_PER_MEGABYTE

    /**
     * Whether the archive may get the video, so its size counts toward the free space it needs: wanted, and for a cut ([span]) one the
     * cut takes (see stageCut and cutVideo): never a live MP4 left for after Stop ([cutLeavesVideoForStop]), nor a video with no start,
     * one that starts after the selection ends, or a finished one that ended before it starts (its container's duration, with
     * [VIDEO_END_MARGIN_MS] to spare; one whose duration is unknown counts).
     */
    private fun videoTakesRoom(
        request: StreamArchiveRequest,
        inputs: StreamExportInputs,
        span: StreamCutSpan?,
        probeEnd: (CaptureVideoEndProbe, File) -> Long?,
    ): Boolean {
        val video = inputs.video ?: return false
        if (!request.includeVideo) return false
        if (request.records == null || span == null) return true
        val videoStart = request.manifest.videoStartEpochMs ?: return false
        if (span.endEpochMs < videoStart || cutLeavesVideoForStop(video, request.videoLive)) return false
        return request.videoLive || !endedBefore(request, video, videoStart, span.startEpochMs, probeEnd)
    }

    /** Whether the finished [video] ended with [VIDEO_END_MARGIN_MS] to spare before [epochMs]. */
    private fun endedBefore(
        request: StreamArchiveRequest,
        video: File,
        videoStart: Long,
        epochMs: Long,
        probeEnd: (CaptureVideoEndProbe, File) -> Long?,
    ): Boolean {
        val endMs = (request.videoExporter as? CaptureVideoEndProbe)?.let { probe -> runCatching { probeEnd(probe, video) }.getOrNull() }
        return endMs != null && endMs < epochMs - videoStart - VIDEO_END_MARGIN_MS
    }

    /** Compact transcodes the video into a second file before the original is dropped, so it needs the video's size once more. */
    private fun transcodeBytes(request: StreamArchiveRequest, inputs: StreamExportInputs, videoStaged: Boolean): Long =
        if (request.format == CaptureExportFormat.COMPACT && videoStaged) inputs.video?.length() ?: 0L else 0L

    /** Whether [parent] has the free space a save of [logBytes] of log, with the video or without it ([videoStaged]), needs. */
    private fun hasRoom(parent: File, request: StreamArchiveRequest, inputs: StreamExportInputs, logBytes: Long, videoStaged: Boolean): Boolean =
        parent.usableSpace >= requiredFreeSpace(inputs.payloadBytes(logBytes, videoStaged), transcodeBytes(request, inputs, videoStaged))

    private companion object {
        // How far past a finished video's duration a selection must start before the space check leaves the video out.
        const val VIDEO_END_MARGIN_MS = 1_000L
    }

    private fun requiredFreeSpace(payloadBytes: Long, extraBytes: Long): Long {
        val limit = (Long.MAX_VALUE - EXPORT_RESERVE_BYTES - extraBytes) / 2
        return if (payloadBytes > limit) Long.MAX_VALUE else 2 * payloadBytes + extraBytes + EXPORT_RESERVE_BYTES
    }

    private fun requireFreeSpace(parent: File, payloadBytes: Long, extraBytes: Long) {
        val required = requiredFreeSpace(payloadBytes, extraBytes)
        val usable = parent.usableSpace
        if (usable < required) throw IOException("Not enough free space to save the recording (need $required bytes, have $usable bytes)")
    }
}

/** Everything the descriptor needs to know about what was staged. */
private data class StagedStream(
    val log: CaptureArchiveAsset,
    val profile: CaptureArchiveAsset,
    val timing: CaptureArchiveAsset?,
    val video: CaptureArchiveAsset?,
    val notes: CaptureArchiveAsset?,
    val recordCount: Int,
    val coverage: StreamCoverage,
    /** Host epoch ms of the archived video's first frame. */
    val videoStartEpochMs: Long?,
    /** The clip's length when it was cut; null for the whole video, whose end the descriptor does not state. */
    val videoDurationMs: Long?,
    /** Appended to the result message: why the archive has no video. */
    val notices: List<String>,
    /** The part of the video's own timeline the notes' frames may point at; null when the archive has no video. */
    val noteWindow: LongRange?,
    /** Subtracted from a frame's position: where the clip starts in the video's own timeline. */
    val noteOffsetMs: Long,
    /** Compact only: what became of the video ([CompactVideoOutcome.NO_VIDEO] without one); null for a ZIP. */
    val compactOutcome: CompactVideoOutcome? = null,
)

private fun Annotations.isEmpty(): Boolean =
    blocks.isEmpty() && prefix.isBlank() && suffix.isBlank() && issueDescription.isBlank()

/** The recording's own extension when it is 1 to 8 letters or digits, else `log`. */
private fun logExtension(recording: File): String = recording.extension.takeIf { LOG_EXTENSION.matches(it) } ?: DEFAULT_LOG_EXTENSION

/** `mkv` or `mp4`, taken from the video file's name; `mkv` for anything else. */
private fun videoExtension(video: File): String = video.extension.lowercase().takeIf { it in VIDEO_EXTENSIONS } ?: DEFAULT_VIDEO_EXTENSION

/**
 * The files a recording's manifest names beside it, resolved once and only when they are usable; [receipts] is [timing] read, the one
 * read of it an export makes.
 */
private class StreamExportInputs(
    val timing: File?,
    val receipts: ScriptLogReceiptTiming?,
    val video: File?,
    val videoSources: Set<VideoSource>,
) {
    /** An upper bound of what the archive holds: [logBytes] of log, the timing, and the whole video unless it is left out. */
    fun payloadBytes(logBytes: Long, includeVideo: Boolean): Long =
        listOfNotNull(timing, video.takeIf { includeVideo }).fold(logBytes) { total, file ->
            if (Long.MAX_VALUE - total < file.length()) Long.MAX_VALUE else total + file.length()
        }

    companion object {
        /**
         * [live]: the recording is still written, so its receipt file may end in a half-written event. [index] was planned with its own
         * read of the receipts ([StreamRecordIndex.timingPlanned]): that read is used as it was, even one that found none, so the planned
         * records and the copied lines carry the same times.
         */
        fun of(recording: File, manifest: StreamCaptureManifest, live: Boolean, index: StreamRecordIndex? = null): StreamExportInputs {
            val namedTiming = siblingNamed(recording, manifest.lineTimingFileName)?.takeIf { it.isFile }
            val receipts = namedTiming?.let {
                if (index?.timingPlanned == true) index.timing else ScriptLogReceiptTiming.read(it, allowPartialTail = live)
            }
            val timing = namedTiming?.takeIf { receipts != null }
            val namedVideo = siblingNamed(recording, manifest.videoFileName)
            // A video without its host start time cannot be linked to the rows on open, so it is not worth shipping.
            val video = namedVideo?.takeIf { it.isFile && it.length() > 0 && manifest.videoStartEpochMs != null }
            return StreamExportInputs(timing, receipts, video, namedVideo?.let { setOf(VideoSource.LocalFile(it.absolutePath)) }.orEmpty())
        }

        /** A file beside [recording] named [name]; null for a missing name or one that points anywhere but that folder. */
        private fun siblingNamed(recording: File, name: String?): File? =
            name?.takeIf { it.isNotBlank() && File(it).name == it }?.let { File(recording.absoluteFile.parentFile, it) }
    }
}

/** Host receive time of the first and last record of the saved recording; null without records. */
private class StreamCoverage(val startEpochMs: Long?, val endEpochMs: Long?) {
    fun startOffsetMs(sessionStartEpochMs: Long): Long = offsetMs(startEpochMs, sessionStartEpochMs)

    fun endOffsetMs(sessionStartEpochMs: Long): Long = maxOf(startOffsetMs(sessionStartEpochMs), offsetMs(endEpochMs, sessionStartEpochMs))

    private fun offsetMs(epochMs: Long?, sessionStartEpochMs: Long): Long = epochMs?.let { (it - sessionStartEpochMs).coerceAtLeast(0L) } ?: 0L

    companion object {
        fun of(index: StreamRecordIndex): StreamCoverage {
            if (index.size == 0) return StreamCoverage(null, null)
            if (index.ascending) return StreamCoverage(index.record(0).receivedEpochMs, index.record(index.size - 1).receivedEpochMs)
            // An index whose times are out of order (script DLT storage headers) still needs end >= start.
            var first = Long.MAX_VALUE
            var last = Long.MIN_VALUE
            for (position in 0 until index.size) {
                val time = index.record(position).receivedEpochMs
                if (time < first) first = time
                if (time > last) last = time
            }
            return StreamCoverage(first, last)
        }
    }
}

/**
 * Points every video frame of [notes] whose source is one of [sources] at the archive's own video entry: the portable
 * `VideoSource.ArchiveEntry("", entry, …)` that `repointPortableVideoFrames` resolves on open, with the position moved by
 * [startOffsetMs] (the clip's start). A frame outside [window], or any frame when [window] or [videoEntryName] is null (no video
 * was exported), is detached to a plain image with a provenance note, never shipped with a position that points nowhere.
 * Shared by the Logcat exporter (a clip of the session video) and the stream exporter (the whole video, positions unchanged).
 */
internal fun rewriteVideoFramesToArchiveEntry(
    notes: Annotations,
    sources: Set<VideoSource>,
    window: LongRange?,
    startOffsetMs: Long,
    videoEntryName: String?,
): Annotations {
    var changed = false
    val rewrittenBlocks = notes.blocks.map { block ->
        if (block !is AnnBlock.Image) return@map block
        val frame = block.videoFrame ?: return@map block
        if (frame.source !in sources) return@map block
        changed = true
        if (videoEntryName == null || window == null || frame.positionMs !in window) {
            block.copy(
                videoFrame = null,
                provenance = "${frame.sourceLabel} (video not included in this export)",
            )
        } else {
            val rewrittenFrame = frame.copy(
                source = VideoSource.ArchiveEntry(archivePath = "", entryPath = videoEntryName, displayName = videoEntryName),
                sourceLabel = "$CAPTURE_DESCRIPTOR_NAME/$videoEntryName",
                positionMs = frame.positionMs - startOffsetMs,
            )
            block.copy(videoFrame = rewrittenFrame, provenance = rewrittenFrame.provenanceLabel)
        }
    }
    return if (changed) notes.copy(blocks = rewrittenBlocks) else notes
}
