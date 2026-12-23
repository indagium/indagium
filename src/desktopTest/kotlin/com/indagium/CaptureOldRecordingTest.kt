package com.indagium

import com.indagium.capture.CAPTURE_DESCRIPTOR_NAME
import com.indagium.capture.CaptureArchiveExporter
import com.indagium.capture.CaptureDevice
import com.indagium.capture.CaptureExportRequest
import com.indagium.capture.CaptureRecorder
import com.indagium.capture.CaptureSession
import com.indagium.capture.CaptureSettings
import com.indagium.capture.CaptureStatus
import com.indagium.capture.sessionJson
import com.indagium.capture.writeSparseCapture
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.ui.AppState
import com.indagium.ui.CaptureService
import com.indagium.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_MS = 15_000L
private const val STEP_MS = 20L

/**
 * What the app does with recordings of Indagium 1.8.12 or earlier: a retained session is left alone and out of every
 * list, and a tab restored from an old archive keeps its log and notes.
 */
class CaptureOldRecordingTest {
    @Test
    fun anOldRetainedSessionIsNeitherListedNorTouched() = withRoot { root ->
        val sessions = File(root, "captures")
        // Both ways an old session.json can say it: no storageVersion at all, or 1. One was never stopped.
        val unversioned = oldSession(sessions, "old-unversioned", CaptureStatus.RECORDING, storageVersion = null)
        val first = oldSession(sessions, "old-first", CaptureStatus.STOPPED, storageVersion = 1)
        val before = snapshot(sessions)
        val diagnostics = File(root, "diagnostics.log")
        val state = AppState(autosaveFile = File(root, "autosave"), autoExportNotes = false, archiveCacheDir = File(root, "cache"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Before the service: it recovers sessions on [scope] as soon as it exists.
        AppLogger.configure(true, diagnostics.absolutePath)
        val service = CaptureService(state, scope, legacyRoot = sessions, sessionsRoot = { sessions })
        try {
            CaptureRecorder(sessions).use { recorder ->
                assertEquals(emptyList(), recorder.listSessions())
                assertEquals(emptyList(), recorder.recoverSessions())
                assertFalse(recorder.deleteSession(unversioned.name))
                assertFalse(recorder.deleteSession(first.name))
                assertEquals(2, recorder.countUnreadableOldSessions())
            }
            assertEquals(emptyList(), service.recoverSessions())
            assertEquals(emptyList(), service.recoverSessions())
            assertEquals(emptyList(), service.listSessions())
            assertFalse(service.discardRetainedSession(first.name))

            // The service's own start-up recovery may be the call that warns, so wait for the line.
            waitFor { "retained capture sessions" in diagnostics.readText() }
            val warnings = diagnostics.readLines().filter { "retained capture sessions" in it }
            assertEquals(1, warnings.size, "one warning, not one for every poll: $warnings")
            assertTrue("Skipped 2 " in warnings.single())
            assertFalse(first.name in warnings.single())
            assertEquals(before, snapshot(sessions))
        } finally {
            AppLogger.configure(false, null)
            service.close()
            scope.cancel()
            state.close()
        }
    }

    @Test
    fun aRestoredTabOfAnOldZipKeepsItsRowsAndNotes() = withRoot { root ->
        val archive = File(root, "capture.zip")
        CaptureArchiveExporter().export(
            session(File(root, "session")),
            CaptureExportRequest(archive, cutoffElapsedMs = 3_000, includeVideo = false),
        )
        val autosave = saveTabWithANote(root, archive)
        makeOld(archive)

        restored(root, autosave) { app ->
            val tab = app.tabs.single()
            assertEquals(listOf("first row", "second row"), tab.logData.map { it.msg })
            assertEquals("kept note", (tab.annotations.blocks.single() as AnnBlock.Note).text)
            assertNull(tab.captureTimeline)
            assertTrue("Open it in Indagium 1.10.1" in assertNotNull(app.openError).message, app.openError?.message)
        }
    }

    @Test
    fun aRestoredTabOfAnOldFolderKeepsItsRowsAndNotes() = withRoot { root ->
        val session = session(File(root, "captures/finalized"))
        File(session.directory, "session.json").writeText(sessionJson(session))
        CaptureArchiveExporter().finalizeSessionInPlace(session)
        val descriptor = File(session.directory, CAPTURE_DESCRIPTOR_NAME)
        val autosave = saveTabWithANote(root, descriptor)
        descriptor.writeText(descriptor.readText().replace("\"version\":5", "\"version\":4"))
        val old = descriptor.readText()

        restored(root, autosave) { app ->
            val tab = app.tabs.single()
            assertEquals(listOf("first row", "second row"), tab.logData.map { it.msg })
            assertEquals("kept note", (tab.annotations.blocks.single() as AnnBlock.Note).text)
            assertNull(tab.captureTimeline)
            assertTrue("Open it in Indagium 1.10.1" in assertNotNull(app.openError).message, app.openError?.message)
            assertEquals(old, descriptor.readText())
        }
    }

    @Test
    fun openingAnOldZipSaysWhyAndStillShowsItsLog() = withRoot { root ->
        val archive = File(root, "capture.zip")
        CaptureArchiveExporter().export(
            session(File(root, "session")),
            CaptureExportRequest(archive, cutoffElapsedMs = 3_000, includeVideo = false),
        )
        makeOld(archive)
        val app = AppState(autosaveFile = File(root, "autosave"), autoExportNotes = false, archiveCacheDir = File(root, "cache"))
        try {
            app.openCaptureFile(archive)
            waitFor { app.openError != null && (app.tabs.any { it.logData.isNotEmpty() } || app.pendingZipPicker != null) }

            assertTrue("Open it in Indagium 1.10.1" in assertNotNull(app.openError).message, app.openError?.message)
            // The ordinary ZIP open follows, with the log among its entries.
            assertTrue(app.pendingZipPicker?.candidates.orEmpty().any { it.entryPath == "logcat.log" })
            assertTrue(app.tabs.all { it.captureTimeline == null })
        } finally {
            app.close()
        }
    }

    private fun session(directory: File): CaptureSession {
        val session = CaptureSession(
            id = directory.name,
            directory = directory,
            device = CaptureDevice("serial", "device", "Pixel"),
            settings = CaptureSettings(recordVideo = false, freeSpaceReserveBytes = 0),
            startedEpochMs = 1_700_000_000_000,
            elapsedMs = 3_000,
            status = CaptureStatus.STOPPED,
        )
        writeSparseCapture(
            session,
            listOf("09-19 12:00:00.000  1  1 I Tag: first row" to 1_000L, "09-19 12:00:01.000  1  1 I Tag: second row" to 2_000L),
        )
        return session
    }

    private fun saveTabWithANote(root: File, source: File): File {
        val autosave = File(root, "autosave")
        val app = AppState(autosaveFile = autosave, autoExportNotes = false, archiveCacheDir = File(root, "cache-1"))
        try {
            val id = app.openCaptureFile(source)
            waitFor { !app.isLoadInFlight(id) && app.tab(id) != null }
            app.upAnn(id) { it.copy(annotations = Annotations(blocks = listOf(AnnBlock.Note("n1", "kept note")))) }
            app.autosaveNow()
        } finally {
            app.close()
        }
        return autosave
    }

    private fun restored(root: File, autosave: File, block: (AppState) -> Unit) {
        val app = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false, archiveCacheDir = File(root, "cache-2"))
        try {
            app.startPendingRestoredTabLoads()
            waitFor { app.openError != null && app.tabs.isNotEmpty() && app.tabs.none { app.isLoadInFlight(it.id) } }
            block(app)
        } finally {
            app.close()
        }
    }

    /** Rewrites a current archive's descriptor version to 4, which is all the reader looks at before refusing it. */
    private fun makeOld(archive: File) {
        val entries = ZipFile(archive).use { zip ->
            zip.entries().asSequence().map { entry -> entry.name to zip.getInputStream(entry).use { it.readBytes() } }.toList()
        }
        ZipOutputStream(archive.outputStream()).use { out ->
            entries.forEach { (name, bytes) ->
                out.putNextEntry(ZipEntry(name))
                val text = if (name == CAPTURE_DESCRIPTOR_NAME) {
                    bytes.decodeToString().replace("\"version\":5", "\"version\":4").encodeToByteArray()
                } else {
                    bytes
                }
                out.write(text)
                out.closeEntry()
            }
        }
    }

    /** A retained session as 1.8.12 left it: a row-by-row index and no sparse files. */
    private fun oldSession(root: File, id: String, status: CaptureStatus, storageVersion: Int?): File {
        val directory = File(root, id)
        val session = CaptureSession(
            id = id,
            directory = directory,
            device = CaptureDevice("serial", "device", "Pixel"),
            settings = CaptureSettings(freeSpaceReserveBytes = 0),
            startedEpochMs = 1_700_000_000_000,
            elapsedMs = 3_000,
            status = status,
        )
        val versionField = storageVersion?.let { "\"storageVersion\":$it," }.orEmpty()
        File(directory, "logs").mkdirs()
        File(directory, "mapping").mkdirs()
        File(directory, "video").mkdirs()
        File(directory, "logs/logcat.log").writeText("first row\npartial")
        File(directory, "mapping/capture-index.jsonl").writeText("{\"byteOffset\":0,\"byteLength\":10,\"elapsedMs\":1,\"rowOrdinal\":1}\n{")
        File(directory, "video/screen.mkv").writeBytes(byteArrayOf(1, 2, 3))
        File(directory, "session.json").writeText(sessionJson(session).replace("\"storageVersion\":2,", versionField))
        return directory
    }

    private fun snapshot(root: File): Map<String, Pair<List<Byte>?, Long>> = root.walkTopDown().associate { file ->
        file.relativeTo(root).path to ((if (file.isFile) file.readBytes().toList() else null) to file.lastModified())
    }

    private fun waitFor(condition: () -> Boolean) = runBlocking {
        withTimeout(WAIT_MS) { while (!condition()) delay(STEP_MS) }
    }

    private fun withRoot(block: (File) -> Unit) {
        val root = createTempDirectory("capture-old-recording").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
