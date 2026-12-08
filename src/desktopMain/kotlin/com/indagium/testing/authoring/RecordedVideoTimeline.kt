@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package com.indagium.testing.authoring

import com.indagium.capture.StreamingMkvWriter
import com.indagium.capture.mirror.MirrorVideoPacket
import com.indagium.capture.mirror.ScrcpyCodecIds
import com.indagium.capture.mirror.muxedVideoPacketPayload
import com.indagium.video.awaitFfmpegNatives
import com.indagium.video.guardedFrameGrabber
import com.indagium.video.seekToTimestampUs
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_AV1
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.Frame
import org.bytedeco.javacv.Java2DFrameConverter
import java.awt.image.BufferedImage
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

data class RecordedVideoTimelineSummary(
    val available: Boolean,
    val finished: Boolean,
    val alignment: String,
    val durationMs: Long,
    val packetCount: Long,
    val gapCount: Int,
    val capReached: Boolean,
    val warning: String?,
)

internal data class RecordedVideoFrameInfo(
    val requestedMs: Long,
    val actualMs: Long,
    val relation: String,
    val inputNumber: Int?,
    val ageMs: Long,
)

/** One decoded frame of the recorded video; [sessionMs] is the session-timeline time of the frame that was actually decoded. */
internal class RecordedVideoStill(val image: BufferedImage, val sessionMs: Long)

internal data class RecordedVideoStoryboard(
    val imageBase64: String,
    val mimeType: String,
    val frames: List<RecordedVideoFrameInfo>,
    val coveredInputs: List<Int>,
    val message: String,
)

/**
 * Bounded remux of video packets from the mirror's existing stream. It uses packet receipt as an
 * approximate host-time anchor, stores source PTS separately, and starts each reconnect/config
 * epoch in a separate MKV segment so timestamps and dimensions are never silently mixed.
 */
internal class RecordedVideoTimeline private constructor(
    private val maxDurationMs: Long,
    private val maxBytes: Long,
    private val maxQueueBytes: Long,
    private val wallClockMs: () -> Long,
    private val monotonicNanos: () -> Long,
    /** Set for a timeline opened from stored evidence: finished, read-only, and its files are never written or deleted. */
    private val stored: StoredVideoTimeline?,
) : Closeable {
    constructor(
        maxDurationMs: Long = MAX_DURATION_MS,
        maxBytes: Long = MAX_VIDEO_BYTES,
        maxQueueBytes: Long = MAX_QUEUE_BYTES,
        wallClockMs: () -> Long = System::currentTimeMillis,
        monotonicNanos: () -> Long = System::nanoTime,
    ) : this(maxDurationMs, maxBytes, maxQueueBytes, wallClockMs, monotonicNanos, null)

    private sealed interface Work {
        data class Packet(val packet: MirrorVideoPacket) : Work
    }

    private data class Segment(
        val file: File,
        val epoch: Long,
        val startElapsedMs: Long,
        val startAtNanos: Long,
        var endElapsedMs: Long,
        val packetMappings: MutableList<PacketTimestampMapping> = ArrayList(),
    )

    private data class PacketTimestampMapping(
        val segmentPtsUs: Long,
        val sessionElapsedMs: Long,
        val receivedAtMs: Long,
        val receivedAtNanos: Long,
        val sourcePtsUs: Long,
        val keyFrame: Boolean,
    )

    private data class FrameRequest(
        val requestedMs: Long,
        val relation: String,
        val inputNumber: Int? = null,
        val inputStartMs: Long? = null,
        val inputEndMs: Long? = null,
        val previousEndMs: Long? = null,
        val nextStartMs: Long? = null,
        val preferPredecessor: Boolean = false,
    )

    private data class DecodedFrame(
        val image: BufferedImage,
        val requestedMs: Long,
        val actualMs: Long,
        val relation: String,
        val inputNumber: Int?,
        val ageMs: Long,
    ) {
        fun toCell(): ContactSheetCell {
            val age = if (relation == "before" && ageMs > 0L) " • held $ageMs ms" else ""
            return ContactSheetCell(image, relation, "actual $actualMs ms • ${inputNumber?.let { "input $it " }.orEmpty()}$relation$age")
        }
    }

    /** The chosen frame of one request; [frame] is a deep copy the caller owns and must close. */
    private class SelectedFrame(val ptsUs: Long, val sessionMs: Long, val frame: Frame)

    /**
     * The grabbers one storyboard uses: each segment file is opened once and reused by every frame request in it (a request only
     * seeks), instead of being opened and probed again for every frame.
     */
    private class SegmentGrabbers : Closeable {
        private val open = HashMap<File, FFmpegFrameGrabber>()

        fun forSegment(segment: Segment): FFmpegFrameGrabber = open[segment.file] ?: run {
            awaitFfmpegNatives()
            val grabber = guardedFrameGrabber(segment.file).apply { setVideoOption("threads", "2") }
            try {
                grabber.start(false)
            } catch (failure: Exception) {
                releaseGrabber(grabber)
                throw failure
            }
            grabber.also { open[segment.file] = it }
        }

        override fun close() {
            open.values.forEach(::releaseGrabber)
            open.clear()
        }
    }

    internal val storageDirectory = stored?.directory ?: Files.createTempDirectory("indagium-recording-video-").toFile()
    private val sessionStartedAtMs = stored?.sessionStartedAtMs ?: wallClockMs()
    private val sessionStartedAtNanos = monotonicNanos()
    private val indexFile = File(storageDirectory, INDEX_FILE_NAME)
    private val queue = ArrayBlockingQueue<Work>(MAX_QUEUE_PACKETS)
    private val queuedBytes = AtomicLong(0)
    private val accepting = AtomicBoolean(stored == null)
    private val stopRequested = AtomicBoolean(stored != null)
    private val finished = AtomicBoolean(stored != null)
    private val deleteRequested = AtomicBoolean(false)
    private val cleanupStarted = AtomicBoolean(false)
    private val writtenPackets = AtomicLong(stored?.packetCount ?: 0)
    private val stoppedDurationMs = AtomicLong(stored?.stoppedDurationMs ?: -1L)
    private val stoppedWallClockMs = AtomicLong(stored?.stoppedWallClockMs ?: -1L)
    private val gapCounter = AtomicLong(stored?.gapCount?.toLong() ?: 0)
    private val storyboardLock = Any()

    @Volatile private var warning: String? = stored?.warning

    @Volatile private var lastGlobalElapsedMs = 0L

    // Writer state is touched only by [worker]; a stored timeline has no writer and its segments are filled in once, below.
    private val segments = ArrayList<Segment>()
    private var currentWriter: StreamingMkvWriter? = null
    private var currentIndex: BufferedWriter? = null
    private var currentSegment: Segment? = null
    private var pendingConfig: ByteArray? = null
    private var pendingWidth = 0
    private var pendingHeight = 0
    private var pendingCodecId = ScrcpyCodecIds.H264
    private var waitingForKeyFrame = true
    private var segmentNumber = 0
    private var writtenBytes = 0L
    private var lastSegmentPtsUs = -1L
    private var lastPacketAtNanos: Long? = null
    private var lastConnectionEpoch: Long? = null
    private val capped = AtomicBoolean(stored?.capReached == true)

    // A stored timeline never starts its writer: nothing is offered, written or deleted, and [awaitFinished] returns at once.
    private val worker = Thread(::writePackets, "recorded-video-timeline").apply { isDaemon = true; if (stored == null) start() }

    init {
        stored?.let { restored -> segments += restored.segments.map { it.toSegment() } }
    }

    /** True when this timeline was opened from stored evidence: its files belong to the stored recording and are left alone. */
    internal val isStored: Boolean get() = stored != null

    private fun StoredVideoSegment.toSegment() = Segment(
        file = File(storageDirectory, fileName),
        epoch = connectionEpoch,
        startElapsedMs = startElapsedMs,
        startAtNanos = mappings.firstOrNull()?.receivedAtNanos ?: 0L,
        endElapsedMs = endElapsedMs,
        packetMappings = mappings.mapTo(ArrayList()) {
            PacketTimestampMapping(it.segmentPtsUs, it.sessionElapsedMs, it.receivedAtMs, it.receivedAtNanos, it.sourcePtsUs, it.keyFrame)
        },
    )

    /** Called on the stream pump. It only reserves/enqueues bounded memory and never does disk or decoder work. */
    fun offer(packet: MirrorVideoPacket) {
        if (!accepting.get() || finished.get()) return
        val pending = queuedBytes.addAndGet(packet.data.size.toLong())
        if (pending > maxQueueBytes || queue.remainingCapacity() == 0 || !queue.offer(Work.Packet(packet))) {
            queuedBytes.addAndGet(-packet.data.size.toLong())
            capped.set(true)
            stopWithWarning("Video timeline stopped at its bounded packet queue limit; earlier frames remain available.")
        }
    }

    fun stop() {
        if (stored != null) return
        accepting.set(false)
        stopRequested.set(true)
        freezeDuration()
    }

    fun awaitFinished(timeoutMs: Long = DRAIN_TIMEOUT_MS): Boolean {
        if (Thread.currentThread() !== worker) worker.join(timeoutMs)
        return finished.get()
    }

    fun summary(): RecordedVideoTimelineSummary {
        val hasSegment = finished.get() && segments.any { it.file.isFile && it.file.length() > 0L }
        return RecordedVideoTimelineSummary(
            available = hasSegment,
            finished = finished.get(),
            alignment = "Approximate host packet-receipt alignment; original scrcpy source PTS is retained separately. Pre-roll may predate session time zero.",
            durationMs = stoppedDurationMs.get().takeIf { it >= 0L }
                ?: ((monotonicNanos() - sessionStartedAtNanos).coerceAtLeast(0L) / 1_000_000L).coerceAtMost(maxDurationMs),
            packetCount = writtenPackets.get(),
            gapCount = gapCounter.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            capReached = capped.get(),
            warning = warning,
        )
    }

    /** Approximate host-time offset in the session timeline for a recorded input wall-clock timestamp. */
    fun sessionOffsetMs(wallClockTimestampMs: Long): Long = wallClockTimestampMs - sessionStartedAtMs

    /** The wall-clock time of a session-timeline offset; the inverse of [sessionOffsetMs]. */
    fun wallClockOfSessionMs(sessionOffsetMs: Long): Long = sessionStartedAtMs + sessionOffsetMs

    /**
     * The picture the video held at each of [sessionTimesMs] (session offsets, clamped to the video): the latest decoded frame at or
     * before it, so a static screen that produced no packets is still shown. An entry is null where the video cannot show one
     * (no segment, a password-sensitive window, a decode failure); the whole result is null when the video is not finished or the
     * decoder failed. Frames are decoded one at a time on the caller's thread, never on the UI thread.
     */
    fun stillsAt(sessionTimesMs: List<Long>, allInputs: List<RewriteInput>): List<RecordedVideoStill?>? {
        if (!finished.get() || sessionTimesMs.isEmpty()) return null
        val sensitive = sensitiveIntervals(chronologicalInputs(allInputs))
        val duration = summary().durationMs
        return synchronized(storyboardLock) {
            runCatching {
                val availableSegments = segments.toList()
                SegmentGrabbers().use { grabbers ->
                    sessionTimesMs.map { time ->
                        val request = FrameRequest(time.coerceIn(0L, duration), "still", preferPredecessor = true)
                        decodeRequest(request, availableSegments, sensitive, grabbers)?.let { RecordedVideoStill(it.image, it.actualMs) }
                    }
                }
            }.getOrNull()
        }
    }

    /** Five decoded frames around one input; actual timestamps are checked against its input interval and neighbours. */
    fun storyboardForInput(inputNumber: Int, allInputs: List<RewriteInput>): RecordedVideoStoryboard? {
        if (!finished.get()) return null
        val inputs = chronologicalInputs(allInputs)
        val index = inputs.indexOfFirst { it.number == inputNumber }
        val row = inputs.getOrNull(index)?.row ?: return null
        val sensitive = sensitiveIntervals(inputs)
        if (sensitive.any { row.inputAtMs in it || row.inputStartMs in it }) return null
        val duration = summary().durationMs
        val inputStart = row.inputStartMs - sessionStartedAtMs
        val inputEnd = (row.inputAtMs - sessionStartedAtMs).coerceAtLeast(inputStart)
        val previousEnd = previousInputBoundary(inputs, index)
        val nextStart = nextInputBoundary(inputs, index)
        val afterEnd = minOf(duration, inputEnd + MAX_SIDE_WINDOW_MS, nextStart ?: Long.MAX_VALUE)
        val afterRoom = afterEnd - inputEnd
        val requests = buildList {
            // A static screen may produce no packets for minutes; select the latest decoded predecessor at this boundary.
            add(inputFrameRequest(inputNumber, inputStart, inputStart, inputEnd, previousEnd, nextStart, preferPredecessor = true))
            if (previousEnd != null && inputStart - previousEnd > MIN_SIDE_WINDOW_MS) {
                val offset = minOf(BEFORE_SAMPLE_OFFSET_MS, (inputStart - previousEnd) / 2)
                add(inputFrameRequest(inputNumber, inputStart - offset, inputStart, inputEnd, previousEnd, nextStart, preferPredecessor = true))
            }
            addAll(afterFrameRequests(inputNumber, inputStart, inputEnd, previousEnd, nextStart, afterRoom))
        }.distinctBy { it.requestedMs }.filter { it.requestedMs <= duration }
        return createStoryboard(requests, inputs, sensitive, inputNumber)
    }

    private fun inputFrameRequest(
        inputNumber: Int,
        requestedMs: Long,
        inputStart: Long,
        inputEnd: Long,
        previousEnd: Long?,
        nextStart: Long?,
        relation: String = "before",
        preferPredecessor: Boolean = false,
    ) = FrameRequest(
        requestedMs,
        relation,
        inputNumber,
        inputStart,
        inputEnd,
        previousEnd,
        nextStart,
        preferPredecessor,
    )

    private fun afterFrameRequests(
        inputNumber: Int,
        inputStart: Long,
        inputEnd: Long,
        previousEnd: Long?,
        nextStart: Long?,
        afterRoom: Long,
    ): List<FrameRequest> {
        if (afterRoom <= MIN_SIDE_WINDOW_MS) return emptyList()
        return listOf(
            afterFrameRequest(inputNumber, inputEnd + minOf(EARLY_SAMPLE_MS, afterRoom / 4), inputStart, inputEnd, previousEnd, nextStart),
            afterFrameRequest(inputNumber, inputEnd + minOf(MIDDLE_SAMPLE_MS, afterRoom / 2), inputStart, inputEnd, previousEnd, nextStart),
            afterFrameRequest(inputNumber, inputEnd + minOf(LATE_SAMPLE_MS, afterRoom * 3 / 4), inputStart, inputEnd, previousEnd, nextStart),
            afterFrameRequest(inputNumber, inputEnd + minOf(SETTLED_SAMPLE_MS, afterRoom * 7 / 8), inputStart, inputEnd, previousEnd, nextStart),
        )
    }

    private fun afterFrameRequest(
        inputNumber: Int,
        requestedMs: Long,
        inputStart: Long,
        inputEnd: Long,
        previousEnd: Long?,
        nextStart: Long?,
    ) = inputFrameRequest(inputNumber, requestedMs, inputStart, inputEnd, previousEnd, nextStart, relation = "after")

    /** A time range can reveal transitions across inputs; the range is bounded to thirty seconds and six images. */
    fun storyboardForRange(startMs: Long, endMs: Long, allInputs: List<RewriteInput>): RecordedVideoStoryboard? {
        val inputs = chronologicalInputs(allInputs)
        if (!finished.get() || startMs < 0 || endMs <= startMs || endMs - startMs > MAX_STORYBOARD_RANGE_MS) return null
        val duration = summary().durationMs
        val from = startMs.coerceAtMost(duration)
        val to = endMs.coerceAtMost(duration)
        if (to <= from) return null
        val span = to - from
        val requests = (0 until RANGE_FRAME_COUNT).map { index ->
            val time = if (RANGE_FRAME_COUNT == 1) from else from + span * index / (RANGE_FRAME_COUNT - 1)
            // Include the held screen at the range start (for example a static launcher that produced no packets near a tap).
            FrameRequest(time, "range", preferPredecessor = index == 0)
        }.distinctBy { it.requestedMs }
        return createStoryboard(requests, inputs, sensitiveIntervals(inputs), null)
    }

    private fun createStoryboard(
        requests: List<FrameRequest>,
        inputs: List<RewriteInput>,
        sensitive: List<LongRange>,
        inputNumber: Int?,
    ): RecordedVideoStoryboard? {
        if (!finished.get() || requests.isEmpty()) return null
        val decoded = synchronized(storyboardLock) { decodeFrames(requests, sensitive) } ?: return null
        if (decoded.isEmpty()) return null
        val attributed = attributeRangeFrames(decoded, inputs)
        val image = composeContactSheet(attributed.map(DecodedFrame::toCell))
        val output = java.io.ByteArrayOutputStream()
        if (!ImageIO.write(image, "png", output)) return null
        val coverage = coveredInputs(decoded, inputs)
        return RecordedVideoStoryboard(
            imageBase64 = Base64.getEncoder().encodeToString(output.toByteArray()),
            mimeType = "image/png",
            frames = attributed.map { RecordedVideoFrameInfo(it.requestedMs, it.actualMs, it.relation, it.inputNumber, it.ageMs) },
            coveredInputs = coverage,
            message = buildString {
                append("Decoded frames are labelled with actual MKV timestamps. Alignment to input wall-clock times is approximate packet-receipt mapping.")
                inputNumber?.let { append(" Input $it is marked; held predecessors show their actual age.") }
                if (sensitive.isNotEmpty()) append(" Password-sensitive time windows were excluded.")
                val timeline = summary()
                if (timeline.gapCount > 0) append(" The recorded stream contains ${timeline.gapCount} reconnect or timing gap(s).")
            },
        )
    }

    private fun decodeFrames(requests: List<FrameRequest>, sensitive: List<LongRange>): List<DecodedFrame>? = runCatching {
        val availableSegments = segments.toList()
        SegmentGrabbers().use { grabbers ->
            requests.take(MAX_STORYBOARD_FRAMES)
                .mapNotNull { request -> decodeRequest(request, availableSegments, sensitive, grabbers) }
                .distinctBy { it.actualMs to it.inputNumber }
        }
    }.getOrNull()

    private fun decodeRequest(
        request: FrameRequest,
        availableSegments: List<Segment>,
        sensitive: List<LongRange>,
        grabbers: SegmentGrabbers,
    ): DecodedFrame? {
        val segment = segmentForTime(availableSegments, request.requestedMs, request.preferPredecessor) ?: return null
        val localTargetMs = (request.requestedMs - segment.startElapsedMs).coerceAtLeast(0L)
        val seekPtsUs = seekKeyframe(segment, localTargetMs)
        val selected = selectFrame(grabbers.forSegment(segment), segment, seekPtsUs, localTargetMs, request) ?: return null
        return selected.frame.use { frame ->
            val wallMs = sessionStartedAtMs + selected.sessionMs
            if (sensitive.any { wallMs in it }) return@use null
            val relation = actualRelation(request, selected.sessionMs) ?: return@use null
            val image = Java2DFrameConverter().convert(frame)?.let(::copyImage) ?: return@use null
            val ageMs = when (relation) {
                "before" -> request.requestedMs - selected.sessionMs
                else -> selected.sessionMs - request.requestedMs
            }
            DecodedFrame(
                image,
                request.requestedMs,
                selected.sessionMs,
                relation,
                request.inputNumber,
                ageMs.coerceAtLeast(0L),
            )
        }
    }

    private fun seekKeyframe(segment: Segment, localTargetMs: Long): Long =
        segment.packetMappings.asSequence()
            .filter { it.keyFrame && it.segmentPtsUs / MICROS_PER_MILLI <= localTargetMs }
            .maxOfOrNull { it.segmentPtsUs }
            ?: segment.packetMappings.firstOrNull { it.keyFrame }?.segmentPtsUs
            ?: 0L

    /**
     * Seeks the already open [grabber] to [seekPtsUs] and scans forward once, keeping a copy of the frame the request selects (a
     * predecessor request only knows its frame after passing it), so the frame is never decoded a second time.
     */
    private fun selectFrame(
        grabber: FFmpegFrameGrabber,
        segment: Segment,
        seekPtsUs: Long,
        localTargetMs: Long,
        request: FrameRequest,
    ): SelectedFrame? {
        grabber.seekToTimestampUs(seekPtsUs)
        var selected: SelectedFrame? = null
        try {
            var count = 0
            var scanning = true
            while (scanning && count < MAX_DECODED_FRAMES_PER_REQUEST) {
                val frame = grabber.grabImage()
                if (frame == null) {
                    scanning = false
                } else {
                    count++
                    val actualUs = frameTimestamp(frame, grabber, localTargetMs)
                    if (actualUs >= 0L) {
                        val actualMs = mappedTimestamp(segment, actualUs)
                        if (request.selects(actualMs)) {
                            selected?.frame?.close()
                            selected = SelectedFrame(actualUs, actualMs, frame.clone())
                        }
                        if (request.finishedScanning(actualMs, selected != null)) scanning = false
                    }
                }
            }
            return selected.also { selected = null }
        } finally {
            selected?.frame?.close()
        }
    }

    private fun frameTimestamp(frame: Frame, grabber: FFmpegFrameGrabber, localTargetMs: Long): Long =
        frame.timestamp.takeIf { it > 0L || localTargetMs == 0L } ?: grabber.timestamp

    private fun mappedTimestamp(segment: Segment, ptsUs: Long): Long =
        nearestMapping(segment.packetMappings, ptsUs)?.sessionElapsedMs
            ?: (segment.startElapsedMs + ptsUs / MICROS_PER_MILLI)

    private fun FrameRequest.selects(actualMs: Long): Boolean = when {
        preferPredecessor -> actualMs <= requestedMs
        actualMs >= requestedMs -> true
        else -> false
    }

    private fun FrameRequest.finishedScanning(actualMs: Long, hasSelection: Boolean): Boolean = when {
        preferPredecessor && actualMs > requestedMs -> true
        !preferPredecessor && actualMs >= requestedMs -> true
        relation == "range" && hasSelection -> true
        else -> false
    }

    private fun segmentForTime(available: List<Segment>, requestedMs: Long, preferPredecessor: Boolean): Segment? {
        val containing = available.firstOrNull { requestedMs in it.startElapsedMs..it.endElapsedMs }
        if (containing != null) return containing
        if (preferPredecessor) return available.filter { it.startElapsedMs <= requestedMs }.maxByOrNull { it.endElapsedMs }
        return available.minByOrNull { segment ->
            when {
                requestedMs < segment.startElapsedMs -> segment.startElapsedMs - requestedMs
                else -> requestedMs - segment.endElapsedMs
            }
        }?.takeIf { segment ->
            val distance = if (requestedMs < segment.startElapsedMs) segment.startElapsedMs - requestedMs else requestedMs - segment.endElapsedMs
            distance <= SEGMENT_EDGE_TOLERANCE_MS
        }
    }

    private fun actualRelation(request: FrameRequest, actualMs: Long): String? {
        if (request.inputNumber == null) return request.relation
        val inputStart = request.inputStartMs ?: return null
        val inputEnd = request.inputEndMs ?: return null
        val previousEnd = request.previousEndMs
        val nextStart = request.nextStartMs
        return when {
            actualMs < inputStart && (previousEnd == null || actualMs > previousEnd) && (nextStart == null || actualMs < nextStart) -> "before"
            actualMs > inputEnd && (nextStart == null || actualMs < nextStart) && (previousEnd == null || actualMs > previousEnd) -> "after"
            actualMs in inputStart..inputEnd -> "during"
            else -> null
        }
    }

    private fun copyImage(source: BufferedImage): BufferedImage =
        BufferedImage(source.width, source.height, BufferedImage.TYPE_3BYTE_BGR).also { copy ->
            val graphics = copy.createGraphics()
            try {
                graphics.drawImage(source, 0, 0, null)
            } finally {
                graphics.dispose()
            }
        }

    /** packetMappings are appended in strictly increasing mux-PTS order. */
    private fun nearestMapping(mappings: List<PacketTimestampMapping>, ptsUs: Long): PacketTimestampMapping? {
        if (mappings.isEmpty()) return null
        var low = 0
        var high = mappings.lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            val candidate = mappings[middle].segmentPtsUs
            when {
                candidate < ptsUs -> low = middle + 1
                candidate > ptsUs -> high = middle - 1
                else -> return mappings[middle]
            }
        }
        val before = mappings.getOrNull(high)
        val after = mappings.getOrNull(low)
        return when {
            before == null -> after
            after == null -> before
            ptsUs - before.segmentPtsUs <= after.segmentPtsUs - ptsUs -> before
            else -> after
        }
    }

    /**
     * The recorded inputs in the order they happened. The numbers the AI sees follow the review order, which the reviewer may have
     * changed, and an author-added input has no time at all; the boundaries and frame attribution below need real chronology.
     */
    private fun chronologicalInputs(inputs: List<RewriteInput>): List<RewriteInput> =
        inputs.filterNot { it.fixed }.sortedBy { it.row.inputAtMs }

    private fun previousInputBoundary(inputs: List<RewriteInput>, index: Int): Long? =
        inputs.take(index).maxOfOrNull { it.row.inputAtMs - sessionStartedAtMs }

    private fun nextInputBoundary(inputs: List<RewriteInput>, index: Int): Long? =
        inputs.drop(index + 1).minOfOrNull { it.row.inputStartMs - sessionStartedAtMs }

    private fun attributeRangeFrames(frames: List<DecodedFrame>, inputs: List<RewriteInput>): List<DecodedFrame> = frames.map { frame ->
        if (frame.inputNumber != null) return@map frame
        val owner = inputs.indices.firstNotNullOfOrNull { index ->
            val input = inputs[index]
            val start = input.row.inputStartMs - sessionStartedAtMs
            val end = input.row.inputAtMs - sessionStartedAtMs
            frameOwner(input.number, frame.actualMs, start, end, previousInputBoundary(inputs, index), nextInputBoundary(inputs, index))
        }
        owner?.let { (number, relation, age) -> frame.copy(relation = relation, inputNumber = number, ageMs = age) } ?: frame
    }

    private fun frameOwner(number: Int, frameMs: Long, start: Long, end: Long, previousEnd: Long?, nextStart: Long?): Triple<Int, String, Long>? {
        val afterPrevious = previousEnd == null || frameMs > previousEnd
        val beforeNext = nextStart == null || frameMs < nextStart
        return when {
            frameMs < start && afterPrevious && beforeNext -> Triple(number, "before", start - frameMs)
            frameMs > end && afterPrevious && beforeNext -> Triple(number, "after", frameMs - end)
            frameMs in start..end -> Triple(number, "during", 0L)
            else -> null
        }
    }

    private fun coveredInputs(frames: List<DecodedFrame>, inputs: List<RewriteInput>): List<Int> = inputs.mapIndexedNotNull { index, input ->
        val start = input.row.inputStartMs - sessionStartedAtMs
        val end = input.row.inputAtMs - sessionStartedAtMs
        val previousEnd = previousInputBoundary(inputs, index)
        val nextStart = nextInputBoundary(inputs, index)
        val before = frames.any { frame ->
            frame.actualMs < start && (previousEnd == null || frame.actualMs > previousEnd) && (nextStart == null || frame.actualMs < nextStart)
        }
        val after = frames.any { frame ->
            frame.actualMs > end && (nextStart == null || frame.actualMs < nextStart) && (previousEnd == null || frame.actualMs > previousEnd)
        }
        input.number.takeIf { before && after }
    }

    private fun sensitiveIntervals(inputs: List<RewriteInput>): List<LongRange> =
        rewriteSensitiveIntervals(inputs, stoppedWallClockMs.get().takeIf { it >= 0L } ?: Long.MAX_VALUE)

    private fun writePackets() {
        try {
            while (true) {
                val item = queue.poll(100, TimeUnit.MILLISECONDS)
                if (item == null) {
                    if (stopRequested.get() && queue.isEmpty()) break
                    continue
                }
                val packet = (item as Work.Packet).packet
                queuedBytes.addAndGet(-packet.data.size.toLong())
                processPacket(packet)
            }
        } catch (failure: Throwable) {
            stopWithWarning("Video timeline writer stopped: ${failure.message ?: failure::class.simpleName}.")
        } finally {
            finishSegment()
            if (segments.isEmpty() && warning == null) {
                warning = "No usable initial video configuration and key frame were captured; use available screen snapshots."
            }
            finished.set(true)
            if (deleteRequested.get()) scheduleCleanup()
        }
    }

    private fun processPacket(packet: MirrorVideoPacket) {
        if (capped.get()) return
        prepareEpoch(packet)
        recordPacketGap(packet)
        lastPacketAtNanos = packet.receivedAtNanos
        lastConnectionEpoch = packet.connectionEpoch
        if (packet.config) {
            acceptConfiguration(packet)
            return
        }
        if (needsNewSegment(packet) && !startSegment(packet)) return
        writePacket(packet)
    }

    private fun prepareEpoch(packet: MirrorVideoPacket) {
        val previousEpoch = lastConnectionEpoch
        if (previousEpoch != null && previousEpoch != packet.connectionEpoch) {
            gapCounter.incrementAndGet()
            finishSegment()
            pendingConfig = null
            pendingWidth = 0
            pendingHeight = 0
            pendingCodecId = ScrcpyCodecIds.H264
            waitingForKeyFrame = true
        }
    }

    private fun recordPacketGap(packet: MirrorVideoPacket) {
        val previousReceipt = lastPacketAtNanos
        if (previousReceipt != null && packet.receivedAtNanos - previousReceipt > MAX_GAP_NANOS) gapCounter.incrementAndGet()
    }

    private fun acceptConfiguration(packet: MirrorVideoPacket) {
        if (currentSegment != null) {
            gapCounter.incrementAndGet()
            finishSegment()
        }
        pendingConfig = packet.data
        pendingWidth = packet.width
        pendingHeight = packet.height
        pendingCodecId = packet.codecId
        waitingForKeyFrame = true
    }

    private fun needsNewSegment(packet: MirrorVideoPacket): Boolean =
        packet.keyFrame && (currentSegment == null || waitingForKeyFrame)

    private fun startSegment(packet: MirrorVideoPacket): Boolean {
        val config = pendingConfig ?: return false
        if (pendingWidth <= 0 || pendingHeight <= 0) return false
        val elapsed = sessionElapsedMs(packet.receivedAtNanos)
        if (exceedsTimelineLimits(elapsed, 0)) {
            stopAtLimit("Video timeline reached its duration or file-size limit; input recording continued.")
            return false
        }
        val file = File(storageDirectory, "timeline-${++segmentNumber}.mkv")
        currentWriter = StreamingMkvWriter(file).also {
            it.start(pendingWidth, pendingHeight, config, ffmpegCodecId(pendingCodecId))
        }
        currentIndex = FileWriter(indexFile, true).buffered()
        currentSegment = Segment(file, packet.connectionEpoch, elapsed, packet.receivedAtNanos, elapsed)
        segments += requireNotNull(currentSegment)
        waitingForKeyFrame = false
        lastSegmentPtsUs = -1L
        return true
    }

    private fun writePacket(packet: MirrorVideoPacket) {
        val activeWriter = currentWriter ?: return
        val segment = currentSegment ?: return
        val globalElapsed = sessionElapsedMs(packet.receivedAtNanos)
        val segmentPtsUs = ((packet.receivedAtNanos - segment.startAtNanos).coerceAtLeast(0L) / NANOS_PER_MILLI) * MICROS_PER_MILLI
        val safePtsUs = maxOf(segmentPtsUs, lastSegmentPtsUs + MICROS_PER_MILLI).coerceAtLeast(0L)
        val payload = muxedVideoPacketPayload(packet.codecId, pendingConfig, packet.keyFrame, packet.data)
        if (exceedsTimelineLimits(globalElapsed, payload.size)) {
            stopAtLimit("Video timeline reached its duration, file-size, or packet-index limit; input recording continued.")
            return
        }
        activeWriter.writeVideoPacket(safePtsUs, packet.keyFrame, payload)
        lastSegmentPtsUs = safePtsUs
        segment.endElapsedMs = maxOf(segment.endElapsedMs, globalElapsed)
        lastGlobalElapsedMs = maxOf(lastGlobalElapsedMs, globalElapsed.coerceAtLeast(0L))
        segment.packetMappings += PacketTimestampMapping(
            safePtsUs,
            globalElapsed,
            packet.receivedAtMs,
            packet.receivedAtNanos,
            packet.sourcePtsUs,
            packet.keyFrame,
        )
        writtenBytes += payload.size
        writtenPackets.incrementAndGet()
        writeIndex(packet, segment, safePtsUs, globalElapsed)
        if (packet.keyFrame) pendingConfig = null
    }

    private fun exceedsTimelineLimits(elapsedMs: Long, nextPacketBytes: Int): Boolean =
        elapsedMs > maxDurationMs || writtenBytes + nextPacketBytes > maxBytes ||
            writtenPackets.get() >= MAX_WRITTEN_PACKETS

    private fun stopAtLimit(message: String) {
        capped.set(true)
        stopWithWarning(message)
    }

    private fun writeIndex(packet: MirrorVideoPacket, segment: Segment, segmentPtsUs: Long, globalElapsedMs: Long) {
        val entry = buildString {
            append("{\"segment\":$segmentNumber,\"segmentStartElapsedMs\":${segment.startElapsedMs},")
            append("\"segmentPtsUs\":$segmentPtsUs,\"sessionElapsedMs\":$globalElapsedMs,")
            append("\"sourcePtsUs\":${packet.sourcePtsUs},\"receivedAtMs\":${packet.receivedAtMs},")
            append("\"receivedAtNanos\":${packet.receivedAtNanos},\"connectionEpoch\":${packet.connectionEpoch},")
            append("\"sequence\":${packet.sequence},\"width\":${packet.width},\"height\":${packet.height},")
            append("\"keyFrame\":${packet.keyFrame}}\n")
        }
        currentIndex?.append(entry)
    }

    private fun sessionElapsedMs(receivedAtNanos: Long): Long = (receivedAtNanos - sessionStartedAtNanos) / 1_000_000L

    private fun freezeDuration() {
        val elapsed = ((monotonicNanos() - sessionStartedAtNanos).coerceAtLeast(0L) / 1_000_000L).coerceAtMost(maxDurationMs)
        stoppedDurationMs.compareAndSet(-1L, maxOf(elapsed, lastGlobalElapsedMs))
        stoppedWallClockMs.compareAndSet(-1L, wallClockMs())
    }

    private fun finishSegment() {
        runCatching { currentWriter?.finish() }.onFailure { failure ->
            stopWithWarning("A recorded video segment could not be finalized: ${failure.message ?: failure::class.simpleName}.")
        }
        runCatching { currentIndex?.flush() }
        runCatching { currentIndex?.close() }
        currentWriter = null
        currentIndex = null
        currentSegment = null
        lastSegmentPtsUs = -1L
    }

    private fun stopWithWarning(message: String) {
        if (warning == null) warning = message
        accepting.set(false)
        stopRequested.set(true)
        freezeDuration()
    }

    /** Close is called on UI/discard paths; signal and defer file deletion without waiting for writer/decoder work. */
    override fun close() {
        // Stored evidence is the stored recording's: discarding a reopened recording must leave every file where it is.
        if (stored != null) return
        stop()
        deleteRequested.set(true)
        if (finished.get()) scheduleCleanup()
    }

    private fun scheduleCleanup() {
        if (!cleanupStarted.compareAndSet(false, true)) return
        Thread({
            runCatching { worker.join() }
            synchronized(storyboardLock) { storageDirectory.deleteRecursively() }
        }, "recorded-video-cleanup").apply { isDaemon = true; start() }
    }

    /**
     * What a saved copy of this finished timeline needs: the segment files and their packet index to copy, and the figures
     * [StoredVideoTimeline] restores. Null while the timeline is running, when it has no usable segment, or when it is itself a stored one.
     */
    internal fun exportForStorage(): VideoStorageExport? {
        if (stored != null || !finished.get()) return null
        val files = segments.map { it.file }.filter { it.isFile && it.length() > 0L }
        if (files.isEmpty()) return null
        return VideoStorageExport(
            segmentFiles = files,
            indexFile = indexFile.takeIf { it.isFile },
            sessionStartedAtMs = sessionStartedAtMs,
            stoppedDurationMs = summary().durationMs,
            stoppedWallClockMs = stoppedWallClockMs.get(),
            gapCount = gapCounter.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            capReached = capped.get(),
            warning = warning,
            packetCount = writtenPackets.get(),
        )
    }

    internal companion object {
        /** The packet index file next to the segments, in a live timeline's temporary folder and in stored evidence alike. */
        const val INDEX_FILE_NAME = "timeline.jsonl"

        /** Opens a finished timeline from stored files, read-only; null when no segment of [stored] is usable. */
        fun openStored(stored: StoredVideoTimeline): RecordedVideoTimeline? {
            val usable = stored.segments.filter { File(stored.directory, it.fileName).let { file -> file.isFile && file.length() > 0L } }
            if (usable.isEmpty()) return null
            return RecordedVideoTimeline(
                MAX_DURATION_MS, MAX_VIDEO_BYTES, MAX_QUEUE_BYTES, System::currentTimeMillis, System::nanoTime, stored.copy(segments = usable),
            )
        }

        private const val NANOS_PER_MILLI = 1_000_000L
        private const val MICROS_PER_MILLI = 1_000L
        private const val MAX_DURATION_MS = 10 * 60 * 1_000L
        private const val MAX_VIDEO_BYTES = 128L * 1024 * 1024
        private const val MAX_QUEUE_BYTES = 8L * 1024 * 1024
        private const val MAX_QUEUE_PACKETS = 180
        private const val MAX_GAP_NANOS = 1_500_000_000L
        private const val MAX_SIDE_WINDOW_MS = 5_000L
        private const val MIN_SIDE_WINDOW_MS = 50L
        private const val BEFORE_SAMPLE_OFFSET_MS = 450L
        private const val EARLY_SAMPLE_MS = 180L
        private const val MIDDLE_SAMPLE_MS = 900L
        private const val LATE_SAMPLE_MS = 2_000L
        private const val SETTLED_SAMPLE_MS = 4_000L
        private const val MAX_STORYBOARD_RANGE_MS = 30_000L
        private const val RANGE_FRAME_COUNT = 6
        private const val MAX_STORYBOARD_FRAMES = 6
        private const val MAX_DECODED_FRAMES_PER_REQUEST = 240
        private const val MAX_WRITTEN_PACKETS = 40_000L
        private const val SEGMENT_EDGE_TOLERANCE_MS = 120L
        private const val DRAIN_TIMEOUT_MS = 10_000L
    }
}

private fun ffmpegCodecId(scrcpyCodecId: Int): Int = when (scrcpyCodecId) {
    ScrcpyCodecIds.H264 -> AV_CODEC_ID_H264
    ScrcpyCodecIds.H265 -> AV_CODEC_ID_HEVC
    ScrcpyCodecIds.AV1 -> AV_CODEC_ID_AV1
    else -> error("Unsupported scrcpy video codec id 0x${scrcpyCodecId.toUInt().toString(16)}")
}

private fun releaseGrabber(grabber: FFmpegFrameGrabber) {
    runCatching { grabber.stop() }
    runCatching { grabber.release() }
}
