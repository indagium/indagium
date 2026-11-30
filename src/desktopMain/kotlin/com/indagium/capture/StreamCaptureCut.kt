package com.indagium.capture

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile

/*
 * The parts of a stream archive that depend on a cut: which bytes of the recording go into the archive, the renumbered line
 * timing, and the video clip. StreamCaptureArchive.kt stages and describes the archive; nothing here knows its layout.
 */

private const val CUT_COPY_BUFFER_BYTES = 1024 * 1024
private const val LIVE_MP4_NOTE = "Video is included after Stop"
private const val MP4_EXTENSION = "mp4"

/** The records of one cut: when the first and the last of them arrived (the earliest and latest, whatever their order) and their size. */
internal class StreamCutSpan(val startEpochMs: Long, val endEpochMs: Long, val byteCount: Long)

/** Throws [IllegalArgumentException] unless [records] is a non-empty range of [index]'s records that this recording can be cut to. */
internal fun requireCuttable(index: StreamRecordIndex, records: IntRange) {
    require(!records.isEmpty() && records.first >= 0 && records.last < index.size) {
        "The records to save ($records) must be a non-empty range within 0 until ${index.size}"
    }
    require(index.cutSupport == StreamCutSupport.PARTIAL || records == 0 until index.size) {
        "This recording format can only be saved whole"
    }
}

/** One pass over the selected [records]: their time span and how many bytes the cut log has (the header included). */
internal fun StreamRecordIndex.spanOf(records: IntRange): StreamCutSpan {
    var first = Long.MAX_VALUE
    var last = Long.MIN_VALUE
    var bytes = headerBytes
    for (position in records) {
        val record = record(position)
        first = minOf(first, record.receivedEpochMs)
        last = maxOf(last, record.receivedEpochMs)
        bytes += record.byteEnd - record.byteStart
    }
    return StreamCutSpan(first, last, bytes)
}

/**
 * Calls [action] with each byte range `[start, end)` of [recording] a cut copies, in order: the header first, then every selected
 * record, with ranges that touch merged into one. Bytes between records (DLT garbage the scanner skipped) are never included.
 */
internal fun forEachCutRange(index: StreamRecordIndex, records: IntRange, action: (start: Long, end: Long) -> Unit) {
    var start = 0L
    var end = 0L
    var pending = false

    fun extend(from: Long, to: Long) {
        if (pending && from == end) {
            end = to
            return
        }
        if (pending) action(start, end)
        start = from
        end = to
        pending = true
    }
    if (index.headerBytes > 0) extend(0L, index.headerBytes)
    for (position in records) {
        val record = index.record(position)
        extend(record.byteStart, record.byteEnd)
    }
    if (pending) action(start, end)
}

/**
 * Copies the cut of [recording] into [target]: positioned reads of the byte ranges only, so a multi-GB recording is never held in
 * memory, and the file may keep growing while this runs (the ranges all lie below the length the index was taken at).
 */
internal fun copyCutLog(recording: File, index: StreamRecordIndex, records: IntRange, target: File) {
    target.parentFile?.mkdirs()
    RandomAccessFile(recording, "r").use { source ->
        target.outputStream().buffered().use { output ->
            val buffer = ByteArray(CUT_COPY_BUFFER_BYTES)
            forEachCutRange(index, records) { start, end -> copyRange(source, output, start, end, buffer) }
        }
    }
}

private fun copyRange(source: RandomAccessFile, output: OutputStream, start: Long, end: Long, buffer: ByteArray) {
    source.seek(start)
    var remaining = end - start
    while (remaining > 0) {
        checkNotInterrupted()
        val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (count < 0) throw IOException("The recording became shorter while it was being saved")
        output.write(buffer, 0, count)
        remaining -= count
    }
}

/**
 * Writes the line timing of the cut to [target]: one event per selected record, at the record's first line renumbered to the
 * cut (the [headerLines] header lines come first), with the record's receive time. False, and nothing written, for an index
 * without source lines (DLT).
 */
internal fun writeCutLineTiming(index: StreamRecordIndex, records: IntRange, headerLines: Int, target: File): Boolean {
    val firstLine = index.record(records.first).firstLine ?: return false
    val lines = LongArray(records.count())
    val times = LongArray(lines.size)
    for ((slot, position) in records.withIndex()) {
        val record = index.record(position)
        lines[slot] = headerLines + 1L + (requireNotNull(record.firstLine) { "A text record needs its first line" } - firstLine)
        times[slot] = record.receivedEpochMs
    }
    target.parentFile?.mkdirs()
    writeLineTiming(target, lines, times)
    return true
}

/** What cutting the video produced: the clip when it was cut, and what to tell the user when the archive has no video. */
internal class StreamVideoCut(val clip: CaptureVideoClip?, val note: String?)

/**
 * Cuts the part of [source] that covers [span] into [destination]. The video's own clock starts at [videoStartEpochMs]. A live
 * recording snapshots the growing file ([CaptureVideoExporter.export]); a stopped one is final ([CaptureVideoExporter.exportFinal]).
 * Returns no clip when the span lies before the video, when a live MP4 cannot be cut yet (its index is written at the end), or
 * when the exporter fails: a video that cannot be cut never fails the save, the archive is written without it.
 */
internal fun cutVideo(
    exporter: CaptureVideoExporter,
    source: File,
    destination: File,
    videoStartEpochMs: Long,
    span: StreamCutSpan,
    live: Boolean,
): StreamVideoCut {
    val requestedEnd = span.endEpochMs - videoStartEpochMs
    if (requestedEnd < 0) return StreamVideoCut(null, null)
    if (live && source.extension.equals(MP4_EXTENSION, ignoreCase = true)) return StreamVideoCut(null, LIVE_MP4_NOTE)
    val requestedStart = (span.startEpochMs - videoStartEpochMs).coerceAtLeast(0L)
    // The exporter wants a window with a positive length; a single record, or records within one millisecond, has none.
    val end = maxOf(requestedEnd, requestedStart + 1)
    destination.parentFile?.mkdirs()
    var clip: CaptureVideoClip? = null
    var failure: Exception? = null
    try {
        clip = if (live) exporter.export(source, destination, requestedStart, end) else exporter.exportFinal(source, destination, requestedStart, end)
    } catch (interrupted: InterruptedIOException) {
        destination.delete()
        throw InterruptedException(interrupted.message ?: "Capture export cancelled").apply { initCause(interrupted) }
    } catch (problem: IOException) {
        failure = problem
    } catch (problem: IllegalArgumentException) {
        failure = problem
    }
    // A cancelled export may surface as any IOException; the thread's interrupt flag is the truth.
    if (Thread.currentThread().isInterrupted) destination.delete()
    checkNotInterrupted()
    val reason = failure?.let { it.message ?: it.javaClass.simpleName } ?: "the clip is empty".takeIf {
        clip == null || !destination.isFile || destination.length() == 0L
    }
    if (reason != null) {
        destination.delete()
        return StreamVideoCut(null, "Video could not be cut: $reason")
    }
    return StreamVideoCut(clip, null)
}
