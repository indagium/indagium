@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package com.indagium.capture

import com.indagium.capture.mirror.LIVE_AUDIO_CHANNELS
import com.indagium.capture.mirror.LIVE_AUDIO_SAMPLE_RATE_HZ
import com.indagium.capture.mirror.LIVE_PCM_OUTPUT_LATENCY_MS
import com.indagium.capture.mirror.LivePcmPlayer
import com.indagium.capture.mirror.OpenedAudioLine
import com.indagium.capture.mirror.openDefaultAudioLine
import com.indagium.debug.AppLogger
import com.indagium.video.awaitFfmpegNatives
import com.indagium.video.guardedFrameGrabber
import com.indagium.video.isAudioDecoderFailure
import com.indagium.video.openNoAudio
import com.indagium.video.seekToTimestampUs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.bytedeco.ffmpeg.global.avcodec.AV_PKT_FLAG_KEY
import org.bytedeco.ffmpeg.global.avcodec.av_packet_unref
import org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGRA
import org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.Frame
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.PriorityQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFormat

private const val LIVE_PREVIEW_LONG_EDGE_PX = 1280
private const val FILE_POLL_MS = 100L

// How long one start of the decoder may wait, in all, for bytes the script has not written yet before it gives up and tries again once
// the file grew. JavaCV starts every grabber inside one app-wide lock, so a start waiting on a header still being written would hold
// every other video open meanwhile.
internal const val LIVE_HEADER_WAIT_MS = 250L

// How far the decode thread may run ahead of what is on screen. The picture is shown at its own time (see LivePacer), so the
// decoder reading further ahead only costs memory (one frame is up to 1280x720 pixels), but a little read-ahead lets the audio
// packets that follow a picture in the file reach the speaker in time for it.
private const val PRESENT_LOOKAHEAD_MS = 300L
private const val MAX_QUEUED_VIDEO_FRAMES = 12
private const val MAX_QUEUED_AUDIO_CHUNKS = 400

// Audio that is already this late would be heard out of step with the picture: it is skipped instead.
private const val AUDIO_MAX_LATE_MS = 300L
private const val MICROS_PER_SECOND = 1_000_000L

/** The picture's starting lag behind arrival; it grows (see [LivePacer]) when frames keep arriving late. */
internal const val DEFAULT_LIVE_BUFFER_MS = 400L

/** The most the picture is held back to smooth out late frames. */
internal const val MAX_LIVE_BUFFER_MS = 1_200L

private const val LATE_TOLERANCE_MS = 40L
private const val LATE_EXTRA_MS = 60L

/**
 * While nothing displays the picture (only the AI holds it, to read the screen on request), at most one decoded frame per this many
 * milliseconds is converted and published; the decoder still reads every frame so the picture stays in sync.
 */
internal const val UNDISPLAYED_FRAME_INTERVAL_MS = 250L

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

    @Volatile private var position = 0L

    /** How many bytes reads returned so far: where the next one starts. */
    val bytesRead: Long get() = position

    @Volatile private var finished = false

    @Volatile private var closed = false

    /** True once a read had to wait at the end of the file: everything that was there before has been read. */
    @Volatile var reachedEndOnce: Boolean = false
        private set

    // While set: the System.nanoTime() after which a read at the end of the file gives up (see [limitWaiting]).
    @Volatile private var giveUpAtNanos: Long? = null

    /**
     * From now on reads wait at the end of the file for [totalMs] in all, then give up and return -1 (setting [gaveUpWaiting]), for a
     * caller that must not wait without limit (a decoder start, see [LIVE_HEADER_WAIT_MS]): however the writer dribbles bytes, the
     * reads end by then.
     */
    fun limitWaiting(totalMs: Long) {
        giveUpAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalMs)
    }

    /** Reads wait again as long as the file grows. */
    fun waitAsLongAsItGrows() {
        giveUpAtNanos = null
    }

    /** True once a read gave up waiting ([limitWaiting]): what it returned is no end of the file, and whatever read it must start over. */
    @Volatile var gaveUpWaiting: Boolean = false
        private set

    // JavaCV wraps a stream without mark support in a BufferedInputStream; with it, the stream it keeps is this one (see
    // forgetFailedInput). It only marks at a maximum size of 0 and never resets one.
    override fun markSupported(): Boolean = true

    override fun mark(readlimit: Int) = Unit

    override fun reset(): Unit = throw IOException("A growing file cannot be read again from a mark")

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
            val giveUpAt = giveUpAtNanos
            val waitMs = if (giveUpAt == null) pollMs else TimeUnit.NANOSECONDS.toMillis(giveUpAt - System.nanoTime()).coerceAtMost(pollMs)
            if (waitMs <= 0L) {
                gaveUpWaiting = true
                return -1
            }
            reachedEndOnce = true
            synchronized(wake) { if (!finished && !closed) wake.wait(waitMs) }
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
 * One picture of a live preview: [bgra] holds [width] x [height] pixels, rows packed, 4 bytes each in B, G, R, A order, which is
 * Skia's native N32 layout on every little-endian desktop. Each frame owns its array; nothing writes to it after publication.
 */
internal class LivePreviewFrame(val width: Int, val height: Int, val bgra: ByteArray, val presentationTimeUs: Long) {
    init {
        require(width > 0 && height > 0) { "frame dimensions must be positive" }
        require(bgra.size == width * height * Int.SIZE_BYTES) { "frame needs 4 bytes per pixel" }
    }

    /** The pixels as packed ARGB ints (what AWT's setRGB takes): a copy, for the rare reader that needs one. */
    fun argbPixels(): IntArray {
        val pixels = IntArray(width * height)
        ByteBuffer.wrap(bgra).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels)
        return pixels
    }
}

/** Copies a decoded BGRA [Frame] into a [LivePreviewFrame]: one copy, row by row only when the decoder pads its rows. */
internal fun Frame.toLivePreviewFrame(): LivePreviewFrame? {
    val buffer = image?.getOrNull(0) as? ByteBuffer ?: return null
    if (imageWidth <= 0 || imageHeight <= 0) return null
    val rowBytes = imageWidth * Int.SIZE_BYTES
    val pixels = ByteArray(rowBytes * imageHeight)
    val source = buffer.duplicate()
    if (imageStride == rowBytes) {
        source.position(0)
        source.get(pixels)
    } else {
        for (row in 0 until imageHeight) {
            source.position(row * imageStride)
            source.get(pixels, row * rowBytes, rowBytes)
        }
    }
    return LivePreviewFrame(imageWidth, imageHeight, pixels, timestamp)
}

/**
 * Decides when a decoded frame is shown. Clusters of a growing recording arrive in bursts, so frames are presented by
 * timestamp, not on arrival: the first frame is shown [bufferMs] after it arrived and every later frame keeps its
 * distance. The buffer adapts upwards only: a frame that arrives more than [LATE_TOLERANCE_MS] after its slot moves the
 * anchor later by its lateness plus [LATE_EXTRA_MS] (never past a total buffer of [maxBufferMs], never earlier, so the
 * picture does not jump back). A frame more than [reanchorLateMs] behind its slot (the decoder fell behind) or more than
 * [reanchorEarlyMs] ahead of it (a timestamp jump) starts a new anchor, with the buffer as adapted so far. Not
 * thread-safe: one decode thread uses it.
 */
internal class LivePacer(
    bufferMs: Long = DEFAULT_LIVE_BUFFER_MS,
    private val maxBufferMs: Long = MAX_LIVE_BUFFER_MS,
    private val reanchorLateMs: Long = 2_000L,
    private val reanchorEarlyMs: Long = 3_000L,
) {
    private var anchorMs: Long? = null

    /** How far behind arrival a picture is shown now: the starting buffer plus every move so far. */
    var currentBufferMs: Long = bufferMs
        private set

    /** The wall-clock time [ptsMs] is due. */
    fun dueAtMs(ptsMs: Long, nowMs: Long): Long {
        val current = anchorMs
        val anchor = current ?: (nowMs + currentBufferMs - ptsMs).also { anchorMs = it }
        var due = anchor + ptsMs
        if (nowMs - due > reanchorLateMs || due - nowMs > reanchorEarlyMs) {
            anchorMs = nowMs + currentBufferMs - ptsMs
            return nowMs + currentBufferMs
        }
        val lateness = nowMs - due
        if (lateness > LATE_TOLERANCE_MS) {
            val move = minOf(lateness + LATE_EXTRA_MS, maxBufferMs - currentBufferMs)
            if (move > 0) {
                currentBufferMs += move
                anchorMs = anchor + move
                due += move
            }
        }
        return due
    }

    /**
     * When an audio frame stamped [ptsMs] is due on the picture's timeline, or null when there is no anchor yet or the stamp is
     * not on that timeline. Unlike [dueAtMs] it never moves the anchor: the picture alone decides it.
     */
    fun audioDueAtMs(ptsMs: Long, nowMs: Long): Long? {
        val due = (anchorMs ?: return null) + ptsMs
        return due.takeIf { it - nowMs <= reanchorEarlyMs && nowMs - it <= reanchorLateMs }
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

private class TimedAction(val dueMs: Long, val seq: Long, val video: Boolean, val run: () -> Unit)

/**
 * Runs timed actions (show a frame, hand a chunk of sound to the speaker) on its own daemon thread, each when it is due, so the
 * decode thread never sleeps on a picture while the sound that goes with it waits in the file behind it. The decode thread blocks
 * only in [awaitRoom], which keeps its read-ahead bounded. Every method is safe from any thread.
 */
private class Presenter(threadName: String) {
    private val lock = Object()
    private val queue = PriorityQueue<TimedAction>(compareBy<TimedAction>({ it.dueMs }, { it.seq }))
    private var nextSeq = 0L
    private var videoQueued = 0
    private var audioQueued = 0
    private var lastVideoDueMs = 0L
    private var inputDone = false
    private var stopped = false
    private var immediate = false

    private val thread = Thread(::loop, threadName).apply {
        isDaemon = true
        start()
    }

    fun postVideo(dueMs: Long, action: () -> Unit) {
        synchronized(lock) {
            if (stopped) return
            queue.add(TimedAction(dueMs, nextSeq++, true, action))
            videoQueued++
            lastVideoDueMs = maxOf(lastVideoDueMs, dueMs)
            lock.notifyAll()
        }
    }

    fun postAudio(dueMs: Long, action: () -> Unit) {
        synchronized(lock) {
            if (stopped || immediate) return
            queue.add(TimedAction(dueMs, nextSeq++, false, action))
            audioQueued++
            if (audioQueued > MAX_QUEUED_AUDIO_CHUNKS) {
                queue.filter { !it.video }.minByOrNull { it.seq }?.let { oldest ->
                    queue.remove(oldest)
                    audioQueued--
                }
            }
            lock.notifyAll()
        }
    }

    fun dropAudio() = synchronized(lock) {
        queue.removeIf { !it.video }
        audioQueued = 0
    }

    /** Blocks the decode thread while the newest queued picture is further ahead than the read-ahead allows. */
    fun awaitRoom() = synchronized(lock) {
        while (!stopped && !immediate && videoQueued > 0 && readAheadIsFull()) lock.wait(ROOM_POLL_MS)
    }

    /** Called with [lock] held. */
    private fun readAheadIsFull() =
        videoQueued >= MAX_QUEUED_VIDEO_FRAMES || lastVideoDueMs - System.currentTimeMillis() > PRESENT_LOOKAHEAD_MS

    /** Every queued picture is shown at once, and later ones are not delayed. */
    fun flushNow() = synchronized(lock) {
        immediate = true
        lock.notifyAll()
    }

    /** No more actions will be posted: the thread ends once the queue is empty. */
    fun endInput() = synchronized(lock) {
        inputDone = true
        lock.notifyAll()
    }

    /** Discards whatever is queued and ends the thread. */
    fun stop() = synchronized(lock) {
        stopped = true
        queue.clear()
        lock.notifyAll()
    }

    fun join(timeoutMs: Long) {
        thread.join(timeoutMs)
    }

    /** Waits for the thread to end: it does once the queue is empty after [endInput], or at [stop]. */
    fun awaitEnd() {
        thread.join()
    }

    val isAlive: Boolean get() = thread.isAlive

    private fun loop() {
        while (true) {
            val action = synchronized(lock) { nextDue() } ?: return
            runCatching { action.run() }
        }
    }

    /** The next action whose time has come, waiting for it; null when the thread should end. Called with [lock] held. */
    private fun nextDue(): TimedAction? {
        while (!stopped) {
            val head = queue.peek()
            if (head == null) {
                if (inputDone) return null
                lock.wait()
                continue
            }
            val waitMs = if (immediate && head.video) 0L else head.dueMs - System.currentTimeMillis()
            if (waitMs <= 0) {
                queue.poll()
                if (head.video) videoQueued-- else audioQueued--
                lock.notifyAll()
                return head
            }
            lock.wait(waitMs.coerceAtMost(TimeUnit.SECONDS.toMillis(1)))
        }
        return null
    }

    private companion object {
        const val ROOM_POLL_MS = 50L
    }
}

/**
 * A live picture of a Matroska recording that another process is still writing, about a second behind it. It owns one daemon
 * decode thread (never the UI thread) that follows [file] through a [GrowingFileInputStream], and a second one that shows each
 * frame when it is due. Opened on a recording that is already long, it first reads ahead without decoding anything, and starts
 * showing frames from the first keyframe after it reached the end of the file.
 *
 * When the recording has an audio track ([hasAudio]) and [setAudioEnabled] has switched sound on, the track is decoded to stereo
 * PCM and heard on the default output, timed by the same anchor as the picture. Sound is off by default and while it is off no
 * audio packet is decoded and no output line is open. A new [LivePcmPlayer] (and its line) exists only while sound is on;
 * [audioLineFactory] opens the line and [audioVolume] is read on every playback chunk.
 *
 * A failure only sets [state] to [LiveRecordingPreviewState.Failed]; it never touches the recording. [close] never waits
 * for the threads. Call [finish] when the recording has ended: the rest of the file is read and the state becomes Ended with
 * the last frame kept, and the sound stops at once.
 */
internal class LiveRecordingPreview(
    private val file: File,
    threadName: String = "live-recording-preview",
    private val audioLineFactory: (AudioFormat, Int) -> OpenedAudioLine = ::openDefaultAudioLine,
    private val audioVolume: () -> Float = { 1f },
) {
    private val frames = MutableStateFlow<LivePreviewFrame?>(null)
    private val states = MutableStateFlow<LiveRecordingPreviewState>(LiveRecordingPreviewState.Waiting)
    private val audioAvailable = MutableStateFlow(false)
    private val pause = Object()
    private val pacer = LivePacer()
    private val presenter = Presenter("$threadName-present")
    private val audioLock = Any()

    @Volatile private var closed = false

    @Volatile private var finished = false

    @Volatile private var ended = false

    @Volatile private var audioWanted = false

    @Volatile private var displayed = true

    // Decode thread only: when the last frame was converted (0: never), for the undisplayed rate limit.
    private var lastConvertedAtMs = 0L

    // Decode thread only: the stream time of the last video keyframe read ahead without decoding (null: none yet).
    private var lastSkippedKeyframeUs: Long? = null

    /** Whether anything displays the picture; see [setDisplayed]. */
    internal val isDisplayed: Boolean get() = displayed

    @Volatile private var stream: GrowingFileInputStream? = null

    // Guarded by audioLock.
    private var player: LivePcmPlayer? = null

    val frame: StateFlow<LivePreviewFrame?> = frames.asStateFlow()
    val state: StateFlow<LiveRecordingPreviewState> = states.asStateFlow()

    /** True once the recording is known to carry an audio track. */
    val hasAudio: StateFlow<Boolean> = audioAvailable.asStateFlow()

    /** How many times the decoder was started on the file; for tests. Before [decodeThread], which counts from its start. */
    internal val startAttempts = AtomicInteger()

    /** Called on the decode thread when a start gave up waiting for the header; tests replace it to write more then. */
    @Volatile internal var afterStartGaveUp: () -> Unit = {}

    /** Test observer for each live conversion decision, with null when the frame was skipped. */
    @Volatile internal var observeLiveVideoConversion: ((displayed: Boolean, convertedAtMs: Long?) -> Unit)? = null

    // Starts at once: every property it uses is declared above it (a property declared below is not set yet when it runs).
    private val decodeThread = Thread(::run, threadName).apply {
        isDaemon = true
        start()
    }

    /**
     * Switches the sound on or off. Off (the default) decodes no audio and holds no output line; switching off closes the line
     * without waiting. Cheap and non-blocking, so it may be called from the UI thread: the line is opened later, off it.
     */
    fun setAudioEnabled(enabled: Boolean) {
        audioWanted = enabled
        if (!enabled) dropAudio()
    }

    /**
     * Whether anything displays the picture (the default). While nothing does, at most one frame per [UNDISPLAYED_FRAME_INTERVAL_MS]
     * is converted, enough for a screen read on request; every frame is converted again from the next one after it is displayed.
     */
    fun setDisplayed(on: Boolean) {
        displayed = on
    }

    /** The recording has ended: the stream drains and the state becomes Ended, keeping the last frame. */
    fun finish() {
        finished = true
        dropAudio()
        presenter.flushNow()
        stream?.finish()
        wakeThread()
    }

    /** Stops the threads (the decode thread releases the decoder itself) without waiting for them. Safe from any thread. */
    fun close() {
        closed = true
        dropAudio()
        presenter.stop()
        stream?.close()
        wakeThread()
    }

    /** Waits up to [timeoutMs] for the threads to end; for tests and orderly shutdown off the UI thread. */
    fun awaitStopped(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        decodeThread.join(timeoutMs)
        presenter.join((deadline - System.currentTimeMillis()).coerceAtLeast(1L))
        return !decodeThread.isAlive && !presenter.isAlive
    }

    private fun wakeThread() = synchronized(pause) { pause.notifyAll() }

    /** Closes the output line (without waiting for it) and forgets the sound that is queued for it. */
    private fun dropAudio() {
        val closing = synchronized(audioLock) { player.also { player = null } }
        closing?.close()
        presenter.dropAudio()
    }

    private fun writePcm(pcm: ShortArray) {
        val target = synchronized(audioLock) {
            if (!audioWanted || closed || finished) {
                null
            } else {
                player ?: LivePcmPlayer(
                    onDiagnostic = { AppLogger.info("capture", it) },
                    volume = audioVolume,
                    lineFactory = audioLineFactory,
                    threadName = "live-preview-audio",
                ).also { player = it }
            }
        }
        target?.write(pcm, pcm.size / LIVE_AUDIO_CHANNELS)
    }

    private fun run() {
        try {
            awaitFfmpegNatives()
            if (!waitForFile()) return
            decode()
            // What is already decoded is still shown at its time (at once after finish() or close()); then the state says so.
            presenter.endInput()
            presenter.awaitEnd()
            ended = true
            states.value = LiveRecordingPreviewState.Ended
        } catch (failure: Throwable) {
            ended = true
            if (closed || finished) {
                states.value = LiveRecordingPreviewState.Ended
            } else {
                AppLogger.warn("capture", "Live recording preview stopped", failure)
                states.value = LiveRecordingPreviewState.Failed(failure.message ?: failure::class.java.simpleName)
            }
        } finally {
            presenter.stop()
            dropAudio()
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

    /**
     * Opens the growing file and follows it. A start reads the header inside JavaCV's app-wide lock, so it waits at most
     * [LIVE_HEADER_WAIT_MS] for bytes the script has not written yet; then it starts over from the beginning a poll later, never
     * holding other videos' opens back meanwhile. A start that fails on the audio track (a codec the decoder guard does not allow, say)
     * is tried again without it: the picture, and the screen an AI reads from it, never depend on the sound.
     */
    private fun decode() {
        var withoutAudio = false
        // The length a start gave up waiting at: the next start waits until the file is longer (never the same bytes again).
        var retryAfterLength: Long? = null
        while (!closed) {
            retryAfterLength?.let(::awaitGrowthPast)
            if (closed) return
            startAttempts.incrementAndGet()
            val input = GrowingFileInputStream(file)
            stream = input
            if (closed) input.close()
            if (finished) input.finish()
            input.limitWaiting(LIVE_HEADER_WAIT_MS)
            // Zero maximum size: the stream is not seekable, and the default would buffer it for a seek that never comes.
            val grabber = guardedFrameGrabber(input, 0)
            try {
                configure(grabber, withoutAudio)
                val failure = try {
                    grabber.start(false)
                    null
                } catch (problem: Exception) {
                    problem
                }
                // The header was not all there yet: what was read is no file, start again from the beginning once there is more.
                if (input.gaveUpWaiting) {
                    afterStartGaveUp()
                    // Where it stopped reading, not the length now: bytes written since were never read, so they count as growth.
                    retryAfterLength = input.bytesRead
                    continue
                }
                if (failure != null) {
                    if (withoutAudio || closed || !failure.isAudioDecoderFailure()) throw failure
                    AppLogger.warn("capture", "Live recording preview opens the video without its audio", failure)
                    withoutAudio = true
                    retryAfterLength = null
                    continue
                }
                input.waitAsLongAsItGrows()
                audioAvailable.value = !withoutAudio && grabber.audioStream >= 0
                livePreviewDecodeSize(grabber.imageWidth, grabber.imageHeight)?.let { (width, height) ->
                    grabber.imageWidth = width
                    grabber.imageHeight = height
                }
                followRecording(grabber, input)
                return
            } finally {
                runCatching { grabber.stop() }
                runCatching { grabber.release() }
                input.close()
                forgetFailedInput(input)
            }
        }
    }

    /** Waits until the file is longer than [length], the recording finished, or the preview closed. */
    private fun awaitGrowthPast(length: Long) {
        while (!closed && !finished && file.length() <= length) synchronized(pause) { if (!closed) pause.wait(FILE_POLL_MS) }
    }

    /**
     * JavaCV keeps every stream it opens in a static map, keyed by the format context. A failed open frees that context, so release
     * no longer finds the entry, and the stream would stay there for good: it is taken out here (nothing when release already did).
     */
    private fun forgetFailedInput(input: InputStream) {
        runCatching {
            val field = FFmpegFrameGrabber::class.java.getDeclaredField("inputStreams").apply { isAccessible = true }
            val streams = field.get(null) as MutableMap<*, *>
            synchronized(streams) { streams.values.removeIf { it === input } }
        }
    }

    private fun configure(grabber: FFmpegFrameGrabber, withoutAudio: Boolean) {
        grabber.format = "matroska"
        grabber.pixelFormat = AV_PIX_FMT_BGRA
        // Sound, when it is wanted, comes out as what the output line takes whatever the track is: 16-bit stereo, 48 kHz.
        grabber.sampleFormat = AV_SAMPLE_FMT_S16
        grabber.sampleRate = LIVE_AUDIO_SAMPLE_RATE_HZ
        grabber.audioChannels = LIVE_AUDIO_CHANNELS
        if (withoutAudio) grabber.openNoAudio()
    }

    private fun followRecording(grabber: FFmpegFrameGrabber, input: GrowingFileInputStream) {
        var synced = false
        while (!closed) {
            val more = if (input.reachedEndOnce) {
                decodeNext(grabber, synced)?.also { synced = it } != null
            } else {
                skipPacket(grabber)
            }
            if (!more) break
        }
        // The recording ended before a picture came out: opened (or finished) while it was still reading ahead, the stream reached
        // its end without decoding the frames there. The file is complete now, so its last frame is read from it directly.
        if (finished && !closed && frames.value == null) showLastFrame(lastSkippedKeyframeUs)
    }

    /**
     * Shows the last frame of the complete [file]: a seekable grabber seeks to [keyframeUs] (the last keyframe the read-ahead passed, so
     * only its group of pictures is decoded; from the start without one) and decodes to the end. Nothing is shown when no frame decodes.
     */
    private fun showLastFrame(keyframeUs: Long?) {
        val grabber = guardedFrameGrabber(file)
        try {
            grabber.format = "matroska"
            grabber.pixelFormat = AV_PIX_FMT_BGRA
            // Only the picture: a sound track it cannot decode (one the guard refuses) never keeps the last frame from showing.
            grabber.openNoAudio()
            grabber.start(false)
            livePreviewDecodeSize(grabber.imageWidth, grabber.imageHeight)?.let { (width, height) ->
                grabber.imageWidth = width
                grabber.imageHeight = height
            }
            if (keyframeUs != null) {
                val containerStartUs = grabber.formatContext?.start_time()?.takeIf { it != AV_NOPTS_VALUE } ?: 0L
                grabber.seekToTimestampUs((keyframeUs - containerStartUs).coerceAtLeast(0L))
            }
            var last: LivePreviewFrame? = null
            while (!closed) {
                val frame = grabber.grabImage() ?: break
                frame.toLivePreviewFrame()?.let { last = it }
            }
            last?.let { picture -> if (!closed) frames.value = picture }
        } finally {
            runCatching { grabber.stop() }
            runCatching { grabber.release() }
        }
    }

    /**
     * Behind the end of the file: packets are only read, never decoded. (A keyframes-only decode would not do: without a reorder
     * limit in the stream, FFmpeg holds a picture back until many more have been fed.) False at the end of the stream.
     */
    private fun skipPacket(grabber: FFmpegFrameGrabber): Boolean {
        val packet = grabber.grabPacket() ?: return false
        if (packet.stream_index() == grabber.videoStream && packet.flags() and AV_PKT_FLAG_KEY != 0) {
            val timeBase = grabber.formatContext?.streams(grabber.videoStream)?.time_base()
            val pts = packet.pts().takeIf { it != AV_NOPTS_VALUE } ?: packet.dts()
            if (timeBase != null && timeBase.den() != 0 && pts != AV_NOPTS_VALUE) {
                lastSkippedKeyframeUs = MICROS_PER_SECOND * pts * timeBase.num() / timeBase.den()
            }
        }
        av_packet_unref(packet)
        packet.stream_index(-1) // what grabFrame() expects of a packet that has been consumed
        states.value = LiveRecordingPreviewState.CatchingUp
        return true
    }

    /**
     * At the end: decodes every packet from here, but converts and shows nothing until a keyframe has come out, since the frames
     * before it have lost the pictures they refer to. Sound starts with the picture, and only while it is wanted: otherwise its
     * packets are skipped, not decoded. Returns whether the picture is in sync now, or null at the end of the stream.
     */
    private fun decodeNext(grabber: FFmpegFrameGrabber, synced: Boolean): Boolean? {
        val withAudio = synced && audioWanted && !finished
        val frame = grabber.grabFrame(withAudio, true, synced, false, false) ?: return null
        when {
            frame.type == Frame.Type.AUDIO -> presentAudio(frame)
            !synced -> return frame.keyFrame
            else -> present(frame)
        }
        return synced
    }

    private fun present(frame: Frame) {
        val now = System.currentTimeMillis()
        val finishing = finished
        val displaying = displayed
        // The pacer sees every frame, converted or not, so its anchor stays right for the frames that are shown.
        val dueMs = if (finishing) now else pacer.dueAtMs(frame.timestamp / 1_000L, now)
        if (!displaying && !finishing && now - lastConvertedAtMs < UNDISPLAYED_FRAME_INTERVAL_MS) {
            observeLiveVideoConversion?.invoke(displaying, null)
            return
        }
        val picture = frame.toLivePreviewFrame() ?: return
        lastConvertedAtMs = now
        if (!finishing) observeLiveVideoConversion?.invoke(displaying, now)
        presenter.postVideo(dueMs) {
            if (!ended) {
                frames.value = picture
                states.value = LiveRecordingPreviewState.Live
            }
        }
        presenter.awaitRoom()
    }

    /** Queues the decoded sound of [frame] for the moment its picture time comes, less the time it needs to reach the speaker. */
    private fun presentAudio(frame: Frame) {
        if (!audioWanted || finished) return
        val samples = frame.samples?.getOrNull(0) as? ShortBuffer ?: return
        if (frame.sampleRate != LIVE_AUDIO_SAMPLE_RATE_HZ || frame.audioChannels != LIVE_AUDIO_CHANNELS) return
        val now = System.currentTimeMillis()
        val dueMs = (pacer.audioDueAtMs(frame.timestamp / 1_000L, now) ?: return) - LIVE_PCM_OUTPUT_LATENCY_MS
        if (now - dueMs > AUDIO_MAX_LATE_MS) return
        val pcm = ShortArray(samples.remaining())
        samples.duplicate().get(pcm)
        presenter.postAudio(dueMs) { writePcm(pcm) }
    }
}
