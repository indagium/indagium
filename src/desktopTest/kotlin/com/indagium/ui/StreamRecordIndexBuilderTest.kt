package com.indagium.ui

import com.indagium.capture.DltRecordScanner
import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.dltTestFrame
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.streamLineTimingBytes
import com.indagium.utils.dltTcpStorageHeader
import com.indagium.utils.logFormatProfileJson
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals

private const val BASE_EPOCH_MS = 1_700_000_000_000L

/** The one index builder the save paths share: the length it snapshots and what a live recording leaves out. */
class StreamRecordIndexBuilderTest {
    @get:Rule val files = TemporaryFolder()

    private val plain = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT }
    private val dlt = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }

    @Test
    fun aStoppedTextRecordingIncludesItsUnterminatedLastLine() {
        val recording = File(files.root, "log.txt").apply { writeText("one\ntwo\nthree") }
        val index = streamRecordIndex(recording, plain, manifest(recording), emptyList<LogEntry>(), live = false)
        assertEquals(3, index.size)
        assertEquals(recording.length(), index.indexedBytes)
    }

    @Test
    fun aLiveTextRecordingLeavesOutTheLineStillBeingWritten() {
        val recording = File(files.root, "log.txt").apply { writeText("one\ntwo\nthr") }
        val index = streamRecordIndex(recording, plain, manifest(recording), emptyList<LogEntry>(), live = true)
        assertEquals(2, index.size)
        assertEquals("one\ntwo\n".length.toLong(), index.indexedBytes)
    }

    @Test
    fun aLiveRecordingReadsReceiptsWithAHalfWrittenTailAndAStoppedOneDoesNot() {
        val recording = File(files.root, "log.txt").apply { writeText("one\ntwo\n") }
        val timing = ScriptLogReceiptTiming.fileFor(recording).apply {
            writeBytes(streamLineTimingBytes(1L to BASE_EPOCH_MS + 100, 2L to BASE_EPOCH_MS + 200) + ByteArray(3))
        }
        val manifest = manifest(recording).copy(lineTimingFileName = timing.name)

        val live = streamRecordIndex(recording, plain, manifest, emptyList<LogEntry>(), live = true)
        assertEquals(listOf(BASE_EPOCH_MS + 100, BASE_EPOCH_MS + 200), (0 until live.size).map { live.record(it).receivedEpochMs })

        // A stopped recording's receipt file is whole; one that is not is no timing at all, so the start time stands in.
        val stopped = streamRecordIndex(recording, plain, manifest, emptyList<LogEntry>(), live = false)
        assertEquals(listOf(BASE_EPOCH_MS, BASE_EPOCH_MS), (0 until stopped.size).map { stopped.record(it).receivedEpochMs })
    }

    @Test
    fun aDltIndexStopsAtTheLengthSnapshotOfAFileThatKeepsGrowing() {
        val frame = dltTcpStorageHeader(Instant.ofEpochMilli(BASE_EPOCH_MS), "ECU1") + dltTestFrame("hello")
        val recording = File(files.root, "log.dlt").apply { writeBytes(frame + frame) }
        val manifest = manifest(recording, StreamCaptureKind.DLT_TCP)

        val index = streamRecordIndex(recording, dlt, manifest, emptyList<LogEntry>(), live = true)
        recording.appendBytes(frame)

        assertEquals(2, index.size)
        assertEquals((frame.size * 2).toLong(), index.indexedBytes)
        assertEquals(3, DltRecordScanner.scan(recording).size)
    }

    private fun manifest(recording: File, kind: StreamCaptureKind = StreamCaptureKind.SCRIPT) = StreamCaptureManifest(
        kind = kind, title = "Builder test", profileJson = logFormatProfileJson(if (kind == StreamCaptureKind.DLT_TCP) dlt else plain),
        recordingFileName = recording.name, startedEpochMs = BASE_EPOCH_MS, state = StreamCaptureState.STOPPED,
    )
}
