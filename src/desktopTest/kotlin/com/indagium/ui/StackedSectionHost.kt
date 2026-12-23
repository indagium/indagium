package com.indagium.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.indagium.model.LogViewSectionId

/**
 * The filter sections one under another, each a header above its body, for tests of what is inside a section. It does what
 * [TiledSectionHost] does with a section's content and input chain without a tiling surface around it.
 */
internal object StackedSectionHost : SectionHost {
    override val visibleSections: Set<LogViewSectionId> = LOG_VIEW_FILTER_TILES.toSet()
    override val focusOwner: LogViewSectionId? = null

    @Composable
    override fun Section(id: LogViewSectionId, chrome: SectionChrome, content: @Composable () -> Unit) {
        chrome.modeTabs?.let { tabs -> UnderlineTabs(tabs.labels, tabs.selectedIndex, tabs.onSelect) }
        SectionHeader(chrome.title, chrome.trailing, onToggle = chrome.onToggle)
        Column(Modifier.fillMaxWidth().then(chrome.bodyModifier)) { content() }
    }
}
