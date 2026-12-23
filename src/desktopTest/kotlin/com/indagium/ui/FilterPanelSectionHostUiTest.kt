package com.indagium.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.indagium.model.Filter
import com.indagium.model.FilterMode
import com.indagium.model.LogAnalysis
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.LogTab
import com.indagium.model.LogViewSectionId
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Delegates drawing to [StackedSectionHost] and remembers which sections were emitted, in order. */
private class RecordingSectionHost : SectionHost by StackedSectionHost {
    val ids = mutableListOf<LogViewSectionId>()
    val chromes = mutableMapOf<LogViewSectionId, SectionChrome>()

    @Composable
    override fun Section(id: LogViewSectionId, chrome: SectionChrome, content: @Composable () -> Unit) {
        SideEffect {
            ids += id
            chromes[id] = chrome
        }
        StackedSectionHost.Section(id, chrome, content)
    }

    /** Emission order of one pass: first occurrences only, as recomposition repeats the calls. */
    fun emitted(): List<LogViewSectionId> = ids.distinct()
}

private const val PANEL_TEST_WIDTH_DP = 320
private const val PANEL_TEST_HEIGHT_DP = 1400

private val ALL_SECTIONS = listOf(
    LogViewSectionId.TAGS,
    LogViewSectionId.MESSAGE_RULES,
    LogViewSectionId.LOG_COMPOSITION,
    LogViewSectionId.HIGHLIGHTERS,
    LogViewSectionId.LOG_LEVEL,
    LogViewSectionId.SEQUENCES,
    LogViewSectionId.ISSUES,
    LogViewSectionId.SAVED_FILTERS,
)

@OptIn(ExperimentalTestApi::class)
class FilterPanelSectionHostUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun tabFor(mode: FilterMode, activeTags: Set<String>): LogTab {
        val log = listOf(
            LogEntry(1, "00:00:00", LogLevel.I, "Alpha", "alpha", pid = 100, tid = 1),
            LogEntry(2, "00:00:01", LogLevel.D, "Beta", "beta", pid = 100, tid = 1),
        )
        return LogTab(
            id = "filter-panel-section-host-ui",
            filename = "section-host.log",
            logData = log,
            rmap = log.associateBy(LogEntry::id),
            filter = Filter(mode = mode, activeTags = activeTags),
            analysis = LogAnalysis(tagCounts = log.groupingBy(LogEntry::tag).eachCount(), pending = false),
        )
    }

    private fun withPanel(
        mode: FilterMode = FilterMode.TAGS,
        filterBarVisible: Boolean = false,
        host: SectionHost = StackedSectionHost,
        activeTags: Set<String> = emptySet(),
        test: () -> Unit,
    ) {
        val directory = createTempDirectory("filter-panel-section-host-ui").toFile()
        val tab = tabFor(mode, activeTags)
        val state = AppState(
            autosaveFile = File(directory, "state.cache"),
            notesDir = File(directory, "notes"),
            archiveCacheDir = File(directory, "archives"),
            customCommandsDir = File(directory, "commands"),
            autoExportNotes = false,
        ).also { it.tabs = listOf(tab) }
        try {
            rule.setContent {
                CompositionLocalProvider(LocalTheme provides LIGHT_THEME) {
                    Column(Modifier.size(PANEL_TEST_WIDTH_DP.dp, PANEL_TEST_HEIGHT_DP.dp).verticalScroll(rememberScrollState())) {
                        BoundFilterPanel(state = state, tab = tab, filterBarVisible = filterBarVisible, host = host)
                    }
                }
            }
            rule.waitForIdle()
            test()
        } finally {
            state.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun emitsTheEightSectionsInPanelOrder() {
        val recording = RecordingSectionHost()
        withPanel(host = recording) {
            assertEquals(ALL_SECTIONS, recording.emitted())
        }
    }

    @Test
    fun tagsAndMessageRulesAreAbsentWhileTheHorizontalFilterBarIsVisible() {
        val recording = RecordingSectionHost()
        withPanel(filterBarVisible = true, host = recording) {
            assertEquals(ALL_SECTIONS - LogViewSectionId.TAGS - LogViewSectionId.MESSAGE_RULES, recording.emitted())
        }
    }

    @Test
    fun messageRulesAreAbsentInRegexMode() {
        val recording = RecordingSectionHost()
        withPanel(mode = FilterMode.KEYWORD, host = recording) {
            assertEquals(ALL_SECTIONS - LogViewSectionId.MESSAGE_RULES, recording.emitted())
            val tags = assertNotNull(recording.chromes[LogViewSectionId.TAGS])
            assertEquals(1, assertNotNull(tags.modeTabs).selectedIndex)
        }
    }

    @Test
    fun chromeCarriesTitlesAndTheModeSwitch() {
        val recording = RecordingSectionHost()
        withPanel(host = recording) {
            assertEquals(
                listOf("Tags", "Message rules", "Log composition", "Highlighters", "Log level", "Sequences", "Issues", "Saved filters"),
                ALL_SECTIONS.map { assertNotNull(recording.chromes[it]).title },
            )
            val tags = assertNotNull(recording.chromes[LogViewSectionId.TAGS])
            assertEquals(listOf("Tags", "Regex"), assertNotNull(tags.modeTabs).labels)
            assertEquals(0, tags.modeTabs.selectedIndex)
            assertTrue(ALL_SECTIONS.all { assertNotNull(recording.chromes[it]).bodyModifier != Modifier })
        }
    }

    @Test
    fun aFlexListOutsideAContentSizedTileIsCappedAtTheRowSetting() {
        // Where no tile is sized by its content a section's list is capped at the row setting (5 rows of 28 dp by default) and scrolls
        // inside; the section is not stretched to anything.
        val tags = (0 until 40).map { "Tag$it" }.toSet()
        withPanel(activeTags = tags) {
            val list = rule.onNodeWithTag("filter-tags-list").getBoundsInRoot()
            assertEquals(140f, list.height.value, 0.7f)
            // 40 chips are much more than that: the list scrolls (its content is taller than the box).
            assertTrue(rule.onNodeWithTag("filter-panel-tags-input").getBoundsInRoot().top >= list.bottom)
        }
    }

    @Test
    fun onlyLogLevelIsContentAndTheOtherFilterSectionsAreFlex() {
        assertEquals(TileBodySizing.CONTENT, filterTileSizing(LogViewSectionId.LOG_LEVEL))
        ALL_SECTIONS.filter { it != LogViewSectionId.LOG_LEVEL }.forEach { assertEquals(TileBodySizing.FLEX, filterTileSizing(it), "$it") }
    }
}
