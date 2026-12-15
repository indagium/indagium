package com.indagium.ui

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.indagium.utils.ZipLogCandidate
import com.indagium.utils.ZipLogCandidateKind
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EntryPickerDialogUiTest {
    @get:Rule val rule = createComposeRule()

    private var confirmed: List<String> = emptyList()

    private fun candidate(path: String, kind: ZipLogCandidateKind = ZipLogCandidateKind.LOGCAT) =
        ZipLogCandidate(path, path.substringAfterLast('/'), 10, kind)

    private fun show(candidates: List<ZipLogCandidate>, videos: List<ZipLogCandidate> = emptyList()) = rule.setContent {
        EntryPickerDialog("bugreport.zip", candidates, videos, onCancel = {}, onConfirm = { selected, _ -> confirmed = selected.map { it.entryPath } })
    }

    private fun SemanticsNodeInteraction.top(): Float = fetchSemanticsNode().positionInRoot.y

    @Test
    fun aBugReportWithThousandsOfTextFilesBuildsOnlyTheVisibleRows() {
        show(List(5_000) { candidate("proc/$it/status") })

        val built = rule.onAllNodesWithText("/status", substring = true).fetchSemanticsNodes().size
        assertTrue(built in 1..60, "built $built rows")

        rule.onNode(hasScrollToNodeAction() and hasAnyAncestor(hasTestTag(ENTRY_PICKER_LOGS_TAG)))
            .performScrollToNode(hasText("proc/4999/status"))
        rule.onNodeWithText("proc/4999/status").performClick()
        rule.onNodeWithText("Open selected").performClick()
        assertEquals(listOf("proc/4999/status"), confirmed)
    }

    @Test
    fun familiarLogNamesComeFirstAndTheSelectionOpensInArchiveOrder() {
        show(listOf(candidate("proc/1/status"), candidate("trace.out", ZipLogCandidateKind.DLT), candidate("main.log")))

        val tops = listOf("trace.out", "main.log", "proc/1/status").map { rule.onNodeWithText(it).top() }
        assertEquals(tops.sorted(), tops)

        rule.onNodeWithText("main.log").performClick()
        rule.onNodeWithText("proc/1/status").performClick()
        rule.onNodeWithText("Open selected").performClick()
        assertEquals(listOf("proc/1/status", "main.log"), confirmed)
    }

    @Test
    fun anArchiveThatHoldsTheSamePathTwiceStillOpens() {
        val video = candidate("screen.mp4", ZipLogCandidateKind.VIDEO)
        show(listOf(candidate("main.log"), candidate("main.log")), listOf(video, video))

        rule.onAllNodesWithText("main.log").assertCountEquals(2).onFirst().assertIsDisplayed()
        rule.onAllNodesWithText("screen.mp4").assertCountEquals(2)
    }
}
