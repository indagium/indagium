package com.indagium.capture

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/*
 * The video a Compact (.ind) export ships, shared by the Logcat exporter (CaptureArchive.kt) and the stream exporter
 * (StreamCaptureArchive.kt): AV1 when it is smaller, an existing AV1 stream copied, otherwise the staged original.
 */

/** The archive entry a Logcat Compact export gives its AV1 video. */
internal const val COMPACT_VIDEO_ENTRY_NAME = "screen.mkv"

internal enum class CompactVideoOutcome {
    NO_VIDEO,
    PASSTHROUGH_AV1,
    ENCODED_AV1,
    KEPT_ORIGINAL_NOT_SMALLER,
    KEPT_ORIGINAL_ENCODER_UNAVAILABLE,
}

/** The video a Compact export ships: [entryName]/[file] are null only for [CompactVideoOutcome.NO_VIDEO]. */
internal data class CompactVideoChoice(val entryName: String?, val file: File?, val outcome: CompactVideoOutcome) {
    val shipsOriginalVideo: Boolean
        get() = outcome == CompactVideoOutcome.KEPT_ORIGINAL_NOT_SMALLER ||
            outcome == CompactVideoOutcome.KEPT_ORIGINAL_ENCODER_UNAVAILABLE
}

/**
 * Picks the video that ships in a Compact archive. [stagedVideo] is the original, already staged inside [work]; an AV1 result is
 * written to [compactEntryName] (an entry path inside [work]) and an original that is replaced is deleted. Errors from
 * [CaptureCompactVideoTranscoder.transcode] and cancellation still fail the export; only an unavailable encoder or a result that
 * is not smaller keeps the already-staged original instead. A [liveSource] (the capture is still recording) uses the reduced
 * encoder, so the encode does not take the cores the recording itself needs.
 */
internal fun chooseCompactVideo(
    transcoder: CaptureCompactVideoTranscoder,
    stagedVideo: File?,
    work: File,
    compactEntryName: String,
    onStatus: ((String) -> Unit)?,
    liveSource: Boolean = false,
): CompactVideoChoice {
    if (stagedVideo == null) return CompactVideoChoice(null, null, CompactVideoOutcome.NO_VIDEO)
    val compactVideo = resolveSafe(work, compactEntryName)
    compactVideo.parentFile?.mkdirs()
    val compactStaging = File(compactVideo.parentFile, ".compact-${compactVideo.name}")
    val encoder = if (liveSource) transcoder.forLiveCapture() else transcoder
    val passthrough = encoder.isAlreadyAv1(stagedVideo)
    if (passthrough) {
        runCatching { onStatus?.invoke("Copying existing AV1 video…") }
        encoder.copyAlreadyAv1(stagedVideo, compactStaging)
    } else {
        try {
            encoder.ensureAvailable()
        } catch (_: IOException) {
            return CompactVideoChoice(entryNameOf(work, stagedVideo), stagedVideo, CompactVideoOutcome.KEPT_ORIGINAL_ENCODER_UNAVAILABLE)
        }
        runCatching { onStatus?.invoke(COMPACT_ENCODING_STATUS) }
        val reporter = CompactEncodingStatusReporter(onStatus)
        encoder.transcode(stagedVideo, compactStaging, reporter::onProgress)
    }
    require(compactStaging.isFile && compactStaging.length() > 0L) { "Compact AV1 encoder produced no video" }
    if (!passthrough && compactStaging.length() >= stagedVideo.length()) {
        compactStaging.delete()
        return CompactVideoChoice(entryNameOf(work, stagedVideo), stagedVideo, CompactVideoOutcome.KEPT_ORIGINAL_NOT_SMALLER)
    }
    if (stagedVideo.canonicalFile != compactVideo.canonicalFile) stagedVideo.delete()
    Files.move(compactStaging.toPath(), compactVideo.toPath(), StandardCopyOption.REPLACE_EXISTING)
    val outcome = if (passthrough) CompactVideoOutcome.PASSTHROUGH_AV1 else CompactVideoOutcome.ENCODED_AV1
    return CompactVideoChoice(compactEntryName, compactVideo, outcome)
}

/** The entry path of [file] inside [work], with `/` separators (just its name for a file directly in [work]). */
private fun entryNameOf(work: File, file: File): String =
    work.toPath().toAbsolutePath().normalize().relativize(file.toPath().toAbsolutePath().normalize()).joinToString("/")

internal fun compactMessage(outcome: CompactVideoOutcome, videoUnavailableForRange: Boolean): String = when (outcome) {
    CompactVideoOutcome.PASSTHROUGH_AV1 -> "Compact capture saved; existing AV1 video was copied without conversion"
    CompactVideoOutcome.ENCODED_AV1 -> "Compact capture exported with AV1 video (lossy; audio copied)"
    CompactVideoOutcome.KEPT_ORIGINAL_NOT_SMALLER ->
        "Compact capture exported; AV1 would not make this video smaller, so the original video was kept"
    CompactVideoOutcome.KEPT_ORIGINAL_ENCODER_UNAVAILABLE ->
        "Compact capture exported; the AV1 encoder is unavailable in this build, so the original video was kept"
    CompactVideoOutcome.NO_VIDEO ->
        if (videoUnavailableForRange) "Compact capture exported; video has no usable coverage for this range"
        else "Compact capture exported without video"
}
