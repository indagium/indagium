package com.indagium.ui

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.indagium.model.LogViewSectionId

// What the filter panel (and the highlighter section) hand to whoever lays their sections out. Every region of the panel is
// emitted through SectionHost.Section(id, chrome) { body }, and TiledSectionHost emits each Section as its own tile. The panel itself
// stays ONE composable, so its shared state, keyboard navigation and focus requesters stay in one place.

/** The Tags | Regex switch of the Tags section: a compact action in its tile header. */
internal class SectionModeTabs(
    val labels: List<String>,
    val selectedIndex: Int,
    val onSelect: (Int) -> Unit,
    // Shorter labels for a tile header too narrow for [labels] beside its own buttons; the full label is then the tooltip.
    val compactLabels: List<String>? = null,
)

/** The tab labels a tile header [headerWidthDp] wide can show beside its buttons: [SectionModeTabs.labels], or the compact ones. */
internal fun SectionModeTabs.labelsFor(headerWidthDp: Float): List<String> {
    val compact = compactLabels ?: return labels
    if (headerWidthDp <= 0f) return labels
    val needed = labels.sumOf { it.length * MODE_TAB_CHAR_DP + 2 * MODE_TAB_PADDING_DP.toDouble() }
    return if (headerWidthDp - TILE_HEADER_FIXED_PARTS_DP >= needed) labels else compact
}

/** Approximate width of one 11sp UI character in a mode tab, and the tab's side padding (TiledSectionHost). */
private const val MODE_TAB_CHAR_DP = 6.6
internal const val MODE_TAB_PADDING_DP = 8f

/** What a filter tile header needs besides its mode tabs: grip, icon, collapse and hide buttons and their gaps. */
private const val TILE_HEADER_FIXED_PARTS_DP = 130f

/**
 * The header of a section, as data. [title], [icon], [summary], [onToggle] and [trailing] are what a tile header shows; [onToggle] null
 * means the section cannot be collapsed. [bodyModifier] is the panel's keyboard/focus/drop input chain, which a host must apply to the
 * section's body.
 */
internal class SectionChrome(
    val title: String,
    val icon: ImageVector? = null,
    val summary: String? = null,
    val onToggle: (() -> Unit)? = null,
    val trailing: (@Composable RowScope.() -> Unit)? = null,
    val modeTabs: SectionModeTabs? = null,
    val bodyModifier: Modifier = Modifier,
)

internal interface SectionHost {
    /** The sections whose tiles are currently visible. */
    val visibleSections: Set<LogViewSectionId>

    /** The one tile whose body carries the panel's FocusRequester (a requester fits a single node); null when no tile can. */
    val focusOwner: LogViewSectionId?

    /**
     * Emits one section. A section's [content] decides for itself whether it is expanded (it draws nothing when collapsed): a host
     * composes it either way, which is what lets a collapsed tile keep its body composed.
     */
    @Composable
    fun Section(id: LogViewSectionId, chrome: SectionChrome, content: @Composable () -> Unit)
}
