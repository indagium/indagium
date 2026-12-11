package com.indagium.video

import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder_by_name
import org.bytedeco.ffmpeg.global.avformat.avformat_close_input
import org.bytedeco.ffmpeg.global.avformat.avformat_open_input
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR24
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV422P10LE
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import org.bytedeco.javacpp.PointerPointer
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ShortBuffer
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The decoder guard (FfmpegDecoderGuard.kt) lets FFmpeg open only the allowed decoders, demuxers and protocols on every file
 * and stream Indagium opens, and never MagicYUV, TDSC or CineForm HD, which have known memory-safety flaws. The files here are
 * synthetic: they are encoded by the test itself with FFmpeg's own encoders, so they are valid streams, not exploits.
 */
class FfmpegDecoderGuardTest {
    @Test
    fun theAllowListHasOnlyTheCommonDecoders() {
        awaitFfmpegNatives()
        val allowed = allowedFfmpegDecoders().split(',').toSet()
        assertTrue(ALLOWED_FFMPEG_DECODERS.containsAll(allowed), "only listed decoders: ${allowed - ALLOWED_FFMPEG_DECODERS}")
        BLOCKED_FFMPEG_DECODERS.forEach { assertFalse(it in allowed, "$it must not be allowed") }
        listOf("adpcm_adx", "mace6", "rasc", "rscc", "tiff", "dvbsub", "ffv1", "ac3").forEach {
            assertFalse(it in allowed, "$it must not be allowed")
        }
        listOf("h264", "hevc", "mpeg4", "mjpeg", "vp9", "aac", "opus", "mp3float", "pcm_s16le").forEach {
            assertTrue(it in allowed, "$it must stay allowed")
        }
    }

    @Test
    fun aGuardedGrabberRefusesAVideoDecoderOutsideTheAllowList() {
        awaitFfmpegNatives()
        val file = encode("ffv1", "matroska", AV_PIX_FMT_YUV420P)
        FFmpegFrameGrabber(file).use { grabber ->
            grabber.start()
            assertNotNull(grabber.grabImage(), "FFV1 decodes without the guard")
        }
        assertFails("a guarded grabber must not open FFV1") { guardedFrameGrabber(file).use { it.startWithSilentFallback() } }
    }

    @Test
    fun aVideoWhoseSoundNeedsAnUnlistedDecoderPlaysSilently() {
        awaitFfmpegNatives()
        // AC-3 sound: FFmpeg has its encoder and decoder, but the decoder is not on the allow list.
        val file = encode("mpeg4", "matroska", AV_PIX_FMT_YUV420P, audioCodec = "ac3")
        FFmpegFrameGrabber(file).use { grabber ->
            grabber.start()
            assertTrue(grabber.hasAudio(), "the sample has sound")
        }
        assertFails("a plain start fails on the refused sound decoder") { guardedFrameGrabber(file).use { it.start() } }
        guardedFrameGrabber(file).use { grabber ->
            grabber.startWithSilentFallback()
            assertFalse(grabber.hasAudio(), "the sound is left out")
            assertEquals(WIDTH, assertNotNull(grabber.grabImage()).imageWidth)
        }
    }

    @Test
    fun aGuardedGrabberRefusesABlockedCodecThatAnUnguardedOneDecodes() {
        awaitFfmpegNatives()
        val encoded = blockedCodecSamples()
        if (encoded.isEmpty()) fail("the bundled FFmpeg has no encoder for any blocked decoder; the guard is untested")
        for ((codec, file) in encoded) {
            // The decoder is in the bundled library: without the guard the file decodes.
            FFmpegFrameGrabber(file).use { grabber ->
                grabber.start()
                assertNotNull(grabber.grabImage(), "$codec decodes without the guard")
            }
            assertFails("$codec must not be opened by a guarded grabber") {
                guardedFrameGrabber(file).use { grabber ->
                    grabber.start()
                    grabber.grabImage()
                }
            }
        }
    }

    @Test
    fun aGuardedGrabberStillPlaysAnOrdinaryVideo() {
        awaitFfmpegNatives()
        val file = encode("mpeg4", "mp4", AV_PIX_FMT_YUV420P)
        guardedFrameGrabber(file).use { grabber ->
            grabber.start()
            val image = assertNotNull(grabber.grabImage())
            assertEquals(WIDTH, image.imageWidth)
        }
    }

    @Test
    fun aRenamedMp4IsSeekableThroughBothGuardedReaders() {
        awaitFfmpegNatives()
        val movie = encode("mpeg4", "mp4", AV_PIX_FMT_YUV420P)
        val renamed = Files.createTempFile("indagium-mov-", ".video").toFile().apply { deleteOnExit() }
        movie.copyTo(renamed, overwrite = true)
        guardedFrameGrabber(renamed).use { grabber ->
            grabber.start()
            grabber.seekToTimestampUs(0)
            assertEquals(WIDTH, assertNotNull(grabber.grabImage()).imageWidth)
        }
        withGuardedFormatInput(renamed) { context ->
            assertTrue(hasDecoderGuard(context))
            assertTrue(context.iformat().name().string.startsWith("mov,"))
        }
    }

    @Test
    fun bothReadersAcceptIncidentalMarkersInPadding() {
        awaitFfmpegNatives()
        val movie = encode("mpeg4", "mp4", AV_PIX_FMT_YUV420P)
        val fixture = Files.createTempFile("indagium-guard-check-", ".mp4").toFile().apply { deleteOnExit() }
        movie.copyTo(fixture, overwrite = true)
        val words = "pssh and dcomzlib are incidental".repeat(200).toByteArray()
        fixture.appendBytes(movBox("free", words))
        guardedFrameGrabber(fixture).use { grabber ->
            grabber.start()
            assertEquals(WIDTH, assertNotNull(grabber.grabImage()).imageWidth)
        }
        withGuardedFormatInput(fixture) { assertTrue(hasDecoderGuard(it)) }
    }

    @Test
    fun mediaPayloadBytesAreOpaqueAcrossReadsAndSeeks() {
        val file = Files.createTempFile("indagium-mov-markers-", ".mp4").toFile().apply { deleteOnExit() }
        val words = "pssh and dcomzlib".repeat(200)
        file.writeBytes(movBox("mdat", words.toByteArray()))
        GuardedMovInput(file).use { input ->
            repeat(3) {
                input.seek(8L)
                assertEquals(words, input.readBytes().decodeToString())
            }
        }
    }

    @Test
    fun aProtectionBoxInNestedMetadataIsRefusedBeforeDemuxing() {
        val file = Files.createTempFile("indagium-mov-protection-", ".mp4").toFile().apply { deleteOnExit() }
        file.writeBytes(movBox("moov", movBox("trak", movBox("pssh", byteArrayOf()))))
        GuardedMovInput(file).use { input ->
            assertContains(assertFailsWith<IOException> { input.validate() }.message.orEmpty(), "protection metadata")
        }
    }

    @Test
    fun recognizedCodecConfigurationBoxesKeepTheirOpaquePayload() {
        val file = Files.createTempFile("indagium-mov-configuration-", ".mp4").toFile().apply { deleteOnExit() }
        val bytes = "pssh and dcomzlib are incidental".repeat(200).toByteArray()
        val entry = movBox("avc1", ByteArray(78) + movBox("avcC", bytes))
        val entries = ByteBuffer.allocate(8).putInt(0).putInt(1).array()
        file.writeBytes(movBox("moov", movBox("stsd", entries + entry)))
        GuardedMovInput(file).use { input -> input.validate() }
    }

    @Test
    fun onlyACompressedQuickTimeHeaderTriggersTheCompressionCheck() {
        val file = Files.createTempFile("indagium-mov-compression-", ".mov").toFile().apply { deleteOnExit() }
        val padding = "padding contains cmov and dcomzlib"
        file.writeBytes(movBox("free", padding.toByteArray()))
        GuardedMovInput(file).use { input ->
            input.seek(8L)
            assertEquals(padding, input.readBytes().decodeToString())
        }
        for (extendedSize in listOf(false, true)) {
            val header = ByteBuffer.allocate(if (extendedSize) 28 else 20)
            header.putInt(if (extendedSize) 1 else 20).put("cmov".toByteArray())
            if (extendedSize) header.putLong(28L)
            header.putInt(12).put("dcomzlib".toByteArray())
            file.writeBytes(header.array())
            GuardedMovInput(file).use { input ->
                assertFailsWith<IOException> { input.validate() }
            }
        }
    }

    @Test
    fun failedMovOpensReleaseTheirJavaCvRegistration() {
        awaitFfmpegNatives()
        val file = Files.createTempFile("indagium-unreadable-mov-", ".mov").toFile().apply { deleteOnExit() }
        file.writeBytes(movBox("ftyp", "isom\u0000\u0000\u0000\u0000isom".toByteArray()))
        val registry = FFmpegFrameGrabber::class.java.getDeclaredField("inputStreams").apply { isAccessible = true }.get(null) as Map<*, *>
        val before = synchronized(registry) { registry.values.filterIsInstance<GuardedMovInput>().toSet() }
        repeat(3) { assertFails { guardedFrameGrabber(file).use { it.start() } } }
        val after = synchronized(registry) { registry.values.filterIsInstance<GuardedMovInput>().toSet() }
        assertEquals(before, after)
    }

    @Test
    fun aFragmentedRecordingIsNeverRefusedForItsLength() {
        val fragment = movFragment()
        val indexed = movBox("sidx", segmentIndex(0, fragment.size)) + fragment
        for (part in listOf(fragment, indexed)) {
            val file = movFile(movBox("ftyp", ByteArray(8)), part, count = 45_000)
            GuardedMovInput(file).use { input -> input.validate() }
        }
    }

    @Test
    fun boxesThatAreNoCompleteFragmentStillShareOneLimit() {
        val noTrack = movBox("moof", movBox("mfhd", ByteArray(8)))
        val noSequence = movBox("moof", movBox("traf", movBox("tfhd", ByteArray(8))))
        val emptyHeaders = movBox("moof", movBox("mfhd", ByteArray(0)) + movBox("traf", movBox("tfhd", ByteArray(0))))
        // Each fragment pays for a few boxes around it, not for a file full of them.
        val padded = movFragment() + (1..40).map { movBox("free", ByteArray(0)) }.reduce(ByteArray::plus)
        for (part in listOf(movBox("free", ByteArray(0)), movBox("moof", ByteArray(0)), noTrack, noSequence, emptyHeaders, padded)) {
            val file = movFile(ByteArray(0), part, count = 250_001)
            GuardedMovInput(file).use { input -> assertFailsWith<IOException> { input.validate() } }
        }
    }

    @Test
    fun aSegmentIndexMustPointAtTheStartOfATopLevelBox() {
        val fragment = movFragment()
        val media = fragment + fragment

        fun accepted(first: Int, vararg lengths: Int): Boolean {
            val file = movFile(movBox("sidx", segmentIndex(first, *lengths)), media, count = 1)
            return GuardedMovInput(file).use { input -> runCatching { input.validate() }.isSuccess }
        }

        assertTrue(accepted(0, fragment.size, fragment.size))
        assertTrue(accepted(fragment.size, fragment.size))
        assertFalse(accepted(4, fragment.size), "inside a box")
        assertFalse(accepted(0, fragment.size - 4, fragment.size), "the second one is inside a box")
        assertFalse(accepted(media.size, 1), "past the last box")
    }

    private fun movFragment(): ByteArray = movBox(
        "moof",
        movBox("mfhd", ByteArray(8)) + movBox("traf", movBox("tfhd", ByteArray(8)) + movBox("tfdt", ByteArray(8)) + movBox("trun", ByteArray(16))),
    ) + movBox("mdat", ByteArray(16))

    /** A version 0 index whose first target starts [first] bytes after it, one entry for each of [lengths]. */
    private fun segmentIndex(first: Int, vararg lengths: Int): ByteArray = ByteBuffer.allocate(24 + 12 * lengths.size).apply {
        putInt(0).putInt(1).putInt(1).putInt(0).putInt(first).putShort(0).putShort(lengths.size.toShort())
        lengths.forEach { putInt(it).putInt(1).putInt(0) }
    }.array()

    private fun movFile(head: ByteArray, part: ByteArray, count: Int): File =
        Files.createTempFile("indagium-mov-boxes-", ".mp4").toFile().apply {
            deleteOnExit()
            outputStream().buffered().use { out ->
                out.write(head)
                repeat(count) { out.write(part) }
            }
        }

    private fun movBox(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray()).put(payload).array()

    @Test
    fun theUnseekableCaptureReaderDoesNotEnableTheMovDemuxer() {
        awaitFfmpegNatives()
        val movie = encode("mpeg4", "mp4", AV_PIX_FMT_YUV420P)
        assertFails { movie.inputStream().use { input -> guardedFrameGrabber(input, 0).use { it.start() } } }
    }

    @Test
    fun aGuardedGrabberPlaysEveryContainerIndagiumOpens() {
        awaitFfmpegNatives()
        for (container in listOf("mp4", "mov", "matroska", "avi")) {
            val file = encode("mpeg4", container, AV_PIX_FMT_YUV420P)
            guardedFrameGrabber(file).use { grabber ->
                grabber.start()
                assertNotNull(grabber.grabImage(), "$container plays through the guard")
            }
        }
    }

    @Test
    fun aGuardedOpenRefusesADemuxerOutsideTheAllowList() {
        awaitFfmpegNatives()
        // A VobSub subtitle index (with its .sub beside it) named like a video: FFmpeg picks the demuxer from the content.
        val dir = Files.createTempDirectory("indagium-format-guard-").toFile().apply { deleteOnExit() }
        val index = File(dir, "clip.mp4").apply {
            writeText("# VobSub index file, v7 (do not modify this line!)\nsize: 720x480\nid: en, index: 0\ntimestamp: 00:00:01:000, filepos: 000000000\n")
            deleteOnExit()
        }
        File(dir, "clip.sub").apply { writeBytes(ByteArray(2048)); deleteOnExit() }
        assertEquals("vobsub", unguardedFormatName(index), "without the guard FFmpeg opens it with the VobSub demuxer")
        assertGuardedOpenFails(index)
        // A raw MPEG-4 elementary stream: a format FFmpeg reads but no recording or video Indagium plays uses.
        val raw = encode("mpeg4", "m4v", AV_PIX_FMT_YUV420P)
        assertEquals("m4v", unguardedFormatName(raw))
        assertGuardedOpenFails(raw)
    }

    @Test
    fun aGuardedOpenRefusesEveryProtocolButFile() {
        awaitFfmpegNatives()
        // FFmpeg's data: protocol reads the bytes from the URL itself, so the open needs no network to show the difference.
        val url = "data:video/mp4;base64," + Base64.getEncoder().encodeToString(encode("mpeg4", "mp4", AV_PIX_FMT_YUV420P).readBytes())
        FFmpegFrameGrabber(url).use { grabber ->
            grabber.start()
            assertNotNull(grabber.grabImage(), "the data: URL plays without the guard")
        }
        assertFails("a guarded grabber must not open a data: URL") { guardedFrameGrabber(url).use { it.start() } }
    }

    @Test
    fun theMirrorFormatsOpenOnlyWhereTheyAreAsked() {
        awaitFfmpegNatives()
        val raw = encode("mpeg4", "m4v", AV_PIX_FMT_YUV420P)
        assertFails("a container grabber must not read a raw stream") {
            raw.inputStream().use { input -> guardedFrameGrabber(input, 0).use { it.start(false) } }
        }
        raw.inputStream().use { input ->
            guardedFrameGrabber(input, 0, setOf("m4v")).use { grabber ->
                grabber.start(false)
                assertNotNull(grabber.grabImage(), "a grabber reads a raw stream its formats allow")
            }
        }
    }

    @Test
    fun aGuardedLibavformatOpenCarriesTheGuardOnTheContext() {
        awaitFfmpegNatives()
        val file = encode("mpeg4", "avi", AV_PIX_FMT_YUV420P)
        withGuardedFormatInput(file) { input -> assertTrue(hasDecoderGuard(input)) }
    }

    @Test
    fun productionOpensFfmpegInputsOnlyThroughTheGuard() {
        val root = File("src/desktopMain/kotlin")
        assertTrue(root.isDirectory, "run from the project directory: ${root.absolutePath}")
        val problems = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != GUARD_FILE }
            .flatMap { file ->
                file.readLines().withIndex()
                    .filter { (_, line) -> !line.trimStart().startsWith("*") && !line.trimStart().startsWith("//") }
                    .filter { (_, line) -> UNGUARDED_OPEN.containsMatchIn(line.replace(Regex("`[^`]*`"), "")) }
                    .map { (index, line) -> "${file.relativeTo(root).invariantSeparatorsPath}:${index + 1}: ${line.trim()}" }
            }
            .toList()
        if (problems.isNotEmpty()) {
            fail("Open FFmpeg inputs with guardedFrameGrabber / withGuardedFormatInput (FfmpegDecoderGuard.kt):\n" + problems.joinToString("\n"))
        }
    }

    /** The demuxer plain `avformat_open_input` (no guard) picks for [file]. */
    private fun unguardedFormatName(file: File): String {
        val context = PointerPointer<Pointer>(1L)
        context.put(0L, null as Pointer?)
        try {
            BytePointer(file.absolutePath).use { name -> assertEquals(0, avformat_open_input(context, name, null, null)) }
            return AVFormatContext(context.get()).iformat().name().string
        } finally {
            avformat_close_input(context)
            context.close()
        }
    }

    private fun assertGuardedOpenFails(file: File) {
        assertFails("a guarded grabber must not open ${file.name}") { guardedFrameGrabber(file).use { it.start() } }
        assertFails { withGuardedFormatInput(file) {} }
    }

    /** One small AVI per blocked decoder whose FFmpeg encoder the bundled library has. */
    private fun blockedCodecSamples(): Map<String, File> = buildMap {
        if (hasEncoder("magicyuv")) put("magicyuv", encode("magicyuv", "avi", AV_PIX_FMT_YUV420P))
        if (hasEncoder("cfhd")) put("cfhd", encode("cfhd", "avi", AV_PIX_FMT_YUV422P10LE))
    }

    private fun hasEncoder(name: String): Boolean = avcodec_find_encoder_by_name(name)?.isNull == false

    private fun encode(codecName: String, container: String, pixelFormat: Int, audioCodec: String? = null): File {
        val file = Files.createTempFile("indagium-decoder-guard-$codecName-", ".$container").toFile().apply { deleteOnExit() }
        val recorder = FFmpegFrameRecorder(file, WIDTH, HEIGHT, if (audioCodec == null) 0 else 1).apply {
            format = container
            frameRate = 1.0
            videoCodecName = codecName
            this.pixelFormat = pixelFormat
            if (audioCodec != null) {
                audioCodecName = audioCodec
                sampleRate = SAMPLE_RATE
            }
        }
        try {
            recorder.start()
            if (audioCodec != null) recorder.recordSamples(ShortBuffer.wrap(ShortArray(SAMPLE_RATE)))
            val pixels = ByteBuffer.allocate(WIDTH * HEIGHT * 3)
            repeat(WIDTH * HEIGHT) { pixel ->
                pixels.put((pixel % WIDTH * 4).toByte())
                pixels.put((pixel / WIDTH * 4).toByte())
                pixels.put(0x40.toByte())
            }
            pixels.flip()
            recorder.recordImage(WIDTH, HEIGHT, 8, 3, WIDTH * 3, AV_PIX_FMT_BGR24, pixels)
            recorder.stop()
        } finally {
            runCatching { recorder.release() }
        }
        assertTrue(file.length() > 0, "$codecName sample was written")
        return file
    }

    private companion object {
        const val WIDTH = 64
        const val HEIGHT = 48
        const val SAMPLE_RATE = 44_100
        const val GUARD_FILE = "FfmpegDecoderGuard.kt"
        val UNGUARDED_OPEN = Regex("""\bFFmpegFrameGrabber\s*\(|\bFFmpegFrameGrabber\.createDefault\b|\bavformat_open_input\s*\(""")
    }
}
