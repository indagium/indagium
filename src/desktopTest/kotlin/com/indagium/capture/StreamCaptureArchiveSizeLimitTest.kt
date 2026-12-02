package com.indagium.capture

import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.utils.logFormatProfileJson
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L
private const val EXPORTED_AT_MS = 1_700_000_100_000L

/** A stream save never publishes an archive the reader would refuse to open (the log, or another asset, over its size limit). */
class StreamCaptureArchiveSizeLimitTest {
    @get:Rule val files = TemporaryFolder()

    private val csvProfile = LogFormatProfile(
        id = "limit-csv", name = "Limit CSV", engine = LogFormatEngine.CSV, hasHeader = true,
        fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
    )

    // Header "time,message\n" is 13 bytes; each record "N,xxxxxxxx\n" is 11 bytes.
    private val text = "time,message\n1,aaaaaaaa\n2,bbbbbbbb\n3,cccccccc\n"
    private val headerBytes = 13L
    private val recordBytes = 11L

    @Test
    fun aWholeSaveOfARecordingOverTheLogLimitIsRefusedAndLeavesNothingBehind() {
        val (recording, index, manifest) = fixture()
        val destination = File(recording.parentFile, "out/whole.zip")
        val exporter = StreamCaptureArchiveExporter(logLimitBytes = recording.length() - 1) { EXPORTED_AT_MS }

        val failure = assertFailsWith<IOException> { exporter.export(request(recording, manifest, index, destination)) }

        assertTrue("shorter range" in failure.message.orEmpty(), failure.message)
        assertNothingLeft(destination)
    }

    @Test
    fun aCutWhoseLogIsOverTheLimitIsRefusedAndOneThatFitsIsSaved() {
        val (recording, index, manifest) = fixture()
        val cutBytes = headerBytes + 2 * recordBytes
        val refused = File(recording.parentFile, "out/refused.zip")
        val saved = File(recording.parentFile, "out/saved.zip")

        assertFailsWith<IOException> {
            StreamCaptureArchiveExporter(logLimitBytes = cutBytes - 1) { EXPORTED_AT_MS }
                .export(request(recording, manifest, index, refused, records = 0..1))
        }
        assertNothingLeft(refused)

        // The same cut at exactly the limit still saves, and the whole recording (longer than the cut) is not what is measured.
        StreamCaptureArchiveExporter(logLimitBytes = cutBytes) { EXPORTED_AT_MS }
            .export(request(recording, manifest, index, saved, records = 0..1, range = CaptureRange.EXPLICIT))
        CaptureArchiveReader.open(saved, File(recording.parentFile, "cache")).use { imported ->
            assertEquals("time,message\n1,aaaaaaaa\n2,bbbbbbbb\n", imported.logFile.readText())
        }
    }

    @Test
    fun aStagedAssetOverTheReadersLimitForItIsRefusedBeforeAnythingIsPublished() {
        val (recording, index, manifest) = fixture()
        val destination = File(recording.parentFile, "out/profile.zip")
        val exporter = StreamCaptureArchiveExporter(
            assetLimitOf = { descriptor, asset -> if (asset == descriptor.logProfile) 1L else assetLimit(descriptor, asset) },
        ) { EXPORTED_AT_MS }

        assertFailsWith<IOException> { exporter.export(request(recording, manifest, index, destination, records = 0..2)) }

        assertNothingLeft(destination)
    }

    @Test
    fun aSaveWithinEveryLimitStillPublishes() {
        val (recording, index, manifest) = fixture()
        val destination = File(recording.parentFile, "out/ok.zip")

        StreamCaptureArchiveExporter { EXPORTED_AT_MS }.export(request(recording, manifest, index, destination))

        assertTrue(destination.isFile)
    }

    private fun assertNothingLeft(destination: File) {
        assertTrue(!destination.exists(), "no archive is published")
        assertEquals(emptyList(), destination.parentFile.list().orEmpty().toList(), "no staging folder is left")
    }

    private fun fixture(): Triple<File, StreamRecordIndex, StreamCaptureManifest> {
        val root = files.newFolder()
        val recording = File(root, "script-capture.csv").apply { writeText(text) }
        File(root, "out").mkdirs()
        val index = TextRecordScanner.scan(recording, null, BASE_EPOCH_MS, headerLines = 1, includeUnterminatedLastLine = true)
        val manifest = StreamCaptureManifest(
            kind = StreamCaptureKind.SCRIPT, title = "Limit test", endpoint = null, profileJson = logFormatProfileJson(csvProfile),
            recordingFileName = recording.name, startedEpochMs = BASE_EPOCH_MS, endedEpochMs = BASE_EPOCH_MS + 10_000L, state = StreamCaptureState.STOPPED,
        )
        return Triple(recording, index, manifest)
    }

    private fun request(
        recording: File,
        manifest: StreamCaptureManifest,
        index: StreamRecordIndex,
        destination: File,
        records: IntRange? = null,
        range: CaptureRange = CaptureRange.ALL,
    ) = StreamArchiveRequest(recording, manifest, csvProfile, index, destination, range = range, records = records)
}
