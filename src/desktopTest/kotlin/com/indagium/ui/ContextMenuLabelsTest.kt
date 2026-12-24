@file:OptIn(ExperimentalTestApi::class)

package com.indagium.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The log row menu: no label loses its descenders or a letter, and no divider hangs below the last block. */
class ContextMenuLabelsTest {
    @Test
    fun buttonLabelsKeepTheirFullHeightWhenTheTextIsTallerThanTheButtonLeaves() = runComposeUiTest {
        // Scaled text stands in for a tall interface font such as Noto Sans on Linux.
        showMenuRows(fontScale = 1.2f)
        listOf("Ask AI", "Copy", "Include", "Exclude", "To start", "To End", "Show map").forEach { label ->
            val layout = layoutOf(label)
            assertTrue(layout.multiParagraph.height <= layout.size.height, "'$label' is cut off at the bottom")
        }
    }

    @Test
    fun highlightKeepsItsLastLetterWithSlightlyLargerText() = runComposeUiTest {
        showMenuRows(fontScale = 1.1f)
        val layout = layoutOf("Highlight")
        assertEquals("Highlight".length, layout.getLineEnd(0))
        assertFalse(layout.hasVisualOverflow)
    }

    @Test
    fun trailingDividersAreDroppedAndTheOthersKept() {
        val action = CtxMenuEntry.ActionHeader("Add annotation") {}
        val divider = CtxMenuEntry.Divider
        assertEquals(listOf(action, divider, action), listOf(action, divider, action, divider).withoutTrailingDividers())
        assertEquals(listOf(action, divider, action), listOf(action, divider, action).withoutTrailingDividers())
        assertEquals(emptyList(), listOf<CtxMenuEntry>(divider).withoutTrailingDividers())
    }

    private fun ComposeUiTest.showMenuRows(fontScale: Float) = setContent {
        CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
            Box(Modifier.width(276.dp)) {
                Column {
                    CtxSelectionActions(
                        onAskAi = {}, onCopy = {}, onHighlight = {}, onHighlightColor = {},
                        highlightAutoColor = Color.Yellow, preferPickerLeft = false,
                    )
                    TagRow()
                    CtxCollapseActions(onToStart = {}, onToEnd = {})
                    CtxProcessActions(onShowMap = {}, processLabel = "pid 712")
                }
            }
        }
    }

    @Composable
    private fun TagRow() = CtxTagActions(
        onInclude = {}, onExclude = {}, onHighlight = {}, onHighlightColor = {},
        highlightAutoColor = Color.Yellow, preferPickerLeft = false,
    )

    private fun ComposeUiTest.layoutOf(label: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val node = onAllNodes(hasText(label), useUnmergedTree = true).fetchSemanticsNodes().first()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
        return results.single()
    }
}
