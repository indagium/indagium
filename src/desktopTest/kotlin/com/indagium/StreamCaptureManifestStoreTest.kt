package com.indagium

import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureManifestStore
import com.indagium.capture.StreamCaptureState
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WORKERS = 8
private const val UPDATES_PER_WORKER = 25
private const val STARTED_MS = 1_700_000_000_000L

class StreamCaptureManifestStoreTest {
    @get:Rule val files = TemporaryFolder()

    private val recording = StreamCaptureManifest(
        kind = StreamCaptureKind.SCRIPT,
        title = "Store test",
        profileJson = """{"id":"plain-text"}""",
        recordingFileName = "capture-script-1.log",
        startedEpochMs = STARTED_MS,
    )

    @Test
    fun concurrentUpdatesKeepEveryChange() {
        val file = File(files.root, "concurrent.capture.json")
        StreamCaptureManifestStore.write(file, recording)
        val pool = Executors.newFixedThreadPool(WORKERS)
        val ready = CountDownLatch(WORKERS)
        val go = CountDownLatch(1)
        try {
            val results = (0 until WORKERS).map { worker ->
                pool.submit<Int> {
                    ready.countDown()
                    go.await()
                    var applied = 0
                    repeat(UPDATES_PER_WORKER) {
                        val updated = StreamCaptureManifestStore.update(file) {
                            it.copy(
                                exportCounter = it.exportCounter + 1,
                                saveCursorEpochMs = maxOf(it.saveCursorEpochMs ?: 0L, STARTED_MS + worker * 1_000L + it.exportCounter),
                            )
                        }
                        if (updated != null) applied++
                    }
                    applied
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            go.countDown()
            assertEquals(WORKERS * UPDATES_PER_WORKER, results.sumOf { it.get(60, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }

        val final = assertNotNull(StreamCaptureManifest.read(file))
        assertEquals(WORKERS * UPDATES_PER_WORKER, final.exportCounter, "no update was lost")
        assertNotNull(final.saveCursorEpochMs)
        assertEquals(listOf("concurrent.capture.json"), files.root.list().orEmpty().toList(), "no temporary file is left")
    }

    @Test
    fun updateReturnsTheNewManifestAndWritesIt() {
        val file = File(files.root, "update.capture.json")
        StreamCaptureManifestStore.write(file, recording)

        val updated = StreamCaptureManifestStore.update(file) { it.copy(saveCursorEpochMs = STARTED_MS + 5, exportCounter = 3) }

        assertEquals(recording.copy(saveCursorEpochMs = STARTED_MS + 5, exportCounter = 3), updated)
        assertEquals(updated, StreamCaptureManifest.read(file))
    }

    @Test
    fun updateOfAnUnreadableManifestWritesNothing() {
        val missing = File(files.root, "missing.capture.json")
        var called = false
        assertNull(StreamCaptureManifestStore.update(missing) { called = true; it })
        assertFalse(missing.exists())
        assertFalse(called)

        val broken = File(files.root, "broken.capture.json").apply { writeText("{ not json") }
        assertNull(StreamCaptureManifestStore.update(broken) { it.copy(exportCounter = 1) })
        assertEquals("{ not json", broken.readText())
    }

    @Test
    fun theExportCounterIsOmittedWhenZeroAndRoundTripsOtherwise() {
        val zero = File(files.root, "zero.capture.json")
        recording.write(zero)
        assertFalse(zero.readText().contains("exportCounter"))
        assertEquals(0, StreamCaptureManifest.read(zero)?.exportCounter)

        val three = File(files.root, "three.capture.json")
        recording.copy(exportCounter = 3).write(three)
        assertTrue(three.readText().contains("\"exportCounter\":3"))
        assertEquals(recording.copy(exportCounter = 3), StreamCaptureManifest.read(three))
    }

    @Test
    fun aManifestWrittenBeforeTheCounterExistedReadsAsZero() {
        val file = File(files.root, "old.capture.json")
        recording.write(file)
        val text = file.readText()
        assertFalse(text.contains("exportCounter"))
        assertEquals(0, assertNotNull(StreamCaptureManifest.read(file)).exportCounter)
    }

    @Test
    fun aStoppedRewriteKeepsTheCursorAndCounterASnapshotSetDuringRecording() {
        val file = File(files.root, "stop.capture.json")
        StreamCaptureManifestStore.write(file, recording)
        // A live snapshot saved twice while the capture was running.
        StreamCaptureManifestStore.update(file) { it.copy(saveCursorEpochMs = STARTED_MS + 7_000, exportCounter = 2) }

        // What the capture's own stop does.
        val stopped = StreamCaptureManifestStore.update(file) {
            it.copy(
                endedEpochMs = STARTED_MS + 9_000,
                state = StreamCaptureState.STOPPED,
                lineTimingFileName = "capture-script-1.log.line-timing",
            )
        }

        assertEquals(StreamCaptureState.STOPPED, stopped?.state)
        val read = assertNotNull(StreamCaptureManifest.read(file))
        assertEquals(StreamCaptureState.STOPPED, read.state)
        assertEquals(STARTED_MS + 9_000, read.endedEpochMs)
        assertEquals(STARTED_MS + 7_000, read.saveCursorEpochMs)
        assertEquals(2, read.exportCounter)
        assertEquals("capture-script-1.log.line-timing", read.lineTimingFileName)
    }
}
