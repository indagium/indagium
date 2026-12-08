package com.indagium.video

import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.global.avcodec.av_codec_is_decoder
import org.bytedeco.ffmpeg.global.avcodec.av_codec_iterate
import org.bytedeco.ffmpeg.global.avformat.avformat_open_input
import org.bytedeco.ffmpeg.global.avutil.av_dict_free
import org.bytedeco.ffmpeg.global.avutil.av_dict_set
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import org.bytedeco.javacpp.PointerPointer
import org.bytedeco.javacv.FFmpegFrameGrabber
import java.io.File
import java.io.InputStream

// Decoders FFmpeg must never open on a file or stream Indagium reads. Each has a known memory-safety flaw in the bundled FFmpeg
// that a crafted file (an AVI is enough) can reach, and none is used by a phone, screen or capture recording:
// - magicyuv: CVE-2026-8461 ("PixelSmash"), fixed in FFmpeg 8.0.3 / 8.1.2;
// - tdsc: CVE-2026-65703, affects FFmpeg up to 8.1.2;
// - cfhd (CineForm HD): CVE-2026-70632, fixed only in FFmpeg 9.0.
// Keep a decoder here until every bundled FFmpeg build has the fix and the build is upgraded.
internal val BLOCKED_FFMPEG_DECODERS: Set<String> = setOf("magicyuv", "tdsc", "cfhd")

private const val CODEC_WHITELIST_OPTION = "codec_whitelist"

// FFmpeg has no deny list, only codec_whitelist: the decoders that may be opened. This is every decoder the loaded
// libavcodec has, minus the blocked ones, so nothing else Indagium plays changes.
private val allowedDecoders: String by lazy {
    awaitFfmpegNatives()
    val names = ArrayList<String>()
    val opaque = PointerPointer<Pointer>(1L)
    try {
        opaque.put(0L, null as Pointer?)
        var codec = av_codec_iterate(opaque)
        while (codec != null && !codec.isNull) {
            val name = codec.name()?.string
            if (av_codec_is_decoder(codec) != 0 && name != null && name !in BLOCKED_FFMPEG_DECODERS) names += name
            codec = av_codec_iterate(opaque)
        }
    } finally {
        opaque.close()
    }
    check(names.isNotEmpty()) { "FFmpeg reported no decoders" }
    names.distinct().joinToString(",")
}

/** The `codec_whitelist` value Indagium opens every input with: all decoders of the loaded FFmpeg except [BLOCKED_FFMPEG_DECODERS]. */
internal fun allowedFfmpegDecoders(): String = allowedDecoders

/**
 * Keeps [BLOCKED_FFMPEG_DECODERS] out of this grabber: as a format option for the decoders libavformat opens while probing the
 * streams (`avformat_find_stream_info`), and as a video and audio option for the decoders JavaCV opens itself (`avcodec_open2`). A
 * file that needs a blocked decoder then fails to open with FFmpeg's own error instead of being decoded.
 */
internal fun FFmpegFrameGrabber.withDecoderGuard(): FFmpegFrameGrabber = apply {
    val allowed = allowedFfmpegDecoders()
    setOption(CODEC_WHITELIST_OPTION, allowed)
    setVideoOption(CODEC_WHITELIST_OPTION, allowed)
    setAudioOption(CODEC_WHITELIST_OPTION, allowed)
}

// The only way production code makes an FFmpegFrameGrabber (FfmpegDecoderGuardTest checks that): every one is guarded.

/** A guarded grabber on the file or URL at [path]. Call [awaitFfmpegNatives] first, off the UI thread. */
internal fun guardedFrameGrabber(path: String): FFmpegFrameGrabber = FFmpegFrameGrabber(path).withDecoderGuard()

/** A guarded grabber on [file]. Call [awaitFfmpegNatives] first, off the UI thread. */
internal fun guardedFrameGrabber(file: File): FFmpegFrameGrabber = FFmpegFrameGrabber(file).withDecoderGuard()

/** A guarded grabber on [input] (see JavaCV's `FFmpegFrameGrabber(InputStream, Int)`). Call [awaitFfmpegNatives] first. */
internal fun guardedFrameGrabber(input: InputStream, maximumSize: Int): FFmpegFrameGrabber =
    FFmpegFrameGrabber(input, maximumSize).withDecoderGuard()

/**
 * `avformat_open_input(context, filename, null, options)` with the decoder guard in its options, for code that opens an input with
 * libavformat directly. libavformat keeps the list on the context and applies it to every decoder `avformat_find_stream_info` opens.
 */
internal fun guardedFormatOpenInput(context: PointerPointer<*>, filename: BytePointer): Int {
    val options = PointerPointer<AVDictionary>(1L)
    try {
        options.put(0L, null as Pointer?)
        BytePointer(CODEC_WHITELIST_OPTION).use { key ->
            BytePointer(allowedFfmpegDecoders()).use { value -> av_dict_set(options, key, value, 0) }
        }
        return avformat_open_input(context, filename, null, options)
    } finally {
        av_dict_free(options)
        options.close()
    }
}

/** Whether the decoder guard is on [context] (an input opened by [guardedFormatOpenInput]). */
internal fun hasDecoderGuard(context: AVFormatContext): Boolean = context.codec_whitelist()?.string == allowedFfmpegDecoders()
