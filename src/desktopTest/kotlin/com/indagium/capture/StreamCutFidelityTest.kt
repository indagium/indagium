package com.indagium.capture

import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFormatEngine
import com.indagium.streamLineTimingBytes
import com.indagium.utils.logFormatProfileFromJson
import com.indagium.utils.logFormatProfileJson
import com.indagium.utils.parseLogContent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.assertEquals

private const val BASE_EPOCH_MS = 1_700_000_000_000L

/** What a cut keeps of the recording it came from: every line's receive time, and the profile it was planned with. */
class StreamCutFidelityTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun aCutKeepsTheReceiveTimeOfEveryLineInsideAMultiLineRecord() {
        // Record 1 spans lines 2..4 (a merged or multi-line record); its lines arrived at three different times.
        val index = StreamRecordIndex.of(
            listOf(
                StreamRecord(0, 10, BASE_EPOCH_MS + 100, 1),
                StreamRecord(10, 40, BASE_EPOCH_MS + 200, 2),
                StreamRecord(40, 50, BASE_EPOCH_MS + 900, 5),
            ),
            lastLine = 5,
        )
        val receipts = File(files.root, "source.line-timing").apply {
            writeBytes(
                streamLineTimingBytes(
                    1L to BASE_EPOCH_MS + 100, 2L to BASE_EPOCH_MS + 200, 3L to BASE_EPOCH_MS + 450, 4L to BASE_EPOCH_MS + 700,
                    5L to BASE_EPOCH_MS + 900,
                ),
            )
        }
        val target = File(files.root, "cut.line-timing")

        writeCutLineTiming(index, 1..2, headerLines = 1, source = ScriptLogReceiptTiming.read(receipts), target = target)

        val cut = requireNotNull(ScriptLogReceiptTiming.read(target))
        // Line 1 of the cut is the header; source lines 2..5 are cut lines 2..5.
        assertEquals(
            listOf(BASE_EPOCH_MS + 200, BASE_EPOCH_MS + 450, BASE_EPOCH_MS + 700, BASE_EPOCH_MS + 900),
            (2L..5L).map { cut.epochMillis(it) },
        )
    }

    @Test
    fun aCutWithoutReceiptsGivesEveryLineItsRecordsTime() {
        val index = StreamRecordIndex.of(
            listOf(StreamRecord(0, 20, BASE_EPOCH_MS + 100, 1), StreamRecord(20, 30, BASE_EPOCH_MS + 300, 3)),
            lastLine = 3,
        )
        val target = File(files.root, "cut.line-timing")

        writeCutLineTiming(index, 0..1, headerLines = 0, source = null, target = target)

        val cut = requireNotNull(ScriptLogReceiptTiming.read(target))
        assertEquals(listOf(BASE_EPOCH_MS + 100, BASE_EPOCH_MS + 100, BASE_EPOCH_MS + 300), (1L..3L).map { cut.epochMillis(it) })
    }

    @Test
    fun theArchiveCarriesTheProfileTheSaveWasPlannedWithNotTheRecordingsOwn() {
        val plain = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT }
        // The tab was reparsed with another profile after the recording started.
        val reparsed = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.JSON_LINES }
        val recording = File(files.newFolder(), "capture.log").apply { writeText("level=info msg=one\nlevel=warn msg=two\n") }
        val manifest = StreamCaptureManifest(
            kind = StreamCaptureKind.SCRIPT, title = "Profile test", profileJson = logFormatProfileJson(plain),
            recordingFileName = recording.name, startedEpochMs = BASE_EPOCH_MS, endedEpochMs = BASE_EPOCH_MS + 1_000, state = StreamCaptureState.STOPPED,
        )
        val index = TextRecordScanner.scan(recording, timing = null, fallbackEpochMs = BASE_EPOCH_MS, includeUnterminatedLastLine = true)

        for ((name, records) in listOf("cut.zip" to (0..0), "whole.zip" to null)) {
            val destination = File(files.newFolder(), name)
            StreamCaptureArchiveExporter { BASE_EPOCH_MS }.export(
                StreamArchiveRequest(
                    recording, manifest, reparsed, index, destination, range = if (records == null) CaptureRange.ALL else CaptureRange.EXPLICIT,
                    records = records,
                ),
            )
            val profile = ZipFile(destination).use { zip -> zip.getInputStream(zip.getEntry("profile.json")).readBytes().toString(Charsets.UTF_8) }
            assertEquals(reparsed.id, logFormatProfileFromJson(profile)?.id, name)
        }
    }

    @Test
    fun theSpanOfACutEndsAtTheReceiveTimeOfItsLastCopiedLine() {
        // Record 1 is lines 2..4; its last line arrived 700 ms after its first.
        val index = StreamRecordIndex.of(
            listOf(StreamRecord(0, 10, BASE_EPOCH_MS + 100, 1), StreamRecord(10, 40, BASE_EPOCH_MS + 200, 2), StreamRecord(40, 50, BASE_EPOCH_MS + 1_500, 5)),
            lastLine = 5,
        )
        val receipts = File(files.root, "span.line-timing").apply {
            writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS + 100, 2L to BASE_EPOCH_MS + 200, 4L to BASE_EPOCH_MS + 900, 5L to BASE_EPOCH_MS + 1_500))
        }

        val span = index.spanOf(0..1, ScriptLogReceiptTiming.read(receipts))

        assertEquals(BASE_EPOCH_MS + 100, span.startEpochMs)
        assertEquals(BASE_EPOCH_MS + 900, span.endEpochMs, "the video reaches the last row of the merged record")
        assertEquals(BASE_EPOCH_MS + 200, index.spanOf(0..1).endEpochMs, "without receipts the records' own times")
    }

    @Test
    fun theSpanOfACutReachesALaterReceiptOfARecordWhoseLastLineHasNoneYet() {
        // Record 1 is lines 2..4: line 3 arrived 700 ms after line 2, line 4 has no receipt yet (the capture is still writing it).
        val index = StreamRecordIndex.of(
            listOf(StreamRecord(0, 10, BASE_EPOCH_MS + 100, 1), StreamRecord(10, 40, BASE_EPOCH_MS + 200, 2)),
            lastLine = 4,
        )
        val receipts = File(files.root, "partial.line-timing").apply {
            writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS + 100, 2L to BASE_EPOCH_MS + 200, 3L to BASE_EPOCH_MS + 900))
        }

        val span = index.spanOf(0..1, ScriptLogReceiptTiming.read(receipts))

        assertEquals(BASE_EPOCH_MS + 900, span.endEpochMs, "the clip reaches line 3, whose time the cut's timing keeps")
    }

    @Test
    fun anEmptyFileReadAsDltIsAnEmptyDltLog() {
        val dlt = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }

        val parsed = parseLogContent(ByteArrayInputStream(ByteArray(0)), fileName = "capture.dlt", profile = dlt)

        assertEquals(0, parsed.entries.size)
        assertEquals(LogFormatEngine.DLT, parsed.profile?.engine)
    }
}
