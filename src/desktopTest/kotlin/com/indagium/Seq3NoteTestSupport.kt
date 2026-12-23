package com.indagium

import com.indagium.diagram3.encodeSeq3Note
import com.indagium.ui.AppState
import com.indagium.ui.DiagramLibraryStore
import com.indagium.ui.Seq3Session
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * Adds the diagram of session [sessionId] to the notes of [tabId] as a plain diagram note (no attachment metadata): the form a
 * note opened and rewritten by "Update note" may have. Returns the new block's id.
 */
internal fun AppState.addPlainDiagramNote(sessionId: String, tabId: String): String {
    val session = seq3Sessions.sessions.single { it.id == sessionId }
    val exportMode = session.exportMode ?: settings.diagramDefaultExportMode
    val text = encodeSeq3Note(session.document, session.dialect, exportMode = exportMode)
    return requireNotNull(addNoteBlock(tabId, text)) { "the diagram note was not added to $tabId" }
}

/**
 * [addPlainDiagramNote], then closes that session and opens the note in the workspace, so the returned session points at the
 * note's block. Returns (session id, block id).
 */
internal fun AppState.openAsPlainDiagramNote(sessionId: String, tabId: String): Pair<String, String> {
    val blockId = addPlainDiagramNote(sessionId, tabId)
    seq3Sessions.close(sessionId)
    return requireNotNull(seq3Sessions.beginEdit(tabId, blockId)) { "the diagram note did not open" } to blockId
}

/** A session of its own on [clock], with its own library: the default one is a file every test run shares, and it fills up. */
internal fun seq3SessionOnClock(state: AppState, clock: () -> Long): Seq3Session {
    val library = File(createTempDirectory("indagium-seq3-clock").toFile(), "library.cache")
    return Seq3Session(state, clock = clock, libraryStore = DiagramLibraryStore(library))
}
