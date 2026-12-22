@file:Suppress("MagicNumber")

package com.indagium.capture.mirror

import com.indagium.capture.CaptureVideoCodec
import com.indagium.capture.MkvStructure
import com.indagium.capture.StreamingMkvWriter
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR24
import org.bytedeco.javacv.FFmpegFrameRecorder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Drives [EmbeddedDeviceSession] end to end against a fake [EmbeddedMirrorTransport] producing
 * synthetic scrcpy frame-meta byte streams (built the same way [ScrcpyPacketReaderTest] does), so
 * the recording pump, PTS-continuity/reconnect logic, decoder fan-out and audio-unavailable
 * handling are all exercised without a device. Packet payloads use one real, tiny H.264
 * SPS/PPS/IDR/delta set (produced once via the bundled libopenh264 encoder — see [H264_FIXTURE])
 * because [StreamingMkvWriter] rejects structurally invalid H.264 extradata when it writes the
 * Matroska header; the actual pixel content is irrelevant to what this test verifies.
 */
class EmbeddedDeviceSessionTest {
    @org.junit.Test(timeout = 20_000)
    fun gestureControlKeepsTheEncodedScreenSizeAndRefusesAStoppedConnection() {
        val release = CountDownLatch(1)
        val sent = AtomicLong(0)
        val stream = BlockingAfterPayloadInputStream(
            videoStream(64, 96, H264_FIXTURE.config, listOf(Packet(0, true, H264_FIXTURE.key))), release,
        )
        val transport = EmbeddedMirrorTransport { _, _ ->
            object : EmbeddedMirrorConnection {
                override val videoInput: InputStream = stream
                override val audioInput: InputStream? = null

                override fun sendControl(bytes: ByteArray) { sent.incrementAndGet() }

                override fun close() { release.countDown() }
            }
        }
        val session = EmbeddedDeviceSession(transport, StreamingMkvWriter(tempFile()), elapsedMillis = { 0 }, maxReconnectAttempts = 0)
        try {
            assertEquals(null, session.gestureControl())
            session.start("gesture-device", MirrorStreamOptions())
            awaitTrue { session.gestureControl() != null }
            val control = requireNotNull(session.gestureControl())
            assertEquals(64, control.width)
            assertEquals(96, control.height)
            assertTrue(control.send(byteArrayOf(1)))
            session.stop()
            assertFalse(control.send(byteArrayOf(2)), "a held touch must never migrate to another session")
            assertEquals(1L, sent.get())
            assertEquals(null, session.gestureControl())
        } finally {
            release.countDown()
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun sharedRecordingSessionPublishesItsMuxedPacketsToVideoObservers() {
        val stream = videoStream(
            width = 64,
            height = 96,
            config = H264_FIXTURE.config,
            packets = listOf(
                Packet(0, true, H264_FIXTURE.key),
                Packet(33_000, false, H264_FIXTURE.delta),
            ),
        )
        val openedConnections = AtomicLong(0)
        val transport = EmbeddedMirrorTransport { _, _ ->
            openedConnections.incrementAndGet()
            fakeConnection(stream)
        }
        val observed = CopyOnWriteArrayList<MirrorVideoPacket>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            maxReconnectAttempts = 0,
        )
        val subscription = session.addVideoPacketListener { observed += it }
        try {
            session.start("serial", MirrorStreamOptions())
            awaitTrue { observed.size >= 3 }
            assertTrue(observed.first().config)
            assertTrue(observed.any { it.keyFrame })
            assertTrue(observed.any { !it.config && !it.keyFrame })
            assertTrue(observed.all { it.width == 64 && it.height == 96 })
            assertTrue(observed.all { it.connectionEpoch == observed.first().connectionEpoch })
            assertEquals(1L, openedConnections.get(), "the video tap must reuse the recording stream")
        } finally {
            subscription.close()
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun advancedStreamWithoutAnInitialKeyFrameFallsBackCleanlyToH264() {
        val advancedWithoutKeyFrame = videoStream(
            width = 64,
            height = 96,
            config = byteArrayOf(1, 2, 3),
            packets = listOf(Packet(0, false, byteArrayOf(4, 5, 6))),
            codecId = ScrcpyCodecIds.AV1,
        )
        val h264Stream = videoStream(64, 96, H264_FIXTURE.config, listOf(Packet(0, true, H264_FIXTURE.key)))
        val requestedOptions = CopyOnWriteArrayList<MirrorStreamOptions>()
        val streams = ConcurrentLinkedQueue(listOf(advancedWithoutKeyFrame, h264Stream))
        val transport = EmbeddedMirrorTransport { _, options ->
            requestedOptions += options
            fakeConnection(requireNotNull(streams.poll()))
        }
        val file = tempFile()
        val diagnostics = CopyOnWriteArrayList<String>()
        val decoderCodecs = CopyOnWriteArrayList<Int>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(file),
            elapsedMillis = { 0 },
            maxReconnectAttempts = 0,
            reconnectDelay = Duration.ZERO,
            onDiagnostic = diagnostics::add,
        )
        val decoder = object : H264Decoder {
            override fun decode(input: InputStream, onFrame: (MirrorFrame) -> Unit) {
                input.readBytes()
            }

            override fun decode(input: InputStream, codecId: Int, onFrame: (MirrorFrame) -> Unit) {
                decoderCodecs += codecId
                input.readBytes()
            }
        }
        try {
            session.start("serial", MirrorStreamOptions(videoCodec = CaptureVideoCodec.AV1, videoEncoder = "test.av1"))
            session.attachDecoder(decoder) { }
            awaitTrue {
                session.hasReceivedFirstVideoPacket() && requestedOptions.size >= 2 && decoderCodecs.isNotEmpty()
            }
            assertEquals(listOf(CaptureVideoCodec.AV1, CaptureVideoCodec.H264), requestedOptions.map { it.videoCodec })
            assertEquals(listOf(ScrcpyCodecIds.H264), decoderCodecs.distinct(), "the pending AV1 config must never enter the H.264 decoder")
            assertTrue(diagnostics.any { it.contains("retrying with H.264") }, "fallback should be visible: $diagnostics")
        } finally {
            session.close()
        }
        org.bytedeco.javacv.FFmpegFrameGrabber(file).use { grabber ->
            grabber.start()
            assertEquals(AV_CODEC_ID_H264, grabber.videoCodec, "the finalized fallback file must contain H.264, not abandoned AV1 config")
            assertTrue(grabber.grabImage() != null, "the fallback H.264 key frame must be decodable")
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun sharedRecordingSessionClearsPacketPrerollAcrossRecordingStarts() {
        val streams = mapOf(
            "first-device" to videoStream(
                width = 64,
                height = 96,
                config = H264_FIXTURE.config,
                packets = listOf(Packet(111, true, H264_FIXTURE.key)),
            ),
            "second-device" to videoStream(
                width = 64,
                height = 96,
                config = H264_FIXTURE.config,
                packets = listOf(Packet(900, true, H264_FIXTURE.key)),
            ),
        )
        val transport = EmbeddedMirrorTransport { serial, _ -> fakeConnection(requireNotNull(streams[serial])) }
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            maxReconnectAttempts = 0,
        )
        val observed = CopyOnWriteArrayList<MirrorVideoPacket>()
        val subscriptions = mutableListOf<java.io.Closeable>()
        try {
            session.start("first-device", MirrorStreamOptions())
            awaitTrue { session.hasReceivedFirstVideoPacket() && session.connectionSnapshot().state == EmbeddedMirrorState.FAILED }
            session.stop()

            subscriptions += session.addVideoPacketListener(observed::add)
            assertTrue(observed.isEmpty(), "a new recording must not replay the previous device's config or GOP")

            session.start("second-device", MirrorStreamOptions())
            awaitTrue { observed.any { it.sourcePtsUs == 900L && it.keyFrame } }
            assertTrue(observed.none { it.sourcePtsUs == 111L }, "only the current recording's packets may reach its listener")
        } finally {
            subscriptions.forEach { it.close() }
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun sharedReconnectClearsReplayBeforeLiveButPreservesAttachedObserver() {
        val reconnectPayload = videoStreamPayload(
            H264_FIXTURE.config,
            listOf(Packet(900, true, H264_FIXTURE.key)),
        )
        val reconnectInput = DelayedPacketInputStream(videoStreamHeader(64, 96), reconnectPayload)
        val opened = AtomicInteger()
        val transport = EmbeddedMirrorTransport { _, _ ->
            if (opened.getAndIncrement() == 0) {
                fakeConnection(
                    videoStream(64, 96, H264_FIXTURE.config, listOf(Packet(100, true, H264_FIXTURE.key))),
                )
            } else {
                object : EmbeddedMirrorConnection {
                    override val videoInput: InputStream = reconnectInput
                    override val audioInput: InputStream? = null

                    override fun sendControl(bytes: ByteArray) = Unit

                    override fun close() = Unit
                }
            }
        }
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            maxReconnectAttempts = 1,
            reconnectDelay = Duration.ofMillis(1),
        )
        val allPackets = CopyOnWriteArrayList<MirrorVideoPacket>()
        val allSubscription = session.addVideoPacketListener(allPackets::add)
        var reconnectSubscription: java.io.Closeable? = null
        try {
            session.start("reconnect-device", MirrorStreamOptions())
            awaitTrue {
                session.connectionSnapshot().state == EmbeddedMirrorState.LIVE &&
                    session.connectionSnapshot().reconnectAttempt == 1 &&
                    reconnectInput.waitingForPayload.count == 0L
            }
            assertTrue(allPackets.any { it.keyFrame && it.sourcePtsUs == 100L })

            val reconnectPackets = CopyOnWriteArrayList<MirrorVideoPacket>()
            reconnectSubscription = session.addVideoPacketListener(reconnectPackets::add)
            assertTrue(reconnectPackets.isEmpty(), "the new connection must not replay the prior GOP")

            reconnectInput.releasePayload.countDown()
            awaitTrue { reconnectPackets.any { it.keyFrame && it.sourcePtsUs == 900L } }
            assertTrue(allPackets.any { it.keyFrame && it.sourcePtsUs == 900L })
        } finally {
            reconnectInput.releasePayload.countDown()
            reconnectSubscription?.close()
            allSubscription.close()
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun writesVideoStartingAtZeroAndReportsVideoStartElapsedOnFirstPacket() {
        val stream = videoStream(
            width = 100,
            height = 200,
            config = H264_FIXTURE.config,
            packets = listOf(Packet(5_000, true, H264_FIXTURE.key), Packet(38_000, false, H264_FIXTURE.delta)),
        )
        val transport = EmbeddedMirrorTransport { _, _ -> fakeConnection(stream) }
        val writtenPts = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        val elapsed = AtomicLong(1_000)
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { elapsed.get() },
            onVideoPacketWrittenHook = { pts, key -> writtenPts += pts to key },
        )
        try {
            session.start("serial", MirrorStreamOptions())
            awaitTrue { writtenPts.size >= 2 }
            assertEquals(0L, writtenPts[0].first, "first video packet must anchor the output timeline at 0")
            assertTrue(writtenPts[0].second, "first written packet must be the key frame")
            assertEquals(33_000L, writtenPts[1].first)
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun pathStatsTrackHeaderBytesConfigKeyFrameAndMuxedPackets() {
        val stream = videoStream(
            width = 100,
            height = 200,
            config = H264_FIXTURE.config,
            packets = listOf(Packet(5_000, true, H264_FIXTURE.key), Packet(38_000, false, H264_FIXTURE.delta)),
        )
        val transport = EmbeddedMirrorTransport { _, _ -> fakeConnection(stream) }
        val muxed = CopyOnWriteArrayList<Long>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 1_000 },
            onVideoPacketWrittenHook = { pts, _ -> muxed += pts },
        )
        try {
            assertFalse(session.hasReceivedFirstVideoPacket())
            session.start("serial", MirrorStreamOptions())
            awaitTrue { muxed.size >= 2 }
            val video = session.pathStats.video
            assertTrue(session.hasReceivedFirstVideoPacket())
            assertEquals(ScrcpyCodecIds.H264.toLong(), video.codecId.get())
            assertTrue(video.sessionMetaRecords.get() >= 1L)
            assertTrue(video.configPackets.get() >= 1L)
            assertTrue(video.keyFrames.get() >= 1L)
            assertTrue(video.packets.get() >= 3L)
            assertTrue(video.bytesRead.get() >= stream.size, "every stream byte must be counted")
            assertTrue(session.pathStats.muxedVideoPackets.get() >= 2L)
            assertTrue(session.pathStats.muxerStartedAtMs.get() != StreamPathCounters.NEVER)
            assertTrue(video.firstBytesAtMs.get() != StreamPathCounters.NEVER)
            assertTrue(session.pathStats.describe().contains("video{"), session.pathStats.describe())
        } finally {
            session.close()
        }
        assertTrue(session.isStopped)
    }

    @org.junit.Test(timeout = 20_000)
    fun reconnectContinuesThePtsTimelineForwardAndReportsAVideoGap() {
        val oneConnectionStream = videoStream(
            width = 64,
            height = 64,
            config = H264_FIXTURE.config,
            packets = listOf(Packet(0, true, H264_FIXTURE.key)),
        )
        val connections = ConcurrentLinkedQueue(listOf(oneConnectionStream, oneConnectionStream))
        val transport = EmbeddedMirrorTransport { _, _ -> fakeConnection(requireNotNull(connections.poll())) }
        val writtenPts = CopyOnWriteArrayList<Long>()
        val diagnostics = CopyOnWriteArrayList<String>()
        // A fake clock that advances on every read (rather than a fixed value flipped mid-test)
        // deterministically simulates a real-world reconnect gap regardless of how fast this
        // in-memory fake transport actually reconnects — nothing here depends on wall-clock timing.
        val elapsedValue = AtomicLong(1_000)
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { elapsedValue.get() },
            reconnectDelay = Duration.ZERO,
            onDiagnostic = { diagnostics += it },
            onVideoPacketWrittenHook = { pts, _ ->
                writtenPts += pts
                if (writtenPts.size == 1) elapsedValue.set(6_000)
            },
        )
        try {
            session.start("serial", MirrorStreamOptions())
            awaitTrue { writtenPts.size >= 2 }
            assertEquals(
                5_000_000L,
                writtenPts[1] - writtenPts[0],
                "the restarted source PTS must be re-anchored to all five seconds of host elapsed time: $writtenPts",
            )
            assertTrue(
                diagnostics.any { it.contains("video gap", ignoreCase = true) },
                "a reconnect must record an interruption diagnostic: $diagnostics",
            )
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun bufferedAudioFromThePreviousConnectionCannotCrossIntoTheNewTimelineEpoch() {
        val oldAudioWaiting = CountDownLatch(1)
        val releaseOldAudio = CountDownLatch(1)
        val releaseVideo = CountDownLatch(1)
        val opusHead = opusHeadExtradata()
        val oldAudioPrefix = intBytes(ScrcpyCodecIds.OPUS) + longBytes(1L shl 62) + intBytes(opusHead.size) + opusHead
        val staleAudioPacket = longBytes(120_000L) + intBytes(3) + byteArrayOf(7, 8, 9)
        val newAudioChunks = listOf(
            intBytes(ScrcpyCodecIds.OPUS),
            longBytes(1L shl 62) + intBytes(opusHead.size) + opusHead,
            longBytes(10_000L) + intBytes(3) + byteArrayOf(1, 2, 3),
        )
        val firstVideo = videoStream(64, 64, H264_FIXTURE.config, listOf(Packet(0, true, H264_FIXTURE.key)))
        val secondVideo = videoStream(64, 64, H264_FIXTURE.config, listOf(Packet(0, true, H264_FIXTURE.key)))
        val opens = AtomicInteger()
        val transport = EmbeddedMirrorTransport { _, _ ->
            when (opens.getAndIncrement()) {
                0 -> object : EmbeddedMirrorConnection {
                    override val videoInput: InputStream = ByteArrayInputStream(firstVideo)
                    override val audioInput: InputStream = BoundaryBlockingInputStream(
                        oldAudioPrefix,
                        staleAudioPacket,
                        oldAudioWaiting,
                        releaseOldAudio,
                    )

                    override fun sendControl(bytes: ByteArray) = Unit

                    override fun close() = Unit
                }
                1 -> object : EmbeddedMirrorConnection {
                    override val videoInput: InputStream = object : InputStream() {
                        private var initialized = false
                        private val blocking = BlockingAfterPayloadInputStream(secondVideo, releaseVideo)

                        private fun activateNextEpoch() {
                            if (initialized) return
                            initialized = true
                            assertTrue(oldAudioWaiting.await(2, TimeUnit.SECONDS), "old audio did not reach its blocked packet")
                            releaseOldAudio.countDown()
                        }

                        override fun read(): Int {
                            activateNextEpoch()
                            return blocking.read()
                        }

                        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                            activateNextEpoch()
                            return blocking.read(buffer, off, len)
                        }
                    }
                    override val audioInput: InputStream = PacedChunkInputStream(newAudioChunks, delayMs = 50)

                    override fun sendControl(bytes: ByteArray) = Unit

                    override fun close() { releaseVideo.countDown() }
                }
                else -> error("unexpected reconnect")
            }
        }
        val elapsed = AtomicLong(1_000)
        val writtenAudio = CopyOnWriteArrayList<Long>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { elapsed.get() },
            reconnectDelay = Duration.ZERO,
            onVideoPacketWrittenHook = { _, keyFrame -> if (keyFrame) elapsed.set(6_000) },
            onAudioPacketWrittenHook = { writtenAudio += it },
        )
        try {
            session.start("serial", MirrorStreamOptions(audio = true))
            awaitTrue(timeoutMs = 5_000) { writtenAudio.isNotEmpty() }
            assertEquals(
                listOf(5_010_000L),
                writtenAudio.toList(),
                "only the new connection's audio packet should use the re-anchored host clock",
            )
        } finally {
            releaseOldAudio.countDown()
            releaseVideo.countDown()
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun nativeLibraryInitializationFailureIsReportedWithoutRepeatedReconnects() {
        val attempts = AtomicInteger()
        val transport = EmbeddedMirrorTransport { _, _ ->
            attempts.incrementAndGet()
            throw ExceptionInInitializerError(UnsatisfiedLinkError("version `GLIBC_2.35' not found"))
        }
        val diagnostics = CopyOnWriteArrayList<String>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            reconnectDelay = Duration.ZERO,
            onDiagnostic = { diagnostics += it },
        )
        val snapshots = CopyOnWriteArrayList<EmbeddedMirrorSnapshot>()
        session.addConnectionListener { snapshot, _ -> snapshots += snapshot }
        try {
            session.start("serial", MirrorStreamOptions())
            awaitTrue { snapshots.any { it.state == EmbeddedMirrorState.FAILED } }

            assertEquals(1, attempts.get(), "a cached native-library initialization failure must not retry")
            assertTrue(diagnostics.any { it.contains("GLIBC_2.35") })
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun h264MirrorDecoderReceivesAFrameBeforeThePacketIsMuxed() {
        val stream = videoStream(64, 64, H264_FIXTURE.config, listOf(Packet(0, true, H264_FIXTURE.key)))
        val transport = EmbeddedMirrorTransport { _, _ -> fakeConnection(stream) }
        val keyFrameBytes = H264_FIXTURE.config.size + H264_FIXTURE.key.size
        val decoderHasKeyFrame = CountDownLatch(1)
        val fedBeforeWrite = AtomicBoolean(false)
        // The hook fires right after the muxer wrote the key frame, on the pump thread, so waiting for
        // the decoder in it only succeeds when the decoder was fed BEFORE that write.
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            maxReconnectAttempts = 0,
            onVideoPacketWrittenHook = { _, keyFrame ->
                if (keyFrame) fedBeforeWrite.set(decoderHasKeyFrame.await(2, TimeUnit.SECONDS))
            },
        )
        val decoder = object : H264Decoder {
            override fun decode(input: InputStream, onFrame: (MirrorFrame) -> Unit) {
                var total = 0
                val buffer = ByteArray(4_096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) return
                    total += count
                    if (total >= keyFrameBytes) decoderHasKeyFrame.countDown()
                }
            }
        }
        try {
            session.attachDecoder(decoder) { }
            session.start("serial", MirrorStreamOptions())
            awaitTrue(timeoutMs = 5_000) { session.hasStartedVideo() }
            assertTrue(fedBeforeWrite.get(), "the mirror decoder must see the key frame before the muxer writes it")
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun hasStartedVideoDoesNotWaitOnTheMuxerMonitor() {
        val muxer = StreamingMkvWriter(tempFile())
        val session = EmbeddedDeviceSession(
            EmbeddedMirrorTransport { _, _ -> fakeConnection(ByteArray(0)) },
            muxer,
            elapsedMillis = { 0 },
            maxReconnectAttempts = 0,
        )
        try {
            val answered = CountDownLatch(1)
            // CaptureRecorder's watchdog calls hasStartedVideo() while holding its own lock; a slow muxer
            // write holds the writer's monitor, so the read must complete even then.
            synchronized(muxer) {
                thread(isDaemon = true) {
                    session.hasStartedVideo()
                    answered.countDown()
                }
                assertTrue(answered.await(2, TimeUnit.SECONDS), "hasStartedVideo() must be lock-free")
            }
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun attachedMirrorDecoderNeverBlocksTheRecordingPump() {
        val packets = (1..40).map { index ->
            Packet(index * 33_000L, index == 1, if (index == 1) H264_FIXTURE.key else H264_FIXTURE.delta)
        }
        val stream = videoStream(64, 64, H264_FIXTURE.config, packets)
        val transport = EmbeddedMirrorTransport { _, _ -> fakeConnection(stream) }
        val writtenPts = CopyOnWriteArrayList<Long>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            onVideoPacketWrittenHook = { pts, _ -> writtenPts += pts },
        )
        try {
            // A decoder that never reads its input — the stand-in for a stalled/slow mirror.
            val stalledDecoder = object : H264Decoder {
                override fun decode(input: InputStream, onFrame: (MirrorFrame) -> Unit) {
                    Thread.sleep(10_000)
                }
            }
            session.attachDecoder(stalledDecoder) {}
            session.start("serial", MirrorStreamOptions())
            awaitTrue(timeoutMs = 5_000) { writtenPts.size >= packets.size }
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun directMirrorDecoderReceivesRecorderPacketMetadataWithoutBlockingMkvWrites() {
        val packets = (1..12).map { index ->
            Packet(index * 33_000L, index == 1, if (index == 1) H264_FIXTURE.key else H264_FIXTURE.delta)
        }
        val transport = EmbeddedMirrorTransport { _, _ -> fakeConnection(videoStream(64, 64, H264_FIXTURE.config, packets)) }
        val writtenPts = CopyOnWriteArrayList<Long>()
        val received = CopyOnWriteArrayList<BoundedScrcpyPacketFeed.Packet>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            onVideoPacketWrittenHook = { pts, _ -> writtenPts += pts },
        )
        val directDecoder = DirectH264Decoder { feed, onFrame ->
            while (true) {
                val packet = feed.nextPacket() ?: return@DirectH264Decoder
                received += packet
                if (!packet.config) onFrame(MirrorFrameInfo(64, 64, packet.ptsUs))
            }
        }
        try {
            session.attachDirectDecoder(directDecoder, onFrame = { })
            session.start("serial", MirrorStreamOptions())
            awaitTrue(timeoutMs = 5_000) { writtenPts.size >= packets.size }
            awaitTrue(timeoutMs = 5_000) { received.any { !it.config && it.keyFrame } }

            val keyPacket = requireNotNull(received.firstOrNull { !it.config && it.keyFrame })
            assertEquals(packets.first().ptsUs, keyPacket.ptsUs, "direct decoder must receive source PTS unchanged")
            assertTrue(received.any { it.config }, "direct decoder must receive SPS/PPS configuration")
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 15_000)
    fun anOldWorkerReleasedAfterRestartCannotCloseOrClearTheNewConnection() {
        val first = NonClosingBlockingConnection()
        val second = NonClosingBlockingConnection()
        val opens = AtomicLong(0)
        val transport = EmbeddedMirrorTransport { _, _ ->
            when (opens.getAndIncrement()) {
                0L -> first
                1L -> second
                else -> error("unexpected reconnect")
            }
        }
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
        )
        try {
            session.start("serial", MirrorStreamOptions())
            assertTrue(first.readStarted.await(2, TimeUnit.SECONDS), "first worker did not enter its blocking read")

            // close() intentionally does not release the first stream, so stop's bounded join
            // returns while that old worker is still alive. Starting again then publishes a new
            // currentConnection before the old worker is allowed to reach its finally block.
            session.stop()
            session.start("serial", MirrorStreamOptions())
            assertTrue(second.readStarted.await(2, TimeUnit.SECONDS), "second worker did not enter its blocking read")

            first.release.countDown()
            assertFalse(
                second.closed.await(1, TimeUnit.SECONDS),
                "the old worker must not close the new run's connection from its finally block",
            )
            assertTrue(session.sendControl(byteArrayOf(1)), "the new connection must remain current after old-worker cleanup")
            assertEquals(1L, second.controlCalls.get())
            assertEquals(EmbeddedMirrorState.LIVE, session.connectionSnapshot().state)
        } finally {
            first.release.countDown()
            second.release.countDown()
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun audioDisabledHeaderIsDiagnosedAsVideoOnlyNotAFailure() {
        val video = videoStream(64, 64, H264_FIXTURE.config, listOf(Packet(0, true, H264_FIXTURE.key)))
        val audio = ByteArrayOutputStream().also { out -> DataOutputStream(out).writeInt(ScrcpyCodecIds.STREAM_DISABLED) }.toByteArray()
        val transport = EmbeddedMirrorTransport { _, _ -> fakeConnection(video, audio) }
        val diagnostics = CopyOnWriteArrayList<String>()
        val writtenPts = CopyOnWriteArrayList<Long>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            onDiagnostic = { diagnostics += it },
            onVideoPacketWrittenHook = { pts, _ -> writtenPts += pts },
        )
        try {
            session.start("serial", MirrorStreamOptions(audio = true))
            awaitTrue { writtenPts.isNotEmpty() }
            awaitTrue { diagnostics.any { it.contains("audio", ignoreCase = true) } }
            assertTrue(
                diagnostics.none { it.contains("fail", ignoreCase = true) },
                "an unavailable audio stream must never be reported as a failure: $diagnostics",
            )
        } finally {
            session.close()
        }
    }

    // Regression test for a real bug caught by review before this shipped: runSession() used to
    // call pumpVideo() (which blocks on the video socket for the connection's whole lifetime) and
    // only pump audio *after* it returned — meaning audio was never actually read while a
    // recording was live, only once the connection was already ending. This proves audio packets
    // reach the muxer while the video socket is still blocked mid-stream, not after it.
    @org.junit.Test(timeout = 20_000)
    fun audioIsPumpedConcurrentlyWithVideoNotOnlyAfterItEnds() {
        val videoHeader = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).apply {
                writeInt(ScrcpyCodecIds.H264)
                writeInt(0x80000000.toInt())
                writeInt(64)
                writeInt(64)
                writeLong(1L shl 62)
                writeInt(H264_FIXTURE.config.size)
                write(H264_FIXTURE.config)
                writeLong(0L or (1L shl 61))
                writeInt(H264_FIXTURE.key.size)
                write(H264_FIXTURE.key)
            }
        }.toByteArray()
        val releaseVideo = CountDownLatch(1)
        val opusHead = opusHeadExtradata()
        // Several packets, paced a few ms apart (PacedChunkInputStream below) rather than all
        // available at once: writeAudioFrame() deliberately drops any audio packet that arrives
        // before video's own key frame has anchored the output timeline (see its doc) — with every
        // byte available instantly, the audio thread could race through (and drop) every packet
        // before the video thread, itself waiting out this same coordination, ever reaches its key
        // frame. A real device audio stream is never delivered all-at-once like that either.
        val audioChunks = buildList {
            add(intBytes(ScrcpyCodecIds.OPUS))
            add(longBytes(1L shl 62) + intBytes(opusHead.size))
            add(opusHead)
            repeat(20) { index ->
                add(longBytes(1_000L * index) + intBytes(5))
                add(byteArrayOf(1, 2, 3, 4, index.toByte()))
            }
        }
        val transport = EmbeddedMirrorTransport { _, _ ->
            object : EmbeddedMirrorConnection {
                override val videoInput: InputStream = BlockingAfterPayloadInputStream(videoHeader, releaseVideo)
                override val audioInput: InputStream = PacedChunkInputStream(audioChunks, delayMs = 3)

                override fun sendControl(bytes: ByteArray) = Unit

                override fun close() = Unit
            }
        }
        val audioPts = CopyOnWriteArrayList<Long>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            onAudioPacketWrittenHook = { pts -> audioPts += pts },
        )
        try {
            session.start("serial", MirrorStreamOptions(audio = true))
            // The video stream is still blocked (releaseVideo not counted down yet) — if audio were
            // only pumped after pumpVideo() returns, this would time out.
            awaitTrue(timeoutMs = 2_000) { audioPts.isNotEmpty() }
        } finally {
            releaseVideo.countDown()
            session.close()
        }
    }

    /** A minimal, structurally valid 19-byte OpusHead (magic + version + channels + pre-skip +
     * sample rate + gain + channel mapping family), matching what Streamer.writeAudioHeader's
     * config-packet fixup extracts from the device's real AOPUSHDR buffer. */
    private fun opusHeadExtradata(): ByteArray {
        val buffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buffer.put(1) // version
        buffer.put(2) // channel count
        buffer.putShort(0) // pre-skip
        buffer.putInt(48_000) // original sample rate
        buffer.putShort(0) // output gain
        buffer.put(0) // channel mapping family
        return buffer.array()
    }

    private fun intBytes(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array()

    private fun longBytes(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array()

    /** Delivers one pre-sliced chunk per read() call (never splitting or coalescing chunks),
     * pausing [delayMs] before every chunk after the first — see its call site's doc. */
    private class PacedChunkInputStream(chunks: List<ByteArray>, private val delayMs: Long) : InputStream() {
        private val queue = ArrayDeque(chunks)
        private var current: ByteArray? = null
        private var offset = 0
        private var deliveredFirst = false

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count <= 0) -1 else single[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (current == null || offset >= requireNotNull(current).size) {
                if (queue.isEmpty()) return -1
                if (deliveredFirst) Thread.sleep(delayMs)
                deliveredFirst = true
                current = queue.removeFirst()
                offset = 0
            }
            val chunk = requireNotNull(current)
            val count = minOf(len, chunk.size - offset)
            chunk.copyInto(buffer, off, offset, offset + count)
            offset += count
            return count
        }
    }

    private class BlockingAfterPayloadInputStream(
        private val payload: ByteArray,
        private val releaseEof: CountDownLatch,
    ) : InputStream() {
        private var offset = 0

        override fun read(): Int {
            if (offset < payload.size) return payload[offset++].toInt() and 0xff
            releaseEof.await()
            return -1
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (offset >= payload.size) {
                releaseEof.await()
                return -1
            }
            val count = minOf(len, payload.size - offset)
            payload.copyInto(buffer, off, offset, offset + count)
            offset += count
            return count
        }
    }

    private class BoundaryBlockingInputStream(
        prefix: ByteArray,
        suffix: ByteArray,
        private val waiting: CountDownLatch,
        private val release: CountDownLatch,
    ) : InputStream() {
        private val first = ByteArrayInputStream(prefix)
        private val rest = ByteArrayInputStream(suffix)
        private var crossedBoundary = false

        private fun activateSuffix() {
            if (crossedBoundary) return
            crossedBoundary = true
            waiting.countDown()
            release.await()
        }

        override fun read(): Int {
            val next = first.read()
            if (next >= 0) return next
            activateSuffix()
            return rest.read()
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            val firstCount = first.read(buffer, off, len)
            if (firstCount >= 0) return firstCount
            activateSuffix()
            return rest.read(buffer, off, len)
        }
    }

    /** A transport that remains read-blocked after close(), simulating an uncooperative old adb socket. */
    private class NonClosingBlockingConnection : EmbeddedMirrorConnection {
        val release = CountDownLatch(1)
        val readStarted = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val controlCalls = AtomicLong(0)
        override val videoInput: InputStream = object : InputStream() {
            override fun read(): Int {
                readStarted.countDown()
                release.await()
                return -1
            }

            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                readStarted.countDown()
                release.await()
                return -1
            }
        }
        override val audioInput: InputStream? = null

        override fun sendControl(bytes: ByteArray) {
            controlCalls.incrementAndGet()
        }

        override fun close() {
            closed.countDown()
        }
    }

    /**
     * The quit-during-capture path: the app closes the session while the device is still streaming
     * packets (a live socket feeding the pump, the muxer mid-write). The MKV must come out finalized
     * and seekable regardless: stop the writers first, then write the trailer exactly once.
     */
    @org.junit.Test(timeout = 30_000)
    fun closingWhileTheDeviceIsStillStreamingLeavesAFinalizedSeekableMkv() {
        val pipeIn = PipedInputStream(1 shl 20)
        val pipeOut = PipedOutputStream(pipeIn)
        val producerStop = AtomicBoolean(false)
        val transport = EmbeddedMirrorTransport { _, _ ->
            object : EmbeddedMirrorConnection {
                override val videoInput: InputStream = pipeIn
                override val audioInput: InputStream? = null

                override fun sendControl(bytes: ByteArray) = Unit

                override fun close() {
                    runCatching { pipeIn.close() }
                }
            }
        }
        val file = tempFile()
        val written = AtomicInteger()
        val diagnostics = CopyOnWriteArrayList<String>()
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(file, clusterTimeLimitMs = 100, clusterSizeLimitBytes = 4_096),
            elapsedMillis = { 0L },
            onDiagnostic = { diagnostics += it },
            onVideoPacketWrittenHook = { _, _ -> written.incrementAndGet() },
        )
        // The producer is the device: header, config, then a key frame and a delta every ~20 ms for
        // as long as the test runs — including while (and after) close() runs. It owns the pipe's
        // write end for its whole life (a dead writer thread would break the pipe).
        val producer = Thread {
            runCatching {
                pipeOut.write(videoStream(32, 32, H264_FIXTURE.config, emptyList()))
                var index = 0
                while (!producerStop.get()) {
                    val packet = Packet(index * 33_000L, index % 30 == 0, if (index % 30 == 0) H264_FIXTURE.key else H264_FIXTURE.delta)
                    pipeOut.write(packetBytes(packet))
                    pipeOut.flush()
                    index++
                    Thread.sleep(20)
                }
            }
        }.apply { isDaemon = true }
        try {
            producer.start()
            session.start("serial", MirrorStreamOptions())
            awaitTrue(timeoutMs = 10_000) { written.get() >= 15 }
            assertFalse(MkvStructure.read(file).isFinalized, "still recording: no trailer yet")

            val started = System.nanoTime()
            session.close() // the quit: must return promptly and leave a finished file
            val closeMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(closeMs < 6_000, "closing during an active write took $closeMs ms")

            val structure = MkvStructure.read(file)
            assertTrue(structure.segmentSizeKnown, "Segment size must be rewritten by the trailer: $structure")
            assertTrue(structure.hasCues, "finalized MKV must carry Cues: $structure")
            assertTrue(structure.isFinalized, "finalized MKV must carry a duration: $structure")
            assertTrue(diagnostics.none { "could not finalize" in it }, "finalization failed: $diagnostics")

            // Reopened by FFmpeg exactly like the player does: a real duration and a working seek.
            org.bytedeco.javacv.FFmpegFrameGrabber(file).use { grabber ->
                grabber.start()
                assertTrue(grabber.lengthInTime > 0, "reopened file reports no duration")
                grabber.timestamp = grabber.lengthInTime / 2
                assertTrue(grabber.grabImage() != null, "a seek into the middle of the finalized file must decode a frame")
            }
            // Idempotent: a second close (CaptureRecorder closes the session again from its own close())
            // must neither throw nor rewrite anything.
            val sizeAfterClose = file.length()
            session.close()
            assertEquals(sizeAfterClose, file.length())
        } finally {
            producerStop.set(true)
            runCatching { pipeOut.close() }
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun startAfterCloseOpensNoDeviceConnection() {
        val opens = AtomicInteger()
        val transport = EmbeddedMirrorTransport { _, _ ->
            opens.incrementAndGet()
            fakeConnection(ByteArray(0))
        }
        val session = EmbeddedDeviceSession(transport, StreamingMkvWriter(tempFile()), elapsedMillis = { 0 }, maxReconnectAttempts = 0)
        // Stop pressed while the capture is still starting: close() wins the race against start().
        session.close()
        try {
            session.start("serial", MirrorStreamOptions())

            assertTrue(session.isStopped, "a closed session must stay stopped")
            assertEquals(EmbeddedMirrorState.DISCONNECTED, session.connectionSnapshot().state)
            assertEquals(0, opens.get())
        } finally {
            session.close()
        }
    }

    @org.junit.Test(timeout = 20_000)
    fun microphoneThatOpensAfterTheSessionWasClosedIsReleased() {
        val opening = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val opens = AtomicInteger()
        val microphoneCloses = AtomicInteger()
        val transport = EmbeddedMirrorTransport { _, _ ->
            opens.incrementAndGet()
            fakeConnection(ByteArray(0))
        }
        val session = EmbeddedDeviceSession(
            transport,
            StreamingMkvWriter(tempFile()),
            elapsedMillis = { 0 },
            maxReconnectAttempts = 0,
            microphoneDeviceId = "test-microphone",
            openMicrophone = { _, _ ->
                opening.countDown()
                opened.await(5, TimeUnit.SECONDS)
                Closeable { microphoneCloses.incrementAndGet() }
            },
        )
        val starter = thread(isDaemon = true) { session.start("serial", MirrorStreamOptions()) }
        try {
            assertTrue(opening.await(5, TimeUnit.SECONDS), "start() did not reach the microphone")
            session.close()
            opened.countDown()
            starter.join(5_000)

            assertFalse(starter.isAlive)
            assertEquals(1, microphoneCloses.get(), "a microphone opened for a closed session must not stay open")
            assertEquals(0, opens.get())
        } finally {
            opened.countDown()
            session.close()
        }
    }

    @org.junit.Test(timeout = 30_000)
    fun stopWaitsForTheAudioPacketInProgressBeforeReleasingTheAudioDecoder() {
        val packetStarted = CountDownLatch(1)
        val releasePacket = CountDownLatch(1)
        val releaseVideo = CountDownLatch(1)
        val opusHead = "OpusHead".toByteArray()
        val audio = intBytes(ScrcpyCodecIds.OPUS) +
            longBytes(1L shl 62) + intBytes(opusHead.size) + opusHead +
            longBytes(0L) + intBytes(1) + byteArrayOf(1)
        val video = BlockingAfterPayloadInputStream(videoStream(32, 32, H264_FIXTURE.config, emptyList()), releaseVideo)
        val transport = EmbeddedMirrorTransport { _, _ ->
            object : EmbeddedMirrorConnection {
                override val videoInput: InputStream = video
                override val audioInput: InputStream = ByteArrayInputStream(audio)

                override fun sendControl(bytes: ByteArray) = Unit

                override fun close() { releaseVideo.countDown() }
            }
        }
        val session = EmbeddedDeviceSession(transport, StreamingMkvWriter(tempFile()), elapsedMillis = { 0 }, maxReconnectAttempts = 0)
        // A live-audio sink is called from inside the same section that decodes with the native audio
        // decoder, so blocking it holds that section open.
        session.attachLiveAudio(
            object : LiveAudioSink {
                override fun onAudioConfig(extradata: ByteArray) = Unit

                override fun onAudioPacket(ptsUs: Long, data: ByteArray) {
                    packetStarted.countDown()
                    releasePacket.await(10, TimeUnit.SECONDS)
                }

                override fun close() = Unit
            },
        )
        try {
            session.start("serial", MirrorStreamOptions(audio = true))
            assertTrue(packetStarted.await(5, TimeUnit.SECONDS), "no audio packet reached the pump")
            val stopper = thread(isDaemon = true) { session.stop() }
            stopper.join(1_000)
            assertTrue(stopper.isAlive, "stop() must not release the audio decoder under a running audio packet")

            releasePacket.countDown()
            stopper.join(5_000)
            assertFalse(stopper.isAlive)
        } finally {
            releasePacket.countDown()
            releaseVideo.countDown()
            session.close()
        }
    }

    private data class Packet(val ptsUs: Long, val keyFrame: Boolean, val data: ByteArray)

    private fun packetBytes(packet: Packet): ByteArray = ByteArrayOutputStream().also { out ->
        DataOutputStream(out).apply {
            var flags = packet.ptsUs
            if (packet.keyFrame) flags = flags or (1L shl 61)
            writeLong(flags)
            writeInt(packet.data.size)
            write(packet.data)
        }
    }.toByteArray()

    private fun videoStream(
        width: Int,
        height: Int,
        config: ByteArray,
        packets: List<Packet>,
        codecId: Int = ScrcpyCodecIds.H264,
    ): ByteArray = videoStreamHeader(width, height, codecId) + videoStreamPayload(config, packets)

    private fun videoStreamHeader(width: Int, height: Int, codecId: Int = ScrcpyCodecIds.H264): ByteArray = ByteArrayOutputStream().also { out ->
        DataOutputStream(out).apply {
            writeInt(codecId)
            writeInt(0x80000000.toInt())
            writeInt(width)
            writeInt(height)
        }
    }.toByteArray()

    private fun videoStreamPayload(config: ByteArray, packets: List<Packet>): ByteArray =
        ByteArrayOutputStream().also { out ->
            DataOutputStream(out).apply {
                writeLong(1L shl 62)
                writeInt(config.size)
                write(config)
                packets.forEach { packet ->
                    var flags = packet.ptsUs
                    if (packet.keyFrame) flags = flags or (1L shl 61)
                    writeLong(flags)
                    writeInt(packet.data.size)
                    write(packet.data)
                }
            }
        }.toByteArray()

    private fun fakeConnection(video: ByteArray, audio: ByteArray? = null): EmbeddedMirrorConnection = object : EmbeddedMirrorConnection {
        override val videoInput: InputStream = ByteArrayInputStream(video)
        override val audioInput: InputStream? = audio?.let { ByteArrayInputStream(it) }

        override fun sendControl(bytes: ByteArray) = Unit

        override fun close() = Unit
    }

    private fun tempFile() = Files.createTempFile("embedded-device-session-", ".mkv").toFile().apply { deleteOnExit() }

    private fun awaitTrue(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue(condition(), "condition was not met before timeout")
    }

    private class DelayedPacketInputStream(prefix: ByteArray, payload: ByteArray) : InputStream() {
        private val prefixInput = ByteArrayInputStream(prefix)
        private val payloadInput = ByteArrayInputStream(payload)
        val waitingForPayload = CountDownLatch(1)
        val releasePayload = CountDownLatch(1)

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, single.size)
            return if (count < 0) -1 else single[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val prefixCount = prefixInput.read(buffer, off, len)
            if (prefixCount >= 0) return prefixCount
            waitingForPayload.countDown()
            try {
                releasePayload.await()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return -1
            }
            return payloadInput.read(buffer, off, len)
        }

        override fun close() = Unit
    }

    private companion object {
        val H264_FIXTURE: H264Fixture by lazy { encodeH264Fixture() }
    }
}

private data class H264Fixture(val config: ByteArray, val key: ByteArray, val delta: ByteArray)

/** Encodes two tiny frames with the bundled libopenh264 encoder (same one
 * [com.indagium.capture.FfmpegCaptureVideoExporter] uses) and splits the Annex-B output into NAL
 * units, exactly like [com.indagium.capture.StreamingMkvWriterTest] does — reused here so
 * [EmbeddedDeviceSessionTest]'s synthetic packets carry structurally valid H.264 bytes. */
@Suppress("MagicNumber")
private fun encodeH264Fixture(): H264Fixture {
    val width = 32
    val height = 32
    val raw = Files.createTempFile("embedded-session-h264-fixture-", ".h264").toFile().apply { deleteOnExit() }
    val pixels = ByteBuffer.allocate(width * height * 3)
    val recorder = FFmpegFrameRecorder(raw, width, height, 0).apply {
        format = "h264"
        frameRate = 30.0
        videoCodec = AV_CODEC_ID_H264
        videoCodecName = "libopenh264"
        videoBitrate = 300_000
        gopSize = 30
    }
    recorder.start()
    try {
        repeat(2) { frameIndex ->
            pixels.clear()
            repeat(width * height) {
                val shade = ((frameIndex + 1) * 60).toByte()
                pixels.put(shade).put(shade).put(shade)
            }
            pixels.flip()
            recorder.timestamp = frameIndex * 33_000L
            recorder.recordImage(width, height, 8, 3, width * 3, AV_PIX_FMT_BGR24, pixels)
        }
    } finally {
        recorder.stop()
        recorder.release()
    }
    val bytes = raw.readBytes()
    raw.delete()
    val nalUnits = splitAnnexBNalUnits(bytes)
    val configUnits = mutableListOf<ByteArray>()
    var key: ByteArray? = null
    var delta: ByteArray? = null
    for (nal in nalUnits) {
        val start = if (nal.size >= 4 && nal[2] == 0.toByte() && nal[3] == 1.toByte()) 4 else 3
        when (nal[start].toInt() and 0x1f) {
            7, 8 -> configUnits += nal
            5 -> if (key == null) key = nal
            1 -> if (delta == null) delta = nal
        }
    }
    return H264Fixture(
        config = configUnits.reduce { acc, bytes2 -> acc + bytes2 },
        key = requireNotNull(key) { "fixture encode did not produce a key frame" },
        delta = delta ?: requireNotNull(key),
    )
}

private fun splitAnnexBNalUnits(bytes: ByteArray): List<ByteArray> {
    val starts = mutableListOf<Int>()
    var index = 0
    while (index + 3 < bytes.size) {
        val isFourByte = bytes[index] == 0.toByte() && bytes[index + 1] == 0.toByte() &&
            bytes[index + 2] == 0.toByte() && index + 3 < bytes.size && bytes[index + 3] == 1.toByte()
        val isThreeByte = !isFourByte && bytes[index] == 0.toByte() && bytes[index + 1] == 0.toByte() && bytes[index + 2] == 1.toByte()
        if (isFourByte || isThreeByte) {
            starts += index
            index += if (isFourByte) 4 else 3
        } else {
            index++
        }
    }
    return starts.indices.map { i ->
        val from = starts[i]
        val to = if (i + 1 < starts.size) starts[i + 1] else bytes.size
        bytes.copyOfRange(from, to)
    }
}
