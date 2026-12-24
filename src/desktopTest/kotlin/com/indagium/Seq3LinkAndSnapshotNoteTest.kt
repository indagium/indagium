package com.indagium

import com.indagium.diagram3.Seq3SourceImportResult
import com.indagium.diagram3.parseSeq3Note
import com.indagium.model.AnnBlock
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.ui.AppState
import com.indagium.ui.DiagramLibraryStore
import com.indagium.ui.mkTab
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A note that holds both a live link and a snapshot of one diagram: they share a session, which must write only the right one. */
class Seq3LinkAndSnapshotNoteTest {
    private fun newState(): AppState {
        val root = createTempDirectory("indagium-seq3-link-snapshot").toFile()
        val rows = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "Producer", "start op", 7, 11),
            LogEntry(2, "10:00:00.050", LogLevel.I, "Consumer", "handle op", 7, 11),
        )
        return AppState(
            File(root, "state.cache"),
            notesDir = File(root, "notes"),
            diagramLibraryStore = DiagramLibraryStore(File(root, "library.cache")),
        ).also { state ->
            state.tabs = listOf(mkTab("log", "sample.log", rows))
            state.activateTab("log")
        }
    }

    private fun noteText(state: AppState, blockId: String): String =
        (state.tab("log")!!.annotations.blocks.single { it.id == blockId } as AnnBlock.Note).text

    /** One diagram attached to its log's note as a live link and as a snapshot, with one session open. Returns (session, link, snapshot). */
    private fun linkAndSnapshotOfOneDiagram(state: AppState): Triple<String, String, String> {
        val id = state.seq3Sessions.begin("log", setOf(1, 2))!!
        waitUntil { state.seq3Sessions.sessions.single { it.id == id }.generating.not() }
        val linkedBlockId = assertNotNull(state.seq3Sessions.attachLiveLink(id))
        val snapshotBlockId = assertNotNull(state.seq3Sessions.attachSnapshot(id))
        return Triple(id, linkedBlockId, snapshotBlockId)
    }

    @Test
    fun openingTheLiveLinkAfterASnapshotLeavesTheSnapshotAlone() {
        val state = newState()
        try {
            val (id, linkedBlockId, snapshotBlockId) = linkAndSnapshotOfOneDiagram(state)
            assertEquals(id, state.seq3Sessions.beginEdit("log", linkedBlockId))
            assertEquals(id, state.seq3Sessions.beginEdit("log", snapshotBlockId))
            assertTrue(state.seq3Sessions.canUpdateNote(id), "the snapshot is the open note and can be updated")
            val snapshotText = noteText(state, snapshotBlockId)

            assertEquals(id, state.seq3Sessions.beginEdit("log", linkedBlockId))
            assertEquals(linkedBlockId, state.seq3Sessions.sessions.single { it.id == id }.confirmedBlockId)
            state.seq3Sessions.updateTitle(id, "Edited from the live link")
            state.seq3Sessions.flush(id)

            assertFalse(state.seq3Sessions.canUpdateNote(id), "a live link follows edits by itself")
            assertNull(state.seq3Sessions.updateNote(id))
            assertEquals(snapshotText, noteText(state, snapshotBlockId))
            assertEquals("Edited from the live link", assertNotNull(parseSeq3Note(noteText(state, linkedBlockId))).document.title)
        } finally {
            state.close()
        }
    }

    @Test
    fun importingAHandEditedLiveLinkRepairsItWhileTheSessionPointsAtTheSnapshot() {
        val state = newState()
        try {
            val (id, linkedBlockId, snapshotBlockId) = linkAndSnapshotOfOneDiagram(state)
            val linked = noteText(state, linkedBlockId)
            val drifted = linked.replaceFirst("@startuml\n", "@startuml\n\n")
            assertNotEquals(linked, drifted, "test setup: the hand edit must change the text")
            state.updateBlock("log", linkedBlockId, drifted)
            assertEquals(id, state.seq3Sessions.beginEdit("log", snapshotBlockId))
            val snapshotText = noteText(state, snapshotBlockId)
            val parsed = assertNotNull(parseSeq3Note(drifted))
            assertFalse(parsed.sourceHashMatches)

            // The notes panel imports the block its button belongs to, without opening it first.
            assertIs<Seq3SourceImportResult.Success>(
                state.seq3Sessions.importSource(id, parsed.source, parsed.dialect, linkedBlockId = linkedBlockId),
            )

            assertTrue(assertNotNull(parseSeq3Note(noteText(state, linkedBlockId))).sourceHashMatches)
            state.seq3Sessions.updateTitle(id, "Synced again")
            state.seq3Sessions.flush(id)
            assertEquals("Synced again", assertNotNull(parseSeq3Note(noteText(state, linkedBlockId))).document.title)
            assertEquals(snapshotText, noteText(state, snapshotBlockId))
        } finally {
            state.close()
        }
    }
}
