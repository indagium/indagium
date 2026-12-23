package com.indagium.capture

import com.indagium.video.awaitFfmpegNatives
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVIOContext
import org.bytedeco.ffmpeg.avformat.AVStream
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.AVRational
import org.bytedeco.ffmpeg.global.avcodec.avcodec_parameters_copy
import org.bytedeco.ffmpeg.global.avformat.AVIO_FLAG_WRITE
import org.bytedeco.ffmpeg.global.avformat.avformat_alloc_output_context2
import org.bytedeco.ffmpeg.global.avformat.avformat_new_stream
import org.bytedeco.ffmpeg.global.avformat.avio_closep
import org.bytedeco.ffmpeg.global.avformat.avio_open
import org.bytedeco.ffmpeg.global.avutil.av_dict_copy
import org.bytedeco.ffmpeg.global.avutil.av_strerror
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import org.bytedeco.javacpp.PointerPointer
import java.io.File
import java.io.IOException

// The raw libavformat steps the capture muxers share. None of them frees an output context: whoever allocated it does.

private const val FFMPEG_ERROR_BUFFER_BYTES = 256L

/** Throws an [IOException] naming [operation] and FFmpeg's reason when [result] is an FFmpeg error code. */
internal fun ffmpegCheck(result: Int, operation: String) {
    if (result >= 0) return
    val buffer = BytePointer(FFMPEG_ERROR_BUFFER_BYTES)
    try {
        av_strerror(result, buffer, FFMPEG_ERROR_BUFFER_BYTES)
        throw IOException("Could not $operation: ${buffer.string.substringBefore('\u0000')}")
    } finally {
        buffer.close()
    }
}

/**
 * A new [format] output context for [destination], also stored in [outputPointer]. The caller frees the context
 * with `avformat_free_context` and closes the pointer.
 */
internal fun allocateOutputContext(
    outputPointer: PointerPointer<Pointer>,
    format: String,
    destination: File,
    operation: String,
    missingMessage: String,
): AVFormatContext {
    awaitFfmpegNatives()
    BytePointer(format).use { formatName ->
        BytePointer(destination.absolutePath).use { destinationName ->
            ffmpegCheck(avformat_alloc_output_context2(outputPointer, null, formatName, destinationName), operation)
        }
    }
    val output = AVFormatContext(outputPointer.get())
    if (output.isNull) throw IOException(missingMessage)
    return output
}

/** Opens [destination] as [output]'s I/O; [closeOutputIo] closes it. */
internal fun openOutputIo(output: AVFormatContext, destination: File, operation: String, missingMessage: String) {
    val ioPointer = PointerPointer<Pointer>(1)
    try {
        ioPointer.put(null as Pointer?)
        BytePointer(destination.absolutePath).use { destinationName ->
            ffmpegCheck(avio_open(ioPointer, destinationName, AVIO_FLAG_WRITE), operation)
        }
        val io = AVIOContext(ioPointer.get())
        if (io.isNull) throw IOException(missingMessage)
        output.pb(io)
    } finally {
        ioPointer.close()
    }
}

internal fun closeOutputIo(output: AVFormatContext) {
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
internal fun copyMetadata(source: AVDictionary?, operation: String, install: (AVDictionary) -> Unit) {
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

/**
 * Adds to [output] a copy of [input]'s stream [index]: codec parameters, ids, timing and metadata.
 * [what] names the stream in error messages.
 */
internal fun copyStreamTo(input: AVFormatContext, index: Int, output: AVFormatContext, what: String): AVStream {
    val inputStream = input.streams(index)
    val outputStream = avformat_new_stream(output, null)
    if (outputStream == null || outputStream.isNull) throw IOException("FFmpeg could not allocate output stream $index")
    ffmpegCheck(avcodec_parameters_copy(outputStream.codecpar(), inputStream.codecpar()), "copy $what $index codec")
    outputStream.id(inputStream.id())
    outputStream.disposition(inputStream.disposition())
    copyRational(inputStream.time_base(), outputStream.time_base())
    copyRational(inputStream.avg_frame_rate(), outputStream.avg_frame_rate())
    copyRational(inputStream.r_frame_rate(), outputStream.r_frame_rate())
    copyRational(inputStream.sample_aspect_ratio(), outputStream.sample_aspect_ratio())
    copyMetadata(inputStream.metadata(), "copy $what $index metadata") { outputStream.metadata(it) }
    return outputStream
}

internal fun copyRational(source: AVRational, destination: AVRational) {
    if (source.isNull || destination.isNull) return
    destination.num(source.num()).den(source.den())
}
