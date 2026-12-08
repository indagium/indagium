@file:Suppress("MagicNumber", "TooGenericExceptionCaught", "UseCheckOrError")

package com.indagium.capture.mirror

import com.indagium.capture.CaptureProcessRunner
import com.indagium.capture.CaptureTools
import com.indagium.capture.CaptureVideoCodec
import com.indagium.video.MIRROR_FFMPEG_FORMATS
import com.indagium.video.awaitFfmpegNatives
import com.indagium.video.guardedFrameGrabber
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGRA
import org.bytedeco.javacv.Frame
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

internal enum class EmbeddedMirrorState { DISCONNECTED, CONNECTING, LIVE, RECONNECTING, FAILED }

/** Result of [EmbeddedMirrorRuntime.pumpVideo]: whether the decode loop ended because the run was
 * superseded, or because the underlying stream itself ended (the caller then reconnects). */
private enum class VideoPumpOutcome { ABORTED, STREAM_ENDED }

internal data class MirrorFrame(
    val width: Int,
    val height: Int,
    val pixelsArgb: IntArray,
    val presentationTimeUs: Long = 0,
) {
    init {
        require(width > 0 && height > 0) { "frame dimensions must be positive" }
        require(pixelsArgb.size == width * height) { "frame pixels do not match dimensions" }
    }
}

internal data class EmbeddedMirrorSnapshot(
    val state: EmbeddedMirrorState = EmbeddedMirrorState.DISCONNECTED,
    val deviceSerial: String? = null,
    val frame: MirrorFrame? = null,
    /** Metadata for the direct Metal surface; pixel data remains in its native frame queue. */
    val frameInfo: MirrorFrameInfo? = null,
    val droppedFrames: Long = 0,
    val reconnectAttempt: Int = 0,
    val error: String? = null,
)

internal data class MirrorStreamOptions(
    val maxSize: Int = 1280,
    val maxFps: Int = 30,
    val bitrateMbps: Int = 3,
    val audio: Boolean = false,
    /** Server-side `video_codec_options=i-frame-interval:float=<n>` — a short keyframe interval
     * keeps exact-start snapshot re-encodes cheap (see [com.indagium.capture.FfmpegCaptureVideoExporter])
     * and bounds how much of a live recording a fresh mirror connection must wait to resync on. */
    val keyFrameIntervalSeconds: Float = 2f,
    /** Extra scrcpy-server options appended after the base `audio=$audio`/`audio_codec=opus` pair
     *  when [audio] is on — the "keep sound on the device" delta from
     *  [com.indagium.capture.captureAudioPlan] (`audio_source=playback`, `audio_dup=true`), decided
     *  once by the caller (which has the adb access this pure options holder deliberately does not)
     *  rather than here. Empty for the long-standing default behavior. */
    val audioServerArgs: List<String> = emptyList(),
    /** Optional device stream codec. H.264 remains scrcpy's unchanged default. */
    val videoCodec: CaptureVideoCodec = CaptureVideoCodec.H264,
    /** Explicit encoder selected from the device's reported hardware encoders. */
    val videoEncoder: String? = null,
) {
    init {
        require(maxSize >= 0)
        require(maxFps > 0)
        require(bitrateMbps in 1..MAX_SERVER_BITRATE_MBPS) {
            "bitrateMbps must fit scrcpy server's signed 32-bit bits-per-second option"
        }
    }

    val serverVideoBitRateBitsPerSecond: Int get() = bitrateMbps * BITS_PER_MEGABIT

    private companion object {
        const val BITS_PER_MEGABIT = 1_000_000
        const val MAX_SERVER_BITRATE_MBPS = Int.MAX_VALUE / BITS_PER_MEGABIT
    }
}

internal interface EmbeddedMirrorConnection : Closeable {
    /** Raw scrcpy v4.1 frame-meta video socket bytes — parse with [ScrcpyPacketReader], or wrap
     * with [ScrcpyToAnnexBInputStream] for a plain decodable Annex-B stream (what [runSession] does
     * for the mirror decoder). */
    val videoInput: InputStream

    /** Raw scrcpy audio socket bytes, present only when [MirrorStreamOptions.audio] was requested.
     * Its first 4 bytes are a [ScrcpyPacketReader.readHeader] result — a real codec id, or one of
     * the two "disabled" sentinels signalling audio was unavailable on this device/Android version
     * (never a transport failure — see [ScrcpyCodecIds]). */
    val audioInput: InputStream?

    /** Bounds advanced-codec startup through its first key frame; default keeps test transports source-compatible. */
    fun setVideoReadTimeout(timeoutMs: Int) = Unit

    fun sendControl(bytes: ByteArray)
}

internal fun interface EmbeddedMirrorTransport {
    fun open(deviceSerial: String, options: MirrorStreamOptions): EmbeddedMirrorConnection

    /** Optional: lets the owning session hand the transport its [MirrorPathStats] so socket-level
     * progress (connect attempts, readiness probe) shows up in the same counters. Default: ignored. */
    fun attachStats(stats: MirrorPathStats) = Unit
}

internal fun interface H264Decoder : Closeable {
    /** Blocks until input EOF or a decoder error, delivering complete frames to [onFrame]. */
    fun decode(input: InputStream, onFrame: (MirrorFrame) -> Unit)

    /** Codec-aware entry point. Existing test decoders remain source-compatible; JavaCV overrides
     * this to select the correct raw elementary stream demuxer. */
    fun decode(input: InputStream, codecId: Int, onFrame: (MirrorFrame) -> Unit) = decode(input, onFrame)

    override fun close() = Unit
}

/** Bounded latest-frame queue. Slow Compose consumers never back up the device socket. */
internal class LatestFrameBuffer(private val capacity: Int = 2) : Closeable {
    private val lock = Any()
    private val frames = ArrayDeque<MirrorFrame>()
    private var dropped = 0L
    private var closed = false

    init { require(capacity > 0) }

    fun offer(frame: MirrorFrame): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        if (frames.size == capacity) {
            frames.removeFirst()
            dropped++
        }
        frames.addLast(frame)
        true
    }

    /** Returns the newest frame and discards stale frames in one atomic operation. */
    fun pollLatest(): MirrorFrame? = synchronized(lock) {
        if (frames.isEmpty()) return@synchronized null
        val latest = frames.removeLast()
        frames.clear()
        latest
    }

    fun droppedFrames(): Long = synchronized(lock) { dropped }

    override fun close() = synchronized(lock) {
        closed = true
        frames.clear()
    }
}

/**
 * Owns only the embedded mirror transport and decoder. Recording remains owned by
 * [com.indagium.capture.CaptureRecorder], so stopping one cannot mutate the other.
 */
internal class EmbeddedMirrorRuntime(
    private val transport: EmbeddedMirrorTransport,
    private val decoder: H264Decoder? = null,
    private val maxReconnectAttempts: Int = 3,
    private val reconnectDelay: Duration = Duration.ofMillis(250),
    private val frameBuffer: LatestFrameBuffer = LatestFrameBuffer(),
    private val listener: (EmbeddedMirrorSnapshot) -> Unit = {},
    private val directDecoder: DirectH264Decoder? = null,
    private val onDirectFrame: ((MirrorFrameInfo) -> Unit)? = null,
    private val onDirectDecoderFailure: ((Throwable) -> Unit)? = null,
    private val directFallbackDecoder: H264Decoder? = null,
) : Closeable {
    private val lock = Any()
    private val generation = AtomicLong(0)
    private val directFallbackActive = AtomicBoolean(false)
    private var snapshotValue = EmbeddedMirrorSnapshot()
    private var connection: EmbeddedMirrorConnection? = null
    private var worker: Thread? = null
    private var stopping = false
    private val videoObserverLock = Any()
    private val videoPacketListeners = CopyOnWriteArrayList<(MirrorVideoPacket) -> Unit>()
    private val recentVideoPackets = ArrayDeque<MirrorVideoPacket>()
    private val videoSequence = AtomicLong(0)
    private val videoConnectionEpoch = AtomicLong(0)
    private var videoObserverGeneration = 0L
    private var videoObserverConnectionEpoch: Long? = null
    private var recentVideoBytes = 0L
    private var latestVideoConfig: MirrorVideoPacket? = null
    private var waitingForRecentKeyFrame = true

    // Terminal: set by close() under [lock]; a start() after it is a no-op, so a start racing a close
    // can never open a fresh adb forward + scrcpy server that nothing will ever tear down.
    private var closed = false

    init {
        require(maxReconnectAttempts >= 0)
        require((decoder == null) xor (directDecoder == null)) {
            "exactly one mirror decoder must be supplied"
        }
        if (directDecoder != null) requireNotNull(onDirectFrame) {
            "onDirectFrame is required by the direct mirror decoder"
        }
    }

    fun snapshot(): EmbeddedMirrorSnapshot = synchronized(lock) { snapshotValue }

    /** Starts asynchronously; [snapshot] is CONNECTING immediately and never blocks on ADB. */
    fun start(deviceSerial: String, options: MirrorStreamOptions = MirrorStreamOptions()) {
        require(deviceSerial.isNotBlank()) { "device serial cannot be blank" }
        val (runId, previousConnection) = synchronized(lock) {
            if (closed) return
            val previous = detachLocked()
            stopping = false
            val runId = generation.incrementAndGet()
            publishLocked(EmbeddedMirrorSnapshot(EmbeddedMirrorState.CONNECTING, deviceSerial = deviceSerial))
            runId to previous
        }
        clearRecentVideoPackets(runId)
        synchronized(lock) {
            if (isCurrentLocked(runId)) {
                worker = thread(name = "embedded-mirror-$deviceSerial", isDaemon = true) {
                    runSession(runId, deviceSerial, options)
                }
            }
        }
        // Closing a real AdbScrcpyConnection runs `adb forward --remove`/`adb shell rm`
        // synchronously and can take real wall-clock time; doing that while still holding [lock]
        // would block every other caller of this runtime (snapshot(), send(), a concurrent
        // stop()/start()) behind it for no reason — none of them need the old connection, only the
        // fact that it's been detached. See stop() below for the same pattern.
        runCatching { previousConnection?.close() }
    }

    fun stop() {
        val threadToJoin: Thread?
        val previousConnection: EmbeddedMirrorConnection?
        val stoppedGeneration = synchronized(lock) {
            stopping = true
            val stoppedGeneration = generation.incrementAndGet()
            threadToJoin = worker
            previousConnection = detachLocked()
            publishLocked(EmbeddedMirrorSnapshot())
            stoppedGeneration
        }
        clearRecentVideoPackets(stoppedGeneration)
        runCatching { previousConnection?.close() }
        if (threadToJoin !== Thread.currentThread()) threadToJoin?.join(MIRROR_STOP_JOIN_MS)
    }

    fun pollFrame(): MirrorFrame? = frameBuffer.pollLatest()

    /** A bounded, best-effort compressed video tap that leaves the live decoder and its transport untouched. */
    fun addVideoPacketListener(listener: (MirrorVideoPacket) -> Unit): Closeable {
        synchronized(videoObserverLock) {
            videoPacketListeners += listener
            val activeGeneration = generation.get()
            if (videoObserverGeneration == activeGeneration) {
                recentVideoPackets.forEach { packet -> runCatching { listener(packet) } }
            }
        }
        return Closeable { videoPacketListeners.remove(listener) }
    }

    private fun publishVideoPacket(runId: Long, packet: BoundedScrcpyPacketFeed.Packet): Unit = publishVideoPacket(
        runId,
        MirrorVideoPacket(
            sourcePtsUs = packet.ptsUs,
            config = packet.config,
            keyFrame = packet.keyFrame,
            data = packet.data,
            width = packet.width,
            height = packet.height,
            receivedAtMs = packet.receivedAtMs,
            receivedAtNanos = packet.enqueuedNs,
            connectionEpoch = packet.connectionEpoch,
            sequence = 0,
            codecId = packet.codecId,
        )
    )

    private fun publishVideoPacket(runId: Long, packet: MirrorVideoPacket): Unit = synchronized(videoObserverLock) {
        if (generation.get() != runId || videoObserverGeneration != runId ||
            videoObserverConnectionEpoch != packet.connectionEpoch
        ) {
            return
        }
        val observed = packet.copy(sequence = videoSequence.incrementAndGet())
        when {
            observed.config -> {
                recentVideoPackets.clear()
                recentVideoBytes = 0
                latestVideoConfig = observed
                waitingForRecentKeyFrame = true
                rememberVideoPacket(observed)
            }
            observed.keyFrame -> {
                recentVideoPackets.clear()
                recentVideoBytes = 0
                latestVideoConfig?.let(::rememberVideoPacket)
                waitingForRecentKeyFrame = false
                rememberVideoPacket(observed)
            }
            !waitingForRecentKeyFrame -> rememberVideoPacket(observed)
        }
        videoPacketListeners.forEach { listener -> runCatching { listener(observed) } }
    }

    /** Must be called without [lock]; observer callbacks and lifecycle locks never nest. */
    private fun clearRecentVideoPackets(runId: Long) = synchronized(videoObserverLock) {
        if (generation.get() != runId) return@synchronized
        clearRecentVideoPacketsLocked(runId, null)
    }

    /** Invalidates replay state before LIVE is published for each new transport connection. */
    private fun beginVideoConnection(runId: Long): Long? {
        val epoch = videoConnectionEpoch.incrementAndGet()
        synchronized(videoObserverLock) {
            if (generation.get() != runId) return null
            clearRecentVideoPacketsLocked(runId, epoch)
        }
        return epoch
    }

    private fun clearRecentVideoPacketsLocked(runId: Long, connectionEpoch: Long?) {
        recentVideoPackets.clear()
        recentVideoBytes = 0
        latestVideoConfig = null
        waitingForRecentKeyFrame = true
        videoObserverGeneration = runId
        videoObserverConnectionEpoch = connectionEpoch
    }

    private fun rememberVideoPacket(packet: MirrorVideoPacket) {
        if (packet.data.size > MAX_RECENT_VIDEO_BYTES) {
            recentVideoPackets.clear()
            recentVideoBytes = 0
            waitingForRecentKeyFrame = true
            return
        }
        if (recentVideoBytes + packet.data.size > MAX_RECENT_VIDEO_BYTES || recentVideoPackets.size >= MAX_RECENT_VIDEO_PACKETS) {
            recentVideoPackets.clear()
            recentVideoBytes = 0
            waitingForRecentKeyFrame = true
            latestVideoConfig?.takeIf { it.data.size <= MAX_RECENT_VIDEO_BYTES }?.let { config ->
                recentVideoPackets.addLast(config)
                recentVideoBytes += config.data.size
            }
            return
        }
        recentVideoPackets.addLast(packet)
        recentVideoBytes += packet.data.size
    }

    fun send(command: MirrorControlCommand): Boolean {
        val active = synchronized(lock) {
            if (snapshotValue.state != EmbeddedMirrorState.LIVE) return false
            connection
        } ?: return false
        return runCatching { active.sendControl(ScrcpyControlEncoder.encode(command)); true }
            .getOrElse { failure ->
                // Closing the connection wakes a blocked decoder so the session loop can perform
                // its bounded reconnect sequence instead of leaving the UI stuck in RECONNECTING.
                runCatching { active.close() }
                synchronized(lock) {
                    if (connection === active && snapshotValue.state == EmbeddedMirrorState.LIVE) {
                        publishLocked(snapshotValue.copy(state = EmbeddedMirrorState.RECONNECTING, error = diagnostic(failure)))
                    }
                }
                false
            }
    }

    fun sendTouch(
        mapper: MirrorCoordinateMapper,
        action: MirrorTouchAction,
        pointerId: Long,
        viewportX: Float,
        viewportY: Float,
        pressure: Float = 1f,
        actionButton: Long = 0,
        buttons: Long = 0,
    ): Boolean {
        // Only a press is confined to the picture; MOVE/UP/CANCEL clamp to its edge so a touch that
        // started inside and ends in the letterbox still releases (else the device stays pressed).
        val point = mapper.map(viewportX, viewportY, clamp = action != MirrorTouchAction.DOWN) ?: return false
        return send(
            MirrorControlCommand.Touch(
                action = action,
                pointerId = pointerId,
                x = point.x,
                y = point.y,
                pressure = pressure,
                actionButton = actionButton,
                buttons = buttons,
                screenWidth = mapper.screenWidth,
                screenHeight = mapper.screenHeight,
            ),
        )
    }

    override fun close() {
        synchronized(lock) { closed = true }
        stop()
        frameBuffer.close()
        decoder?.close()
        directDecoder?.close()
    }

    private fun runSession(runId: Long, serial: String, options: MirrorStreamOptions) {
        var attempt = 0
        while (isCurrent(runId)) {
            if (attempt > 0) {
                if (!prepareReconnectAttempt(runId, attempt)) return
            }
            var opened: EmbeddedMirrorConnection? = null
            try {
                val openedConnection = transport.open(serial, options)
                opened = openedConnection
                val connectionEpoch = beginVideoConnection(runId)
                if (connectionEpoch == null) {
                    runCatching { openedConnection.close() }
                    return
                }
                if (!publishLiveOrAbort(runId, openedConnection, attempt)) return
                when (pumpVideo(runId, openedConnection, connectionEpoch, options.videoCodec.scrcpyId)) {
                    VideoPumpOutcome.ABORTED -> return
                    VideoPumpOutcome.STREAM_ENDED -> throw IllegalStateException("mirror video stream ended")
                }
            } catch (failure: Throwable) {
                runCatching { opened?.close() }
                synchronized(lock) {
                    if (connection === opened) connection = null
                    if (!isCurrentLocked(runId)) return
                }
                if (attempt++ >= maxReconnectAttempts) {
                    synchronized(lock) {
                        if (isCurrentLocked(runId)) {
                            publishLocked(
                                snapshotValue.copy(
                                    state = EmbeddedMirrorState.FAILED,
                                    reconnectAttempt = attempt,
                                    error = diagnostic(failure),
                                ),
                            )
                            worker = null
                        }
                    }
                    return
                }
            }
        }
    }

    /** Publishes RECONNECTING and waits out the backoff delay. False means the run was
     * superseded (by [stop]/restart) while doing so, so [runSession] must abort without
     * publishing FAILED. Split out of [runSession] to keep it under detekt's cyclomatic-
     * complexity/return-count thresholds; behaviour is unchanged. */
    private fun prepareReconnectAttempt(runId: Long, attempt: Int): Boolean {
        synchronized(lock) {
            if (!isCurrentLocked(runId)) return false
            publishLocked(
                snapshotValue.copy(
                    state = EmbeddedMirrorState.RECONNECTING,
                    reconnectAttempt = attempt,
                    error = null,
                ),
            )
        }
        return sleepBeforeReconnect()
    }

    /** Marks [opened] as the live connection and publishes LIVE, or closes it and returns false
     * when the run was superseded while the transport was opening. Split out of [runSession] to
     * keep it under detekt's cyclomatic-complexity/return-count thresholds; behaviour unchanged. */
    private fun publishLiveOrAbort(runId: Long, opened: EmbeddedMirrorConnection, attempt: Int): Boolean {
        synchronized(lock) {
            if (!isCurrentLocked(runId)) {
                opened.close()
                return false
            }
            connection = opened
            publishLocked(
                snapshotValue.copy(
                    state = EmbeddedMirrorState.LIVE,
                    reconnectAttempt = attempt,
                    error = null,
                ),
            )
        }
        return true
    }

    /** Pumps decoded video for one live connection until the stream ends or the run is
     * superseded. Split out of [runSession] to keep it under detekt's cyclomatic-complexity/
     * long-method/return-count thresholds; control flow and every branch are unchanged — this is
     * exactly the body that used to sit inline in [runSession]. */
    private fun pumpVideo(
        runId: Long,
        opened: EmbeddedMirrorConnection,
        connectionEpoch: Long,
        codecId: Int,
    ): VideoPumpOutcome {
        if (directDecoder != null) {
            val packetFeed = BoundedScrcpyPacketFeed(
                opened.videoInput,
                connectionEpoch = connectionEpoch,
                onPacket = { packet -> publishVideoPacket(runId, packet) },
            )
            try {
                if (directFallbackActive.get()) {
                    val fallback = directFallbackDecoder
                        ?: error("Direct mirror fallback is active without a Compose decoder")
                    decodeComposeFallback(packetFeed, fallback, runId, codecId)
                } else {
                    val directSink = requireNotNull(onDirectFrame)
                    try {
                        directDecoder.decode(packetFeed) { frame ->
                            if (isCurrent(runId)) {
                                // Native presentation is already queued off the packet reader.
                                // Publish only a size change, never one Compose/AWT task per frame.
                                directSink(frame)
                                val info = frame
                                synchronized(lock) {
                                    if (isCurrentLocked(runId) && snapshotValue.frameInfo?.let {
                                            it.width != info.width || it.height != info.height
                                        } != false
                                    ) {
                                        publishLocked(
                                            snapshotValue.copy(
                                                frame = null,
                                                frameInfo = info,
                                                droppedFrames = packetFeed.droppedPackets,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    } catch (failure: Throwable) {
                        // stop()/restart() interrupts a reader blocked waiting for the next
                        // packet. That is cancellation of this run, not a renderer failure;
                        // don't switch the same connection to Compose while it is closing.
                        if (!isCurrent(runId)) return VideoPumpOutcome.ABORTED
                        // Keep the only live scrcpy connection and packet reader. The bounded
                        // feed starts a new GOP boundary before the Compose decoder consumes
                        // it, so a native VideoToolbox failure never opens a second encoder.
                        val fallback = directFallbackDecoder
                        if (fallback == null) throw failure
                        directFallbackActive.set(true)
                        onDirectDecoderFailure?.invoke(failure)
                        decodeComposeFallback(packetFeed, fallback, runId, codecId)
                    }
                }
            } finally {
                packetFeed.close()
            }
        } else {
            // Keep the established bounded Annex-B path for Compose on nonnative
            // platforms. The packet-preserving fan-out is only needed by the direct
            // VideoToolbox route and its same-socket fallback.
            val composeFeed = BoundedScrcpyAnnexBFeed(
                opened.videoInput,
                connectionEpoch = connectionEpoch,
                onPacket = { packet -> publishVideoPacket(runId, packet) },
            )
            try {
                requireNotNull(decoder).decode(composeFeed.input, codecId) { frame ->
                    if (isCurrent(runId)) {
                        frameBuffer.offer(frame)
                        synchronized(lock) {
                            if (isCurrentLocked(runId)) {
                                publishLocked(
                                    snapshotValue.copy(
                                        frame = frame,
                                        frameInfo = null,
                                        droppedFrames = frameBuffer.droppedFrames(),
                                    ),
                                )
                            }
                        }
                    }
                }
            } finally {
                composeFeed.close()
            }
        }
        return if (isCurrent(runId)) VideoPumpOutcome.STREAM_ENDED else VideoPumpOutcome.ABORTED
    }

    private fun sleepBeforeReconnect(): Boolean = try {
        Thread.sleep(reconnectDelay.toMillis().coerceAtLeast(0))
        isCurrent(generation.get())
    } catch (_: InterruptedException) {
        false
    }

    /** Once native presentation fails, keep the handle on Compose across every transport retry. */
    private fun decodeComposeFallback(feed: BoundedScrcpyPacketFeed, fallback: H264Decoder, runId: Long, codecId: Int) {
        val composeFeed = feed.switchToCompose()
        try {
            fallback.decode(composeFeed.input, codecId) { frame ->
                if (isCurrent(runId)) {
                    frameBuffer.offer(frame)
                    synchronized(lock) {
                        if (isCurrentLocked(runId)) {
                            publishLocked(snapshotValue.copy(frame = frame, frameInfo = null, droppedFrames = frameBuffer.droppedFrames()))
                        }
                    }
                }
            }
        } finally {
            composeFeed.close()
        }
    }

    /**
     * Detaches the current connection/worker under [lock] without closing or joining either — the
     * actual close (which can block on adb subprocess cleanup) happens after the lock is released;
     * see the call sites in [start]/[stop].
     */
    private fun detachLocked(): EmbeddedMirrorConnection? {
        val previous = connection
        connection = null
        worker?.interrupt()
        worker = null
        return previous
    }

    private fun isCurrent(runId: Long): Boolean = synchronized(lock) { isCurrentLocked(runId) }

    private fun isCurrentLocked(runId: Long): Boolean = !stopping && generation.get() == runId

    private fun publishLocked(next: EmbeddedMirrorSnapshot) {
        snapshotValue = next
        runCatching { listener(next) }
    }

    private fun diagnostic(failure: Throwable): String = failure.message?.take(300)
        ?.ifBlank { null }
        ?: failure::class.simpleName
        ?: "Mirror transport failed"

    companion object {
        private const val MIRROR_STOP_JOIN_MS = 1_000L
        private const val MAX_RECENT_VIDEO_BYTES = 8L * 1024 * 1024
        private const val MAX_RECENT_VIDEO_PACKETS = 180
    }
}

/** JavaCV/FFmpeg decoder for raw H.264, H.265 and AV1 streams exposed by scrcpy. */
internal class JavaCvH264Decoder : H264Decoder {
    override fun decode(input: InputStream, onFrame: (MirrorFrame) -> Unit) =
        decode(input, CaptureVideoCodec.H264.scrcpyId, onFrame)

    override fun decode(input: InputStream, codecId: Int, onFrame: (MirrorFrame) -> Unit) {
        awaitFfmpegNatives()
        // A live socket is never seekable or EOF-terminated. The default InputStream constructor
        // allocates a near-Integer.MAX_VALUE seek buffer; FFmpeg then tries to fill/seek it before
        // probing, so start() waits forever and the UI reports transport LIVE with no frame. A
        // zero maximum size disables that buffering, and start(false) avoids an EOF-dependent full
        // stream-info scan while still probing the H.264 codec.
        guardedFrameGrabber(input, 0, MIRROR_FFMPEG_FORMATS).use { grabber ->
            grabber.format = when (codecId) {
                CaptureVideoCodec.H264.scrcpyId -> "h264"
                // Capture no longer requests H.265; kept so an HEVC stream still decodes.
                ScrcpyCodecIds.H265 -> "hevc"
                // scrcpy emits AV1 low-overhead OBUs; FFmpeg's `obu` demuxer reads that format,
                // while `av1` expects Annex-B and can report no sequence header/dimensions.
                CaptureVideoCodec.AV1.scrcpyId -> "obu"
                else -> throw IOException("Unsupported scrcpy video codec id 0x${codecId.toUInt().toString(16)}")
            }
            grabber.setOption("fflags", "nobuffer")
            // 32-bit output lets grabImage()'s Frame be bulk-copied straight into pixelsArgb below
            // (see Frame.toMirrorFrame()) instead of via Java2DFrameConverter's BufferedImage +
            // getRGB, which is what made this the hot path on arm64: swscale already logs "No
            // accelerated colorspace conversion" for the default BGR24 output there, and that
            // second, pixel-by-pixel conversion only added more unaccelerated work on top.
            grabber.pixelFormat = AV_PIX_FMT_BGRA
            grabber.start(false)
            while (true) {
                val frame = grabber.grabImage() ?: break
                val mirrorFrame = frame.toMirrorFrame() ?: continue
                onFrame(mirrorFrame)
            }
            grabber.stop()
        }
    }
}

/** Bulk-copies a BGRA [Frame] (see [JavaCvH264Decoder]'s `pixelFormat`) into [MirrorFrame]'s ARGB
 * `pixelsArgb`: read back as little-endian ints, BGRA bytes are ARGB, so each row is one
 * [java.nio.IntBuffer] bulk `get()` rather than a per-pixel conversion. Copies row by row because
 * [Frame.imageStride] can be wider than `imageWidth * 4` (swscale pads rows for alignment — see
 * FFmpegFrameGrabber.initPictureRGB's own comment); null when this frame carries no image data or
 * has non-positive dimensions (grabImage() can return either between calls). Top-level and
 * internal (not private/a decoder member) so it can be unit-tested against a hand-built [Frame]
 * without decoding real H.264. */
internal fun Frame.toMirrorFrame(): MirrorFrame? {
    val buffer = image?.getOrNull(0) as? ByteBuffer ?: return null
    if (imageWidth <= 0 || imageHeight <= 0) return null
    val pixels = IntArray(imageWidth * imageHeight)
    val bytes = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    for (row in 0 until imageHeight) {
        bytes.position(row * imageStride)
        bytes.asIntBuffer().get(pixels, row * imageWidth, imageWidth)
    }
    return MirrorFrame(imageWidth, imageHeight, pixels, timestamp)
}

/** A connection around the ADB-forwarded scrcpy socket. All subprocesses are stopped together. */
internal class AdbScrcpyTransport(
    private val tools: CaptureTools,
    private val runner: CaptureProcessRunner,
    private val assetResolver: ScrcpyServerAssetResolver = ScrcpyServerAssetResolver(),
    private val localRoot: File,
    private val socketConnector: (String, Int) -> Socket = { host, port ->
        Socket().also { it.connect(InetSocketAddress(host, port), SOCKET_CONNECT_TIMEOUT_MS) }
    },
    private val connectTimeout: Duration = Duration.ofSeconds(SOCKET_CONNECT_TIMEOUT_SECONDS),
    private val retryDelay: Duration = Duration.ofMillis(SOCKET_RETRY_DELAY_MS),
    private val serverStartupGrace: Duration = Duration.ofMillis(SERVER_STARTUP_GRACE_MS),
    private val assetIdGenerator: () -> String = { UUID.randomUUID().toString().replace("-", "") },
    // scrcpy-server's session id: 31 non-negative bits, sent as 8 hex digits.
    private val scidGenerator: () -> Int = { Random.nextInt(0, Int.MAX_VALUE) },
) : EmbeddedMirrorTransport {
    @Volatile private var pathStats: MirrorPathStats? = null

    override fun attachStats(stats: MirrorPathStats) {
        pathStats = stats
    }

    override fun open(deviceSerial: String, options: MirrorStreamOptions): EmbeddedMirrorConnection {
        val asset = assetResolver.resolve()
        // Isolate every deploy. A reconnect or a second runtime can still be tearing down its old
        // server while this one is being deployed; sharing a fixed path lets old cleanup remove or
        // truncate the new jar. The device log showed the correct command with a zero-byte jar.
        val assetId = assetIdGenerator().filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        require(assetId.isNotBlank()) { "Embedded mirror asset id cannot be blank" }
        val localAsset = File(localRoot, "scrcpy-server-${asset.descriptor.version}-$assetId.jar")
        asset.materialize(localAsset)
        check(localAsset.length() == asset.bytes.size.toLong()) {
            "Unable to materialize embedded scrcpy server: expected ${asset.bytes.size} bytes, " +
                "wrote ${localAsset.length()}"
        }
        val remoteAsset = "/data/local/tmp/indagium-scrcpy-server-${asset.descriptor.version}-$assetId.jar"
        var localPort: Int? = null
        var server: com.indagium.capture.RunningCaptureProcess? = null
        return try {
            val pushed = runner.run(tools.adbSpec(deviceSerial, "push", localAsset.absolutePath, remoteAsset))
            check(!pushed.timedOut && pushed.exitCode == 0) {
                "Unable to deploy embedded scrcpy server: ${pushed.stderrText().trim().take(300)}"
            }
            verifyRemoteAsset(deviceSerial, remoteAsset, asset.descriptor.sha256)
            // Without an scid the server listens on the bare `scrcpy` socket, which scrcpy 1.x on
            // the host (Ubuntu 20.04's apt build is 1.12.1) hard-codes for its own adb tunnel. A
            // running capture then squats that name, so the external "scrcpy window" exits before
            // showing anything. A per-connection scid makes the socket `scrcpy_<scid>` instead.
            val scid = "%08x".format(scidGenerator())
            val forwarded = runner.run(tools.adbSpec(deviceSerial, "forward", "tcp:0", "localabstract:scrcpy_$scid"))
            check(!forwarded.timedOut && forwarded.exitCode == 0) {
                "Unable to create embedded scrcpy tunnel: ${forwarded.stderrText().trim().take(300)}"
            }
            localPort = forwarded.stdoutText().trim().lineSequence().lastOrNull()?.toIntOrNull()
            checkNotNull(localPort) { "adb did not return a local tunnel port" }
            val serverArguments = buildList {
                add(asset.descriptor.version)
                add("scid=$scid")
                // We establish adb forward before launching the server. In forward mode the
                // server accepts sockets in a fixed order: video, then audio (if requested), then
                // control.
                add("tunnel_forward=true")
                add("control=true")
                add("audio=${options.audio}")
                add("video=true")
                // Frame-meta protocol (verified against the pinned v4.1 server's
                // device/Streamer.java / device/DesktopConnection.java): a 4-byte codec-id header
                // per stream, then a 12-byte PTS+flags header before every packet (and periodic
                // 12-byte session-meta records carrying width/height — see ScrcpyPacketReader's
                // doc). This replaces raw_stream=true, which stripped that metadata and is unusable
                // for muxing a durable recording (no PTS, no config/key-frame boundaries).
                // ScrcpyPacketReader parses this directly for recording; ScrcpyToAnnexBInputStream
                // re-flattens it back to a plain Annex-B stream for the mirror decoder, which never
                // sees this change.
                add("send_device_meta=false")
                add("send_frame_meta=true")
                add("send_stream_meta=true")
                add("send_dummy_byte=false")
                add("max_size=${options.maxSize}")
                add("max_fps=${options.maxFps}")
                // Server options parse this as an integer bit count; the host scrcpy CLI's
                // human-friendly `8M` suffix is not accepted by com.genymobile.scrcpy.Server.
                add("video_bit_rate=${options.serverVideoBitRateBitsPerSecond}")
                if (options.videoCodec != CaptureVideoCodec.H264) {
                    add("video_codec=${options.videoCodec.scrcpyName}")
                    options.videoEncoder?.let { add("video_encoder=$it") }
                    // An advertised encoder may reject the requested dimensions/profile. Let the
                    // server fail so capture falls back to H.264 at the same user settings rather
                    // than silently shrinking the recorded video.
                    add("downsize_on_error=false")
                }
                // A short keyframe interval keeps exact-start snapshot re-encodes cheap and bounds
                // how much of a live recording a fresh connection must wait to resync on — see
                // MirrorStreamOptions.keyFrameIntervalSeconds's doc. "float" matches the type
                // Android's KEY_I_FRAME_INTERVAL expects for this key.
                add("video_codec_options=i-frame-interval:float=${options.keyFrameIntervalSeconds}")
                if (options.audio) {
                    add("audio_codec=opus")
                    addAll(options.audioServerArgs)
                }
            }
            server = runner.start(
                tools.adbSpec(
                    deviceSerial,
                    listOf("shell", "CLASSPATH=$remoteAsset", "app_process", "/", "com.genymobile.scrcpy.Server") + serverArguments,
                ),
            )
            awaitServerStartup(server)
            // adb forward can accept the host-side TCP connection before the device-side
            // localabstract socket exists. Open video first, then audio (if requested), then
            // control, retrying transient refusal/EOF until the bounded deadline. Sockets already
            // opened are torn down on any later failure so the runtime can perform a clean
            // reconnect instead of leaking a partial connection.
            val opened = mutableListOf<Socket>()
            try {
                val video = connectSocketUntilReady("video", localPort, ::prepareVideoSocket)
                opened += video.socket
                val audio = if (options.audio) {
                    connectSocketUntilReady("audio", localPort) { socket -> PreparedSocket(socket, socket.getInputStream()) }
                        .also { opened += it.socket }
                } else {
                    null
                }
                val control = connectSocketUntilReady("control", localPort) { socket -> PreparedSocket(socket, socket.getInputStream()) }
                opened += control.socket
                localAsset.delete()
                AdbScrcpyConnection(
                    video.socket,
                    video.input,
                    audio?.socket,
                    audio?.input,
                    control.socket,
                    requireNotNull(server),
                    runner,
                    tools,
                    deviceSerial,
                    localPort,
                    remoteAsset,
                )
            } catch (failure: Throwable) {
                opened.forEach { socket -> runCatching { socket.close() } }
                throw failure
            }
        } catch (failure: Throwable) {
            runCatching { server?.close() }
            localPort?.let { port ->
                runCatching { runner.run(tools.adbSpec(deviceSerial, "forward", "--remove", "tcp:$port")) }
            }
            runCatching { runner.run(tools.adbSpec(deviceSerial, "shell", "rm", "-f", remoteAsset)) }
            localAsset.delete()
            throw failure
        }
    }

    private fun verifyRemoteAsset(deviceSerial: String, remoteAsset: String, expectedSha256: String) {
        val result = runner.run(tools.adbSpec(deviceSerial, "shell", "sha256sum", remoteAsset))
        val actualSha256 = result.stdoutText()
            .lineSequence()
            .map(String::trim)
            .mapNotNull { line -> line.split(Regex("\\s+"), limit = 2).firstOrNull() }
            .firstOrNull { it.matches(Regex("[0-9a-fA-F]{64}")) }
        check(!result.timedOut && result.exitCode == 0 && actualSha256.equals(expectedSha256, ignoreCase = true)) {
            val detail = (result.stderrText().ifBlank { result.stdoutText() }).trim().take(300)
            "Embedded scrcpy server deployment checksum mismatch: expected $expectedSha256, " +
                "device returned ${actualSha256 ?: "no checksum"}${if (detail.isBlank()) "" else " ($detail)"}"
        }
    }

    private fun awaitServerStartup(server: com.indagium.capture.RunningCaptureProcess) {
        val deadline = System.nanoTime() + serverStartupGrace.toNanos().coerceAtLeast(0)
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                throw MirrorTransportCancelled("Embedded mirror server startup was cancelled")
            }
            check(server.isAlive) { "Embedded scrcpy server exited before its socket became ready" }
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) return
            val delayMs = minOf(
                SERVER_STARTUP_POLL_MS,
                (remainingNanos / NANOS_PER_MILLISECOND).coerceAtLeast(1),
            )
            try {
                Thread.sleep(delayMs)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw MirrorTransportCancelled("Embedded mirror server startup was cancelled", interrupted)
            }
        }
    }

    private fun connectSocketUntilReady(
        role: String,
        localPort: Int,
        prepare: (Socket) -> PreparedSocket,
    ): PreparedSocket {
        val deadline = System.nanoTime() + connectTimeout.toNanos().coerceAtLeast(0)
        val counters = pathStats?.countersFor(role)
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                throw MirrorTransportCancelled("Embedded mirror $role socket connection was cancelled")
            }
            try {
                counters?.socketAttempts?.incrementAndGet()
                val socket = socketConnector("127.0.0.1", localPort)
                return try {
                    if (socket.isClosed) throw EOFException("socket closed before $role became ready")
                    prepare(socket).also { counters?.socketConnected() }
                } catch (failure: IOException) {
                    runCatching { socket.close() }
                    throw failure
                }
            } catch (failure: IOException) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) {
                    throw MirrorTransportConnectionException(
                        "Timed out waiting for embedded mirror $role socket after " +
                            "${connectTimeout.toMillis()} ms: ${failure.message ?: failure::class.simpleName}",
                        failure,
                    )
                }
                val delayMs = minOf(
                    retryDelay.toMillis().coerceAtLeast(1),
                    (remainingNanos / NANOS_PER_MILLISECOND).coerceAtLeast(1),
                )
                try {
                    Thread.sleep(delayMs)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw MirrorTransportCancelled(
                        "Embedded mirror $role socket connection was cancelled",
                        interrupted,
                    )
                }
            }
        }
    }

    companion object {
        private const val SOCKET_CONNECT_TIMEOUT_MS = 3_000
        private const val SOCKET_RETRY_DELAY_MS = 40L
        private const val SOCKET_CONNECT_TIMEOUT_SECONDS = 5L
        private const val SERVER_STARTUP_GRACE_MS = 350L
        private const val SERVER_STARTUP_POLL_MS = 25L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }

    private data class PreparedSocket(val socket: Socket, val input: InputStream)

    private fun prepareVideoSocket(socket: Socket): PreparedSocket {
        if (socket.isClosed) throw EOFException("video socket closed before first frame")
        val pushback = PushbackInputStream(socket.getInputStream(), 1)
        val hasTimeout = socket.isConnected
        if (hasTimeout) socket.soTimeout = VIDEO_READINESS_PROBE_TIMEOUT_MS
        try {
            when (val firstByte = try {
                pushback.read()
            } catch (_: SocketTimeoutException) {
                VIDEO_READINESS_TIMEOUT
            }) {
                -1 -> throw EOFException("video socket reached EOF before scrcpy became ready")
                VIDEO_READINESS_TIMEOUT -> pathStats?.video?.probeOutcome?.set(PROBE_TIMEOUT)
                else -> {
                    pushback.unread(firstByte)
                    pathStats?.video?.probeOutcome?.set(PROBE_BYTE)
                }
            }
            return PreparedSocket(socket, pushback)
        } finally {
            if (hasTimeout) runCatching { socket.soTimeout = 0 }
        }
    }
}

internal class MirrorTransportConnectionException(message: String, cause: Throwable) : IOException(message, cause)

internal class MirrorTransportCancelled(message: String, cause: Throwable? = null) : IOException(message, cause)

private class AdbScrcpyConnection(
    private val videoSocket: Socket,
    videoStream: InputStream,
    private val audioSocket: Socket?,
    audioStream: InputStream?,
    private val controlSocket: Socket,
    private val server: com.indagium.capture.RunningCaptureProcess,
    private val runner: CaptureProcessRunner,
    private val tools: CaptureTools,
    private val serial: String,
    private val localPort: Int,
    private val remoteAsset: String,
) : EmbeddedMirrorConnection {
    private val control: OutputStream = controlSocket.getOutputStream()
    override val videoInput: InputStream = videoStream
    override val audioInput: InputStream? = audioStream

    override fun setVideoReadTimeout(timeoutMs: Int) {
        videoSocket.soTimeout = timeoutMs
    }

    override fun sendControl(bytes: ByteArray) = synchronized(control) {
        control.write(bytes)
        control.flush()
    }

    override fun close() {
        runCatching { videoSocket.close() }
        runCatching { audioSocket?.close() }
        runCatching { controlSocket.close() }
        runCatching { server.terminate() }
        runCatching { server.close() }
        runCatching { runner.run(tools.adbSpec(serial, "forward", "--remove", "tcp:$localPort")) }
        runCatching { runner.run(tools.adbSpec(serial, "shell", "rm", "-f", remoteAsset)) }
    }
}

private const val VIDEO_READINESS_PROBE_TIMEOUT_MS = 250
private const val VIDEO_READINESS_TIMEOUT = -2
private const val PROBE_BYTE = 1
private const val PROBE_TIMEOUT = 2
