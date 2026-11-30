package com.indagium.capture

import com.indagium.generated.BuildInfo
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.LogFormatProfile
import com.indagium.model.VideoSource
import com.indagium.ui.annotationsToken
import com.indagium.utils.moveWithoutReplacing
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.UUID

/*
 * Saving a DLT or script recording as a v6 "stream" capture archive (see CaptureArchiveStream.kt for the format). This phase
 * saves the whole recording as a ZIP: the recording, its `.line-timing` file and its video are copied verbatim, so there is no
 * cut, no line renumbering and no remux. The record index only supplies the coverage fields of the descriptor.
 */

private const val STREAM_LOG_ENTRY_STEM = "logs/capture"
private const val STREAM_PROFILE_ENTRY = "profile.json"
private const val STREAM_TIMING_ENTRY = "timing/lines.bin"
private const val STREAM_VIDEO_ENTRY_STEM = "video/screen"
private const val STREAM_NOTES_ENTRY = "notes.ann"
private const val DEFAULT_LOG_EXTENSION = "log"
private const val DEFAULT_VIDEO_EXTENSION = "mkv"
private const val MAX_LOG_EXTENSION_LENGTH = 8
private const val STREAM_DEVICE_STATE = "stream"
private const val STAGING_PREFIX = ".stream-export-"
private const val ARCHIVE_TEMP_NAME = "archive.zip.tmp"
private const val EXPORT_RESERVE_BYTES = 64L * 1024L * 1024L
private val VIDEO_EXTENSIONS = setOf("mkv", "mp4")
private val LOG_EXTENSION = Regex("[A-Za-z0-9]{1,$MAX_LOG_EXTENSION_LENGTH}")

/** What to save. [index] is built by the caller over [recording]; only its record count and coverage are read here. */
data class StreamArchiveRequest(
    val recording: File,
    val manifest: StreamCaptureManifest,
    /** The profile the recording was captured with; cuts (a later phase) use it, an "All" save writes the manifest's own JSON. */
    val profile: LogFormatProfile,
    val index: StreamRecordIndex,
    val destination: File,
    /** Already prepared for saving by the caller. */
    val notes: Annotations? = null,
    val format: CaptureExportFormat = CaptureExportFormat.ZIP,
    val range: CaptureRange = CaptureRange.ALL,
)

/** Writes a stream recording to a v6 archive. Blocking and interruptible: run it on an IO thread. */
class StreamCaptureArchiveExporter(private val nowEpochMs: () -> Long = System::currentTimeMillis) {
    /**
     * Saves the whole recording as a ZIP at [StreamArchiveRequest.destination], which must not exist. The archive is built in a
     * hidden staging folder beside the destination and moved into place only when complete, so a failure or an interrupt leaves
     * neither the destination nor temporary files behind.
     */
    fun export(request: StreamArchiveRequest, onStatus: ((String) -> Unit)? = null): CaptureExportResult {
        require(request.range == CaptureRange.ALL && request.format == CaptureExportFormat.ZIP) {
            "Only Save ZIP of the whole recording is available; ranges and Compact come in a later phase"
        }
        val destination = request.destination.absoluteFile
        require(!destination.exists()) { "Capture destination already exists: $destination" }
        require(request.recording.isFile) { "The recording is no longer on disk: ${request.recording.name}" }
        val inputs = StreamExportInputs.of(request.recording, request.manifest)
        val parent = destination.parentFile ?: throw IOException("The capture destination has no folder: $destination")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("Could not create the folder $parent")
        requireFreeSpace(parent, inputs.payloadBytes(request.recording))
        val staging = File(parent, "$STAGING_PREFIX${UUID.randomUUID()}")
        Files.createDirectory(staging.toPath())
        try {
            val work = File(staging, "work").also { it.mkdirs() }
            val descriptor = stage(request, inputs, work, onStatus)
            File(work, CAPTURE_DESCRIPTOR_NAME).writeText(descriptor.toJson(), Charsets.UTF_8)
            writeCapturedWithIndagiumBlurb(work)
            onStatus?.invoke("Writing ZIP…")
            val temp = File(staging, ARCHIVE_TEMP_NAME)
            CaptureArchiveZipWriter.write(work, temp, descriptor)
            checkNotInterrupted()
            publish(temp, destination)
            return CaptureExportResult(
                file = destination, logCoveredEndMs = descriptor.logEndMs, videoCoveredEndMs = null, videoActualStartMs = null,
                message = "Saved ${destination.name}",
            )
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun publish(temp: File, destination: File) {
        try {
            moveWithoutReplacing(temp.toPath(), destination.toPath())
        } catch (_: FileAlreadyExistsException) {
            throw IllegalArgumentException("Capture destination already exists: $destination")
        }
    }

    /** Copies every asset into [work] and describes them; the descriptor itself is written by the caller. */
    private fun stage(request: StreamArchiveRequest, inputs: StreamExportInputs, work: File, onStatus: ((String) -> Unit)?): CaptureArchiveDescriptor {
        val manifest = request.manifest
        onStatus?.invoke("Copying the recording…")
        val log = copyAsset(request.recording, work, "$STREAM_LOG_ENTRY_STEM.${logExtension(request.recording)}")
        val profile = writeProfile(manifest, work)
        val timing = inputs.timing?.let { copyAsset(it, work, STREAM_TIMING_ENTRY) }
        val videoEntry = inputs.video?.let { "$STREAM_VIDEO_ENTRY_STEM.${videoExtension(it)}" }
        val video = inputs.video?.let { source ->
            onStatus?.invoke("Copying the video…")
            copyAsset(source, work, requireNotNull(videoEntry))
        }
        val notes = writeNotes(request.notes, inputs, videoEntry, work)
        val coverage = StreamCoverage.of(request.index)
        val videoStartEpochMs = manifest.videoStartEpochMs.takeIf { video != null }
        return CaptureArchiveDescriptor(
            formatVersion = CAPTURE_STREAM_ARCHIVE_VERSION,
            app = "Indagium ${BuildInfo.APP_VERSION}",
            sessionId = request.recording.nameWithoutExtension.ifBlank { "stream-capture" },
            device = CaptureArchiveDevice(serial = manifest.endpoint ?: manifest.title, state = STREAM_DEVICE_STATE, model = manifest.title, emulator = false),
            sessionStartedEpochMs = manifest.startedEpochMs,
            exportedEpochMs = nowEpochMs(),
            range = CaptureRange.ALL,
            manualOffsetMs = 0L,
            interruptions = emptyList(),
            log = log,
            logStartMs = coverage.startOffsetMs(manifest.startedEpochMs),
            logEndMs = coverage.endOffsetMs(manifest.startedEpochMs),
            mapping = null,
            video = video,
            videoStartMs = videoStartEpochMs?.let { it - manifest.startedEpochMs },
            videoEndMs = null,
            screenshots = emptyList(),
            notes = notes,
            markers = emptyList(),
            kind = CaptureArchiveKind.STREAM,
            logProfile = profile,
            lineTiming = timing,
            streamSource = CaptureArchiveStreamSource(manifest.kind, manifest.title, manifest.endpoint),
            videoStartEpochMs = videoStartEpochMs,
            recordCount = request.index.size,
            logStartEpochMs = coverage.startEpochMs,
            logEndEpochMs = coverage.endEpochMs,
        )
    }

    private fun copyAsset(source: File, work: File, entry: String): CaptureArchiveAsset {
        checkNotInterrupted()
        val target = resolveSafe(work, entry)
        target.parentFile?.mkdirs()
        source.inputStream().use { input -> target.outputStream().buffered().use { output -> copyInterruptibly(input, output) } }
        return asset(entry, target)
    }

    private fun writeProfile(manifest: StreamCaptureManifest, work: File): CaptureArchiveAsset {
        val bytes = manifest.profileJson.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_PROFILE_BYTES) { "The log format profile is too large to save" }
        val target = File(work, STREAM_PROFILE_ENTRY)
        target.writeBytes(bytes)
        return asset(STREAM_PROFILE_ENTRY, target)
    }

    private fun writeNotes(notes: Annotations?, inputs: StreamExportInputs, videoEntry: String?, work: File): CaptureArchiveAsset? {
        if (notes == null || notes.isEmpty()) return null
        val rewritten = rewriteVideoFramesToArchiveEntry(
            notes, inputs.videoSources, if (videoEntry == null) null else 0L..Long.MAX_VALUE, 0L, videoEntry,
        )
        val target = File(work, STREAM_NOTES_ENTRY)
        target.writeText(rewritten.annotationsToken(), Charsets.UTF_8)
        return asset(STREAM_NOTES_ENTRY, target)
    }

    private fun requireFreeSpace(parent: File, payloadBytes: Long) {
        val required = if (payloadBytes > (Long.MAX_VALUE - EXPORT_RESERVE_BYTES) / 2) Long.MAX_VALUE else 2 * payloadBytes + EXPORT_RESERVE_BYTES
        val usable = parent.usableSpace
        if (usable < required) throw IOException("Not enough free space to save the recording (need $required bytes, have $usable bytes)")
    }
}

private fun Annotations.isEmpty(): Boolean =
    blocks.isEmpty() && prefix.isBlank() && suffix.isBlank() && issueDescription.isBlank()

/** The recording's own extension when it is 1 to 8 letters or digits, else `log`. */
private fun logExtension(recording: File): String = recording.extension.takeIf { LOG_EXTENSION.matches(it) } ?: DEFAULT_LOG_EXTENSION

/** `mkv` or `mp4`, taken from the video file's name; `mkv` for anything else. */
private fun videoExtension(video: File): String = video.extension.lowercase().takeIf { it in VIDEO_EXTENSIONS } ?: DEFAULT_VIDEO_EXTENSION

/** The files a recording's manifest names beside it, resolved once and only when they are usable. */
private class StreamExportInputs(val timing: File?, val video: File?, val videoSources: Set<VideoSource>) {
    fun payloadBytes(recording: File): Long =
        listOfNotNull(recording, timing, video).fold(0L) { total, file ->
            if (Long.MAX_VALUE - total < file.length()) Long.MAX_VALUE else total + file.length()
        }

    companion object {
        fun of(recording: File, manifest: StreamCaptureManifest): StreamExportInputs {
            val timing = siblingNamed(recording, manifest.lineTimingFileName)?.takeIf { it.isFile && ScriptLogReceiptTiming.read(it) != null }
            val namedVideo = siblingNamed(recording, manifest.videoFileName)
            // A video without its host start time cannot be linked to the rows on open, so it is not worth shipping.
            val video = namedVideo?.takeIf { it.isFile && it.length() > 0 && manifest.videoStartEpochMs != null }
            return StreamExportInputs(timing, video, namedVideo?.let { setOf(VideoSource.LocalFile(it.absolutePath)) }.orEmpty())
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
