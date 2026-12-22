@file:Suppress("TooGenericExceptionCaught")

package com.indagium.capture.mirror

import com.indagium.capture.CaptureVideoCodec
import com.indagium.capture.DesktopMicrophoneCapture
import com.indagium.capture.DeviceAudioContinuityClock
import com.indagium.capture.MICROPHONE_OFF_ID
import com.indagium.capture.MicrophonePermissionDeniedException
import com.indagium.capture.StreamingMkvWriter
import com.indagium.capture.TimelineOpusAudio
import com.indagium.capture.captureNativeFailureDiagnostic
import com.indagium.capture.hasNativeLinkageFailure
import com.indagium.capture.microphoneFailureIndicatesPermissionDenied
import com.indagium.debug.AppLogger
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_AV1
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Owns one embedded scrcpy device stream end to end for [com.indagium.capture.CaptureRecorder]:
 * opens the transport, parses the frame-meta protocol directly (no Annex-B re-flattening — the
 * muxer needs real PTS/config/key-frame boundaries, unlike the mirror-only path in
 * [EmbeddedMirrorRuntime]/[ScrcpyToAnnexBInputStream]), writes video (+ optional audio) straight
 * into [StreamingMkvWriter], and reconnects with PTS continuity on a stream drop. A live mirror
 * decoder can be attached/detached at any time via [attachDecoder]/[detachDecoder] without
 * disturbing the recording — see [BoundedAnnexBFeed] for how a slow/stalled decoder is kept from
 * ever blocking the socket reader that also feeds the muxer.
 *
 * Not currently wired to share one server session with a live [EmbeddedMirrorRuntime] connection —
 * see this class's call site in `CaptureRecorder` for the current scope.
 */
internal class EmbeddedDeviceSession(
    private val transport: EmbeddedMirrorTransport,
    private val muxer: StreamingMkvWriter,
    private val elapsedMillis: () -> Long,
    private val maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECT_ATTEMPTS,
    private val reconnectDelay: Duration = Duration.ofMillis(DEFAULT_RECONNECT_DELAY_MS),
    private val onDiagnostic: (String) -> Unit = {},
    private val onVideoStartElapsedMs: (Long) -> Unit = {},
    // Test-only observability seam (mirrors FfmpegCaptureVideoExporter's reencodeDiagnosticsHook
    // pattern): production never sets this; tests use it to verify the actual output PTS sequence
    // — including across a reconnect — without needing to decode the (often synthetic, non-H.264)
    // packet bytes a unit test writes. See EmbeddedDeviceSessionTest.
    private val onVideoPacketWrittenHook: ((ptsUs: Long, keyFrame: Boolean) -> Unit)? = null,
    private val onAudioPacketWrittenHook: ((ptsUs: Long) -> Unit)? = null,
    private val microphoneDeviceId: String = MICROPHONE_OFF_ID,
    // Test seam: production opens the real desktop input, which unit tests must never touch.
    private val openMicrophone: (onPcm: (Long, ShortArray) -> Unit, onFailure: (Throwable) -> Unit) -> Closeable =
        { onPcm, onFailure -> DesktopMicrophoneCapture.open(microphoneDeviceId, elapsedMillis, onPcm, onFailure, onDiagnostic) },
) : Closeable {
    private val lock = Any()

    /** Serializes audio packet writes with the connection-epoch change at reconnect. */
    private val audioEpochLock = Any()

    /** Lock-free progress counters for the host video/audio path; see [MirrorPathStats]. */
    val pathStats = MirrorPathStats(elapsedMillis)

    init {
        transport.attachStats(pathStats)
    }

    private val generation = AtomicLong(0)
    private var worker: Thread? = null
    private var stopping = false

    // Set only by close(), under [lock]: the muxer is finalized then, so a start() that lost the race
    // (stop pressed while the capture was still starting) must not open a device connection again.
    private var closed = false
    private var currentConnection: EmbeddedMirrorConnection? = null

    @Volatile private var activeVideoCodecId = CaptureVideoCodec.H264.scrcpyId

    @Volatile private var requestedAdvancedVideoCodec = false

    @Volatile private var videoCodecHeaderReady = CountDownLatch(0)

    private var connectionSnapshotValue = EmbeddedMirrorSnapshot()

    // This session's own device-connection state (CONNECTING/LIVE/RECONNECTING/FAILED),
    // independent of whether a mirror decoder is attached: a shared mirror source
    // (EmbeddedMirrorHandle.createShared in ui/) layers frame data on top of this same snapshot,
    // via addConnectionListener — registered lazily, whenever a mirror actually attaches, rather
    // than at construction time (CaptureRecorder builds this session before any mirror UI exists to
    // listen), so the panel's Connect/Disconnect state reflects the recording session's own
    // reconnects even though nothing may be listening at all for most of a capture's lifetime.
    private val connectionListeners = CopyOnWriteArrayList<(EmbeddedMirrorSnapshot, Long) -> Unit>()
    private var connectionSnapshotVersion = 0L
    private val videoObserverLock = Any()
    private val videoPacketListeners = CopyOnWriteArrayList<(MirrorVideoPacket) -> Unit>()
    private val recentVideoPackets = ArrayDeque<MirrorVideoPacket>()
    private val videoSequence = AtomicLong(0)
    private val videoConnectionEpoch = AtomicLong(0)
    private var videoObserverGeneration = 0L
    private var videoObserverConnectionEpoch: Long? = null
    private var recentVideoBytes = 0L
    private var latestVideoConfigPacket: MirrorVideoPacket? = null
    private var waitingForRecentVideoKeyFrame = true

    /** Registers [listener] for every future connection-state change and immediately replays the
     * current one. The returned [Closeable] unregisters it. */
    fun addConnectionListener(listener: (EmbeddedMirrorSnapshot, Long) -> Unit): Closeable {
        connectionListeners.add(listener)
        val (snapshot, version) = synchronized(lock) { connectionSnapshotValue to connectionSnapshotVersion }
        runCatching { listener(snapshot, version) }
        return Closeable { connectionListeners.remove(listener) }
    }

    /** Subscribes to the packet stream already being written to the capture, with a bounded config/GOP pre-roll. */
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

    // Video PTS bookkeeping — survives reconnects, protected by [lock].
    // @Volatile so connection/error paths can inspect whether the output stream was configured.
    @Volatile private var muxerStarted = false
    private var firstAnchorPtsUs: Long? = null

    /** False between a reconnect and its first video packet's host-clock re-anchor. */
    private var videoConnectionAnchorReady = false
    private var activeStreamEpoch: Long? = null
    private var ptsOffsetUs = 0L
    private var lastOutputPtsUs = -1L
    private var pendingWidth = 0
    private var pendingHeight = 0
    private var audioStarted = false
    private val videoAnchorElapsedMs = AtomicLong(NO_VIDEO_ANCHOR)

    @Volatile private var mixedAudio: TimelineOpusAudio? = null

    @Volatile private var microphoneCapture: Closeable? = null
    private var deviceAudioDecoder: OpusPcmDecoder? = null

    // Smooths scrcpy's own jittery per-packet audio pts into sample-count-continuous chunk starts
    // before they reach the mixer — see DeviceAudioContinuityClock's KDoc for why the click this
    // fixes happened and why it isn't just MonotonicMicrophoneSampleClock reused. Only used on the
    // mixed (microphone + device audio) path; reset alongside deviceAudioDecoder whenever a fresh
    // audio config arrives (pumpAudioPackets), since that decoder/stream restart has no sample-count
    // relationship to whatever this clock was tracking before.
    private val deviceAudioContinuity = DeviceAudioContinuityClock(OPUS_SAMPLE_RATE_HZ)

    /** The most recent video SPS/PPS config bytes seen — replayed to a decoder that
     * [attachDecoder]es after the original config packet already went by. See that function's doc. */
    private var lastConfigBytes: ByteArray? = null

    // Coordinates the muxer's one-time start against BOTH sockets, not just video: video packets
    // start flowing well before a device's MediaCodec-based audio encoder finishes its (async)
    // setup, so without this, video's first config packet would call muxer.start() before audio's
    // config ever arrived — and StreamingMkvWriter.addAudio() refuses a stream once the header is
    // already written, silently leaving the recording video-only with no audio track at all. See
    // EmbeddedDeviceSessionTest's audio-arrives-late tests and this file's own bug history.
    private var audioResolved = false
    private var pendingAudioExtradata: ByteArray? = null

    // Attached mirror decoder — independent of the recording/reconnect lifecycle above. Exactly
    // one feed is live at a time. The packet-preserving branch keeps the recording's source PTS
    // and access-unit boundaries for VideoToolbox/Metal, while the Annex-B branch remains the
    // portable JavaCV/Compose fallback.
    private var decoderFeed: BoundedAnnexBFeed? = null
    private var directDecoderFeed: BoundedScrcpyPacketFeed? = null
    private var decoderThread: Thread? = null
    private var attachedDecoder: Closeable? = null

    // Live audio playback (ui/EmbeddedMirrorPanel's speaker toggle) — independent of both the
    // recording/reconnect lifecycle and the video decoder attach/detach above. Tees the same raw
    // Opus config/packets the muxer sees (see feedLiveAudio's doc for why this is a separate,
    // earlier tee point rather than reusing writeAudioFrame's muxer-anchored path), decoupled from
    // whether a live audio listener happens to be attached right now.
    @Volatile private var audioRequestedFlag = false
    private var lastAudioConfigBytes: ByteArray? = null
    private var attachedLiveAudio: LiveAudioSink? = null

    /** Whether the current (or most recent) [start] requested an audio stream at all — the UI gates
     * its live-audio speaker toggle on this so it never shows when there is nothing to play. Reads a
     * `@Volatile` field directly, same rationale as [hasStartedVideo]: no lock needed, and taking one
     * here would risk the same cross-object deadlock that field's doc describes. */
    fun hasAudioStream(): Boolean = audioRequestedFlag

    /** Adds mirror decode/presentation status to the active capture diagnostics drawer. */
    fun reportMirrorDiagnostic(message: String) = onDiagnostic("Embedded mirror: $message")

    /**
     * Attaches a live audio player to this session's own audio stream. At most one is attached at a
     * time; attaching a new one detaches and closes any previous one first. Safe to call whether or
     * not audio is actually flowing yet — [feedLiveAudio] simply has nothing to deliver until it
     * does. Mirrors [attachDecoder]'s "replay the last config to a late attacher" pattern: a listener
     * that attaches after the one-time Opus config packet already went by is handed it explicitly
     * here, since [OpusPcmDecoder] can't produce anything without it.
     */
    fun attachLiveAudio(sink: LiveAudioSink) {
        detachLiveAudio()
        val replayConfig = synchronized(lock) {
            attachedLiveAudio = sink
            lastAudioConfigBytes
        }
        replayConfig?.let { bytes -> runCatching { sink.onAudioConfig(bytes) } }
    }

    fun detachLiveAudio() {
        val sink = synchronized(lock) {
            val current = attachedLiveAudio
            attachedLiveAudio = null
            current
        }
        runCatching { sink?.close() }
    }

    fun start(deviceSerial: String, options: MirrorStreamOptions) {
        val (runId, retiredWorker, retiredConnection) = synchronized(lock) {
            if (closed) return
            stopping = false
            audioRequestedFlag = options.audio
            activeVideoCodecId = options.videoCodec.scrcpyId
            requestedAdvancedVideoCodec = options.videoCodec != CaptureVideoCodec.H264
            videoCodecHeaderReady = CountDownLatch(1)
            isStopped = false
            val runId = generation.incrementAndGet()
            val retiredWorker = worker
            val retiredConnection = currentConnection
            worker = null
            currentConnection = null
            Triple(runId, retiredWorker, retiredConnection)
        }
        retiredWorker?.interrupt()
        clearRecentVideoPackets(runId)
        runCatching { retiredConnection?.close() }
        // Publish outside [lock], before starting the worker, so a fast fake transport cannot
        // publish LIVE before CONNECTING while listeners never run inside the lifecycle lock.
        if (!publishConnectionSnapshotIfCurrent(
                runId,
                EmbeddedMirrorSnapshot(EmbeddedMirrorState.CONNECTING, deviceSerial = deviceSerial),
            )
        ) {
            return
        }
        if (!isCurrent(runId)) return
        startMicrophoneIfRequested(runId)
        synchronized(lock) {
            if (!stopping && generation.get() == runId) {
                worker = thread(name = "embedded-recording-$deviceSerial", isDaemon = true) {
                    runSession(runId, deviceSerial, options)
                }
            }
        }
    }

    fun stop() {
        isStopped = true
        videoCodecHeaderReady.countDown()
        val threadToJoin: Thread?
        val connectionToClose: EmbeddedMirrorConnection?
        val stoppedGeneration = synchronized(lock) {
            stopping = true
            val stoppedGeneration = generation.incrementAndGet()
            threadToJoin = worker
            worker = null
            connectionToClose = currentConnection
            currentConnection = null
            stoppedGeneration
        }
        clearRecentVideoPackets(stoppedGeneration)
        publishConnectionSnapshot(EmbeddedMirrorSnapshot())
        runCatching { connectionToClose?.close() }
        if (threadToJoin !== Thread.currentThread()) threadToJoin?.join(STOP_JOIN_MS)
        detachDecoder()
        detachLiveAudio()
        runCatching { microphoneCapture?.close() }
        microphoneCapture = null
        runCatching { mixedAudio?.close() }
        mixedAudio = null
        // The audio pump decodes with this native codec under [audioEpochLock]; freeing it unguarded
        // could release it in the middle of a decode.
        synchronized(audioEpochLock) {
            runCatching { deviceAudioDecoder?.close() }
            deviceAudioDecoder = null
        }
    }

    /**
     * True once at least one video packet has actually reached the muxer — the point at which
     * [onVideoStartElapsedMs] has already fired with the capture-clock anchor.
     *
     * Deliberately reads the muxer's `@Volatile` written-video flag rather than taking `lock` or the
     * writer's monitor: `CaptureRecorder`'s watchdog thread calls this from inside its OWN lock
     * (`publishLocked`/`runWatchdog`), and this session's worker thread separately calls back into
     * `CaptureRecorder` (via `elapsedMillis`) from inside *this* lock — two objects each acquiring
     * the other's lock while holding their own is a deadlock, not just contention. A plain volatile
     * read needs no lock at all and closes that cycle from this side (and a slow disk write holding
     * the writer's monitor cannot stall the watchdog either).
     */
    fun hasStartedVideo(): Boolean = muxer.hasWrittenVideo()

    /**
     * True once the first video *frame* (non-config packet) has reached this session's pump and
     * [onVideoStartElapsedMs] was about to fire — the moment `CaptureRecorder` logs "Video recording
     * received its first packet". Lock-free (an atomic), for the same reason as [hasStartedVideo];
     * the no-video diagnostic polls it from its own thread.
     */
    fun hasReceivedFirstVideoPacket(): Boolean = videoAnchorElapsedMs.get() != NO_VIDEO_ANCHOR

    /** True once [stop]/[close] was called; lock-free so the diagnostic watcher can stop polling. */
    @Volatile
    var isStopped: Boolean = false
        private set

    /** This session's own device-connection state — see [onConnectionSnapshot]. Never carries a
     * [MirrorFrame]; a shared mirror source overlays its own decoded frames on top of this. */
    fun connectionSnapshot(): EmbeddedMirrorSnapshot = synchronized(lock) { connectionSnapshotValue }

    /**
     * Callable whether or not the caller already holds [lock] itself — no, actually: callers must
     * NOT already hold [lock] when calling this. It takes the lock itself just long enough to
     * update [connectionSnapshotValue], then releases it before notifying [connectionListeners] —
     * an external listener (e.g. a shared mirror source's own state) must never be invoked while
     * this session's lock is held, or a listener that needs its own lock (which some other thread
     * might be holding while trying to call back into *this* session) creates the same kind of
     * lock-order deadlock this function's callers were once written to avoid only by accident.
     */
    private fun publishConnectionSnapshot(snapshot: EmbeddedMirrorSnapshot) {
        updateConnectionSnapshot(snapshot, runId = null)
    }

    /**
     * Updates the visible connection state only while the worker that produced it is still this
     * session's current run. The lock is released before listeners run, so they also receive a
     * monotonic version and can reject a stale callback delivered after Stop's DISCONNECTED state.
     */
    private fun publishConnectionSnapshotIfCurrent(runId: Long, snapshot: EmbeddedMirrorSnapshot): Boolean =
        updateConnectionSnapshot(snapshot, runId)

    private fun updateConnectionSnapshot(snapshot: EmbeddedMirrorSnapshot, runId: Long?): Boolean {
        val (listeners, version) = synchronized(lock) {
            if (runId != null && (stopping || generation.get() != runId)) return false
            connectionSnapshotValue = snapshot
            connectionSnapshotVersion++
            connectionListeners.toList() to connectionSnapshotVersion
        }
        listeners.forEach { listener -> runCatching { listener(snapshot, version) } }
        return true
    }

    fun sendControl(bytes: ByteArray): Boolean {
        val connection = synchronized(lock) { currentConnection } ?: return false
        return runCatching { connection.sendControl(bytes); true }.getOrDefault(false)
    }

    /** Pins a sequence of input events to one live connection; a reconnect must never split a held touch across servers. */
    fun gestureControl(): MirrorGestureControl? {
        val active = synchronized(lock) {
            currentConnection.takeIf { !stopping && connectionSnapshotValue.state == EmbeddedMirrorState.LIVE }
        } ?: return null
        val screen = synchronized(videoObserverLock) { recentVideoPackets.lastOrNull() ?: latestVideoConfigPacket } ?: return null
        if (screen.width <= 0 || screen.height <= 0) return null
        return MirrorGestureControl(screen.width, screen.height) { bytes ->
            val current = synchronized(lock) { !stopping && currentConnection === active }
            val sameScreen = synchronized(videoObserverLock) {
                val latest = recentVideoPackets.lastOrNull() ?: latestVideoConfigPacket
                latest?.connectionEpoch == screen.connectionEpoch && latest.width == screen.width && latest.height == screen.height
            }
            current && sameScreen && runCatching { active.sendControl(bytes); true }.getOrDefault(false)
        }
    }

    /**
     * Attaches a live mirror decoder to this same device stream. Safe to call whether or not the
     * session is currently connected — frames simply resume once a connection exists. Detaches any
     * previously attached decoder first.
     *
     * A decoder normally attaches *after* recording (and therefore the one-time SPS/PPS config
     * packet) has already started — the whole point of sharing one session — so it must be handed
     * the most recently seen config explicitly here; [BoundedAnnexBFeed] otherwise only forwards
     * packets that arrive *after* it was created, and an H.264 decoder that never saw SPS/PPS can
     * never produce a frame ("non-existing PPS referenced"). [BoundedAnnexBFeed] itself starts in
     * its "drop until next key frame" state, so any delta frame already in flight when this feed is
     * created is discarded rather than fed to a decoder with no reference picture yet.
     */
    fun attachDecoder(decoder: H264Decoder, onFrame: (MirrorFrame) -> Unit) {
        detachDecoderInternal(releaseCodecWaiter = false)
        val feed = BoundedAnnexBFeed()
        val replayConfig = synchronized(lock) {
            decoderFeed = feed
            attachedDecoder = decoder
            lastConfigBytes
        }
        replayConfig?.let { decoderVideoConfigPayload(activeVideoCodecId, it) }
            ?.let { feed.offer(it, config = true, keyFrame = false) }
        val decodeThread = thread(name = "embedded-recording-mirror-decode", isDaemon = true, start = false) {
            try {
                val codecReady = videoCodecHeaderReady
                codecReady.await()
                if (decoderFeed === feed) decoder.decode(feed.input, activeVideoCodecId) { frame -> onFrame(frame) }
            } catch (_: IOException) {
                // Expected when detachDecoder()/stop() closes the feed.
            } catch (failure: Throwable) {
                onDiagnostic("Attached mirror decoder failed: ${failure.message ?: failure::class.simpleName}")
            }
        }
        val startDecoder = synchronized(lock) {
            if (decoderFeed === feed && attachedDecoder === decoder) {
                decoderThread = decodeThread
                decodeThread.start()
                true
            } else {
                false
            }
        }
        if (!startDecoder) {
            runCatching { feed.close() }
            runCatching { decoder.close() }
        }
    }

    /** Advanced recording uses the portable decoder: the direct native surfaces are H.264-only. */
    fun requiresCodecAwareComposeMirror(): Boolean = requestedAdvancedVideoCodec

    /**
     * Attaches a direct native decoder to this recorder's existing packet pump. This keeps the
     * recorder as the sole owner of the adb/scrcpy connection while avoiding JavaCV's pixel copy
     * and Compose image conversion for the live mirror. The feed is bounded and drops stale
     * packets until a key frame, so native presentation can never delay MKV writes.
     */
    fun attachDirectDecoder(
        decoder: DirectH264Decoder,
        onFrame: (MirrorFrameInfo) -> Unit,
        onFailure: (Throwable) -> Unit = {},
    ) {
        detachDecoderInternal(releaseCodecWaiter = false)
        val feed = BoundedScrcpyPacketFeed(
            rawInput = InputStream.nullInputStream(),
            startPump = false,
            closeInputOnClose = false,
        )
        val replayConfig = synchronized(lock) {
            directDecoderFeed = feed
            attachedDecoder = decoder
            lastConfigBytes
        }
        replayConfig?.let { decoderVideoConfigPayload(activeVideoCodecId, it) }?.let { bytes ->
            feed.offerPacket(
                BoundedScrcpyPacketFeed.Packet(
                    ptsUs = 0L,
                    config = true,
                    keyFrame = false,
                    data = bytes,
                    codecId = activeVideoCodecId,
                ),
            )
        }
        val decodeThread = thread(name = "embedded-recording-mirror-direct-decode", isDaemon = true, start = false) {
            try {
                decoder.decode(feed, onFrame)
            } catch (failure: Throwable) {
                // Closing the feed is the normal detach signal. Do not turn it into a fallback
                // request after a user disconnects or capture shutdown has already removed it.
                val stillAttached = synchronized(lock) { directDecoderFeed === feed }
                if (stillAttached) {
                    onDiagnostic("Attached native mirror decoder failed: ${failure.message ?: failure::class.simpleName}")
                    onFailure(failure)
                }
            }
        }
        val startDecoder = synchronized(lock) {
            if (directDecoderFeed === feed && attachedDecoder === decoder) {
                decoderThread = decodeThread
                decodeThread.start()
                true
            } else {
                false
            }
        }
        if (!startDecoder) {
            runCatching { feed.close() }
            runCatching { decoder.close() }
        }
    }

    fun detachDecoder() = detachDecoderInternal(releaseCodecWaiter = true)

    private fun detachDecoderInternal(releaseCodecWaiter: Boolean) {
        if (releaseCodecWaiter) videoCodecHeaderReady.countDown()
        val feed: BoundedAnnexBFeed?
        val directFeed: BoundedScrcpyPacketFeed?
        val decodeThread: Thread?
        val decoder: Closeable?
        synchronized(lock) {
            feed = decoderFeed
            decoderFeed = null
            directFeed = directDecoderFeed
            directDecoderFeed = null
            decodeThread = decoderThread
            decoderThread = null
            decoder = attachedDecoder
            attachedDecoder = null
        }
        runCatching { feed?.close() }
        runCatching { directFeed?.close() }
        if (decodeThread !== Thread.currentThread()) runCatching { decodeThread?.join(STOP_JOIN_MS) }
        runCatching { decoder?.close() }
    }

    override fun close() {
        synchronized(lock) { closed = true }
        stop()
        // The trailer (cues, durations, final segment size) is what makes the MKV a normal seekable
        // file. A failure here used to vanish into runCatching; report it so a recording that did not
        // finalize is visible in the capture diagnostics and the debug log.
        try {
            muxer.finish()
        } catch (failure: Throwable) {
            val detail = failure.message ?: failure::class.simpleName
            AppLogger.warn("capture", "Embedded recording: could not finalize the video file ($detail)", failure)
            runCatching { onDiagnostic("Embedded recording: could not finalize the video file ($detail); it may not be seekable.") }
        }
    }

    /** Opens the transport and registers it as [currentConnection] if the run is still current,
     * closing it and returning null instead when superseded either before or while committing.
     * Split out of [runSession] to keep it under detekt's return-count threshold; behaviour is
     * unchanged — same two supersede checks, same order. */
    private fun openAndAcceptConnection(runId: Long, serial: String, options: MirrorStreamOptions): EmbeddedMirrorConnection? {
        pathStats.transportOpenStarted()
        val openedConnection = transport.open(serial, options)
        pathStats.transportOpenReturned()
        if (!isCurrent(runId)) {
            runCatching { openedConnection.close() }
            return null
        }
        val accepted = synchronized(lock) {
            if (!stopping && generation.get() == runId) {
                currentConnection = openedConnection
                true
            } else {
                false
            }
        }
        if (!accepted) {
            runCatching { openedConnection.close() }
            return null
        }
        return openedConnection
    }

    private fun prepareLiveConnection(
        runId: Long,
        connection: EmbeddedMirrorConnection,
        serial: String,
        attempt: Int,
    ): Long? {
        // The scrcpy server resets its source PTS on every new socket. Keep the output clock
        // (ptsOffsetUs/lastOutputPtsUs/videoAnchorElapsedMs) continuous, but establish a fresh
        // per-connection source anchor so the first packet after reconnect can rebase against the
        // full host elapsed time. Audio from the new socket waits for that re-anchor as well.
        synchronized(audioEpochLock) {
            synchronized(lock) {
                if (stopping || generation.get() != runId) return null
                activeStreamEpoch = null
                firstAnchorPtsUs = null
                videoConnectionAnchorReady = false
                pendingWidth = 0
                pendingHeight = 0
                lastConfigBytes = null
                lastAudioConfigBytes = null
                deviceAudioContinuity.reset()
            }
        }
        val streamEpoch = beginVideoConnection(runId)
        if (streamEpoch == null || !publishConnectionSnapshotIfCurrent(
                runId,
                EmbeddedMirrorSnapshot(EmbeddedMirrorState.LIVE, deviceSerial = serial, reconnectAttempt = attempt),
            )
        ) {
            closeAcceptedConnectionIfStillOwned(connection)
            return null
        }
        synchronized(audioEpochLock) {
            synchronized(lock) {
                if (stopping || generation.get() != runId) return null
                activeStreamEpoch = streamEpoch
            }
        }
        return streamEpoch
    }

    private fun closeAcceptedConnectionIfStillOwned(connection: EmbeddedMirrorConnection) {
        val detached = synchronized(lock) {
            currentConnection?.takeIf { it === connection }?.also { currentConnection = null }
        }
        runCatching { detached?.close() }
    }

    private fun runSession(runId: Long, serial: String, options: MirrorStreamOptions) {
        var attempt = 0
        var nativeFailure = false
        var activeOptions = options
        var advancedFallbackUsed = false
        while (isCurrent(runId) && !nativeFailure) {
            if (attempt > 0) {
                onDiagnostic("Embedded recording: reconnecting (attempt $attempt)…")
                if (!sleepBeforeReconnect(runId, attempt)) return
            }
            var connection: EmbeddedMirrorConnection? = null
            try {
                val openedConnection = openAndAcceptConnection(runId, serial, activeOptions) ?: return
                connection = openedConnection
                val streamEpoch = prepareLiveConnection(runId, openedConnection, serial, attempt) ?: return
                // Only a reconnect *after* the muxer already has real video is a genuine
                // interruption worth offsetting/reporting: if the very first connection attempt(s)
                // failed before ever reaching a keyframe, nothing was recorded yet, so there is no
                // "gap" to bridge — applying one anyway would stamp the eventually-successful
                // connection's very first packet with a spurious non-zero PTS (start_time != 0 on
                // the finalized file, dropping what looks like leading video that was never
                // actually captured). See EmbeddedDeviceSessionTest's reconnect-before-first-video
                // regression test.
                // Audio (when requested) streams concurrently with video on its own socket and
                // must be pumped on its own thread — video and audio packets arrive from the
                // device at the same time, and pumpVideo() below blocks on the video socket for
                // as long as the connection lives. Pumping them sequentially (video-to-EOF, then
                // audio) would leave the audio socket's receive buffer never drained while
                // recording is actually live, eventually stalling the device's own audio encoder.
                // Not joined: it's a daemon thread blocked on a read of connection.audioInput, and
                // that read only unblocks once this connection is closed below (or by stop()) —
                // joining it here would just wait out that same close on every reconnect.
                if (activeOptions.audio) {
                    thread(name = "embedded-recording-audio-$serial", isDaemon = true) {
                        runCatching { pumpAudioIfRequested(runId, streamEpoch, openedConnection, activeOptions) }
                            .onFailure { failure ->
                                if (isCurrent(runId)) {
                                    onDiagnostic("Embedded recording: audio pump failed (${failure.message}); continuing video-only.")
                                }
                            }
                    }
                }
                pumpVideo(runId, openedConnection, activeOptions.audio, streamEpoch)
                if (!isCurrent(runId)) return
                // A clean EOF without stop() is a real drop — fall through and reconnect.
                if (!tryFallbackToH264(runId, activeOptions, advancedFallbackUsed, "the stream ended before its first key frame")) {
                    attempt++
                } else {
                    advancedFallbackUsed = true
                    activeOptions = activeOptions.copy(videoCodec = CaptureVideoCodec.H264, videoEncoder = null)
                    attempt = 0
                }
            } catch (failure: Throwable) {
                if (!isCurrent(runId)) return
                if (tryFallbackToH264(runId, activeOptions, advancedFallbackUsed, failure.message ?: failure::class.simpleName.orEmpty())) {
                    activeOptions = activeOptions.copy(videoCodec = CaptureVideoCodec.H264, videoEncoder = null)
                    advancedFallbackUsed = true
                    attempt = 0
                } else if (hasNativeLinkageFailure(failure)) {
                    val diagnostic = captureNativeFailureDiagnostic(failure)
                    onDiagnostic(diagnostic)
                    publishConnectionSnapshotIfCurrent(
                        runId,
                        EmbeddedMirrorSnapshot(
                            EmbeddedMirrorState.FAILED,
                            deviceSerial = serial,
                            reconnectAttempt = attempt,
                            error = diagnostic,
                        ),
                    )
                    nativeFailure = true
                } else {
                    attempt++
                    val diagnostic = "Embedded recording transport failed: ${failure.message ?: failure::class.simpleName}"
                    onDiagnostic(diagnostic)
                    publishConnectionSnapshotIfCurrent(
                        runId,
                        EmbeddedMirrorSnapshot(EmbeddedMirrorState.RECONNECTING, deviceSerial = serial, reconnectAttempt = attempt, error = diagnostic),
                    )
                }
            } finally {
                // A stop can time out waiting for a blocked old worker, then start a new run on
                // this same session. That old worker must never clear or close the new run's
                // connection when it eventually reaches finally.
                val connectionToClose = synchronized(lock) {
                    connection?.takeIf { currentConnection === it }?.also { currentConnection = null }
                }
                runCatching { connectionToClose?.close() }
            }
            if (attempt > maxReconnectAttempts) {
                val diagnostic = "Embedded recording: reconnect limit reached after $maxReconnectAttempts attempt(s); log capture continues."
                onDiagnostic(diagnostic)
                publishConnectionSnapshotIfCurrent(
                    runId,
                    EmbeddedMirrorSnapshot(EmbeddedMirrorState.FAILED, deviceSerial = serial, reconnectAttempt = attempt, error = diagnostic),
                )
                return
            }
        }
    }

    private fun tryFallbackToH264(
        runId: Long,
        options: MirrorStreamOptions,
        fallbackAlreadyUsed: Boolean,
        reason: String,
    ): Boolean {
        if (fallbackAlreadyUsed || options.videoCodec == CaptureVideoCodec.H264 || muxer.hasWrittenVideo()) return false
        muxer.abortBeforeFirstVideo()
        activeVideoCodecId = CaptureVideoCodec.H264.scrcpyId
        requestedAdvancedVideoCodec = false
        var mixerToClose: TimelineOpusAudio? = null
        var microphoneToClose: Closeable? = null
        var audioDecoderToClose: OpusPcmDecoder? = null
        synchronized(audioEpochLock) {
            synchronized(lock) {
                muxerStarted = false
                firstAnchorPtsUs = null
                videoConnectionAnchorReady = false
                ptsOffsetUs = 0L
                lastOutputPtsUs = -1L
                audioStarted = false
                audioResolved = false
                pendingAudioExtradata = null
                lastAudioConfigBytes = null
                lastConfigBytes = null
                activeStreamEpoch = null
                mixerToClose = mixedAudio
                mixedAudio = null
                microphoneToClose = microphoneCapture
                microphoneCapture = null
                audioDecoderToClose = deviceAudioDecoder
                deviceAudioDecoder = null
                videoAnchorElapsedMs.set(NO_VIDEO_ANCHOR)
            }
        }
        runCatching { mixerToClose?.close() }
        runCatching { microphoneToClose?.close() }
        runCatching { audioDecoderToClose?.close() }
        deviceAudioContinuity.reset()
        clearRecentVideoPackets(runId)
        videoCodecHeaderReady.countDown()
        onDiagnostic(
            "${options.videoCodec.label} encoder could not start at the requested capture settings " +
                "($reason); retrying with H.264 without changing size, frame rate, or bitrate.",
        )
        if (mixerToClose != null && isCurrent(runId)) startMicrophoneIfRequested(runId)
        return true
    }

    private fun pumpVideo(
        runId: Long,
        connection: EmbeddedMirrorConnection,
        audioRequested: Boolean,
        streamEpoch: Long,
    ) {
        val advancedStartup = requestedAdvancedVideoCodec
        if (advancedStartup) connection.setVideoReadTimeout(ADVANCED_CODEC_STARTUP_TIMEOUT_MS)
        val reader = ScrcpyPacketReader(CountingInputStream(connection.videoInput, pathStats.video))
        when (val header = reader.readHeader()) {
            is ScrcpyStreamHeader.Codec -> {
                require(header.id == activeVideoCodecId) {
                    val requested = CaptureVideoCodec.entries.firstOrNull { it.scrcpyId == activeVideoCodecId }?.label
                        ?: "the selected video codec"
                    "scrcpy opened codec 0x${header.id.toUInt().toString(16)} but $requested was requested"
                }
                activeVideoCodecId = header.id
                pathStats.video.headerRead(header.id)
                if (!requestedAdvancedVideoCodec) videoCodecHeaderReady.countDown()
            }
            ScrcpyStreamHeader.Disabled -> throw IOException("embedded video stream unexpectedly disabled")
            ScrcpyStreamHeader.Error -> throw ScrcpyStreamErrorException("embedded scrcpy server reported a configuration error")
        }
        var pendingConfig: ByteArray? = null
        while (isCurrent(runId)) {
            val event = reader.readNext() ?: return
            if (!isCurrent(runId) || !isCurrentVideoConnection(runId, streamEpoch)) return
            pathStats.video.event(event)
            when (event) {
                is ScrcpyStreamEvent.SessionMeta -> {
                    pendingWidth = event.width
                    pendingHeight = event.height
                }
                is ScrcpyStreamEvent.Packet -> {
                    pendingConfig = handleVideoPacket(runId, connection, audioRequested, streamEpoch, event, pendingConfig)
                }
            }
        }
    }

    private fun handleVideoPacket(
        runId: Long,
        connection: EmbeddedMirrorConnection,
        audioRequested: Boolean,
        streamEpoch: Long,
        event: ScrcpyStreamEvent.Packet,
        currentConfig: ByteArray?,
    ): ByteArray? {
        val receivedAtNanos = System.nanoTime()
        val receivedAtMs = System.currentTimeMillis()
        val advancedCodec = requestedAdvancedVideoCodec
        // Default H.264 keeps the original order: the mirror decoder is fed before the packet is
        // published or muxed, so mirror latency never includes the MKV write (muxer start, file I/O).
        if (!advancedCodec) feedDecoder(event)
        if (event.config) {
            val nextConfig = handleConfigPacket(event.data, currentConfig, audioRequested)
            if (advancedCodec && muxer.hasWrittenVideo()) feedDecoder(event)
            publishVideoPacket(runId, event, receivedAtNanos, receivedAtMs, streamEpoch)
            return nextConfig
        }

        val awaitingAdvancedKeyFrame = advancedCodec && !muxer.hasWrittenVideo()
        if (awaitingAdvancedKeyFrame && !event.keyFrame) return currentConfig
        if (awaitingAdvancedKeyFrame) startMuxerCoordinatingWithAudio(currentConfig ?: ByteArray(0), audioRequested)
        publishVideoPacket(runId, event, receivedAtNanos, receivedAtMs, streamEpoch)
        val configForDecoder = currentConfig
        val nextConfig = writeVideoFrame(event, currentConfig)
        // Advanced codecs feed the decoder only once the first key frame is safely in the file.
        if (!advancedCodec || !muxer.hasWrittenVideo()) return nextConfig

        if (awaitingAdvancedKeyFrame) {
            configForDecoder?.let { config ->
                feedDecoder(
                    ScrcpyStreamEvent.Packet(
                        event.ptsUs,
                        config = true,
                        keyFrame = false,
                        data = config,
                    ),
                )
            }
            connection.setVideoReadTimeout(0)
            videoCodecHeaderReady.countDown()
        }
        feedDecoder(event)
        return nextConfig
    }

    /** Tee original compressed access units to an independent bounded observer; no decoder or device work runs here. */
    private fun publishVideoPacket(
        runId: Long,
        event: ScrcpyStreamEvent.Packet,
        receivedAtNanos: Long,
        receivedAtMs: Long,
        epoch: Long,
    ): Unit =
        synchronized(videoObserverLock) {
            if (generation.get() != runId || videoObserverGeneration != runId ||
                videoObserverConnectionEpoch != epoch
            ) {
                return
            }
            val packet = MirrorVideoPacket(
                sourcePtsUs = event.ptsUs,
                config = event.config,
                keyFrame = event.keyFrame,
                data = event.data,
                width = pendingWidth,
                height = pendingHeight,
                receivedAtMs = receivedAtMs,
                receivedAtNanos = receivedAtNanos,
                connectionEpoch = epoch,
                sequence = videoSequence.incrementAndGet(),
                codecId = activeVideoCodecId,
            )
            when {
                packet.config -> {
                    recentVideoPackets.clear()
                    recentVideoBytes = 0
                    latestVideoConfigPacket = packet
                    waitingForRecentVideoKeyFrame = true
                    rememberRecentVideoPacket(packet)
                }
                packet.keyFrame -> {
                    recentVideoPackets.clear()
                    recentVideoBytes = 0
                    latestVideoConfigPacket?.let(::rememberRecentVideoPacket)
                    waitingForRecentVideoKeyFrame = false
                    rememberRecentVideoPacket(packet)
                }
                !waitingForRecentVideoKeyFrame -> rememberRecentVideoPacket(packet)
            }
            videoPacketListeners.forEach { listener -> runCatching { listener(packet) } }
        }

    /** Invalidates only replay state; already-attached recording timelines retain their earlier packets. */
    private fun beginVideoConnection(runId: Long): Long? {
        val epoch = videoConnectionEpoch.incrementAndGet()
        synchronized(videoObserverLock) {
            if (generation.get() != runId) return null
            clearRecentVideoPacketsLocked(runId, epoch)
        }
        return epoch
    }

    private fun isCurrentVideoConnection(runId: Long, epoch: Long): Boolean = synchronized(videoObserverLock) {
        generation.get() == runId && videoObserverGeneration == runId && videoObserverConnectionEpoch == epoch
    }

    /** Must be called without [lock]; observer callbacks and lifecycle locks never nest. */
    private fun clearRecentVideoPackets(runId: Long) = synchronized(videoObserverLock) {
        if (generation.get() != runId) return@synchronized
        clearRecentVideoPacketsLocked(runId, null)
    }

    private fun clearRecentVideoPacketsLocked(runId: Long, epoch: Long?) {
        recentVideoPackets.clear()
        recentVideoBytes = 0
        latestVideoConfigPacket = null
        waitingForRecentVideoKeyFrame = true
        videoObserverGeneration = runId
        videoObserverConnectionEpoch = epoch
    }

    private fun rememberRecentVideoPacket(packet: MirrorVideoPacket) {
        if (packet.data.size > MAX_RECENT_VIDEO_BYTES || recentVideoBytes + packet.data.size > MAX_RECENT_VIDEO_BYTES ||
            recentVideoPackets.size >= MAX_RECENT_VIDEO_PACKETS
        ) {
            recentVideoPackets.clear()
            recentVideoBytes = 0
            waitingForRecentVideoKeyFrame = true
            latestVideoConfigPacket?.takeIf { it.data.size <= MAX_RECENT_VIDEO_BYTES }?.let { config ->
                recentVideoPackets.addLast(config)
                recentVideoBytes += config.data.size
            }
            return
        }
        recentVideoPackets.addLast(packet)
        recentVideoBytes += packet.data.size
    }

    /** Returns the still-pending config to carry forward (null once consumed by [handleConfigPacket]
     * or merged into a key frame). */
    private fun handleConfigPacket(data: ByteArray, currentPending: ByteArray?, audioRequested: Boolean): ByteArray? {
        if (requestedAdvancedVideoCodec && !muxerStarted) {
            return currentPending?.plus(data) ?: data
        }
        synchronized(lock) { lastConfigBytes = data }
        if (!muxerStarted) {
            startMuxerCoordinatingWithAudio(data, audioRequested)
            return null
        }
        // A later config packet (mid-stream resize, or a fresh reconnect's own SPS/PPS) cannot be
        // installed as new extradata once the muxer header is written — matroska streams are
        // configured once. Merge it in-band ahead of the next key frame instead (both are Annex-B
        // NAL data with start codes, so concatenation is itself valid Annex-B); most H.264 decoders
        // — including FFmpeg's, which is what re-reads this file — reparse SPS from the bitstream
        // and adopt the new resolution even though the container's declared codecpar size still
        // reflects the very first configuration.
        return currentPending?.plus(data) ?: data
    }

    /**
     * The very first time the muxer is ever started (never again — reconnects always find
     * `muxerStarted` already true, taking [handleConfigPacket]'s in-band-merge branch instead), and
     * only when audio was requested: video's own encoder config almost always lands before audio's
     * (audio setup goes through an extra async MediaCodec callback registration on the device — see
     * `AudioEncoder.encode()`), so starting the muxer as soon as video's config arrives would call
     * `StreamingMkvWriter.start()` before `addAudio()` ever had a chance to run, and
     * `addAudio()` refuses a stream once the header is written — silently producing a video-only
     * file with no diagnostic. Wait a bounded grace period for audio to resolve (either a real
     * config, or a Disabled/Error outcome) before deciding.
     */
    private fun startMuxerCoordinatingWithAudio(videoExtradata: ByteArray, audioRequested: Boolean) {
        if (audioRequested && mixedAudio == null) {
            val deadlineNanos = System.nanoTime() + AUDIO_CONFIG_GRACE_MS * NANOS_PER_MILLI
            while (System.nanoTime() < deadlineNanos && synchronized(lock) { !audioResolved && !muxerStarted }) {
                Thread.sleep(AUDIO_CONFIG_POLL_MS)
            }
        }
        // onDiagnostic must never be called while holding [lock] (see hasStartedVideo()'s doc for
        // the deadlock this class was actually caught in) — compute what to report under the lock,
        // then fire it after releasing.
        var diagnosticToReport: String? = null
        var pipelineToClose: TimelineOpusAudio? = null
        var captureToClose: Closeable? = null
        synchronized(lock) {
            if (muxerStarted) return
            muxer.start(
                pendingWidth.coerceAtLeast(1),
                pendingHeight.coerceAtLeast(1),
                videoExtradata,
                ffmpegVideoCodecId(activeVideoCodecId),
            )
            muxerStarted = true
            if (requestedAdvancedVideoCodec && videoExtradata.isNotEmpty()) lastConfigBytes = videoExtradata
            pathStats.muxerStarted()
            val mixed = mixedAudio
            if (mixed != null) {
                runCatching { mixed.installTrack() }
                    .onSuccess { audioStarted = true }
                    .onFailure { failure ->
                        diagnosticToReport = "Microphone audio track could not be added (${failure.message}); video and log capture continue."
                        mixedAudio = null
                        pipelineToClose = mixed
                        captureToClose = microphoneCapture
                        microphoneCapture = null
                    }
            } else {
                val audioExtradata = pendingAudioExtradata
                when {
                    !audioRequested -> Unit
                    audioExtradata != null -> {
                        val result = runCatching { muxer.addAudio(OPUS_SAMPLE_RATE_HZ, OPUS_CHANNELS, audioExtradata) }
                        audioStarted = true
                        result.onFailure { failure ->
                            diagnosticToReport = "Embedded recording: could not add audio track (${failure.message}); recording video only."
                        }
                    }
                    else -> diagnosticToReport =
                        "Embedded recording: audio config had not arrived when recording started; recording video only."
                }
            }
        }
        runCatching { captureToClose?.close() }
        runCatching { pipelineToClose?.close() }
        diagnosticToReport?.let(onDiagnostic)
    }

    private fun writeVideoFrame(event: ScrcpyStreamEvent.Packet, pendingConfig: ByteArray?): ByteArray? {
        // onVideoStartElapsedMs/elapsedMillis must never be called while holding [lock]: elapsedMillis
        // is CaptureRecorder's own elapsedNow(), and CaptureRecorder's watchdog separately calls
        // into this session (hasStartedVideo()) while holding *its* lock — two objects each calling
        // into the other from inside their own lock deadlocks instead of just contending. Only set
        // the flag under the lock; fire the callback after releasing it.
        var shouldReportVideoStart = false
        var videoStartNotification: Long? = null
        var outputPts = synchronized(lock) {
            val anchor = firstAnchorPtsUs ?: event.ptsUs.also {
                firstAnchorPtsUs = it
                shouldReportVideoStart = true
            }
            (event.ptsUs - anchor + ptsOffsetUs).coerceAtLeast(0L)
        }
        if (shouldReportVideoStart) {
            val elapsed = elapsedMillis()
            val initialAnchor = videoAnchorElapsedMs.compareAndSet(NO_VIDEO_ANCHOR, elapsed)
            if (initialAnchor) {
                synchronized(lock) {
                    videoConnectionAnchorReady = true
                    outputPts = (event.ptsUs - requireNotNull(firstAnchorPtsUs) + ptsOffsetUs).coerceAtLeast(0L)
                }
                videoStartNotification = elapsed
            } else {
                val gapMs = (elapsed - videoAnchorElapsedMs.get() -
                    synchronized(lock) { lastOutputPtsUs.coerceAtLeast(0L) / MICROS_PER_MILLI }).coerceAtLeast(0L)
                synchronized(lock) {
                    // Re-anchor a reconnect to the monotonic capture clock. The previous offset
                    // ended at the last emitted packet; using this elapsed-time target preserves
                    // the entire unplug/backoff/reconnect interval, even when the new device clock
                    // starts again near zero or the transport takes time to produce its first frame.
                    val elapsedFromVideoStartMs = (elapsed - videoAnchorElapsedMs.get()).coerceAtLeast(0L)
                    val targetPtsUs = elapsedFromVideoStartMs * MICROS_PER_MILLI
                    ptsOffsetUs = maxOf(ptsOffsetUs, targetPtsUs, lastOutputPtsUs + 1L)
                    val anchor = requireNotNull(firstAnchorPtsUs)
                    outputPts = (event.ptsUs - anchor + ptsOffsetUs).coerceAtLeast(0L)
                    videoConnectionAnchorReady = true
                }
                onDiagnostic("Embedded recording: video gap ${gapMs}ms; elapsed time is preserved across reconnect.")
            }
        }
        val payload = muxedVideoPacketPayload(activeVideoCodecId, pendingConfig, event.keyFrame, event.data)
        if (!muxerStarted) {
            // A device that never emits a leading config packet (shouldn't happen for H.264, but
            // don't silently drop video if it does) starts the muxer with empty extradata.
            var diagnosticToReport: String? = null
            var pipelineToClose: TimelineOpusAudio? = null
            var captureToClose: Closeable? = null
            synchronized(lock) {
                if (!muxerStarted) {
                    muxer.start(
                        pendingWidth.coerceAtLeast(1),
                        pendingHeight.coerceAtLeast(1),
                        ByteArray(0),
                        ffmpegVideoCodecId(activeVideoCodecId),
                    )
                    muxerStarted = true
                    pathStats.muxerStarted()
                    mixedAudio?.let { mixed ->
                        runCatching { mixed.installTrack() }
                            .onSuccess { audioStarted = true }
                            .onFailure { failure ->
                                diagnosticToReport = "Microphone audio track could not be added (${failure.message}); video and log capture continue."
                                mixedAudio = null
                                pipelineToClose = mixed
                                captureToClose = microphoneCapture
                                microphoneCapture = null
                            }
                    }
                }
            }
            runCatching { captureToClose?.close() }
            runCatching { pipelineToClose?.close() }
            diagnosticToReport?.let(onDiagnostic)
        }
        muxer.writeVideoPacket(outputPts, event.keyFrame, payload)
        pathStats.muxedVideoPackets.incrementAndGet()
        synchronized(lock) { lastOutputPtsUs = maxOf(lastOutputPtsUs, outputPts) }
        onVideoPacketWrittenHook?.invoke(outputPts, event.keyFrame)
        videoStartNotification?.let(onVideoStartElapsedMs)
        return if (event.keyFrame) null else pendingConfig
    }

    private fun pumpAudioIfRequested(
        runId: Long,
        streamEpoch: Long,
        connection: EmbeddedMirrorConnection,
        options: MirrorStreamOptions,
    ) {
        if (!options.audio) return
        if (!isCurrent(runId) || !isCurrentVideoConnection(runId, streamEpoch)) return
        val audioInput = connection.audioInput
        if (audioInput == null) {
            synchronized(audioEpochLock) {
                if (isCurrent(runId) && isCurrentVideoConnection(runId, streamEpoch)) {
                    resolveAudio(null) // no audio socket at all — never keep video waiting for it
                }
            }
            return
        }
        val reader = ScrcpyPacketReader(CountingInputStream(audioInput, pathStats.audio))
        val validHeader = readAudioHeader(reader)
        synchronized(audioEpochLock) {
            if (!isCurrent(runId) || !isCurrentVideoConnection(runId, streamEpoch)) return
            if (!validHeader) {
                resolveAudio(null)
                return
            }
        }
        if (!isCurrent(runId) || !isCurrentVideoConnection(runId, streamEpoch)) {
            return
        }
        pumpAudioPackets(runId, streamEpoch, reader)
    }

    /** Records audio's outcome for [startMuxerCoordinatingWithAudio]'s wait — `extradata == null`
     * means "no audio is coming" (disabled, error, unreadable, wrong codec, or no socket at all).
     * A no-op once the muxer has already decided (a reconnect's own late audio config, arriving
     * after the very first, one-time muxer start already happened). */
    private fun resolveAudio(extradata: ByteArray?) {
        synchronized(lock) {
            if (!audioResolved) {
                pendingAudioExtradata = extradata
                audioResolved = true
            }
        }
    }

    /** Reads and validates the one-time audio stream header. False for every "stop pumping audio,
     * keep recording video" outcome — an unreadable header, a device-reported disable, a server
     * error, or an unexpected codec — never a Throwable; the caller treats them all identically. */
    private fun readAudioHeader(reader: ScrcpyPacketReader): Boolean {
        val header = try {
            reader.readHeader()
        } catch (failure: IOException) {
            onDiagnostic("Embedded recording: audio header unreadable (${failure.message}); continuing video-only.")
            return false
        }
        return when (header) {
            ScrcpyStreamHeader.Disabled -> {
                pathStats.audio.headerRead(ScrcpyCodecIds.STREAM_DISABLED)
                onDiagnostic("Embedded recording: device audio capture is unavailable; recording video only.")
                false
            }
            ScrcpyStreamHeader.Error -> false
            is ScrcpyStreamHeader.Codec -> {
                pathStats.audio.headerRead(header.id)
                val isOpus = header.id == ScrcpyCodecIds.OPUS
                if (!isOpus) {
                    onDiagnostic("Embedded recording: unexpected audio codec id 0x${header.id.toString(16)}; recording video only.")
                }
                isOpus
            }
        }
    }

    private fun pumpAudioPackets(runId: Long, streamEpoch: Long, reader: ScrcpyPacketReader) {
        var audioStreamAdded = false
        var configPending: ByteArray? = null
        while (isCurrent(runId) && isCurrentVideoConnection(runId, streamEpoch)) {
            val event = reader.readNext() ?: return
            synchronized(audioEpochLock) {
                // The read may finish just as reconnect starts. Serialize this final epoch check
                // and processing with prepareLiveConnection so an old socket cannot be retimed
                // onto the new video anchor.
                if (!isCurrent(runId) || !isCurrentVideoConnection(runId, streamEpoch)) return
                pathStats.audio.event(event)
                when {
                    event !is ScrcpyStreamEvent.Packet -> Unit
                    event.config -> {
                        configPending = event.data
                        resolveAudio(event.data) // unblocks initial muxer coordination, if still waiting
                        synchronized(lock) { lastAudioConfigBytes = event.data }
                        if (mixedAudio != null) {
                            runCatching {
                                (deviceAudioDecoder ?: OpusPcmDecoder(onDiagnostic).also { deviceAudioDecoder = it })
                                    .configure(event.data)
                            }.onFailure { failure ->
                                onDiagnostic("Android audio could not be decoded for mixing (${failure.message}); microphone capture continues.")
                            }
                            // A fresh config means a fresh decoder/stream — see the field's own comment
                            // for why the continuity clock's running expectation must not survive it.
                            deviceAudioContinuity.reset()
                        }
                        feedLiveAudio { it.onAudioConfig(event.data) }
                    }
                    else -> {
                        feedLiveAudio { it.onAudioPacket(event.ptsUs, event.data) }
                        audioStreamAdded = writeAudioFrame(event, configPending, audioStreamAdded, streamEpoch)
                    }
                }
            }
        }
    }

    /**
     * Tees one raw Opus config/packet to the attached [LiveAudioSink], if any — completely
     * independent of [writeAudioFrame]'s muxer-anchored PTS/timeline (live playback should start the
     * moment audio arrives, not wait for [firstAnchorPtsUs] the way the recording's own audio track
     * does) and independent of whether the muxer ever resolves an audio track at all. Wrapped in
     * `runCatching` so a failure inside the sink (decode error, closed line, …) can never propagate
     * back into this thread, which also reads the real device socket and feeds the recording —
     * exactly the "never back-pressure or crash the reader" contract [LiveAudioSink] documents.
     */
    private fun feedLiveAudio(deliver: (LiveAudioSink) -> Unit) {
        val sink = synchronized(lock) { attachedLiveAudio } ?: return
        runCatching { deliver(sink) }
    }

    /** Writes one non-config audio packet if the timeline is already anchored (by video) and the
     * stream has a config/extradata to start with; returns whether the audio stream is now started. */
    private fun writeAudioFrame(
        event: ScrcpyStreamEvent.Packet,
        configPending: ByteArray?,
        alreadyAdded: Boolean,
        streamEpoch: Long,
    ): Boolean {
        if (!muxer.hasWrittenVideo()) return alreadyAdded
        val (anchor, offset, mixed) = synchronized(lock) {
            if (activeStreamEpoch != streamEpoch || !videoConnectionAnchorReady) return alreadyAdded
            val currentAnchor = firstAnchorPtsUs ?: return alreadyAdded
            Triple(currentAnchor, ptsOffsetUs, mixedAudio)
        }
        if (mixed != null) {
            val outputPts = (event.ptsUs - anchor + offset).coerceAtLeast(0L)
            deviceAudioDecoder?.decode(event.data)?.let { pcm ->
                if (pcm.isEmpty()) return@let
                // Device pts jitter (AudioRecord timestamps) a few ms per 20ms packet; offering that
                // raw to the mixer either sums the jittered overlap or leaves a tiny silent gap —
                // either way, a click on every jittered boundary. Give it sample-count continuity
                // first, exactly like the microphone path already has — see
                // DeviceAudioContinuityClock's own KDoc.
                val continuousPts = deviceAudioContinuity.continuousStartUs(outputPts, pcm.size / OPUS_CHANNELS)
                mixed.offerDevice(continuousPts, pcm)
            }
            return true
        }
        val started = alreadyAdded || (configPending?.let { startAudioStream(it); true } ?: false)
        if (!started) return false
        val outputPts = (event.ptsUs - anchor + offset).coerceAtLeast(0L)
        runCatching { muxer.writeAudioPacket(outputPts, event.data) }
        pathStats.muxedAudioPackets.incrementAndGet()
        onAudioPacketWrittenHook?.invoke(outputPts)
        return true
    }

    private fun startAudioStream(extradata: ByteArray) {
        var diagnosticToReport: String? = null
        synchronized(lock) {
            if (!audioStarted) {
                val result = runCatching { muxer.addAudio(OPUS_SAMPLE_RATE_HZ, OPUS_CHANNELS, extradata) }
                audioStarted = true
                result.onFailure { failure ->
                    // Expected once in the "audio arrived too late" case:
                    // startMuxerCoordinatingWithAudio already started the muxer without audio
                    // before this config packet showed up, and StreamingMkvWriter refuses to
                    // add a track after that. Diagnosed (not silently dropped) so a slow device
                    // audio pipeline is visible instead of just "no audio, no explanation".
                    diagnosticToReport = "Embedded recording: could not add audio track (${failure.message}); recording video only."
                }
            }
        }
        diagnosticToReport?.let(onDiagnostic)
    }

    private fun feedDecoder(event: ScrcpyStreamEvent.Packet) {
        val payload = if (event.config) {
            decoderVideoConfigPayload(activeVideoCodecId, event.data) ?: return
        } else {
            event.data
        }
        val (feed, directFeed) = synchronized(lock) { decoderFeed to directDecoderFeed }
        feed?.offer(payload, config = event.config, keyFrame = event.keyFrame)
        directFeed?.offerPacket(
            BoundedScrcpyPacketFeed.Packet(
                ptsUs = event.ptsUs,
                config = event.config,
                keyFrame = event.keyFrame,
                data = payload,
                codecId = activeVideoCodecId,
            ),
        )
    }

    /** Starts the optional host microphone before the Android stream so device permissions or a
     * missing input can be reported without interrupting independent log/video capture. */
    private fun startMicrophoneIfRequested(runId: Long) {
        if (microphoneDeviceId == MICROPHONE_OFF_ID || mixedAudio != null || microphoneCapture != null) return
        val pipeline = try {
            TimelineOpusAudio(
                muxer = muxer,
                elapsedMillis = elapsedMillis,
                videoAnchorElapsedMs = { videoAnchorElapsedMs.get().takeIf { it != NO_VIDEO_ANCHOR } },
                onDiagnostic = onDiagnostic,
            )
        } catch (failure: Throwable) {
            reportMicrophoneFailure(failure)
            return
        }
        try {
            val capture = openMicrophone(pipeline::offerMicrophone, ::reportMicrophoneFailure)
            // Opening takes a while: a stop()/close() that ran meanwhile has already released what it
            // saw, so publish only into a run that is still current, else the microphone stays open.
            val accepted = synchronized(lock) {
                val current = !stopping && generation.get() == runId
                if (current) {
                    mixedAudio = pipeline
                    microphoneCapture = capture
                }
                current
            }
            if (!accepted) {
                runCatching { capture.close() }
                runCatching { pipeline.close() }
            }
        } catch (failure: Throwable) {
            runCatching { pipeline.close() }
            reportMicrophoneFailure(failure)
        }
    }

    private fun reportMicrophoneFailure(failure: Throwable) {
        val os = System.getProperty("os.name").lowercase()
        val isPermissionFailure = microphoneFailureIndicatesPermissionDenied(failure)
        val permissionHint = if (!isPermissionFailure) null else when {
            failure is MicrophonePermissionDeniedException || os.contains("mac") ->
                "Check System Settings → Privacy & Security → Microphone and allow Indagium."
            os.contains("win") -> "Check Windows Settings → Privacy & security → Microphone and allow desktop apps."
            os.contains("linux") -> "Check that PulseAudio/PipeWire exposes the microphone source to this app."
            else -> "Check the operating system microphone privacy settings."
        }
        val guidance = permissionHint?.let { " $it" }.orEmpty()
        onDiagnostic("Microphone capture unavailable: ${failure.message ?: failure::class.simpleName}.$guidance Video and log capture continue.")
    }

    private fun sleepBeforeReconnect(runId: Long, attempt: Int): Boolean = try {
        val multiplier = 1L shl (attempt - 1).coerceIn(0, 5)
        val delayMs = (reconnectDelay.toMillis().coerceAtLeast(0) * multiplier).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        Thread.sleep(delayMs)
        isCurrent(runId)
    } catch (_: InterruptedException) {
        false
    }

    private fun isCurrent(runId: Long): Boolean = synchronized(lock) { !stopping && generation.get() == runId }

    private companion object {
        const val DEFAULT_MAX_RECONNECT_ATTEMPTS = Int.MAX_VALUE
        const val DEFAULT_RECONNECT_DELAY_MS = 500L
        const val MAX_RECONNECT_DELAY_MS = 5_000L
        const val STOP_JOIN_MS = 2_000L
        const val MICROS_PER_MILLI = 1_000L
        const val OPUS_SAMPLE_RATE_HZ = 48_000
        const val OPUS_CHANNELS = 2
        const val NO_VIDEO_ANCHOR = Long.MIN_VALUE
        const val MAX_RECENT_VIDEO_BYTES = 8L * 1024 * 1024
        const val MAX_RECENT_VIDEO_PACKETS = 180
        const val ADVANCED_CODEC_STARTUP_TIMEOUT_MS = 12_000

        // Android's audio MediaCodec setup (AudioEncoder.encode()) goes through an extra async
        // callback-registration round trip that video's SurfaceEncoder doesn't, so audio's config
        // routinely lands a bit after video's — bounded here rather than blocking recording start
        // indefinitely if audio genuinely never arrives.
        const val AUDIO_CONFIG_GRACE_MS = 1_500L
        const val AUDIO_CONFIG_POLL_MS = 20L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

private fun ffmpegVideoCodecId(scrcpyCodecId: Int): Int = when (scrcpyCodecId) {
    CaptureVideoCodec.H264.scrcpyId -> AV_CODEC_ID_H264
    ScrcpyCodecIds.H265 -> AV_CODEC_ID_HEVC
    CaptureVideoCodec.AV1.scrcpyId -> AV_CODEC_ID_AV1
    else -> error("unsupported scrcpy codec id 0x${scrcpyCodecId.toUInt().toString(16)}")
}
