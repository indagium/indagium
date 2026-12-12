package com.indagium.ui

import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamRecordingEntry
import com.indagium.capture.scanStreamRecordings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Discard under "Unfinished sessions" never deletes a recording while a save of it reads its files. */
class StreamRecordingDiscardDuringSaveTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun aRecordingBeingSavedIsNotDiscardedUntilTheSaveEnds() {
        val root = files.newFolder("sessions")
        val recording = seedStreamRecording(root, "scripts", "take.log", "row\n".toByteArray(), StreamCaptureKind.SCRIPT, "Logs", "plain-text")
        val state = AppState(
            autosaveFile = File(root.parentFile, "workspace.cache"), autoExportNotes = false,
            archiveCacheDir = File(root.parentFile, "cache"), notesDir = File(root.parentFile, "notes"),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val saves = StreamCaptureSaves(state)
            val recordings = StreamRecordings({ root }, { null }, { emptySet() }, scope) { file, discard -> saves.unlessSaving(file, discard) }
            val entry = scanStreamRecordings(root, null).single()
            val saving = CountDownLatch(1)
            val saveMayEnd = CountDownLatch(1)
            // What a whole save does for its whole read: hold the recording's lock.
            val save = thread { saves.withSnapshotLock(recording) { saving.countDown(); saveMayEnd.await() } }
            assertTrue(saving.await(5, TimeUnit.SECONDS))

            val whileSaving = recordings.discardAndWait(entry)

            assertEquals(STREAM_RECORDING_BEING_SAVED, whileSaving[entry])
            assertTrue(recording.exists() && StreamCaptureManifest.fileFor(recording).exists())

            saveMayEnd.countDown()
            save.join(5_000L)
            assertEquals(emptyMap(), recordings.discardAndWait(entry))
            assertFalse(recording.exists())
        } finally {
            scope.cancel()
            state.close()
        }
    }

    private fun StreamRecordings.discardAndWait(entry: StreamRecordingEntry): Map<StreamRecordingEntry, String> {
        val done = LinkedBlockingQueue<Map<StreamRecordingEntry, String>>()
        discard(listOf(entry)) { done.put(it) }
        return assertNotNull(done.poll(5, TimeUnit.SECONDS))
    }
}
