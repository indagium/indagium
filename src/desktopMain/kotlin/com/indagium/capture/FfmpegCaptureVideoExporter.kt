package com.indagium.capture

import com.indagium.video.awaitFfmpegNatives
import com.indagium.video.configureCaptureMkvOpusDecoder
import com.indagium.video.guardedFrameGrabber
import com.indagium.video.seekToTimestampUs
import com.indagium.video.withGuardedFormatInput
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVIOContext
import org.bytedeco.ffmpeg.avformat.AVStream
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.global.avcodec.AV_PKT_FLAG_KEY
import org.bytedeco.ffmpeg.global.avcodec.av_packet_free
import org.bytedeco.ffmpeg.global.avcodec.av_packet_rescale_ts
import org.bytedeco.ffmpeg.global.avcodec.av_packet_unref
import org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder_by_name
import org.bytedeco.ffmpeg.global.avcodec.avcodec_parameters_copy
import org.bytedeco.ffmpeg.global.avformat.AVFMT_NOFILE
import org.bytedeco.ffmpeg.global.avformat.AVIO_FLAG_WRITE
import org.bytedeco.ffmpeg.global.avformat.av_interleaved_write_frame
import org.bytedeco.ffmpeg.global.avformat.av_read_frame
import org.bytedeco.ffmpeg.global.avformat.av_write_trailer
import org.bytedeco.ffmpeg.global.avformat.avformat_alloc_output_context2
import org.bytedeco.ffmpeg.global.avformat.avformat_find_stream_info
import org.bytedeco.ffmpeg.global.avformat.avformat_free_context
import org.bytedeco.ffmpeg.global.avformat.avformat_new_stream
import org.bytedeco.ffmpeg.global.avformat.avformat_write_header
import org.bytedeco.ffmpeg.global.avformat.avio_closep
import org.bytedeco.ffmpeg.global.avformat.avio_open
import org.bytedeco.ffmpeg.global.avutil.AVERROR_EOF
import org.bytedeco.ffmpeg.global.avutil.AVERROR_INVALIDDATA
import org.bytedeco.ffmpeg.global.avutil.AVMEDIA_TYPE_AUDIO
import org.bytedeco.ffmpeg.global.avutil.AVMEDIA_TYPE_VIDEO
import org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P
import org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16
import org.bytedeco.ffmpeg.global.avutil.av_dict_copy
import org.bytedeco.ffmpeg.global.avutil.av_dict_free
import org.bytedeco.ffmpeg.global.avutil.av_dict_set
import org.bytedeco.ffmpeg.global.avutil.av_strerror
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import org.bytedeco.javacpp.PointerPointer
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.bytedeco.javacv.Frame
import org.bytedeco.javacv.FrameGrabber
import org.bytedeco.javacv.Java2DFrameConverter
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.math.roundToInt

private const val MICROS_PER_SECOND = 1_000_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val COPY_BUFFER_BYTES = 1024 * 1024

// Packets read past a window's end: more than any encoder's reorder depth (H.264/HEVC allow at most 16 frames).
private const val FRAMES_READ_PAST_WINDOW_END = 32
private const val FFMPEG_ERROR_BUFFER_BYTES = 256L
private val NO_FORMAT_OPTIONS: PointerPointer<*>? = null

/**
 * How far a keyframe-aligned start may precede the requested start before it's worth paying for a
 * decode/re-encode instead. Below this, [remux]'s ordinary keyframe-aligned clip is both cheaper
 * and lossless (no re-encode generation loss), and the extra few hundred ms of leading video is a
 * reasonable trade.
 */
private const val EXACT_START_TOLERANCE_MS = 500L

/** How far after [reencodeFromRequestedStart]'s target keyframe a seek's landed frame may be and
 * still be trusted — see [positionAtOrBeforeKeyframe]. Generous (well above ordinary decoder/
 * timestamp rounding) since landing early is always safe; this only guards against landing late. */
private const val SEEK_VERIFY_TOLERANCE_US = 200_000L

/**
 * H.264 encoders to try, in order, for [reencodeFromRequestedStart]. `libopenh264` is bytedeco's
 * bundled non-GPL software encoder and is expected on every platform this app ships JavaCPP FFmpeg
 * for; `libx264` covers a differently-built FFmpeg (e.g. a GPL build) that omits libopenh264;
 * `h264_videotoolbox` is macOS's hardware encoder, tried last since the other two are portable.
 * [avcodec_find_encoder_by_name] returns a null pointer (never a Kotlin `null`) for a name this
 * FFmpeg build wasn't compiled with, so probing in order and taking the first real hit is enough —
 * no platform-sniffing needed. Verified against the bundled ffmpeg 8.1.2-1.5.14 build this project
 * pins (build.gradle.kts): libopenh264 and h264_videotoolbox are both present, libx264 is not.
 */
private val EXACT_START_ENCODER_CANDIDATES = listOf("libopenh264", "libx264", "h264_videotoolbox")
private const val REENCODE_FALLBACK_FRAME_RATE = 30.0

/**
 * Decoder AND encoder thread count for [reencodeFromRequestedStart]. JavaCV's `FFmpegFrameGrabber`
 * and `FFmpegFrameRecorder` both hard-code `thread_count(0)` (javacv 1.5.14), i.e. FFmpeg's auto =
 * one thread per core, and FFmpeg's frame threading keeps a decoded frame, a packet and per-thread
 * scratch buffers alive per thread. On a 10-core Mac that turned a Save into a transient native
 * peak the allocator then held on to for the rest of the session. This is a background export, not
 * playback, so 2 threads still overlap decode with encode while bounding that peak. JavaCV applies
 * the `"threads"` AVOption dictionary entry inside `avcodec_open2`, after its own `thread_count(0)`,
 * so the option wins.
 */
private const val EXPORT_FFMPEG_THREADS = "2"
private const val REENCODE_FALLBACK_BITRATE = 8_000_000

/**
 * Exports a playable interval from the immutable prefix of a scrcpy Matroska recording that exists
 * when [export] starts. The encoded packets are remuxed; the source is never sought, truncated, or
 * otherwise modified and no codec is required on the machine beyond the bundled JavaCPP FFmpeg.
 */
class FfmpegCaptureVideoExporter(
    // Test-only observability seam: [reencodeFromRequestedStart] reports whether it trusted its
    // keyframe seek or fell back to decoding from the start of the snapshot, and how many frames it
    // had to read before reaching the requested start. Production never sets this; tests use it to
    // prove seeking (not a full linear decode of a long recording) is what positions the decoder —
    // see FfmpegCaptureVideoExporterTest.
    private val reencodeDiagnosticsHook: ((ReencodeDiagnostics) -> Unit)? = null,
) : CaptureVideoExporter, CaptureVideoCoverageProbe, CaptureAvailabilityVideoExporter, CaptureVideoEndProbe {
    override fun export(
        source: File,
        destination: File,
        requestedStartMs: Long,
        requestedEndMs: Long,
    ): CaptureVideoClip = exportFrom(source, destination, requestedStartMs, requestedEndMs, snapshot = true)

    /**
     * [source] is final (a stopped or interrupted session never grows again), so it is scanned and
     * remuxed in place — no [withPrefixSnapshot] copy of what can be a multi-GB file. An
     * interrupted recording may lack its Matroska trailer, but [readPackets] already tolerates a
     * truncated tail (INVALIDDATA exactly at the physical EOF, which for a file that no longer
     * grows is the real length), so the result matches what a snapshot of it would have given.
     */
    override fun exportFinal(
        source: File,
        destination: File,
        requestedStartMs: Long,
        requestedEndMs: Long,
    ): CaptureVideoClip = exportFrom(source, destination, requestedStartMs, requestedEndMs, snapshot = false)

    /** See [CaptureVideoExporter.exportCovering]: the last frame shown in the window counts even when it lasts past its end. */
    override fun exportCovering(
        source: File,
        destination: File,
        requestedStartMs: Long,
        requestedEndMs: Long,
        final: Boolean,
    ): CaptureVideoClip = exportFrom(source, destination, requestedStartMs, requestedEndMs, snapshot = !final, covering = true)

    /**
     * Re-encodes only when an export contains device-unavailable intervals. Real video/audio frames
     * retain their capture timestamps; bounded, generated card frames fill the offline windows.
     * The ordinary no-gap path above stays a packet-copy remux.
     */
    override fun exportWithAvailability(
        source: File?,
        destination: File,
        timelineStartElapsedMs: Long,
        timelineEndElapsedMs: Long,
        sourceElapsedOriginMs: Long,
        availabilityIntervals: List<CaptureAvailabilityInterval>,
        sourceIsFinal: Boolean,
    ): CaptureVideoClip {
        require(timelineStartElapsedMs >= 0L) { "Availability export start must be non-negative" }
        require(timelineEndElapsedMs > timelineStartElapsedMs) { "Availability export end must be after its start" }
        require(source?.canonicalFile != destination.canonicalFile) {
            "Video destination must differ from its capture source"
        }
        val gaps = availabilityIntervals.mapNotNull { interval ->
            val start = maxOf(interval.startElapsedMs, timelineStartElapsedMs)
            val end = minOf(interval.endElapsedMs ?: timelineEndElapsedMs, timelineEndElapsedMs)
            if (end <= start) null else RenderedUnavailableInterval(interval, start, end)
        }.sortedBy { it.startElapsedMs }
        require(gaps.isNotEmpty()) { "Availability export requires an offline interval in the selected range" }
        require(gaps.zipWithNext().all { (left, right) -> left.endElapsedMs <= right.startElapsedMs }) {
            "Capture availability intervals overlap"
        }
        awaitFfmpegNatives()

        val parent = destination.absoluteFile.parentFile
            ?: throw IOException("Video destination has no parent: ${destination.absolutePath}")
        parent.mkdirs()
        val mp4 = isMp4Destination(destination)
        val staging = Files.createTempFile(parent.toPath(), ".capture-gap-export-", if (mp4) ".mp4" else ".mkv").toFile()
        try {
            val usableSource = source?.takeIf { it.isFile && it.length() > 0L }
            val clip = if (usableSource != null) {
                val render: (File) -> CaptureVideoClip = { input ->
                    renderAvailabilityTimeline(
                        input,
                        staging,
                        timelineStartElapsedMs,
                        timelineEndElapsedMs,
                        sourceElapsedOriginMs,
                        gaps,
                        mp4,
                        usableSource.absolutePath,
                    )
                }
                if (sourceIsFinal) render(usableSource) else withPrefixSnapshot(usableSource, render)
            } else {
                if (!availabilityCoversRange(gaps, timelineStartElapsedMs, timelineEndElapsedMs)) {
                    throw IOException("Capture video is missing outside the recorded device-unavailable intervals")
                }
                renderAvailabilityTimeline(
                    null,
                    staging,
                    timelineStartElapsedMs,
                    timelineEndElapsedMs,
                    sourceElapsedOriginMs,
                    gaps,
                    mp4,
                    null,
                )
            }
            replaceDestination(staging, destination)
            return clip
        } finally {
            staging.delete()
        }
    }

    private fun exportFrom(
        source: File,
        destination: File,
        requestedStartMs: Long,
        requestedEndMs: Long,
        snapshot: Boolean,
        covering: Boolean = false,
    ): CaptureVideoClip {
        require(requestedStartMs >= 0L) { "Video export start must be non-negative" }
        require(requestedEndMs > requestedStartMs) { "Video export end must be after its start" }
        require(source.isFile) { "Capture video does not exist: ${source.absolutePath}" }
        require(source.canonicalFile != destination.canonicalFile) { "Video destination must differ from its capture source" }
        awaitFfmpegNatives()

        // MP4 export (archive v3): the container is chosen by the DESTINATION's own extension —
        // CaptureArchive.kt's export() picks "screen.mp4" or "screen.mkv" per the session's
        // CaptureSettings.videoContainer — rather than a new exporter parameter, so every existing
        // `CaptureVideoExporter { source, destination, start, end -> ... }` test fake (this codebase
        // has dozens) keeps compiling unchanged. See [muxFormatFor]'s own doc for what each format
        // means for the two write paths below.
        val mp4 = isMp4Destination(destination)
        val destinationParent = destination.absoluteFile.parentFile
            ?: throw IOException("Video destination has no parent: ${destination.absolutePath}")
        destinationParent.mkdirs()
        val staging = Files.createTempFile(destinationParent.toPath(), ".capture-export-", if (mp4) ".mp4" else ".mkv").toFile()
        try {
            // One shared input for both the scan and the remux (unlike coverageEndMs(), which
            // only ever needs the scan): scanWindow()'s window bounds must be valid against exactly
            // the bytes remux() reads. For a growing source that means one frozen copy (also half
            // the I/O of taking two); for a final source the file itself is that frozen input.
            val clip = if (snapshot) {
                withPrefixSnapshot(source) { copy -> exportWindow(copy, staging, requestedStartMs, requestedEndMs, mp4, covering, live = true) }
            } else {
                // Same guard copyCurrentPrefix applies to the snapshot path.
                if (source.length() <= 0L) throw IOException("Capture video has no readable bytes: ${source.absolutePath}")
                exportWindow(source, staging, requestedStartMs, requestedEndMs, mp4, covering)
            }
            replaceDestination(staging, destination)
            return clip
        } finally {
            staging.delete()
        }
    }

    private fun exportWindow(
        input: File,
        staging: File,
        requestedStartMs: Long,
        requestedEndMs: Long,
        mp4: Boolean,
        covering: Boolean = false,
        // A snapshot of a recording still being written.
        live: Boolean = false,
    ): CaptureVideoClip {
        // Where the source's own frames are known to reach when the cut holds a picture (null: past the window's end).
        var framesEndUs: Long? = null
        val scanned = try {
            scanWindow(input, requestedStartMs, requestedEndMs, covering, live = covering && live)
        } catch (empty: NoFramesInWindow) {
            // An ordinary cut with no whole frame of its own (the frame on screen at its start stays past its end, or has no length)
            // still shows that picture: see heldPictureWindow.
            if (covering) throw empty
            framesEndUs = empty.framesEndUs
            null
        }
        if (scanned != null) {
            if (covering || scanned.coveredEndUs > requestedStartMs * MILLIS_PER_SECOND) {
                // A covering cut starts at the frame on screen at the requested start, which may have begun before it.
                val startMs = if (covering) scanned.visibleStartUs / MILLIS_PER_SECOND else requestedStartMs
                return writeWindow(input, staging, scanned, startMs, mp4)
            }
            framesEndUs = scanned.coveredEndUs
        }
        val held = heldPictureWindow(input, requestedStartMs, requestedEndMs)
        val clip = writeWindow(input, staging, held, held.visibleStartUs / MILLIS_PER_SECOND, mp4)
        val knownEndUs = framesEndUs
        return if (live && knownEndUs != null) clip.copy(framesEndMs = minOf(clip.coveredEndMs, knownEndUs / MILLIS_PER_SECOND)) else clip
    }

    /** Writes [window] to [staging], from [startMs] when the start keyframe lies far before it and the video can be re-encoded. */
    private fun writeWindow(input: File, staging: File, window: ExportWindow, startMs: Long, mp4: Boolean): CaptureVideoClip {
        val keyframeGapMs = startMs - window.actualStartUs / MILLIS_PER_SECOND
        // The exact-start path decodes/re-encodes video only. Keep audio-bearing captures
        // on the stream-copy path so their Opus track remains in snapshot exports.
        val exact = if (!window.hasAudio && keyframeGapMs > EXACT_START_TOLERANCE_MS) {
            reencodeFromRequestedStart(
                input,
                staging,
                startMs,
                window.actualStartUs,
                window.coveredEndUs,
                mp4,
                reencodeDiagnosticsHook,
            )
        } else {
            null
        }
        if (exact != null) return exact
        remux(input, staging, window, mp4)
        return CaptureVideoClip(
            actualStartMs = window.actualStartUs / MILLIS_PER_SECOND,
            coveredEndMs = window.coveredEndUs / MILLIS_PER_SECOND,
            durationMs = (window.coveredEndUs - window.actualStartUs) / MILLIS_PER_SECOND,
        )
    }

    override fun containerEndMs(source: File): Long? {
        if (!source.isFile || source.length() == 0L) return null
        awaitFfmpegNatives()
        return runCatching {
            withInput(source) { input ->
                val durationUs = input.duration()
                val startUs = input.start_time()
                if (durationUs <= 0L || startUs == AV_NOPTS_VALUE) return@withInput null
                // Some containers report an end timestamp as their duration. Adding a positive origin is conservative in either case.
                Math.addExact(durationUs, startUs.coerceAtLeast(0L)) / MILLIS_PER_SECOND
            }
        }.getOrNull()
    }

    override fun framesEndMs(source: File): Long? {
        if (!source.isFile || source.length() == 0L) return null
        awaitFfmpegNatives()
        val inputLength = source.length()
        return runCatching {
            withInput(source) { input ->
                val videoStreamIndex = firstVideoStream(input)
                val stream = input.streams(videoStreamIndex)
                var endUs: Long? = null
                readPackets(input, inputLength) { packet ->
                    if (packet.stream_index() != videoStreamIndex) return@readPackets
                    val startUs = packetTimestampUs(packet, stream) ?: return@readPackets
                    endUs = maxOf(endUs ?: startUs, packetEndUs(packet, stream, startUs))
                }
                endUs?.div(MILLIS_PER_SECOND)
            }
        }.getOrNull()
    }

    /** Read the live prefix once. Export needs a frozen copy because its remux pass reads the same packets again. */
    override fun coverageEndMs(source: File, requestedStartMs: Long, requestedEndMs: Long): Long {
        require(requestedStartMs >= 0L) { "Video coverage probe start must be non-negative" }
        require(requestedEndMs > requestedStartMs) { "Video coverage probe end must be after its start" }
        require(source.isFile) { "Capture video does not exist: ${source.absolutePath}" }
        val inputLength = source.length()
        require(inputLength > 0L) { "Capture video has no readable bytes: ${source.absolutePath}" }
        awaitFfmpegNatives()
        val window = withInput(source) { input -> scanWindow(input, inputLength, requestedStartMs, requestedEndMs) }
        return window.coveredEndUs / MILLIS_PER_SECOND
    }
}

/**
 * Snapshots the current readable prefix of a growing [source] into a scratch file in the system
 * temp directory and runs [block] against it, deleting the scratch file afterwards.
 */
private fun <T> withPrefixSnapshot(source: File, block: (File) -> T): T {
    val snapshot = Files.createTempFile(".capture-snapshot-", ".mkv").toFile()
    try {
        copyCurrentPrefix(source, snapshot)
        return block(snapshot)
    } finally {
        snapshot.delete()
    }
}

private data class RenderedUnavailableInterval(
    val evidence: CaptureAvailabilityInterval,
    val startElapsedMs: Long,
    val endElapsedMs: Long,
)

private const val GAP_CARD_FPS = 30.0
private const val GAP_CARD_STEP_US = 1_000_000L / GAP_CARD_FPS.toLong()

// Re-encoded exports carry a keyframe about this often. Without an explicit GOP the encoders default
// to a very long interval (a whole mostly-static snapshot became a single keyframe), and the player
// seeks by decoding forward from the previous keyframe — so seek and resume cost grows with the
// distance to it, and JavaCV's setTimestamp gives up after 1000 grabs, landing seconds short.
private const val EXPORT_KEYFRAME_INTERVAL_SECONDS = 2
private const val GAP_CARD_GOP_SIZE = GAP_CARD_FPS.toInt() * EXPORT_KEYFRAME_INTERVAL_SECONDS
private const val GAP_AUDIO_WRITE_CHUNK_FRAMES = 4_096
private const val GAP_CARD_FALLBACK_WIDTH = 1280
private const val GAP_CARD_FALLBACK_HEIGHT = 720

/**
 * Stream-decodes the selected source prefix and writes one output frame at a time. Audio frames are
 * passed through the same timestamp rebasing, including those received during an offline interval;
 * the raw recorder's mixed microphone/device-audio stream already contains microphone samples and
 * device silence where that source was unavailable.
 */
@Suppress("LongParameterList")
private fun renderAvailabilityTimeline(
    source: File?,
    destination: File,
    timelineStartElapsedMs: Long,
    timelineEndElapsedMs: Long,
    sourceElapsedOriginMs: Long,
    gaps: List<RenderedUnavailableInterval>,
    mp4: Boolean,
    sourceDecoderPath: String?,
): CaptureVideoClip {
    checkInterrupted()
    val videoEncoder = requireEncoder(GAP_VIDEO_ENCODER_CANDIDATES, "No H.264 encoder is available to render device-unavailable cards")
    var input = source?.let(::boundedSnapshotGrabber)
    var recorder: FFmpegFrameRecorder? = null
    var recorderStarted = false
    val converter = Java2DFrameConverter()
    var grabberStarted = false
    try {
        if (input != null) {
            startAvailabilityGrabber(input, sourceDecoderPath)
            grabberStarted = true
        }

        val media = availabilityMediaInfo(input)
        if (input != null && !media.videoPresent && !availabilityCoversRange(gaps, timelineStartElapsedMs, timelineEndElapsedMs)) {
            throw IOException("Capture video has no readable image stream outside the device-unavailable intervals")
        }
        val startUs = elapsedMillisToMicros(timelineStartElapsedMs)
        val endUs = elapsedMillisToMicros(timelineEndElapsedMs)
        val originUs = elapsedMillisToMicros(sourceElapsedOriginMs)
        val sourceStartUs = checkedSubtract(startUs, originUs).coerceAtLeast(0L)

        // Position near the selected window instead of decoding a potentially multi-hour source
        // from its beginning. The packet scan is cheap and bounded-memory; decoder work begins at
        // the preceding keyframe so it can recover the still image that was active at the cut.
        if (input != null) {
            input = positionForAvailabilityExport(input, requireNotNull(source), sourceStartUs, sourceDecoderPath)
        }

        val recorderInstance = createAvailabilityRecorder(
            destination,
            media,
            mp4,
            videoEncoder,
            displayRotation = if (media.videoPresent) input!!.displayRotation else null,
        )
        recorder = recorderInstance
        recorderInstance.start()
        recorderStarted = true

        val writer = AvailabilityTimelineWriter(recorderInstance, converter, gaps, media.width, media.height, startUs, endUs)
        val audioWriter = if (media.audioPresent) {
            AvailabilityAudioWriter(recorderInstance, media.sampleRate, media.audioChannels, startUs, endUs)
        } else {
            null
        }

        if (input != null) {
            decodeAvailabilityFrames(input, converter, writer, audioWriter, originUs, endUs)
            writer.holdFinalImageThroughOnlineTail()
        }

        writer.finishTimeline()
        audioWriter?.finish()
        if (writer.outputFrames == 0L) throw IOException("Availability export produced no video frames")
        recorderInstance.stop()
        recorderStarted = false
        checkInterrupted()
        val durationMs = timelineEndElapsedMs - timelineStartElapsedMs
        return CaptureVideoClip(
            actualStartMs = checkedSubtract(timelineStartElapsedMs, sourceElapsedOriginMs),
            coveredEndMs = checkedSubtract(timelineEndElapsedMs, sourceElapsedOriginMs),
            durationMs = durationMs,
        )
    } finally {
        if (recorderStarted) runCatching { recorder?.stop() }
        recorder?.let { runCatching { it.release() } }
        runCatching { converter.close() }
        if (grabberStarted) runCatching { input?.stop() }
        runCatching { input?.release() }
    }
}

private fun configureAvailabilityGrabber(grabber: FFmpegFrameGrabber, sourceDecoderPath: String?) {
    sourceDecoderPath?.let { configureCaptureMkvOpusDecoder(grabber, it) }
    grabber.sampleMode = FrameGrabber.SampleMode.SHORT
    grabber.sampleFormat = AV_SAMPLE_FMT_S16
}

private fun startAvailabilityGrabber(input: FFmpegFrameGrabber, sourceDecoderPath: String?) {
    configureAvailabilityGrabber(input, sourceDecoderPath)
    input.start()
}

private fun seekAvailabilityGrabber(grabber: FFmpegFrameGrabber, timestampUs: Long, failureMessage: String) {
    runCatching { grabber.seekToTimestampUs(timestampUs) }
        .onFailure { throw IOException(failureMessage, it) }
}

/** What the started source offers; a missing source or stream falls back to a card-only frame size and no audio. */
private class AvailabilityMediaInfo(
    val videoPresent: Boolean,
    val width: Int,
    val height: Int,
    val audioPresent: Boolean,
    val audioChannels: Int,
    val sampleRate: Int,
)

private fun availabilityMediaInfo(input: FFmpegFrameGrabber?): AvailabilityMediaInfo {
    val videoPresent = input != null && input.videoStream >= 0 && input.imageWidth > 0 && input.imageHeight > 0
    val audioPresent = input != null && input.audioStream >= 0 && input.audioChannels > 0 && input.sampleRate > 0
    return AvailabilityMediaInfo(
        videoPresent = videoPresent,
        width = (if (videoPresent) input.imageWidth else GAP_CARD_FALLBACK_WIDTH).coerceAtLeast(2),
        height = (if (videoPresent) input.imageHeight else GAP_CARD_FALLBACK_HEIGHT).coerceAtLeast(2),
        audioPresent = audioPresent,
        audioChannels = if (audioPresent) input.audioChannels else 0,
        sampleRate = if (audioPresent) input.sampleRate else 0,
    )
}

private fun requireEncoder(candidates: List<String>, unavailableMessage: String): Pair<String, Int> =
    findEncoder(candidates) ?: throw IOException(unavailableMessage)

private fun createAvailabilityRecorder(
    destination: File,
    media: AvailabilityMediaInfo,
    mp4: Boolean,
    videoEncoder: Pair<String, Int>,
    displayRotation: Double?,
): FFmpegFrameRecorder = FFmpegFrameRecorder(destination, media.width, media.height, media.audioChannels).apply {
    format = muxFormatFor(mp4)
    videoCodec = videoEncoder.second
    videoCodecName = videoEncoder.first
    frameRate = GAP_CARD_FPS
    gopSize = GAP_CARD_GOP_SIZE
    videoBitrate = REENCODE_FALLBACK_BITRATE
    pixelFormat = AV_PIX_FMT_YUV420P
    setVideoOption("threads", EXPORT_FFMPEG_THREADS)
    if (displayRotation != null) setDisplayRotation(displayRotation)
    if (media.audioChannels > 0) {
        sampleRate = media.sampleRate
        audioBitrate = GAP_AUDIO_BITRATE
        val audioEncoder = requireEncoder(
            if (mp4) GAP_MP4_AUDIO_ENCODERS else GAP_MKV_AUDIO_ENCODERS,
            "No compatible audio encoder is available to preserve capture audio",
        )
        audioCodec = audioEncoder.second
        audioCodecName = audioEncoder.first
        setAudioOption("threads", EXPORT_FFMPEG_THREADS)
    }
    if (mp4) setOption("movflags", "faststart")
}

/** Feeds every decoded source frame up to [endUs] through the timeline and audio writers. */
private fun decodeAvailabilityFrames(
    input: FFmpegFrameGrabber,
    converter: Java2DFrameConverter,
    writer: AvailabilityTimelineWriter,
    audioWriter: AvailabilityAudioWriter?,
    originUs: Long,
    endUs: Long,
) {
    while (true) {
        checkInterrupted()
        val frame = grabAvailabilityFrame(input) ?: break
        val sourcePtsUs = frame.timestamp.coerceAtLeast(0L)
        val captureUs = saturatingAddTimestamp(sourcePtsUs, originUs)
        if (captureUs >= endUs) break
        writer.advanceVideoTimelineBefore(captureUs)
        if (!frame.image.isNullOrEmpty()) {
            val image = converter.convert(frame)
                ?: throw IOException("FFmpeg could not convert a decoded capture frame")
            writer.writeDecodedImage(image, captureUs)
        }
        if (!frame.samples.isNullOrEmpty()) {
            // Capture audio is already a continuous mixed stream: microphone PCM continues
            // during an offline device interval and missing device audio is silence. Rebase
            // and fill any timestamp holes by sample count so audio never collapses gaps.
            audioWriter?.write(frame, captureUs)
        }
    }
}

// Any decoder failure ends the export; only an interrupt is reported as a cancellation.
@Suppress("TooGenericExceptionCaught")
private fun grabAvailabilityFrame(input: FFmpegFrameGrabber): Frame? = try {
    input.grab()
} catch (failure: Exception) {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Availability export cancelled")
    throw IOException("Could not decode the capture while rendering unavailable intervals", failure)
}

/**
 * Writes the availability export's video track: source frames while the device was connected,
 * unavailable cards while it was not, and held pictures where a static screen emitted no packets.
 * Only the export's own thread touches an instance.
 */
private class AvailabilityTimelineWriter(
    private val recorder: FFmpegFrameRecorder,
    private val converter: Java2DFrameConverter,
    private val gaps: List<RenderedUnavailableInterval>,
    private val width: Int,
    private val height: Int,
    private val startUs: Long,
    private val endUs: Long,
) {
    var outputFrames = 0L
        private set
    private var nextGapIndex = 0
    private var nextGapFrameUs: Long? = gaps.firstOrNull()?.let { elapsedMillisToMicros(it.startElapsedMs) }
    private var activeCardGapIndex = -1
    private var activeCard: BufferedImage? = null
    private var lastRenderedVideoUs = Long.MIN_VALUE
    private var lastEncodedVideoTick = Long.MIN_VALUE
    private var lastConnectedImageUs = Long.MIN_VALUE
    private var heldImage: BufferedImage? = null
    private var timelineStartFrameWritten = false
    private val latestOfflineEndUs = gaps.lastOrNull()?.let { elapsedMillisToMicros(it.endElapsedMs) }

    private val sourceHasResumedAfterLatestGap: Boolean
        get() = latestOfflineEndUs == null || lastConnectedImageUs >= latestOfflineEndUs

    private fun unavailableAt(captureUs: Long): Boolean = unavailableGapIndex(captureUs / MICROS_PER_MILLI, gaps) >= 0

    private fun writeImageFrame(image: BufferedImage, captureUs: Long): Boolean {
        checkInterrupted()
        if (captureUs < startUs || captureUs >= endUs) return false
        val deltaUs = captureUs - startUs
        val frameTick = kotlin.math.round(deltaUs.toDouble() * GAP_CARD_FPS / MICROS_PER_SECOND).toLong()
        // FFmpegFrameRecorder's video timebase is 1/frameRate. A source frame can quantize to
        // the same tick as a generated card (or another source frame, especially if the
        // device briefly emits above 30fps). Keep one packet per output tick; coalescing keeps
        // source timing intact, while forcing duplicate timestamps would make the muxer reject
        // DTS or stretch a dense source past the selected capture duration.
        if (frameTick <= lastEncodedVideoTick) return false
        if (frameTick > Int.MAX_VALUE) throw IOException("Capture video duration exceeds the encoder's frame range")
        val frame = converter.convert(image)
            ?: throw IOException("FFmpeg could not convert a capture video frame")
        recorder.frameNumber = frameTick.toInt()
        recorder.record(frame)
        outputFrames++
        lastEncodedVideoTick = frameTick
        lastRenderedVideoUs = captureUs
        return true
    }

    private fun writeCardFrame(gapIndex: Int, captureUs: Long) {
        val gap = gaps[gapIndex]
        if (activeCardGapIndex != gapIndex) {
            activeCard = unavailableCardImage(width, height, gap)
            activeCardGapIndex = gapIndex
        }
        writeImageFrame(requireNotNull(activeCard), captureUs)
    }

    private fun writeConnectedImageAt(captureUs: Long) {
        if (captureUs < startUs || captureUs >= endUs) return
        if (unavailableAt(captureUs)) return
        writeImageFrame(heldImage ?: BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR), captureUs)
        timelineStartFrameWritten = true
    }

    private fun writeTimelineStartImageIfMissing() {
        if (!timelineStartFrameWritten && !unavailableAt(startUs)) writeConnectedImageAt(startUs)
    }

    fun advanceVideoTimelineBefore(captureUs: Long) {
        if (captureUs > startUs) writeTimelineStartImageIfMissing()
        while (nextGapIndex < gaps.size) {
            val gap = gaps[nextGapIndex]
            val gapStartUs = elapsedMillisToMicros(gap.startElapsedMs)
            val gapEndUs = elapsedMillisToMicros(gap.endElapsedMs)
            if (nextGapFrameUs == null) nextGapFrameUs = gapStartUs
            val frameLimitUs = minOf(captureUs, gapEndUs)
            var cursor = requireNotNull(nextGapFrameUs)
            while (cursor < frameLimitUs) {
                writeCardFrame(nextGapIndex, cursor)
                cursor = saturatingAddTimestamp(cursor, GAP_CARD_STEP_US)
            }
            nextGapFrameUs = cursor
            if (captureUs < gapEndUs) return
            // Keep the card on screen after the interval closes until an actual post-reconnect
            // video frame arrives. A connected device may not emit a frame immediately, and
            // restoring the pre-gap image here would falsely imply we observed the screen.
            nextGapIndex++
            nextGapFrameUs = gaps.getOrNull(nextGapIndex)?.let { elapsedMillisToMicros(it.startElapsedMs) }
        }
    }

    /** Remembers a decoded connected frame and writes it once the selected window has started. */
    fun writeDecodedImage(image: BufferedImage, captureUs: Long) {
        val inOfflineInterval = unavailableAt(captureUs)
        if (!inOfflineInterval) {
            heldImage = copyImage(image)
            lastConnectedImageUs = captureUs
        }
        if (captureUs >= startUs && !inOfflineInterval) {
            if (writeImageFrame(image, captureUs)) timelineStartFrameWritten = true
        }
    }

    /**
     * If the final decoded image predates an online tail, hold it through that tail. This
     * covers scrcpy's static-screen behavior, where no new packet is emitted until pixels
     * change, without inventing unavailable intervals.
     */
    fun holdFinalImageThroughOnlineTail() {
        val inFinalGap = unavailableAt(endUs - 1L)
        if (!inFinalGap && heldImage != null && sourceHasResumedAfterLatestGap && lastConnectedImageUs < endUs - GAP_CARD_STEP_US) {
            writeTimelineStartImageIfMissing()
            writeConnectedImageAt((endUs - GAP_CARD_STEP_US).coerceAtLeast(startUs))
        }
    }

    /** Closes the track: remaining cards, then a picture that lasts until the selected end. */
    fun finishTimeline() {
        advanceVideoTimelineBefore(endUs)
        // A gap can close before the selected clip ends even though capture never produced a
        // resumed image (for example Stop while the phone stayed offline). In that case keep the
        // last unavailable card on screen through the unobserved tail. Returning to the held
        // pre-reboot image would imply that we observed the device after it came back online.
        val lastGapIndex = gaps.lastIndex
        val onlineTailWithoutResume = latestOfflineEndUs != null && lastConnectedImageUs < latestOfflineEndUs &&
            endUs > latestOfflineEndUs && !unavailableAt((endUs - 1L).coerceAtLeast(0L))
        if (lastGapIndex >= 0 && onlineTailWithoutResume) {
            var cursor = maxOf(startUs, requireNotNull(latestOfflineEndUs))
            while (cursor < endUs) {
                writeCardFrame(lastGapIndex, cursor)
                cursor = saturatingAddTimestamp(cursor, GAP_CARD_STEP_US)
            }
        }
        // A true trailing offline interval has cards through the end. Otherwise make the final
        // held picture last until the selected boundary so the output's physical duration agrees
        // with its declared timeline even when the device screen remained static.
        if (!unavailableAt((endUs - 1L).coerceAtLeast(0L)) && sourceHasResumedAfterLatestGap) {
            writeTimelineStartImageIfMissing()
            val finalImageUs = (endUs - GAP_CARD_STEP_US).coerceAtLeast(startUs)
            if (finalImageUs > lastRenderedVideoUs) writeConnectedImageAt(finalImageUs)
        }
    }
}

private const val MICROS_PER_MILLI = 1_000L
private const val GAP_AUDIO_BITRATE = 128_000
private val GAP_VIDEO_ENCODER_CANDIDATES = listOf("libopenh264", "libx264", "h264_videotoolbox")
private val GAP_MKV_AUDIO_ENCODERS = listOf("libopus", "opus")
private val GAP_MP4_AUDIO_ENCODERS = listOf("aac")

private fun findEncoder(candidates: List<String>): Pair<String, Int>? = candidates.firstNotNullOfOrNull { name ->
    val encoder = avcodec_find_encoder_by_name(name)
    if (encoder == null || encoder.isNull) null else name to encoder.id()
}

private fun elapsedMillisToMicros(value: Long): Long = try {
    Math.multiplyExact(value, MICROS_PER_MILLI)
} catch (_: ArithmeticException) {
    throw IOException("Capture duration exceeds FFmpeg's timestamp range")
}

private fun availabilityCoversRange(
    gaps: List<RenderedUnavailableInterval>,
    rangeStartMs: Long,
    rangeEndMs: Long,
): Boolean {
    var coveredUntil = rangeStartMs
    for (gap in gaps) {
        if (gap.startElapsedMs > coveredUntil) return false
        coveredUntil = maxOf(coveredUntil, gap.endElapsedMs)
        if (coveredUntil >= rangeEndMs) return true
    }
    return coveredUntil >= rangeEndMs
}

private fun saturatingAddTimestamp(left: Long, right: Long): Long =
    if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

private fun checkedSubtract(left: Long, right: Long): Long = try {
    Math.subtractExact(left, right)
} catch (_: ArithmeticException) {
    throw IOException("Capture timeline timestamp is outside FFmpeg's range")
}

private fun copyImage(source: BufferedImage): BufferedImage {
    val copy = BufferedImage(source.width, source.height, BufferedImage.TYPE_3BYTE_BGR)
    val graphics = copy.createGraphics()
    try {
        graphics.drawImage(source, 0, 0, null)
    } finally {
        graphics.dispose()
    }
    return copy
}

private fun positionForAvailabilityExport(
    grabber: FFmpegFrameGrabber,
    source: File,
    sourceStartUs: Long,
    sourceDecoderPath: String?,
): FFmpegFrameGrabber {
    if (grabber.videoStream < 0) {
        seekAvailabilityGrabber(grabber, sourceStartUs, "Could not position capture audio near the selected interval")
        return grabber
    }
    val firstKeyframeUs = findAvailabilitySeekKeyframe(source, sourceStartUs) ?: run {
        seekAvailabilityGrabber(grabber, sourceStartUs, "Could not position capture decoder near the selected interval")
        return grabber
    }
    var keyframeUs = firstKeyframeUs
    val configureFreshGrabber: (FFmpegFrameGrabber) -> Unit = { candidate -> configureAvailabilityGrabber(candidate, sourceDecoderPath) }
    var positioned = positionAtOrBeforeKeyframe(grabber, source, keyframeUs, configureFreshGrabber)
    while (positioned.usedSeek && (positioned.landedFrame?.timestamp ?: Long.MIN_VALUE) > sourceStartUs) {
        // Heuristic seeking in a growing/truncated Matroska file can land on a later keyframe even
        // when its timestamp is within the generic seek tolerance. Step back one real keyframe and
        // verify again so a late landed frame cannot discard the still image/audio overlap needed
        // at the requested cut. If this was the first keyframe in the source, there is no earlier
        // frame to recover and the caller will use it as the first observed image.
        val earlierKeyframeUs = if (keyframeUs > 0L) findAvailabilitySeekKeyframe(source, keyframeUs - 1L) else null
        if (earlierKeyframeUs == null || earlierKeyframeUs >= keyframeUs) break
        keyframeUs = earlierKeyframeUs
        positioned = positionAtOrBeforeKeyframe(positioned.grabber, source, keyframeUs, configureFreshGrabber)
    }
    val positionedGrabber = positioned.grabber
    // positionAtOrBeforeKeyframe consumes one image to verify a seek. Re-seek to that verified
    // image's timestamp so the renderer decodes it again as the first usable still frame.
    if (positioned.usedSeek) {
        seekAvailabilityGrabber(
            positionedGrabber,
            positioned.landedFrame?.timestamp ?: keyframeUs,
            "Could not rewind to the selected capture keyframe",
        )
    }
    return positionedGrabber
}

private fun findAvailabilitySeekKeyframe(source: File, targetUs: Long): Long? = withInput(source) { input ->
    val videoStream = firstVideoStream(input)
    var firstKeyframe: Long? = null
    var precedingKeyframe: Long? = null
    readPackets(input, source.length()) { packet ->
        if (packet.stream_index() != videoStream || (packet.flags() and AV_PKT_FLAG_KEY) == 0) return@readPackets
        val timestampUs = packetTimestampUs(packet, input.streams(videoStream)) ?: return@readPackets
        if (firstKeyframe == null) firstKeyframe = timestampUs
        if (timestampUs <= targetUs) precedingKeyframe = timestampUs
    }
    precedingKeyframe ?: firstKeyframe
}

/** Rebuilds a timestamped decoded audio stream as sequential PCM, bounded to one small block. */
private class AvailabilityAudioWriter(
    private val recorder: FFmpegFrameRecorder,
    private val sampleRate: Int,
    private val channels: Int,
    private val startUs: Long,
    private val endUs: Long,
) {
    private var writtenSampleFrames = 0L

    fun write(frame: Frame, captureUs: Long) {
        val source = frame.samples?.firstOrNull() as? ShortBuffer ?: return
        val samples = source.duplicate()
        val totalSourceFrames = samples.remaining() / channels
        if (totalSourceFrames <= 0) return
        val rawStart = sampleIndex(captureUs - startUs)
        val rawEnd = rawStart + totalSourceFrames
        val selectedStart = rawStart.coerceAtLeast(0L)
        val selectedEnd = rawEnd.coerceAtMost(sampleIndex(endUs - startUs))
        if (selectedEnd <= selectedStart) return
        if (selectedStart > writtenSampleFrames) writeSilence(selectedStart - writtenSampleFrames)
        val skipFrames = (writtenSampleFrames - rawStart).coerceAtLeast(0L)
        val remainingFrames = selectedEnd - maxOf(selectedStart, writtenSampleFrames)
        if (remainingFrames <= 0L) return
        samples.position(samples.position() + (skipFrames * channels).toInt())
        samples.limit(samples.position() + (remainingFrames * channels).toInt())
        recordInChunks(samples, remainingFrames)
        writtenSampleFrames += remainingFrames
    }

    fun finish() {
        writeSilence((sampleIndex(endUs - startUs) - writtenSampleFrames).coerceAtLeast(0L))
    }

    private fun writeSilence(frameCount: Long) {
        var left = frameCount
        while (left > 0L) {
            checkInterrupted()
            val chunkFrames = minOf(left, GAP_AUDIO_WRITE_CHUNK_FRAMES.toLong()).toInt()
            recordInChunks(ShortBuffer.wrap(ShortArray(chunkFrames * channels)), chunkFrames.toLong())
            writtenSampleFrames += chunkFrames
            left -= chunkFrames
        }
    }

    private fun recordInChunks(samples: ShortBuffer, frameCount: Long) {
        var left = frameCount
        while (left > 0L) {
            checkInterrupted()
            val chunkFrames = minOf(left, GAP_AUDIO_WRITE_CHUNK_FRAMES.toLong()).toInt()
            val sampleCount = chunkFrames * channels
            val chunk = samples.slice().apply { limit(sampleCount) }
            recorder.recordSamples(sampleRate, channels, chunk)
            samples.position(samples.position() + sampleCount)
            left -= chunkFrames
        }
    }

    private fun sampleIndex(deltaUs: Long): Long = try {
        Math.multiplyExact(deltaUs, sampleRate.toLong()) / MICROS_PER_SECOND
    } catch (_: ArithmeticException) {
        throw IOException("Capture audio timestamp exceeds FFmpeg's sample range")
    }
}

private fun unavailableGapIndex(elapsedMs: Long, gaps: List<RenderedUnavailableInterval>): Int {
    var low = 0
    var high = gaps.lastIndex
    while (low <= high) {
        val mid = (low + high) ushr 1
        val gap = gaps[mid]
        when {
            elapsedMs < gap.startElapsedMs -> high = mid - 1
            elapsedMs >= gap.endElapsedMs -> low = mid + 1
            else -> return mid
        }
    }
    return -1
}

// Unavailable-card look. The border box is a fraction of the frame; strokes, corners and font sizes
// scale with the shorter side so the card reads the same on portrait and landscape recordings.
private val CARD_BACKGROUND_COLOR = Color(12, 17, 24)
private val CARD_ACCENT_COLOR = Color(246, 190, 78)
private val CARD_DETAIL_COLOR = Color(231, 235, 242)
private val CARD_REBOOT_COLOR = Color(174, 185, 198)
private const val CARD_BORDER_LEFT = 0.08
private const val CARD_BORDER_TOP = 0.12
private const val CARD_BORDER_WIDTH = 0.84
private const val CARD_BORDER_HEIGHT = 0.76
private const val CARD_STROKE_SCALE = 0.004
private const val CARD_MIN_STROKE = 2f
private const val CARD_CORNER_RADIUS_SCALE = 0.025
private const val CARD_TITLE_SCALE = 0.075
private const val CARD_TITLE_MIN_SIZE = 22
private const val CARD_TITLE_MAX_SIZE = 76
private const val CARD_DETAIL_TITLE_SCALE = 0.42
private const val CARD_DETAIL_MIN_SIZE = 13
private const val CARD_REBOOT_DETAIL_SCALE = 0.84
private const val CARD_REBOOT_MIN_SIZE = 11
private const val CARD_REBOOT_LINE_OFFSET = 3.2
private const val CARD_TEXT_MAX_WIDTH_SCALE = 0.84
private const val CARD_TEXT_MIN_FONT_SIZE = 10

private fun unavailableCardImage(width: Int, height: Int, gap: RenderedUnavailableInterval): BufferedImage {
    val image = BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR)
    val graphics = image.createGraphics()
    try {
        graphics.color = CARD_BACKGROUND_COLOR
        graphics.fillRect(0, 0, width, height)
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val centerX = width / 2
        val centerY = height / 2
        graphics.color = CARD_ACCENT_COLOR
        graphics.stroke = java.awt.BasicStroke((minOf(width, height) * CARD_STROKE_SCALE).toFloat().coerceAtLeast(CARD_MIN_STROKE))
        val cornerRadius = (minOf(width, height) * CARD_CORNER_RADIUS_SCALE).toInt()
        graphics.drawRoundRect(
            (width * CARD_BORDER_LEFT).toInt(),
            (height * CARD_BORDER_TOP).toInt(),
            (width * CARD_BORDER_WIDTH).toInt(),
            (height * CARD_BORDER_HEIGHT).toInt(),
            cornerRadius,
            cornerRadius,
        )
        val titleSize = (minOf(width, height) * CARD_TITLE_SCALE).toInt().coerceIn(CARD_TITLE_MIN_SIZE, CARD_TITLE_MAX_SIZE)
        val detailSize = (titleSize * CARD_DETAIL_TITLE_SCALE).toInt().coerceAtLeast(CARD_DETAIL_MIN_SIZE)
        graphics.color = CARD_ACCENT_COLOR
        graphics.font = Font(Font.SANS_SERIF, Font.BOLD, titleSize)
        drawCenteredText(graphics, "DEVICE UNAVAILABLE", centerX, centerY - titleSize)
        graphics.color = CARD_DETAIL_COLOR
        graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, detailSize)
        val originalDuration = gap.evidence.endElapsedMs?.let { (it - gap.evidence.startElapsedMs).coerceAtLeast(0L) }
            ?: (gap.endElapsedMs - gap.evidence.startElapsedMs).coerceAtLeast(0L)
        drawCenteredText(graphics, "No device frames for ${formatAvailabilityDuration(originalDuration)}", centerX, centerY + detailSize)
        val reboot = when (gap.evidence.rebootConfirmed) {
            true -> "Device reboot confirmed after reconnection"
            false -> "Device reconnected without a reboot"
            null -> "Reboot status unknown"
        }
        graphics.color = CARD_REBOOT_COLOR
        graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, (detailSize * CARD_REBOOT_DETAIL_SCALE).toInt().coerceAtLeast(CARD_REBOOT_MIN_SIZE))
        drawCenteredText(graphics, reboot, centerX, (centerY + detailSize * CARD_REBOOT_LINE_OFFSET).toInt())
    } finally {
        graphics.dispose()
    }
    return image
}

private fun drawCenteredText(graphics: java.awt.Graphics2D, text: String, centerX: Int, baselineY: Int) {
    val originalFont = graphics.font
    val maxWidth = ((graphics.clipBounds?.width ?: Int.MAX_VALUE) * CARD_TEXT_MAX_WIDTH_SCALE).toInt()
    var font = originalFont
    while (graphics.getFontMetrics(font).stringWidth(text) > maxWidth && font.size > CARD_TEXT_MIN_FONT_SIZE) {
        font = font.deriveFont(font.size2D - 1f)
    }
    graphics.font = font
    val textWidth = graphics.fontMetrics.stringWidth(text)
    graphics.drawString(text, centerX - textWidth / 2, baselineY)
    graphics.font = originalFont
}

private const val HALF_SECOND_MS = 500L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L

private fun formatAvailabilityDuration(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) + HALF_SECOND_MS) / MILLIS_PER_SECOND
    val hours = totalSeconds / SECONDS_PER_HOUR
    val minutes = (totalSeconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
    val seconds = totalSeconds % SECONDS_PER_MINUTE
    return when {
        hours > 0L -> "${hours}h ${minutes}m ${seconds}s"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}

/**
 * Attempts a frame-accurate clip start: decodes [snapshot] from its preceding keyframe and
 * re-encodes only the video frames from [requestedStartMs] up to [coveredEndUs] (a bound already
 * verified complete by [scanWindow] — reused as-is rather than re-derived, see the call site).
 * Returns null — never throws for an ordinary "can't do this" reason — when no bundled H.264
 * encoder is available, the source has no usable video, or nothing decodes in range; the caller
 * falls back to [remux]'s always-correct keyframe-aligned clip in every such case. Every ordinary
 * decode/encode failure (unsupported pixel format, an encoder that reports available but rejects
 * this stream, a grabber/recorder exception, etc.) is deliberately swallowed for exactly that same
 * fallback — [CaptureArchiveExporter.export]'s caller only ever sees the outcome (an exact-start
 * clip or a keyframe-aligned one), never this internal decision. Only a genuine cancellation
 * ([InterruptedIOException]) is not "ordinary" and propagates.
 *
 * Audio is intentionally dropped here (see [EXACT_START_ENCODER_CANDIDATES]'s neighbourhood): a
 * snapshot's audio track doesn't need frame-exact alignment the way video does for
 * [CaptureArchiveExporter]'s log-to-video row mapping, and re-encoding it in lockstep with video
 * here would roughly double this function's failure surface for no correctness benefit.
 */
@Suppress("TooGenericExceptionCaught", "SwallowedException", "LongParameterList")
private fun reencodeFromRequestedStart(
    snapshot: File,
    staging: File,
    requestedStartMs: Long,
    keyframeStartUs: Long,
    coveredEndUs: Long,
    mp4: Boolean,
    onDiagnostics: ((ReencodeDiagnostics) -> Unit)?,
): CaptureVideoClip? {
    val encoder = EXACT_START_ENCODER_CANDIDATES.firstNotNullOfOrNull { name ->
        val codec = avcodec_find_encoder_by_name(name)
        if (codec != null && !codec.isNull) name to codec.id() else null
    } ?: return null
    return try {
        reencodeWithEncoder(
            snapshot,
            staging,
            requestedStartMs * MILLIS_PER_SECOND,
            keyframeStartUs,
            coveredEndUs,
            encoder.first,
            encoder.second,
            mp4,
            onDiagnostics,
        )
    } catch (failure: InterruptedIOException) {
        throw failure
    } catch (failure: Exception) {
        null
    }
}

/** Test-only observability for [reencodeFromRequestedStart] — see [FfmpegCaptureVideoExporter]'s
 * `reencodeDiagnosticsHook` constructor parameter. Public only because that constructor parameter
 * (though itself `private`) is part of a public class's primary constructor signature. */
data class ReencodeDiagnostics(val usedSeek: Boolean, val framesReadBeforeStart: Int)

@Suppress("LongParameterList")
private fun reencodeWithEncoder(
    snapshot: File,
    staging: File,
    requestedStartUs: Long,
    keyframeStartUs: Long,
    coveredEndUs: Long,
    encoderName: String,
    encoderId: Int,
    mp4: Boolean,
    onDiagnostics: ((ReencodeDiagnostics) -> Unit)?,
): CaptureVideoClip? {
    var grabber = boundedSnapshotGrabber(snapshot)
    try {
        grabber.start()
        if (grabber.videoStream < 0 || grabber.imageWidth <= 0 || grabber.imageHeight <= 0) return null
        val positioned = positionAtOrBeforeKeyframe(grabber, snapshot, keyframeStartUs)
        grabber = positioned.grabber
        var framesReadBeforeStart = 0
        var frameIntervalUs = 0L
        val span = FFmpegFrameRecorder(staging, grabber.imageWidth, grabber.imageHeight, 0).use { recorder ->
            configureReencodeRecorder(recorder, grabber, encoderName, encoderId, mp4)
            frameIntervalUs = (MICROS_PER_SECOND / recorder.frameRate).toLong().coerceAtLeast(1L)
            encodeFramesInRange(grabber, recorder, requestedStartUs, coveredEndUs, positioned.landedFrame, frameIntervalUs) {
                framesReadBeforeStart++
            }
        } ?: return null
        onDiagnostics?.invoke(ReencodeDiagnostics(positioned.usedSeek, framesReadBeforeStart))
        // What the clip holds: its last frame lasts one frame interval (encodeFramesInRange wrote it again near the covered end when the
        // source showed it longer), never more than the source covered.
        val writtenEndUs = minOf(coveredEndUs, span.lastUs + frameIntervalUs)
        return CaptureVideoClip(
            actualStartMs = span.firstUs / MILLIS_PER_SECOND,
            coveredEndMs = writtenEndUs / MILLIS_PER_SECOND,
            durationMs = (writtenEndUs - span.firstUs) / MILLIS_PER_SECOND,
        )
    } finally {
        runCatching { grabber.stop() }
        runCatching { grabber.release() }
    }
}

private fun boundedSnapshotGrabber(snapshot: File): FFmpegFrameGrabber =
    guardedFrameGrabber(snapshot).apply { setVideoOption("threads", EXPORT_FFMPEG_THREADS) }

private class PositionedGrabber(val grabber: FFmpegFrameGrabber, val usedSeek: Boolean, val landedFrame: Frame?)

/**
 * Positions [grabber] at or immediately before [keyframeStartUs] — already known, from
 * [scanWindow]'s own packet-level scan, to be a real keyframe at or before the requested start — so
 * the caller doesn't have to linearly software-decode every frame from the beginning of a
 * potentially very long recording just to reach a point already found. Tries
 * `FFmpegFrameGrabber.setTimestamp` (the cheap, single-seek path — not `setVideoTimestamp`, whose
 * own frame-accurate refinement loop can itself decode many frames when the source's reported frame
 * rate is unreliable, exactly the situation [encodeFramesInRange]'s doc describes) and verifies the
 * result by grabbing one frame and checking it is actually a keyframe at or close to
 * [keyframeStartUs], before trusting it.
 *
 * Verification matters because a live, still-growing scrcpy MKV snapshot has no Matroska Cues
 * element (that's written into the trailer, which a growing recording doesn't have yet), so FFmpeg
 * has to fall back to its own heuristic index-building when seeking such a file — behaviour this
 * project doesn't control and hadn't previously exercised. On any failure (a thrown exception, or a
 * frame that doesn't check out — wrong type, or landed after [keyframeStartUs] beyond a small
 * tolerance), the original [grabber] is discarded and [snapshot] is reopened fresh, falling back to
 * decoding from the very start — the exact, already-verified-correct behaviour this optimization
 * replaces, just slower.
 */
private fun positionAtOrBeforeKeyframe(
    grabber: FFmpegFrameGrabber,
    snapshot: File,
    keyframeStartUs: Long,
    configureFreshGrabber: (FFmpegFrameGrabber) -> Unit = {},
): PositionedGrabber {
    val landed = runCatching {
        grabber.seekToTimestampUs(keyframeStartUs)
        grabber.grabImage()
    }.getOrNull()
    val verified = landed != null && landed.keyFrame && landed.timestamp <= keyframeStartUs + SEEK_VERIFY_TOLERANCE_US
    if (verified) return PositionedGrabber(grabber, usedSeek = true, landedFrame = landed)
    runCatching { grabber.stop() }
    runCatching { grabber.release() }
    val fresh = boundedSnapshotGrabber(snapshot)
    var started = false
    try {
        configureFreshGrabber(fresh)
        fresh.start()
        started = true
    } finally {
        // [fresh] is not yet owned by the caller (its finally only releases the grabber it holds),
        // so a failed start would otherwise leak the half-opened demuxer and decoder context.
        if (!started) runCatching { fresh.release() }
    }
    return PositionedGrabber(fresh, usedSeek = false, landedFrame = null)
}

/**
 * Both `videoCodec` and `videoCodecName` must be set together: `FFmpegFrameRecorder` resolves the
 * encoder from `videoCodec` (an AVCodecID) first when it isn't `AV_CODEC_ID_NONE`, and only
 * consults `videoCodecName` to disambiguate which encoder implements that ID — `videoCodecName`
 * alone (its default `videoCodec` left at `AV_CODEC_ID_MPEG4`, javacv's own class default) silently
 * produced an MPEG-4 clip instead of the intended H.264 encoder during manual verification of this
 * function.
 */
private fun configureReencodeRecorder(
    recorder: FFmpegFrameRecorder,
    grabber: FFmpegFrameGrabber,
    encoderName: String,
    encoderId: Int,
    mp4: Boolean,
) {
    recorder.format = muxFormatFor(mp4)
    recorder.videoCodec = encoderId
    recorder.videoCodecName = encoderName
    recorder.frameRate = grabber.videoFrameRate.takeIf { it > 0.0 } ?: REENCODE_FALLBACK_FRAME_RATE
    recorder.gopSize = (recorder.frameRate * EXPORT_KEYFRAME_INTERVAL_SECONDS).roundToInt().coerceAtLeast(1)
    recorder.videoBitrate = REENCODE_FALLBACK_BITRATE
    recorder.setVideoOption("threads", EXPORT_FFMPEG_THREADS)
    recorder.setDisplayRotation(grabber.displayRotation)
    // MP4 export (archive v3): without +faststart the moov atom (the file's index) lands at the
    // very END of the file, so nothing can start playback until the whole download/copy finishes —
    // exactly the "unreadable until the trailer is written" property that keeps live recording on
    // Matroska in the first place (see this file's own module doc). A finished export is a
    // completed, static file either way, so paying to relocate moov to the front here costs nothing
    // the live recorder couldn't already afford, and makes the exported file genuinely streamable.
    if (mp4) recorder.setOption("movflags", "faststart")
}

/** The container FORMAT NAME FFmpeg's muxer registry expects — distinct from [CaptureVideoContainer]
 *  (a settings-facing enum in CaptureModels.kt) and from the archive/destination FILE EXTENSION
 *  ("mp4"/"mkv"): here it's "matroska", not "mkv". [isMp4Destination] is what actually decides `mp4`
 *  for both this and [remux] — inferred from the destination FILE's own extension, not a new
 *  exporter parameter, so [CaptureVideoExporter]'s single-abstract-method contract (and every
 *  existing SAM-lambda test fake built against it) is untouched. */
private fun muxFormatFor(mp4: Boolean): String = if (mp4) "mp4" else "matroska"

private fun isMp4Destination(destination: File): Boolean = destination.extension.equals("mp4", ignoreCase = true)

/** The source timestamps (microseconds) of the first and the last frame [encodeFramesInRange] encoded. */
private class EncodedSpan(val firstUs: Long, val lastUs: Long)

/**
 * Encodes every frame with a timestamp in `[requestedStartUs, coveredEndUs)` and returns the first and
 * last encoded frames' timestamps, or null when nothing fell in range.
 *
 * `recorder.record(Frame)` does **not** read [org.bytedeco.javacv.Frame.timestamp] — verified
 * against javacv 1.5.14's source: it forwards straight to `recordImage`, which stamps each frame by
 * auto-incrementing the recorder's own internal frame counter at a fixed `1 / recorder.frameRate`
 * spacing, entirely ignoring how far apart the *source* frames actually were. A real scrcpy
 * recording's grabbed frame rate is unreliable in exactly the way that makes this bite hardest —
 * verified manually against the connected emulator, where the source reported an ~1000 nominal
 * rate (Matroska's container timebase, not a real fps), and the encoded clip ended up ~1ms of
 * output per source frame: several real seconds of capture compressed into well under 100ms of
 * playable video, while [CaptureVideoClip]'s own reported bounds (built from decode-side timestamps
 * below, not the recorder's output) still claimed the correct multi-second span. `setTimestamp`
 * (called once per frame, rebased so the clip's own first frame lands at 0) is what makes the
 * recorder's output timeline match real elapsed time regardless of that nominal rate.
 */
private fun encodeFramesInRange(
    grabber: FFmpegFrameGrabber,
    recorder: FFmpegFrameRecorder,
    requestedStartUs: Long,
    coveredEndUs: Long,
    // A frame [positionAtOrBeforeKeyframe] already grabbed while verifying its seek landed — fed
    // into this loop first so that successful verification doesn't also discard the very frame it
    // proved was usable.
    pregrabbedFrame: Frame?,
    // The encoder's frame time: a last frame the source shows for longer is written again one interval before [coveredEndUs].
    frameIntervalUs: Long,
    onFrameReadBeforeStart: () -> Unit,
): EncodedSpan? {
    var firstUs: Long? = null
    var lastUs = 0L
    var started = false
    // A copy of the last encoded picture (the grabber reuses its frame): one buffer, filled again for every frame.
    var held: Frame? = null
    var pending = pregrabbedFrame
    while (true) {
        checkInterrupted()
        val frame = pending ?: grabber.grabImage()
        pending = null
        if (frame == null || frame.timestamp >= coveredEndUs) break
        if (frame.timestamp >= requestedStartUs) {
            if (!started) {
                recorder.start()
                started = true
            }
            if (firstUs == null) firstUs = frame.timestamp
            lastUs = frame.timestamp
            recorder.timestamp = frame.timestamp - firstUs
            recorder.record(frame)
            held = copyPicture(frame, held)
        } else {
            onFrameReadBeforeStart()
        }
    }
    val first = firstUs
    val repeated = held
    // The source showed its last frame up to the covered end (a screen that did not change): so does the clip.
    if (first != null && repeated != null && coveredEndUs != Long.MAX_VALUE && lastUs + frameIntervalUs < coveredEndUs) {
        lastUs = coveredEndUs - frameIntervalUs
        recorder.timestamp = lastUs - first
        recorder.record(repeated)
    }
    if (started) recorder.stop()
    return first?.let { EncodedSpan(it, lastUs) }
}

/** [frame]'s picture copied into [into] when its buffer can hold it, else into a new copy of [frame]; null for a frame without one. */
private fun copyPicture(frame: Frame, into: Frame?): Frame? {
    val source = frame.image?.getOrNull(0) as? ByteBuffer ?: return null
    val target = into?.takeIf { held ->
        held.imageWidth == frame.imageWidth && held.imageHeight == frame.imageHeight && held.imageDepth == frame.imageDepth &&
            held.imageChannels == frame.imageChannels && held.imageStride == frame.imageStride &&
            (held.image?.getOrNull(0) as? ByteBuffer)?.capacity()?.let { it >= source.limit() } == true
    } ?: return frame.clone()
    val destination = target.image[0] as ByteBuffer
    destination.clear()
    destination.put(source.duplicate().apply { position(0) })
    destination.flip()
    target.timestamp = frame.timestamp
    return target
}

private data class ExportWindow(
    val actualStartUs: Long,
    val coveredEndUs: Long,
    val videoStreamIndex: Int,
    val hasAudio: Boolean,
    // Audio is the requested window's alone: it starts at the requested start even when the video starts at an earlier keyframe (or at a
    // covering frame that began before it), and stops at the requested end even when a covering video frame lasts past it.
    val audioStartUs: Long = actualStartUs,
    val audioEndUs: Long = coveredEndUs,
    // The start of the frame on screen at the requested start (the last video frame starting at or before it).
    val visibleStartUs: Long = actualStartUs,
    // The video packets the cut keeps, by their place in read (decode) order among the video stream's packets: every packet from the
    // start keyframe up to the last one the window selects, so a frame in the window that refers to a reference frame shown after it (a
    // B-frame) still decodes. Read order, not decode timestamps: Matroska may carry no DTS, and a PTS is not a place in decode order.
    val videoStartOrdinal: Long = 0L,
    val videoEndOrdinal: Long = Long.MAX_VALUE,
    // The kept frame shown last and how long it stays on screen (until the next frame in presentation order: a variable-frame-rate
    // capture writes a frame only when the screen changes, so its nominal packet duration can be far shorter). -1: leave as recorded.
    val lastFrameOrdinal: Long = -1L,
    val lastFrameDurationUs: Long = 0L,
    // A covering cut's frame shown last, whether or not [lastFrameOrdinal] changes how long it stays (-1: an ordinary cut).
    val shownLastOrdinal: Long = -1L,
)

/** File.length() is sampled once: bytes appended after this point are deliberately invisible. */
private fun copyCurrentPrefix(source: File, snapshot: File) {
    val prefixLength = source.length()
    if (prefixLength <= 0L) throw IOException("Capture video has no readable bytes: ${source.absolutePath}")
    FileChannel.open(source.toPath(), StandardOpenOption.READ).use { input ->
        FileChannel.open(snapshot.toPath(), StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { output ->
            val buffer = ByteBuffer.allocateDirect(COPY_BUFFER_BYTES)
            var remaining = prefixLength
            while (remaining > 0L) {
                checkInterrupted()
                buffer.clear()
                buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                buffer.flip()
                while (buffer.hasRemaining()) output.write(buffer)
                remaining -= read
            }
            if (remaining != 0L) {
                throw IOException("Capture video became shorter while its prefix was being snapshotted")
            }
            output.force(false)
        }
    }
}

/** Scans a static, already-copied snapshot file — used by [export]/[reencodeFromRequestedStart],
 * where the bytes [remux] reads must be exactly the bytes this scan saw. */
private fun scanWindow(
    snapshot: File,
    requestedStartMs: Long,
    requestedEndMs: Long,
    covering: Boolean = false,
    live: Boolean = false,
): ExportWindow = withInput(snapshot) { input -> scanWindow(input, snapshot.length(), requestedStartMs, requestedEndMs, covering, live) }

/**
 * The window of an ordinary cut the video wrote no whole frame for: the screen had stopped changing before it began, or the picture on
 * screen at its start stays past its end (scrcpy sends a packet only for a change), so that picture is what was on screen. The cut
 * starts at it and holds it, never past [requestedEndMs].
 */
private fun heldPictureWindow(snapshot: File, requestedStartMs: Long, requestedEndMs: Long): ExportWindow {
    val shown = scanWindow(snapshot, requestedStartMs, requestedEndMs, covering = true, live = true)
    val excessUs = shown.coveredEndUs - requestedEndMs * MILLIS_PER_SECOND
    // The picture stayed until a change after the window. A B-frame cut that must show a frame from after the end is left as it is.
    if (excessUs <= 0L || shown.lastFrameDurationUs <= excessUs) return shown
    // The shortened picture is written with the new length even where its own packet already reached the next change.
    return shown.copy(
        coveredEndUs = shown.coveredEndUs - excessUs,
        lastFrameOrdinal = shown.shownLastOrdinal,
        lastFrameDurationUs = shown.lastFrameDurationUs - excessUs,
    )
}

/**
 * Core scan, parameterized by an explicit [inputLength] rather than re-reading `File.length()`
 * internally: [coverageEndMs] calls this directly against the *live*, still-growing [source] file
 * (see that function's doc for why), where the length must be sampled exactly once up front and
 * reused for the whole scan — a second `File.length()` call partway through would race the writer.
 */
@Suppress("ThrowsCount")
private fun scanWindow(
    input: AVFormatContext,
    inputLength: Long,
    requestedStartMs: Long,
    requestedEndMs: Long,
    // A packet that starts in the window but ends after it counts too (it is on screen at the window's end): see exportCovering.
    covering: Boolean = false,
    // The recording is still being written: the frame it wrote last is still on screen (see FrameSelector).
    live: Boolean = false,
): ExportWindow {
    val videoStreamIndex = firstVideoStream(input)
    val hasAudio = (0 until input.nb_streams()).any { input.streams(it).codecpar().codec_type() == AVMEDIA_TYPE_AUDIO }
    val requestedStartUs = requestedStartMs * MILLIS_PER_SECOND
    val requestedEndUs = requestedEndMs * MILLIS_PER_SECOND
    var actualStartUs: Long? = null
    var startOrdinal = 0L
    var readableVideoPackets = 0L
    // Every video packet's place in read order, the ones without timestamps included: remux counts the same packets the same way.
    var ordinal = -1L
    val frames = FrameSelector(requestedStartUs, requestedEndUs, covering, live)
    // Frames are read in decode order, so a frame shown before the window's end can still follow one shown after it (B-frames): a few
    // packets past the end are read too, which also gives the frame on screen at the end the start of the one that replaces it.
    var readPastEnd = 0
    readPackets(input, inputLength) { packet ->
        if (packet.stream_index() != videoStreamIndex) return@readPackets
        ordinal++
        val stream = input.streams(videoStreamIndex)
        val startUs = packetTimestampUs(packet, stream) ?: return@readPackets
        readableVideoPackets++
        if ((packet.flags() and AV_PKT_FLAG_KEY) != 0) {
            // A later keyframe at or before the requested start supersedes any earlier one: starting earlier would include unneeded
            // video. Video may also start after the session's zero (another stream started first): then the first keyframe in the window.
            val current = actualStartUs
            if (startUs <= requestedStartUs || (current == null && startUs < requestedEndUs)) {
                actualStartUs = startUs
                startOrdinal = ordinal
                frames.reset()
                readPastEnd = 0
            }
        }
        val selectedStartUs = actualStartUs ?: return@readPackets
        // A frame shown before the start keyframe (an open GOP's leading B-frame) refers to the previous GOP: never kept.
        if (startUs < selectedStartUs || readPastEnd >= FRAMES_READ_PAST_WINDOW_END) return@readPackets
        frames.add(ordinal, startUs, packetEndUs(packet, stream, startUs))
        if (startUs >= requestedEndUs) readPastEnd++
    }
    if (readableVideoPackets == 0L) throw IOException("Capture snapshot contains no readable video packets")
    val actualStart = actualStartUs
        ?: throw IOException("Capture snapshot has no readable keyframe in the requested interval")
    // An ordinary scan selects nothing when the frame at its start keyframe stays on screen past the requested end.
    val selection = frames.selection() ?: throw NoFramesInWindow(framesEndUs = null)
    val visibleStartUs = maxOf(actualStart, frames.visibleStartUs)
    // A covering cut with nothing on screen inside the window (it starts after a finished video's last frame ended): earlier footage is
    // no clip of it. An ordinary scan reports where the frames end and leaves the rest to the caller (see heldPictureWindow).
    if (selection.coveredEndUs <= actualStart || (covering && selection.coveredEndUs <= requestedStartUs)) {
        throw NoFramesInWindow(selection.coveredEndUs)
    }
    return ExportWindow(
        actualStart,
        selection.coveredEndUs,
        videoStreamIndex,
        hasAudio,
        audioStartUs = maxOf(actualStart, requestedStartUs),
        audioEndUs = minOf(selection.coveredEndUs, requestedEndUs),
        visibleStartUs = visibleStartUs,
        videoStartOrdinal = startOrdinal,
        videoEndOrdinal = selection.endOrdinal,
        lastFrameOrdinal = selection.lastFrameOrdinal,
        lastFrameDurationUs = selection.lastFrameDurationUs,
        shownLastOrdinal = selection.shownLastOrdinal,
    )
}

private class FrameSelection(
    val endOrdinal: Long,
    val coveredEndUs: Long,
    val lastFrameOrdinal: Long,
    val lastFrameDurationUs: Long,
    val shownLastOrdinal: Long = -1L,
)

/**
 * A scan with no whole frame inside the window. [framesEndUs] is where the frames it selected end (null: it selected none, as the frame
 * at its start lasts past the window). The message is the one CaptureArchive reads as "no usable video for this range".
 */
private class NoFramesInWindow(val framesEndUs: Long?) : IOException("Capture snapshot contains no complete video in the requested interval")

/**
 * Chooses, frame by frame in read order, what a cut ending at [requestedEndUs] keeps: every packet in read order up to the last one it
 * selects, and what that shows. It keeps a few numbers, never the frames, so a window of any length costs the same memory.
 *
 * A covering cut selects every frame that starts before the end and keeps the reference frames they need even when those are shown
 * after it (the cut then shows them too, and says so). Each frame stays on screen until the next one in presentation order replaces it,
 * so its covered end is the start of the first frame read that starts at or after the end; with none, the frame shown last ends where
 * its packet says, except in a [live] recording, where it is still on screen and so lasts at least to the requested end.
 *
 * An ordinary cut never shows anything after the end: it stops before the first packet in read order that is shown, or lasts, past it,
 * so a B-frame whose reference frame lies past the end is left out rather than kept with it.
 */
private class FrameSelector(
    private val requestedStartUs: Long,
    private val requestedEndUs: Long,
    private val covering: Boolean,
    private val live: Boolean,
) {
    // The start of the frame on screen at the requested start: the latest start at or before it.
    var visibleStartUs = Long.MIN_VALUE
        private set
    private var endOrdinal = -1L
    private var stopped = false
    private var nominalCoveredEndUs = Long.MIN_VALUE

    // The selected frame shown last (the first one read with the latest start) and the latest nominal end among frames sharing that start.
    private var shownLastOrdinal = -1L
    private var shownLastStartUs = Long.MIN_VALUE
    private var shownLastEndUs = Long.MIN_VALUE
    private var shownLastTiedEndUs = Long.MIN_VALUE

    // Covering: the frames read that start at or after the end, at most FRAMES_READ_PAST_WINDOW_END of them (the scan reads no more). One
    // read before the last selected frame is a reference frame the cut keeps, so the cut shows it too; the earliest start among them
    // replaces the frame shown last.
    private var pastEndCount = 0
    private val pastEndOrdinals = LongArray(FRAMES_READ_PAST_WINDOW_END)
    private val pastEndStarts = LongArray(FRAMES_READ_PAST_WINDOW_END)
    private val pastEndEnds = LongArray(FRAMES_READ_PAST_WINDOW_END)

    /** Forgets every frame so far: a later keyframe became the cut's start. */
    fun reset() {
        visibleStartUs = Long.MIN_VALUE
        endOrdinal = -1L
        stopped = false
        nominalCoveredEndUs = Long.MIN_VALUE
        shownLastOrdinal = -1L
        shownLastStartUs = Long.MIN_VALUE
        shownLastEndUs = Long.MIN_VALUE
        shownLastTiedEndUs = Long.MIN_VALUE
        pastEndCount = 0
    }

    fun add(ordinal: Long, startUs: Long, endUs: Long) {
        if (startUs <= requestedStartUs) visibleStartUs = maxOf(visibleStartUs, startUs)
        if (stopped) return
        val inWindow = startUs < requestedEndUs
        if (covering) {
            if (!inWindow) {
                if (pastEndCount < pastEndOrdinals.size) {
                    pastEndOrdinals[pastEndCount] = ordinal
                    pastEndStarts[pastEndCount] = startUs
                    pastEndEnds[pastEndCount] = endUs
                    pastEndCount++
                }
                return
            }
        } else if (!inWindow || endUs > requestedEndUs) {
            stopped = true
            return
        }
        endOrdinal = ordinal
        nominalCoveredEndUs = maxOf(nominalCoveredEndUs, endUs)
        when {
            startUs > shownLastStartUs -> {
                shownLastOrdinal = ordinal
                shownLastStartUs = startUs
                shownLastEndUs = endUs
                shownLastTiedEndUs = endUs
            }
            startUs == shownLastStartUs -> shownLastTiedEndUs = maxOf(shownLastTiedEndUs, endUs)
        }
    }

    /** What the frames added since the last [reset] select; null when none is. */
    fun selection(): FrameSelection? {
        if (endOrdinal < 0) return null
        if (!covering) return FrameSelection(endOrdinal, nominalCoveredEndUs, lastFrameOrdinal = -1L, lastFrameDurationUs = 0L)
        // The frame the clip shows last: the selected one, or a reference frame past the end that the kept packets include.
        var lastOrdinal = shownLastOrdinal
        var lastStartUs = shownLastStartUs
        var lastEndUs = shownLastEndUs
        var lastTiedEndUs = shownLastTiedEndUs
        for (index in 0 until pastEndCount) {
            if (pastEndOrdinals[index] > endOrdinal) continue
            when {
                pastEndStarts[index] > lastStartUs -> {
                    lastOrdinal = pastEndOrdinals[index]
                    lastStartUs = pastEndStarts[index]
                    lastEndUs = pastEndEnds[index]
                    lastTiedEndUs = pastEndEnds[index]
                }
                pastEndStarts[index] == lastStartUs -> lastTiedEndUs = maxOf(lastTiedEndUs, pastEndEnds[index])
            }
        }
        var nextStartUs = Long.MAX_VALUE
        for (index in 0 until pastEndCount) if (pastEndStarts[index] > lastStartUs) nextStartUs = minOf(nextStartUs, pastEndStarts[index])
        val replacedAtUs = when {
            nextStartUs != Long.MAX_VALUE -> nextStartUs
            // Still recording: the frame written last is still on screen, at least to the requested end.
            live -> maxOf(lastTiedEndUs, requestedEndUs)
            else -> lastTiedEndUs
        }
        return FrameSelection(
            endOrdinal = endOrdinal,
            coveredEndUs = replacedAtUs,
            lastFrameOrdinal = if (replacedAtUs > lastEndUs) lastOrdinal else -1L,
            lastFrameDurationUs = replacedAtUs - lastStartUs,
            shownLastOrdinal = lastOrdinal,
        )
    }
}

private fun remux(snapshot: File, staging: File, window: ExportWindow, mp4: Boolean) {
    withInput(snapshot) { input ->
        val outputPointer = PointerPointer<Pointer>(1)
        outputPointer.put(null as Pointer?)
        var output: AVFormatContext? = null
        var outputOpened = false
        var headerWritten = false
        var headerOptions: AVDictionary? = null
        try {
            BytePointer(muxFormatFor(mp4)).use { formatName ->
                BytePointer(staging.absolutePath).use { destinationName ->
                    ffmpegCheck(
                        avformat_alloc_output_context2(outputPointer, null, formatName, destinationName),
                        "allocate ${muxFormatFor(mp4)} output",
                    )
                }
            }
            output = AVFormatContext(outputPointer.get())
            if (output.isNull) throw IOException("FFmpeg did not allocate an output context")
            val context = output
            val streamMap = copyStreams(input, context)
            if ((context.oformat().flags() and AVFMT_NOFILE) == 0) {
                openOutputIo(context, staging)
                outputOpened = true
            }
            copyMetadata(input.metadata(), "copy container metadata") { context.metadata(it) }
            // MP4 export (archive v3): +faststart moves the moov atom to the front of the file — see
            // configureReencodeRecorder's matching comment for why that's worth doing on every
            // export (this is the exact-start reencode path's raw-AVFormatContext sibling; both
            // write paths need it, not just one).
            if (mp4) {
                headerOptions = AVDictionary(null).also { av_dict_set(it, "movflags", "faststart", 0) }
            }
            ffmpegCheck(avformat_write_header(context, headerOptions), "write export header")
            headerWritten = true

            // The video packets' place in read order, counted exactly as scanWindow counted them on the same bytes.
            var videoOrdinal = -1L
            readPackets(input, snapshot.length()) { packet ->
                val video = packet.stream_index() == window.videoStreamIndex
                if (video) videoOrdinal++
                writeWindowPacket(input, context, streamMap, packet, if (video) videoOrdinal else null, window)
            }
            checkInterrupted()
            val trailerResult = av_write_trailer(context)
            headerWritten = false
            ffmpegCheck(trailerResult, "finalize export")
        } finally {
            val context = output
            if (headerWritten && context != null) runCatching { av_write_trailer(context) }
            if (outputOpened && context != null) closeOutputIo(context)
            if (context != null && !context.isNull) avformat_free_context(context)
            headerOptions?.let { if (!it.isNull) av_dict_free(it) }
            outputPointer.close()
        }
    }
}

private fun openOutputIo(output: AVFormatContext, destination: File) {
    val ioPointer = PointerPointer<Pointer>(1)
    try {
        ioPointer.put(null as Pointer?)
        BytePointer(destination.absolutePath).use { destinationName ->
            ffmpegCheck(avio_open(ioPointer, destinationName, AVIO_FLAG_WRITE), "open export output")
        }
        val io = AVIOContext(ioPointer.get())
        if (io.isNull) throw IOException("FFmpeg did not allocate export output I/O")
        output.pb(io)
    } finally {
        ioPointer.close()
    }
}

private fun closeOutputIo(output: AVFormatContext) {
    val io = output.pb() ?: return
    if (io.isNull) return
    val ioPointer = PointerPointer<Pointer>(1)
    try {
        ioPointer.put(io)
        avio_closep(ioPointer)
        output.pb(null)
    } finally {
        ioPointer.close()
    }
}

/** Copies into a real native pointer slot, then transfers ownership to the format context. */
private fun copyMetadata(source: AVDictionary?, operation: String, install: (AVDictionary) -> Unit) {
    if (source == null || source.isNull) return
    val destination = PointerPointer<Pointer>(1)
    try {
        destination.put(null as Pointer?)
        ffmpegCheck(av_dict_copy(destination, source, 0), operation)
        val copy = AVDictionary(destination.get())
        if (!copy.isNull) install(copy)
    } finally {
        destination.close()
    }
}

private fun copyStreams(input: AVFormatContext, output: AVFormatContext): IntArray {
    val mapping = IntArray(input.nb_streams()) { -1 }
    repeat(input.nb_streams()) { index ->
        checkInterrupted()
        val inputStream = input.streams(index)
        val outputStream = avformat_new_stream(output, null)
        if (outputStream == null || outputStream.isNull) throw IOException("FFmpeg could not allocate output stream $index")
        ffmpegCheck(avcodec_parameters_copy(outputStream.codecpar(), inputStream.codecpar()), "copy stream $index codec")
        outputStream.id(inputStream.id())
        outputStream.disposition(inputStream.disposition())
        outputStream.time_base().num(inputStream.time_base().num()).den(inputStream.time_base().den())
        outputStream.avg_frame_rate().num(inputStream.avg_frame_rate().num()).den(inputStream.avg_frame_rate().den())
        outputStream.r_frame_rate().num(inputStream.r_frame_rate().num()).den(inputStream.r_frame_rate().den())
        outputStream.sample_aspect_ratio()
            .num(inputStream.sample_aspect_ratio().num())
            .den(inputStream.sample_aspect_ratio().den())
        copyMetadata(inputStream.metadata(), "copy stream $index metadata") { outputStream.metadata(it) }
        mapping[index] = outputStream.index()
    }
    return mapping
}

/** Writes [packet] to [output] when the cut keeps it ([packetIsInWindow]); [videoOrdinal] as there. */
@Suppress("LongParameterList")
private fun writeWindowPacket(
    input: AVFormatContext,
    output: AVFormatContext,
    streamMap: IntArray,
    packet: AVPacket,
    videoOrdinal: Long?,
    window: ExportWindow,
) {
    val inputIndex = packet.stream_index()
    val outputIndex = streamMap[inputIndex]
    if (outputIndex < 0) return
    val inputStream = input.streams(inputIndex)
    if (!packetIsInWindow(packet, inputStream, videoOrdinal, window)) return
    // The last frame shown stays on screen until the next one would have replaced it (see ExportWindow.lastFrameOrdinal).
    if (videoOrdinal != null && videoOrdinal == window.lastFrameOrdinal) packet.duration(microsToTicks(window.lastFrameDurationUs, inputStream))
    val outputStream = output.streams(outputIndex)
    rebasePacket(packet, inputStream, outputStream, window.actualStartUs)
    packet.stream_index(outputIndex).pos(-1L)
    ffmpegCheck(av_interleaved_write_frame(output, packet), "write export packet")
}

/** [videoOrdinal]: the packet's place in read order among the cut's video packets, or null for any other stream's packet. */
private fun packetIsInWindow(
    packet: AVPacket,
    stream: AVStream,
    videoOrdinal: Long?,
    window: ExportWindow,
): Boolean {
    val startUs = packetTimestampUs(packet, stream) ?: return false
    val endUs = packetEndUs(packet, stream, startUs)
    return if (videoOrdinal != null) {
        // In read order from the start keyframe up to the last packet the window selected (its reference frames included, see ExportWindow).
        startUs >= window.actualStartUs && videoOrdinal in window.videoStartOrdinal..window.videoEndOrdinal
    } else {
        // Only audio heard wholly inside the requested window: a packet across either edge would carry sound from outside it.
        startUs >= window.audioStartUs && endUs <= window.audioEndUs
    }
}

private fun rebasePacket(packet: AVPacket, input: AVStream, output: AVStream, startUs: Long) {
    val offset = microsToTicks(startUs, input)
    if (packet.pts() != AV_NOPTS_VALUE) packet.pts(packet.pts() - offset)
    if (packet.dts() != AV_NOPTS_VALUE) packet.dts(packet.dts() - offset)
    av_packet_rescale_ts(packet, input.time_base(), output.time_base())
}

private fun firstVideoStream(input: AVFormatContext): Int {
    repeat(input.nb_streams()) { index ->
        if (input.streams(index).codecpar().codec_type() == AVMEDIA_TYPE_VIDEO) return index
    }
    throw IOException("Capture snapshot contains no video stream")
}

private fun <T> withInput(file: File, block: (AVFormatContext) -> T): T {
    checkInterrupted()
    return withGuardedFormatInput(file) { input ->
        val infoResult = avformat_find_stream_info(input, NO_FORMAT_OPTIONS)
        if (infoResult < 0 && input.nb_streams() == 0) ffmpegCheck(infoResult, "read capture stream information")
        block(input)
    }
}

/** Truncated live tails may end as INVALIDDATA only after the demuxer consumed the physical EOF. */
private inline fun readPackets(input: AVFormatContext, inputLength: Long, consume: (AVPacket) -> Unit) {
    val packet = org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc()
        ?: throw IOException("FFmpeg could not allocate a packet")
    var packetsRead = 0L
    try {
        while (true) {
            checkInterrupted()
            val result = av_read_frame(input, packet)
            if (result < 0) {
                val inputEndedMidElement = result == AVERROR_INVALIDDATA &&
                    packetsRead > 0L && atPhysicalEof(input, inputLength)
                if (result == AVERROR_EOF || inputEndedMidElement) break
                ffmpegCheck(result, "read capture packet")
            }
            consume(packet)
            packetsRead++
            av_packet_unref(packet)
        }
    } finally {
        av_packet_unref(packet)
        av_packet_free(packet)
    }
}

/**
 * `AVIOContext.pos` points after the buffered data. Subtract unread bytes so corrupt data that
 * happens to share a read-ahead buffer with EOF remains an error instead of looking like a live
 * recording's incomplete final element.
 */
private fun atPhysicalEof(input: AVFormatContext, inputLength: Long): Boolean {
    val io = input.pb()
    if (io.isNull || io.eof_reached() == 0) return false
    val unreadBytes = (io.buf_end().address() - io.buf_ptr().address()).coerceAtLeast(0L)
    return io.pos() - unreadBytes >= inputLength
}

private fun packetTimestampUs(packet: AVPacket, stream: AVStream): Long? {
    val timestamp = if (packet.pts() != AV_NOPTS_VALUE) packet.pts() else packet.dts()
    if (timestamp == AV_NOPTS_VALUE || stream.time_base().den() == 0) return null
    return ticksToMicros(timestamp, stream)
}

private fun packetEndUs(packet: AVPacket, stream: AVStream, startUs: Long): Long {
    if (packet.duration() <= 0L) return startUs
    return startUs + ticksToMicros(packet.duration(), stream).coerceAtLeast(0L)
}

private fun ticksToMicros(ticks: Long, stream: AVStream): Long =
    (ticks.toDouble() * stream.time_base().num() * MICROS_PER_SECOND / stream.time_base().den()).toLong()

private fun microsToTicks(micros: Long, stream: AVStream): Long =
    (micros.toDouble() * stream.time_base().den() / (stream.time_base().num() * MICROS_PER_SECOND)).toLong()

private fun checkInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Video export interrupted")
}

private fun ffmpegCheck(result: Int, operation: String) {
    if (result >= 0) return
    val buffer = BytePointer(FFMPEG_ERROR_BUFFER_BYTES)
    try {
        av_strerror(result, buffer, FFMPEG_ERROR_BUFFER_BYTES)
        throw IOException("Could not $operation: ${buffer.string}")
    } finally {
        buffer.close()
    }
}

private fun replaceDestination(staging: File, destination: File) {
    try {
        Files.move(
            staging.toPath(),
            destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}
