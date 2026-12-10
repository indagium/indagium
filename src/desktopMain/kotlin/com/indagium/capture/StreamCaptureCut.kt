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

/**
 * One pass over the selected [records]: their time span and how many bytes the cut log has (the header included). The span ends at the
 * latest time any copied line has: with [timing] (the recording's receipts) the latest receipt of a record's lines, received after its
 * first (a multi-line or merged CRI record), as [writeCutLineTiming] times it, so the video clip reaches every copied row; also when
 * the record's last line has no receipt yet but an earlier one of its lines does.
 */
internal fun StreamRecordIndex.spanOf(records: IntRange, timing: ScriptLogReceiptTiming? = null): StreamCutSpan {
    var first = Long.MAX_VALUE
    var last = Long.MIN_VALUE
    var bytes = headerBytes
    for (position in records) {
        val record = record(position)
        first = minOf(first, record.receivedEpochMs)
        val lastLineTime = timing?.let { receipts ->
            record.firstLine?.let { first -> lastLineOf(position)?.let { lastLine -> receipts.latestEpochMillisIn(first, lastLine) } }
        }
        last = maxOf(last, record.receivedEpochMs, lastLineTime ?: Long.MIN_VALUE)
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
 * Writes the line timing of the cut to [target]: every line of the selected records renumbered to the cut (the [headerLines] header
 * lines come first) with its own receive time from [source], the recording's receipts, so a row inside a multi-line or merged record
 * (CRI output whose streams interleave) keeps its time. A record's first line keeps the record's receive time; a line [source] has no
 * time for takes the record's, and times never go back. The header lines keep their own times too: a raw row the parser keeps among
 * them (before a CSV header) is a row of the cut, never one at the first record's time. Lines that share a time are one event. False,
 * and nothing written, for an index without source lines (DLT).
 */
internal fun writeCutLineTiming(
    index: StreamRecordIndex,
    records: IntRange,
    headerLines: Int,
    source: ScriptLogReceiptTiming?,
    target: File,
): Boolean {
    val firstLine = index.record(records.first).firstLine ?: return false
    val events = LineTimingEvents()
    // The header is copied as it is, so its lines keep their numbers.
    if (source != null) for (line in 1L..headerLines.toLong()) source.epochMillis(line)?.let { events.add(line, it) }
    for (position in records) {
        val record = index.record(position)
        val start = requireNotNull(record.firstLine) { "A text record needs its first line" }
        val end = maxOf(start, index.lastLineOf(position) ?: start)
        for (line in start..end) {
            if (line % TIMING_INTERRUPT_CHECK_LINES == 0L) checkNotInterrupted()
            val time = if (line == start) record.receivedEpochMs else source?.epochMillis(line) ?: record.receivedEpochMs
            events.add(headerLines + 1L + (line - firstLine), time)
        }
    }
    target.parentFile?.mkdirs()
    writeLineTiming(target, events.lines(), events.times())
    return true
}

private const val TIMING_INTERRUPT_CHECK_LINES = 65_536L
private const val INITIAL_TIMING_EVENTS = 256

/** Line timing events in the `.line-timing` sense (each covers the lines after the previous one): a line with the last time extends it. */
private class LineTimingEvents {
    private var lines = LongArray(INITIAL_TIMING_EVENTS)
    private var times = LongArray(INITIAL_TIMING_EVENTS)
    private var count = 0

    fun add(line: Long, time: Long) {
        val clamped = if (count == 0) time else maxOf(time, times[count - 1])
        if (count > 0 && times[count - 1] == clamped) {
            lines[count - 1] = line
            return
        }
        if (count == lines.size) {
            lines = lines.copyOf(count * 2)
            times = times.copyOf(count * 2)
        }
        lines[count] = line
        times[count] = clamped
        count++
    }

    fun lines(): LongArray = lines.copyOf(count)

    fun times(): LongArray = times.copyOf(count)
}

/** What cutting the video produced: the clip when it was cut, and what to tell the user when the archive has no video. */
internal class StreamVideoCut(val clip: CaptureVideoClip?, val note: String?)

/** Whether a cut leaves [source] out until Stop: an MP4 still being written has no index, so it cannot be cut yet. */
internal fun cutLeavesVideoForStop(source: File, live: Boolean): Boolean = live && source.extension.equals(MP4_EXTENSION, ignoreCase = true)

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
    if (cutLeavesVideoForStop(source, live)) return StreamVideoCut(null, LIVE_MP4_NOTE)
    val requestedStart = (span.startEpochMs - videoStartEpochMs).coerceAtLeast(0L)
    // The exporter's end is exclusive: one millisecond past the last row keeps a frame that starts exactly at its time.
    val end = maxOf(requestedEnd, requestedStart) + 1
    destination.parentFile?.mkdirs()
    var clip: CaptureVideoClip? = null
    var failure: Exception? = null
    try {
        // The frame on screen at a row's time counts even when it began earlier or lasts longer (a still screen writes few frames).
        clip = exporter.exportCovering(source, destination, requestedStart, end, final = !live)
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
