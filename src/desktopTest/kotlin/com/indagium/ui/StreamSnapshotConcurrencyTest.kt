package com.indagium.ui

import com.indagium.capture.CaptureRecordingLease
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.StreamRecordingDiscard
import com.indagium.capture.StreamRecordingEntry
import com.indagium.capture.discardUnlessLive
import com.indagium.capture.streamRecordingLeaseFile
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFormatEngine
import com.indagium.utils.logFormatProfileJson
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L
private const val SAVES = 4
private const val WAIT_SECONDS = 30L

/** Snapshots of one recording run one at a time: none reads the manifest's cursor and counter while another is saving. */
class StreamSnapshotConcurrencyTest {
    @get:Rule val files = TemporaryFolder()

    private val plain = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT }

    @Test
    fun concurrentSinceLastSaveSnapshotsOfOneRecordingSaveItsRecordsOnceUnderDistinctNames() {
        val directory = files.newFolder()
        val recording = File(directory, "capture.log").apply { writeText("one\ntwo\nthree\n") }
        StreamCaptureManifest(
            kind = StreamCaptureKind.SCRIPT, title = "Concurrent", profileJson = logFormatProfileJson(plain), recordingFileName = recording.name,
            startedEpochMs = BASE_EPOCH_MS, endedEpochMs = BASE_EPOCH_MS + 1_000, state = StreamCaptureState.STOPPED,
        ).write(StreamCaptureManifest.fileFor(recording))
        val state = AppState(
            autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
            archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
        ).apply {
            updateSettings {
                it.copy(captureZipDir = File(directory, "zips").absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0))
            }
        }
        val saves = StreamCaptureSaves(state)
        val rows = state.parseStreamRecordingRows(recording, plain)
        val request = StreamSnapshotRequest(
            recording = recording, choice = StreamSnapshotChoice(SnapshotRangeChoice.SINCE_SAVE), live = false, openAfter = false, notes = null,
            rows = rows, selected = emptySet(), pinnedProfile = plain, playheadVideoMs = null, naming = StreamSnapshotNaming.Unique(null),
        )
        val pool = Executors.newFixedThreadPool(SAVES)
        try {
            val start = CountDownLatch(1)
            val outcomes = (1..SAVES).map {
                pool.submit<Result<File>> {
                    start.await()
                    runCatching { StreamSnapshotSave(state, saves, request).saveStreamSnapshot { }.file }
                }
            }
            start.countDown()
            val results = outcomes.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }

            // The first save takes every record; the others find nothing new since it, instead of saving the same records again.
            val saved = results.mapNotNull { it.getOrNull() }
            assertEquals(1, saved.size, results.toString())
            assertTrue(results.mapNotNull { it.exceptionOrNull() }.all { it is StreamSnapshotRefusedException }, results.toString())
            val manifest = requireNotNull(StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording)))
            assertEquals(1, manifest.exportCounter)
            assertEquals(recording.length(), manifest.saveCursorByte)
        } finally {
            pool.shutdownNow()
            state.close()
        }
    }

    @Test
    fun aSnapshotKeepsItsSourceProtectedAfterTheRecorderStops() {
        val directory = files.newFolder()
        val recording = File(directory, "capture.log").apply { writeText("one\ntwo\n") }
        val manifestFile = StreamCaptureManifest.fileFor(recording)
        val live = StreamCaptureManifest(
            kind = StreamCaptureKind.SCRIPT, title = "Live", profileJson = logFormatProfileJson(plain), recordingFileName = recording.name,
            startedEpochMs = BASE_EPOCH_MS, state = StreamCaptureState.RECORDING,
        )
        live.write(manifestFile)
        val stopped = live.copy(endedEpochMs = BASE_EPOCH_MS + 1_000, state = StreamCaptureState.STOPPED)
        val entry = StreamRecordingEntry(recording, stopped, interrupted = false)
        val state = AppState(
            autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
            archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
        ).apply {
            updateSettings {
                it.copy(captureZipDir = File(directory, "zips").absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0))
            }
        }
        val leaseFile = streamRecordingLeaseFile(recording)
        var writerLease = CaptureRecordingLease.createForFile(leaseFile)
        try {
            checkNotNull(writerLease)
            val request = StreamSnapshotRequest(
                recording = recording, choice = StreamSnapshotChoice(SnapshotRangeChoice.ALL), live = true, openAfter = false, notes = null,
                rows = state.parseStreamRecordingRows(recording, plain), selected = emptySet(), pinnedProfile = plain, playheadVideoMs = null,
            )
            val archive = StreamSnapshotSave(state, StreamCaptureSaves(state), request).saveStreamSnapshot {
                writerLease?.let { lease ->
                    stopped.write(manifestFile)
                    lease.closeDeletingFile()
                    writerLease = null
                    assertEquals(StreamRecordingDiscard.IN_USE, discardUnlessLive(entry))
                }
            }.file

            assertEquals(null, writerLease)
            assertTrue(archive.isFile)
            assertEquals(StreamRecordingDiscard.DELETED, discardUnlessLive(entry))
        } finally {
            writerLease?.closeDeletingFile()
            state.close()
        }
    }

    @Test
    fun aSnapshotOfOneRecordingWaitsForAnotherOfTheSameRecordingButNotForADifferentOne() {
        val directory = files.newFolder()
        val state = AppState(
            autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
            archiveCacheDir = File(directory, "cache"), notesDir = File(directory, "notes"),
        )
        val saves = StreamCaptureSaves(state)
        val first = File(directory, "a.log")
        val pool = Executors.newFixedThreadPool(2)
        try {
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = pool.submit { saves.withSnapshotLock(first) { holding.countDown(); release.await() } }
            assertTrue(holding.await(WAIT_SECONDS, TimeUnit.SECONDS))
            // Another recording is not held up.
            assertEquals("other", saves.withSnapshotLock(File(directory, "b.log")) { "other" })
            val waiting = pool.submit<String> { saves.withSnapshotLock(File(directory, "./a.log")) { "same" } }
            Thread.sleep(200)
            assertTrue(!waiting.isDone, "the same recording waits")
            release.countDown()
            holder.get(WAIT_SECONDS, TimeUnit.SECONDS)
            assertEquals("same", waiting.get(WAIT_SECONDS, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
            state.close()
        }
    }
}
