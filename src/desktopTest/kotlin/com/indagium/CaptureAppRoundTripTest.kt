package com.indagium

import androidx.compose.ui.graphics.ImageBitmap
import com.indagium.capture.*
import com.indagium.capture.writeSparseCapture
import com.indagium.debug.IndagiumToolOperations
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.AppSettings
import com.indagium.model.TabContentState
import com.indagium.ui.AppState
import com.indagium.ui.archiveQualifiedLabel
import com.indagium.ui.archiveSource
import com.indagium.ui.mkTab
import com.indagium.ui.plainFilePath
import com.indagium.ui.settingsFromJson
import com.indagium.ui.settingsJson
import com.indagium.video.VideoPlayerController
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

private const val WAIT_TIMEOUT_MS = 10_000L
private const val POLL_INTERVAL_MS = 20L
private const val NO_FREE_SPACE_RESERVE_BYTES = 0L
private const val FIXTURE_EPOCH_MS = 1_700_000_000_000L
private const val FIXTURE_DURATION_MS = 4_000L
private const val VIDEO_START_MS = 500L
private const val ROW_INTERVAL_MS = 1_000L
private const val VIDEO_CLIP_START_MS = 0L
private const val VIDEO_CLIP_END_MS = 3_500L
private const val FIXTURE_MAX_FPS = 24
private const val EXPECTED_VIDEO_MS = 1_500L
private const val CALIBRATED_VIDEO_MS = 1_800L
private const val FIRST_ROW_ORDINAL = 1
private const val FIXTURE_ROW_COUNT = 3
private const val SECOND_ROW_INDEX = 1

class CaptureAppRoundTripTest {
    @Test
    fun captureExportToolWaitsForUnloadedImportedSnapshotRestoreToFinish() = runBlocking {
        val root = createTempDirectory("capture-ai-unloaded-restore").toFile()
        var now = 0L
        val gateRestore = AtomicBoolean(false)
        val restoreEntered = CountDownLatch(1)
        val releaseRestore = CountDownLatch(1)
        val sourceArchive = CaptureArchiveFixtures.exportWithVideo(root)
        val state = AppState(
            autosaveFile = File(root, "autosave"),
            autoExportNotes = false,
            archiveCacheDir = File(root, "cache"),
            notesDir = File(root, "notes"),
            monotonicNowNanos = { now },
            beforeImportedSnapshotStored = {
                if (gateRestore.get()) {
                    restoreEntered.countDown()
                    check(releaseRestore.await(WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        "test did not release the restored capture resource gate"
                    }
                }
            },
        ).also { it.closedTabRowsReleaseDelayMs = 10L }
        try {
            state.settings = state.settings.copy(inactiveTabUnloadMinutes = 30)
            val tabId = state.openCaptureFile(sourceArchive)
            waitLoaded(state, tabId)
            withTimeout(WAIT_TIMEOUT_MS) {
                while (state.captureSnapshotSessionFor(tabId) == null) delay(POLL_INTERVAL_MS)
            }
            val extraction = assertNotNull(state.captureSnapshotSessionFor(tabId)).directory
            state.tabs = state.tabs + mkTab("visible", "visible.log", emptyList())
            state.activateTab("visible")
            now = TimeUnit.MINUTES.toNanos(30)
            withTimeout(WAIT_TIMEOUT_MS) {
                while (state.tab(tabId)?.contentState != TabContentState.UNLOADED) {
                    state.sweepInactiveTabs()
                    delay(POLL_INTERVAL_MS)
                }
            }
            withTimeout(WAIT_TIMEOUT_MS) {
                while (CaptureExtractionCache.holdsLease(extraction) || CaptureExtractionCache.isInUse(extraction)) {
                    delay(POLL_INTERVAL_MS)
                }
            }

            gateRestore.set(true)
            val reload = assertNotNull(state.ensureTabLoaded(tabId))
            assertTrue(restoreEntered.await(WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            assertEquals(TabContentState.LOADED, state.tab(tabId)?.contentState)
            assertNull(state.captureSnapshotSessionFor(tabId), "rows publish before the imported capture link is restored")

            val gateway = IndagiumToolOperations(state).toolGateway
            val started = gateway.executeSuspending(
                "export_capture_snapshot",
                mapOf("tabId" to tabId, "range" to "all", "includeVideo" to false, "filename" to "after-unload"),
            ) as Map<*, *>
            val operationId = assertNotNull(started["operationId"] as? String, started.toString())
            delay(100)
            val waiting = gateway.executeSuspending(
                "get_capture_operation_status",
                mapOf("operationId" to operationId),
            ) as Map<*, *>
            assertEquals("running", waiting["status"], "export must wait for the full restored-load job")

            releaseRestore.countDown()
            val completed = withTimeout(WAIT_TIMEOUT_MS) {
                var status = gateway.executeSuspending(
                    "get_capture_operation_status",
                    mapOf("operationId" to operationId),
                ) as Map<*, *>
                while (status["status"] == "running") {
                    delay(POLL_INTERVAL_MS)
                    status = gateway.executeSuspending(
                        "get_capture_operation_status",
                        mapOf("operationId" to operationId),
                    ) as Map<*, *>
                }
                status
            }
            assertEquals("completed", completed["status"], completed.toString())
            val result = assertNotNull(completed["result"] as? Map<*, *>, completed.toString())
            val outputFile = File(assertNotNull(result["path"] as? String, result.toString()))
            assertTrue(CaptureArchiveReader.isCaptureArchive(outputFile))
            CaptureArchiveReader.open(outputFile, File(root, "export-cache")).use { exported ->
                assertEquals(3, exported.logFile.readLines().size)
                assertTrue(exported.logFile.readText().contains("row 3"))
            }
            reload.join()
            assertNotNull(state.captureSnapshotSessionFor(tabId), "the imported resource link is restored before export completes")
            assertTrue(CaptureExtractionCache.holdsLease(extraction))
        } finally {
            releaseRestore.countDown()
            state.close()
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun importedAiLastMinutesAndExplicitSnapshotsUseTheEditorPlayheadAndFullCaptureBounds() = runBlocking {
        val root = createTempDirectory("capture-ai-explicit-range").toFile()
        val durationMs = 20L * 60_000L
        val playheadMs = 10L * 60_000L
        try {
            val source = CaptureSession(
                id = "ai-range-source",
                directory = File(root, "source"),
                device = CaptureDevice("emulator-5554", "device"),
                settings = CaptureSettings(recordVideo = true, freeSpaceReserveBytes = NO_FREE_SPACE_RESERVE_BYTES),
                startedEpochMs = FIXTURE_EPOCH_MS,
                elapsedMs = durationMs,
                status = CaptureStatus.STOPPED,
                videoStartElapsedMs = 0L,
            )
            source.videoFile.parentFile.mkdirs()
            source.videoFile.writeText("synthetic source video")
            writeSparseCapture(
                source,
                (1..20).map { ordinal ->
                    "09-19 12:${ordinal.toString().padStart(2, '0')}:00.000  100  101 I Tag: row $ordinal" to ordinal * 60_000L
                },
            )
            val sourceArchive = CaptureArchiveExporter(CaptureVideoExporter { _, destination, start, end ->
                destination.writeText("synthetic exported video")
                CaptureVideoClip(start, end, end - start)
            }).export(
                source,
                CaptureExportRequest(File(root, "source.zip"), cutoffElapsedMs = durationMs),
            ).file
            val fakeVideoController = object : VideoPlayerController {
                override val currentFrame: ImageBitmap? = null
                override val positionMs: Long = playheadMs
                override val durationMs: Long = durationMs
                override val isPlaying: Boolean = false
                override val volume: Float = 1f
                override val isMuted: Boolean = false
                override val error: String? = null

                override fun play() = Unit

                override fun pause() = Unit

                override fun seek(ms: Long) = Unit

                override fun setRate(rate: Float) = Unit

                override fun setVolume(volume: Float) = Unit

                override fun setMuted(muted: Boolean) = Unit

                override fun grabCurrentFrame(): ByteArray? = null

                override fun grabFrameAt(ms: Long): ByteArray? = null

                override fun close() = Unit
            }
            val state = AppState(
                autosaveFile = File(root, "autosave"),
                autoExportNotes = false,
                archiveCacheDir = File(root, "cache"),
                videoControllerFactory = { fakeVideoController },
            )
            try {
                val tabId = state.openCaptureFile(sourceArchive)
                waitLoaded(state, tabId)
                state.videoController(tabId)

                val lastMinutes = awaitCaptureAiExport(
                    state,
                    state.exportCaptureSnapshotForAi(
                        tabId,
                        rangeParam = "last_minutes",
                        minutes = 5,
                        includeVideo = false,
                        filenameParam = "ai-last-minutes",
                    ),
                    root,
                )
                assertEquals(300_000L, lastMinutes.descriptor.logStartMs)
                assertEquals(playheadMs, lastMinutes.descriptor.logEndMs)

                val explicit = awaitCaptureAiExport(
                    state,
                    state.exportCaptureSnapshotForAi(
                        tabId,
                        rangeParam = "explicit",
                        includeVideo = false,
                        filenameParam = "ai-explicit",
                        startElapsedMs = 15L * 60_000L,
                        endElapsedMs = 18L * 60_000L,
                    ),
                    root,
                )
                assertEquals(15L * 60_000L, explicit.descriptor.timelineBaseElapsedMs)
                assertEquals(3L * 60_000L, explicit.descriptor.timelineDurationMs)
                assertEquals(15L * 60_000L, explicit.descriptor.logStartMs)
                assertEquals(18L * 60_000L, explicit.descriptor.logEndMs)
            } finally {
                state.close()
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun capturePreferencesUseJsonWithoutChangingLegacyDefaults() {
        val settings = AppSettings(
            captureSettings = CaptureSettings(
                adbPath = "/SDK path/adb",
                recordVideo = true,
                maxFps = FIXTURE_MAX_FPS,
            ),
        )
        assertEquals(settings.captureSettings, settingsFromJson(settings.settingsJson())?.captureSettings)
        assertEquals(CaptureSettings(), settingsFromJson("{}")?.captureSettings)
    }

    @Test
    fun zipAndExtractedDescriptorRestoreSameVideoPositionAfterRestart() = runBlocking {
        val root = createTempDirectory("capture-app-roundtrip").toFile()
        try {
            val zip = exportFixture(root)
            val extracted = File(root, "extracted").also { it.mkdirs() }
            ZipFile(zip).use { archive ->
                archive.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                    File(extracted, entry.name).also { it.parentFile.mkdirs() }.outputStream().use { output ->
                        archive.getInputStream(entry).use { it.copyTo(output) }
                    }
                }
            }
            for ((index, source) in listOf(zip, File(extracted, CAPTURE_DESCRIPTOR_NAME)).withIndex()) {
                val autosave = File(root, "autosave-$index")
                val app = AppState(autosaveFile = autosave, autoExportNotes = false, archiveCacheDir = File(root, "cache-$index"))
                val id = app.openCaptureFile(source)
                waitLoaded(app, id)
                val tab = assertNotNull(app.tab(id))
                assertEquals(FIXTURE_ROW_COUNT, tab.logData.size)
                assertEquals(EXPECTED_VIDEO_MS, app.logIdToVideoMs(tab, tab.logData[SECOND_ROW_INDEX].id))
                assertTrue(app.isVideoDoubleClickSeekEnabled(id))
                app.setVideoAnchor(id, CALIBRATED_VIDEO_MS, tab.logData[SECOND_ROW_INDEX].id)
                assertEquals(
                    CALIBRATED_VIDEO_MS,
                    app.logIdToVideoMs(assertNotNull(app.tab(id)), tab.logData[SECOND_ROW_INDEX].id),
                )
                app.autosaveNow()
                app.close()

                val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false,
                    archiveCacheDir = File(root, "fresh-cache-$index"))
                try {
                    restored.startPendingRestoredTabLoads()
                    waitLoaded(restored, id)
                    val reopened = assertNotNull(restored.tab(id))
                    // Archive v5 restores sparse row timing, while the segment-scoped calibration
                    // stays in the appended attachment token fields and must survive relinking.
                    assertNotNull(reopened.captureTimeline)
                    assertEquals(CALIBRATED_VIDEO_MS, reopened.attachedVideo?.captureSegmentAnchors?.single()?.videoMs)
                    assertEquals(source.absolutePath, reopened.captureArchivePath)
                    assertEquals("test", reopened.captureSourceSessionId)
                    assertNotNull(restored.captureSnapshotSessionFor(id), "the stopped snapshot source survives restart")
                    assertEquals(
                        CALIBRATED_VIDEO_MS,
                        restored.logIdToVideoMs(reopened, reopened.logData[SECOND_ROW_INDEX].id),
                    )
                } finally {
                    restored.close()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unlinkedCaptureVideoStaysUnlinkedAfterRestart() = runBlocking {
        val root = createTempDirectory("capture-app-unlink-restore").toFile()
        try {
            val zip = exportFixture(root)
            val autosave = File(root, "autosave")
            val app = AppState(autosaveFile = autosave, autoExportNotes = false, archiveCacheDir = File(root, "cache"))
            val id = app.openCaptureFile(zip)
            waitLoaded(app, id)
            val rowId = assertNotNull(app.tab(id)).logData[SECOND_ROW_INDEX].id
            assertEquals(EXPECTED_VIDEO_MS, app.logIdToVideoMs(assertNotNull(app.tab(id)), rowId))

            app.clearVideoAnchor(id)
            assertNull(app.logIdToVideoMs(assertNotNull(app.tab(id)), rowId))
            app.autosaveNow()
            app.close()

            val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false,
                archiveCacheDir = File(root, "fresh-cache"))
            try {
                restored.startPendingRestoredTabLoads()
                waitLoaded(restored, id)
                val reopened = assertNotNull(restored.tab(id))
                assertNull(reopened.captureTimeline)
                assertNull(reopened.attachedVideo?.anchor)
                assertNull(restored.logIdToVideoMs(reopened, rowId))
                assertEquals(zip.absolutePath, reopened.captureArchivePath)
                assertNotNull(restored.captureSnapshotSessionFor(id), "an unlinked tab can still export snapshots")

                // An explicit re-link works again and survives another restart.
                restored.setVideoAnchor(id, CALIBRATED_VIDEO_MS, rowId)
                assertEquals(CALIBRATED_VIDEO_MS, restored.logIdToVideoMs(assertNotNull(restored.tab(id)), rowId))
                restored.autosaveNow()
            } finally {
                restored.close()
            }
            val relinked = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false,
                archiveCacheDir = File(root, "fresh-cache-2"))
            try {
                relinked.startPendingRestoredTabLoads()
                waitLoaded(relinked, id)
                assertEquals(
                    CALIBRATED_VIDEO_MS,
                    relinked.logIdToVideoMs(assertNotNull(relinked.tab(id)), rowId),
                )
            } finally {
                relinked.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun linkedCaptureVideoIsRelinkedAfterRestartWithoutAnUnlink() = runBlocking {
        val root = createTempDirectory("capture-app-linked-restore").toFile()
        try {
            val zip = exportFixture(root)
            val autosave = File(root, "autosave")
            val app = AppState(autosaveFile = autosave, autoExportNotes = false, archiveCacheDir = File(root, "cache"))
            val id = app.openCaptureFile(zip)
            waitLoaded(app, id)
            val rowId = assertNotNull(app.tab(id)).logData[SECOND_ROW_INDEX].id
            app.autosaveNow()
            app.close()

            val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false,
                archiveCacheDir = File(root, "fresh-cache"))
            try {
                restored.startPendingRestoredTabLoads()
                waitLoaded(restored, id)
                val reopened = assertNotNull(restored.tab(id))
                assertNotNull(reopened.captureTimeline)
                assertEquals(EXPECTED_VIDEO_MS, restored.logIdToVideoMs(reopened, rowId))
            } finally {
                restored.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun importedLogOnlyCaptureRestoresSnapshotSourceAfterArchiveCacheIsRemoved() = runBlocking {
        val root = createTempDirectory("capture-imported-log-only-restore").toFile()
        try {
            val session = writeRetainedFixture(root, "log-only-snapshot")
            val archive = CaptureArchiveExporter().export(
                session,
                CaptureExportRequest(File(root, "log-only.zip"), cutoffElapsedMs = session.elapsedMs, includeVideo = false),
            ).file
            val autosave = File(root, "autosave")
            val cache = File(root, "cache-before-restart")
            val app = AppState(autosaveFile = autosave, autoExportNotes = false, archiveCacheDir = cache)
            val id = app.openCaptureFile(archive)
            waitLoaded(app, id)
            assertNull(app.tab(id)?.attachedVideo)
            assertEquals("log-only-snapshot", app.tab(id)?.captureSourceSessionId)
            app.autosaveNow()
            app.close()

            // The imported source is the ZIP plus an app-local cursor, never the extracted cache.
            cache.deleteRecursively()
            val restored = AppState(
                autosaveFile = autosave,
                restoreOnCreate = true,
                autoExportNotes = false,
                archiveCacheDir = File(root, "cache-after-restart"),
            )
            try {
                restored.startPendingRestoredTabLoads()
                waitLoaded(restored, id)
                val tab = assertNotNull(restored.tab(id))
                assertNull(tab.attachedVideo)
                assertEquals("log-only-snapshot", tab.captureSourceSessionId)
                assertEquals(archive.absolutePath, tab.captureArchivePath)
                assertTrue(restored.isImportedCaptureSnapshot(id))
                assertNotNull(restored.captureSnapshotSessionFor(id), "log-only imports keep Save snapshot available")
            } finally {
                restored.close()
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    // Opening the FOLDER of an unpacked capture export (or a capture session folder) must behave
    // like opening its ZIP — video attached, log synced — not show the generic folder log picker.
    // Covers the descriptor at the folder's top level and inside a single wrapping subfolder.
    @Test
    fun openingAnUnpackedCaptureFolderOpensItAsACapture() = runBlocking {
        val root = createTempDirectory("capture-folder-open").toFile()
        try {
            val zip = exportFixture(root)
            val flat = File(root, "flat").also { it.mkdirs() }
            val nested = File(root, "nested").also { File(it, "capture").mkdirs() }
            for (target in listOf(flat, File(nested, "capture"))) {
                ZipFile(zip).use { archive ->
                    archive.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                        File(target, entry.name).also { it.parentFile.mkdirs() }.outputStream().use { output ->
                            archive.getInputStream(entry).use { it.copyTo(output) }
                        }
                    }
                }
            }
            for ((index, folder) in listOf(flat, nested).withIndex()) {
                val app = AppState(autosaveFile = File(root, "folder-autosave-$index"), autoExportNotes = false,
                    archiveCacheDir = File(root, "folder-cache-$index"))
                try {
                    app.openFolder(folder)
                    val id = withTimeout(WAIT_TIMEOUT_MS) {
                        while (app.tabs.isEmpty()) delay(POLL_INTERVAL_MS)
                        app.tabs.single().id
                    }
                    waitLoaded(app, id)
                    assertNull(app.pendingFolderPicker)
                    val tab = assertNotNull(app.tab(id))
                    assertEquals(FIXTURE_ROW_COUNT, tab.logData.size)
                    assertNotNull(tab.attachedVideo)
                    assertEquals(EXPECTED_VIDEO_MS, app.logIdToVideoMs(tab, tab.logData[SECOND_ROW_INDEX].id))
                } finally {
                    app.close()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // Regression test for the "Save + open" bug: CaptureStrip.kt's export-result LaunchedEffect
    // used to call state.openFile(file) directly on the just-exported ZIP, which parses the
    // archive's raw bytes as a plain text log instead of opening it as a capture archive. The fix
    // gates on CaptureArchiveReader.isCaptureArchive(file) and calls openCaptureFile for a true
    // capture archive, falling back to openFile only for something that genuinely isn't one — this
    // test exercises that exact gate against a real exported archive.
    @Test
    fun saveAndOpenGateRoutesARealExportedArchiveToTheCaptureOpener() = runBlocking {
        val root = createTempDirectory("capture-save-and-open").toFile()
        try {
            val zip = exportFixture(root)
            assertTrue(CaptureArchiveReader.isCaptureArchive(zip), "the exported ZIP must be recognized as a capture archive")

            val app = AppState(autosaveFile = File(root, "autosave"), autoExportNotes = false)
            try {
                val id = if (CaptureArchiveReader.isCaptureArchive(zip)) {
                    app.openCaptureFile(zip)
                } else {
                    checkNotNull(app.openFile(zip))
                }
                waitLoaded(app, id)
                val tab = assertNotNull(app.tab(id))
                assertEquals(FIXTURE_ROW_COUNT, tab.logData.size)
                assertTrue(
                    tab.logData.all { it.tag == "Tag" },
                    "rows must be the parsed capture log (tag \"Tag\"), not raw zip bytes",
                )
                assertTrue(tab.attachedVideo != null, "openCaptureFile must attach the video; plain openFile never does")
            } finally {
                app.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // Documents the bug itself: routing the same archive through the plain-text opener (what
    // "Save + open" did before the fix) produces exactly the garbage the user reported — rows
    // tagged "RAW" whose message is the zip's raw binary, starting with the "PK" local-file-header
    // signature — and no attached video.
    @Test
    fun plainOpenFileOnACaptureArchiveProducesRawGarbageRowsNotTheParsedLog() = runBlocking {
        val root = createTempDirectory("capture-plain-open-garbage").toFile()
        try {
            val zip = exportFixture(root)
            val app = AppState(autosaveFile = File(root, "autosave"), autoExportNotes = false)
            try {
                val id = checkNotNull(app.openFile(zip))
                waitLoaded(app, id)
                val tab = assertNotNull(app.tab(id))
                assertNull(tab.attachedVideo)
                assertTrue(tab.logData.isNotEmpty())
                assertTrue(
                    tab.logData.any { it.tag == "RAW" && it.msg.contains("PK") },
                    "plain openFile must not have parsed the real capture log inside the zip",
                )
            } finally {
                app.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun alteredAssetsDisableMappingOnRestore() = runBlocking {
        val root = createTempDirectory("capture-tamper-restore").toFile()
        try {
            val zip = exportFixture(root)
            val autosave = File(root, "autosave")
            val app = AppState(autosaveFile = autosave, autoExportNotes = false)
            val id = app.openCaptureFile(zip)
            waitLoaded(app, id)
            app.autosaveNow()
            app.close()
            // Keep the archived log readable while corrupting a referenced capture asset. Restore
            // should retain the log tab but refuse to trust the mismatched video/link metadata.
            alterVideoAsset(zip, root)
            assertTrue(CaptureArchiveReader.isCaptureArchive(zip))
            val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
            try {
                restored.startPendingRestoredTabLoads()
                withTimeout(WAIT_TIMEOUT_MS) { while (restored.isLoadInFlight(id)) delay(POLL_INTERVAL_MS) }
                assertNull(restored.tab(id)?.captureTimeline)
                // The damaged video prevents restoring the capture's timing metadata. The readable log must
                // remain available while the bad asset disables seeking and capture synchronization.
                val restoredTab = assertNotNull(restored.tab(id))
                assertEquals(FIXTURE_ROW_COUNT, restoredTab.logData.size, "the checksum-valid log remains restored")
                val attachment = assertNotNull(restoredTab.attachedVideo)
                assertFalse(attachment.doubleClickSeekEnabled)
                assertFalse(
                    restored.isVideoDoubleClickSeekEnabled(id),
                    "A failed capture re-open must disable seeking; attachment=${restoredTab.attachedVideo}, " +
                        "timeline=${restoredTab.captureTimeline}, openError=${restored.openError}",
                )
                assertEquals("Capture synchronization unavailable", restored.openError?.title)
            } finally {
                restored.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // A capture ZIP that no longer opens as a capture falls back to its log as an ordinary archive entry. That tab has to stay one
    // after every restart: as a plain file, its `capture.zip!log` path names nothing on disk.
    @Test
    fun aDamagedCapturesLogStaysAnArchiveEntryAfterRestarts() = runBlocking {
        val root = createTempDirectory("capture-damaged-entry").toFile()
        try {
            val zip = exportFixture(root)
            alterVideoAsset(zip, root)
            val autosave = File(root, "autosave")
            val app = newDamagedCaptureState(root, autosave, restore = false)
            val opened = try {
                app.openCaptureFile(zip)
                withTimeout(WAIT_TIMEOUT_MS) { while (app.pendingZipPicker == null) delay(POLL_INTERVAL_MS) }
                val logEntry = assertNotNull(app.pendingZipPicker).candidates.single { it.entryPath.endsWith("logcat.log") }
                val id = app.openZipEntries(zip, listOf(logEntry)).single()
                waitLoaded(app, id)
                app.autosaveNow()
                assertNotNull(app.tab(id))
            } finally {
                app.close()
            }
            assertNotNull(opened.archiveCandidate)

            repeat(2) { restart ->
                val restored = newDamagedCaptureState(root, autosave, restore = true)
                try {
                    restored.startPendingRestoredTabLoads()
                    withTimeout(WAIT_TIMEOUT_MS) { while (restored.isLoadInFlight(opened.id)) delay(POLL_INTERVAL_MS) }
                    val tab = assertNotNull(restored.tab(opened.id))
                    assertEquals(TabContentState.LOADED, tab.contentState, tab.contentLoadError)
                    assertEquals(FIXTURE_ROW_COUNT, tab.logData.size)
                    assertEquals(opened.archiveCandidate, tab.archiveCandidate, "restart ${restart + 1}")
                    assertEquals(zip.absoluteFile, tab.archiveSource()?.archive)
                    assertNull(tab.plainFilePath(), "nothing may tail or read it as a plain file")
                    assertEquals(opened.archiveQualifiedLabel(), tab.archiveQualifiedLabel())
                    restored.autosaveNow()
                } finally {
                    restored.close()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun newDamagedCaptureState(root: File, autosave: File, restore: Boolean) = AppState(
        autosaveFile = autosave,
        restoreOnCreate = restore,
        autoExportNotes = false,
        notesDir = File(root, "notes"),
        archiveCacheDir = File(root, "cache"),
    )

    // Regression test for Save ZIP silently dropping markers: CaptureStoppedStrip's "Save ZIP"
    // button (AppState.saveRetainedCapture) used to call CaptureService.exportRetainedSession with
    // no notes at all — only the live snapshot path (exportCaptureSnapshot) passed
    // tab.annotations.preparedForSave(tab). This exercises the retained path end to end: a stopped
    // session on disk plus an open tab carrying a marker note, exported via saveRetainedCapture(...,
    // tabId), then reopened — the marker note and its re-anchored LogRef must both survive.
    @Test
    fun saveRetainedCaptureIncludesTabNotesAndReopenedArchiveHasMarkers() = runBlocking {
        val root = createTempDirectory("capture-retained-notes").toFile()
        try {
            val sessionId = "session-notes"
            val session = writeRetainedFixture(root, sessionId)

            val app = AppState(autosaveFile = File(root, "autosave"), autoExportNotes = false)
            try {
                val marker = CaptureMarker(
                    id = "m1", elapsedMs = (SECOND_ROW_INDEX + 1) * ROW_INTERVAL_MS, firstOrdinal = SECOND_ROW_INDEX + 1,
                    lastOrdinal = SECOND_ROW_INDEX + 1, videoMs = null, label = "Marker 1",
                    preMs = 0L, postMs = 0L, screenshotPath = null,
                )
                val notes = Annotations(
                    blocks = listOf(
                        AnnBlock.Note("n1", markerHeader(marker) + "\n" + markerHeadingLine(1, marker.label) + "\n"),
                        AnnBlock.LogRef("r1", logIds = listOf(SECOND_ROW_INDEX + 1), caption = ""),
                    ),
                )
                val tab = mkTab("t1", "Capture — session-notes", emptyList())
                    .copy(captureSourceSessionId = sessionId, annotations = notes)
                app.tabs = listOf(tab)

                app.saveRetainedCapture(sessionId, "t1")
                // Busy and owner are set synchronously, before the IO job even starts, so the strip's
                // "Saving…" state and its session scoping are there from the first frame.
                assertTrue(app.captureExportBusy, "a retained save must report busy while it runs")
                assertEquals(sessionId, app.captureExportOwner)
                // A second click before the first finishes must be ignored, not start a competing
                // export (which would also reset the status of the first).
                app.saveRetainedCapture("another-session", "t1")
                assertEquals(sessionId, app.captureExportOwner)
                withTimeout(WAIT_TIMEOUT_MS) {
                    while (app.captureExportResult == null && app.captureExportError == null) delay(POLL_INTERVAL_MS)
                }
                withTimeout(WAIT_TIMEOUT_MS) { while (app.captureExportBusy) delay(POLL_INTERVAL_MS) }
                assertNull(app.captureExportBusyMessage)
                assertEquals(sessionId, app.captureExportOwner, "the finished result still belongs to its session")
                assertNull(app.captureExportError)
                val exported = assertNotNull(app.captureExportResult).file

                val reopenId = app.openCaptureFile(exported)
                waitLoaded(app, reopenId)
                val reopened = assertNotNull(app.tab(reopenId))
                val byId = reopened.annotations.blocks.associateBy { it.id }
                assertTrue("n1" in byId, "marker note must survive the retained Save ZIP -> reopen round trip")
                assertTrue("r1" in byId, "the marker's log reference must be re-anchored, not dropped")
                assertEquals(listOf(SECOND_ROW_INDEX + 1), (byId.getValue("r1") as AnnBlock.LogRef).logIds)
            } finally {
                app.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // Each successful retained snapshot advances its counter, so saving the same session again
    // produces the next snapshot instead of replacing or warning about the previous archive.
    @Test
    fun secondRetainedSaveCreatesNextSnapshotWithoutFailing() = runBlocking {
        val root = createTempDirectory("capture-retained-twice").toFile()
        try {
            val sessionId = "session-twice"
            writeRetainedFixture(root, sessionId)
            val app = AppState(autosaveFile = File(root, "autosave"), autoExportNotes = false)
            try {
                app.saveRetainedCapture(sessionId)
                withTimeout(WAIT_TIMEOUT_MS) { while (app.captureExportBusy) delay(POLL_INTERVAL_MS) }
                val saved = assertNotNull(app.captureExportResult).file
                assertNull(app.captureExportWarning)

                app.saveRetainedCapture(sessionId)
                withTimeout(WAIT_TIMEOUT_MS) { while (app.captureExportBusy) delay(POLL_INTERVAL_MS) }
                assertNull(app.captureExportError, "an already-saved ZIP is not a failure")
                val second = assertNotNull(app.captureExportResult).file
                assertTrue(saved != second, "each successful snapshot gets a fresh archive path")
                assertNull(app.captureExportWarning)
                assertEquals(sessionId, app.captureExportOwner)

                app.clearCaptureExportStatus()
                assertNull(app.captureExportWarning)
            } finally {
                app.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A stopped session on disk (log + index + metadata) that CaptureService.retainedSession recognizes. */
    private fun writeRetainedFixture(root: File, sessionId: String): CaptureSession {
        val session = CaptureSession(
            id = sessionId,
            directory = File(root, "captures/$sessionId"),
            device = CaptureDevice("emulator-5554", "device"),
            settings = CaptureSettings(recordVideo = false, freeSpaceReserveBytes = NO_FREE_SPACE_RESERVE_BYTES),
            startedEpochMs = FIXTURE_EPOCH_MS,
            elapsedMs = FIXTURE_ROW_COUNT * ROW_INTERVAL_MS,
            status = CaptureStatus.STOPPED,
        )
        writeSparseCapture(
            session,
            (FIRST_ROW_ORDINAL..FIXTURE_ROW_COUNT).map { i -> "09-19 12:00:00.000  100  101 I Tag: row $i" to i * ROW_INTERVAL_MS },
        )
        writeRetainedSessionMetadata(session)
        return session
    }

    /** Mirrors CaptureRecorder's own private `sessionJson` format closely enough for
     *  CaptureService.retainedSession (via CaptureRecorder.listSessions/readSession) to recognize
     *  this as a retained session without spinning up a real adb/scrcpy recording. */
    private fun writeRetainedSessionMetadata(session: CaptureSession) {
        val json = buildJsonObject {
            put("formatVersion", 1)
            put("storageVersion", 2)
            put("id", session.id)
            put("device", buildJsonObject {
                put("serial", session.device.serial)
                put("state", session.device.state)
                put("model", session.device.model)
                put("emulator", session.device.emulator)
            })
            put("settings", Json.parseToJsonElement(captureSettingsToJson(session.settings)))
            put("startedEpochMs", session.startedEpochMs)
            put("elapsedMs", session.elapsedMs)
            put("status", session.status.name)
        }.toString()
        File(session.directory, "session.json").also { it.parentFile.mkdirs() }.writeText(json)
    }

    private suspend fun waitLoaded(app: AppState, id: String) {
        withTimeout(WAIT_TIMEOUT_MS) { while (app.isLoadInFlight(id)) delay(POLL_INTERVAL_MS) }
        assertNotNull(app.tab(id), app.openError?.message)
    }

    private suspend fun awaitCaptureAiExport(
        app: AppState,
        started: Map<String, Any?>,
        root: File,
    ): ImportedCapture {
        val operationId = assertNotNull(started["operationId"] as? String, started.toString())
        val status = withTimeout(WAIT_TIMEOUT_MS) {
            var current = app.deviceAiOperationStatus(operationId)
            while (current["status"] == "running") {
                delay(POLL_INTERVAL_MS)
                current = app.deviceAiOperationStatus(operationId)
            }
            current
        }
        assertEquals("completed", status["status"], status.toString())
        val result = assertNotNull(status["result"] as? Map<*, *>, status.toString())
        val path = assertNotNull(result["path"] as? String, result.toString())
        return CaptureArchiveReader.open(File(path), File(root, "ai-result-cache"))
    }

    private fun exportFixture(root: File): File {
        val session = CaptureSession(
            "test",
            File(root, "session"),
            CaptureDevice("emulator-5554", "device"),
            CaptureSettings(recordVideo = true, freeSpaceReserveBytes = NO_FREE_SPACE_RESERVE_BYTES),
            FIXTURE_EPOCH_MS,
            elapsedMs = FIXTURE_DURATION_MS,
            status = CaptureStatus.STOPPED,
            videoStartElapsedMs = VIDEO_START_MS,
        )
        session.videoFile.parentFile.mkdirs()
        session.videoFile.writeText("fixture")
        // Each row has its own device timestamp, one second apart like its capture time, so one sync segment holds them all.
        writeSparseCapture(
            session,
            (FIRST_ROW_ORDINAL..FIXTURE_ROW_COUNT).map { i -> "09-19 12:00:0${i - 1}.000  100  101 I Tag: row $i" to i * ROW_INTERVAL_MS },
        )
        val exporter = CaptureArchiveExporter(CaptureVideoExporter { _, destination, _, _ ->
            destination.writeText("synthetic-video")
            CaptureVideoClip(VIDEO_CLIP_START_MS, VIDEO_CLIP_END_MS, VIDEO_CLIP_END_MS)
        })
        return exporter.export(
            session,
            CaptureExportRequest(File(root, "capture.zip"), cutoffElapsedMs = FIXTURE_DURATION_MS),
        ).file
    }

    private fun alterVideoAsset(archiveFile: File, workDirectory: File) {
        val rewritten = File(workDirectory, "capture-altered.zip")
        var alteredVideo = false
        ZipFile(archiveFile).use { source ->
            ZipOutputStream(rewritten.outputStream().buffered()).use { target ->
                source.entries().asSequence().forEach { entry ->
                    target.putNextEntry(ZipEntry(entry.name))
                    if (!entry.isDirectory) {
                        source.getInputStream(entry).use { input ->
                            input.copyTo(target)
                            if (!alteredVideo && entry.name.endsWith(".mp4", ignoreCase = true)) {
                                // The descriptor keeps the original SHA-256, making this a focused
                                // capture-asset integrity failure while the log entry stays intact.
                                target.write(0x7f)
                                alteredVideo = true
                            }
                        }
                    }
                    target.closeEntry()
                }
            }
        }
        check(alteredVideo) { "The exported fixture must contain an MP4 video asset" }
        check(rewritten.copyTo(archiveFile, overwrite = true).length() > 0L)
    }
}
