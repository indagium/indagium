package com.indagium.capture

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImportedCaptureSnapshotTest {
    @Test
    @Suppress("TooGenericExceptionCaught") // Worker threads collect any failure, assertion errors included, for the test thread.
    fun concurrentStaleCursorWritesMergeMonotonicallyForOneSource() {
        val root = createTempDirectory("imported-capture-cursors").toFile()
        val session = CaptureSession(
            id = "imported-source-identity",
            directory = root,
            device = CaptureDevice("serial", "device", "Pixel"),
            settings = CaptureSettings(recordVideo = false),
            startedEpochMs = 1_700_000_000_000,
            elapsedMs = 20_000,
            status = CaptureStatus.STOPPED,
        )
        val checkpoint = File(root, "cursor.properties")
        val stale = ImportedCaptureSnapshot("source-identity", session, checkpoint)
        val start = CountDownLatch(1)
        val done = CountDownLatch(20)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(20) { index ->
            Thread {
                try {
                    assertTrue(start.await(2, TimeUnit.SECONDS))
                    persistImportedCaptureSnapshotCursors(stale, index.toLong() * 1_000, index.toLong() * 900)
                } catch (failure: Throwable) {
                    failures += failure
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true; start() }
        }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS), "checkpoint writes did not finish")
        assertTrue(failures.isEmpty(), failures.joinToString { it.message.orEmpty() })

        val refreshed = refreshImportedCaptureSnapshotCursors(stale).session
        assertEquals(19_000L, refreshed.effectiveSnapshotCheckpointMs)
        assertEquals(17_100L, refreshed.videoCheckpointMs)
        assertEquals(20, refreshed.exportCounter)
    }

    @Test
    fun aSaveOfAnImportedSnapshotMovesItsVideoCursorToWhereTheFramesEnd() {
        val root = createTempDirectory("imported-capture-held-cursor").toFile()
        val session = CaptureSession(
            id = "imported-held-picture",
            directory = root,
            device = CaptureDevice("serial", "device", "Pixel"),
            settings = CaptureSettings(recordVideo = true),
            startedEpochMs = 1_700_000_000_000,
            elapsedMs = 20_000,
            status = CaptureStatus.STOPPED,
        )
        val source = ImportedCaptureSnapshot("held-source", session, File(root, "cursor.properties"))
        // The archive shows the held picture to 8 000; its frames end at 5 000.
        val result = CaptureExportResult(
            file = File(root, "held.zip"),
            logCoveredEndMs = 8_000,
            videoCoveredEndMs = 8_000,
            videoActualStartMs = 4_000,
            message = "Capture exported with video",
            videoCheckpointMs = 5_000,
        )

        persistImportedCaptureSnapshotCursors(source, result)

        val refreshed = refreshImportedCaptureSnapshotCursors(source).session
        assertEquals(5_000L, refreshed.videoCheckpointMs)
        assertEquals(8_000L, refreshed.effectiveSnapshotCheckpointMs)
    }
}
