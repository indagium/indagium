package com.indagium

import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamCaptureManifestCodecTest {
    @get:Rule val files = TemporaryFolder()

    private val required = StreamCaptureManifest(
        kind = StreamCaptureKind.SCRIPT,
        title = "My logs",
        profileJson = """{"id":"plain-text","name":"Plain \"text\""}""",
        recordingFileName = "capture-script-1.log",
        startedEpochMs = 1_700_000_000_000L,
    )

    @Test
    fun aManifestWithEveryFieldRoundTrips() {
        val full = StreamCaptureManifest(
            kind = StreamCaptureKind.DLT_TCP,
            title = "DLT — host",
            endpoint = "127.0.0.1:3490",
            profileJson = """{"id":"dlt","unicode":"é"}""",
            recordingFileName = "capture-dlt-1.dlt",
            startedEpochMs = 1_700_000_000_000L,
            endedEpochMs = 1_700_000_060_000L,
            state = StreamCaptureState.STOPPED,
            lineTimingFileName = "capture-dlt-1.dlt.line-timing",
            videoFileName = "capture-dlt-1.mkv",
            videoStartEpochMs = 1_700_000_001_000L,
            saveCursorEpochMs = 1_700_000_030_000L,
            saveCursorByte = 4_096L,
        )
        val file = File(files.root, "full.capture.json")
        full.write(file)
        assertEquals(full, StreamCaptureManifest.read(file))
    }

    @Test
    fun aManifestWithOnlyTheRequiredFieldsRoundTripsAndOmitsTheOptionalOnes() {
        val file = File(files.root, "required.capture.json")
        required.write(file)
        assertEquals(required, StreamCaptureManifest.read(file))
        val text = file.readText()
        assertTrue(text.contains("\"format\":\"indagium-stream-capture\""))
        assertTrue(text.contains("\"version\":1"))
        val optionals = listOf("endpoint", "endedEpochMs", "lineTimingFileName", "videoFileName", "videoStartEpochMs", "saveCursorEpochMs", "saveCursorByte")
        for (optional in optionals) {
            assertFalse(text.contains("\"$optional\""), optional)
        }
    }

    @Test
    fun aManifestWrittenBeforeTheByteCursorExistedReadsItAsNull() {
        val file = File(files.root, "old.capture.json")
        val full = required.copy(saveCursorEpochMs = 1_700_000_030_000L, saveCursorByte = 77L)
        full.write(file)
        file.writeText(file.readText().replace(",\"saveCursorByte\":77", ""))
        assertEquals(required.copy(saveCursorEpochMs = 1_700_000_030_000L), StreamCaptureManifest.read(file))
    }

    @Test
    fun theManifestSitsBesideItsRecording() {
        val recording = File(files.root, "folder/capture-dlt-7.dlt")
        assertEquals(File(files.root, "folder/capture-dlt-7.dlt.capture.json"), StreamCaptureManifest.fileFor(recording))
    }

    @Test
    fun writingReplacesAnExistingManifest() {
        val file = File(files.root, "replace.capture.json")
        required.write(file)
        val stopped = required.copy(state = StreamCaptureState.STOPPED, endedEpochMs = required.startedEpochMs + 5)
        stopped.write(file)
        assertEquals(stopped, StreamCaptureManifest.read(file))
        assertEquals(listOf("replace.capture.json"), files.root.list().orEmpty().toList())
    }

    @Test
    fun aMissingFileIsNull() {
        assertNull(StreamCaptureManifest.read(File(files.root, "absent.capture.json")))
    }

    @Test
    fun aDirectoryIsNull() {
        assertNull(StreamCaptureManifest.read(files.newFolder("folder.capture.json")))
    }

    @Test
    fun anotherFormatOrVersionIsNull() {
        assertNotNull(StreamCaptureManifest.read(manifestFile(validJson())))
        assertNull(StreamCaptureManifest.read(manifestFile(validJson().replace("indagium-stream-capture", "something-else"))))
        assertNull(StreamCaptureManifest.read(manifestFile(validJson().replace("\"version\":1", "\"version\":2"))))
        assertNull(StreamCaptureManifest.read(manifestFile(validJson().replace("\"version\":1,", ""))))
        assertNull(StreamCaptureManifest.read(manifestFile("[]")))
    }

    @Test
    fun aMissingRequiredFieldIsNull() {
        for (field in listOf("kind", "title", "profileJson", "recordingFileName", "startedEpochMs")) {
            val without = JsonObject(Json.parseToJsonElement(validJson()).jsonObject - field).toString()
            assertNull(StreamCaptureManifest.read(manifestFile(without)), field)
        }
    }

    @Test
    fun anUnknownKindOrStateIsNull() {
        assertNull(StreamCaptureManifest.read(manifestFile(validJson().replace("\"SCRIPT\"", "\"FTP\""))))
        assertNull(StreamCaptureManifest.read(manifestFile(validJson().replace("\"RECORDING\"", "\"PAUSED\""))))
    }

    @Test
    fun aTruncatedOrEmptyFileIsNull() {
        assertNull(StreamCaptureManifest.read(manifestFile(validJson().dropLast(20))))
        assertNull(StreamCaptureManifest.read(manifestFile("")))
    }

    private fun validJson(): String {
        val file = File(files.root, "valid-${System.nanoTime()}.capture.json")
        required.write(file)
        return file.readText()
    }

    private fun manifestFile(text: String): File = File(files.root, "case-${System.nanoTime()}.capture.json").apply { writeText(text) }
}
