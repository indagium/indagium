package com.indagium.video

import com.indagium.debug.AppLogger
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVFormatContext.AVFMT_FLAG_CUSTOM_IO
import org.bytedeco.ffmpeg.avformat.AVIOContext
import org.bytedeco.ffmpeg.avformat.Read_packet_Pointer_BytePointer_int
import org.bytedeco.ffmpeg.avformat.Seek_Pointer_long_int
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.global.avcodec.av_codec_is_decoder
import org.bytedeco.ffmpeg.global.avcodec.av_codec_iterate
import org.bytedeco.ffmpeg.global.avformat.AVSEEK_FORCE
import org.bytedeco.ffmpeg.global.avformat.AVSEEK_SIZE
import org.bytedeco.ffmpeg.global.avformat.avformat_alloc_context
import org.bytedeco.ffmpeg.global.avformat.avformat_close_input
import org.bytedeco.ffmpeg.global.avformat.avformat_open_input
import org.bytedeco.ffmpeg.global.avformat.avio_alloc_context
import org.bytedeco.ffmpeg.global.avformat.avio_context_free
import org.bytedeco.ffmpeg.global.avutil.AVERROR_EOF
import org.bytedeco.ffmpeg.global.avutil.av_dict_free
import org.bytedeco.ffmpeg.global.avutil.av_dict_set
import org.bytedeco.ffmpeg.global.avutil.av_free
import org.bytedeco.ffmpeg.global.avutil.av_malloc
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import org.bytedeco.javacpp.PointerPointer
import org.bytedeco.javacv.FFmpegFrameGrabber
import java.io.File
import java.io.IOException
import java.io.InputStream

// The decoders FFmpeg may open on a file or stream Indagium reads. The bundled FFmpeg has hundreds, many for rare formats, and a
// crafted file (an AVI is enough) can ask for any of them; several have known memory-safety flaws. These cover what phones,
// screen recorders, cameras and Indagium's own captures write: H.264, H.265, AV1, VP8/VP9, MPEG-4 Part 2 and Motion JPEG
// video; AAC, Opus, MP3, FLAC, Vorbis, AMR and plain PCM sound. Both FFmpeg's own decoder and the library one are listed where
// the build has both, because FFmpeg (not Indagium) picks which one opens a stream. A video whose sound needs another decoder
// still plays, silently ([startWithSilentFallback]); one whose picture does fails to open.
internal val ALLOWED_FFMPEG_DECODERS: Set<String> = setOf(
    "h264", "libopenh264", "hevc", "av1", "libaom-av1", "libdav1d", "vp8", "libvpx", "vp9", "libvpx-vp9", "mpeg4", "mjpeg",
    "aac", "aac_fixed", "opus", "libopus", "mp3float", "mp3", "flac", "vorbis", "libvorbis",
    "amrnb", "amrwb", "libopencore_amrnb", "libopencore_amrwb",
    "pcm_s16le", "pcm_s16be", "pcm_s24le", "pcm_s24be", "pcm_s32le", "pcm_s32be", "pcm_f32le", "pcm_f32be", "pcm_u8",
    "pcm_alaw", "pcm_mulaw",
)

// Decoders that must stay out even if someone adds them to the list above: each has a known memory-safety flaw in the bundled
// FFmpeg that a crafted file can reach, and none is used by a phone, screen or capture recording:
// - magicyuv: CVE-2026-8461 ("PixelSmash"), fixed in FFmpeg 8.0.3 / 8.1.2;
// - tdsc: CVE-2026-65703, affects FFmpeg up to 8.1.2;
// - cfhd (CineForm HD): CVE-2026-70632, fixed only in FFmpeg 9.0.
internal val BLOCKED_FFMPEG_DECODERS: Set<String> = setOf("magicyuv", "tdsc", "cfhd")

private const val CODEC_WHITELIST_OPTION = "codec_whitelist"
private const val FORMAT_WHITELIST_OPTION = "format_whitelist"
private const val PROTOCOL_WHITELIST_OPTION = "protocol_whitelist"

// The demuxers FFmpeg may use on a video file. FFmpeg picks the demuxer from the content, not the file name, so without this
// list a file named .mp4 could open any of the library's hundreds of demuxers, including rarely used ones with known
// memory-safety flaws. These cover every extension Indagium plays (VIDEO_FILE_EXTENSIONS), every recording it makes, and the
// raw H.264/H.265 streams Android tooling sometimes writes (even named .mp4; VideoPlayerController's duration scan handles
// them). A name matches a demuxer whose comma-separated name list contains it: "mov" is FFmpeg's "mov,mp4,m4a,3gp,3g2,mj2"
// demuxer (mp4, m4v, mov) and "matroska" its "matroska,webm" one (mkv, webm).
internal val VIDEO_FILE_FFMPEG_FORMATS: Set<String> = setOf("mov", "matroska", "avi", "h264", "hevc")
private val FORMATS_WITHOUT_MOV = VIDEO_FILE_FFMPEG_FORMATS - "mov"
private const val GUARDED_AVIO_BUFFER_BYTES = 32 * 1024
private const val AVERROR_IO = -5

// The raw streams the embedded mirror reads from scrcpy, which it names itself (JavaCvH264Decoder): H.264, H.265 and AV1 OBUs.
internal val MIRROR_FFMPEG_FORMATS: Set<String> = setOf("h264", "hevc", "obu")

// Every input is a local file, or an InputStream that JavaCV reads through its own I/O, so no demuxer may open a URL or
// any other protocol (an HLS or concat playlist, say).
private const val ALLOWED_FFMPEG_PROTOCOLS = "file"

// codec_whitelist names the decoders that may be opened: the allowed ones the loaded libavcodec has (the builds differ by OS).
private val allowedDecoders: String by lazy {
    awaitFfmpegNatives()
    val names = ArrayList<String>()
    val opaque = PointerPointer<Pointer>(1L)
    try {
        opaque.put(0L, null as Pointer?)
        var codec = av_codec_iterate(opaque)
        while (codec != null && !codec.isNull) {
            val name = codec.name()?.string
            if (av_codec_is_decoder(codec) != 0 && name in ALLOWED_FFMPEG_DECODERS && name !in BLOCKED_FFMPEG_DECODERS) {
                names += requireNotNull(name)
            }
            codec = av_codec_iterate(opaque)
        }
    } finally {
        opaque.close()
    }
    check(names.isNotEmpty()) { "FFmpeg has none of the allowed decoders" }
    names.distinct().joinToString(",")
}

/** The `codec_whitelist` value Indagium opens every input with: the [ALLOWED_FFMPEG_DECODERS] the loaded FFmpeg has. */
internal fun allowedFfmpegDecoders(): String = allowedDecoders

/**
 * Lets this grabber open only the [ALLOWED_FFMPEG_DECODERS]: as a format option for the decoders libavformat opens while
 * probing the streams (`avformat_find_stream_info`), and as a video and audio option for the decoders JavaCV opens itself
 * (`avcodec_open2`). Also lets libavformat use only the demuxers in [formats] and only the `file` protocol. A file that needs
 * another decoder, demuxer or protocol then fails to open with FFmpeg's own error instead of being read.
 */
private fun FFmpegFrameGrabber.withDecoderGuard(formats: Set<String>): FFmpegFrameGrabber = apply {
    val allowed = allowedFfmpegDecoders()
    setOption(CODEC_WHITELIST_OPTION, allowed)
    setOption(FORMAT_WHITELIST_OPTION, formats.joinToString(","))
    setOption(PROTOCOL_WHITELIST_OPTION, ALLOWED_FFMPEG_PROTOCOLS)
    if ("mov" in formats) MOV_INPUT_OPTIONS.forEach { (key, value) -> setOption(key, value) }
    setVideoOption(CODEC_WHITELIST_OPTION, allowed)
    setAudioOption(CODEC_WHITELIST_OPTION, allowed)
}

// The only way production code makes an FFmpegFrameGrabber (FfmpegDecoderGuardTest checks that): every one is guarded.

/** A guarded grabber on the video file at [path]. Call [awaitFfmpegNatives] first, off the UI thread. */
internal fun guardedFrameGrabber(path: String): FFmpegFrameGrabber =
    if (needsGuardedMovInput(File(path))) GuardedMovGrabber(GuardedMovInput(File(path))).withDecoderGuard(VIDEO_FILE_FFMPEG_FORMATS)
    else FFmpegFrameGrabber(path).withDecoderGuard(FORMATS_WITHOUT_MOV)

/** A guarded grabber on [file]. Call [awaitFfmpegNatives] first, off the UI thread. */
internal fun guardedFrameGrabber(file: File): FFmpegFrameGrabber = guardedFrameGrabber(file.absolutePath)

// JavaCV's seek callback uses reset()/skip(). Our file-backed stream can seek past 2 GiB without caching the stream.
private class GuardedMovGrabber(private val source: GuardedMovInput) : FFmpegFrameGrabber(source, 1) {
    override fun start(findStreamInfo: Boolean) {
        source.validate()
        super.start(findStreamInfo)
    }

    @Synchronized
    override fun releaseUnsafe() {
        try {
            super.releaseUnsafe()
        } finally {
            forgetReleasedFrameGrabberInput(source)
            source.close()
        }
    }
}

// Keep the native parser on the validated box layout and segment indexes.
private val MOV_INPUT_OPTIONS = mapOf("enable_drefs" to "0", "strict" to "strict", "use_mfra_for" to "0")

/** JavaCV can lose the map key when a failed native open clears the format context's address. */
internal fun forgetReleasedFrameGrabberInput(input: InputStream) {
    runCatching {
        val field = FFmpegFrameGrabber::class.java.getDeclaredField("inputStreams").apply { isAccessible = true }
        val streams = field.get(null) as MutableMap<*, *>
        synchronized(streams) { streams.values.removeIf { it === input } }
    }
}

/**
 * A guarded grabber on [input] (see JavaCV's `FFmpegFrameGrabber(InputStream, Int)`) that may use only the demuxers in
 * [formats]. Call [awaitFfmpegNatives] first.
 */
internal fun guardedFrameGrabber(
    input: InputStream,
    maximumSize: Int,
    formats: Set<String> = VIDEO_FILE_FFMPEG_FORMATS,
): FFmpegFrameGrabber = FFmpegFrameGrabber(input, maximumSize).withDecoderGuard(formats - "mov")

/**
 * Opens a video through libavformat and keeps the guard active through probing, seeks and packet reads.
 */
internal fun <T> withGuardedFormatInput(file: File, block: (AVFormatContext) -> T): T {
    awaitFfmpegNatives()
    return if (needsGuardedMovInput(file)) {
        withGuardedMovIo(file) { io -> openFormat("indagium-guarded-input:", io, VIDEO_FILE_FFMPEG_FORMATS, block) }
    } else {
        openFormat(file.absolutePath, null, FORMATS_WITHOUT_MOV, block)
    }
}

private fun <T> openFormat(path: String, io: AVIOContext?, formats: Set<String>, block: (AVFormatContext) -> T): T {
    PointerPointer<Pointer>(1L).use { context ->
        val input = io?.let {
            avformat_alloc_context()?.takeUnless { it.isNull }?.apply { pb(it).flags(flags() or AVFMT_FLAG_CUSTOM_IO) }
                ?: throw IOException("FFmpeg could not allocate a video input context.")
        }
        context.put(0L, input)
        PointerPointer<AVDictionary>(1L).use { options ->
            options.put(0L, null as Pointer?)
            try {
                setDictionaryOption(options, CODEC_WHITELIST_OPTION, allowedFfmpegDecoders())
                setDictionaryOption(options, FORMAT_WHITELIST_OPTION, formats.joinToString(","))
                setDictionaryOption(options, PROTOCOL_WHITELIST_OPTION, ALLOWED_FFMPEG_PROTOCOLS)
                if (io != null) MOV_INPUT_OPTIONS.forEach { (key, value) -> setDictionaryOption(options, key, value) }
                val result = BytePointer(path).use { avformat_open_input(context, it, null, options) }
                if (result < 0) throw IOException("FFmpeg could not open the video (error $result).")
                try {
                    return block(AVFormatContext(context.get()))
                } finally {
                    avformat_close_input(context)
                }
            } finally {
                av_dict_free(options)
            }
        }
    }
}

private fun <T> withGuardedMovIo(file: File, block: (AVIOContext) -> T): T = GuardedMovInput(file).use { input ->
    input.validate()
    MovReadCallback(input).use { read ->
        MovSeekCallback(input).use { seek ->
            val buffer = BytePointer(av_malloc(GUARDED_AVIO_BUFFER_BYTES.toLong()))
            if (buffer.isNull) throw IOException("FFmpeg could not allocate a video input buffer.")
            val io = avio_alloc_context(buffer, GUARDED_AVIO_BUFFER_BYTES, 0, null, read, null, seek)
            if (io == null || io.isNull) {
                av_free(buffer)
                throw IOException("FFmpeg could not allocate a video reader.")
            }
            try {
                block(io)
            } finally {
                av_free(io.buffer())
                io.buffer(null)
                avio_context_free(io)
                input.throwIfBlocked()
            }
        }
    }
}

private class MovReadCallback(private val input: GuardedMovInput) : Read_packet_Pointer_BytePointer_int() {
    private val buffer = ByteArray(GUARDED_AVIO_BUFFER_BYTES)

    override fun call(opaque: Pointer?, destination: BytePointer, size: Int): Int = try {
        val count = input.read(buffer, 0, minOf(size, buffer.size))
        if (count < 0) {
            AVERROR_EOF()
        } else {
            destination.put(buffer, 0, count)
            count
        }
    } catch (_: IOException) {
        AVERROR_IO
    }
}

private class MovSeekCallback(private val input: GuardedMovInput) : Seek_Pointer_long_int() {
    override fun call(opaque: Pointer?, offset: Long, whence: Int): Long = runCatching {
        when (whence and AVSEEK_FORCE.inv()) {
            AVSEEK_SIZE -> input.size
            0 -> input.seek(offset)
            1 -> input.seek(Math.addExact(input.offset, offset))
            2 -> input.seek(Math.addExact(input.size, offset))
            else -> -1L
        }
    }.getOrDefault(-1L)
}

private fun setDictionaryOption(options: PointerPointer<AVDictionary>, key: String, value: String) {
    BytePointer(key).use { k -> BytePointer(value).use { v -> av_dict_set(options, k, v, 0) } }
}

/**
 * [FFmpegFrameGrabber.start], except that a video whose sound track needs a decoder outside [ALLOWED_FFMPEG_DECODERS] opens
 * without its sound instead of not at all: JavaCV fails the whole start when it cannot open the audio decoder. Any other
 * failure, a refused video decoder included, is rethrown.
 */
internal fun FFmpegFrameGrabber.startWithSilentFallback() {
    try {
        start()
    } catch (e: FFmpegFrameGrabber.Exception) {
        if (!e.isAudioDecoderFailure()) throw e
        AppLogger.warn("video", "opening the video without sound: ${e.message}")
        runCatching { release() }
        openNoAudio()
        start()
    }
}

/** Whether [this] start failure is the audio decoder being refused (the guard, or an unsupported format): the picture may still open. */
internal fun Exception.isAudioDecoderFailure(): Boolean {
    if (this !is FFmpegFrameGrabber.Exception) return false
    val text = message ?: return false
    return "Could not open audio codec" in text || "Unsupported audio format" in text
}

/** Makes [this] grabber open no audio stream: JavaCV takes the audio stream whose index matches, and no stream has this one. */
internal fun FFmpegFrameGrabber.openNoAudio() {
    audioStream = Int.MAX_VALUE
}

/** Whether the decoder, demuxer and protocol restrictions are on [context]. */
internal fun hasDecoderGuard(context: AVFormatContext): Boolean =
    context.codec_whitelist()?.string == allowedFfmpegDecoders() &&
        context.format_whitelist()?.string in setOf(VIDEO_FILE_FFMPEG_FORMATS.joinToString(","), FORMATS_WITHOUT_MOV.joinToString(",")) &&
        context.protocol_whitelist()?.string == ALLOWED_FFMPEG_PROTOCOLS
