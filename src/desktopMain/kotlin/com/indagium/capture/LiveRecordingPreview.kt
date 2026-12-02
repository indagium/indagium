@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package com.indagium.capture

import com.indagium.capture.mirror.MirrorFrame
import com.indagium.capture.mirror.toMirrorFrame
import com.indagium.debug.AppLogger
import com.indagium.video.awaitFfmpegNatives
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.bytedeco.ffmpeg.global.avcodec.av_packet_unref
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGRA
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.Frame
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

private const val LIVE_PREVIEW_LONG_EDGE_PX = 1280
private const val FILE_POLL_MS = 100L

/**
 * An [InputStream] over a file that is still being written. At the current end of the file a read waits ([pollMs] at a time,
 * woken early by [finish] or [close]) instead of returning -1; it returns -1 only after [finish] (the writer is done: what is
 * left is read first) or [close] (at once), or when the file has disappeared or shrunk below the read position.
 *
 * One reader thread reads; [finish] and [close] may be called from any thread.
 */
internal class GrowingFileInputStream(private val file: File, private val pollMs: Long = 40L) : InputStream() {
    private val reader = RandomAccessFile(file, "r")
    private val wake = Object()
    private var position = 0L

    @Volatile private var finished = false

    @Volatile private var closed = false

    /** True once a read had to wait at the end of the file: everything that was there before has been read. */
    @Volatile var reachedEndOnce: Boolean = false
        private set

    /** The writer is done: reads return what is left, then -1. */
    fun finish() {
        finished = true
        synchronized(wake) { wake.notifyAll() }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (!closed) {
            // Read the flag first: when it was already set, an empty read below means everything has been consumed.
            val writerDone = finished
            val count = try {
                reader.read(buffer, offset, length)
            } catch (failure: IOException) {
                if (closed) return -1
                throw failure
            }
            if (count > 0) {
                position += count
                return count
            }
            if (writerDone || !file.isFile || file.length() < position) return -1
            reachedEndOnce = true
            synchronized(wake) { if (!finished && !closed) wake.wait(pollMs) }
        }
        return -1
    }

    override fun close() {
        if (closed) return
        closed = true
        synchronized(wake) { wake.notifyAll() }
        try {
            reader.close()
        } catch (_: IOException) {
            // Already closed, or closed under a read that has since returned -1.
        }
    }
}

/** What the live picture of a growing recording is doing. */
internal sealed interface LiveRecordingPreviewState {
    /** No frame yet: the file or its header is not there. */
    data object Waiting : LiveRecordingPreviewState

    /** Reading what was already recorded, without decoding it all. */
    data object CatchingUp : LiveRecordingPreviewState

    data object Live : LiveRecordingPreviewState

    data object Ended : LiveRecordingPreviewState

    data class Failed(val message: String) : LiveRecordingPreviewState
}

/**
 * Decides when a decoded frame is shown. Clusters of a growing recording arrive in bursts, so frames are presented by
 * timestamp, not on arrival: the first frame is shown [bufferMs] after it arrived and every later frame keeps its
 * distance. A frame more than [reanchorLateMs] behind its slot (the decoder fell behind) or more than [reanchorEarlyMs]
 * ahead of it (a timestamp jump) starts a new anchor. Not thread-safe: one decode thread uses it.
 */
internal class LivePacer(
    private val bufferMs: Long = 900L,
    private val reanchorLateMs: Long = 2_000L,
    private val reanchorEarlyMs: Long = 3_000L,
) {
    private var anchorMs: Long? = null

    /** The wall-clock time [ptsMs] is due. */
    fun dueAtMs(ptsMs: Long, nowMs: Long): Long {
        val current = anchorMs
        val anchor = if (current == null) {
            (nowMs + bufferMs - ptsMs).also { anchorMs = it }
        } else {
            current
        }
        val due = anchor + ptsMs
        if (nowMs - due > reanchorLateMs || due - nowMs > reanchorEarlyMs) {
            anchorMs = nowMs + bufferMs - ptsMs
            return nowMs + bufferMs
        }
        return due
    }

    /** Forgets the anchor: the next frame sets a new one. */
    fun reset() {
        anchorMs = null
    }
}

/** The size to decode a source of [width] x [height] at, or null to keep it: long edge at most [maxLongEdge], even sides. */
internal fun livePreviewDecodeSize(width: Int, height: Int, maxLongEdge: Int = LIVE_PREVIEW_LONG_EDGE_PX): Pair<Int, Int>? {
    if (width <= 0 || height <= 0) return null
    val longEdge = maxOf(width, height)
    if (longEdge <= maxLongEdge) return null
    val scale = maxLongEdge.toDouble() / longEdge
    return (((width * scale).toInt()) / 2 * 2).coerceAtLeast(2) to (((height * scale).toInt()) / 2 * 2).coerceAtLeast(2)
}

/**
 * A live picture of a Matroska recording that another process is still writing, about a second behind it. It owns one daemon
 * decode thread (never the UI thread) that follows [file] through a [GrowingFileInputStream]. Opened on a recording that is
 * already long, it first reads ahead without decoding anything, and starts showing frames from the first keyframe after it
 * reached the end of the file.
 *
 * A failure only sets [state] to [LiveRecordingPreviewState.Failed]; it never touches the recording. [close] never waits
 * for the thread. Call [finish] when the recording has ended: the rest of the file is read and the state becomes Ended with
 * the last frame kept.
 */
internal class LiveRecordingPreview(private val file: File, threadName: String = "live-recording-preview") {
    private val frames = MutableStateFlow<MirrorFrame?>(null)
    private val states = MutableStateFlow<LiveRecordingPreviewState>(LiveRecordingPreviewState.Waiting)
    private val pause = Object()
    private val pacer = LivePacer()

    @Volatile private var closed = false

    @Volatile private var finished = false

    @Volatile private var stream: GrowingFileInputStream? = null

    val frame: StateFlow<MirrorFrame?> = frames.asStateFlow()
    val state: StateFlow<LiveRecordingPreviewState> = states.asStateFlow()

    private val decodeThread = Thread(::run, threadName).apply {
        isDaemon = true
        start()
    }

    /** The recording has ended: the stream drains and the state becomes Ended, keeping the last frame. */
    fun finish() {
        finished = true
        stream?.finish()
        wakeThread()
    }

    /** Stops the thread (it releases the decoder itself) without waiting for it. Safe from any thread. */
    fun close() {
        closed = true
        stream?.close()
        wakeThread()
    }

    /** Waits up to [timeoutMs] for the decode thread to end; for tests and orderly shutdown off the UI thread. */
    fun awaitStopped(timeoutMs: Long): Boolean {
        decodeThread.join(timeoutMs)
        return !decodeThread.isAlive
    }

    private fun wakeThread() = synchronized(pause) { pause.notifyAll() }

    private fun run() {
        try {
            awaitFfmpegNatives()
            if (!waitForFile()) return
            decode()
            states.value = LiveRecordingPreviewState.Ended
        } catch (failure: Throwable) {
            if (closed || finished) {
                states.value = LiveRecordingPreviewState.Ended
            } else {
                AppLogger.warn("capture", "Live recording preview stopped", failure)
                states.value = LiveRecordingPreviewState.Failed(failure.message ?: failure::class.java.simpleName)
            }
        }
    }

    /** Waits for the script to create the file; false when the preview was closed (or finished with no file ever written). */
    private fun waitForFile(): Boolean {
        while (!closed && !file.isFile) {
            if (finished) {
                states.value = LiveRecordingPreviewState.Ended
                return false
            }
            synchronized(pause) { if (!closed && !finished) pause.wait(FILE_POLL_MS) }
        }
        return !closed
    }

    private fun decode() {
        val input = GrowingFileInputStream(file)
        stream = input
        if (closed) input.close()
        if (finished) input.finish()
        // Zero maximum size: the stream is not seekable, and the default would buffer it for a seek that never comes.
        val grabber = FFmpegFrameGrabber(input, 0)
        try {
            grabber.format = "matroska"
            grabber.pixelFormat = AV_PIX_FMT_BGRA
            grabber.start(false)
            livePreviewDecodeSize(grabber.imageWidth, grabber.imageHeight)?.let { (width, height) ->
                grabber.imageWidth = width
                grabber.imageHeight = height
            }
            followRecording(grabber, input)
        } finally {
            runCatching { grabber.stop() }
            runCatching { grabber.release() }
            input.close()
        }
    }

    private fun followRecording(grabber: FFmpegFrameGrabber, input: GrowingFileInputStream) {
        var synced = false
        while (!closed) {
            if (!input.reachedEndOnce) {
                // Behind the end of the file: packets are only read, never decoded. (A keyframes-only decode would not do: without
                // a reorder limit in the stream, FFmpeg holds a picture back until many more have been fed.)
                val packet = grabber.grabPacket() ?: return
                av_packet_unref(packet)
                packet.stream_index(-1) // what grabFrame() expects of a packet that has been consumed
                states.value = LiveRecordingPreviewState.CatchingUp
                continue
            }
            // At the end: decode every packet from here, but convert and show nothing until a keyframe has come out, since the
            // frames before it have lost the pictures they refer to.
            val frame = grabber.grabFrame(false, true, synced, false, false) ?: return
            if (!synced) {
                synced = frame.keyFrame
                continue
            }
            present(frame)
        }
    }

    private fun present(frame: Frame) {
        val mirrorFrame = frame.toMirrorFrame() ?: return
        if (!finished && !sleepUntil(pacer.dueAtMs(mirrorFrame.presentationTimeUs / 1_000L, System.currentTimeMillis()))) return
        frames.value = mirrorFrame
        states.value = LiveRecordingPreviewState.Live
    }

    /** Sleeps until [dueMs] (wall clock); false when the preview was closed meanwhile. A finish ends the wait early. */
    private fun sleepUntil(dueMs: Long): Boolean {
        while (!closed && !finished) {
            val remaining = dueMs - System.currentTimeMillis()
            if (remaining <= 0) return true
            synchronized(pause) { if (!closed && !finished) pause.wait(remaining.coerceAtMost(TimeUnit.SECONDS.toMillis(1))) }
        }
        return !closed
    }
}
