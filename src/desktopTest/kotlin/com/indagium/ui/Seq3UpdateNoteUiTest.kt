package com.indagium.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.indagium.diagram3.Seq3Command
import com.indagium.diagram3.Seq3Lifeline
import com.indagium.diagram3.parseSeq3Note
import com.indagium.model.AnnBlock
import com.indagium.openAsPlainDiagramNote
import com.indagium.testing.setTestsViewport
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** "Update note" in the diagram workspace's header: offered for a diagram opened from a note, and only then. */
class Seq3UpdateNoteUiTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var root: File
    private lateinit var state: AppState

    @After
    fun tearDown() {
        if (::state.isInitialized) state.seq3Sessions.sessions.toList().forEach { state.seq3Sessions.close(it.id) }
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test
    fun updateNoteWritesTheEditedDiagramIntoTheNoteItWasOpenedFrom() {
        val (sessionId, blockId) = newState("update-note").openAsPlainDiagramNote(diagram(), TAB)
        showWorkspace(sessionId, WIDE_DP)
        addLifeline(sessionId, "b")
        rule.waitForIdle()
        assertEquals(listOf("a"), noteLifelines(blockId), "editing alone leaves the note as it was")

        // Bounds, not assertIsDisplayed: that one clips to the test window's default size, which is narrower than WIDE_DP.
        assertTrue(rule.onNodeWithTag("seq3-update-note").getUnclippedBoundsInRoot().right <= WIDE_DP.dp, "the header has room for the button")
        rule.onNodeWithTag("seq3-update-note").performClick()
        rule.waitForIdle()

        assertEquals(listOf("a", "b"), noteLifelines(blockId))
        assertEquals(1, noteBlocks().size, "the note is rewritten, not added again")
    }

    @Test
    fun aNarrowHeaderOffersUpdateNoteInItsMenu() {
        val (sessionId, blockId) = newState("update-note-narrow").openAsPlainDiagramNote(diagram(), TAB)
        showWorkspace(sessionId, NARROW_DP)
        addLifeline(sessionId, "b")
        rule.waitForIdle()
        rule.onNodeWithTag("seq3-update-note").assertDoesNotExist()

        rule.onNodeWithTag("seq3-header-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Update note", useUnmergedTree = true).performClick()
        rule.waitForIdle()

        assertEquals(listOf("a", "b"), noteLifelines(blockId))
    }

    @Test
    fun updateNoteIsAbsentForALiveLinkedDiagram() {
        newState("update-note-linked")
        val sessionId = diagram()
        assertNotNull(state.seq3Sessions.attachLiveLink(sessionId))
        showWorkspace(sessionId, WIDE_DP)

        rule.onNodeWithTag("seq3-update-note").assertDoesNotExist()
        rule.onNodeWithText("Update note", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun updateNoteIsAbsentForADiagramWithoutANote() {
        newState("update-note-none")
        showWorkspace(diagram(), WIDE_DP)

        rule.onNodeWithTag("seq3-update-note").assertDoesNotExist()
        rule.onNodeWithText("Update note", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun newState(name: String): AppState {
        root = createTempDirectory("$name-ui").toFile()
        val tab = mkTab(TAB, "$TAB.log", emptyList())
        state = AppState(
            File(root, "state.cache"),
            notesDir = File(root, "notes"),
            diagramLibraryStore = DiagramLibraryStore(File(root, "library.cache")),
        ).also {
            it.tabs = listOf(tab)
            it.activateTab(tab.id)
        }
        return state
    }

    /** A new diagram with one lifeline. */
    private fun diagram(): String {
        val id = requireNotNull(state.seq3Sessions.beginEmpty(TAB))
        addLifeline(id, "a")
        return id
    }

    private fun addLifeline(sessionId: String, name: String) {
        state.seq3Sessions.applyCommand(sessionId, Seq3Command.AddLifeline(Seq3Lifeline(name, name, setOf(name), 0)))
    }

    private fun noteBlocks(): List<AnnBlock> = requireNotNull(state.tab(TAB)).annotations.blocks

    private fun noteLifelines(blockId: String): List<String> {
        val block = noteBlocks().single { it.id == blockId } as AnnBlock.Note
        return assertNotNull(parseSeq3Note(block.text)).document.lifelines.map { it.id }
    }

    private fun showWorkspace(sessionId: String, width: Int) {
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides LIGHT_THEME) {
                Box(Modifier.fillMaxSize()) {
                    Seq3Workspace(state, sessionId)
                }
            }
        }
        rule.setTestsViewport(width, HEIGHT_DP)
        rule.waitForIdle()
    }

    private companion object {
        const val TAB = "log"
        const val WIDE_DP = 1280
        const val NARROW_DP = 520
        const val HEIGHT_DP = 900
    }
}
