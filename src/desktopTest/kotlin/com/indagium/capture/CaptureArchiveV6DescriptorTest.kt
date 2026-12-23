package com.indagium.capture

import com.indagium.CaptureArchiveFixtures
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFormatEngine
import com.indagium.streamDltBytes
import com.indagium.streamLineTimingBytes
import com.indagium.writeStreamArchiveFolder
import java.io.File
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L
private const val VIDEO_START_MS = BASE_EPOCH_MS + 500L
private const val LAST_OFFSET_MS = 3_000L
private const val VIDEO_BYTES = 64

private val STREAM_ONLY_KEYS = listOf(
    "\"kind\"", "\"logProfile\"", "\"lineTiming\"", "\"source\"", "\"videoStartEpochMs\"",
    "\"recordCount\"", "\"logStartEpochMs\"", "\"logEndEpochMs\"",
)

/** The v6 descriptor: the stream fields, their validation, and that a Logcat descriptor is untouched. */
class CaptureArchiveV6DescriptorTest {
    private val dltProfile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }

    @Test
    fun aStreamDescriptorRoundTripsThroughItsJson() = withRoot { root ->
        val text = streamDescriptorText(root, withVideo = true)

        val parsed = parseDescriptor(text)

        assertEquals(CAPTURE_STREAM_ARCHIVE_VERSION, parsed.formatVersion)
        assertEquals(CaptureArchiveKind.STREAM, parsed.kind)
        assertEquals("profile.json", parsed.logProfile?.path)
        assertEquals("timing/lines.bin", parsed.lineTiming?.path)
        assertEquals(CaptureArchiveStreamSource(StreamCaptureKind.DLT_TCP, "DLT — lab", "127.0.0.1:3490"), parsed.streamSource)
        assertEquals(VIDEO_START_MS, parsed.videoStartEpochMs)
        assertEquals(2, parsed.recordCount)
        assertEquals(BASE_EPOCH_MS, parsed.logStartEpochMs)
        assertEquals(BASE_EPOCH_MS + LAST_OFFSET_MS, parsed.logEndEpochMs)
        assertEquals("127.0.0.1:3490", parsed.device.serial)
        assertEquals(setOf("logs/capture.dlt", "profile.json", "timing/lines.bin", "video/screen.mkv"), parsed.assets().map { it.path }.toSet())
        assertEquals(text, parsed.toJson(), "writing the parsed descriptor again reproduces the file")
    }

    @Test
    fun aScriptSourceHasNoEndpointAndCarriesNoScriptDetails() = withRoot { root ->
        val text = streamDescriptorText(root, source = CaptureArchiveStreamSource(StreamCaptureKind.SCRIPT, "Bench logs"))

        val parsed = parseDescriptor(text)

        assertEquals(CaptureArchiveStreamSource(StreamCaptureKind.SCRIPT, "Bench logs", null), parsed.streamSource)
        assertTrue("\"type\":\"script\"" in text)
        assertFalse("endpoint" in text)
    }

    @Test
    fun aLogcatV5DescriptorJsonCarriesNoneOfTheStreamKeys() = withRoot { root ->
        val archive = CaptureArchiveFixtures.exportWithVideo(root)

        val text = CaptureArchiveReader.readDescriptorText(archive)

        assertTrue("\"version\":5" in text, "a Logcat export still writes version 5: $text")
        STREAM_ONLY_KEYS.forEach { key -> assertFalse(key in text, "$key must not appear in a Logcat descriptor") }
        val parsed = parseDescriptor(text)
        assertEquals(CaptureArchiveKind.LOGCAT, parsed.kind)
        assertNull(parsed.logProfile)
        assertEquals(text, parsed.toJson())
    }

    @Test
    fun theReaderMaximumIsSixWhileLogcatWritersStayOnFive() {
        assertEquals(6, CAPTURE_ARCHIVE_VERSION)
        assertEquals(5, CAPTURE_LOGCAT_ARCHIVE_VERSION)
        assertEquals(6, CAPTURE_STREAM_ARCHIVE_VERSION)
    }

    @Test
    fun aStreamDescriptorWithoutItsProfileOrSourceIsRejected() = withRoot { root ->
        assertRejected(root, "missing its log profile") { it.copy(logProfile = null) }
        assertRejected(root, "missing its source") { it.copy(streamSource = null) }
    }

    @Test
    fun onlyADltSourceMayHaveAnEndpoint() = withRoot { root ->
        assertRejected(root, "Only a DLT capture has an endpoint") {
            it.copy(streamSource = CaptureArchiveStreamSource(StreamCaptureKind.SCRIPT, "Bench", "10.0.0.1:1"))
        }
    }

    @Test
    fun aStreamDescriptorCannotCarryLogcatTimingAssets() = withRoot { root ->
        val asset = CaptureArchiveAsset("mapping/blocks.jsonl", -1L, "0".repeat(SHA_LENGTH))
        assertRejected(root, "Logcat timing assets") { it.copy(blocks = asset) }
        assertRejected(root, "Logcat timing assets") { it.copy(sparseSync = asset.copy(path = "timeline/sync.json")) }
        // No writer can produce one, so it is put into the JSON itself.
        val anchored = streamDescriptorText(root, withVideo = true).replace(""""sync":null""", """"sync":{"row":1,"videoMs":0}""")
        val failure = assertFailsWith<CaptureArchiveException> { parseDescriptor(anchored) }
        assertTrue("sync anchor" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aStreamDescriptorMayCarryMarkersWithTheirNotes() = withRoot { root ->
        val notes = CaptureArchiveAsset("notes.ann", -1L, "0".repeat(SHA_LENGTH))
        val text = streamDescriptorText(root) { it.copy(notes = notes, markers = listOf(CaptureArchiveMarker("n1", 1, 2))) }

        val parsed = parseDescriptor(text)

        assertEquals(listOf(CaptureArchiveMarker("n1", 1, 2)), parsed.markers)
        assertEquals(text, parsed.toJson(), "writing the parsed descriptor again reproduces the file")
    }

    @Test
    fun markersWithoutANotesAssetAreStillRejected() = withRoot { root ->
        assertRejected(root, "markers but no notes asset") { it.copy(markers = listOf(CaptureArchiveMarker("n1", 1, 1))) }
    }

    @Test
    fun aMarkerNeedsAValidOrdinalRange() = withRoot { root ->
        val notes = CaptureArchiveAsset("notes.ann", -1L, "0".repeat(SHA_LENGTH))
        assertRejected(root, "invalid ordinal range") { it.copy(notes = notes, markers = listOf(CaptureArchiveMarker("n1", 3, 2))) }
    }

    @Test
    fun aVideoStartNeedsAVideo() = withRoot { root ->
        assertRejected(root, "video start but no video") { it.copy(videoStartEpochMs = VIDEO_START_MS) }
    }

    @Test
    fun theRecordCountAndCoverageMustBeSane() = withRoot { root ->
        assertRejected(root, "record count") { it.copy(recordCount = -1) }
        assertRejected(root, "coverage") { it.copy(logStartEpochMs = BASE_EPOCH_MS + 1, logEndEpochMs = BASE_EPOCH_MS) }
    }

    @Test
    fun aVersionSevenDescriptorIsUnsupported() = withRoot { root ->
        val text = streamDescriptorText(root).replace("\"version\":6", "\"version\":7")

        val failure = assertFailsWith<CaptureArchiveException> { parseDescriptor(text) }

        assertEquals("Unsupported capture archive version: 7", failure.message)
    }

    @Test
    fun theKindAndTheVersionMustAgree() = withRoot { root ->
        val text = streamDescriptorText(root)

        val logcatInV6 = assertFailsWith<CaptureArchiveException> {
            parseDescriptor(text.replace("\"kind\":\"stream\"", "\"kind\":\"logcat\""))
        }
        val streamInV5 = assertFailsWith<CaptureArchiveException> { parseDescriptor(text.replace("\"version\":6", "\"version\":5")) }
        val unknownKind = assertFailsWith<CaptureArchiveException> {
            parseDescriptor(text.replace("\"kind\":\"stream\"", "\"kind\":\"other\""))
        }

        assertTrue("must be a stream archive" in logcatInV6.message.orEmpty(), logcatInV6.message)
        assertTrue(streamInV5.message.orEmpty().isNotEmpty())
        assertTrue("Unsupported capture archive kind" in unknownKind.message.orEmpty(), unknownKind.message)
    }

    private fun assertRejected(
        root: File,
        expected: String,
        withVideo: Boolean = false,
        change: (CaptureArchiveDescriptor) -> CaptureArchiveDescriptor,
    ) {
        val text = streamDescriptorText(root, withVideo = withVideo, transform = change)
        val failure = assertFailsWith<CaptureArchiveException> { parseDescriptor(text) }
        assertTrue(expected in failure.message.orEmpty(), "expected '$expected' in '${failure.message}'")
    }

    private fun streamDescriptorText(
        root: File,
        withVideo: Boolean = false,
        source: CaptureArchiveStreamSource = CaptureArchiveStreamSource(StreamCaptureKind.DLT_TCP, "DLT — lab", "127.0.0.1:3490"),
        transform: (CaptureArchiveDescriptor) -> CaptureArchiveDescriptor = { it },
    ): String {
        val folder = File(root, "archive-${System.nanoTime()}")
        writeStreamArchiveFolder(
            folder = folder,
            logName = "capture.dlt",
            log = streamDltBytes(Instant.ofEpochMilli(BASE_EPOCH_MS), 0L to "one", LAST_OFFSET_MS to "two"),
            profile = dltProfile,
            source = source,
            lineTiming = streamLineTimingBytes(1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + LAST_OFFSET_MS),
            video = ByteArray(VIDEO_BYTES).takeIf { withVideo },
            videoStartEpochMs = VIDEO_START_MS.takeIf { withVideo },
            logStartEpochMs = BASE_EPOCH_MS,
            logEndEpochMs = BASE_EPOCH_MS + LAST_OFFSET_MS,
            recordCount = 2,
            transform = transform,
        )
        return File(folder, CAPTURE_DESCRIPTOR_NAME).readText()
    }

    private fun withRoot(block: (File) -> Unit) {
        val root = createTempDirectory("capture-v6-descriptor").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private companion object {
        const val SHA_LENGTH = 64
    }
}
