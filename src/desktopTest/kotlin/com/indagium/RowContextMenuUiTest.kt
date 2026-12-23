package com.indagium

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.indagium.model.CtxMenuState
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.ui.App
import com.indagium.ui.AppState
import com.indagium.ui.LICENSE_VERSION
import com.indagium.ui.mkTab
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val WINDOW_WIDTH = 1200
private const val WINDOW_HEIGHT = 900

/** The row context menu as [App] builds it: an action that no menu entry calls is invisible to the AppState tests. */
@OptIn(ExperimentalTestApi::class)
class RowContextMenuUiTest {
    private val state = AppState()

    @AfterTest
    fun closeState() = state.close()

    private fun ComposeUiTest.openMenu(selection: String) {
        // The first-run dialogs cover the menu.
        state.updateSettings { it.copy(acceptedLicenseVersion = LICENSE_VERSION, setupAssistantDone = true) }
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message"))))
        state.activeTabId = "t1"
        state.addHl("t1", "full message", false, Color.Yellow)
        setContent { App(state) }
        waitForIdle()
        runOnIdle { state.ctx = CtxMenuState("t1", 1, 100f, 100f, selection) }
        waitForIdle()
    }

    @Test
    fun highlightedTextOffersRemoveHighlight() = runDesktopComposeUiTest(WINDOW_WIDTH, WINDOW_HEIGHT) {
        openMenu("full message")

        onNodeWithText("Remove highlight").performClick()
        waitForIdle()

        assertTrue(state.tabs.single().filter.highlighters.isEmpty())
        assertEquals(null, state.ctx)
    }

    @Test
    fun otherTextDoesNotOfferRemoveHighlight() = runDesktopComposeUiTest(WINDOW_WIDTH, WINDOW_HEIGHT) {
        openMenu("full")

        onNodeWithText("Hide messages like this").assertExists()
        assertEquals(0, onAllNodesWithText("Remove highlight").fetchSemanticsNodes().size)
    }
}
