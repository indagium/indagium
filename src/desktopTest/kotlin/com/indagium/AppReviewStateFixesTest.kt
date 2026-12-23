package com.indagium

import com.indagium.codec.annotationsToken
import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import com.indagium.model.AppSettings
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.VideoAttachment
import com.indagium.model.VideoSource
import com.indagium.ui.AppState
import com.indagium.ui.decodeFilterImport
import com.indagium.ui.decodeFilters
import com.indagium.ui.existingNoteFiles
import com.indagium.ui.mkTab
import com.indagium.ui.settingsFromJson
import com.indagium.ui.settingsJson
import com.indagium.utils.ZipLogCandidate
import com.indagium.utils.ZipLogCandidateKind
import com.indagium.utils.archiveVideoCacheFileName
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SETTINGS_WRITERS = 16
private const val SETTINGS_TRANSFORM_MILLIS = 5L
private const val CANDIDATE_NAMES = 2_000

/** Holds background work until the test runs it, so a test can tell what ran on its own thread. */
private class QueueDispatcher : CoroutineDispatcher() {
    private val queue = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    fun runAll() {
        while (true) (queue.poll() ?: return).run()
    }
}

class AppReviewStateFixesTest {
    private fun tempDir(): File = createTempDirectory("indagium-review-state").toFile()

    private fun newState(dir: File, dispatcher: CoroutineDispatcher? = null): AppState {
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val archiveCacheDir = File(dir, "archive-cache").apply { mkdirs() }
        val autosave = File(dir, "state.cache")
        return if (dispatcher == null) {
            AppState(autosave, notesDir = notesDir, archiveCacheDir = archiveCacheDir)
        } else {
            AppState(autosave, notesDir = notesDir, archiveCacheDir = archiveCacheDir, ioDispatcher = dispatcher)
        }
    }

    private fun row(id: Int) = LogEntry(id, "10:00:00.000", LogLevel.I, "App", "row $id")

    private fun stateWithPendingOverwrite(dir: File): AppState {
        val sourcePath = File(dir, "sample.log").absolutePath
        val notesDir = File(dir, "notes").apply { mkdirs() }
        File(notesDir, "sample_analysis.md").writeText("## earlier analysis")
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(sourcePath))
        val state = newState(dir)
        state.tabs = listOf(mkTab("log", "sample.log", listOf(row(1))).copy(sourcePath = sourcePath))
        state.confirmAddAnn("log", "log", listOf(1), "brand new note", null)
        assertNotNull(state.pendingNoteOverwrite)
        // What the tailer, analysis and filter panel do while the prompt waits.
        state.upTab("log") { it.copy(logData = it.logData + row(2), rmap = it.rmap + (2 to row(2)), showUnfiltered = true) }
        state.upFlt("log") { it.copy(kwText = "row") }
        return state
    }

    private fun assertLiveStateKept(state: AppState) {
        val tab = assertNotNull(state.tab("log"))
        assertEquals(listOf(1, 2), tab.logData.map { it.id })
        assertTrue(tab.showUnfiltered)
        assertEquals("row", tab.filter.kwText)
        assertEquals(1, tab.annotations.blocks.filterIsInstance<AnnBlock.LogRef>().size)
    }

    @Test
    fun overwritingTheNoteKeepsWhatChangedWhileThePromptWasUp() {
        val state = stateWithPendingOverwrite(tempDir())

        state.confirmNoteOverwrite()

        assertLiveStateKept(state)
        assertEquals("sample_analysis.md", state.tab("log")?.noteTargetName)
    }

    @Test
    fun savingToANewNoteKeepsWhatChangedWhileThePromptWasUp() {
        val state = stateWithPendingOverwrite(tempDir())
        // A further note edit folds into the pending one and must not bring the old rows back either.
        state.addNoteBlock("log", "second note")

        state.saveNotesToNewNoteFile()

        assertLiveStateKept(state)
        assertEquals("sample_analysis_2.md", state.tab("log")?.noteTargetName)
        assertEquals(2, state.tab("log")?.annotations?.blocks?.size)
    }

    @Test
    fun filterImportSkipsValuesOfOtherTypesInsteadOfFailing() {
        val text = """[{"name":"A","kwText":"x","priority":3,"comment":null,"extra":{"a":[1,{"b":2}]},""" +
            """"levels":["I",7,null,["E"]],"kwRegex":"true","excludeKw":12,"seqOn":false},5]"""

        val filter = decodeFilters(text).getOrThrow().single()

        assertEquals("A", filter.name)
        assertEquals("x", filter.kwText)
        assertEquals(setOf(LogLevel.I), filter.levels)
        assertFalse(filter.kwRegex)
        assertEquals("", filter.excludeKw)
        assertFalse(filter.seqOn)
    }

    @Test
    fun filterLibraryImportAcceptsNumbersAndOddFolderEntries() {
        val text = """{"version":2,"folders":[7,{"id":{},"name":"x"},{"id":"f1","name":"Kept"}],""" +
            """"filters":[{"name":"A","folderId":"f1","weight":1.5,"meta":{}}]}"""

        val library = decodeFilterImport("filters.json", text).getOrThrow()

        assertEquals("f1", library.filters.single().folderId)
        assertEquals(listOf("Kept"), library.folders.map { it.name })
    }

    @Test
    fun aSettingWithTheWrongTypeResetsOnlyItself() {
        val original = AppSettings(
            defaultSaveDir = "/synthetic/save",
            lastSaveDialogDir = "/synthetic/last",
            sourceFolders = listOf("/synthetic/src"),
            suppressSupportPrompt = true,
        )
        val empty = JsonObject(emptyMap())
        val broken = JsonObject(
            Json.parseToJsonElement(original.settingsJson()).jsonObject + mapOf(
                "lastSaveDialogDir" to empty,
                "suppressSupportPrompt" to JsonArray(emptyList()),
                "sourceFolders" to JsonArray(listOf(JsonPrimitive("/synthetic/src"), empty)),
                "workflowAiSelections" to JsonObject(mapOf("chat" to JsonObject(mapOf("profileId" to empty)))),
                "lastCaptureMirrorLayout" to JsonObject(mapOf("videoSplit" to JsonArray(emptyList()))),
                "errorHighlightStyle" to JsonObject(mapOf("color" to empty)),
            ),
        )

        val restored = assertNotNull(settingsFromJson(broken.toString()))

        assertEquals("/synthetic/save", restored.defaultSaveDir)
        assertNull(restored.lastSaveDialogDir)
        assertFalse(restored.suppressSupportPrompt)
        assertEquals(listOf("/synthetic/src"), restored.sourceFolders)
    }

    @Test
    fun clearingTemporaryDataKeepsWhatOpenTabsRead() {
        val dir = tempDir()
        val state = newState(dir)
        val cache = File(dir, "archive-cache")

        fun cached(path: String) = File(cache, path).apply {
            parentFile.mkdirs()
            writeText("data")
        }
        val openLog = cached("captures/capture-${"a".repeat(32)}/device.log")
        val closedLog = cached("captures/capture-${"b".repeat(32)}/device.log")
        val archive = File(dir, "report.zip").apply { writeText("zip") }
        val videoName = archiveVideoCacheFileName(archive, ZipLogCandidate("v.mp4", "v.mp4", -1L, ZipLogCandidateKind.VIDEO))
        val openVideo = cached("videos/$videoName")
        val closedVideo = cached("videos/other.mp4")
        val restoring = cached("capture-log-restore/capture-log-restore-1/device.log")
        val loose = cached("loose.tmp")
        val video = VideoAttachment(VideoSource.ArchiveEntry(archive.absolutePath, "v.mp4", "v.mp4"), "v.mp4")
        state.tabs = listOf(mkTab("log", "device.log", listOf(row(1))).copy(sourcePath = openLog.absolutePath, attachedVideo = video))

        state.clearArchiveCache()

        assertTrue(openLog.exists())
        assertTrue(openVideo.exists())
        assertTrue(restoring.exists())
        assertFalse(closedLog.exists())
        assertFalse(closedVideo.exists())
        assertFalse(loose.exists())
    }

    @Test
    fun openingTheClearDialogDoesNotWalkTheDataFolderOnTheCallingThread() {
        val dir = tempDir()
        val dispatcher = QueueDispatcher()
        val state = newState(dir, dispatcher)
        dispatcher.runAll()
        val before = state.temporaryDataSizeBytes
        File(dir, "archive-cache/a.tmp").writeText("12345")

        state.requestClearCache()

        assertTrue(state.cacheClearConfirmOpen)
        assertEquals(before, state.temporaryDataSizeBytes)
        dispatcher.runAll()
        assertEquals(before + 5, state.temporaryDataSizeBytes)

        state.confirmClearCache()

        assertTrue(File(dir, "archive-cache/a.tmp").exists(), "the delete must not run on the calling thread")
        dispatcher.runAll()
        assertFalse(File(dir, "archive-cache/a.tmp").exists())
    }

    @Test
    fun recentNotesForTheUiAreReadInTheBackgroundAndDoNotVanishWhileReread() {
        val dir = tempDir()
        val dispatcher = QueueDispatcher()
        val state = newState(dir, dispatcher)
        dispatcher.runAll()
        val sourcePath = File(dir, "sample.log").absolutePath
        val note = File(dir, "notes/sample_analysis.md").apply { writeText("# note") }
        val sidecar = File(dir, "notes/sample_analysis.ann")
        sidecar.writeText(Annotations().annotationsToken(sourcePath))
        state.recentNotes = listOf(note.absolutePath)
        val tab = mkTab("log", "sample.log", listOf(row(1))).copy(sourcePath = sourcePath)

        assertEquals(emptyList(), state.recentNotesForTabInUi(tab))
        dispatcher.runAll()
        assertEquals(listOf(note.absolutePath), state.recentNotesForTabInUi(tab))

        sidecar.writeText(Annotations(prefix = "longer than before").annotationsToken(File(dir, "other.log").absolutePath))
        assertEquals(listOf(note.absolutePath), state.recentNotesForTabInUi(tab))
        dispatcher.runAll()
        assertEquals(emptyList(), state.recentNotesForTabInUi(tab))
    }

    @Test
    fun anExportedNoteNamesLogsOfOneNameByTheirFolders() {
        val dir = tempDir()
        val state = newState(dir, QueueDispatcher())
        val logs = listOf("device-A", "device-B").map { device ->
            mkTab(device, "logcat.txt", listOf(row(1))).copy(sourcePath = File(dir, "$device/logcat.txt").absolutePath)
        }
        val refs = logs.map { log ->
            AnnBlock.LogRef("ref-${log.id}", listOf(1), "", sourceTabId = log.id, sourceFilename = log.filename, sourceEntries = log.logData)
        }
        val owner = mkTab("note", "own.log", listOf(row(1))).copy(annotations = Annotations(blocks = refs))
        state.tabs = logs + owner

        val exported = File(dir, "exported.md")
        assertTrue(state.exportAnalysisTo("note", exported))

        val text = exported.readText()
        assertTrue("From device-A/logcat.txt" in text && "From device-B/logcat.txt" in text, text)
    }

    @Test
    fun aRecentNoteThatBecameAnotherLogsIsNotOpened() {
        val dir = tempDir()
        val dispatcher = QueueDispatcher()
        val state = newState(dir, dispatcher)
        dispatcher.runAll()
        val sourcePath = File(dir, "sample.log").absolutePath
        val note = File(dir, "notes/sample_analysis.md").apply { writeText("# note") }
        val sidecar = File(dir, "notes/sample_analysis.ann")
        sidecar.writeText(Annotations().annotationsToken(sourcePath))
        state.recentNotes = listOf(note.absolutePath)
        val tab = mkTab("log", "sample.log", listOf(row(1))).copy(sourcePath = sourcePath)
        state.tabs = listOf(tab)
        state.recentNotesForTabInUi(tab)
        dispatcher.runAll()

        // Replaced on disk; the list still offers it because its re-read has not run yet.
        sidecar.writeText(Annotations(prefix = "device B").annotationsToken(File(dir, "other.log").absolutePath))
        assertEquals(listOf(note.absolutePath), state.recentNotesForTabInUi(tab))
        state.openRecentNoteAsync("log", note)
        dispatcher.runAll()

        val kept = state.tabs.single()
        assertEquals(tab.annotations, kept.annotations)
        assertEquals(null, kept.noteTargetName)
        assertEquals("Note not opened", state.pendingDiagramNotice?.title)

        // The file dialog opens any note, and a note that is this log's opens from the list.
        state.pendingDiagramNotice = null
        state.openNoteFileAsync("log", note)
        dispatcher.runAll()
        assertEquals("device B", state.tabs.single().annotations.prefix)
        sidecar.writeText(Annotations(prefix = "device A").annotationsToken(sourcePath))
        state.openRecentNoteAsync("log", note)
        dispatcher.runAll()
        assertEquals("device A", state.tabs.single().annotations.prefix)
        assertEquals("sample_analysis.md", state.tabs.single().noteTargetName)
        assertEquals(null, state.pendingDiagramNotice)
    }

    @Test
    fun noteCandidatesAreMatchedAgainstOneListing() {
        val dir = tempDir()
        File(dir, "sample_analysis_7.md").writeText("# note")
        val names = listOf("sample_analysis.md") + (2 until CANDIDATE_NAMES).map { "sample_analysis_$it.md" }
        var probes = 0

        val found = existingNoteFiles(dir, names) {
            probes++
            it.exists()
        }

        assertEquals(listOf(File(dir, "sample_analysis_7.md")), found)
        assertEquals(1, probes)
        assertEquals(emptyList(), existingNoteFiles(File(dir, "absent"), names))
    }

    @Test
    fun concurrentSettingChangesAreAllKept() {
        val state = newState(tempDir())
        val ready = CountDownLatch(SETTINGS_WRITERS)
        val writers = (0 until SETTINGS_WRITERS).map { index ->
            thread {
                ready.countDown()
                ready.await()
                state.updateSettings {
                    // Widens the read-to-write window so an unguarded write is lost every time.
                    Thread.sleep(SETTINGS_TRANSFORM_MILLIS)
                    it.copy(sourceFolders = it.sourceFolders + "/synthetic/$index")
                }
            }
        }
        writers.forEach { it.join() }

        assertEquals(SETTINGS_WRITERS, state.settings.sourceFolders.size)
    }
}
