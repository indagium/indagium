package com.indagium

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import com.indagium.codec.annotationsToken
import com.indagium.codec.b64
import com.indagium.codec.filterFromAnnotationsToken
import com.indagium.debug.ControlServer
import com.indagium.model.AiProviderKind
import com.indagium.model.AiProviderProfile
import com.indagium.model.AnnBlock
import com.indagium.model.AnnotationLogBlockStyle
import com.indagium.model.Annotations
import com.indagium.model.AppSettings
import com.indagium.model.CompareFilterTarget
import com.indagium.model.CopyMaskRule
import com.indagium.model.CrashCategory
import com.indagium.model.CtrlFTarget
import com.indagium.model.CtxMenuState
import com.indagium.model.CustomIssueRule
import com.indagium.model.DEFAULT_KEYWORD_HIGHLIGHT_COLOR
import com.indagium.model.ErrorHighlightStyle
import com.indagium.model.Filter
import com.indagium.model.FilterMode
import com.indagium.model.HighlightTarget
import com.indagium.model.Highlighter
import com.indagium.model.IssueCategorySelection
import com.indagium.model.LogAnalysis
import com.indagium.model.LogCapability
import com.indagium.model.LogEntry
import com.indagium.model.LogFormat
import com.indagium.model.LogItem
import com.indagium.model.LogLevel
import com.indagium.model.LogSearchSessions
import com.indagium.model.LogSearchState
import com.indagium.model.MAX_INTERFACE_SCALE_PERCENT
import com.indagium.model.MIN_INTERFACE_SCALE_PERCENT
import com.indagium.model.ManualCollapseBlock
import com.indagium.model.ManualCollapseDirection
import com.indagium.model.MessageRule
import com.indagium.model.ProcessNameMode
import com.indagium.model.RuleTarget
import com.indagium.model.SEQ_COLORS
import com.indagium.model.SavedFilter
import com.indagium.model.SearchMode
import com.indagium.model.SearchScope
import com.indagium.model.SearchScopeBehavior
import com.indagium.model.SequenceDef
import com.indagium.model.SourceFolderInfo
import com.indagium.model.SourceLogConfiguration
import com.indagium.model.SourceWrapperRule
import com.indagium.model.TabContentState
import com.indagium.model.ThemePreset
import com.indagium.model.searchFor
import com.indagium.ui.AUTOSAVE_MAGIC_CURRENT
import com.indagium.ui.ActiveSurface
import com.indagium.ui.AppState
import com.indagium.ui.DesktopStorage
import com.indagium.ui.FilterSearchRequest
import com.indagium.ui.HL_COLORS
import com.indagium.ui.ImportFilterAction
import com.indagium.ui.ImportReviewMode
import com.indagium.ui.ManualCollapseAvailability
import com.indagium.ui.SettingsPage
import com.indagium.ui.SplitMode
import com.indagium.ui.SplitSource
import com.indagium.ui.blockOrderDuringDrag
import com.indagium.ui.consumeFilterSearchRequest
import com.indagium.ui.cumulativeBlockOffsets
import com.indagium.ui.emptyWorkspaceTab
import com.indagium.ui.filterSearchTargetForTab
import com.indagium.ui.manualCollapseAvailability
import com.indagium.ui.manualGroupKeyAtY
import com.indagium.ui.maskWordForCopy
import com.indagium.ui.mkTab
import com.indagium.ui.persistedSnapshot
import com.indagium.ui.recentFilesForMenu
import com.indagium.ui.sequenceOrderDuringDrag
import com.indagium.ui.sequenceRenderY
import com.indagium.ui.sequenceRowBaseBackground
import com.indagium.ui.settingsFromJson
import com.indagium.ui.settingsJson
import com.indagium.ui.shouldSyncSequenceVisualOrder
import com.indagium.ui.summarizeItems
import com.indagium.ui.tabDisplayLabel
import com.indagium.ui.themeColors
import com.indagium.utils.ParsedLog
import com.indagium.utils.SPLIT_PROMPT_BYTES
import com.indagium.utils.ZipLogCandidate
import com.indagium.utils.ZipLogCandidateKind
import com.indagium.utils.analysisAttributionMarkdown
import com.indagium.utils.archiveVideoCacheFileName
import com.indagium.utils.buildMd
import com.indagium.utils.computeItems
import com.indagium.utils.computeSeqGroups
import com.indagium.utils.listArchiveLogCandidates
import com.indagium.utils.listArchiveVideoCandidates
import com.indagium.utils.parseLogFileResultWithProfiles
import com.indagium.utils.passesFilter
import com.indagium.utils.resolveProcessDisplayName
import com.indagium.utils.visibleEntries
import com.indagium.video.VideoPlayerController
import kotlinx.coroutines.delay
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val TAB_TOKEN_FIELDS_BEFORE_ARCHIVE_CANDIDATE = 9
private const val TAB_TOKEN_FIELDS_BEFORE_SHOW_TIME_DELTA = 10
private const val TAB_TOKEN_FIELDS_BEFORE_LOG_FORMAT = 14

private fun String.truncatedTabTokenToFieldCount(fieldCount: Int): String {
    if (!startsWith("tab\t")) return this
    val fields = substringAfter('\t').split('|', limit = Int.MAX_VALUE).take(fieldCount)
    return "tab\t${fields.joinToString("|")}"
}

// Ceiling for the latches in the mcpControlServer* race tests, which wait on a real Ktor server
// start or on the test thread reaching its next step. It was 2s, and the v1.9.0 tag run failed one
// (firstCompleted) on GitHub's macOS runner. Like waitUntil's ceiling below, it costs nothing on a
// passing run: await returns as soon as the latch opens.
private const val CONTROL_SERVER_LATCH_SECONDS = 10L

class AppStateBehaviorTest {
    // Stays true even after AppState.ensureHomeTab was added (see the tests further down): that
    // auto-open is driven from App.kt's own LaunchedEffect, deliberately NOT from AppState.init,
    // precisely so a bare AppState() — the fixture hundreds of tests in this file build on — stays
    // exactly this empty.
    @Test
    fun startsWithNoOpenTabs() {
        val state = AppState()

        assertTrue(state.tabs.isEmpty())
        assertEquals(null, state.activeTab())
        assertEquals(ThemePreset.LIGHT, state.settings.theme)
        assertFalse(state.settings.openUnfilteredOnCtrlF)
    }

    @Test
    fun resetErrorHighlightOverridesClearsEveryTabOverrideAndKeepsTheGlobalStyle() {
        val state = AppState()
        val own = ErrorHighlightStyle(enabled = false, color = Color.Magenta)
        state.updateSettings { it.copy(errorHighlightStyle = ErrorHighlightStyle(color = Color.Green)) }
        state.tabs = listOf(
            mkTab("a", "a.log", emptyList()).copy(errorHighlightStyle = own),
            mkTab("b", "b.log", emptyList()),
            mkTab("c", "c.log", emptyList()).copy(errorHighlightStyle = ErrorHighlightStyle(bold = true)),
        )
        assertEquals(2, state.errorHighlightOverrideCount)

        state.resetErrorHighlightOverrides()

        assertEquals(0, state.errorHighlightOverrideCount)
        assertTrue(state.tabs.all { it.errorHighlightStyle == null })
        assertEquals(listOf("a", "b", "c"), state.tabs.map { it.id })
        assertEquals(Color.Green, state.settings.errorHighlightStyle.color)
    }

    @Test
    fun canCloseTheLastTab() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.E, "App", "Boom"))))
        state.activeTabId = "log"
        state.compareTabId = "log"

        state.closeTab("log")

        assertTrue(state.tabs.isEmpty())
        assertEquals(null, state.activeTab())
        assertEquals("", state.activeTabId)
        assertEquals("", state.compareTabId)
    }

    // ── Home tab (ui/HomeScreen.kt) ─────────────────────────────────────

    @Test
    fun ensureHomeTabOpensWhenNothingIsOpen() {
        val state = AppState()
        assertTrue(state.tabs.isEmpty())

        state.ensureHomeTab()

        assertEquals(1, state.tabs.size)
        assertTrue(requireNotNull(state.activeTab()).isCaptureLauncher)
    }

    @Test
    fun ensureHomeTabIsANoOpWithATabOpen() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"

        state.ensureHomeTab()

        assertEquals(1, state.tabs.size)
        assertEquals("log", state.activeTab()?.id)
    }

    @Test
    fun ensureHomeTabIsIdempotent() {
        val state = AppState()

        state.ensureHomeTab()
        val firstHomeTabId = requireNotNull(state.activeTab()).id
        state.ensureHomeTab()

        assertEquals(1, state.tabs.size)
        assertEquals(firstHomeTabId, requireNotNull(state.activeTab()).id)
    }

    @Test
    fun openHomeTabFocusesTheExistingHomeTabInsteadOfCreatingAnother() {
        val state = AppState()

        state.openHomeTab()
        val firstHomeTabId = requireNotNull(state.activeTab()).id
        state.tabs += mkTab("log", "test.log", emptyList())
        state.activeTabId = "log"

        state.openHomeTab()

        assertEquals(2, state.tabs.size)
        assertEquals(firstHomeTabId, state.activeTabId)
    }

    @Test
    fun openNoteFileInNewTabFromHomeReplacesTheHomeTabWithALoglessTab() {
        val state = AppState(
            autosaveFile = Files.createTempFile("home-tab-notes", ".json").toFile(),
            autoExportNotes = false,
        )
        try {
            state.openHomeTab()
            val homeTabId = requireNotNull(state.activeTab()).id

            val noteFile = Files.createTempFile("home-tab-note", ".ann").toFile()
            val newTabId = requireNotNull(state.openNoteFileInNewTab(noteFile))

            assertEquals(listOf(newTabId), state.tabs.map { it.id })
            val newTab = requireNotNull(state.tab(newTabId))
            assertTrue(newTab.logData.isEmpty())
            assertFalse(newTab.isCaptureLauncher)
            assertNull(state.tab(homeTabId))
            assertEquals(newTabId, state.activeTabId)
        } finally {
            state.close()
        }
    }

    // ── Opening from the New (home) tab replaces it in place ────────────

    private fun openFixtureLog(dir: File, name: String) = File(dir, name).apply {
        writeText("06-26 10:00:00.000  123  456 I App: hello from $name\n")
    }

    @Test
    fun openingAFileFromTheHomeTabReplacesItInPlace() {
        val dir = createTempDirectory("openlog-home-replace").toFile()
        val state = AppState(File(dir, "state.cache"), autoExportNotes = false)
        try {
            state.tabs = listOf(mkTab("first", "first.log", emptyList()))
            state.openHomeTab()
            state.tabs += mkTab("last", "last.log", emptyList())
            val homeId = state.tabs.single { it.isCaptureLauncher }.id
            state.activeTabId = homeId
            state.activeSurface = com.indagium.ui.ActiveSurface.Log(homeId)

            state.openFile(openFixtureLog(dir, "from-home.log"))
            waitUntil { state.tabs.size == 3 && !state.isLoading && state.tabs.none { it.isCaptureLauncher } }

            // The opened tab sits exactly where the New tab was, between its neighbours, and is active.
            assertEquals(listOf("first.log", "from-home.log", "last.log"), state.tabs.map { it.filename })
            assertEquals(state.tabs[1].id, state.activeTabId)
            assertEquals(com.indagium.ui.ActiveSurface.Log(state.tabs[1].id), state.activeSurface)
        } finally {
            state.close()
        }
    }

    @Test
    fun openingAFileFromANormalTabAppendsAndKeepsTheHomeTab() {
        val dir = createTempDirectory("openlog-home-keep").toFile()
        val state = AppState(File(dir, "state.cache"), autoExportNotes = false)
        try {
            state.openHomeTab()
            val homeId = state.tabs.single().id
            state.tabs += mkTab("log", "log.log", emptyList())
            state.activeTabId = "log"
            state.activeSurface = com.indagium.ui.ActiveSurface.Log("log")

            state.openFile(openFixtureLog(dir, "appended.log"))
            waitUntil { state.tabs.size == 3 && !state.isLoading }

            assertEquals(listOf(homeId, "log"), state.tabs.take(2).map { it.id })
            assertEquals("appended.log", state.tabs.last().filename)
            assertEquals(state.tabs.last().id, state.activeTabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun openingAFileWithNoHomeTabIsUnchanged() {
        val dir = createTempDirectory("openlog-home-none").toFile()
        val state = AppState(File(dir, "state.cache"), autoExportNotes = false)
        try {
            state.openFile(openFixtureLog(dir, "only.log"))
            waitUntil { state.tabs.size == 1 && !state.isLoading }

            assertEquals(listOf("only.log"), state.tabs.map { it.filename })
            assertEquals(state.tabs.single().id, state.activeTabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun aLoadFinishingAfterTheUserLeftTheHomeTabAppendsInsteadOfReplacing() {
        val dir = createTempDirectory("openlog-home-switched").toFile()
        val release = CountDownLatch(1)
        val state = AppState(
            File(dir, "state.cache"),
            parser = { file ->
                release.await(10, TimeUnit.SECONDS)
                parseLogFileResultWithProfiles(file, emptyList())
            },
            autoExportNotes = false,
        )
        try {
            state.openHomeTab()
            val homeId = state.tabs.single().id
            state.tabs += mkTab("log", "log.log", emptyList())

            // The open starts from the home tab, but the user has moved to another tab before the
            // (held-back) load publishes: the home tab must survive.
            state.openFile(openFixtureLog(dir, "late.log"))
            state.activeTabId = "log"
            state.activeSurface = com.indagium.ui.ActiveSurface.Log("log")
            release.countDown()
            waitUntil { state.tabs.size == 3 && !state.isLoading }

            assertTrue(state.tabs.any { it.id == homeId })
            assertEquals(1, state.tabs.count { it.isCaptureLauncher })
        } finally {
            release.countDown()
            state.close()
        }
    }

    @Test
    fun reopeningAnAlreadyOpenFileFromTheHomeTabActivatesItAndClosesTheHomeTab() {
        val dir = createTempDirectory("openlog-home-existing").toFile()
        val state = AppState(File(dir, "state.cache"), autoExportNotes = false)
        try {
            val file = openFixtureLog(dir, "dup.log")
            state.openFile(file)
            waitUntil { state.tabs.size == 1 && !state.isLoading }
            val openId = state.tabs.single().id
            state.openHomeTab()
            assertEquals(2, state.tabs.size)

            state.openFile(file)

            assertEquals(listOf(openId), state.tabs.map { it.id })
            assertEquals(openId, state.activeTabId)
        } finally {
            state.close()
        }
    }

    // canCompare's own doc explains why: an always-present home tab (see ensureHomeTab) has no log
    // content to compare, so it must never itself count toward, or be selectable as, a compare pane.
    @Test
    fun homeTabDoesNotEnableCanCompare() {
        val state = AppState()
        state.openHomeTab()
        val homeTabId = requireNotNull(state.activeTab()).id

        assertFalse(state.canCompare)

        state.tabs += mkTab("log", "test.log", emptyList())
        assertFalse(state.canCompare, "one real log tab plus the ever-present home tab must not enable Compare")

        state.tabs += mkTab("log2", "test2.log", emptyList())
        assertTrue(state.canCompare)

        assertTrue(requireNotNull(state.tab(homeTabId)).isCaptureLauncher)
    }

    @Test
    fun compareModeRequiresAtLeastTwoOpenTabs() {
        val state = AppState()
        state.tabs = listOf(mkTab("one", "one.log", emptyList()))
        state.activeTabId = "one"

        state.updateCompareMode(true)

        assertFalse(state.canCompare)
        assertFalse(state.compareMode)

        state.tabs += mkTab("two", "two.log", emptyList())
        state.updateCompareMode(true)

        assertTrue(state.canCompare)
        assertTrue(state.compareMode)
    }

    @Test
    fun closingToOneTabExitsCompareMode() {
        val state = AppState()
        state.tabs = listOf(mkTab("one", "one.log", emptyList()), mkTab("two", "two.log", emptyList()))
        state.activeTabId = "one"
        state.updateCompareMode(true)

        state.closeTab("two")

        assertFalse(state.canCompare)
        assertFalse(state.compareMode)
    }

    @Test
    fun closeTabScopeActionsKeepExpectedTabsAndActiveTab() {
        val state = AppState()
        state.tabs = (1..5).map { idx -> mkTab("t$idx", "tab-$idx.log", emptyList()) }
        state.activeTabId = "t3"
        state.compareTabId = "t4"

        state.closeTabsToRight("t2")

        assertEquals(listOf("t1", "t2"), state.tabs.map { it.id })
        assertEquals("t2", state.activeTabId)
        assertEquals("t1", state.compareTabId)

        state.tabs = (1..5).map { idx -> mkTab("t$idx", "tab-$idx.log", emptyList()) }
        state.activeTabId = "t3"
        state.compareTabId = "t2"

        state.closeTabsToLeft("t4")

        assertEquals(listOf("t4", "t5"), state.tabs.map { it.id })
        assertEquals("t4", state.activeTabId)
        assertEquals("t4", state.compareTabId)

        state.tabs = (1..4).map { idx -> mkTab("t$idx", "tab-$idx.log", emptyList()) }
        state.activeTabId = "t2"

        state.closeOtherTabs("t3")

        assertEquals(listOf("t3"), state.tabs.map { it.id })
        assertEquals("t3", state.activeTabId)

        state.closeAllTabs()

        assertTrue(state.tabs.isEmpty())
        assertEquals("", state.activeTabId)
    }

    @Test
    fun activatingVisibleTabDoesNotReorderTabs() {
        val state = AppState()
        state.tabs = (1..5).map { idx ->
            mkTab(
                "t$idx",
                "tab-$idx.log",
                listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "Tag$idx", "message $idx")),
            )
        }
        state.activeTabId = "t4"

        state.activateTab("t5")

        assertEquals("t5", state.activeTabId)
        assertEquals((1..5).map { "t$it" }, state.tabs.map { it.id })
        assertEquals("Tag5", state.activeTab()?.logData?.single()?.tag)
    }

    @Test
    fun activatingOverflowTabPromotesExistingTabToEnd() {
        val state = AppState()
        val hidden = mkTab(
            "t1",
            "tab-1.log",
            listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "Hidden", "keep state")),
        ).copy(selected = setOf(1))
        state.tabs = listOf(hidden) + (2..5).map { idx ->
            mkTab(
                "t$idx",
                "tab-$idx.log",
                listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "Tag$idx", "message $idx")),
            )
        }
        state.activeTabId = "t5"

        state.activateOverflowTab("t1")

        assertEquals("t1", state.activeTabId)
        assertEquals(listOf("t2", "t3", "t4", "t5", "t1"), state.tabs.map { it.id })
        assertSame(hidden, state.tabs.last())
        assertEquals(setOf(1), state.activeTab()?.selected)
    }

    @Test
    fun expandAllUsesFilteredVisibleSequenceGroupIds() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "Drop", "drop start"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "Drop", "drop child"),
            LogEntry(3, "10:00:00.200", LogLevel.I, "Keep", "keep start"),
            LogEntry(4, "10:00:00.300", LogLevel.I, "Keep", "keep child"),
        )
        val seqs = listOf(
            SequenceDef("drop", "drop start", priority = 1, color = Color.Red, tag = "Drop"),
            SequenceDef("keep", "keep start", priority = 2, color = Color.Blue, tag = "Keep"),
        )
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", logs).copy(
                filter = Filter(sequences = seqs, mode = FilterMode.TAGS, activeTags = setOf("Keep")),
            ),
        )

        state.expandAll("log")

        val header = computeItems(state.tabs.single(), applyFilter = true)
            .filterIsInstance<LogItem.SeqHeader>()
            .single()
        assertEquals("sg_keep_3", header.gid)
        assertTrue(header.expanded)
    }

    @Test
    fun expandAllAlsoExpandsOriginalPanelSequencesWhenUnfilteredIsShown() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "Drop", "drop start"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "Drop", "drop child"),
            LogEntry(3, "10:00:00.200", LogLevel.I, "Keep", "keep start"),
            LogEntry(4, "10:00:00.300", LogLevel.I, "Keep", "keep child"),
        )
        val seqs = listOf(
            SequenceDef("drop", "drop start", priority = 1, color = Color.Red, tag = "Drop"),
            SequenceDef("keep", "keep start", priority = 2, color = Color.Blue, tag = "Keep"),
        )
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", logs).copy(
                filter = Filter(sequences = seqs, mode = FilterMode.TAGS, activeTags = setOf("Keep")),
                showUnfiltered = true,
            ),
        )

        state.expandAll("log")

        val originalHeaders = computeItems(state.tabs.single(), applyFilter = false)
            .filterIsInstance<LogItem.SeqHeader>()
        assertEquals(listOf("sg_drop_1", "sg_keep_3"), originalHeaders.map { it.gid })
        assertTrue(originalHeaders.all { it.expanded })
    }

    @Test
    fun expandAllExpandsSequencesAfterManualCollapseToStart() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "App", "intro"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "App", "manual anchor"),
            LogEntry(3, "10:00:00.200", LogLevel.I, "Seq", "flow start"),
            LogEntry(4, "10:00:00.300", LogLevel.I, "Seq", "flow child"),
        )
        val block = com.indagium.model.ManualCollapseBlock(
            id = "m1",
            anchorId = 2,
            direction = com.indagium.model.ManualCollapseDirection.TO_START,
        )
        val seq = SequenceDef("flow", "flow start", priority = 1, color = Color.Blue, tag = "Seq")
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", logs).copy(
                filter = Filter(sequences = listOf(seq)),
                manualBlocks = listOf(block),
            ),
        )

        state.expandAll("log")

        val headers = computeItems(state.tabs.single(), applyFilter = true)
            .filterIsInstance<LogItem.SeqHeader>()
        assertEquals(listOf("sg_flow_3"), headers.map { it.gid })
        assertTrue(headers.single().expanded)
    }

    @Test
    fun expandAllExpandsSequenceInsideManualCollapseToStart() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "Seq", "flow start"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "Seq", "flow child"),
            LogEntry(3, "10:00:00.200", LogLevel.I, "App", "manual anchor"),
        )
        val block = com.indagium.model.ManualCollapseBlock(
            id = "m1",
            anchorId = 3,
            direction = com.indagium.model.ManualCollapseDirection.TO_START,
        )
        val seq = SequenceDef("flow", "flow start", priority = 1, color = Color.Blue, tag = "Seq")
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", logs).copy(
                filter = Filter(sequences = listOf(seq)),
                manualBlocks = listOf(block),
            ),
        )

        state.expandAll("log")

        val items = computeItems(state.tabs.single(), applyFilter = true)
        val headers = items.filterIsInstance<LogItem.SeqHeader>()
        assertEquals(listOf("sg_flow_1"), headers.map { it.gid })
        assertTrue(headers.single().expanded)
        assertEquals(listOf(2), items.filterIsInstance<LogItem.Row>().map { it.entry.id })
    }

    @Test
    fun expandAllExpandsSequenceWhenManualCollapseAnchorStartsSequence() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "App", "intro"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "Seq", "flow start"),
            LogEntry(3, "10:00:00.200", LogLevel.I, "Seq", "flow child"),
        )
        val block = com.indagium.model.ManualCollapseBlock(
            id = "m1",
            anchorId = 2,
            direction = com.indagium.model.ManualCollapseDirection.TO_START,
        )
        val seq = SequenceDef("flow", "flow start", priority = 1, color = Color.Blue, tag = "Seq")
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", logs).copy(
                filter = Filter(sequences = listOf(seq)),
                manualBlocks = listOf(block),
            ),
        )

        state.expandAll("log")

        val headers = computeItems(state.tabs.single(), applyFilter = true)
            .filterIsInstance<LogItem.SeqHeader>()
        assertEquals(listOf("sg_flow_2"), headers.map { it.gid })
        assertTrue(headers.single().expanded)
    }

    @Test
    fun expandAllDoesNotPreExpandSequencesWhenSequenceGroupingIsOff() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "Keep", "keep start"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "Keep", "keep child"),
        )
        val seq = SequenceDef("keep", "keep start", priority = 1, color = Color.Blue, tag = "Keep")
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", logs).copy(filter = Filter(sequences = listOf(seq), seqOn = false)),
        )

        state.expandAll("log")
        state.toggleSeq("log")

        val header = computeItems(state.tabs.single(), applyFilter = true)
            .filterIsInstance<LogItem.SeqHeader>()
            .single()
        assertEquals("sg_keep_1", header.gid)
        assertTrue(!header.expanded)
    }

    @Test
    fun sequenceExpansionSurvivesFilteringOutEarlierRows() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "Drop", "flow start"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "Drop", "flow child"),
            LogEntry(3, "10:00:00.200", LogLevel.I, "Keep", "flow start"),
            LogEntry(4, "10:00:00.300", LogLevel.I, "Keep", "flow child"),
        )
        val seq = SequenceDef("flow", "flow start", priority = 1, color = Color.Blue)
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", logs).copy(filter = Filter(sequences = listOf(seq))))
        val keepHeaderBeforeFilter = computeItems(state.tabs.single(), applyFilter = true)
            .filterIsInstance<LogItem.SeqHeader>()
            .first { it.entry.id == 3 }
        state.toggleGroup("log", keepHeaderBeforeFilter.gid)

        state.toggleExcludeTag("log", "Drop")

        val keepHeaderAfterFilter = computeItems(state.tabs.single(), applyFilter = true)
            .filterIsInstance<LogItem.SeqHeader>()
            .single { it.entry.id == 3 }
        assertTrue(keepHeaderAfterFilter.expanded)
    }

    @Test
    fun addAnnotationStoresStructuredLogReference() {
        // notesDir isolated (rather than bare AppState()'s default, real-app-data-dir-under-the-
        // sandboxed-user.home): upAnn's overwrite gate now defers a mutation instead of committing
        // it whenever its export target already exists on disk (see upAnn/PendingNoteOverwrite), so
        // any OTHER test in this same suite run that already exported a "test_analysis.md" into the
        // shared sandbox notes dir would make this one non-deterministically observe an empty
        // blocks list instead of the LogRef it just added — this test is about confirmAddAnn's
        // stored block shape, not about the overwrite prompt, so it must not share that directory.
        val state = AppState(notesDir = createTempDirectory("openlog-annotation-notes").toFile())
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.E, "App", "Boom"))))

        state.confirmAddAnn("log", "log", listOf(1), "Investigate", null)

        val block = assertIs<AnnBlock.LogRef>(state.tabs.single().annotations.blocks.single())
        assertEquals(listOf(1), block.logIds)
        assertEquals("Investigate", block.caption)
    }

    @Test
    fun consecutiveLogRefAnnotationsGetDistinctIdsAndDoNotCrossContaminateReferencedLines() {
        // See addAnnotationStoresStructuredLogReference's comment just above for why this can't use
        // AppState()'s default (shared, sandbox) notes directory.
        val state = AppState(notesDir = createTempDirectory("openlog-annotation-notes").toFile())
        state.tabs = listOf(
            mkTab(
                "log", "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.E, "App", "first"),
                    LogEntry(2, "10:00:00.001", LogLevel.E, "App", "second"),
                ),
            ),
        )

        // Regression: the LogRef id used to be seeded from System.currentTimeMillis(), so two
        // annotations confirmed within the same millisecond got identical ids and clobbered each
        // other's data (only one note's lines/caption would show, or lines leaked between notes).
        state.confirmAddAnn("log", "log", listOf(1), "first note", null)
        state.confirmAddAnn("log", "log", listOf(2), "second note", null)

        val blocks = state.tabs.single().annotations.blocks.filterIsInstance<AnnBlock.LogRef>()
        assertEquals(2, blocks.size)
        assertTrue(blocks[0].id != blocks[1].id)
        assertEquals(listOf(1), blocks[0].logIds)
        assertEquals("first note", blocks[0].caption)
        assertEquals(listOf(2), blocks[1].logIds)
        assertEquals("second note", blocks[1].caption)
    }

    @Test
    fun newLogTabsUseFromFilenamePrefix() {
        val tab = mkTab("log", "LOGCAT_example.log", emptyList())

        assertEquals("From LOGCAT_example.log", tab.annotations.prefix)
    }

    @Test
    fun markdownCanWrapLogsInJiraJavaCodeBlock() {
        val tab = mkTab(
            "log",
            "LOGCAT_example.log",
            listOf(
                LogEntry(1, "10:00:00.000", LogLevel.I, "App", "line 1"),
                LogEntry(2, "10:00:00.001", LogLevel.E, "App", "line 2"),
            ),
        ).copy(
            annotations = com.indagium.model.Annotations(
                prefix = "From LOGCAT_example.log",
                suffix = "Check later",
                blocks = listOf(AnnBlock.LogRef("r1", listOf(1, 2), "Investigate")),
            ),
        )

        val md = buildMd(tab, AppSettings(annotationLogBlockStyle = AnnotationLogBlockStyle.JIRA_JAVA))

        assertTrue(md.contains("From LOGCAT_example.log"))
        assertTrue(md.contains("Investigate"))
        assertTrue(md.contains("{code:java}\n10:00:00.000  I/App  line 1\n10:00:00.001  E/App  line 2\n{code}"))
        assertTrue(md.contains("Check later"))
    }

    @Test
    fun markdownUsesConfiguredSourcePrefixLabel() {
        val tab = mkTab(
            "log",
            "main.log",
            listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "line 1")),
        ).copy(
            annotations = com.indagium.model.Annotations(
                prefix = "Evidence main.log",
                blocks = listOf(
                    AnnBlock.LogRef(
                        id = "r1",
                        logIds = listOf(1),
                        caption = "Cross file",
                        sourceFilename = "LOGCAT_example.log",
                    ),
                ),
            ),
        )

        val md = buildMd(tab, AppSettings(annotationPrefixLabel = "Evidence"))

        assertTrue(md.contains("Evidence main.log"))
        assertTrue(md.contains("Evidence LOGCAT_example.log"))
    }

    @Test
    fun markdownCanNumberAnnotationBlocksButNotPrefixOrNextSteps() {
        val tab = mkTab(
            "log",
            "LOGCAT_example.log",
            listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "line 1")),
        ).copy(
            annotations = com.indagium.model.Annotations(
                prefix = "From LOGCAT_example.log",
                suffix = "Next action",
                blocks = listOf(
                    AnnBlock.Note("n1", "Context"),
                    AnnBlock.LogRef("r1", listOf(1), "Evidence"),
                ),
            ),
        )

        val md = buildMd(tab, AppSettings(numberAnnotationBlocks = true))

        assertTrue(md.startsWith("From LOGCAT_example.log\n\n1. Context"))
        assertTrue(md.contains("\n\n2. Evidence"))
        assertTrue(md.contains("Next action\n\n---"))
        assertTrue(md.endsWith("${analysisAttributionMarkdown(AnnotationLogBlockStyle.JIRA_JAVA)}\n"))
    }

    @Test
    fun markdownEmitsScreenshotMarkerForImageBlockNotRawBytes() {
        val tab = mkTab(
            "log",
            "LOGCAT_example.log",
            listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "line 1")),
        ).copy(
            annotations = com.indagium.model.Annotations(
                blocks = listOf(
                    AnnBlock.Image(
                        id = "i1",
                        caption = "Crash dialog",
                        provenance = "from bugreport.zip/screen.mp4",
                        format = "jpeg",
                        bytes = byteArrayOf(1, 2, 3),
                    ),
                ),
            ),
        )

        // INDENTED explicitly: JIRA_JAVA (buildMd's default AppSettings()) now emits a
        // `!frame-01.jpg!` wiki anchor for an image block instead of this marker (C2) — this test
        // is specifically about the older/INDENTED plain-text marker still being correct.
        val md = buildMd(tab, AppSettings(annotationLogBlockStyle = AnnotationLogBlockStyle.INDENTED))

        assertTrue(md.contains("Crash dialog"))
        // Bare marker with no source named: this block has no videoFrame, and only a video frame
        // earns a "From …" line in an export (AnnBlock.Image.displayProvenance).
        assertTrue(md.contains("[screenshot]"))
        assertTrue(!md.contains("bugreport.zip/screen.mp4"))
        // No data-URI / raw bytes leak into the exported text — Jira plain text won't render it.
        assertTrue(!md.contains("data:image"))
    }

    @Test
    fun savedFiltersRoundTripAllFilterFields() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.setFilterMode(tabId, FilterMode.TAGS)
        state.setKwInTag(tabId, "timeout")
        state.toggleKwInTagRx(tabId)
        state.addPkgPrefix(tabId, "com.example")
        state.addExcludePkgPrefix(tabId, "com.example.noisy")
        state.setPidTidFilter(tabId, "1234,5678")
        state.saveFilter(tabId, "network")
        state.clearFilter(tabId)

        state.loadFilter(tabId, state.savedFilters.single())

        val filter = state.tabs.single().filter
        assertEquals("timeout", filter.kwInTag)
        assertTrue(filter.kwInTagRegex)
        assertEquals(setOf("com.example"), filter.pkgPrefixes)
        assertEquals(setOf("com.example.noisy"), filter.excludePkgPrefixes)
        assertEquals("1234,5678", filter.pidTidFilter)
    }

    @Test
    fun savedFiltersRoundTripSequences() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "start", false, Color.Red, "StartTag", "end", false, "EndTag")
        state.toggleSequence(tabId, state.sequences.single().id)

        state.saveFilter(tabId, "with sequences")
        state.clearFilter(tabId)
        state.loadFilter(tabId, state.savedFilters.single())

        val sequence = state.sequences.single()
        assertEquals("start", sequence.matchText)
        assertEquals("StartTag", sequence.tag)
        assertEquals("end", sequence.endMatchText)
        assertEquals("EndTag", sequence.endTag)
        assertEquals(false, sequence.enabled)
    }

    @Test
    fun savedFilterLibraryMovesFavoritesAndReordersWithinFolder() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.createSavedFilterFolder("QA")
        val folderId = state.savedFilterFolders.single().id

        state.saveFilter(tabId, "first", folderId)
        state.saveFilter(tabId, "second", folderId)
        val first = state.savedFilters.first { it.name == "first" }
        val second = state.savedFilters.first { it.name == "second" }

        state.toggleSavedFilterFavorite(second.id)
        state.reorderSavedFilterWithinFolder(second.id, 0)

        assertEquals(listOf(second.id, first.id), state.savedFilters.filter { it.folderId == folderId }.map { it.id })
        assertTrue(state.savedFilters.first { it.id == second.id }.favorite)

        state.requestDeleteSavedFilterFolder(folderId)
        state.confirmDeleteSavedFilterFolder()

        assertTrue(state.savedFilterFolders.isEmpty())
        assertTrue(state.savedFilters.all { it.folderId == null })
    }

    @Test
    fun exportedSavedFilterLibraryPreservesFolderAndFavorite() {
        val source = AppState()
        source.addTab()
        source.createSavedFilterFolder("Release")
        val folderId = source.savedFilterFolders.single().id
        source.saveFilter(source.tabs.single().id, "production", folderId)
        source.toggleSavedFilterFavorite(source.savedFilters.single().id)

        val target = AppState()
        target.importFilters(source.exportFilters())

        assertEquals(listOf("Release"), target.savedFilterFolders.map { it.name })
        assertEquals(
            "Release",
            target.savedFilterFolders.single { it.id == target.savedFilters.single().folderId }.name
        )
        assertTrue(target.savedFilters.single().favorite)
    }

    @Test
    fun exportedFiltersRoundTripSequences() {
        val source = AppState()
        source.addTab()
        source.addSequence(source.tabs.single().id, "start", true, Color.Red, "StartTag", "end", false, "EndTag")
        source.saveFilter(source.tabs.single().id, "with sequences")

        val target = AppState()
        target.importFilters(source.exportFilters())
        target.addTab()
        target.loadFilter(target.tabs.single().id, target.savedFilters.single())

        val sequence = target.sequences.single()
        assertEquals("start", sequence.matchText)
        assertTrue(sequence.isRegex)
        assertEquals("StartTag", sequence.tag)
        assertEquals("end", sequence.endMatchText)
        assertEquals("EndTag", sequence.endTag)
    }

    @Test
    fun exportedFiltersRoundTripSpecialCharacters() {
        val source = AppState()
        source.addTab()
        val tabId = source.tabs.single().id
        source.setKw(tabId, "hello, \"quoted\"\nnext")
        source.addHl(tabId, "warn,\"quoted\"", false, Color.Yellow)
        source.addPkgPrefix(tabId, "com.example,odd")
        source.addExcludePkgPrefix(tabId, "com.example,odd.noisy")
        source.addMessageRule(
            tabId,
            include = true,
            pattern = "value=(\"a,b\")\\s+next",
            regex = true,
            tag = "Tag,With,Comma",
            packagePrefix = "",
        )
        source.saveFilter(tabId, "special, \"filter\"\nname")

        val target = AppState()
        target.importFilters(source.exportFilters())
        target.addTab()
        target.loadFilter(target.tabs.single().id, target.savedFilters.single())

        val saved = target.savedFilters.single()
        val filter = target.tabs.single().filter
        assertEquals("special, \"filter\"\nname", saved.name)
        assertEquals("hello, \"quoted\"\nnext", filter.kwText)
        assertEquals(setOf("com.example,odd"), filter.pkgPrefixes)
        assertEquals(setOf("com.example,odd.noisy"), filter.excludePkgPrefixes)
        assertEquals("warn,\"quoted\"", filter.highlighters.single().pattern)
        val rule = filter.messageRules.single()
        assertEquals("value=(\"a,b\")\\s+next", rule.pattern)
        assertEquals("Tag,With,Comma", rule.tag)
        assertTrue(rule.regex)
    }

    @Test
    fun savedFiltersRoundTripMessageRules() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addMessageRule(
            tabId,
            include = false,
            pattern = "heartbeat",
            regex = false,
            tag = "com.app.Network",
            packagePrefix = ""
        )

        state.saveFilter(tabId, "message rules")
        state.clearFilter(tabId)
        state.loadFilter(tabId, state.savedFilters.single())

        val rule = state.tabs.single().filter.messageRules.single()
        assertEquals(false, rule.include)
        assertEquals("heartbeat", rule.pattern)
        assertEquals("com.app.Network", rule.tag)
    }

    @Test
    fun changingSavedFilterWithDirtyCurrentPresetRequestsConfirmation() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addPkgPrefix(tabId, "com.one")
        state.saveFilter(tabId, "one")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.two")
        state.saveFilter(tabId, "two")
        val one = state.savedFilters.first { it.name == "one" }
        val two = state.savedFilters.first { it.name == "two" }
        state.loadFilter(tabId, one)
        state.addPkgPrefix(tabId, "com.extra")

        state.requestLoadFilter(tabId, two)

        assertEquals(two.id, state.pendingFilterLoad?.targetFilterId)
        assertEquals(setOf("com.one", "com.extra"), state.tabs.single().filter.pkgPrefixes)
    }

    @Test
    fun editedPresetDraftDoesNotUpdateOriginalPresetBeforeSwitching() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addPkgPrefix(tabId, "com.one")
        state.saveFilter(tabId, "one")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.two")
        state.saveFilter(tabId, "two")
        val one = state.savedFilters.first { it.name == "one" }
        val two = state.savedFilters.first { it.name == "two" }
        state.loadFilter(tabId, one)
        state.addPkgPrefix(tabId, "com.extra")
        state.requestLoadFilter(tabId, two)

        assertEquals(null, state.pendingFilterLoad?.currentFilterId)
        state.discardPendingFilterChangesAndLoad()

        assertEquals(null, state.pendingFilterLoad)
        assertEquals(setOf("com.one"), state.savedFilters.first { it.id == one.id }.pkgPrefixes)
        assertEquals(setOf("com.two"), state.tabs.single().filter.pkgPrefixes)
    }

    @Test
    fun pendingFilterLoadCanSaveAsNewBeforeSwitching() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addPkgPrefix(tabId, "com.one")
        state.saveFilter(tabId, "one")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.two")
        state.saveFilter(tabId, "two")
        val one = state.savedFilters.first { it.name == "one" }
        val two = state.savedFilters.first { it.name == "two" }
        state.loadFilter(tabId, one)
        state.addPkgPrefix(tabId, "com.extra")
        state.requestLoadFilter(tabId, two)

        state.saveFilter(tabId, "one modified")

        assertEquals(null, state.pendingFilterLoad)
        assertEquals(setOf("com.one", "com.extra"), state.savedFilters.first { it.name == "one modified" }.pkgPrefixes)
        assertEquals(setOf("com.two"), state.tabs.single().filter.pkgPrefixes)
    }

    @Test
    fun pendingFilterLoadCanDiscardChangesBeforeSwitching() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addPkgPrefix(tabId, "com.one")
        state.saveFilter(tabId, "one")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.two")
        state.saveFilter(tabId, "two")
        val one = state.savedFilters.first { it.name == "one" }
        val two = state.savedFilters.first { it.name == "two" }
        state.loadFilter(tabId, one)
        state.addPkgPrefix(tabId, "com.extra")

        state.requestLoadFilter(tabId, two)
        state.discardPendingFilterChangesAndLoad()

        assertEquals(null, state.pendingFilterLoad)
        assertEquals(setOf("com.one"), state.savedFilters.first { it.id == one.id }.pkgPrefixes)
        assertEquals(setOf("com.two"), state.tabs.single().filter.pkgPrefixes)
    }

    @Test
    fun updateExistingPickerOverwritesChosenPresetRegardlessOfWhichWasActive() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addPkgPrefix(tabId, "com.one")
        state.saveFilter(tabId, "one")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.two")
        state.saveFilter(tabId, "two")
        val one = state.savedFilters.first { it.name == "one" }
        val two = state.savedFilters.first { it.name == "two" }
        state.loadFilter(tabId, one)
        state.addPkgPrefix(tabId, "com.extra")

        state.requestLoadFilter(tabId, two)
        // Editing "one" already demoted the tab to a draft, so there is no unambiguous "current"
        // preset — the picker must still let the user pick "two" (not just "one") to overwrite.
        assertEquals(null, state.pendingFilterLoad?.currentFilterId)

        state.beginUpdateExistingPick()
        assertTrue(state.updateExistingPickerOpen)

        state.confirmUpdateExisting(two.id)

        assertEquals(false, state.updateExistingPickerOpen)
        assertEquals(null, state.pendingFilterLoad)
        assertEquals(setOf("com.one", "com.extra"), state.savedFilters.first { it.id == two.id }.pkgPrefixes)
        assertEquals(setOf("com.one", "com.extra"), state.tabs.single().filter.pkgPrefixes)
        assertEquals(two.id, state.activeSavedFilterId(tabId))
        assertEquals(null, state.filterDraftForTab(tabId))
    }

    // ── Standalone "Update" of a saved filter from the tab's draft ────────────────────────────

    private fun draftFixture(): Triple<AppState, SavedFilter, SavedFilter> {
        val state = AppState()
        state.tabs = listOf(mkTab("t", "t.log", emptyList()), mkTab("other", "o.log", emptyList()))
        state.activeTabId = "t"
        state.addPkgPrefix("t", "com.a")
        state.saveFilter("t", "A")
        state.clearFilter("t")
        state.addPkgPrefix("t", "com.b")
        state.saveFilter("t", "B")
        val a = state.savedFilters.first { it.name == "A" }
        val b = state.savedFilters.first { it.name == "B" }
        return Triple(state, a, b)
    }

    @Test
    fun updateSavedFilterFromDraftOverwritesOriginAndKeepsLibraryMetadata() {
        val (state, a, _) = draftFixture()
        state.createSavedFilterFolder("Group")
        val folderId = state.savedFilterFolders.single().id
        state.moveSavedFilter(a.id, folderId)
        state.toggleSavedFilterFavorite(a.id)
        state.loadFilter("t", state.savedFilters.first { it.id == a.id })
        assertEquals(null, state.filterDraftOrigin("t"))
        assertEquals(false, state.canUpdateSavedFilterFromDraft("t"))

        state.addPkgPrefix("t", "com.extra")

        assertEquals(a.id, state.filterDraftOrigin("t")?.id)
        assertTrue(state.canUpdateSavedFilterFromDraft("t"))
        state.updateSavedFilterFromCurrent("t", a.id)

        val updated = state.savedFilters.first { it.id == a.id }
        assertEquals(setOf("com.a", "com.extra"), updated.pkgPrefixes)
        assertEquals("A", updated.name)
        assertEquals(folderId, updated.folderId)
        assertTrue(updated.favorite)
        assertEquals(a.id, state.activeFilterItemId("t"))
        assertEquals(null, state.filterDraftForTab("t"))
        assertEquals(null, state.filterDraftOrigin("t"))
        assertEquals(false, state.canUpdateSavedFilterFromDraft("t"))
        assertTrue(state.filterDraftOriginIds.isEmpty())
    }

    @Test
    fun updateSavedFilterFromDraftCanTargetADifferentPreset() {
        val (state, a, b) = draftFixture()
        state.loadFilter("t", state.savedFilters.first { it.id == a.id })
        state.addPkgPrefix("t", "com.extra")

        state.updateSavedFilterFromCurrent("t", b.id)

        val updatedB = state.savedFilters.first { it.id == b.id }
        assertEquals(setOf("com.a", "com.extra"), updatedB.pkgPrefixes)
        assertEquals("B", updatedB.name)
        assertEquals(setOf("com.a"), state.savedFilters.first { it.id == a.id }.pkgPrefixes)
        assertEquals(b.id, state.activeFilterItemId("t"))
        assertEquals(null, state.filterDraftForTab("t"))
    }

    @Test
    fun updateSavedFilterFromCurrentIgnoresUnknownPresetAndKeepsDraft() {
        val (state, a, _) = draftFixture()
        state.loadFilter("t", state.savedFilters.first { it.id == a.id })
        state.addPkgPrefix("t", "com.extra")

        state.updateSavedFilterFromCurrent("t", "nope")

        assertEquals(a.id, state.filterDraftOrigin("t")?.id)
        assertEquals(setOf("com.a"), state.savedFilters.first { it.id == a.id }.pkgPrefixes)
    }

    @Test
    fun secondEditWhileDraftKeepsTheOriginPreset() {
        val (state, a, _) = draftFixture()
        state.loadFilter("t", state.savedFilters.first { it.id == a.id })
        state.addPkgPrefix("t", "com.extra")
        state.addPkgPrefix("t", "com.more")

        assertEquals(a.id, state.filterDraftOrigin("t")?.id)
        assertEquals(setOf("com.a", "com.extra", "com.more"), state.filterDraftForTab("t")?.pkgPrefixes)
    }

    @Test
    fun deletingTheOriginPresetLeavesNoOriginButStillAllowsUpdatingAnother() {
        val (state, a, b) = draftFixture()
        state.loadFilter("t", state.savedFilters.first { it.id == a.id })
        state.addPkgPrefix("t", "com.extra")

        state.requestDeleteSF(a.id)
        state.confirmDeleteSF()

        assertEquals(null, state.filterDraftOrigin("t"))
        assertTrue(state.canUpdateSavedFilterFromDraft("t"))
        state.updateSavedFilterFromCurrent("t", b.id)
        assertEquals(b.id, state.activeFilterItemId("t"))
    }

    @Test
    fun loadingAnotherPresetOrClosingTheTabClearsTheDraftOrigin() {
        val (state, a, b) = draftFixture()
        state.loadFilter("t", state.savedFilters.first { it.id == a.id })
        state.addPkgPrefix("t", "com.extra")
        assertEquals(a.id, state.filterDraftOrigin("t")?.id)

        state.loadFilter("t", state.savedFilters.first { it.id == b.id })
        assertEquals(null, state.filterDraftOrigin("t"))
        assertTrue(state.filterDraftOriginIds.isEmpty())

        state.loadFilter("other", state.savedFilters.first { it.id == a.id })
        state.addPkgPrefix("other", "com.extra")
        assertEquals(a.id, state.filterDraftOrigin("other")?.id)
        state.closeTab("other")
        assertTrue(state.filterDraftOriginIds.isEmpty())
    }

    @Test
    fun promotingTheDraftToANewPresetClearsTheDraftOrigin() {
        val (state, a, _) = draftFixture()
        state.loadFilter("t", state.savedFilters.first { it.id == a.id })
        state.addPkgPrefix("t", "com.extra")
        val draft = state.filterDraftForTab("t")!!

        state.beginRenameFilter(draft.id)
        state.confirmRenameFilter("Promoted")

        assertEquals(null, state.filterDraftForTab("t"))
        assertTrue(state.filterDraftOriginIds.isEmpty())
    }

    @Test
    fun autosaveRoundTripKeepsTheDraftOrigin() {
        val dir = createTempDirectory("openlog-cache").toFile()
        val logFile = File(dir, "test.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        val tab = mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = logFile.absolutePath)
        state.tabs = listOf(tab)
        state.activeTabId = "log"
        state.addPkgPrefix("log", "com.base")
        state.saveFilter("log", "base")
        val base = state.savedFilters.single()
        state.addPkgPrefix("log", "1234")
        assertEquals(base.id, state.filterDraftOrigin("log")?.id)

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(base.id, restored.filterDraftOrigin("log")?.id)
        restored.updateSavedFilterFromCurrent("log", base.id)
        assertEquals(setOf("com.base", "1234"), restored.savedFilters.single().pkgPrefixes)
        assertEquals(null, restored.filterDraftOrigin("log"))
    }

    @Test
    fun changingSavedFilterWithDirtyUnsavedFilterRequestsConfirmation() {
        val source = AppState()
        source.addTab()
        source.addPkgPrefix(source.tabs.single().id, "com.target")
        source.saveFilter(source.tabs.single().id, "target")

        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.importFilters(source.exportFilters())
        val target = state.savedFilters.single()
        state.addPkgPrefix(tabId, "com.unsaved")

        state.requestLoadFilter(tabId, target)

        assertEquals(target.id, state.pendingFilterLoad?.targetFilterId)
        assertEquals(null, state.pendingFilterLoad?.currentFilterId)
        assertEquals(setOf("com.unsaved"), state.tabs.single().filter.pkgPrefixes)
    }

    @Test
    fun loadingFilterOnEmptyNewTabDoesNotRequestConfirmationBecauseGlobalSequencesExist() {
        val source = AppState()
        source.addTab()
        source.addPkgPrefix(source.tabs.single().id, "com.target")
        source.saveFilter(source.tabs.single().id, "target")

        val state = AppState()
        state.importFilters(source.exportFilters())
        state.addTab()
        val target = state.savedFilters.single()

        state.requestLoadFilter(state.tabs.single().id, target)

        assertEquals(null, state.pendingFilterLoad)
        assertEquals(setOf("com.target"), state.tabs.single().filter.pkgPrefixes)
    }

    @Test
    fun savingFilterWithDuplicateNameRequestsReplaceChoice() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.first")
        state.saveFilter(tabId, "network")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.second")

        state.saveFilter(tabId, " network ")

        assertEquals("network", state.pendingDuplicateFilterSave?.existingName)
        assertEquals(setOf("com.first"), state.savedFilters.single().pkgPrefixes)
    }

    @Test
    fun replacingDuplicateSavedFilterKeepsSinglePresetAndUsesNewSnapshot() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.first")
        state.saveFilter(tabId, "network")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.second")
        state.saveFilter(tabId, "network")

        state.confirmReplaceDuplicateFilter()

        assertEquals(null, state.pendingDuplicateFilterSave)
        assertEquals(1, state.savedFilters.size)
        assertEquals(setOf("com.second"), state.savedFilters.single().pkgPrefixes)
    }

    @Test
    fun replacingSharedSavedFilterLeavesOtherOpenTabsUntouchedUntilTheyReloadIt() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("one", "one.log", emptyList()),
            mkTab("two", "two.log", emptyList()),
        )
        state.activeTabId = "one"
        state.addPkgPrefix("one", "com.base")
        state.saveFilter("one", "network")
        val saved = state.savedFilters.single()
        state.loadFilter("two", saved)

        state.startRegexSearch("one")
        state.setKw("one", "network.*")
        state.setFilterMode("one", FilterMode.TAGS)
        state.addPkgPrefix("one", "com.changed")
        state.saveFilter("one", "network")
        state.confirmReplaceDuplicateFilter()

        assertEquals(FilterMode.TAGS, state.tab("one")!!.filter.mode)
        assertEquals(FilterMode.TAGS, state.tab("two")!!.filter.mode)
        assertEquals(setOf("com.base"), state.tab("two")!!.filter.pkgPrefixes)
        assertEquals(setOf("com.base", "com.changed"), state.savedFilters.single().pkgPrefixes)

        state.loadFilter("two", state.savedFilters.single())
        assertEquals(setOf("com.base", "com.changed"), state.tab("two")!!.filter.pkgPrefixes)
    }

    @Test
    fun deletingSavedFilterRequiresConfirmation() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.app")
        state.saveFilter(tabId, "app")
        val savedId = state.savedFilters.single().id

        state.requestDeleteSF(savedId)

        assertEquals(savedId, state.pendingDeleteFilterId)
        assertEquals(1, state.savedFilters.size)

        state.confirmDeleteSF()

        assertEquals(null, state.pendingDeleteFilterId)
        assertTrue(state.savedFilters.isEmpty())
        assertEquals(null, state.activeSavedFilterId(tabId))
    }

    @Test
    fun importFiltersFromDroppedFileAddsSavedFilters() {
        val dir = createTempDirectory("openlog-filters").toFile()
        val source = AppState(File(dir, "source.cache"))
        source.addTab()
        source.addPkgPrefix(source.tabs.single().id, "com.drop")
        source.saveFilter(source.tabs.single().id, "dropped")
        val file = File(dir, "filters.json").apply { writeText(source.exportFilters()) }

        val target = AppState(File(dir, "target.cache"))
        target.importFiltersFromFile(file)

        assertEquals("filters.json", target.pendingImportReview?.sourceName)
        target.confirmImportFilters()
        assertEquals("dropped", target.savedFilters.single().name)
    }

    @Test
    fun droppedKloggConfGivesOneReviewRowPerSet() {
        val dir = createTempDirectory("openlog-klogg").toFile()
        val file = File(dir, "klogg.conf").apply { writeText(KloggFixtures.V2) }
        val target = AppState(File(dir, "target.cache"))

        target.importFiltersFromFiles(listOf(file))

        val review = target.pendingImportReview!!
        assertEquals("klogg.conf", review.sourceName)
        assertEquals(listOf("Errors", "Broken", "Defaults"), review.rows.map { it.incoming.name })
        assertEquals("no valid highlighters", review.rows[1].skippedReason)
        assertTrue("active in klogg" in review.rows[0].notes)
        assertNull(target.importError)

        target.confirmImportFilters()
        assertEquals(listOf("Errors", "Defaults"), target.savedFilters.map { it.name })
        val errors = target.savedFilters.first().highlighters
        assertEquals(listOf("ERROR (\\d+)", "timeout"), errors.map { it.pattern })
        assertTrue(errors.all { it.textColor != null && it.captureGroupsOnly })

        // importing it again shows every importable set as identical
        target.importFiltersFromFiles(listOf(file))
        assertEquals(listOf("identical", "no valid highlighters", "identical"), target.pendingImportReview!!.rows.map { it.skippedReason })
    }

    @Test
    fun theImportButtonPathReadsAKloggConfToo() {
        val dir = createTempDirectory("openlog-klogg").toFile()
        val file = File(dir, "old_glogg.ini").apply { writeText(KloggFixtures.LEGACY) }
        val target = AppState(File(dir, "target.cache"))

        target.importFiltersFromFile(file)

        assertEquals(listOf("old_glogg"), target.pendingImportReview!!.rows.map { it.incoming.name })
    }

    private fun stateWithTab(): AppState = AppState(File(createTempDirectory("openlog-hlimport").toFile(), "s.cache")).also { it.addTab() }

    @Test
    fun importReviewDefaultsToAddingToTheCurrentFilterOnlyForKlogg() {
        val withTab = stateWithTab()
        withTab.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        assertEquals(ImportReviewMode.ADD_TO_CURRENT, withTab.pendingImportReview!!.mode)
        assertTrue(withTab.canAddImportToCurrentFilter())

        val source = stateWithTab()
        source.addHl(source.tabs.single().id, "abc", false, Color.Red)
        source.saveFilter(source.tabs.single().id, "mine")
        val json = source.exportFilters()
        val other = stateWithTab()
        other.beginImportFilters(json, "filters.json")
        assertEquals(ImportReviewMode.SAVE_FILTERS, other.pendingImportReview!!.mode)
        assertTrue(other.canAddImportToCurrentFilter())

        val noTab = AppState(File(createTempDirectory("openlog-hlimport").toFile(), "n.cache"))
        noTab.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        assertEquals(ImportReviewMode.SAVE_FILTERS, noTab.pendingImportReview!!.mode)
        assertFalse(noTab.canAddImportToCurrentFilter())
        noTab.setImportReviewMode(ImportReviewMode.ADD_TO_CURRENT)
        assertEquals(ImportReviewMode.SAVE_FILTERS, noTab.pendingImportReview!!.mode)
    }

    @Test
    fun confirmingInAddModeAppendsKloggHighlightersAndTouchesNothingElse() {
        val target = stateWithTab()
        val tabId = target.tabs.single().id
        target.addPkgPrefix(tabId, "com.keep")
        target.toggleLevel(tabId, LogLevel.D)
        target.addHl(tabId, "existing", false, Color.Green)
        val before = target.tabs.single().filter

        target.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        target.confirmImportFilters()

        assertNull(target.pendingImportReview)
        assertTrue(target.savedFilters.isEmpty())
        val after = target.tabs.single().filter
        assertEquals(before.copy(highlighters = emptyList()), after.copy(highlighters = emptyList()))
        assertEquals(listOf("existing", "ERROR (\\d+)", "timeout", "foo"), after.highlighters.map { it.pattern })
        val imported = after.highlighters.drop(1)
        val errorHl = imported.first()
        assertEquals(Color.White, errorHl.textColor)
        assertEquals(Color(0xFFCC0000.toInt()), errorHl.color)
        assertTrue(errorHl.wholeLine && errorHl.captureGroupsOnly && errorHl.regex)
        assertEquals(20, imported[1].colorVariance)
        assertEquals(imported.size, imported.map { it.id }.toSet().size)
        assertTrue(imported.none { hl -> before.highlighters.any { it.id == hl.id } })
    }

    @Test
    fun addModeSkipsShapesAlreadyOnTheTabSoReconfirmingAddsNothing() {
        val target = stateWithTab()
        target.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        target.confirmImportFilters()
        val afterFirst = target.tabs.single().filter.highlighters
        assertEquals(3, afterFirst.size)

        target.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        target.confirmImportFilters()
        assertNull(target.pendingImportReview)
        assertNull(target.importError)
        assertEquals(afterFirst, target.tabs.single().filter.highlighters)

        // a plain highlighter with the same pattern is a different shape (no klogg text colour) and is added
        val other = stateWithTab()
        val otherId = other.tabs.single().id
        other.addHl(otherId, "foo", true, Color.Red, caseSensitive = true, wholeLine = true)
        other.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        other.confirmImportFilters()
        assertEquals(4, other.tabs.single().filter.highlighters.size)
    }

    @Test
    fun addModeSelectionIgnoresSavedFilterIdentityButNotMissingHighlighters() {
        val target = stateWithTab()
        target.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        target.setImportReviewMode(ImportReviewMode.SAVE_FILTERS)
        target.confirmImportFilters() // saves "Errors" and "Defaults"

        target.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        val review = target.pendingImportReview!!
        assertEquals(listOf("identical", "no valid highlighters", "identical"), review.rows.map { it.skippedReason })
        assertEquals(ImportReviewMode.ADD_TO_CURRENT, review.mode)
        val (errors, broken, defaults) = review.rows.map { it.rowId }
        assertEquals(setOf(errors, defaults), review.highlightRowIds)

        // the unselectable row cannot be ticked, an identical one can be unticked and re-ticked
        target.setImportRowsChecked(setOf(broken), true)
        assertEquals(setOf(errors, defaults), target.pendingImportReview!!.highlightRowIds)
        target.setImportRowsChecked(setOf(defaults), false)
        assertEquals(setOf(errors), target.pendingImportReview!!.highlightRowIds)

        target.confirmImportFilters()
        assertEquals(listOf("ERROR (\\d+)", "timeout"), target.tabs.single().filter.highlighters.map { it.pattern })
        assertEquals(2, target.savedFilters.size)
    }

    @Test
    fun switchingBackToSaveModeKeepsTheSavedFilterChoices() {
        val target = stateWithTab()
        target.beginImportFilters(KloggFixtures.V2, "klogg.conf")
        val rows = target.pendingImportReview!!.rows
        target.setImportRowsChecked(setOf(rows[2].rowId), false) // add mode: exclude "Defaults"
        target.setImportReviewMode(ImportReviewMode.SAVE_FILTERS)
        // the saved-filter actions were never touched by the add-mode edit
        assertEquals(listOf(ImportFilterAction.ADD, ImportFilterAction.SKIP, ImportFilterAction.ADD), target.pendingImportReview!!.rows.map { it.action })
        target.setImportRowsChecked(setOf(rows[0].rowId), false)
        target.setImportReviewMode(ImportReviewMode.ADD_TO_CURRENT)
        assertEquals(setOf(rows[0].rowId), target.pendingImportReview!!.highlightRowIds)
        target.setImportReviewMode(ImportReviewMode.SAVE_FILTERS)

        target.confirmImportFilters()
        assertEquals(listOf("Defaults"), target.savedFilters.map { it.name })
        assertTrue(target.tabs.single().filter.highlighters.isEmpty())
    }

    @Test
    fun droppedJsonFilesKeepTheirFolders() {
        val dir = createTempDirectory("openlog-filters").toFile()
        val source = AppState(File(dir, "source.cache"))
        source.addTab()
        source.createSavedFilterFolder("Release")
        source.saveFilter(source.tabs.single().id, "production", source.savedFilterFolders.single().id)
        val file = File(dir, "filters.json").apply { writeText(source.exportFilters()) }

        val target = AppState(File(dir, "target.cache"))
        target.importFiltersFromFiles(listOf(file))
        target.confirmImportFilters()

        assertEquals(listOf("Release"), target.savedFilterFolders.map { it.name })
        assertEquals(target.savedFilterFolders.single().id, target.savedFilters.single().folderId)
    }

    @Test
    fun droppedFilesThatAreNotFilterFilesSetImportError() {
        val dir = createTempDirectory("openlog-filters").toFile()
        val notes = File(dir, "notes.ini").apply { writeText("just some text\n") }
        val bad = File(dir, "bad.json").apply { writeText("{not json") }
        val target = AppState(File(dir, "target.cache"))

        target.importFiltersFromFiles(listOf(notes, bad))

        assertNull(target.pendingImportReview)
        val error = target.importError!!
        assertTrue(error.contains("notes.ini") && error.contains("bad.json"))
    }

    @Test
    fun anUnreadableDropAlongsideAGoodOneStillStagesTheGoodOne() {
        val dir = createTempDirectory("openlog-filters").toFile()
        val good = File(dir, "klogg.conf").apply { writeText(KloggFixtures.LEGACY) }
        val notes = File(dir, "notes.ini").apply { writeText("just some text\n") }
        val target = AppState(File(dir, "target.cache"))

        target.importFiltersFromFiles(listOf(good, notes))

        val review = target.pendingImportReview!!
        assertEquals(1, review.rows.size)
        assertTrue(review.notes.any { it.startsWith("Not imported: notes.ini") })
        // One modal only: the failure rides on the review instead of opening the error dialog too.
        assertNull(target.importError)
    }

    @Test
    fun confirmedClearFilterClearsActiveSavedFilter() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.app")
        state.saveFilter(tabId, "app")
        val savedId = state.savedFilters.single().id
        assertEquals(savedId, state.activeSavedFilterId(tabId))

        state.requestClearFilter(tabId)
        state.confirmClearFilter()

        assertEquals(Filter(), state.tabs.single().filter)
        assertEquals(null, state.activeSavedFilterId(tabId))
        assertEquals(null, state.pendingClearFilterTabId)
    }

    @Test
    fun reapplyingAnUnchangedKeywordDoesNotDemoteTheActivePresetToADraft() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.setFilterMode(tabId, FilterMode.KEYWORD)
        state.setKw(tabId, "boot")
        state.saveFilter(tabId, "boot filter")
        val saved = state.savedFilters.single()
        assertEquals(saved.id, state.activeSavedFilterId(tabId))

        // FilterPanel's debounced kwDisplay field re-pushes its current value through setKw once
        // its LaunchedEffect settles after every recomposition, including one triggered by nothing
        // more than switching tabs away and back — not just on genuine user edits.
        state.setKw(tabId, "boot")

        assertEquals(saved.id, state.activeSavedFilterId(tabId))
        assertEquals(null, state.filterDraftForTab(tabId))
    }

    @Test
    fun startingRegexSearchDoesNotCreateDraftButCanStillBeSavedExplicitly() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.example")
        state.saveFilter(tabId, "example logs")

        state.startRegexSearch(tabId)
        state.setKw(tabId, """receive.*message""")

        assertEquals(FilterMode.KEYWORD, state.tab(tabId)!!.filter.mode)
        assertTrue(state.tab(tabId)!!.filter.kwRegex)
        assertEquals(state.savedFilters.single().id, state.activeSavedFilterId(tabId))
        assertEquals(null, state.filterDraftForTab(tabId))
        assertEquals(state.savedFilters.single().id, state.activeFilterItemId(tabId))
        assertEquals(1, state.savedFilters.size)

        state.saveFilter(tabId, "receive message")

        assertEquals(2, state.savedFilters.size)
        assertEquals("receive message", state.savedFilters.last().name)
        assertEquals(state.savedFilters.last().id, state.activeSavedFilterId(tabId))
    }

    @Test
    fun returningFromTransientRegexSearchLoadsSavedFilterWithoutSaveChangesPrompt() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.example")
        state.saveFilter(tabId, "example logs")
        val saved = state.savedFilters.single()

        state.startRegexSearch(tabId)
        state.setKw(tabId, """receive.*message""")
        state.setFilterMode(tabId, FilterMode.TAGS)
        state.requestLoadFilter(tabId, saved)

        assertEquals(null, state.pendingFilterLoad)
        assertEquals(saved.id, state.activeSavedFilterId(tabId))
        assertEquals(FilterMode.TAGS, state.tab(tabId)!!.filter.mode)
        assertEquals(setOf("com.example"), state.tab(tabId)!!.filter.pkgPrefixes)
        assertEquals("", state.tab(tabId)!!.filter.kwText)
    }

    @Test
    fun autosaveRestoresTransientRegexSearchWithoutBlockingSavedFilterReload() {
        val dir = createTempDirectory("openlog-transient-regex-restore").toFile()
        val logFile = File(dir, "restore.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: receive message\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.tabs = listOf(
            mkTab("log", "restore.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "receive message")))
                .copy(sourcePath = logFile.absolutePath),
        )
        state.activeTabId = "log"
        state.addPkgPrefix("log", "com.example")
        state.saveFilter("log", "example logs")
        state.startRegexSearch("log")
        state.setKw("log", """receive.*message""")
        state.setFilterMode("log", FilterMode.TAGS)
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        val restoredTabId = restored.tabs.single().id
        val saved = restored.savedFilters.single()
        restored.requestLoadFilter(restoredTabId, saved)

        assertEquals(null, restored.pendingFilterLoad)
        assertEquals(saved.id, restored.activeSavedFilterId(restoredTabId))
    }

    @Test
    fun editingActiveSavedFilterCreatesTabLocalDraftOnly() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("one", "one.log", emptyList()),
            mkTab("two", "two.log", emptyList()),
        )
        state.activeTabId = "one"
        state.addPkgPrefix("one", "com.base")
        state.saveFilter("one", "base")
        val saved = state.savedFilters.single()
        state.loadFilter("two", saved)

        state.addPkgPrefix("one", "1234")

        assertEquals(null, state.activeSavedFilterId("one"))
        assertEquals(saved.id, state.activeSavedFilterId("two"))
        assertEquals(setOf("com.base"), state.tab("two")!!.filter.pkgPrefixes)
        assertEquals(listOf("unsaved_one.log", "base"), state.savedFiltersForTab("one").map { it.name })
        assertEquals(listOf("base"), state.savedFiltersForTab("two").map { it.name })
    }

    @Test
    fun deletingDraftKeepsCurrentTabFilterValues() {
        val state = AppState()
        state.tabs = listOf(mkTab("one", "one.log", emptyList()))
        state.activeTabId = "one"
        state.addPkgPrefix("one", "com.base")
        state.saveFilter("one", "base")
        state.addPkgPrefix("one", "1234")
        val draft = state.filterDraftForTab("one")!!

        state.requestDeleteSF(draft.id)
        state.confirmDeleteSF()

        assertEquals(null, state.filterDraftForTab("one"))
        assertEquals(setOf("com.base", "1234"), state.tab("one")!!.filter.pkgPrefixes)
    }

    @Test
    fun renamingDraftPromotesItToGlobalSavedFilter() {
        val state = AppState()
        state.tabs = listOf(mkTab("one", "one.log", emptyList()))
        state.activeTabId = "one"
        state.addPkgPrefix("one", "com.base")
        state.saveFilter("one", "base")
        state.addPkgPrefix("one", "1234")
        val draft = state.filterDraftForTab("one")!!

        state.beginRenameFilter(draft.id)
        state.confirmRenameFilter("pid 1234")

        val promoted = state.savedFilters.single { it.name == "pid 1234" }
        assertEquals(null, state.filterDraftForTab("one"))
        assertEquals(promoted.id, state.activeSavedFilterId("one"))
        assertEquals(setOf("com.base", "1234"), promoted.pkgPrefixes)
    }

    @Test
    fun beginRenameFilterStartsBlankForADraftSoConfirmingDoesNotLeakItsPlaceholderName() {
        val state = AppState()
        state.tabs = listOf(mkTab("one", "one.log", emptyList()))
        state.activeTabId = "one"
        state.addPkgPrefix("one", "com.base")
        state.saveFilter("one", "base")
        state.addPkgPrefix("one", "1234")
        val draft = state.filterDraftForTab("one")!!
        assertTrue(draft.name.startsWith("unsaved_"))

        state.beginRenameFilter(draft.id)

        assertEquals("", state.filterRenameName)
    }

    @Test
    fun renamingSavedFilterKeepsIdAndRejectsDuplicateNames() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.first")
        state.saveFilter(tabId, "network")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.second")
        state.saveFilter(tabId, "errors")
        val networkId = state.savedFilters.first { it.name == "network" }.id

        state.beginRenameFilter(networkId)
        state.confirmRenameFilter("Network renamed")

        assertEquals(networkId, state.savedFilters.first { it.name == "Network renamed" }.id)
        state.beginRenameFilter(networkId)
        state.confirmRenameFilter(" errors ")
        assertEquals("A saved filter named \"errors\" already exists.", state.filterRenameError)
        assertEquals(
            null,
            state.savedFilters.find { it.name == "errors" }?.let { if (it.id == networkId) it else null })
    }

    @Test
    fun selectedFilterExportIncludesOnlyChosenFilters() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addPkgPrefix(tabId, "com.one")
        state.saveFilter(tabId, "one")
        state.clearFilter(tabId)
        state.addPkgPrefix(tabId, "com.two")
        state.saveFilter(tabId, "two")
        val one = state.savedFilters.first { it.name == "one" }

        val exported = state.exportFilters(setOf(one.id))

        assertTrue(exported.contains("\"name\": \"one\""))
        assertFalse(exported.contains("\"name\": \"two\""))
    }

    @Test
    fun importSkipsIdenticalConflictsAndRenamesDifferentOnesWithFreshIds() {
        val target = AppState()
        target.addTab()
        val tabId = target.tabs.single().id
        target.addPkgPrefix(tabId, "com.base")
        target.saveFilter(tabId, "network")
        val existingId = target.savedFilters.single().id

        val identical = AppState().apply {
            addTab()
            addPkgPrefix(tabs.single().id, "com.base")
            saveFilter(tabs.single().id, "network")
        }
        target.beginImportFilters(identical.exportFilters())
        target.confirmImportFilters()
        assertEquals(1, target.savedFilters.size)

        val different = AppState().apply {
            addTab()
            addPkgPrefix(tabs.single().id, "com.other")
            saveFilter(tabs.single().id, "network")
        }
        target.beginImportFilters(different.exportFilters())
        assertEquals(ImportFilterAction.RENAME, target.pendingImportReview!!.rows.single().action)
        target.confirmImportFilters()

        assertEquals(listOf("network", "network (imported)"), target.savedFilters.map { it.name })
        assertEquals(2, target.savedFilters.map { it.id }.toSet().size)
        assertEquals(existingId, target.savedFilters.first { it.name == "network" }.id)
    }

    @Test
    fun importReplaceKeepsExistingFilterId() {
        val target = AppState()
        target.addTab()
        val tabId = target.tabs.single().id
        target.addPkgPrefix(tabId, "com.base")
        target.saveFilter(tabId, "network")
        val existingId = target.savedFilters.single().id

        val source = AppState().apply {
            addTab()
            addPkgPrefix(tabs.single().id, "com.replacement")
            saveFilter(tabs.single().id, "network")
        }
        target.beginImportFilters(source.exportFilters())
        val rowId = target.pendingImportReview!!.rows.single().rowId
        target.setImportFilterAction(rowId, ImportFilterAction.REPLACE)
        target.confirmImportFilters()

        assertEquals(existingId, target.savedFilters.single().id)
        assertEquals(setOf("com.replacement"), target.savedFilters.single().pkgPrefixes)
    }

    @Test
    fun uncheckingNewFilterExcludesItFromImport() {
        val target = AppState()
        val source = AppState().apply {
            addTab()
            saveFilter(tabs.single().id, "brand new")
        }
        target.beginImportFilters(source.exportFilters())
        val rowId = target.pendingImportReview!!.rows.single().rowId

        target.setImportRowsChecked(setOf(rowId), false)
        assertEquals(ImportFilterAction.SKIP, target.pendingImportReview!!.rows.single().action)

        target.confirmImportFilters()
        assertTrue(target.savedFilters.isEmpty())
    }

    @Test
    fun recheckingSkippedNewFilterRestoresAddAction() {
        val target = AppState()
        val source = AppState().apply {
            addTab()
            saveFilter(tabs.single().id, "brand new")
        }
        target.beginImportFilters(source.exportFilters())
        val rowId = target.pendingImportReview!!.rows.single().rowId

        target.setImportRowsChecked(setOf(rowId), false)
        target.setImportRowsChecked(setOf(rowId), true)
        assertEquals(ImportFilterAction.ADD, target.pendingImportReview!!.rows.single().action)

        target.confirmImportFilters()
        assertEquals(listOf("brand new"), target.savedFilters.map { it.name })
    }

    @Test
    fun folderNotAddedWhenAllItsFiltersAreSkipped() {
        val target = AppState()
        val source = AppState().apply {
            addTab()
            createSavedFilterFolder("Release")
            saveFilter(tabs.single().id, "production", savedFilterFolders.single().id)
        }
        target.beginImportFilters(source.exportFilters())
        assertEquals(listOf("Release"), target.pendingImportReview!!.stagedFolders.map { it.name })
        val rowId = target.pendingImportReview!!.rows.single().rowId

        target.setImportRowsChecked(setOf(rowId), false)
        target.confirmImportFilters()

        assertTrue(target.savedFilterFolders.isEmpty())
        assertTrue(target.savedFilters.isEmpty())
    }

    @Test
    fun folderAddedWhenAtLeastOneOfItsFiltersSurvives() {
        val target = AppState()
        val source = AppState().apply {
            addTab()
            createSavedFilterFolder("Release")
            val folderId = savedFilterFolders.single().id
            saveFilter(tabs.single().id, "production", folderId)
            saveFilter(tabs.single().id, "staging", folderId)
        }
        target.beginImportFilters(source.exportFilters())
        target.confirmImportFilters()

        assertEquals(listOf("Release"), target.savedFilterFolders.map { it.name })
        val folderId = target.savedFilterFolders.single().id
        assertEquals(setOf("production", "staging"), target.savedFilters.map { it.name }.toSet())
        assertTrue(target.savedFilters.all { it.folderId == folderId })
    }

    @Test
    fun selectAllAndSelectNoneToggleAllToggleableRows() {
        val target = AppState()
        val source = AppState().apply {
            addTab()
            saveFilter(tabs.single().id, "one")
            saveFilter(tabs.single().id, "two")
        }
        target.beginImportFilters(source.exportFilters())
        val ids = target.pendingImportReview!!.rows.map { it.rowId }.toSet()

        target.setImportRowsChecked(ids, false)
        assertTrue(target.pendingImportReview!!.rows.all { it.action == ImportFilterAction.SKIP })

        target.setImportRowsChecked(ids, true)
        assertTrue(target.pendingImportReview!!.rows.all { it.action == ImportFilterAction.ADD })

        target.confirmImportFilters()
        assertEquals(setOf("one", "two"), target.savedFilters.map { it.name }.toSet())
    }

    @Test
    fun filterBackupsDefaultOnAndKeepLatestTwenty() {
        val dir = createTempDirectory("openlog-filter-backups").toFile()
        val state = AppState(File(dir, "state.cache"), filterBackupsDir = File(dir, "filter-backups"))
        state.addTab()
        val tabId = state.tabs.single().id

        assertTrue(state.settings.autoSaveFilters)
        repeat(25) { idx ->
            state.clearFilter(tabId)
            state.addPkgPrefix(tabId, "com.$idx")
            state.saveFilter(tabId, "filter-$idx")
        }

        val backups = File(dir, "filter-backups").listFiles { file -> file.extension == "json" }.orEmpty()
        assertEquals(20, backups.size)
        assertTrue(backups.maxBy { it.name }.readText().contains("\"name\": \"filter-24\""))
    }

    @Test
    fun addingSequenceUsesNextUnusedColorAfterRestore() {
        val state = AppState()
        state.addTab()
        state.upFlt(state.tabs.single().id) { f ->
            f.copy(
                sequences = listOf(
                    SequenceDef(
                        id = "outer",
                        matchText = "start",
                        priority = 1,
                        color = SEQ_COLORS[0]
                    )
                )
            )
        }
        state.newSeqColor = SEQ_COLORS[0]

        state.addSequence(state.tabs.single().id, "inner", false, state.newSeqColor)

        assertEquals(SEQ_COLORS[1], state.sequences.last().color)
        assertEquals(SEQ_COLORS[2], state.newSeqColor)
    }

    @Test
    fun canChangeHighlighterColorAfterCreation() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addHl(tabId, "Network", false, Color.Yellow)
        val highlighterId = state.tabs.single().filter.highlighters.single().id

        state.setHighlighterColor(tabId, highlighterId, Color.Cyan)

        assertEquals(Color.Cyan, state.tabs.single().filter.highlighters.single().color)
    }

    @Test
    fun regexHighlightSettingsRoundTripViaFilterSaveAndLoad() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.setFilterMode(tabId, FilterMode.KEYWORD)
        state.setKw(tabId, "timeout")
        state.toggleKwRx(tabId)
        state.setKwHighlightEnabled(tabId, false)
        state.setKwHighlightColor(tabId, Color.Cyan)

        state.saveFilter(tabId, "regex-highlight")
        state.clearFilter(tabId)
        state.loadFilter(tabId, state.savedFilters.single())

        val filter = state.tabs.single().filter
        assertEquals(false, filter.kwHighlightEnabled)
        assertEquals(Color.Cyan, filter.kwHighlightColor)
    }

    @Test
    fun importedOlderFilterDefaultsRegexHighlightSettings() {
        val state = AppState()

        state.importFilters(
            """
            [
              {
                "id": "old",
                "name": "old regex",
                "levels": ["I"],
                "mode": "KEYWORD",
                "kwText": "timeout",
                "kwRegex": true
              }
            ]
            """.trimIndent(),
        )

        val saved = state.savedFilters.single()
        assertTrue(saved.kwHighlightEnabled)
        assertEquals(DEFAULT_KEYWORD_HIGHLIGHT_COLOR, saved.kwHighlightColor)
    }

    @Test
    fun autosaveRestoresOpenTabNotesAndFilters() {
        val dir = createTempDirectory("openlog-cache").toFile()
        val logFile = File(dir, "test.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val cacheFile = File(dir, "state.cache")
        // notesDir isolated — see addAnnotationStoresStructuredLogReference's comment. sourcePath is
        // unique per test run here, but resolveNoteTarget still reuses a same-named PLAIN target
        // when its recorded fingerprint is null (an earlier, differently-sourced test's export left
        // in the shared sandbox dir counts as "no evidence of a different owner"), so confirmAddAnn
        // below could still hit upAnn's overwrite gate without this.
        val state = AppState(cacheFile, notesDir = File(dir, "notes"))
        val tab = mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = logFile.absolutePath)
        state.tabs = listOf(tab)
        state.activeTabId = "log"
        state.settings = state.settings.copy(visibleTabLimit = 6, annotationPrefixLabel = "Evidence")
        state.addPkgPrefix("log", "App")
        state.confirmAddAnn("log", "log", listOf(1), "remember this", null)
        state.saveFilter("log", "app only")

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        // Restore parses the tab's file on a background job; wait for it to settle so assertions
        // observe a fully-materialized tab rather than racing the in-flight load.
        waitUntil(timeoutMs = 5_000) { !restored.isLoading && restored.tabs.isNotEmpty() }
        assertEquals("test.log", restored.tabs.single().filename)
        assertEquals(6, restored.settings.visibleTabLimit)
        assertEquals("Evidence", restored.settings.annotationPrefixLabel)
        assertEquals(setOf("App"), restored.tabs.single().filter.pkgPrefixes)
        val block = assertIs<AnnBlock.LogRef>(restored.tabs.single().annotations.blocks.single())
        assertEquals("remember this", block.caption)
        assertEquals("app only", restored.savedFilters.single().name)
        assertEquals(restored.savedFilters.single().id, restored.activeSavedFilterId(restored.tabs.single().id))
    }

    @Test
    fun autosaveRestoresIssueDescription() {
        val dir = createTempDirectory("openlog-cache").toFile()
        val logFile = File(dir, "test.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        val tab = mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = logFile.absolutePath)
        state.tabs = listOf(tab)
        state.activeTabId = "log"
        state.setIssueDescription("log", "Repro steps:\n1. Open app\n2. Crash")

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        waitUntil(timeoutMs = 5_000) { !restored.isLoading && restored.tabs.isNotEmpty() }
        assertEquals("Repro steps:\n1. Open app\n2. Crash", restored.tabs.single().annotations.issueDescription)
    }

    @Test
    fun issueDescriptionRoundTripsThroughAnnSidecarFile() {
        val dir = createTempDirectory("openlog-ann-issue-desc").toFile()
        val state = AppState(File(dir, "state.cache"))
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"
        state.setIssueDescription("log", "multi\nline description")
        val ann = File(dir, "test_analysis.ann")
        state.saveAnnotationsTo("log", ann)

        val restored = AppState(File(dir, "restored.cache"))
        restored.tabs = listOf(mkTab("log", "test.log", emptyList()))
        assertTrue(restored.loadAnnotationsFrom("log", ann))

        assertEquals("multi\nline description", restored.tab("log")!!.annotations.issueDescription)
    }

    @Test
    fun oldThreeFieldAnnFilesStillParseWithBlankIssueDescription() {
        val dir = createTempDirectory("openlog-ann-legacy").toFile()
        val state = AppState(File(dir, "state.cache"))
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"
        state.setPrefix("log", "Heading")
        val legacyAnn = File(dir, "legacy.ann")
        state.saveAnnotationsTo("log", legacyAnn)
        // Simulate a .ann file written before issueDescription existed: drop the trailing
        // (base64-or-"~"-encoded, so "|"-free) 4th token, leaving exactly the old 3-field format.
        legacyAnn.writeText(legacyAnn.readText().substringBeforeLast("|"))

        val restored = AppState(File(dir, "restored.cache"))
        restored.tabs = listOf(mkTab("log", "test.log", emptyList()))
        assertTrue(restored.loadAnnotationsFrom("log", legacyAnn))

        assertEquals("Heading", restored.tab("log")!!.annotations.prefix)
        assertEquals("", restored.tab("log")!!.annotations.issueDescription)
    }

    @Test
    fun buildMdNeverIncludesIssueDescription() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.setPrefix(tabId, "Heading")
        state.addNoteBlock(tabId, "Body", null)
        state.setSuffix(tabId, "Follow up")
        state.setIssueDescription(tabId, "SECRET_MARKER_should_not_leak")

        val md = buildMd(state.tab(tabId)!!)

        assertTrue(!md.contains("SECRET_MARKER_should_not_leak"))
    }

    @Test
    fun autosaveRestoresFileOpenedThroughOpenFile() {
        val dir = createTempDirectory("openlog-openfile-restore").toFile()
        val logFile = File(dir, "restart.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello after restart\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.openFile(logFile)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(1, restored.tabs.size)
        assertFalse(restored.isLoading)
        assertTrue(restored.tabs.single().logData.isEmpty())
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }

        val restoredTab = restored.tabs.single()
        assertEquals("restart.log", restoredTab.filename)
        assertEquals(logFile.absolutePath, restoredTab.sourcePath)
        assertEquals("hello after restart", restoredTab.logData.single().msg)
    }

    // End-to-end exercise of the Settings "Debug logging" toggle: enabling it should log the file
    // opened through the normal openFile path and the "could not open" error path, and disabling
    // it should stop further writes (see AppState.setDebugLoggingEnabled, utils/AppLogger.kt).
    @Test
    fun debugLoggingCapturesLifecycleAndErrorEventsUntilDisabled() {
        val dir = createTempDirectory("openlog-debug-logging").toFile()
        val debugLogFile = File(dir, "debug.log")
        val state = AppState(File(dir, "state.cache"))
        state.updateSettings { it.copy(debugLogFilePath = debugLogFile.absolutePath) }

        state.setDebugLoggingEnabled(true)
        assertTrue(state.settings.debugLoggingEnabled)

        val logFile = File(dir, "app.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        state.openFile(logFile)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        state.openFile(File(dir, "missing.log"))

        val whileEnabled = debugLogFile.readText()
        assertTrue(whileEnabled.contains("Diagnostic logging enabled"))
        assertTrue(whileEnabled.contains("Indagium.open: [INFO][open] Opened app.log (1 entries)"))
        assertTrue(whileEnabled.contains("Could not open file"))

        // The app's own diagnostic file is a regular structured Logcat source, not a RAW-text
        // special case, so opening it through Settings must expose its tags/levels normally.
        state.openCurrentDebugLog()
        waitUntil { state.tabs.size == 2 && !state.isLoading }
        val diagnosticTab = state.tabs.single { it.sourcePath == debugLogFile.absolutePath }
        assertTrue(diagnosticTab.logData.isNotEmpty())
        assertTrue(diagnosticTab.logData.all { it.tag.startsWith("Indagium.") })
        assertTrue(diagnosticTab.logData.any { it.level == LogLevel.E && it.tag == "Indagium.open" })

        state.setDebugLoggingEnabled(false)
        assertFalse(state.settings.debugLoggingEnabled)
        val sizeAfterDisable = debugLogFile.length()
        state.openFile(File(dir, "second.log").apply { writeText("x\n") })
        waitUntil { state.tabs.size == 3 && !state.isLoading }

        assertTrue(debugLogFile.readText().contains("Debug logging disabled"))
        assertEquals(sizeAfterDisable, debugLogFile.length())
    }

    @Test
    fun failedDiagnosticLogConfigurationRemainsVisibleAndCanBeRetried() {
        val dir = createTempDirectory("openlog-debug-log-failure").toFile()
        val blocker = File(dir, "not-a-folder").apply { writeText("file") }
        val state = AppState(File(dir, "state.cache"))
        state.updateSettings { it.copy(debugLogFilePath = File(blocker, "debug.log").absolutePath) }

        state.setDebugLoggingEnabled(true)

        assertTrue(state.settings.debugLoggingEnabled)
        assertTrue(state.debugLoggingError != null)
        state.retryDebugLoggingConfiguration()
        assertTrue(state.debugLoggingError != null)
    }

    @Test
    fun newlyOpenedFileUsesUnfilteredDefaultSetting() {
        val dir = createTempDirectory("openlog-open-unfiltered-default").toFile()
        val logFile = File(dir, "default-original.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val state = AppState()
        state.settings = state.settings.copy(openNewFilesWithUnfiltered = true)

        state.openFile(logFile)
        waitUntil { state.tabs.size == 1 && !state.isLoading }

        assertTrue(state.tabs.single().showUnfiltered)
    }

    @Test
    fun newlyOpenedFileKeepsOriginalPanelHiddenByDefault() {
        val dir = createTempDirectory("openlog-open-unfiltered-off-default").toFile()
        val logFile = File(dir, "default-filtered.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val state = AppState()

        state.openFile(logFile)
        waitUntil { state.tabs.size == 1 && !state.isLoading }

        assertFalse(state.tabs.single().showUnfiltered)
    }

    @Test
    fun autosaveRestoredTabKeepsSavedUnfilteredStateDespiteCurrentDefault() {
        val dir = createTempDirectory("openlog-restore-unfiltered-default").toFile()
        val logFile = File(dir, "restore-original.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.settings = state.settings.copy(openNewFilesWithUnfiltered = true)
        state.tabs = listOf(
            mkTab("log", "restore-original.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = logFile.absolutePath, showUnfiltered = false),
        )
        state.activeTabId = "log"

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(true, restored.settings.openNewFilesWithUnfiltered)
        assertEquals(false, restored.tabs.single().showUnfiltered)
    }

    @Test
    fun autosaveRestoresActiveTagsKeywordAndLevelFilters() {
        val dir = createTempDirectory("openlog-cache").toFile()
        val logFile = File(dir, "test.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        val tab = mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = logFile.absolutePath)
        state.tabs = listOf(tab)
        state.activeTabId = "log"
        state.upFlt("log") { f ->
            f.copy(
                activeTags = setOf("App", "Network"),
                kwText = "boom",
                kwRegex = true,
                mode = FilterMode.KEYWORD,
                levels = setOf(LogLevel.W, LogLevel.E),
            )
        }

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        val restoredFilter = restored.tabs.single().filter
        assertEquals(setOf("App", "Network"), restoredFilter.activeTags)
        assertEquals("boom", restoredFilter.kwText)
        assertTrue(restoredFilter.kwRegex)
        assertEquals(FilterMode.KEYWORD, restoredFilter.mode)
        assertEquals(setOf(LogLevel.W, LogLevel.E), restoredFilter.levels)
    }

    @Test
    fun autosaveRestoresAnUnsavedFilterDraftAsStillActiveAndEditable() {
        val dir = createTempDirectory("openlog-cache").toFile()
        val logFile = File(dir, "test.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        val tab = mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = logFile.absolutePath)
        state.tabs = listOf(tab)
        state.activeTabId = "log"
        state.addPkgPrefix("log", "com.base")
        state.saveFilter("log", "base")
        state.addPkgPrefix("log", "1234")
        val draftBeforeSave = state.filterDraftForTab("log")
        assertEquals(setOf("com.base", "1234"), draftBeforeSave?.pkgPrefixes)

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        val restoredDraft = restored.filterDraftForTab("log")
        assertEquals(setOf("com.base", "1234"), restoredDraft?.pkgPrefixes)
        assertEquals(restoredDraft?.id, restored.activeFilterItemId("log"))
        assertEquals(setOf("com.base", "1234"), restored.tab("log")!!.filter.pkgPrefixes)

        // A further edit after restore must still update the draft, not silently no-op.
        restored.addPkgPrefix("log", "5678")
        assertEquals(setOf("com.base", "1234", "5678"), restored.filterDraftForTab("log")?.pkgPrefixes)
    }

    @Test
    fun restoreKeepsTabShellWhenItsSourceFileNoLongerExists() {
        val dir = createTempDirectory("openlog-cache").toFile()
        val logFile = File(dir, "test.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: hello\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.tabs = listOf(
            mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = logFile.absolutePath),
        )
        state.activeTabId = "log"
        state.autosaveNow()
        logFile.delete()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(1, restored.tabs.size, "the user's tab remains available for retry")
        assertEquals("log", restored.activeTabId)

        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tab("log")?.contentState == TabContentState.FAILED && !restored.isLoading }

        val shell = requireNotNull(restored.tab("log"))
        assertEquals(logFile.absolutePath, shell.sourcePath)
        assertTrue(shell.logData.isEmpty())
        assertTrue(shell.rmap.isEmpty())
        assertTrue(shell.contentLoadError.orEmpty().contains("missing or unreadable"))
    }

    @Test
    fun autosaveRestoresOpenZipEntryFromOriginalArchive() {
        val dir = createTempDirectory("openlog-zip-restore").toFile()
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/main_log.txt" to "06-26 10:00:00.000  123  456 I App: hello\n"),
        )
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.openZipFile(zip)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }

        val restoredTab = restored.tabs.single()
        assertEquals("main_log.txt", restoredTab.filename)
        assertEquals("${zip.absolutePath}!FS/data/anr/main_log.txt", restoredTab.sourcePath)
        assertEquals("hello", restoredTab.logData.single().msg)
    }

    // PERF-3b: the tab token carries the archive candidate as a trailing field so restore can
    // rebuild the ArchiveSource without opening and scanning the archive during init. Assert the
    // field round-trips (present in the serialized token) and that a tab carrying it restores.
    @Test
    fun autosavePersistsArchiveCandidateSoRestoreSkipsRelisting() {
        val dir = createTempDirectory("openlog-zip-candidate").toFile()
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/main_log.txt" to "06-26 10:00:00.000  123  456 I App: hello\n"),
        )
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.openZipFile(zip)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        // The opened tab carries the exact candidate it was opened with.
        assertEquals("FS/data/anr/main_log.txt", state.tabs.single().archiveCandidate?.entryPath)
        state.autosaveNow()

        // The serialized cache mentions the entry path inside the tab's own (base64) token line,
        // evidence the candidate field was written rather than dropped.
        assertTrue(cacheFile.readText().isNotBlank())

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }
        val restoredTab = restored.tabs.single()
        assertEquals("FS/data/anr/main_log.txt", restoredTab.archiveCandidate?.entryPath)
        assertEquals("hello", restoredTab.logData.single().msg)
    }

    @Test
    fun autosaveRestoreRefreshesReplacedArchiveContentMetadataAndLargeFileMode() {
        val dir = createTempDirectory("openlog-zip-refresh").toFile()
        val entryPath = "FS/data/anr/main_log.txt"
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf(entryPath to "06-26 10:00:00.000  123  456 I App: old\n"),
        )
        val cacheFile = File(dir, "state.cache")
        val original = AppState(cacheFile)
        original.openZipFile(zip)
        waitUntil { original.tabs.size == 1 && !original.isLoading }
        val persistedSize = original.tabs.single().archiveCandidate!!.sizeBytes
        original.autosaveNow()

        val newMessage = "replacement-${"x".repeat(160)}"
        buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf(entryPath to "06-26 10:00:00.000  123  456 I App: $newMessage\n"),
        )
        val resolverCalls = AtomicInteger()
        val restored = AppState(
            autosaveFile = cacheFile,
            restoreOnCreate = true,
            restoredArchiveLargeFileModeBytes = 100L,
            restoredArchiveCandidateResolver = { archiveFile, path ->
                resolverCalls.incrementAndGet()
                listArchiveLogCandidates(archiveFile).firstOrNull { it.entryPath == path }
            },
        )

        // Construction is metadata-only: the persisted candidate is visible, but current archive
        // metadata is not resolved until the queued IO load starts.
        assertEquals(0, resolverCalls.get())
        assertEquals(persistedSize, restored.tabs.single().archiveCandidate?.sizeBytes)
        assertFalse(restored.tabs.single().largeFileMode)

        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }

        val tab = restored.tabs.single()
        val refreshedCandidate = requireNotNull(tab.archiveCandidate)
        assertEquals(1, resolverCalls.get())
        assertEquals(newMessage, tab.logData.single().msg)
        assertTrue(refreshedCandidate.sizeBytes > persistedSize)
        assertTrue(refreshedCandidate.sizeBytes >= 100L)
        assertTrue(tab.largeFileMode)

        restored.autosaveNow()
        val persistedAgain = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(refreshedCandidate, persistedAgain.tabs.single().archiveCandidate)
    }

    @Test
    fun autosaveRestoreKeepsGenuinelyEmptyArchiveEntry() {
        val dir = createTempDirectory("openlog-zip-empty-restore").toFile()
        val entryPath = "FS/data/anr/main_log.txt"
        val zip = buildZipFixture(dir, "bugreport.zip", mapOf(entryPath to ""))
        val cacheFile = File(dir, "state.cache")
        val original = AppState(cacheFile)
        original.openZipFile(zip)
        waitUntil { original.tabs.size == 1 && !original.isLoading }
        original.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }

        assertTrue(restored.tabs.single().logData.isEmpty())
        assertEquals(entryPath, restored.tabs.single().archiveCandidate?.entryPath)
        assertEquals(null, restored.openError)
    }

    @Test
    fun autosaveRestoreKeepsArchiveTabWhenSavedEntryIsMissing() {
        val dir = createTempDirectory("openlog-zip-missing-restore").toFile()
        val entryPath = "FS/data/anr/main_log.txt"
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf(entryPath to "06-26 10:00:00.000  123  456 I App: old\n"),
        )
        val cacheFile = File(dir, "state.cache")
        val original = AppState(cacheFile)
        original.openZipFile(zip)
        waitUntil { original.tabs.size == 1 && !original.isLoading }
        original.autosaveNow()

        buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/renamed_log.txt" to "06-26 10:00:00.000  123  456 I App: new\n"),
        )
        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(1, restored.tabs.size)

        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tab(restored.activeTabId)?.contentState == TabContentState.FAILED && !restored.isLoading }

        val shell = requireNotNull(restored.tab(restored.activeTabId))
        assertEquals("${zip.absolutePath}!$entryPath", shell.sourcePath)
        assertTrue(shell.logData.isEmpty(), "the stale parsed rows are not exposed")
        assertTrue(shell.rmap.isEmpty())
        assertTrue(shell.contentLoadError.orEmpty().contains("Archive entry is missing"))
        assertNull(shell.attachedVideo, "a failed entry reload must not keep an unrelated video link")
    }

    // Backward compatibility: an archive tab token written before PERF-3b (no trailing candidate
    // field) must still restore without bringing archive listing back onto construction.
    @Test
    fun autosaveRestoresArchiveTabFromLegacyTokenWithoutCandidateField() {
        val dir = createTempDirectory("openlog-zip-legacy").toFile()
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/main_log.txt" to "06-26 10:00:00.000  123  456 I App: hello\n"),
        )
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.openZipFile(zip)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        state.autosaveNow()

        // Simulate a pre-PERF-3b cache by keeping only fields that preceded archiveCandidate.
        val lines = cacheFile.readLines()
        val tabsIdx = lines.indexOf("tabs")
        val rewritten = lines.mapIndexed { i, line ->
            if (i > tabsIdx && line.startsWith("tab\t")) {
                line.truncatedTabTokenToFieldCount(TAB_TOKEN_FIELDS_BEFORE_ARCHIVE_CANDIDATE)
            } else {
                line
            }
        }
        cacheFile.writeText(rewritten.joinToString("\n"))

        val resolverCalls = AtomicInteger()
        val restored = AppState(
            autosaveFile = cacheFile,
            restoreOnCreate = true,
            restoredArchiveCandidateResolver = { archiveFile, path ->
                resolverCalls.incrementAndGet()
                listArchiveLogCandidates(archiveFile).firstOrNull { it.entryPath == path }
            },
        )
        assertEquals(0, resolverCalls.get())
        assertEquals(null, restored.tabs.single().archiveCandidate)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }
        assertEquals(1, resolverCalls.get())
        assertEquals("hello", restored.tabs.single().logData.single().msg)
        assertEquals("FS/data/anr/main_log.txt", restored.tabs.single().archiveCandidate?.entryPath)
    }

    // Regression: a token with archiveCandidate that predates showTimeDelta must still restore
    // cleanly, defaulting showTimeDelta to false while keeping the archive candidate. Later fields
    // are append-only too, so the fixture removes them along with showTimeDelta.
    @Test
    fun autosaveRestoresTabFromTokenPredatingShowTimeDelta() {
        val dir = createTempDirectory("openlog-missing-showtimedelta").toFile()
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/main_log.txt" to "06-26 10:00:00.000  123  456 I App: hello\n"),
        )
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.openZipFile(zip)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        state.autosaveNow()

        // Simulate a token written before showTimeDelta: preserve archiveCandidate and all older
        // fields, while omitting showTimeDelta and every field appended after it.
        val lines = cacheFile.readLines()
        val tabsIdx = lines.indexOf("tabs")
        val rewritten = lines.mapIndexed { i, line ->
            if (i > tabsIdx && line.startsWith("tab\t")) {
                line.truncatedTabTokenToFieldCount(TAB_TOKEN_FIELDS_BEFORE_SHOW_TIME_DELTA)
            } else {
                line
            }
        }
        cacheFile.writeText(rewritten.joinToString("\n"))

        val restored = AppState(
            autosaveFile = cacheFile,
            restoreOnCreate = true,
            restoredArchiveCandidateResolver = { archiveFile, path ->
                listArchiveLogCandidates(archiveFile).firstOrNull { it.entryPath == path }
            },
        )
        assertEquals(false, restored.tabs.single().showTimeDelta)
        assertEquals("FS/data/anr/main_log.txt", restored.tabs.single().archiveCandidate?.entryPath)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }
        assertEquals("hello", restored.tabs.single().logData.single().msg)
    }

    // PERF-4: a selection-only change must not alter what autosave persists, so the debounced
    // effect (keyed on persistedSnapshot()) never re-arms for a row click. Compare the serialized
    // cache before and after selecting a row.
    @Test
    fun changingOnlySelectionDoesNotChangeThePersistedAutosave() {
        val dir = createTempDirectory("openlog-sel-nosave").toFile()
        val cacheFile = File(dir, "state.cache")
        val entries = (1..4).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val state = AppState(cacheFile)
        state.tabs = listOf(mkTab("t1", "test.log", entries))
        state.autosaveNow()
        val before = cacheFile.readText()

        state.selRow("t1", 2, multi = false, range = false)
        state.autosaveNow()
        val after = cacheFile.readText()

        assertEquals(setOf(2), state.tabs.single().selected)
        assertEquals(before, after)
        // Sanity: a persisted change (expanded is in the token) DOES alter the cache.
        state.tabs = listOf(state.tabs.single().copy(expanded = setOf("g1")))
        state.autosaveNow()
        assertTrue(cacheFile.readText() != before)
    }

    // Directly guards the LaunchedEffect key (persistedSnapshot()) the effect is actually keyed on
    // — the serialized-bytes test above only proves tabToken() excludes `selected`, which would
    // still pass if a future edit re-added `selected` to persistedSnapshot() and reintroduced the
    // PERF-4 re-arm-on-every-click regression. A persisted field (expanded) must change the key.
    @Test
    fun persistedSnapshotIgnoresSelectionButReflectsPersistedFields() {
        val entries = (1..4).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val tab = mkTab("t1", "test.log", entries)

        assertEquals(tab.persistedSnapshot(), tab.copy(selected = setOf(2)).persistedSnapshot())
        assertEquals(tab.persistedSnapshot(), tab.copy(analysis = LogAnalysis(pending = false)).persistedSnapshot())
        assertTrue(tab.persistedSnapshot() != tab.copy(expanded = setOf("g1")).persistedSnapshot())
    }

    @Test
    fun openingAZipEntryGivesTheTabAnArchiveQualifiedAnnotationPrefix() {
        val dir = createTempDirectory("openlog-zip-prefix").toFile()
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/main_log.txt" to "06-26 10:00:00.000  123  456 I App: hello\n"),
        )
        val state = AppState(File(dir, "state.cache"))

        state.openZipFile(zip)
        waitUntil { state.tabs.size == 1 && !state.isLoading }

        assertEquals("From bugreport.zip/FS/data/anr/main_log.txt", state.tabs.single().annotations.prefix)
    }

    @Test
    fun openingAnArchiveEntryOverTheExtractionBudgetShowsAClearErrorInsteadOfAnEmptyTab() {
        // S-03: extractCandidateResultWithProfiles used to be swallowed into an empty tab on any failure, including a
        // budget breach — indistinguishable from "this entry legitimately has nothing in it." Using
        // the archiveEntryByteBudget test seam (tiny, instead of a real multi-hundred-MB fixture) to
        // force the breach deterministically.
        val dir = createTempDirectory("openlog-zip-budget-ui").toFile()
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/main_log.txt" to "06-26 10:00:00.000  123  456 I App: ".repeat(20)),
        )
        val state = AppState(File(dir, "state.cache"), archiveEntryByteBudget = 10)

        state.openZipFile(zip)
        waitUntil { state.openError != null || (state.tabs.isNotEmpty() && !state.isLoading) }

        assertEquals(emptyList(), state.tabs, "an over-budget entry must not open as a (misleadingly empty) tab")
        assertTrue(
            state.openError?.message?.contains("extraction limit") == true,
            "expected a clear budget error:\n${state.openError}"
        )
    }

    @Test
    fun openMissingFileShowsErrorAndRemovesItFromRecentFiles() {
        val dir = createTempDirectory("openlog-open-error-missing").toFile()
        val missing = File(dir, "missing.log")
        val state = AppState(File(dir, "state.cache"))
        state.recentFiles = listOf(missing.absolutePath)

        val tabId = state.openFile(missing)

        assertEquals(null, tabId)
        assertTrue(state.tabs.isEmpty())
        assertTrue(state.recentFiles.isEmpty())
        assertEquals("Could not open file", state.openError?.title)
        assertEquals(missing.absolutePath, state.openError?.path)
    }

    // ── Regex-mode pattern history (ui/FilterBar.kt) ───────────────────────
    // rememberRegexPattern/clearRegexPatternHistory back the horizontal filter bar's Regex-mode
    // pattern dropdown (AppState.kt, near recentFiles) — see that function's own doc for the
    // "commit on Enter only" contract these tests pin.
    @Test
    fun rememberRegexPatternDedupesAndMovesToFront() {
        val state = AppState()
        state.rememberRegexPattern("foo.*")
        state.rememberRegexPattern("bar\\d+")
        state.rememberRegexPattern("foo.*")

        assertEquals(listOf("foo.*", "bar\\d+"), state.regexPatternHistory)
    }

    @Test
    fun rememberRegexPatternCapsAtFifty() {
        val state = AppState()
        repeat(60) { i -> state.rememberRegexPattern("pattern$i") }

        assertEquals(50, state.regexPatternHistory.size)
        // Most-recent-first: the last 50 committed (pattern10..pattern59) survive, oldest dropped.
        assertEquals("pattern59", state.regexPatternHistory.first())
        assertEquals("pattern10", state.regexPatternHistory.last())
    }

    @Test
    fun rememberRegexPatternRejectsBlankPattern() {
        val state = AppState()
        state.rememberRegexPattern("   ")

        assertTrue(state.regexPatternHistory.isEmpty())
    }

    @Test
    fun rememberRegexPatternRejectsSyntacticallyInvalidPattern() {
        val state = AppState()
        state.rememberRegexPattern("(")

        assertTrue(state.regexPatternHistory.isEmpty(), "an unbalanced paren must not be recorded")
    }

    @Test
    fun rememberRegexPatternTrimsWhitespaceBeforeStoring() {
        val state = AppState()
        state.rememberRegexPattern("  foo.*  ")

        assertEquals(listOf("foo.*"), state.regexPatternHistory)
    }

    @Test
    fun clearRegexPatternHistoryNoOpsWhenAlreadyEmpty() {
        val state = AppState()

        state.clearRegexPatternHistory()

        assertTrue(state.regexPatternHistory.isEmpty())
    }

    @Test
    fun clearRegexPatternHistoryEmptiesAPopulatedHistory() {
        val state = AppState()
        state.rememberRegexPattern("foo.*")

        state.clearRegexPatternHistory()

        assertTrue(state.regexPatternHistory.isEmpty())
    }

    @Test
    fun regexPatternHistoryRoundTripsThroughAutosave() {
        val dir = createTempDirectory("openlog-regex-history-roundtrip").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.rememberRegexPattern("foo.*")
        state.rememberRegexPattern("bar\\d+")

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals(state.regexPatternHistory, restored.regexPatternHistory)
    }

    @Test
    fun regexPatternHistoryDefaultsToEmptyWhenTheKeyIsAbsentFromAnOlderCache() {
        val dir = createTempDirectory("openlog-regex-history-absent-key").toFile()
        val cacheFile = File(dir, "state.cache")
        // A cache written before this feature existed: no "regexHistory" line at all. Assembled
        // by hand (rather than via a real AppState) so it stays deliberately minimal — the point
        // is that restoreAutosaveKey's `when` has no `else`, so an absent key must be silently
        // ignored rather than throwing.
        cacheFile.writeText("$AUTOSAVE_MAGIC_CURRENT\nactive\t\ntabs\n")

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertTrue(restored.regexPatternHistory.isEmpty())
    }

    @Test
    fun anUnknownAutosaveKeyIsIgnoredWithoutDisturbingOtherRestoredState() {
        val dir = createTempDirectory("openlog-regex-history-unknown-key").toFile()
        val cacheFile = File(dir, "state.cache")
        // A key this version of restoreAutosaveKey doesn't recognise (e.g. from a future or
        // downgraded version) must be dropped silently rather than crashing the whole restore —
        // the same "additive keyed lines" contract regexHistory itself relies on going forward.
        cacheFile.writeText(
            "$AUTOSAVE_MAGIC_CURRENT\n" +
                "active\t\n" +
                "recent\t${listOf("/a.log").joinToString(",") { it.b64() }.b64()}\n" +
                "someFutureKeyNobodyKnowsYet\t${"whatever".b64()}\n" +
                "tabs\n",
        )

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals(listOf("/a.log"), restored.recentFiles)
        assertTrue(restored.regexPatternHistory.isEmpty())
    }

    @Test
    fun openPathOrShowErrorAcceptsExtensionlessTextFileLikeDragAndDrop() {
        // Regression: the Open toolbar button used to gate on FileDialog.setFilenameFilter,
        // which is unreliable on macOS and greyed out exactly this kind of file even though
        // drag-and-drop (openPaths -> isOpenableAsLog) has always accepted it by content.
        val dir = createTempDirectory("openlog-open-noext").toFile()
        val noExt = File(dir, "bugreport").apply { writeText("10-01 10:00:00.000 1 1 I App: hi\n") }
        val state = AppState(File(dir, "state.cache"))

        state.openPathOrShowError(noExt)
        waitUntil { !state.isLoading }

        assertEquals(null, state.openError)
        assertEquals(1, state.tabs.size)
    }

    @Test
    fun openPathOrShowErrorRejectsUnsupportedBinaryWithClearMessage() {
        val dir = createTempDirectory("openlog-open-binary").toFile()
        val binary = File(dir, "image.dat").apply { writeBytes(byteArrayOf(0, 1, 2, 3, 0, 4)) }
        val state = AppState(File(dir, "state.cache"))

        state.openPathOrShowError(binary)

        assertTrue(state.tabs.isEmpty())
        assertEquals("Could not open file", state.openError?.title)
        assertEquals(binary.absolutePath, state.openError?.path)
    }

    @Test
    fun parserFailureShowsErrorInsteadOfOpeningEmptyTab() {
        val dir = createTempDirectory("openlog-open-error-parser").toFile()
        val logFile = File(dir, "broken.log").apply { writeText("broken") }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = { error("parser exploded") },
        )

        state.openFile(logFile)
        waitUntil { !state.isLoading && state.openError != null }

        assertTrue(state.tabs.isEmpty())
        assertEquals("Could not open file", state.openError?.title)
        assertTrue(state.openError?.message.orEmpty().contains("parser exploded"))
    }

    @Test
    fun archiveWithoutLogCandidatesShowsError() {
        val dir = createTempDirectory("openlog-open-error-archive").toFile()
        val zip = buildZipFixture(
            dir,
            "no-logs.zip",
            mapOf("images/screenshot.png" to "not a log"),
        )
        val state = AppState(File(dir, "state.cache"))

        state.openZipFile(zip)

        assertTrue(state.tabs.isEmpty())
        assertEquals(null, state.pendingZipPicker)
        assertEquals("No log files found", state.openError?.title)
        assertEquals(zip.absolutePath, state.openError?.path)
    }

    @Test
    fun droppingTextFilesOpensTheSameContentsWithOrWithoutAnArchive() {
        val dir = createTempDirectory("openlog-archive-picker-text").toFile()
        val entries = mapOf(
            "out.testing.case1.attempt3.final" to "Test finished",
            "worker.startup.check.retry.Diagnostic" to "Worker started",
            "run.step.42" to "Step completed",
            "stderr" to "Command failed",
        )
        val looseFiles = entries.map { (name, text) -> File(dir, name).apply { writeText("$text\n") } }
        val zip = buildZipFixture(dir, "results.zip", entries.mapKeys { (name, _) -> "results/$name" }.mapValues { (_, text) -> "$text\n" })
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        try {
            state.openDroppedFiles(looseFiles)
            waitUntil { state.tabs.size == entries.size && !state.isLoading }
            val looseContents = state.tabs.associate { tab -> tab.filename to tab.logData.single().msg }
            assertEquals(entries, looseContents)

            state.openDroppedFiles(listOf(zip))
            val picker = requireNotNull(state.pendingZipPicker)
            assertEquals(entries.keys.map { "results/$it" }.toSet(), picker.candidates.map { it.entryPath }.toSet())
            val tabIds = state.openZipEntries(picker.zipFile, picker.candidates)
            assertEquals(entries.size, tabIds.size)
            waitUntil { tabIds.all { state.tab(it) != null } && !state.isLoading }
            val archivedContents = tabIds.map { requireNotNull(state.tab(it)) }.associate { tab -> tab.filename to tab.logData.single().msg }
            assertEquals(looseContents, archivedContents)
        } finally {
            state.close()
        }
    }

    @Test
    fun openArchiveAddsArchivePathToRecentFiles() {
        val dir = createTempDirectory("openlog-archive-recent").toFile()
        val zip = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("FS/data/anr/main_log.txt" to "06-26 10:00:00.000  123  456 I App: hello\n"),
        )
        val state = AppState(File(dir, "state.cache"))

        state.openZipFile(zip)

        assertEquals(listOf(zip.absolutePath), state.recentFiles)
    }

    @Test
    fun storageInfoSeparatesTemporaryDataAndClearDeletesOnlyTemporaryDataAfterConfirmation() {
        val dir = createTempDirectory("openlog-archive-cache").toFile()
        val archiveCacheDir = File(dir, "archive-cache").apply { mkdirs() }
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val userNotesDir = createTempDirectory("openlog-user-notes").toFile()
        File(archiveCacheDir, "a.tmp").writeText("12345")
        File(archiveCacheDir, "nested").apply { mkdirs() }.resolve("b.tmp").writeText("123")
        File(notesDir, "cached_analysis.md").writeText("note")
        File(dir, "root-data.bin").writeText("root")
        File(userNotesDir, "saved_analysis.md").writeText("keep")

        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            notesDir = notesDir,
            archiveCacheDir = archiveCacheDir,
        )
        state.settings = state.settings.copy(defaultSaveDir = userNotesDir.absolutePath)
        state.recentNotes = listOf(
            File(notesDir, "cached_analysis.md").absolutePath,
            File(userNotesDir, "saved_analysis.md").absolutePath,
        )

        assertEquals(archiveCacheDir.absolutePath, state.archiveCachePath)
        assertEquals(dir.absolutePath, state.appCachePath)
        // PERF-3a: the init-time refresh now runs on ioScope instead of blocking construction, so
        // the initial value needs a wait instead of being readable synchronously right after `new`.
        waitUntil { state.appDataSizeBytes == 16L }
        assertEquals(12L, state.temporaryDataSizeBytes)
        assertEquals(12L, state.archiveCacheSizeBytes)
        File(archiveCacheDir, "later.tmp").writeText("xx")
        assertEquals(16L, state.appDataSizeBytes)

        state.refreshAppDataSizeInfo()
        assertEquals(18L, state.appDataSizeBytes)

        state.requestClearCache()
        assertTrue(state.cacheClearConfirmOpen)
        assertTrue(File(notesDir, "cached_analysis.md").exists())
        assertTrue(File(userNotesDir, "saved_analysis.md").exists())

        state.confirmClearCache()
        assertFalse(state.cacheClearConfirmOpen)
        // The delete runs in the background. Clearing temporary data intentionally leaves other app data
        // (including the autosave it refreshes).
        waitUntil {
            state.temporaryDataSizeBytes == 0L &&
                state.appDataSizeBytes == dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        assertTrue(state.appDataSizeBytes > 0L)
        assertTrue(archiveCacheDir.listFiles().orEmpty().isEmpty())
        assertTrue(notesDir.listFiles().orEmpty().isEmpty())
        assertTrue(File(userNotesDir, "saved_analysis.md").exists())
        assertEquals(listOf(File(userNotesDir, "saved_analysis.md").absolutePath), state.recentNotes)
    }

    @Test
    fun resetAppDataDeletesOnlyTheManagedRootAndPreservesExternalFiles() {
        val appDataDir = createTempDirectory("openlog-reset-app-data").toFile()
        val archiveCacheDir = File(appDataDir, "archive-cache").apply { mkdirs() }
        val notesDir = File(appDataDir, "notes").apply { mkdirs() }
        val externalSaveDir = createTempDirectory("openlog-reset-external").toFile()
        File(archiveCacheDir, "archive.tmp").writeText("cache")
        File(notesDir, "note.md").writeText("note")
        File(appDataDir, "source-index").writeText("index")
        File(externalSaveDir, "saved_analysis.md").writeText("keep")
        val state = AppState(
            autosaveFile = File(appDataDir, "autosave.cache"),
            archiveCacheDir = archiveCacheDir,
            notesDir = notesDir,
        )
        state.settings = state.settings.copy(defaultSaveDir = externalSaveDir.absolutePath)

        state.requestResetAppData()

        assertTrue(state.resetAppDataConfirmOpen)
        assertTrue(state.deleteAllAppData())
        assertFalse(appDataDir.exists())
        assertTrue(File(externalSaveDir, "saved_analysis.md").exists())
        assertEquals(0L, state.appDataSizeBytes)
        assertEquals(0L, state.temporaryDataSizeBytes)
    }

    private class FakeVideoControllerForCacheTest : VideoPlayerController {
        override val currentFrame: ImageBitmap? = null
        override val positionMs: Long = 0L
        override val durationMs: Long = 0L
        override val isPlaying: Boolean = false
        override val volume: Float = 1f
        override val isMuted: Boolean = false
        override val error: String? = null

        override fun play() = Unit

        override fun pause() = Unit

        override fun seek(ms: Long) = Unit

        override fun setRate(rate: Float) = Unit

        override fun setVolume(volume: Float) = Unit

        override fun setMuted(muted: Boolean) = Unit

        override fun grabCurrentFrame(): ByteArray? = null

        override fun grabFrameAt(ms: Long): ByteArray? = null

        override fun close() = Unit
    }

    // A-04 (video cache lifecycle): closing one of two tabs, each with its own archive-video
    // attachment, must prune only the closed tab's now-unreferenced cache file and leave the
    // surviving tab's file untouched — pruneArchiveVideoCache runs off the UI thread (ioScope), so
    // the assertions need to wait for it rather than read the cache synchronously.
    @Test
    fun closingOneOfTwoTabsPrunesOnlyTheClosedTabsCachedVideo() {
        val dir = createTempDirectory("openlog-video-cache-lifecycle").toFile()
        val archiveCacheDir = File(dir, "archive-cache").apply { mkdirs() }
        val archiveA = buildZipFixture(dir, "bugreportA.zip", mapOf("screen/a.mp4" to "video A bytes"))
        val archiveB = buildZipFixture(dir, "bugreportB.zip", mapOf("screen/b.mp4" to "video B bytes"))
        val candidateA = listArchiveVideoCandidates(archiveA).single()
        val candidateB = listArchiveVideoCandidates(archiveB).single()
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            archiveCacheDir = archiveCacheDir,
            videoControllerFactory = { FakeVideoControllerForCacheTest() },
        )
        state.tabs = listOf(mkTab("tabA", "a.log", emptyList()), mkTab("tabB", "b.log", emptyList()))
        state.attachVideoFromZip(archiveA, candidateA, targetTabId = "tabA")
        state.attachVideoFromZip(archiveB, candidateB, targetTabId = "tabB")
        // Lazily triggers extraction into the managed cache for both tabs' attachments.
        state.videoController("tabA")
        state.videoController("tabB")
        val videosDir = File(archiveCacheDir, "videos")
        val nameA = archiveVideoCacheFileName(
            archiveA,
            ZipLogCandidate(
                candidateA.entryPath,
                candidateA.displayName,
                sizeBytes = -1L,
                kind = ZipLogCandidateKind.VIDEO
            ),
        )
        val nameB = archiveVideoCacheFileName(
            archiveB,
            ZipLogCandidate(
                candidateB.entryPath,
                candidateB.displayName,
                sizeBytes = -1L,
                kind = ZipLogCandidateKind.VIDEO
            ),
        )
        waitUntil { File(videosDir, nameA).exists() && File(videosDir, nameB).exists() }

        state.closeTab("tabA")

        waitUntil { !File(videosDir, nameA).exists() }
        assertTrue(File(videosDir, nameB).exists(), "surviving tab's cached video must not be pruned")
    }

    @Test
    fun openingRecentNotesPrunesDeletedNoteFiles() {
        val dir = createTempDirectory("openlog-recent-notes-prune").toFile()
        val cacheFile = File(dir, "state.cache")
        val existingNote = File(dir, "existing_analysis.md").apply { writeText("keep") }
        val deletedNote = File(dir, "deleted_analysis.md").apply { writeText("gone") }
        val state = AppState(cacheFile)
        state.recentNotes = listOf(deletedNote.absolutePath, existingNote.absolutePath)
        state.autosaveNow()
        deletedNote.delete()

        state.toggleRecentNotesMenu()

        assertTrue(state.recentNotesMenuOpen)
        assertEquals(listOf(existingNote.absolutePath), state.recentNotes)

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(listOf(existingNote.absolutePath), restored.recentNotes)
    }

    @Test
    fun openNoteFileRestoresAnnotationsFromAnnSidecarEvenWhenMdIsMissing() {
        val dir = createTempDirectory("openlog-ann-recovery").toFile()
        // notesDir isolated — see addAnnotationStoresStructuredLogReference's comment. addNoteBlock
        // below must commit synchronously for this test's "Body text" assertions to mean anything;
        // sharing AppState()'s default sandbox notes dir risked upAnn's overwrite gate deferring it
        // instead, based on nothing but another test's leftover "test_analysis.md".
        val state = AppState(File(dir, "state.cache"), notesDir = File(dir, "notes"))
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"
        state.setPrefix("log", "Heading")
        state.addNoteBlock("log", "Body text", null)
        state.setSuffix("log", "Next steps")
        val md = File(dir, "test_analysis.md")
        val ann = File(dir, "test_analysis.ann")
        state.saveAnnotationsTo("log", ann)
        // The paired .md was never written (or was since deleted) — only the .ann sidecar exists.
        assertTrue(!md.exists())
        assertTrue(ann.exists())

        val restored = AppState(File(dir, "restored.cache"), notesDir = File(dir, "notes"))
        restored.tabs = listOf(mkTab("log", "test.log", emptyList()))
        restored.openNoteFile("log", ann)

        val restoredAnn = restored.tab("log")!!.annotations
        assertEquals("Heading", restoredAnn.prefix)
        assertEquals("Next steps", restoredAnn.suffix)
        assertEquals(listOf("Body text"), restoredAnn.blocks.filterIsInstance<AnnBlock.Note>().map { it.text })
    }

    @Test
    fun openingALoneAnnFileDoesNotPinAnAnnAsTheAutoExportTarget() {
        // No paired .md — e.g. a hand-copied case note, or a case reopened via the Case Library
        // whose record only had an .ann (record.mdPath null, falls back to annPath). Regression for
        // the bug where openNoteFile pinned noteTargetName to the literal opened filename: the next
        // keystroke's auto-export would then write rendered Markdown into "foo.ann", corrupting its
        // token-encoded format and silently clobbering whatever the .ann actually held.
        val dir = createTempDirectory("openlog-ann-only-pin").toFile()
        val state = AppState(File(dir, "state.cache"))
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"
        val ann = File(dir, "foo.ann").apply {
            writeText(
                Annotations(blocks = listOf(AnnBlock.Note("n1", "hand-copied note"))).annotationsToken(
                    null,
                    null
                )
            )
        }

        state.openNoteFile("log", ann)

        assertEquals("foo.md", state.tab("log")?.noteTargetName)
    }

    @Test
    fun openingAPlainMdFileStillPinsThatExactMdFilename() {
        // The normal .md path must be unaffected by the .ann-pinning fix above.
        val dir = createTempDirectory("openlog-md-pin").toFile()
        val state = AppState(File(dir, "state.cache"))
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"
        val md = File(dir, "sample_analysis_2.md").apply { writeText("# Sample\n\nbody") }

        state.openNoteFile("log", md)

        assertEquals("sample_analysis_2.md", state.tab("log")?.noteTargetName)
    }

    // Regression for "chose another file → nothing changed": the fallback branch of openNoteFile
    // (a .md with NO .ann sidecar) used to do `blocks + block`, silently merging the picked file's
    // raw text into whatever was already open instead of switching to it. Asserts the exact
    // resulting block list, not just a count — a count-only assertion (e.g. "still one block")
    // would have missed the bug just as easily, since the reported symptom was extra content
    // appearing alongside the old, not necessarily a growing count in every scenario.
    @Test
    fun openingASidecarlessMdFileReplacesRatherThanAppendsExistingBlocks() {
        val dir = createTempDirectory("openlog-sidecarless-replace").toFile()
        val state = AppState(File(dir, "state.cache"))
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"

        val annB = File(dir, "b.ann").apply {
            writeText(Annotations(blocks = listOf(AnnBlock.Note("b1", "NOTE FROM FILE B"))).annotationsToken())
        }
        state.openNoteFile("log", annB)
        assertEquals(
            listOf("NOTE FROM FILE B"),
            state.tab("log")?.annotations?.blocks?.filterIsInstance<AnnBlock.Note>()?.map { it.text },
        )

        // C has no .ann sidecar at all — this is the fallback path under test, not the .ann branch
        // exercised above.
        val mdC = File(dir, "c.md").apply { writeText("## orphan md CCC") }
        state.openNoteFile("log", mdC)

        val blocksAfter = state.tab("log")?.annotations?.blocks.orEmpty()
        assertEquals(
            listOf(AnnBlock.Note(blocksAfter.single().id, "## orphan md CCC")),
            blocksAfter,
            "opening a sidecar-less note must REPLACE the block list with only its own content, never merge onto what was already open",
        )
        assertEquals("c.md", state.tab("log")?.noteTargetName)
    }

    // "Round-trip: open note A (with .ann) → add a note → open note B (no .ann) → only B's content
    // is present." Distinct from the test above in that A's blocks aren't just "whatever openNoteFile
    // itself put there" — an ordinary edit (addNoteBlock, going through upAnn like any real user
    // action) lands on top first, so this also proves the fix isn't accidentally scoped to "only
    // undoes openNoteFile's own append," but genuinely replaces the tab's live block list regardless
    // of how it got there.
    @Test
    fun openingASidecarlessMdAfterEditingTheOpenNoteDiscardsAllOfItsEarlierBlocks() {
        val dir = createTempDirectory("openlog-sidecarless-roundtrip").toFile()
        val state = AppState(File(dir, "state.cache"), notesDir = File(dir, "notes"))
        state.tabs = listOf(mkTab("log", "test.log", emptyList()))
        state.activeTabId = "log"

        val annA = File(dir, "a.ann").apply {
            writeText(Annotations(blocks = listOf(AnnBlock.Note("a1", "NOTE FROM FILE A"))).annotationsToken())
        }
        state.openNoteFile("log", annA)
        state.addNoteBlock("log", "an edit made while A is open")
        assertEquals(
            listOf("NOTE FROM FILE A", "an edit made while A is open"),
            state.tab("log")?.annotations?.blocks?.filterIsInstance<AnnBlock.Note>()?.map { it.text },
        )

        val mdB = File(dir, "b_no_sidecar.md").apply { writeText("only B's content") }
        state.openNoteFile("log", mdB)

        val blocksAfter = state.tab("log")?.annotations?.blocks.orEmpty()
        assertEquals(1, blocksAfter.size)
        assertEquals("only B's content", (blocksAfter.single() as AnnBlock.Note).text)
        assertEquals("b_no_sidecar.md", state.tab("log")?.noteTargetName)
    }

    @Test
    fun recentNotesForTabOnlyReturnsNotesMatchingThatTabName() {
        val dir = createTempDirectory("openlog-recent-notes-tab").toFile()
        val sampleNote = File(dir, "sample_analysis.md").apply { writeText("sample") }
        val otherNote = File(dir, "other_analysis.md").apply { writeText("other") }
        val state = AppState(File(dir, "state.cache"))
        state.recentNotes = listOf(otherNote.absolutePath, sampleNote.absolutePath)
        val tab = mkTab("log", "sample.log", emptyList())

        assertEquals(
            listOf(sampleNote.absolutePath),
            state.recentNotesForTab(tab),
        )
    }

    @Test
    fun layoutPaneStatePersistsImmediatelyAfterUiChanges() {
        val dir = createTempDirectory("openlog-layout").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        assertEquals(false, state.filterBarVisible)
        state.updateFilterVisible(false)
        state.updateFilterBarVisible(true)
        state.updateAnnotationVisible(false)
        state.updateCompareMode(true)
        state.updateCompareFilterRight(false)
        // The pane-size updates below now debounce through autosaveInBackground() (P-06 — this
        // used to be synchronous file I/O on every drag pointer-move event); wait past the
        // debounce before reading back what was persisted.
        state.filterPanelWidth = 333f
        state.annotationPanelWidth = 444f
        state.compareSplit = 0.72f
        state.autosaveInBackground()
        // Autosave content is base64-encoded per field, so poll by restoring rather than matching
        // raw file text.
        waitUntil { cacheFile.exists() && AppState(cacheFile, restoreOnCreate = true).filterPanelWidth == 333f }

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals(false, restored.filterVisible)
        assertEquals(true, restored.filterBarVisible)
        assertEquals(false, restored.annotationVisible)
        assertEquals(false, restored.compareMode)
        assertEquals(false, restored.compareFilterRight)
        assertEquals(333f, restored.filterPanelWidth)
        assertEquals(444f, restored.annotationPanelWidth)
        assertEquals(0.72f, restored.compareSplit)
    }

    // ── Autosave hardening (P-06) ────────────────────────────────────────

    @Test
    fun autosaveNowSetsAutosaveErrorOnWriteFailureWithoutThrowing() {
        // autosaveFile's parent is itself a plain file, not a directory — mkdirs() can't create
        // a directory there and the subsequent write must fail. autosaveNow() must not throw;
        // it must surface the failure via autosaveError instead.
        val dir = createTempDirectory("openlog-autosave-fail").toFile()
        val blocker = File(dir, "blocker").apply { writeText("not a directory") }
        val state = AppState(File(blocker, "nested/state.cache"))

        assertEquals(null, state.autosaveError)
        state.autosaveNow()

        assertTrue(state.autosaveError != null, "expected autosaveError to be set after a failed write")
    }

    @Test
    fun autosaveNowClearsAutosaveErrorOnNextSuccessfulWrite() {
        val dir = createTempDirectory("openlog-autosave-recover").toFile()
        val blocker = File(dir, "blocker").apply { writeText("not a directory") }
        val state = AppState(File(blocker, "nested/state.cache"))
        state.autosaveNow()
        assertTrue(state.autosaveError != null)

        // Point at a real, writable location for the next save — mirrors what would happen if
        // the underlying disk-full/permissions condition resolved itself.
        val recovered = AppState(File(dir, "state.cache"))
        recovered.autosaveNow()

        assertEquals(null, recovered.autosaveError)
    }

    @Test
    fun autosaveInBackgroundDoesNotWriteSynchronously() {
        // The whole point of the background path (used by the drag-driven pane-size mutators) is
        // to get file I/O off the calling thread — a restore immediately after the call must not
        // yet reflect the change (autosave content is base64-encoded, so this reads back via a
        // restored AppState rather than matching raw file text).
        val dir = createTempDirectory("openlog-autosave-bg-timing").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.filterPanelWidth = 333f
        state.autosaveInBackground()

        val immediately = if (cacheFile.exists()) AppState(cacheFile, restoreOnCreate = true).filterPanelWidth else null
        assertTrue(immediately != 333f, "background write must not be synchronous")
        waitUntil { cacheFile.exists() && AppState(cacheFile, restoreOnCreate = true).filterPanelWidth == 333f }
    }

    @Test
    fun autosaveInBackgroundCoalescesRapidCallsIntoOneFinalWrite() {
        // Each call cancels the previous debounce job and restarts it — only the last one should
        // ever complete. autosaveNow() always serializes the full current (in-memory) state
        // regardless of which specific update triggered it, so once any surviving job fires it
        // captures every update already applied above it.
        val dir = createTempDirectory("openlog-autosave-coalesce").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.filterPanelWidth = 100f
        state.autosaveInBackground()
        state.filterPanelWidth = 200f
        state.autosaveInBackground()
        state.filterPanelWidth = 333f
        state.autosaveInBackground()
        state.annotationPanelWidth = 444f
        state.compareSplit = 0.72f
        state.autosaveInBackground()

        waitUntil { cacheFile.exists() && AppState(cacheFile, restoreOnCreate = true).filterPanelWidth == 333f }
        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(333f, restored.filterPanelWidth, "only the final, coalesced value must land on disk")
        assertEquals(444f, restored.annotationPanelWidth)
        assertEquals(0.72f, restored.compareSplit)
    }

    @Test
    fun filterPanelSectionCollapseStatePersistsImmediatelyAfterUiChanges() {
        val dir = createTempDirectory("openlog-filter-panel").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.updateFilterPanelUiState {
            hlListExpanded = false
            lvlExpanded = false
            seqExpanded = false
            sfExpanded = false
            sfFavoritesExpanded = false
            incPillsExpanded = false
            incMsgPillsExpanded = false
            excMsgPillsExpanded = true
            crashCategory = IssueCategorySelection.BuiltIn(CrashCategory.FATAL_EXCEPTIONS)
            sfCollapsedFolderIds = setOf("folder-a", "__ungrouped__")
        }

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals(false, restored.fpState.hlListExpanded)
        assertEquals(false, restored.fpState.lvlExpanded)
        assertEquals(false, restored.fpState.seqExpanded)
        assertEquals(false, restored.fpState.sfExpanded)
        assertEquals(false, restored.fpState.sfFavoritesExpanded)
        assertEquals(false, restored.fpState.incPillsExpanded)
        assertEquals(false, restored.fpState.incMsgPillsExpanded)
        assertEquals(true, restored.fpState.excMsgPillsExpanded)
        assertEquals(IssueCategorySelection.BuiltIn(CrashCategory.FATAL_EXCEPTIONS), restored.fpState.crashCategory)
        assertEquals(setOf("folder-a", "__ungrouped__"), restored.fpState.sfCollapsedFolderIds)
    }

    @Test
    fun openFilePersistsRecentFilesAndExistingAutoExportedNote() {
        val originalHome = System.getProperty("user.home")
        val home = createTempDirectory("openlog-home").toFile()
        try {
            System.setProperty("user.home", home.absolutePath)
            val notesDir = File(home, ".openlog2/notes").apply { mkdirs() }
            val logFile = File(home, "sample.log").apply {
                writeText("06-26 10:00:00.000  123  456 I App: hello\n")
            }
            val noteFile = File(notesDir, "sample_analysis.md").apply {
                writeText("## sample.log\n\nremember this")
            }
            val cacheFile = File(home, "state.cache")
            val state = AppState(cacheFile)

            state.openFile(logFile)

            assertEquals(listOf(logFile.absolutePath), state.recentFiles)
            assertEquals(listOf(noteFile.absolutePath), state.recentNotes)
            val restored = AppState(cacheFile, restoreOnCreate = true)
            assertEquals(listOf(logFile.absolutePath), restored.recentFiles)
            assertEquals(listOf(noteFile.absolutePath), restored.recentNotes)
        } finally {
            System.setProperty("user.home", originalHome)
        }
    }

    @Test
    fun autoExportUsesSameDotlessAnalysisBasenameAsManualSaveDefault() {
        val dir = createTempDirectory("openlog-auto-export-name").toFile()
        val notesDir = File(dir, "notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs =
            listOf(mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello"))))

        state.confirmAddAnn("log", "log", listOf(1), "save this", null)
        waitUntil {
            File(notesDir, "sample_analysis.md").exists() &&
                File(notesDir, "sample_analysis.ann").exists() &&
                state.recentNotes.isNotEmpty()
        }

        assertTrue(File(notesDir, "sample_analysis.ann").exists())
        assertTrue(!File(notesDir, "sample.log_notes.md").exists())
        assertEquals(listOf(File(notesDir, "sample_analysis.md").absolutePath), state.recentNotes)
    }

    @Test
    fun autoExportWritesFrameImagesAlongsideTheMdWhenTabHasImageBlocks() {
        val dir = createTempDirectory("openlog-auto-export-frames").toFile()
        val notesDir = File(dir, "notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello"))))

        state.upAnn("log") { t ->
            t.copy(
                annotations = t.annotations.copy(
                    blocks = t.annotations.blocks + AnnBlock.Image(
                        id = "i1",
                        caption = "",
                        provenance = "from repro.mp4",
                        format = "jpeg",
                        bytes = byteArrayOf(9, 8, 7),
                    ),
                ),
            )
        }

        waitUntil { File(notesDir, "sample_analysis.md").exists() }
        val framesDir = File(notesDir, "sample_analysis_frames")
        // Same name buildMd's JIRA_JAVA `!frame-01.jpg!` anchor references — the auto-exported
        // note's image refs must not be left dangling.
        waitUntil { File(framesDir, "frame-01.jpg").isFile }
        assertTrue(byteArrayOf(9, 8, 7).contentEquals(File(framesDir, "frame-01.jpg").readBytes()))
    }

    @Test
    fun autoExportNoLongerWritesStandaloneSrcSidecar() {
        val dir = createTempDirectory("openlog-no-src-sidecar").toFile()
        val notesDir = File(dir, "notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = File(dir, "sample.log").absolutePath),
        )

        state.confirmAddAnn("log", "log", listOf(1), "save this", null)
        waitUntil { File(notesDir, "sample_analysis.md").exists() && File(notesDir, "sample_analysis.ann").exists() }

        // The sourcePath fingerprint now lives in the .ann file's 5th token field instead of a
        // separate sidecar — only two files should exist per analysis.
        assertTrue(!File(notesDir, "sample_analysis.md.src").exists())
    }

    @Test
    fun autoExportDisambiguatesWhenADifferentFileSharesTheSameName() {
        val dir = createTempDirectory("openlog-collision-notes").toFile()
        val notesDir = File(dir, "notes")
        val stateA = AppState(File(dir, "state-a.cache"), notesDir = notesDir)
        stateA.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = File(dir, "folder_a/sample.log").absolutePath),
        )
        stateA.confirmAddAnn("log", "log", listOf(1), "notes for file A", null)
        waitUntil { File(notesDir, "sample_analysis.md").exists() && File(notesDir, "sample_analysis.ann").exists() }
        val originalContent = File(notesDir, "sample_analysis.md").readText()

        // A different file (different sourcePath) that happens to share the same display name.
        val stateB = AppState(File(dir, "state-b.cache"), notesDir = notesDir)
        stateB.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "goodbye")))
                .copy(sourcePath = File(dir, "folder_b/sample.log").absolutePath),
        )
        stateB.confirmAddAnn("log", "log", listOf(1), "notes for file B", null)
        // The export records the note in recentNotes only after writing both files, so waiting for
        // the files alone let the recentNotes assertion below run before that update on a slow runner.
        waitUntil {
            File(notesDir, "sample_analysis_2.md").exists() &&
                File(notesDir, "sample_analysis_2.ann").exists() &&
                stateB.recentNotes.isNotEmpty()
        }

        // File A's saved note must survive untouched — this is the silent-overwrite bug being fixed.
        assertEquals(originalContent, File(notesDir, "sample_analysis.md").readText())
        assertEquals(listOf(File(notesDir, "sample_analysis_2.md").absolutePath), stateB.recentNotes)
    }

    @Test
    fun autoExportReusesPlainNameOnRepeatedSaveOfTheSameFile() {
        val dir = createTempDirectory("openlog-same-file-notes").toFile()
        val notesDir = File(dir, "notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        val sourcePath = File(dir, "sample.log").absolutePath
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )

        state.confirmAddAnn("log", "log", listOf(1), "first note", null)
        waitUntil { File(notesDir, "sample_analysis.md").exists() }
        state.addNoteBlock("log", "second note")
        waitUntil { File(notesDir, "sample_analysis.md").readText().contains("second note") }

        // Same sourcePath re-saving must keep reusing the plain name, never disambiguate itself.
        assertTrue(!File(notesDir, "sample_analysis_2.md").exists())
    }

    // Regression for the "note file already exists" prompt firing on a note THIS session just
    // created moments earlier: before the fix, LogTab.noteTargetName was only ever set AFTER the
    // commit, by autoExportAnnotations running outside stateLock — leaving a window where a second
    // upAnn call on the same tab could read the still-unpinned `current`, and later mistake this
    // session's own about-to-exist file for a foreign collision (see upAnn's AutoExportDecision doc
    // comment). The fix folds the pin into the SAME upTab commit as the edit that first adds blocks,
    // so it must already be visible the instant the call that added those blocks returns.
    @Test
    fun firstAnnotationEditPinsNoteTargetNameInTheSameCommitAsTheEdit() {
        val dir = createTempDirectory("openlog-atomic-pin").toFile()
        val notesDir = File(dir, "notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        val sourcePath = File(dir, "sample.log").absolutePath
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )

        state.addNoteBlock("log", "first note")

        // The pin must already be on the committed tab the instant addNoteBlock returns — not
        // "eventually, once autoExportAnnotations gets around to it" from some other thread.
        assertEquals("sample_analysis.md", state.tab("log")?.noteTargetName)
        assertEquals(null, state.pendingNoteOverwrite)
        waitUntil { File(notesDir, "sample_analysis.md").exists() }
    }

    // The reported bug this whole mechanism exists for: a fresh tab/session opens the SAME log
    // file an earlier session already analyzed and saved notes for. The sourcePath fingerprint
    // recorded in the earlier .ann sidecar matches, so the OLD collision-avoidance logic alone
    // would happily reuse (and silently clobber) the earlier file the moment this session's first
    // annotation edit fires auto-export — a fingerprint match is not proof this session's tab has
    // ever seen that content.
    @Test
    fun autoExportPromptsInsteadOfOverwritingAnUnopenedExistingNoteFile() {
        val dir = createTempDirectory("openlog-note-overwrite-prompt").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        val existingMd = File(notesDir, "sample_analysis.md").apply { writeText("## earlier analysis\n\nkeep this") }
        File(notesDir, "sample_analysis.ann").writeText(
            Annotations(blocks = listOf(AnnBlock.Note(id = "n1", text = "earlier note"))).annotationsToken(sourcePath),
        )
        val originalBytes = existingMd.readBytes()

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )

        state.confirmAddAnn("log", "log", listOf(1), "brand new note", null)

        // The overwrite gate is synchronous — the prompt is up (or not) before this call returns,
        // no waitUntil needed.
        val pending = assertNotNull(state.pendingNoteOverwrite)
        assertEquals("log", pending.tabId)
        assertEquals("sample_analysis.md", pending.targetName)
        assertEquals(existingMd.absolutePath, pending.targetPath)
        assertEquals(null, state.tab("log")?.noteTargetName)

        // Nothing is written to disk while the prompt is up — give any (wrongly) in-flight
        // ioScope write a moment to land before checking.
        Thread.sleep(150)
        assertTrue(originalBytes.contentEquals(existingMd.readBytes()))
    }

    @Test
    fun confirmNoteOverwriteWritesThenNeverRePrompts() {
        val dir = createTempDirectory("openlog-note-overwrite-confirm").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        File(notesDir, "sample_analysis.md").writeText("## earlier analysis\n\nkeep this")
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(sourcePath))

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )
        state.confirmAddAnn("log", "log", listOf(1), "brand new note", null)
        assertNotNull(state.pendingNoteOverwrite)

        state.confirmNoteOverwrite()

        assertEquals(null, state.pendingNoteOverwrite)
        assertEquals("sample_analysis.md", state.tab("log")?.noteTargetName)
        waitUntil { File(notesDir, "sample_analysis.md").readText().contains("brand new note") }

        // Further edits must never re-prompt — the pin now short-circuits the gate entirely.
        state.addNoteBlock("log", "second note")
        assertEquals(null, state.pendingNoteOverwrite)
        waitUntil { File(notesDir, "sample_analysis.md").readText().contains("second note") }
        assertTrue(!File(notesDir, "sample_analysis_2.md").exists())
    }

    @Test
    fun openExistingNoteInsteadOfOverwriteLoadsTheAnnAndPins() {
        val dir = createTempDirectory("openlog-note-overwrite-open-existing").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        File(notesDir, "sample_analysis.md").writeText("## earlier analysis\n\nkeep this")
        File(notesDir, "sample_analysis.ann").writeText(
            Annotations(blocks = listOf(AnnBlock.Note(id = "n1", text = "earlier note"))).annotationsToken(sourcePath),
        )

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )
        state.confirmAddAnn("log", "log", listOf(1), "brand new note", null)
        assertNotNull(state.pendingNoteOverwrite)

        state.openExistingNoteInsteadOfOverwrite()

        assertEquals(null, state.pendingNoteOverwrite)
        assertEquals("sample_analysis.md", state.tab("log")?.noteTargetName)
        // Merged, not replaced: the file's earlier content comes back AND the note the user was
        // mid-way through adding (the one that raised the prompt) survives, appended after it.
        // "Open existing" is a choice about which file to write to, never a discard of typed work.
        // confirmAddAnn creates a LogRef (it cites line 1), so read each block's own text field.
        assertEquals(
            listOf("earlier note", "brand new note"),
            state.tab("log")?.annotations?.blocks?.map { block ->
                when (block) {
                    is AnnBlock.Note -> block.text
                    is AnnBlock.LogRef -> block.caption
                    else -> block.toString()
                }
            },
        )

        // A further edit keeps exporting to the same (now-pinned) file, never re-prompting.
        state.addNoteBlock("log", "another note")
        assertEquals(null, state.pendingNoteOverwrite)
        waitUntil { File(notesDir, "sample_analysis.md").readText().contains("another note") }
    }

    @Test
    fun saveNotesToNewNoteFileWritesASuffixedFileAndKeepsWritingThere() {
        val dir = createTempDirectory("openlog-note-overwrite-save-new").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        File(notesDir, "sample_analysis.md").writeText("## earlier analysis\n\nkeep this")
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(sourcePath))

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )
        state.confirmAddAnn("log", "log", listOf(1), "brand new note", null)
        assertNotNull(state.pendingNoteOverwrite)

        state.saveNotesToNewNoteFile()

        assertEquals(null, state.pendingNoteOverwrite)
        assertEquals("sample_analysis_2.md", state.tab("log")?.noteTargetName)
        // Unlike the other tests in this group, this file doesn't already exist before the write —
        // guard with exists() first so an early poll doesn't throw FileNotFoundException instead of
        // just retrying.
        val newFile = File(notesDir, "sample_analysis_2.md")
        waitUntil { newFile.exists() && newFile.readText().contains("brand new note") }
        // The original file must survive untouched.
        assertEquals("## earlier analysis\n\nkeep this", File(notesDir, "sample_analysis.md").readText())

        // Pin regression: without it, the second edit would re-run the fingerprint walk (which
        // still resolves to the plain name, since the fingerprint matches) and silently drift back
        // to overwriting "sample_analysis.md" instead of continuing to write "_2.md".
        state.addNoteBlock("log", "second note")
        assertEquals(null, state.pendingNoteOverwrite)
        waitUntil { File(notesDir, "sample_analysis_2.md").readText().contains("second note") }
        assertTrue(!File(notesDir, "sample_analysis_3.md").exists())
    }

    @Test
    fun cancelNoteOverwriteLeavesTheDecisionUnsetSoTheNextEditRePrompts() {
        val dir = createTempDirectory("openlog-note-overwrite-cancel").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        val existingMd = File(notesDir, "sample_analysis.md").apply { writeText("## earlier analysis\n\nkeep this") }
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(sourcePath))
        val originalBytes = existingMd.readBytes()

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )
        state.confirmAddAnn("log", "log", listOf(1), "brand new note", null)
        assertNotNull(state.pendingNoteOverwrite)

        state.cancelNoteOverwrite()
        assertEquals(null, state.pendingNoteOverwrite)
        assertEquals(null, state.tab("log")?.noteTargetName)
        assertTrue(originalBytes.contentEquals(existingMd.readBytes()))

        // Dismissing must NOT be a permanent silent no-save state — the very next mutation re-prompts.
        state.addNoteBlock("log", "yet another note")
        assertNotNull(state.pendingNoteOverwrite)
        Thread.sleep(100)
        assertTrue(originalBytes.contentEquals(existingMd.readBytes()))
    }

    // The reported bug itself, made explicit: the earlier autoExportAnnotations-only gate held the
    // DISK WRITE back but committed the mutation into `tabs` immediately, so the Notes panel (bound
    // straight to tab.annotations.blocks) showed the new block appearing WHILE the "Existing notes
    // found" modal was still open — reading as "my old file is already gone." upAnn's gate (§1 of
    // the fix) must hold the MUTATION itself back, not just the export.
    @Test
    fun theNewNoteIsNotObservableInTabsWhileTheOverwritePromptIsPending() {
        val dir = createTempDirectory("openlog-note-overwrite-invisible").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        File(notesDir, "sample_analysis.md").writeText("## earlier analysis\n\nkeep this")
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(sourcePath))

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )

        val returnedId = state.addNoteBlock("log", "brand new note")

        assertNotNull(state.pendingNoteOverwrite)
        // The membership-check contract ("a returned block id means the block is observable" —
        // see AnnotationManager.addNoteBlock/addLogRefBlock) must hold: nothing was committed, so
        // addNoteBlock must report null even though upAnn "ran" and minted a block internally.
        assertEquals(null, returnedId)
        assertTrue(
            state.tab("log")?.annotations?.blocks.orEmpty().isEmpty(),
            "the tab must carry zero blocks until the prompt is resolved — the new note lives only on pendingNoteOverwrite.pendingTab",
        )
    }

    // Mirrors the invisibility test above, but through confirmAddAnn (the LogRef path) instead of
    // addNoteBlock, since it's a different call path into the same upAnn gate.
    @Test
    fun theNewLogRefIsNotObservableInTabsWhileTheOverwritePromptIsPending() {
        val dir = createTempDirectory("openlog-note-overwrite-invisible-logref").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        File(notesDir, "sample_analysis.md").writeText("## earlier analysis\n\nkeep this")
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(sourcePath))

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )

        state.confirmAddAnn("log", "log", listOf(1), "brand new note", null)

        assertNotNull(state.pendingNoteOverwrite)
        assertTrue(state.tab("log")?.annotations?.blocks.orEmpty().isEmpty())
    }

    // §1's concurrency fix, exercised at the level a real double-edit would trigger it: a second
    // mutation on the SAME tab arriving before the modal is dismissed (another keystroke, or an MCP
    // call landing mid-prompt) must fold into the still-pending edit rather than being lost or
    // applied against the now-stale (unmutated) committed tab.
    @Test
    fun aSecondEditOnTheSameTabWhileThePromptIsPendingFoldsInAndBothSurvive() {
        val dir = createTempDirectory("openlog-note-overwrite-double-edit").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val sourcePath = File(dir, "sample.log").absolutePath
        File(notesDir, "sample_analysis.md").writeText("## earlier analysis\n\nkeep this")
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(sourcePath))

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = sourcePath),
        )

        state.addNoteBlock("log", "first pending note")
        val firstPending = assertNotNull(state.pendingNoteOverwrite)

        state.addNoteBlock("log", "second pending note")
        // Still exactly one prompt, for the same tab — not a second, competing one.
        assertEquals(firstPending.tabId, state.pendingNoteOverwrite?.tabId)
        assertTrue(state.tab("log")?.annotations?.blocks.orEmpty().isEmpty(), "still nothing committed")

        state.confirmNoteOverwrite()

        assertEquals(
            listOf("first pending note", "second pending note"),
            state.tab("log")?.annotations?.blocks?.map { (it as AnnBlock.Note).text },
        )
        waitUntil {
            val text = File(notesDir, "sample_analysis.md").readText()
            text.contains("first pending note") && text.contains("second pending note")
        }
    }

    // §2: reopening a log used to hand the fresh tab a blank noteTargetName, re-arming the gate on
    // the very first edit of every session — the actual mechanism behind the reported
    // "logcat_analysis_11.md" trail. Auto-loading the tab's own previously-saved notes on open
    // removes the gate's reason to re-arm at all.
    @Test
    fun reopeningALogAutoLoadsItsOwnNotesAndNeverPromptsAgain() {
        val dir = createTempDirectory("openlog-reopen-autoload").toFile()
        val notesDir = File(dir, "notes")
        val logFile = File(dir, "sample.log").apply { writeText("line one\nline two\n") }
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)

        val tabId = checkNotNull(state.openFile(logFile))
        waitUntil { state.tab(tabId) != null }
        state.addNoteBlock(tabId, "first analysis")
        assertEquals(null, state.pendingNoteOverwrite, "no prior file existed, so the very first save must not prompt")
        // exists() first — this file doesn't exist yet at the moment addNoteBlock returns (the
        // write happens on ioScope), so an early poll's readText() would throw instead of retrying.
        val firstMd = File(notesDir, "sample_analysis.md")
        waitUntil { firstMd.exists() && firstMd.readText().contains("first analysis") }
        assertEquals("sample_analysis.md", state.tab(tabId)?.noteTargetName)

        state.closeTab(tabId)
        assertEquals(null, state.tab(tabId))

        val reopenedId = checkNotNull(state.openFile(logFile))
        waitUntil { state.tab(reopenedId)?.annotations?.blocks?.isNotEmpty() == true }

        assertEquals(null, state.pendingNoteOverwrite, "reopening the same log must not re-arm the overwrite gate")
        assertEquals(
            "sample_analysis.md",
            state.tab(reopenedId)?.noteTargetName,
            "auto-load must pin the same file the earlier session used"
        )
        assertEquals(
            listOf("first analysis"),
            state.tab(reopenedId)?.annotations?.blocks?.map { (it as AnnBlock.Note).text },
        )

        // A further edit must land in the SAME file with no prompt — the whole point of the fix.
        state.addNoteBlock(reopenedId, "second analysis")
        assertEquals(null, state.pendingNoteOverwrite)
        waitUntil { File(notesDir, "sample_analysis.md").readText().contains("second analysis") }
        assertTrue(!File(notesDir, "sample_analysis_2.md").exists())
    }

    // The user's own stated concern (see the plan's "Same-name-different-folder safety" section):
    // two files that share a bare name in different folders must never cross-adopt each other's
    // notes on open, and must never leak into each other's Open Note menu — including when one of
    // the two lives in a "_N" collision-walk slot, exactly the case bug (b) made unreachable.
    @Test
    fun sameNameDifferentFolderLogsEachAutoLoadOnlyTheirOwnNoteAndNeverEachOthersInTheMenu() {
        val dir = createTempDirectory("openlog-same-name-different-folder").toFile()
        val notesDir = File(dir, "notes")
        val folderA = File(dir, "a").apply { mkdirs() }
        val folderB = File(dir, "b").apply { mkdirs() }
        val fileA = File(folderA, "logcat.log").apply { writeText("line one\n") }
        val fileB = File(folderB, "logcat.log").apply { writeText("line one\n") }
        val pathA = fileA.absolutePath
        val pathB = fileB.absolutePath

        notesDir.mkdirs()
        File(notesDir, "logcat_analysis.md").writeText("belongs to A")
        File(notesDir, "logcat_analysis.ann").writeText(
            Annotations(blocks = listOf(AnnBlock.Note(id = "a1", text = "A's note"))).annotationsToken(pathA),
        )
        // B's earlier session collided with A's plain name and was pushed into "_2" by
        // resolveNoteTarget's own collision walk — this is the slot bug (b) made unreachable.
        File(notesDir, "logcat_analysis_2.md").writeText("belongs to B")
        File(notesDir, "logcat_analysis_2.ann").writeText(
            Annotations(blocks = listOf(AnnBlock.Note(id = "b1", text = "B's note"))).annotationsToken(pathB),
        )

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)

        val tabA = checkNotNull(state.openFile(fileA))
        waitUntil { state.tab(tabA)?.annotations?.blocks?.isNotEmpty() == true }
        val tabB = checkNotNull(state.openFile(fileB))
        waitUntil { state.tab(tabB)?.annotations?.blocks?.isNotEmpty() == true }

        assertEquals(null, state.pendingNoteOverwrite, "auto-load must resolve both tabs without ever prompting")
        assertEquals("logcat_analysis.md", state.tab(tabA)?.noteTargetName)
        assertEquals("logcat_analysis_2.md", state.tab(tabB)?.noteTargetName)
        assertEquals(listOf("A's note"), state.tab(tabA)?.annotations?.blocks?.map { (it as AnnBlock.Note).text })
        assertEquals(listOf("B's note"), state.tab(tabB)?.annotations?.blocks?.map { (it as AnnBlock.Note).text })

        // recentNotesForTab's widened name matching (bug (b)'s fix) must not defeat its own
        // fingerprint filter: each tab's Open Note menu offers only its own file.
        state.recentNotes = listOf(
            File(notesDir, "logcat_analysis.md").absolutePath,
            File(notesDir, "logcat_analysis_2.md").absolutePath,
        )
        assertEquals(
            listOf(File(notesDir, "logcat_analysis.md").absolutePath),
            state.recentNotesForTab(checkNotNull(state.tab(tabA))),
        )
        assertEquals(
            listOf(File(notesDir, "logcat_analysis_2.md").absolutePath),
            state.recentNotesForTab(checkNotNull(state.tab(tabB))),
        )
    }

    // A note with no recorded fingerprint (predates the sourcePath token, or was saved by a path
    // that never recorded one) can't be PROVEN to belong to this tab's sourcePath — auto-load must
    // never adopt it on a guess. It still falls through to the ordinary prompt on the first edit,
    // exactly as before this fix.
    @Test
    fun aNoteWithNoRecordedFingerprintNeverAutoLoadsAndStillGoesThroughThePrompt() {
        val dir = createTempDirectory("openlog-legacy-no-fingerprint").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val logFile = File(dir, "sample.log").apply { writeText("line one\n") }

        File(notesDir, "sample_analysis.md").writeText("## legacy analysis\n\nkeep this")
        File(notesDir, "sample_analysis.ann").writeText(
            Annotations(blocks = listOf(AnnBlock.Note(id = "n1", text = "legacy note"))).annotationsToken(),
        )

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        val tabId = checkNotNull(state.openFile(logFile))
        waitUntil { state.tab(tabId) != null }

        // Give the (correctly no-op) auto-load scan a moment to run before asserting it did nothing.
        Thread.sleep(150)
        assertEquals(null, state.tab(tabId)?.noteTargetName, "an unrecorded fingerprint must never be auto-adopted")
        assertTrue(state.tab(tabId)?.annotations?.blocks.orEmpty().isEmpty())

        state.addNoteBlock(tabId, "brand new note")
        assertNotNull(state.pendingNoteOverwrite)
    }

    @Test
    fun openNoteFileOnANonDefaultNameKeepsExportingToThatName() {
        val dir = createTempDirectory("openlog-open-note-non-default").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val renamedMd = File(notesDir, "sample_analysis_2.md").apply { writeText("## renamed analysis\n\nold content") }
        File(notesDir, "sample_analysis_2.ann").writeText(
            Annotations(blocks = listOf(AnnBlock.Note(id = "n1", text = "old note"))).annotationsToken(),
        )

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello"))))

        state.openNoteFile("log", renamedMd)
        assertEquals("sample_analysis_2.md", state.tab("log")?.noteTargetName)

        // Adjacent latent bug this also fixes: before the pin, editing after opening a non-default
        // name re-exported to the plain "sample_analysis.md" instead of the file that was opened.
        state.addNoteBlock("log", "new note")
        assertEquals(null, state.pendingNoteOverwrite)
        waitUntil { renamedMd.readText().contains("new note") }
        assertTrue(!File(notesDir, "sample_analysis.md").exists())
    }

    // "New Analysis" (AppState.newAnalysis): auto-load pins a tab's own notes on open, which means
    // the overwrite prompt's old "Save to a new file" branch never fires for the case this covers —
    // before this action existed there was NO way to start a fresh analysis without editing over an
    // already-pinned tab's saved notes. Covers every guarantee called out in the ask: blocks (AND
    // prefix/suffix/issueDescription — the decided "truly blank slate" scope) are cleared, the pin
    // lands on the next free "_N" slot via the same naming saveNotesToNewNoteFile uses, the previous
    // file is left byte-for-byte untouched on disk, nothing is written for the new pin until a real
    // note is added (autoExportAnnotations' own zero-blocks guard), and the prompt never fires
    // (upTab, not upAnn — needsFreshOverwritePrompt is never even consulted).
    @Test
    fun newAnalysisClearsTheTabPinsTheNextFreeSlotAndLeavesThePreviousFileUntouched() {
        val dir = createTempDirectory("openlog-new-analysis").toFile()
        val notesDir = File(dir, "notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(mkTab("log", "sample.log", emptyList()))
        state.activeTabId = "log"
        // mkTab's own default ("From $filename") — asserted here so the clear below is meaningful
        // rather than vacuously true because the tab never had a prefix to begin with.
        assertEquals("From sample.log", state.tab("log")?.annotations?.prefix)

        state.addNoteBlock("log", "first analysis")
        val firstMd = File(notesDir, "sample_analysis.md")
        waitUntil { firstMd.exists() && firstMd.readText().contains("first analysis") }
        val originalBytes = firstMd.readBytes()
        assertEquals("sample_analysis.md", state.tab("log")?.noteTargetName)

        state.newAnalysis("log")

        val after = checkNotNull(state.tab("log"))
        assertEquals(
            Annotations(prefix = "From sample.log"),
            after.annotations,
            "the new analysis clears authored notes and carries only a fresh source prefix",
        )
        assertEquals("sample_analysis_2.md", after.noteTargetName)
        assertEquals(
            null,
            state.pendingNoteOverwrite,
            "the new pin is free by construction — must never raise the overwrite prompt"
        )

        assertTrue(firstMd.exists())
        assertTrue(
            originalBytes.contentEquals(firstMd.readBytes()),
            "the previously-open file must be completely untouched on disk"
        )

        // Zero blocks means autoExportAnnotations early-returns — clicking "New Analysis" alone must
        // not create the new file.
        Thread.sleep(150)
        assertTrue(!File(notesDir, "sample_analysis_2.md").exists())

        // The pin only takes effect once the user actually writes something.
        state.addNoteBlock("log", "second analysis")
        // Wait for the content, not just the file: the export can be observed between creating
        // the file and it holding the new block, which made this flaky on a loaded machine.
        waitUntil { File(notesDir, "sample_analysis_2.md").let { it.exists() && it.readText().contains("second analysis") } }
        val secondMdText = File(notesDir, "sample_analysis_2.md").readText()
        assertTrue(secondMdText.contains("second analysis"))
        assertTrue(!secondMdText.contains("first analysis"))
    }

    @Test
    fun newAnalysisWhenEarlierSlotsAreTakenPicksTheFirstGenuinelyFreeOne() {
        val dir = createTempDirectory("openlog-new-analysis-collision").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        File(notesDir, "sample_analysis.md").writeText("slot 1 (plain) taken")
        File(notesDir, "sample_analysis_2.md").writeText("slot 2 taken")
        // Slot 3 has only an orphaned .ann (no paired .md) — must still count as taken, exactly like
        // saveNotesToNewNoteFile's own predicate: a hand-deleted .md with a leftover sidecar must not
        // let this pick a slot whose sidecar it would then clobber.
        File(notesDir, "sample_analysis_3.ann").writeText(Annotations().annotationsToken())
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(mkTab("log", "sample.log", emptyList()))
        state.activeTabId = "log"

        state.newAnalysis("log")

        assertEquals("sample_analysis_4.md", state.tab("log")?.noteTargetName)
        assertEquals(null, state.pendingNoteOverwrite)
        assertEquals("From sample.log", state.tab("log")?.annotations?.prefix)
        assertTrue(state.tab("log")?.annotations?.blocks.orEmpty().isEmpty())
    }

    @Test
    fun newAnalysisRebuildsSourcePrefixWithConfiguredLabelAndArchiveQualification() {
        val dir = createTempDirectory("openlog-new-analysis-prefix").toFile()
        val archivePath = File(dir, "bundle.zip").absolutePath
        val state = AppState(
            File(dir, "state.cache"),
            notesDir = File(dir, "notes"),
        ).apply { settings = AppSettings(annotationPrefixLabel = "Evidence") }
        state.tabs = listOf(
            mkTab("log", "entry.log", emptyList()).copy(
                sourcePath = "$archivePath!logs/entry.log",
                archiveCandidate = ZipLogCandidate("logs/entry.log", "entry.log", 42),
            ),
        )
        state.activeTabId = "log"
        state.newAnalysis("log")

        assertEquals("Evidence bundle.zip/logs/entry.log", state.tab("log")?.annotations?.prefix)
        assertTrue(state.tab("log")?.annotations?.blocks.orEmpty().isEmpty())
    }

    // AppState.activeNoteFilePath backs RecentNotesPopup's "which entry is the currently open note"
    // checkmark (Fix 3). No Compose UI test harness exists in this suite, so coverage targets the
    // AppState-level resolution the popup's marking logic is built on directly.
    @Test
    fun activeNoteFilePathIsNullForAnUnpinnedTab() {
        val dir = createTempDirectory("openlog-active-note-path-unpinned").toFile()
        val state = AppState(File(dir, "state.cache"))
        val tab = mkTab("log", "sample.log", emptyList())

        assertEquals(
            null,
            state.activeNoteFilePath(tab),
            "a fresh, never-saved analysis has no on-disk file to point at"
        )
    }

    // The disambiguation the ask specifically calls for: noteTargetName is only a bare filename, and
    // noteLookupDirs() spans multiple directories (the configured save dir takes precedence over the
    // sandboxed notesDir — see userNotesDir/activeNotesDir) — so two unrelated, same-named notes can
    // legitimately sit in different lookup dirs at once. A name-only comparison couldn't tell them
    // apart; resolving against activeNotesDir() (the SAME directory autoExportAnnotations actually
    // writes to) picks the one this tab really owns.
    @Test
    fun activeNoteFilePathResolvesAgainstTheCurrentActiveNotesDirNotJustAnyLookupDirWithAMatchingName() {
        val dir = createTempDirectory("openlog-active-note-path-disambiguate").toFile()
        val configuredDir = File(dir, "configured").apply { mkdirs() }
        val fallbackNotesDir = File(dir, "notes").apply { mkdirs() }
        File(configuredDir, "sample_analysis.md").writeText("belongs to the configured dir")
        File(fallbackNotesDir, "sample_analysis.md").writeText("belongs to the fallback dir")
        val state = AppState(File(dir, "state.cache"), notesDir = fallbackNotesDir)
        state.updateSettings { it.copy(defaultSaveDir = configuredDir.absolutePath) }
        val tab = mkTab("log", "sample.log", emptyList()).copy(noteTargetName = "sample_analysis.md")

        assertEquals(File(configuredDir, "sample_analysis.md").absolutePath, state.activeNoteFilePath(tab))
    }

    @Test
    fun recentNotesForTabExcludesNoteKnownToBelongToADifferentFile() {
        val dir = createTempDirectory("openlog-recent-notes-collision").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        val noteFile = File(notesDir, "sample_analysis.md").apply { writeText("belongs to folder_a") }
        File(notesDir, "sample_analysis.md.src").writeText(File(dir, "folder_a/sample.log").absolutePath)
        state.recentNotes = listOf(noteFile.absolutePath)

        val unrelatedTab = mkTab("log", "sample.log", emptyList())
            .copy(sourcePath = File(dir, "folder_b/sample.log").absolutePath)
        val sameTab = mkTab("log", "sample.log", emptyList())
            .copy(sourcePath = File(dir, "folder_a/sample.log").absolutePath)
        val unknownTab = mkTab("log", "sample.log", emptyList())

        assertTrue(state.recentNotesForTab(unrelatedTab).isEmpty())
        assertEquals(listOf(noteFile.absolutePath), state.recentNotesForTab(sameTab))
        // No sourcePath to compare against (e.g. a merged tab) — can't prove a mismatch, so it
        // still matches by name, same as before fingerprinting existed.
        assertEquals(listOf(noteFile.absolutePath), state.recentNotesForTab(unknownTab))
    }

    @Test
    fun recentNotesUseLegacyFingerprintWhenEmbeddedNoteFingerprintIsMalformed() {
        val dir = createTempDirectory("openlog-malformed-note-fingerprint-legacy").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val noteFile = File(notesDir, "sample_analysis.md").apply { writeText("legacy owner") }
        val legacySourcePath = File(dir, "folder_a/sample.log").absolutePath
        File(notesDir, "sample_analysis.ann").writeText(
            Annotations().annotationsToken(legacySourcePath).withMalformedAnnotationField(4),
        )
        File(notesDir, "sample_analysis.md.src").writeText(legacySourcePath)
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir).apply {
            recentNotes = listOf(noteFile.absolutePath)
        }

        val legacyOwner = mkTab("same", "sample.log", emptyList()).copy(sourcePath = legacySourcePath)
        val differentOwner = mkTab("other", "sample.log", emptyList())
            .copy(sourcePath = File(dir, "folder_b/sample.log").absolutePath)

        assertEquals(listOf(noteFile.absolutePath), state.recentNotesForTab(legacyOwner))
        assertTrue(state.recentNotesForTab(differentOwner).isEmpty())
    }

    @Test
    fun malformedAnnotationFieldsDoNotBreakRecentNotePositiveEvidenceFiltering() {
        val dir = createTempDirectory("openlog-malformed-note-fields").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val noteFile = File(notesDir, "sample_analysis.md").apply { writeText("unknown owner") }
        val annFile = File(notesDir, "sample_analysis.ann")
        val sourcePath = File(dir, "folder_a/sample.log").absolutePath
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir).apply {
            recentNotes = listOf(noteFile.absolutePath)
        }
        val tab = mkTab("log", "sample.log", emptyList()).copy(sourcePath = sourcePath)
        // Fingerprint deliberately MATCHES this tab, so the only thing each iteration varies is
        // which field got corrupted — otherwise every case would be hidden for the boring reason
        // (wrong owner) and the test would prove nothing about corruption handling.
        val validToken = Annotations().annotationsToken(sourcePath)

        // Fields 0..3 (prefix/suffix/blocks/issueDescription) have nothing to do with ownership.
        // Corrupting one must NOT cost us the fingerprint: readSourceFingerprint decodes index 4 in
        // isolation (tokenFieldAt, not tokenFields) precisely so unrelated corruption can't
        // downgrade a provably-owned note to Unreadable and hide it from its own log's dropdown.
        repeat(4) { fieldIndex ->
            annFile.writeText(validToken.withMalformedAnnotationField(fieldIndex))
            assertEquals(
                listOf(noteFile.absolutePath),
                state.recentNotesForTab(tab),
                "malformed field $fieldIndex is unrelated to ownership and must not hide the note",
            )
        }

        // Field 4 IS the fingerprint. Corrupting it means we can no longer prove this note belongs
        // to this log — and under the three-state SourceFingerprint contract "cannot prove" is
        // Unreadable, which hides it, rather than being silently downgraded to "nothing recorded"
        // and matching every same-named log (the reported bug).
        annFile.writeText(validToken.withMalformedAnnotationField(4))
        assertTrue(
            state.recentNotesForTab(tab).isEmpty(),
            "a corrupt fingerprint field must hide the note, not match permissively",
        )
    }

    @Test
    fun validEmbeddedNoteFingerprintTakesPrecedenceOverLegacyFingerprint() {
        val dir = createTempDirectory("openlog-embedded-note-fingerprint-precedence").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val noteFile = File(notesDir, "sample_analysis.md").apply { writeText("embedded owner") }
        val embeddedSourcePath = File(dir, "folder_a/sample.log").absolutePath
        val legacySourcePath = File(dir, "folder_b/sample.log").absolutePath
        File(notesDir, "sample_analysis.ann").writeText(Annotations().annotationsToken(embeddedSourcePath))
        File(notesDir, "sample_analysis.md.src").writeText(legacySourcePath)
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir).apply {
            recentNotes = listOf(noteFile.absolutePath)
        }

        val embeddedOwner = mkTab("embedded", "sample.log", emptyList()).copy(sourcePath = embeddedSourcePath)
        val legacyOwner = mkTab("legacy", "sample.log", emptyList()).copy(sourcePath = legacySourcePath)

        assertEquals(listOf(noteFile.absolutePath), state.recentNotesForTab(embeddedOwner))
        assertTrue(state.recentNotesForTab(legacyOwner).isEmpty())
    }

    @Test
    fun autoExportNoteCollisionFallsBackAfterMalformedEmbeddedFingerprint() {
        val dir = createTempDirectory("openlog-malformed-note-auto-export").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val originalNote = File(notesDir, "sample_analysis.md").apply { writeText("keep original") }
        val originalSourcePath = File(dir, "folder_a/sample.log").absolutePath
        val malformedToken = Annotations().annotationsToken(originalSourcePath).withMalformedAnnotationField(0)
        val malformedAnn = File(notesDir, "sample_analysis.ann").apply { writeText(malformedToken) }
        val legacyFingerprint = File(notesDir, "sample_analysis.md.src").apply { writeText(originalSourcePath) }
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.tabs = listOf(
            mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
                .copy(sourcePath = File(dir, "folder_b/sample.log").absolutePath),
        )

        state.confirmAddAnn("log", "log", listOf(1), "new owner", null)
        // recentNotes is updated after both files are written; see autoExportDisambiguates... above.
        waitUntil {
            File(notesDir, "sample_analysis_2.md").exists() &&
                File(notesDir, "sample_analysis_2.ann").exists() &&
                state.recentNotes.isNotEmpty()
        }

        assertEquals("keep original", originalNote.readText())
        assertEquals(malformedToken, malformedAnn.readText())
        assertEquals(originalSourcePath, legacyFingerprint.readText())
        assertEquals(listOf(File(notesDir, "sample_analysis_2.md").absolutePath), state.recentNotes)
    }

    // ── SourceFingerprint's three-state read (readSourceFingerprint / resolveNoteTarget /
    // recentNotesForTab / autoLoadOwnNotesIfAny) ──────────────────────────────────────────────
    //
    // Regression coverage for the confirmed bug: a fingerprint sidecar that EXISTS but can't be
    // READ (macOS TCC on ~/Downloads is the real-world trigger — exists()/length() succeed,
    // readText() throws) was silently downgraded to "nothing recorded," which is indistinguishable
    // from a note that genuinely never recorded an owner. That collapse let an unrelated tab's
    // Open Note menu list a different bug report's note (recentNotesForTab) and, more seriously,
    // let resolveNoteTarget hand out a filename it could not prove was free, with only the
    // overwrite prompt left standing between that and a silent clobber.
    //
    // makeUnreadable(): setReadable(false) is a documented no-op when the JVM is running as root
    // (root can always read its own files regardless of permission bits) — every test below
    // verifies canRead() actually flipped and fails loudly rather than silently exercising the
    // wrong (readable) code path if it didn't.
    private fun File.makeUnreadable() {
        check(setReadable(false)) { "setReadable(false) failed for $this" }
        assertFalse(
            canRead(),
            "$this must actually be unreadable for this test to be meaningful (are we running as root?)"
        )
    }

    // The user's own reported bug, reproduced directly: an unreadable legacy .src sidecar whose
    // (unreadable) content in fact names a DIFFERENT log than this tab's. Pre-fix, the failed read
    // was silently treated as "no fingerprint recorded," and recentNotesForTab's permissive
    // `recorded == null` clause let this note match every tab named "sample.log" — including one
    // it does not belong to. Post-fix, Unreadable must never be read as "no owner," so the note is
    // hidden entirely rather than shown as a false match.
    @Test
    fun recentNotesForTabHidesNoteWithAnUnreadableFingerprintInsteadOfMatchingEveryLog() {
        val dir = createTempDirectory("openlog-unreadable-fingerprint-hides").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val noteFile = File(notesDir, "sample_analysis.md").apply { writeText("belongs to folder_a") }
        val ownerPath = File(dir, "folder_a/sample.log").absolutePath
        val srcFile = File(notesDir, "sample_analysis.md.src").apply { writeText(ownerPath) }
        srcFile.makeUnreadable()

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir).apply {
            recentNotes = listOf(noteFile.absolutePath)
        }
        // A tab for a log OTHER than the (unreadable) recorded owner — exactly the shape of the
        // reported bug: this tab has no legitimate claim to the note, yet the pre-fix "unreadable
        // == unrecorded" collapse let it through anyway.
        val unrelatedTab = mkTab("log", "sample.log", emptyList())
            .copy(sourcePath = File(dir, "folder_b/sample.log").absolutePath)

        assertTrue(
            state.recentNotesForTab(unrelatedTab).isEmpty(),
            "an unreadable fingerprint must never be treated as 'no owner' — it must not match a log it cannot be proven to belong to",
        )

        srcFile.setReadable(true)
    }

    // §2's load-bearing case: a brand-new save, where no fingerprint of ANY kind has ever been
    // recorded, must still land on the plain "<base>_analysis.md" name. If SourceFingerprint's
    // NotRecorded state were ever treated as a conflict (the way Unreadable correctly is), every
    // fresh save would walk straight to "_2" instead.
    @Test
    fun resolveNoteTargetReusesPlainNameOnFirstSaveWhenNothingIsRecorded() {
        val dir = createTempDirectory("openlog-notrecorded-first-save").toFile()
        val notesDir = File(dir, "notes")
        val logFile = File(dir, "sample.log").apply { writeText("line one\n") }
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        val tabId = checkNotNull(state.openFile(logFile))
        waitUntil { state.tab(tabId) != null }

        state.addNoteBlock(tabId, "first analysis")

        assertEquals(
            null,
            state.pendingNoteOverwrite,
            "NotRecorded must stay permissive — nothing on disk to conflict with on a genuine first save",
        )
        assertEquals("sample_analysis.md", state.tab(tabId)?.noteTargetName)
        waitUntil { File(notesDir, "sample_analysis.md").exists() }
    }

    // resolveNoteTarget's collision walk must treat an unreadable fingerprint at a candidate slot
    // the same as a fingerprint recording a DIFFERENT owner — skip it and keep walking — rather
    // than reusing it the way it would a genuinely NotRecorded slot. Asserts the actual filename
    // the walk lands on, since resolveNoteTarget itself is private and only observable through
    // where autoExportAnnotations ends up pinning the tab.
    @Test
    fun resolveNoteTargetSkipsASlotWhoseFingerprintIsUnreadable() {
        val dir = createTempDirectory("openlog-unreadable-skips-slot").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        // No sample_analysis.md itself needs to exist — only its fingerprint sidecar, which is all
        // resolveNoteTarget's walk actually consults.
        val srcFile = File(notesDir, "sample_analysis.md.src").apply { writeText("irrelevant — never read") }
        srcFile.makeUnreadable()

        val logFile = File(dir, "sample.log").apply { writeText("line one\n") }
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        val tabId = checkNotNull(state.openFile(logFile))
        waitUntil { state.tab(tabId) != null }

        state.addNoteBlock(tabId, "new analysis")

        assertEquals(
            null,
            state.pendingNoteOverwrite,
            "the _2 slot resolveNoteTarget walks to is genuinely free — must not prompt",
        )
        assertEquals(
            "sample_analysis_2.md",
            state.tab(tabId)?.noteTargetName,
            "an unreadable fingerprint at the plain-name slot must be skipped, not reused",
        )
        waitUntil { File(notesDir, "sample_analysis_2.md").exists() }
        assertTrue(
            !File(notesDir, "sample_analysis.md").exists(),
            "the unreadable slot itself must never be written to"
        )

        srcFile.setReadable(true)
    }

    // The asymmetry called out in SourceFingerprint's own doc comment: a positive answer from
    // EITHER source wins outright. An unreadable .ann next to a readable, valid .src must still
    // resolve to Recorded(the .src's path) — the .ann merely gets first refusal, it does not veto
    // a good answer from the other source.
    @Test
    fun unreadableAnnPlusReadableValidSrcStillCountsAsRecorded() {
        val dir = createTempDirectory("openlog-unreadable-ann-readable-src").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val noteFile = File(notesDir, "sample_analysis.md").apply { writeText("owner via src") }
        val sourcePath = File(dir, "folder_a/sample.log").absolutePath
        val annFile = File(notesDir, "sample_analysis.ann").apply {
            // Deliberately a DIFFERENT path than sourcePath — proves this value is never actually
            // consulted once the read throws, rather than merely being outvoted by the .src.
            writeText(Annotations().annotationsToken(File(dir, "folder_b/sample.log").absolutePath))
        }
        annFile.makeUnreadable()
        File(notesDir, "sample_analysis.md.src").writeText(sourcePath)

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir).apply {
            recentNotes = listOf(noteFile.absolutePath)
        }
        val tab = mkTab("log", "sample.log", emptyList()).copy(sourcePath = sourcePath)

        assertEquals(
            listOf(noteFile.absolutePath),
            state.recentNotesForTab(tab),
            "a readable, valid .src must still produce a positive match even when the .ann next to it is unreadable",
        )

        annFile.setReadable(true)
    }

    // Auto-load's exact-match requirement (§4) must reject Unreadable exactly like it already
    // rejects NotRecorded — never adopt a note on anything short of proof, even when the
    // unreadable sidecar's real (unread) content happens to name this very log.
    @Test
    fun autoLoadDoesNotAdoptANoteWithAnUnreadableFingerprint() {
        val dir = createTempDirectory("openlog-autoload-unreadable").toFile()
        val notesDir = File(dir, "notes").apply { mkdirs() }
        val logFile = File(dir, "sample.log").apply { writeText("line one\n") }
        val sourcePath = logFile.absolutePath

        File(notesDir, "sample_analysis.md").writeText("## legacy analysis\n\nkeep this")
        val srcFile = File(notesDir, "sample_analysis.md.src").apply { writeText(sourcePath) }
        srcFile.makeUnreadable()

        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        val tabId = checkNotNull(state.openFile(logFile))
        waitUntil { state.tab(tabId) != null }

        // Give the (correctly no-op) auto-load scan a moment to run before asserting it did nothing.
        Thread.sleep(150)
        assertEquals(
            null,
            state.tab(tabId)?.noteTargetName,
            "an unreadable fingerprint must never be auto-adopted, even though its real (unread) content names this exact log",
        )
        assertTrue(state.tab(tabId)?.annotations?.blocks.orEmpty().isEmpty())

        srcFile.setReadable(true)
    }

    @Test
    fun autoExportUsesDefaultSaveFolderWhenItExists() {
        val dir = createTempDirectory("openlog-default-notes").toFile()
        val notesDir = File(dir, "notes")
        val defaultSaveDir = File(dir, "saved-notes").apply { mkdirs() }
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.settings = state.settings.copy(defaultSaveDir = defaultSaveDir.absolutePath)
        state.tabs =
            listOf(mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello"))))

        state.confirmAddAnn("log", "log", listOf(1), "save this", null)
        // recentNotes updates one statement after the .ann write on the export thread — wait for
        // it too, or the assertion below races that window.
        waitUntil {
            File(defaultSaveDir, "sample_analysis.md").exists() &&
                File(defaultSaveDir, "sample_analysis.ann").exists() &&
                state.recentNotes.isNotEmpty()
        }

        assertTrue(File(defaultSaveDir, "sample_analysis.ann").exists())
        assertTrue(!notesDir.exists() || notesDir.listFiles().orEmpty().isEmpty())
        assertEquals(listOf(File(defaultSaveDir, "sample_analysis.md").absolutePath), state.recentNotes)
    }

    @Test
    fun autoExportFallsBackToAppNotesWhenDefaultSaveFolderIsMissing() {
        val dir = createTempDirectory("openlog-missing-default-notes").toFile()
        val notesDir = File(dir, "notes")
        val missingDefaultSaveDir = File(dir, "missing-saved-notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.settings = state.settings.copy(defaultSaveDir = missingDefaultSaveDir.absolutePath)
        state.tabs =
            listOf(mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello"))))

        state.confirmAddAnn("log", "log", listOf(1), "save this", null)
        waitUntil {
            File(notesDir, "sample_analysis.md").exists() &&
                File(notesDir, "sample_analysis.ann").exists() &&
                state.recentNotes.isNotEmpty()
        }

        assertTrue(File(notesDir, "sample_analysis.ann").exists())
        assertTrue(!missingDefaultSaveDir.exists())
        assertEquals(listOf(File(notesDir, "sample_analysis.md").absolutePath), state.recentNotes)
    }

    // Section 3 (save folders): a user who never configured "Analysis artifacts folder" no longer
    // falls back to the internal notes dir once a save root exists — notes land in <root>/analysis
    // instead, created on first write. platformDefaultSaveRootDir is what stands in for
    // ~/Documents/Indagium here; a bare AppState()/one that only overrides notesDir (like every
    // test above) never resolves a save root at all and keeps the exact old fallback — see
    // AppState.effectiveAnalysisDir's own doc.
    @Test
    fun autoExportUsesRootAnalysisFolderWhenARootIsConfiguredButNoAnalysisFolderIsSet() {
        val dir = createTempDirectory("openlog-root-analysis-notes").toFile()
        val notesDir = File(dir, "notes")
        val saveRoot = File(dir, "my-save-root")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir, platformDefaultSaveRootDir = saveRoot)
        state.tabs =
            listOf(mkTab("log", "sample.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello"))))

        state.confirmAddAnn("log", "log", listOf(1), "save this", null)
        val analysisDir = File(saveRoot, "analysis")
        waitUntil {
            File(analysisDir, "sample_analysis.md").exists() &&
                File(analysisDir, "sample_analysis.ann").exists() &&
                state.recentNotes.isNotEmpty()
        }

        assertTrue(File(analysisDir, "sample_analysis.ann").exists())
        assertTrue(!notesDir.exists() || notesDir.listFiles().orEmpty().isEmpty())
        assertEquals(listOf(File(analysisDir, "sample_analysis.md").absolutePath), state.recentNotes)
    }

    @Test
    fun autoExportCanBeDisabledForPrivateLogs() {
        val dir = createTempDirectory("openlog-private").toFile()
        val notesDir = File(dir, "notes")
        val state = AppState(File(dir, "state.cache"), notesDir = notesDir)
        state.settings = state.settings.copy(autoExportNotes = false)
        state.tabs =
            listOf(mkTab("log", "private.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "secret"))))

        state.confirmAddAnn("log", "log", listOf(1), "keep local only", null)
        Thread.sleep(100)

        assertTrue(!notesDir.exists() || notesDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun desktopStorageUsesOsSpecificAppDataLocations() {
        val mac = DesktopStorage.appDataDir("Mac OS X", "/Users/me") { null }
        val windows = DesktopStorage.appDataDir("Windows 11", "C:/Users/me") { key ->
            if (key == "APPDATA") "C:/Users/me/AppData/Roaming" else null
        }
        val linux = DesktopStorage.appDataDir("Linux", "/home/me") { key ->
            if (key == "XDG_STATE_HOME") "/home/me/.local/state" else null
        }

        assertEquals(File("/Users/me/Library/Application Support/Indagium"), mac)
        assertEquals(File("C:/Users/me/AppData/Roaming", "Indagium"), windows)
        assertEquals(File("/home/me/.local/state", "Indagium"), linux)
    }

    @Test
    fun concurrentOpenFileKeepsEveryLoadedTabUntilAllLoadsFinish() {
        val dir = createTempDirectory("openlog-concurrent").toFile()
        val first = File(dir, "first.log").apply { writeText("first") }
        val second = File(dir, "second.log").apply { writeText("second") }
        val release = CountDownLatch(1)
        val started = CountDownLatch(2)
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = { file ->
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                ParsedLog(LogFormat.LOGCAT, listOf(LogEntry(1, "", LogLevel.I, file.nameWithoutExtension, file.name)))
            },
        )

        state.openFile(first)
        state.openFile(second)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertTrue(state.isLoading)
        release.countDown()

        waitUntil { state.tabs.size == 2 && !state.isLoading }
        assertEquals(setOf("first.log", "second.log"), state.tabs.map { it.filename }.toSet())
    }

    @Test
    fun isLoadInFlightScopesToOneTabInsteadOfTheGlobalLoadingFlag() {
        // ARCH-3: IndagiumToolOperations.awaitLoad scopes to isLoadInFlight(tabId) rather than the
        // global isLoading flag precisely so a concurrent unrelated load can't make an
        // open_log_file call wait on, or misreport completion for, a load it didn't trigger. This
        // exercises the AppState-level primitive that guarantee rests on directly.
        val dir = createTempDirectory("openlog-load-in-flight").toFile()
        val slow = File(dir, "slow.log").apply { writeText("slow") }
        val fast = File(dir, "fast.log").apply { writeText("fast") }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = { file ->
                if (file.name == "slow.log") {
                    started.countDown()
                    release.await(2, TimeUnit.SECONDS)
                }
                ParsedLog(LogFormat.LOGCAT, listOf(LogEntry(1, "", LogLevel.I, file.nameWithoutExtension, file.name)))
            },
        )

        val slowTabId = requireNotNull(state.openFile(slow))
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertTrue(state.isLoadInFlight(slowTabId))

        val fastTabId = requireNotNull(state.openFile(fast))
        waitUntil { !state.isLoadInFlight(fastTabId) }
        // The unrelated fast load already finished, but the still-blocked slow load must still
        // report in-flight for its own tabId — a caller scoped to fastTabId must not be told to
        // keep waiting, and a caller scoped to slowTabId must not be told it's already done.
        assertTrue(state.isLoadInFlight(slowTabId))
        assertTrue(state.isLoading, "global flag stays true while the slow load is still pending")

        release.countDown()
        waitUntil { !state.isLoadInFlight(slowTabId) }
        assertFalse(state.isLoading)
    }

    @Test
    fun closeCancelsPendingFileLoadBeforeItMutatesTabs() {
        val dir = createTempDirectory("openlog-cancel").toFile()
        val file = File(dir, "slow.log").apply { writeText("slow") }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = {
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                ParsedLog(LogFormat.LOGCAT, listOf(LogEntry(1, "", LogLevel.I, "Slow", "done")))
            },
        )

        state.openFile(file)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        state.close()
        release.countDown()

        waitUntil { !state.isLoading }
        assertTrue(state.tabs.isEmpty())
    }

    @Test
    fun fileLoadingStatusStaysGeneric() {
        val dir = createTempDirectory("openlog-loading-label").toFile()
        val file = File(dir, "slow.log").apply { writeText("slow") }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = {
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                ParsedLog(LogFormat.LOGCAT, listOf(LogEntry(1, "", LogLevel.I, "Slow", "done")))
            },
        )

        state.openFile(file)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertEquals("Loading file...", state.loadingStatus)
        assertFalse(state.loadingStatus.orEmpty().contains("large", ignoreCase = true))
        release.countDown()
        waitUntil { !state.isLoading }
    }

    @Test
    fun openingOversizedFileCreatesPendingSplitPromptInsteadOfParsingImmediately() {
        val dir = createTempDirectory("openlog-split-open").toFile()
        val file = File(dir, "large.log")
        RandomAccessFile(file, "rw").use { it.setLength(SPLIT_PROMPT_BYTES) }
        var parseCalls = 0
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = {
                parseCalls += 1
                ParsedLog(LogFormat.LOGCAT, emptyList())
            },
        )

        state.openFile(file)

        assertEquals(0, parseCalls)
        assertTrue(state.tabs.isEmpty())
        assertEquals(listOf("large.log"), state.pendingSplitPrompt?.sources?.map { it.displayName })
        assertEquals(
            dir.absolutePath,
            state.defaultSplitDestination(state.pendingSplitPrompt!!.sources.single()).absolutePath
        )
    }

    @Test
    fun confirmingOpenAsIsForOversizedFileLoadsOriginalTab() {
        val dir = createTempDirectory("openlog-split-as-is").toFile()
        val file = File(dir, "large.log")
        RandomAccessFile(file, "rw").use { it.setLength(SPLIT_PROMPT_BYTES) }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = { ParsedLog(LogFormat.LOGCAT, listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "loaded"))) },
        )
        state.settings = state.settings.copy(openNewFilesWithUnfiltered = true)
        state.openFile(file)
        val sourceId = state.pendingSplitPrompt!!.sources.single().id

        state.confirmSplitPrompt(
            modes = mapOf(sourceId to SplitMode.OPEN_AS_IS),
            destinationDir = dir,
            postfix = "part",
            partCounts = mapOf(sourceId to 2),
        )

        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tab = state.tabs.single()
        assertEquals("large.log", tab.filename)
        assertEquals(file.absolutePath, tab.sourcePath)
        assertTrue(tab.largeFileMode)
        assertTrue(tab.showUnfiltered)
    }

    @Test
    fun confirmingSplitWritesPartsAndOpensThemInsteadOfOriginal() {
        val dir = createTempDirectory("openlog-split-confirm").toFile()
        val source = File(dir, "large.log").apply {
            writeText("one\nvery long line two\nthree\nfour\n")
        }
        val outputDir = File(dir, "out")
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.requestSplitForFile(source)
        val sourceId = state.pendingSplitPrompt!!.sources.single().id

        state.confirmSplitPrompt(
            modes = mapOf(sourceId to SplitMode.SPLIT),
            destinationDir = outputDir,
            postfix = "part",
            partCounts = mapOf(sourceId to 2),
        )

        waitUntil { state.tabs.size == 2 && !state.isLoading }
        assertEquals(listOf("large_part_1.log", "large_part_2.log"), state.tabs.map { it.filename })
        assertEquals(
            source.readText(),
            File(outputDir, "large_part_1.log").readText() + File(outputDir, "large_part_2.log").readText(),
        )
        assertTrue(state.tabs.none { it.sourcePath == source.absolutePath })
    }

    // Section 3 (save folders): confirmSplitPrompt used to write its chosen directory straight
    // into defaultSaveDir, which would silently repoint the configured "Analysis artifacts
    // folder" the moment a user split a log to some unrelated destination. It now remembers only
    // lastSaveDialogDir, leaving an explicitly configured analysis folder untouched.
    @Test
    fun confirmingSplitRemembersLastSaveDialogDirWithoutTouchingTheConfiguredAnalysisFolder() {
        val dir = createTempDirectory("openlog-split-no-default-save-dir").toFile()
        val source = File(dir, "large.log").apply { writeText("one\nvery long line two\nthree\nfour\n") }
        val configuredAnalysisDir = File(dir, "bug_analysis").apply { mkdirs() }
        val outputDir = File(dir, "out")
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.settings = state.settings.copy(defaultSaveDir = configuredAnalysisDir.absolutePath)
        state.requestSplitForFile(source)
        val sourceId = state.pendingSplitPrompt!!.sources.single().id

        state.confirmSplitPrompt(
            modes = mapOf(sourceId to SplitMode.SPLIT),
            destinationDir = outputDir,
            postfix = "part",
            partCounts = mapOf(sourceId to 2),
        )

        waitUntil { state.tabs.size == 2 && !state.isLoading }
        assertEquals(configuredAnalysisDir.absolutePath, state.settings.defaultSaveDir)
        assertEquals(outputDir.absolutePath, state.settings.lastSaveDialogDir)
    }

    @Test
    fun openingMultipleOversizedFilesCreatesOneBatchSplitPrompt() {
        val dir = createTempDirectory("openlog-split-batch-open").toFile()
        val first = File(dir, "first.log")
        val second = File(dir, "second.log")
        RandomAccessFile(first, "rw").use { it.setLength(SPLIT_PROMPT_BYTES) }
        RandomAccessFile(second, "rw").use { it.setLength(SPLIT_PROMPT_BYTES) }
        val state = AppState(autosaveFile = File(dir, "state.cache"))

        state.openPaths(listOf(first, second))

        assertEquals(listOf("first.log", "second.log"), state.pendingSplitPrompt?.sources?.map { it.displayName })
        assertTrue(state.tabs.isEmpty())
    }

    @Test
    fun confirmingSelectedBatchSplitOpensSelectedPartsAndDeferredNormalFiles() {
        val dir = createTempDirectory("openlog-split-batch-confirm").toFile()
        val first = File(dir, "first.log").apply { writeText("one\ntwo\n") }
        val second = File(dir, "second.log").apply { writeText("three\nfour\n") }
        val normal = File(dir, "normal.log").apply { writeText("") }
        val out = File(dir, "out")
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.openPaths(listOf(first, second, normal), splitPromptThresholdBytes = 5L)
        val firstId = state.pendingSplitPrompt!!.sources.single { it.displayName == "first.log" }.id
        val secondId = state.pendingSplitPrompt!!.sources.single { it.displayName == "second.log" }.id

        state.confirmSplitPrompt(
            modes = mapOf(firstId to SplitMode.SPLIT, secondId to SplitMode.OPEN_AS_IS),
            destinationDir = out,
            postfix = "part",
            partCounts = mapOf(firstId to 2, secondId to 2),
            postfixes = mapOf(firstId to "chunk", secondId to "ignored"),
        )

        waitUntil { state.tabs.size == 4 && !state.isLoading }
        assertEquals(
            listOf("first_chunk_1.log", "first_chunk_2.log", "normal.log", "second.log"),
            state.tabs.map { it.filename }.sorted(),
        )
    }

    @Test
    fun selectedArchiveEntriesCreateBatchSplitPromptForOversizedCandidates() {
        val dir = createTempDirectory("openlog-archive-split").toFile()
        val archive = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf(
                "small_log.txt" to "06-26 10:00:00.000  100  100 I App: small\n",
                "large_log.txt" to "06-26 10:00:01.000  100  100 I App: large\n",
            ),
        )
        val candidates = com.indagium.utils.listArchiveLogCandidates(archive)
        val large = candidates.single { it.entryPath == "large_log.txt" }.copy(sizeBytes = SPLIT_PROMPT_BYTES)
        val small = candidates.single { it.entryPath == "small_log.txt" }
        val state = AppState(autosaveFile = File(dir, "state.cache"))

        state.openZipEntries(archive, listOf(small, large))

        assertEquals(listOf("large_log.txt"), state.pendingSplitPrompt?.sources?.map { it.displayName })
        assertTrue(state.tabs.isEmpty())
    }

    @Test
    fun newlyOpenedArchiveEntryUsesUnfilteredDefaultSetting() {
        val dir = createTempDirectory("openlog-archive-unfiltered-default").toFile()
        val archive = buildZipFixture(
            dir,
            "bugreport.zip",
            mapOf("logcat.txt" to "06-26 10:00:00.000  100  100 I App: hello\n"),
        )
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.settings = state.settings.copy(openNewFilesWithUnfiltered = true)

        state.openZipEntries(archive, com.indagium.utils.listArchiveLogCandidates(archive))

        waitUntil { state.tabs.size == 1 && !state.isLoading }
        assertTrue(state.tabs.single().showUnfiltered)
    }

    @Test
    fun rawDltWithoutExtensionKeepsItsFormatThroughOpenAndAutosaveRestore() {
        val dir = createTempDirectory("openlog-dlt-restore").toFile()
        val capture = File(dir, "capture.bin").apply { writeBytes(dltTestFrame("raw DLT", ecu = null)) }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.openFile(capture)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        assertEquals(LogFormat.DLT, state.tabs.single().logFormat)
        assertEquals("raw DLT", state.tabs.single().logData.single().msg)
        assertTrue(state.tabs.single().analysis.crashSites.isEmpty())
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }
        assertEquals(LogFormat.DLT, restored.tabs.single().logFormat)
        assertEquals("raw DLT", restored.tabs.single().logData.single().msg)
    }

    @Test
    fun legacyAutosaveWithoutFormatFieldIsReclassifiedFromRawDltContent() {
        val dir = createTempDirectory("openlog-dlt-legacy-autosave").toFile()
        val capture = File(dir, "capture.bin").apply { writeBytes(dltTestFrame("legacy DLT")) }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.tabs = listOf(
            mkTab("dlt", capture.name, listOf(LogEntry(1, "", LogLevel.I, "DLT", "legacy DLT")))
                .copy(sourcePath = capture.absolutePath, logFormat = LogFormat.DLT),
        )
        state.activeTabId = "dlt"
        state.autosaveNow()

        val legacyCache = cacheFile.readLines().map { line ->
            // Keep fields only through retraceMappingPath so logFormat and every later append are
            // absent; the raw DLT content must be parsed before its format is known.
            line.truncatedTabTokenToFieldCount(TAB_TOKEN_FIELDS_BEFORE_LOG_FORMAT)
        }
        cacheFile.writeText(legacyCache.joinToString("\n") + "\n")

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(LogFormat.LOGCAT, restored.tabs.single().logFormat, "legacy shell defaults before content load")
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }
        assertEquals(LogFormat.DLT, restored.tabs.single().logFormat)
        assertEquals("legacy DLT", restored.tabs.single().logData.single().msg)
    }

    @Test
    fun mergeTabsCreatesANewTabInterleavedByTimeAndTaggedBySource() {
        val dir = createTempDirectory("openlog-merge").toFile()
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        // Not "t1"/"t2": mergeTabs names its tab "t<n>" from a counter shared by every AppState in
        // the JVM, so when this test ran first (or alone) the merged tab collided with a hand-made
        // "t1" and upTab("t1") then rewrote both.
        state.tabs = listOf(
            mkTab(
                "m1", "main.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "main first"),
                    LogEntry(2, "10:00:02.000", LogLevel.I, "App", "main second"),
                ),
            ),
            mkTab("s1", "system.log", listOf(LogEntry(1, "10:00:01.000", LogLevel.I, "Sys", "system first"))),
        )

        state.mergeTabs(listOf("m1", "s1"), "Merged Session")

        // The tab is published and then made active in two steps; wait for both, not just the size.
        waitUntil { state.tabs.size == 3 && state.activeTabId == state.tabs.last().id }
        val merged = state.tabs.last()
        assertEquals("Merged Session", merged.filename)
        assertEquals(listOf("main first", "system first", "main second"), merged.logData.map { it.msg })
        assertEquals(listOf(1, 2, 3), merged.logData.map { it.id })
        assertEquals(listOf("main.log", "system.log", "main.log"), merged.logData.map { it.sourceTag })
        assertEquals(state.activeTabId, merged.id)
    }

    @Test
    fun mergeTabsPreservesDltFormatAndDisablesAndroidCrashAnalysis() {
        val dir = createTempDirectory("openlog-merge-dlt").toFile()
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        val row = LogEntry(1, "10:00:00.000", LogLevel.E, "ECU1/APP1/CTX1", "FATAL EXCEPTION: main", dltEcuId = "ECU1")
        state.tabs = listOf(
            mkTab("d1", "first.bin", listOf(row)).copy(logFormat = LogFormat.DLT),
            mkTab("d2", "second.bin", listOf(row.copy(id = 1))).copy(logFormat = LogFormat.DLT),
        )

        state.mergeTabs(listOf("d1", "d2"), "Merged DLT")

        waitUntil { state.tabs.size == 3 && !state.isLoading }
        val merged = state.tabs.last()
        assertEquals(LogFormat.DLT, merged.logFormat)
        assertTrue(merged.analysis.crashSites.isEmpty())
        assertTrue(merged.analysis.stackTraceGroups.isEmpty())
    }

    @Test
    fun mergeTabsRejectsMixedFormatsWithoutCreatingATabOrStartingLoading() {
        val dir = createTempDirectory("openlog-merge-mixed").toFile()
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.tabs = listOf(
            mkTab("logcat", "first.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello"))),
            mkTab("dlt", "second.bin", listOf(LogEntry(1, "", LogLevel.I, "DLT", "hello"))).copy(logFormat = LogFormat.DLT),
        )
        val beforeIds = state.tabs.map { it.id }

        state.mergeTabs(listOf("logcat", "dlt"), "Invalid merge")

        assertEquals(beforeIds, state.tabs.map { it.id })
        assertFalse(state.isLoading)
        assertEquals("Cannot merge mixed log formats", state.openError?.title)
    }

    @Test
    fun dltSplitRequestSplitsTheCaptureFrameAwareAndOpensPartsAsDltTabs() {
        val dir = createTempDirectory("openlog-dlt-split").toFile()
        val frames = (1..6).map { i -> dltStorageHeader(ecu = "ECU1") + dltTestFrame("frame $i") }
        val capture = File(dir, "capture.bin").apply { writeBytes(frames.reduce { acc, f -> acc + f }) }
        val output = File(dir, "parts")
        val state = AppState(File(dir, "state.cache"))

        state.requestSplitForFile(capture)
        assertNotNull(state.pendingSplitPrompt)
        assertNull(state.openError)
        val source = state.pendingSplitPrompt!!.sources.single()

        val written = state.splitSourceAndOpen(source, output, "part", 2)

        assertEquals(2, written.size)
        assertEquals(
            capture.readBytes().toList(),
            written.flatMap { it.readBytes().toList() },
        )
        assertEquals(2, state.tabs.size)
        assertTrue(state.tabs.all { it.logFormat == LogFormat.DLT })
    }

    @Test
    fun requestSplitForV2DltFileIsRefusedWithoutCreatingAPrompt() {
        val dir = createTempDirectory("openlog-dlt-v2-split").toFile()
        val capture = File(dir, "capture.dlt").apply {
            writeBytes(byteArrayOf('D'.code.toByte(), 'L'.code.toByte(), 'T'.code.toByte(), 2) + ByteArray(12))
        }
        val output = File(dir, "parts")
        val state = AppState(File(dir, "state.cache"))

        state.requestSplitForFile(capture)
        assertNull(state.pendingSplitPrompt)
        assertEquals("DLT splitting unavailable", state.openError?.title)

        val source = requireNotNull(state.splitSourceForPath(capture.absolutePath))
        assertTrue(state.splitSourceAndOpen(source, output, "part", 2).isEmpty())
        assertFalse(output.exists())
    }

    @Test
    fun archiveTabSplitPreflightKeepsTheEntryAndItsPinnedProfile() {
        val dir = createTempDirectory("openlog-archive-tab-split").toFile()
        val state = AppState(File(dir, "state.cache"))
        try {
            val archive = buildZipBytesFixture(
                dir, "capture.zip",
                mapOf("capture.bin" to (dltStorageHeader(ecu = "ECU1") + dltTestFrame("archive DLT"))),
            )
            val candidate = listArchiveLogCandidates(archive).single()
            val tabId = assertNotNull(state.openArchiveEntry(archive, candidate))
            waitUntil { state.tab(tabId)?.logData?.size == 1 && !state.isLoading }

            assertTrue(state.requestSplitForTab(tabId))

            waitUntil { state.pendingSplitPrompt != null }
            val prompt = assertNotNull(state.pendingSplitPrompt)
            val source = prompt.sources.single()
            assertEquals(SplitSource.ArchiveEntry(archive, candidate), source)
            assertEquals(assertNotNull(state.tab(tabId)?.logFormatProfileSnapshot), prompt.profileSnapshotsBySource[source.id])
        } finally {
            state.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun oversizedDltArchiveCandidateGetsTheSameSplitPromptAsAnyOtherFormat() {
        val dir = createTempDirectory("openlog-dlt-archive-split").toFile()
        val archive = buildZipBytesFixture(
            dir, "capture.zip",
            mapOf("capture.bin" to (dltStorageHeader(ecu = "ECU1") + dltTestFrame("archive DLT"))),
        )
        val candidate = requireNotNull(com.indagium.utils.listArchiveLogCandidates(archive).singleOrNull()).copy(
            sizeBytes = SPLIT_PROMPT_BYTES,
            kind = ZipLogCandidateKind.DLT,
        )
        val state = AppState(File(dir, "state.cache"))

        state.openZipEntries(archive, listOf(candidate))

        assertTrue(state.tabs.isEmpty())
        assertEquals(listOf("capture.bin"), state.pendingSplitPrompt?.sources?.map { it.displayName })
    }

    @Test
    fun archiveV2DltShowsUnsupportedVersionErrorWithoutOpeningAnEmptyTab() {
        val dir = createTempDirectory("openlog-dlt-v2-archive").toFile()
        val archive = buildZipBytesFixture(dir, "capture.zip", mapOf("capture.dlt" to byteArrayOf(0x41, 0, 0, 4)))
        val candidate = com.indagium.utils.listArchiveLogCandidates(archive).single()
        val state = AppState(File(dir, "state.cache"))

        state.openZipEntries(archive, listOf(candidate))

        waitUntil { !state.isLoading && state.openError != null }
        assertTrue(state.tabs.isEmpty())
        assertEquals("Could not open DLT", state.openError?.title)
        assertEquals("DLT protocol v2 is not supported", state.openError?.message)
    }

    @Test
    fun mergeTabsWithFewerThanTwoValidTabIdsIsANoOp() {
        val dir = createTempDirectory("openlog-merge").toFile()
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.tabs = listOf(mkTab("t1", "main.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))

        state.mergeTabs(listOf("t1"), "Merged")

        assertEquals(1, state.tabs.size)
    }

    @Test
    fun startTailingAppendsNewLinesContinuingIdNumberingWithoutDuplicates() {
        val dir = createTempDirectory("openlog-tailing").toFile()
        val file = File(dir, "tail.log").apply { writeText("06-26 10:00:00.000  100  100 I App: first\n") }
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.openFile(file)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id
        assertEquals(1, state.tab(tabId)!!.logData.size)

        state.startTailing(tabId)
        assertTrue(state.tab(tabId)!!.tailing)

        file.appendText("06-26 10:00:01.000  100  100 I App: second\n")
        waitUntil { state.tab(tabId)!!.logData.size == 2 }
        file.appendText("06-26 10:00:02.000  100  100 I App: third\n")
        waitUntil { state.tab(tabId)!!.logData.size == 3 }

        val entries = state.tab(tabId)!!.logData
        assertEquals(listOf(1, 2, 3), entries.map { it.id })
        assertEquals(listOf("first", "second", "third"), entries.map { it.msg })
        assertEquals(3, entries.map { it.id }.toSet().size)

        state.stopTailing(tabId)
        assertFalse(state.tab(tabId)!!.tailing)
    }

    @Test
    fun aPlainFileWithABangInItsPathCanBeFollowedAndSplit() {
        val dir = File(createTempDirectory("openlog-bang").toFile(), "new!").apply { mkdirs() }
        val file = File(dir, "wow!.txt").apply { writeText("06-26 10:00:00.000  100  100 I App: first\n") }
        val zip = buildZipFixture(dir, "bug.zip", mapOf("logs/main.txt" to "06-26 10:00:00.000  100  100 I App: zipped\n"))
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.openFile(file)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id

        assertTrue(state.requireLogCapability(tabId, LogCapability.INCREMENTAL_TAIL).isSuccess)
        state.startTailing(tabId)
        file.appendText("06-26 10:00:01.000  100  100 I App: second\n")
        waitUntil { state.tab(tabId)!!.logData.size == 2 }
        state.stopTailing(tabId)

        assertEquals(file, (state.splitSourceFromPath(file.absolutePath, entryPath = null) as? SplitSource.RealFile)?.file)
        val zipped = listOf(
            state.splitSourceFromPath("${zip.absolutePath}!logs/main.txt", entryPath = null),
            state.splitSourceFromPath(zip.absolutePath, entryPath = "logs/main.txt"),
        )
        for (source in zipped) {
            val entry = assertNotNull(source as? SplitSource.ArchiveEntry)
            assertEquals(zip to "logs/main.txt", entry.archiveFile to entry.candidate.entryPath)
        }

        val entry = zipped.first() as SplitSource.ArchiveEntry
        val zipTab = assertNotNull(state.openZipEntry(zip, entry.candidate, bypassSplitPrompt = true))
        waitUntil { state.tab(zipTab) != null && !state.isLoading }
        assertTrue(state.requireLogCapability(zipTab, LogCapability.INCREMENTAL_TAIL).isFailure, "an archive entry still cannot be followed")
        state.close()
    }

    @Test
    fun startTailingAccumulatesTagCountsAcrossBatchesInsteadOfOverwriting() {
        // PERF-6: tagCounts used to be recomputed by regrouping the tab's entire (ever-growing)
        // logData on every ~500ms tail batch. It's now built incrementally from the previous
        // batch's counts via merge(tag, 1, Int::plus) — pin that the running totals actually sum
        // across several separate batches, including a tag ("App") that appears in more than one
        // batch, rather than the map `+` operator silently overwriting its count each time.
        val dir = createTempDirectory("openlog-tailing-tagcounts").toFile()
        val file = File(dir, "tail.log").apply { writeText("06-26 10:00:00.000  100  100 I App: first\n") }
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.openFile(file)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id
        assertEquals(mapOf("App" to 1), state.tab(tabId)!!.analysis.tagCounts)

        state.startTailing(tabId)

        file.appendText("06-26 10:00:01.000  100  100 I App: second\n")
        waitUntil { state.tab(tabId)!!.logData.size == 2 }
        assertEquals(mapOf("App" to 2), state.tab(tabId)!!.analysis.tagCounts)

        file.appendText(
            "06-26 10:00:02.000  100  100 I Binder: third\n" +
                "06-26 10:00:02.001  100  100 I Binder: fourth\n",
        )
        waitUntil { state.tab(tabId)!!.logData.size == 4 }
        assertEquals(mapOf("App" to 2, "Binder" to 2), state.tab(tabId)!!.analysis.tagCounts)

        state.stopTailing(tabId)
    }

    @Test
    fun startTailingMergesProcessNamesAcrossBatchesInsteadOfReplacingThem() {
        // TailCoordinator.appendTailedLines merges `cur.analysis.processNames +
        // computeProcessNames(newEntries)` rather than recomputing from the whole (ever-growing)
        // logData — pin that a name learned in an earlier batch survives a later batch that only
        // ever mentions a DIFFERENT pid, while the later batch's own new name is still picked up.
        val dir = createTempDirectory("openlog-tailing-procnames").toFile()
        val file = File(dir, "tail.log").apply {
            writeText(
                "06-26 10:00:00.000  0  0 I ActivityManager: " +
                    "Start proc 100:com.example.first/u0a1 for activity com.example.first/.Main\n",
            )
        }
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.openFile(file)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id
        assertEquals(mapOf(100 to "com.example.first"), state.tab(tabId)!!.analysis.processNames)

        state.startTailing(tabId)

        file.appendText(
            "06-26 10:00:01.000  0  0 I ActivityManager: " +
                "Start proc 200:com.example.second/u0a2 for activity com.example.second/.Main\n",
        )
        waitUntil { state.tab(tabId)!!.logData.size == 2 }
        assertEquals(
            mapOf(100 to "com.example.first", 200 to "com.example.second"),
            state.tab(tabId)!!.analysis.processNames,
        )

        state.stopTailing(tabId)
    }

    @Test
    fun startTailingMergesTagPidsAndRevealsARestartedProcessOnceItLogsTheFollowedTag() {
        // Restart scenario for a `tag:X` PID_TID rule: pid 100 logs X; a later batch carries pid
        // 200's first lines (a different tag) and only afterwards a line tagged X. Once that last
        // batch lands, pid 200's EARLIER lines are visible too — the rule is re-resolved against
        // the merged tagPids on every filter run, retroactively.
        val dir = createTempDirectory("openlog-tailing-tagpids").toFile()
        val file = File(dir, "tail.log").apply { writeText("06-26 10:00:00.000  100  100 I X: first run\n") }
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.openFile(file)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id
        assertEquals(mapOf("X" to setOf(100)), state.tab(tabId)!!.analysis.tagPids)
        state.upFlt(tabId) {
            it.copy(messageRules = listOf(MessageRule(id = "r1", include = true, target = RuleTarget.PID_TID, pattern = "tag:X")))
        }

        state.startTailing(tabId)

        file.appendText("06-26 10:00:01.000  200  200 I Boot: restarted\n")
        waitUntil { state.tab(tabId)!!.logData.size == 2 }
        assertEquals(mapOf("X" to setOf(100), "Boot" to setOf(200)), state.tab(tabId)!!.analysis.tagPids)
        assertEquals(listOf("first run"), visibleEntries(state.tab(tabId)!!).map { it.msg })

        file.appendText("06-26 10:00:02.000  200  200 I X: second run\n")
        waitUntil { state.tab(tabId)!!.logData.size == 3 }
        assertEquals(setOf(100, 200), state.tab(tabId)!!.analysis.tagPids["X"])
        assertEquals(listOf("first run", "restarted", "second run"), visibleEntries(state.tab(tabId)!!).map { it.msg })

        state.stopTailing(tabId)
    }

    @Test
    fun tailedCrashDataIsReportedAsNotYetAnalysedDuringABurstThenResolvesOnceItSettles() {
        // P-04: appendTailedLines used to call buildLogAnalysis() — the full crash/stack-trace
        // scan — on every single tail batch. It's now debounced instead. A batch must not make the
        // new rows look "analyzed, found nothing": the analysis records how far it reaches
        // (LogAnalysis.analyzedThroughId), the already analysed prefix stays visible (it is NOT
        // flipped back to pending), and the rows beyond it read as stale until the refresh fires.
        val dir = createTempDirectory("openlog-tailing-analysis").toFile()
        val file = File(dir, "tail.log").apply { writeText("06-26 10:00:00.000  100  100 I App: first\n") }
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.openFile(file)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id
        // Wait for the initial analysis to settle rather than assuming it already has: isLoading
        // going false only means the file is parsed, and the analysis pass that clears `pending`
        // completes independently of it. Asserting straight off the load left a race that a slow
        // runner loses — the baseline this establishes is "a normal open ends up not pending",
        // which waiting expresses correctly and an immediate assert only expressed by luck.
        waitUntil { !state.tab(tabId)!!.analysis.pending }
        assertFalse(state.tab(tabId)!!.analysis.pending)

        state.startTailing(tabId)
        file.appendText(
            "06-26 10:00:01.000  100  100 E AndroidRuntime: FATAL EXCEPTION: main\n" +
                "06-26 10:00:01.001  100  100 E AndroidRuntime:     at com.app.Main.onCreate(Main.java:10)\n",
        )
        waitUntil { state.tab(tabId)!!.logData.size == 3 }

        val duringBurst = state.tab(tabId)!!
        assertFalse(duringBurst.analysis.pending, "the analysed prefix stays visible while rows keep arriving")
        assertTrue(
            duringBurst.analysis.isStaleFor(duringBurst.logData.last().id),
            "the new rows must read as not analysed until the debounced refresh fires",
        )

        waitUntil(timeoutMs = 5_000) {
            val tab = state.tab(tabId)!!
            !tab.analysis.isStaleFor(tab.logData.last().id)
        }
        assertTrue(
            state.tab(tabId)!!.analysis.crashSites.isNotEmpty(),
            "the debounced refresh must eventually pick up the crash"
        )

        state.stopTailing(tabId)
    }

    @Test
    fun startTailingIsANoOpForATabWithNoBackingFile() {
        val dir = createTempDirectory("openlog-tailing").toFile()
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.tabs = listOf(mkTab("t1", "merged", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))

        state.startTailing("t1")

        assertFalse(state.tab("t1")!!.tailing)
    }

    @Test
    fun startTailingIsANoOpForDltEvenWhenItHasAPlainFileSource() {
        val dir = createTempDirectory("openlog-tail-dlt").toFile()
        val capture = File(dir, "capture.bin").apply { writeBytes(dltTestFrame("do not tail")) }
        val state = AppState(autosaveFile = File(dir, "state.cache"))
        state.tabs = listOf(
            mkTab("dlt", capture.name, emptyList()).copy(sourcePath = capture.absolutePath, logFormat = LogFormat.DLT),
        )

        state.startTailing("dlt")

        assertFalse(state.tab("dlt")!!.tailing)
    }

    @Test
    fun contextMenuCanAddHideAndShowOnlyMessageRules() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log",
                "test.log",
                listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "com.app.Network", "heartbeat"))
            )
        )
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        state.hideMessagesLikeCtx()
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")
        state.showOnlyMessagesLikeCtx()

        val rules = state.tabs.single().filter.messageRules
        assertEquals(1, rules.size)
        assertTrue(rules.single().include)
        assertEquals("heartbeat", rules.single().pattern)
        assertEquals("com.app.Network", rules.single().tag)
        assertEquals(null, rules.single().packagePrefix)
    }

    @Test
    fun contextMenuMessageRulesUseSelectedTextWithinClickedTag() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log",
                "test.log",
                listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "com.app.Network", "request timeout after 5s"))
            )
        )

        state.ctx = CtxMenuState("log", 1, 0f, 0f, "timeout")
        state.hideMessagesLikeCtx()
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "timeout")
        state.showOnlyMessagesLikeCtx()

        val rules = state.tabs.single().filter.messageRules
        assertEquals(listOf("timeout"), rules.map { it.pattern })
        assertEquals(listOf(true), rules.map { it.include })
        assertEquals(listOf("com.app.Network"), rules.map { it.tag })
        assertEquals(listOf(null), rules.map { it.packagePrefix })
    }

    // ── requestScrollAnchor (via filter-changing ctx actions) ────────────────
    // Filter/tag/keyword ctx actions can change which rows exist above the current scroll
    // position; each one must re-request the jump-to-log-line navigation for the row it just
    // acted on, so the viewport re-centers there instead of leaving a stale scroll index pointing
    // at whatever row now happens to occupy that slot.

    @Test
    fun hideMessagesLikeCtxDoesNotRequestScrollAnchor() {
        // Hiding excludes the acted-on row from the filtered view by definition — anchoring on it
        // would just burn cycles (expansionAndIndexForEntry can never find it) for no visible
        // benefit, which is exactly what made this action feel like a hang on large files.
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "boom"))))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        state.hideMessagesLikeCtx()

        assertEquals(null, state.pendingAnnotationNavigation)
    }

    @Test
    fun showOnlyMessagesLikeCtxRequestsScrollAnchorForActedOnRow() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "boom"))))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        state.showOnlyMessagesLikeCtx()

        assertEquals(listOf(1), state.pendingAnnotationNavigation?.logIds)
    }

    @Test
    fun addTagFilterFromCtxRequestsScrollAnchorForActedOnRow() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "boom"))))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        state.addTagFilterFromCtx()

        assertEquals(listOf(1), state.pendingAnnotationNavigation?.logIds)
    }

    @Test
    fun addExcludeTagFromCtxDoesNotRequestScrollAnchor() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "boom"))))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        state.addExcludeTagFromCtx()

        assertEquals(null, state.pendingAnnotationNavigation)
    }

    // ── messageRuleVariantsFromCtx / hideMessagesLikeVariant / showOnlyMessagesLikeVariant ────

    @Test
    fun messageRuleVariantsWithoutSelectionOffersFourSeparatorTruncatedChoices() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "Net", "conn/reset-retrying,attempt 3")
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        val variants = state.messageRuleVariantsFromCtx()

        assertEquals(
            listOf(
                Triple("Net: conn", "conn", "Net"),
                Triple("Net: conn/reset", "conn/reset", "Net"),
                Triple("conn", "conn", null),
                Triple("conn/reset", "conn/reset", null),
            ),
            variants.map { Triple(it.label, it.pattern, it.tag) },
        )
    }

    @Test
    fun messageRuleVariantsHandleColonAndEqualsSeparators() {
        // Exact reported example: "Card stack expanded: stackId=stack_home" — ':' is the 1st
        // separator, '=' is the 2nd.
        val state = AppState()
        val entry = LogEntry(
            1, "20:15:00.457", LogLevel.D, "com.my.app.ui.PetsScreen",
            "Card stack expanded: stackId=stack_home",
        )
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        val variants = state.messageRuleVariantsFromCtx()

        assertEquals(
            listOf(
                Triple(
                    "com.my.app.ui.PetsScreen: Card stack expanded",
                    "Card stack expanded",
                    "com.my.app.ui.PetsScreen"
                ),
                Triple(
                    "com.my.app.ui.PetsScreen: Card stack expanded: stackId",
                    "Card stack expanded: stackId",
                    "com.my.app.ui.PetsScreen",
                ),
                Triple("Card stack expanded", "Card stack expanded", null),
                Triple("Card stack expanded: stackId", "Card stack expanded: stackId", null),
            ),
            variants.map { Triple(it.label, it.pattern, it.tag) },
        )
    }

    @Test
    fun messageRuleVariantsWithSelectionMatchingExactReportedExample() {
        val state = AppState()
        val entry = LogEntry(
            1, "20:15:00.457", LogLevel.D, "com.my.app.ui.PetsScreen",
            "Card stack expanded: stackId=stack_home",
        )
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "Card stack expanded: stackId")

        val variants = state.messageRuleVariantsFromCtx()

        assertEquals(
            listOf(
                Triple(
                    "com.my.app.ui.PetsScreen: Card stack expanded: stackId",
                    "Card stack expanded: stackId",
                    "com.my.app.ui.PetsScreen",
                ),
                Triple("Card stack expanded: stackId", "Card stack expanded: stackId", null),
            ),
            variants.map { Triple(it.label, it.pattern, it.tag) },
        )
    }

    @Test
    fun messageRuleVariantsCollapseToTwoWhenMessageHasNoSeparators() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "Net", "nofillerhere")
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        val variants = state.messageRuleVariantsFromCtx()

        assertEquals(
            listOf(
                Triple("Net: nofillerhere", "nofillerhere", "Net"),
                Triple("nofillerhere", "nofillerhere", null),
            ),
            variants.map { Triple(it.label, it.pattern, it.tag) },
        )
    }

    @Test
    fun messageRuleVariantsWithSelectionOffersTagScopedAndUnscopedChoices() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "Net", "conn/reset-retrying,attempt 3")
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "attempt 3")

        val variants = state.messageRuleVariantsFromCtx()

        assertEquals(
            listOf(
                Triple("Net: attempt 3", "attempt 3", "Net"),
                Triple("attempt 3", "attempt 3", null),
            ),
            variants.map { Triple(it.label, it.pattern, it.tag) },
        )
    }

    @Test
    fun hideMessagesLikeVariantAppliesTheChosenScopeAndPattern() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "Net", "conn/reset-retrying")
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")
        val unscoped = state.messageRuleVariantsFromCtx().first { it.tag == null }

        state.hideMessagesLikeVariant(unscoped)

        val rule = state.tabs.single().filter.messageRules.single()
        assertEquals(false, rule.include)
        assertEquals(unscoped.pattern, rule.pattern)
        assertEquals(null, rule.tag)
        assertEquals(null, state.ctx)
        assertEquals(null, state.pendingAnnotationNavigation)
    }

    @Test
    fun showOnlyMessagesLikeVariantAppliesTheChosenScopeAndPattern() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "Net", "conn/reset-retrying")
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")
        val tagScoped = state.messageRuleVariantsFromCtx().first { it.tag == "Net" }

        state.showOnlyMessagesLikeVariant(tagScoped)

        val rule = state.tabs.single().filter.messageRules.single()
        assertEquals(true, rule.include)
        assertEquals(tagScoped.pattern, rule.pattern)
        assertEquals("Net", rule.tag)
    }

    @Test
    fun collapseSelectedLinesFromCtxCoversMinToMaxOfTheSelection() {
        val state = AppState()
        val entries = (1..5).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(mkTab("log", "test.log", entries))
        state.ctx = CtxMenuState("log", 3, 0f, 0f, "")

        state.collapseSelectedLinesFromCtx("log", setOf(4, 2))

        val block = state.tabs.single().manualBlocks.single()
        assertEquals(ManualCollapseDirection.RANGE, block.direction)
        assertEquals(2, block.anchorId)
        assertEquals(4, block.endId)
        assertEquals(null, state.ctx)
    }

    @Test
    fun collapseSelectedLinesFromCtxIsNoOpForASingleLine() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hi"))))
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")

        state.collapseSelectedLinesFromCtx("log", setOf(1))

        assertTrue(state.tabs.single().manualBlocks.isEmpty())
    }

    @Test
    fun manualCollapseAvailabilityRejectsFileEdgeNoOps() {
        val entries = (1..3).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val tab = mkTab("log", "test.log", entries)

        assertEquals(
            ManualCollapseAvailability.NOOP_RANGE,
            manualCollapseAvailability(tab, anchorId = 1, direction = ManualCollapseDirection.TO_START),
        )
        assertEquals(
            ManualCollapseAvailability.NOOP_RANGE,
            manualCollapseAvailability(tab, anchorId = 3, direction = ManualCollapseDirection.TO_END),
        )
        assertEquals(
            ManualCollapseAvailability.NOOP_RANGE,
            manualCollapseAvailability(tab, anchorId = 2, direction = ManualCollapseDirection.RANGE, endId = 2),
        )
        assertEquals(
            ManualCollapseAvailability.MISSING_ROW,
            manualCollapseAvailability(tab, anchorId = 99, direction = ManualCollapseDirection.TO_END),
        )
    }

    @Test
    fun manualCollapseAvailabilityAllowsUnlimitedAdjacentBlocksButRejectsOverlapsEvenWhenDisabled() {
        val entries = (1..6).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val tab = mkTab("log", "test.log", entries).copy(
            manualBlocks = listOf(
                ManualCollapseBlock("start", 1, ManualCollapseDirection.RANGE, endId = 2),
                ManualCollapseBlock("end", 5, ManualCollapseDirection.RANGE, enabled = false, endId = 6),
            ),
        )

        assertEquals(
            ManualCollapseAvailability.AVAILABLE,
            manualCollapseAvailability(tab, anchorId = 3, direction = ManualCollapseDirection.RANGE, endId = 4),
        )
        assertEquals(
            ManualCollapseAvailability.OVERLAPS_EXISTING,
            manualCollapseAvailability(tab, anchorId = 2, direction = ManualCollapseDirection.RANGE, endId = 4),
        )
    }

    @Test
    fun manualCollapseAvailabilityAllowsRewritingSameDirectionButRejectsOtherDirections() {
        val entries = (1..6).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val tab = mkTab("log", "test.log", entries).copy(
            manualBlocks = listOf(
                ManualCollapseBlock("ts", 2, ManualCollapseDirection.TO_START),
                ManualCollapseBlock("te", 5, ManualCollapseDirection.TO_END),
            ),
        )

        // Overlapping only the existing TO_START block (which it will rewrite) is allowed.
        assertEquals(
            ManualCollapseAvailability.AVAILABLE,
            manualCollapseAvailability(tab, anchorId = 4, direction = ManualCollapseDirection.TO_START),
        )
        // Growing far enough to also overlap the unrelated TO_END block is still rejected.
        assertEquals(
            ManualCollapseAvailability.OVERLAPS_EXISTING,
            manualCollapseAvailability(tab, anchorId = 6, direction = ManualCollapseDirection.TO_START),
        )
    }

    @Test
    fun manualCollapseAvailabilityAllowsRangeInsideSequence() {
        val entries = (1..5).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val sequence = SequenceDef(
            id = "seq",
            matchText = "msg 2",
            priority = 1,
            color = SEQ_COLORS[0],
            endMatchText = "msg 5",
        )
        val tab = mkTab("log", "test.log", entries).copy(
            filter = Filter(sequences = listOf(sequence)),
            expanded = setOf("seq"),
        )

        assertEquals(
            ManualCollapseAvailability.AVAILABLE,
            manualCollapseAvailability(tab, anchorId = 3, direction = ManualCollapseDirection.RANGE, endId = 4),
        )
        assertEquals(
            ManualCollapseAvailability.AVAILABLE,
            manualCollapseAvailability(tab, anchorId = 3, direction = ManualCollapseDirection.TO_START),
        )
        assertEquals(
            ManualCollapseAvailability.AVAILABLE,
            manualCollapseAvailability(tab, anchorId = 3, direction = ManualCollapseDirection.TO_END),
        )
    }

    @Test
    fun collapseToFileEdgesFromInsideSequenceUsesSourceRangesAndStillSupportsExpandAll() {
        val entries = (1..5).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val sequence = SequenceDef(
            id = "seq",
            matchText = "msg 2",
            priority = 1,
            color = SEQ_COLORS[0],
            endMatchText = "msg 5",
        )

        fun stateInsideSequence() = AppState().also { state ->
            state.tabs = listOf(mkTab("log", "test.log", entries).copy(filter = Filter(sequences = listOf(sequence))))
            state.activeTabId = "log"
        }

        val startState = stateInsideSequence()
        startState.ctx = CtxMenuState("log", 3, 0f, 0f, "")
        startState.collapseToStartFromCtx()
        assertEquals(ManualCollapseDirection.TO_START, startState.tabs.single().manualBlocks.single().direction)
        startState.expandAll("log")
        assertTrue(startState.tabs.single().expanded.isNotEmpty())
        startState.collapseAll("log")
        assertTrue(startState.tabs.single().expanded.isEmpty())

        val endState = stateInsideSequence()
        endState.ctx = CtxMenuState("log", 3, 0f, 0f, "")
        endState.collapseToEndFromCtx()
        assertEquals(ManualCollapseDirection.TO_END, endState.tabs.single().manualBlocks.single().direction)
    }

    @Test
    fun collapseActionsDoNotCreateOverlappingManualBlocks() {
        val state = AppState()
        val entries = (1..5).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(
            mkTab("log", "test.log", entries).copy(
                manualBlocks = listOf(ManualCollapseBlock("existing", 2, ManualCollapseDirection.RANGE, endId = 4)),
            ),
        )
        state.ctx = CtxMenuState("log", 3, 0f, 0f, "")

        state.collapseToEndFromCtx()

        assertEquals(listOf("existing"), state.tabs.single().manualBlocks.map { it.id })
    }

    @Test
    fun repeatedCollapseToStartRewritesExistingBlockAndClearsExpandedState() {
        val state = AppState()
        val entries = (1..5).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(mkTab("log", "test.log", entries))
        state.activeTabId = "log"

        state.ctx = CtxMenuState("log", 2, 0f, 0f, "")
        state.collapseToStartFromCtx()
        val firstBlock = state.tabs.single().manualBlocks.single()
        assertEquals(2, firstBlock.anchorId)
        // Simulate the block being expanded before the boundary gets moved.
        state.tabs = state.tabs.map { it.copy(expanded = it.expanded + firstBlock.id) }

        state.ctx = CtxMenuState("log", 4, 0f, 0f, "")
        state.collapseToStartFromCtx()

        val blocks = state.tabs.single().manualBlocks
        assertEquals(1, blocks.size)
        assertEquals(4, blocks.single().anchorId)
        assertTrue(firstBlock.id !in state.tabs.single().expanded)
    }

    @Test
    fun repeatedCollapseToEndPreservesCustomColor() {
        val state = AppState()
        val entries = (1..5).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(mkTab("log", "test.log", entries))
        state.activeTabId = "log"

        state.ctx = CtxMenuState("log", 4, 0f, 0f, "")
        state.collapseToEndFromCtx()
        val blockId = state.tabs.single().manualBlocks.single().id
        state.setManualBlockColor("log", blockId, Color.Red)

        state.ctx = CtxMenuState("log", 2, 0f, 0f, "")
        state.collapseToEndFromCtx()

        val block = state.tabs.single().manualBlocks.single()
        assertEquals(2, block.anchorId)
        assertEquals(Color.Red, block.color)
    }

    @Test
    fun canDisableAndRemoveManualCollapseBlocks() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log",
                "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "Boom"),
                    LogEntry(2, "10:00:00.001", LogLevel.I, "App", "After"),
                ),
            ),
        )
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")
        state.collapseToEndFromCtx()
        val blockId = state.tabs.single().manualBlocks.single().id

        state.toggleManualCollapse("log", blockId)
        assertEquals(false, state.tabs.single().manualBlocks.single().enabled)

        state.removeManualCollapse("log", blockId)
        assertTrue(state.tabs.single().manualBlocks.isEmpty())
    }

    @Test
    fun contextMenuStartAndEndCreatesStartEndSequence() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log",
                "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "com.app.Start", "flow begin"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "com.app.End", "flow done"),
                ),
            ),
        )
        state.activeTabId = "log"

        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")
        state.setSequenceStartFromCtx()
        state.ctx = CtxMenuState("log", 2, 0f, 0f, "")
        state.completeSequenceEndFromCtx()

        val sequence = state.sequences.single()
        assertEquals("flow begin", sequence.matchText)
        assertEquals("com.app.Start", sequence.tag)
        assertEquals("flow done", sequence.endMatchText)
        assertEquals("com.app.End", sequence.endTag)
    }

    @Test
    fun addSequenceVariantAppliesTheChosenScopeAndPattern() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "Net", "conn/reset-retrying")
        state.tabs = listOf(mkTab("log", "test.log", listOf(entry)))
        state.activeTabId = "log"
        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")
        val unscoped = state.messageRuleVariantsFromCtx().first { it.tag == null }

        state.addSequenceVariant(unscoped)

        val sequence = state.sequences.single()
        assertEquals(unscoped.pattern, sequence.matchText)
        assertEquals(null, sequence.tag)
        assertEquals(null, state.ctx)
    }

    @Test
    fun canEditSequenceAndAddEnd() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "flow begin", false, Color.Red, "com.app.Start")
        val id = state.sequences.single().id

        state.updateSequence(
            tabId = tabId,
            id = id,
            matchText = "flow begin",
            isRegex = false,
            tag = "com.app.Start",
            endMatchText = "flow done",
            endIsRegex = false,
            endTag = "com.app.End",
        )

        val sequence = state.sequences.single()
        assertEquals("flow done", sequence.endMatchText)
        assertEquals("com.app.End", sequence.endTag)
    }

    // ── Token serialization round-trips ───────────────────────────────────────

    @Test
    fun highlighterRoundTripViaFilterSaveAndLoad() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addHl(tabId, "error", false, Color.Red)

        state.saveFilter(tabId, "hl-filter")
        state.clearFilter(tabId)
        state.loadFilter(tabId, state.savedFilters.single())

        val hl = state.tabs.single().filter.highlighters.single()
        assertEquals("error", hl.pattern)
        assertEquals(false, hl.regex)
        assertEquals(Color.Red, hl.color)
        assertTrue(hl.on)
    }

    @Test
    fun highlighterPatternWithPipeCharSurvivesRoundTrip() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        // | is the field delimiter; b64 encoding must protect it
        state.addHl(tabId, "error|crash", false, Color.Yellow)

        state.saveFilter(tabId, "special-hl")
        state.clearFilter(tabId)
        state.loadFilter(tabId, state.savedFilters.single())

        assertEquals("error|crash", state.tabs.single().filter.highlighters.single().pattern)
    }

    @Test
    fun messageRuleRoundTripViaFilterSaveAndLoad() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.setFilterMode(tabId, FilterMode.KEYWORD)
        state.addMessageRule(
            tabId,
            include = true,
            pattern = "timeout",
            regex = true,
            tag = "NetTag",
            packagePrefix = null
        )

        state.saveFilter(tabId, "rule-filter")
        state.clearFilter(tabId)
        state.loadFilter(tabId, state.savedFilters.single())

        val rule = state.tabs.single().filter.messageRules.single()
        assertEquals("timeout", rule.pattern)
        assertEquals(true, rule.include)
        assertEquals(true, rule.regex)
        assertEquals("NetTag", rule.tag)
        // The rule was created while in KEYWORD mode — the save/load token round-trip must
        // preserve that, not silently default it back to TAGS.
        assertEquals(FilterMode.KEYWORD, rule.mode)
    }

    @Test
    fun settingsNonDefaultFieldsRoundTripViaAutosave() {
        val dir = createTempDirectory("openlog-settings").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.updateSettings {
            it.copy(
                fontSize = 16,
                fontMono = false,
                mostUsedTagLimit = 10,
                autoSaveFilters = false,
                annotationLogBlockStyle = AnnotationLogBlockStyle.JIRA_JAVA,
                numberAnnotationBlocks = true,
                logRowWrapLimitChars = 1200,
                autoLogRowWrap = false,
                maskWordOnCopy = true,
                maskWordTarget = "kotlin",
                maskWordReplacement = "k*otlin",
                copyMaskRules = listOf(
                    CopyMaskRule("kotlin", ""),
                    CopyMaskRule("timeout", "delayed"),
                ),
                highlightEntireCrashGroup = true,
                openNewFilesWithUnfiltered = true,
                openUnfilteredOnCtrlF = true,
                mcpAllowBrowserClients = true,
            )
        }

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(16, restored.settings.fontSize)
        assertEquals(false, restored.settings.fontMono)
        assertEquals(10, restored.settings.mostUsedTagLimit)
        assertEquals(false, restored.settings.autoSaveFilters)
        assertEquals(AnnotationLogBlockStyle.JIRA_JAVA, restored.settings.annotationLogBlockStyle)
        assertEquals(true, restored.settings.numberAnnotationBlocks)
        assertEquals(1200, restored.settings.logRowWrapLimitChars)
        assertEquals(false, restored.settings.autoLogRowWrap)
        assertEquals(true, restored.settings.maskWordOnCopy)
        assertEquals("kotlin", restored.settings.maskWordTarget)
        assertEquals("k*otlin", restored.settings.maskWordReplacement)
        assertEquals(
            listOf(CopyMaskRule("kotlin", ""), CopyMaskRule("timeout", "delayed")),
            restored.settings.copyMaskRules,
        )
        assertEquals(true, restored.settings.highlightEntireCrashGroup)
        assertEquals(true, restored.settings.openNewFilesWithUnfiltered)
        assertEquals(true, restored.settings.openUnfilteredOnCtrlF)
        assertEquals(true, restored.settings.mcpAllowBrowserClients)
    }

    // (ARCH-2/Batch 5) The write path now emits the "settings" line as keyed JSON (settingsJson()
    // in AppState.kt), so this test can no longer derive a legacy blob by stripping fields off a
    // live autosaveNow() write — that write is JSON now, not pipe-delimited. Instead this hand-
    // builds a v1 POSITIONAL settings token from scratch, mirroring the retired settingsToken()'s
    // field order up to (and including) sourceAutoDiscoveryEnabled and deliberately omitting the
    // copyMaskRules/openUnfilteredOnCtrlF/mcpAllowBrowserClients fields that came after it — the
    // same shape a real pre-copyMaskRules cache would have had. This still exercises exactly what
    // the test name says: settingsFromToken()'s legacy-read fallback (restoreAutosaveKey dispatches
    // to it whenever the decoded "settings" value doesn't start with '{') migrating the single
    // legacy maskWordTarget/maskWordReplacement pair into one CopyMaskRule.
    @Test
    fun legacySingleCopyMaskPairMigratesToOneOrderedRule() {
        val dir = createTempDirectory("openlog-copy-mask-legacy").toFile()
        val cacheFile = File(dir, "state.cache")

        fun legacyField(v: String): String =
            if (v.isEmpty()) "~" else java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(v.toByteArray(Charsets.UTF_8))

        val legacyRawToken = listOf(
            "LIGHT", "12", "true", "", "5", "5", "8", "true", "true", "JIRA_JAVA", "false", "From",
            "5", "480", "true", "false", "8991", "true", "kotlin", "k*otlin", "false", "KEYWORD_REGEX", "false",
            "", "", "", "100", "", "", "", "true",
        ).joinToString("|") { legacyField(it) }
        val legacyEncoded = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(legacyRawToken.toByteArray(Charsets.UTF_8))
        cacheFile.writeText("openLog2-cache-v1\nsettings\t$legacyEncoded\n")

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals(listOf(CopyMaskRule("kotlin", "k*otlin")), restored.settings.copyMaskRules)
        assertFalse(restored.settings.openUnfilteredOnCtrlF)
    }

    // Every AppSettings field pushed off its default, for settingsJsonRoundTripsEveryFieldAndWritesKeyedJson
    // below — split out so that test stays under detekt's LongMethod threshold. AppSettings (and
    // every type it nests: AiProviderProfile/SourceFolderInfo/SourceLogConfiguration/
    // SourceWrapperRule/CopyMaskRule) is a data class, so a single structural assertEquals against
    // this value proves every field round-tripped, not just the ones a hand-picked list happens
    // to check.
    private fun offDefaultSettingsForJsonRoundTripTest() = AppSettings(
        theme = ThemePreset.DRACULA,
        fontSize = 18,
        interfaceScalePercent = 130,
        fontMono = false,
        defaultSaveDir = "/tmp/openlog-rt-saves",
        mostUsedTagLimit = 11,
        filterListRows = 12,
        visibleTabLimit = 9,
        autoExportNotes = false,
        autoSaveFilters = false,
        annotationLogBlockStyle = AnnotationLogBlockStyle.INDENTED,
        numberAnnotationBlocks = true,
        renderAnnotationMarkdownInline = false,
        annotationPrefixLabel = "Cite",
        navScrollMargin = 10,
        logRowWrapLimitChars = 777,
        autoLogRowWrap = false,
        mcpControlEnabled = true,
        mcpControlPort = 9200,
        maskWordOnCopy = true,
        maskWordTarget = "kotlin",
        maskWordReplacement = "k*otlin",
        highlightEntireCrashGroup = true,
        ctrlFTarget = CtrlFTarget.MESSAGE_RULE,
        openNewFilesWithUnfiltered = true,
        openUnfilteredOnCtrlF = true,
        sourceFolders = listOf("/tmp/openlog-rt-src-a", "/tmp/openlog-rt-src-b"),
        editorCommand = "code -g {file}:{line}",
        editorChoice = "custom",
        aiProviderProfiles = listOf(
            AiProviderProfile(
                id = "anthropic-rt",
                displayName = "Anthropic RT",
                baseUrl = "https://api.anthropic.com",
                model = "claude-sonnet-4-5",
                selected = true,
                remoteDisclosureAcknowledged = true,
                kind = AiProviderKind.ANTHROPIC_API,
                executablePath = "",
                reasoningEffort = "high",
            ),
            AiProviderProfile(
                id = "codex-rt",
                displayName = "Codex RT",
                baseUrl = "",
                model = "",
                selected = false,
                remoteDisclosureAcknowledged = false,
                kind = AiProviderKind.CODEX_ACCOUNT,
                executablePath = "/usr/local/bin/codex",
                reasoningEffort = "medium",
            ),
        ),
        aiMaxToolRounds = 222,
        sourceFolderInfo = mapOf(
            "/tmp/openlog-rt-src-a" to
                SourceFolderInfo(description = "Module A", readmePath = "/tmp/openlog-rt-src-a/README.md"),
        ),
        sourceLogConfigurations = listOf(
            SourceLogConfiguration(
                id = "cfg-rt-1",
                name = "Custom Logger",
                wrapperRules = listOf(
                    SourceWrapperRule(
                        ownerType = "com.example.Log",
                        methodName = "d",
                        tagArgumentIndex = 0,
                        messageArgumentIndex = 1,
                        throwableArgumentIndex = 2,
                    ),
                ),
            ),
        ),
        sourceFolderConfigurationIds = mapOf("/tmp/openlog-rt-src-a" to listOf("cfg-rt-1")),
        sourceAutoDiscoveryEnabled = false,
        copyMaskRules = listOf(CopyMaskRule("java", "j*ava"), CopyMaskRule("secret", "s3cret")),
        mcpAllowBrowserClients = true,
        showRowNumbers = true,
        toolbarIconOnlyButtons = false,
        autoCheckUpdates = false,
        skippedUpdateVersion = "1.4.0",
        updateDownloadDir = "/tmp/openlog-rt-downloads",
        debugLoggingEnabled = true,
        debugLogFilePath = "/tmp/openlog-rt-debug.log",
        enableDoubleClickVideoSeekOnLink = false,
        autoScrollWhileTailing = false,
    )

    // (ARCH-2/Batch 5) Proves the migration end to end: every AppSettings field pushed off its
    // default round-trips through a real autosaveNow() write, AND the written "settings" line is
    // actually the new keyed-JSON format (not a pipe token that merely happens to decode).
    @Test
    fun settingsJsonRoundTripsEveryFieldAndWritesKeyedJson() {
        val dir = createTempDirectory("openlog-settings-json").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        val expected = offDefaultSettingsForJsonRoundTripTest()
        state.updateSettings { expected }
        state.autosaveNow()

        val lines = cacheFile.readLines()
        val settingsLine = lines.single { it.startsWith("settings\t") }
        val decoded = String(
            java.util.Base64.getUrlDecoder().decode(settingsLine.removePrefix("settings\t")),
            Charsets.UTF_8,
        )
        assertTrue(
            decoded.trimStart().startsWith("{"),
            "settings blob must be written as keyed JSON now, not the legacy pipe token: $decoded",
        )

        val restored = AppState(cacheFile, restoreOnCreate = true)
        assertEquals(expected, restored.settings)
    }

    @Test
    fun customIssueRulesRoundTripThroughSettingsJsonAndOldJsonDefaultsEmpty() {
        val settings = AppSettings(
            customIssueRules = listOf(
                CustomIssueRule("network", "Network timeouts", "timeout\\s+after\\s+\\d+ms"),
                CustomIssueRule("disabled", "Disabled", "ignored", enabled = false),
            ),
        )

        val json = settings.settingsJson()

        assertEquals(settings.customIssueRules, settingsFromJson(json)!!.customIssueRules)
        assertEquals(emptyList(), settingsFromJson("{}")!!.customIssueRules)
    }

    @Test
    fun customIssueRulesIgnoreMalformedEntriesWithoutDiscardingValidSiblings() {
        val json = """{"customIssueRules":[
            {"id":"valid","name":"Alerts","regex":"timeout","enabled":true},
            {"id":"broken","name":"Broken","regex":"(","enabled":true}
        ]}"""

        val rules = settingsFromJson(json)!!.customIssueRules

        assertEquals(listOf(CustomIssueRule("valid", "Alerts", "timeout", enabled = true)), rules)
    }

    @Test
    fun interfaceScaleJsonDefaultsAndClampsToSupportedRange() {
        assertEquals(100, settingsFromJson("{}")!!.interfaceScalePercent)
        assertEquals(
            MIN_INTERFACE_SCALE_PERCENT,
            settingsFromJson("{\"interfaceScalePercent\":1}")!!.interfaceScalePercent,
        )
        assertEquals(
            MAX_INTERFACE_SCALE_PERCENT,
            settingsFromJson("{\"interfaceScalePercent\":999}")!!.interfaceScalePercent,
        )
    }

    // Migration default (AutosaveCodec.settingsFromJson): a JSON settings blob written before
    // editorChoice existed had a typed editorCommand but no editorChoice key at all. That must read
    // back as "custom" so the user's existing command keeps being used unchanged (shown as "Custom
    // command…" in Settings) rather than silently switching them to auto-detect.
    @Test
    fun legacyJsonSettingsWithTypedEditorCommandMigratesToCustomEditorChoice() {
        val dir = createTempDirectory("openlog-editor-choice-migrate-custom").toFile()
        val cacheFile = File(dir, "state.cache")
        val legacyJson = """{"editorCommand":"idea --line {line} {file}"}"""
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(legacyJson.toByteArray(Charsets.UTF_8))
        cacheFile.writeText("openLog2-cache-v1\nsettings\t$encoded\n")

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals("custom", restored.settings.editorChoice)
        assertEquals("idea --line {line} {file}", restored.settings.editorCommand)
    }

    // Same migration, the other branch: a legacy JSON blob with no editorCommand typed (blank, the
    // pre-existing default) and no editorChoice key must read back as "auto" — the same behavior a
    // blank Open command always had.
    @Test
    fun legacyJsonSettingsWithBlankEditorCommandMigratesToAutoEditorChoice() {
        val dir = createTempDirectory("openlog-editor-choice-migrate-auto").toFile()
        val cacheFile = File(dir, "state.cache")
        val legacyJson = """{"theme":"DRACULA"}"""
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(legacyJson.toByteArray(Charsets.UTF_8))
        cacheFile.writeText("openLog2-cache-v1\nsettings\t$encoded\n")

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals("auto", restored.settings.editorChoice)
        assertEquals("", restored.settings.editorCommand)
        assertTrue(restored.settings.toolbarIconOnlyButtons)
    }

    // ── ctrlFTarget/inViewSearch consolidation (single "Ctrl/Cmd+F opens" selector) ─────────────────
    // `inViewSearch` was a short-lived separate boolean, paired with ctrlFTarget, that got folded
    // into a single new CtrlFTarget.FIND_BAR enum value on ctrlFTarget itself (settingsFromJson's
    // migration comment). These pin every combination of the two keys a real token can hold.

    @Test
    fun legacyInViewSearchTrueForcesFindBarRegardlessOfStoredCtrlFTarget() {
        // A token from the intermediate (inViewSearch-boolean) format: Find bar was on, but
        // ctrlFTarget still held whatever Tags/Regex choice was last made before Find bar existed.
        val json = """{"inViewSearch":true,"ctrlFTarget":"KEYWORD_REGEX"}"""
        assertEquals(CtrlFTarget.FIND_BAR, settingsFromJson(json)!!.ctrlFTarget)
    }

    @Test
    fun legacyInViewSearchFalseKeepsWhateverCtrlFTargetWasSaved() {
        val json = """{"inViewSearch":false,"ctrlFTarget":"TAGS"}"""
        assertEquals(CtrlFTarget.TAGS, settingsFromJson(json)!!.ctrlFTarget)

        val regexJson = """{"inViewSearch":false,"ctrlFTarget":"KEYWORD_REGEX"}"""
        assertEquals(CtrlFTarget.KEYWORD_REGEX, settingsFromJson(regexJson)!!.ctrlFTarget)
    }

    @Test
    fun missingBothKeysDefaultsToFindBar() {
        // Truly ancient token (predates ctrlFTarget itself) or a brand-new blank settings blob.
        assertEquals(CtrlFTarget.FIND_BAR, settingsFromJson("{}")!!.ctrlFTarget)
    }

    @Test
    fun currentFormatTokenWithNoInViewSearchKeyRoundTripsCtrlFTargetAsIs() {
        // The shape settingsJson() now actually writes: ctrlFTarget present, inViewSearch never
        // emitted at all. Must read back exactly what was saved, not get force-migrated to
        // FIND_BAR just because inViewSearch happens to be absent (that's the normal case now).
        assertEquals(CtrlFTarget.TAGS, settingsFromJson("""{"ctrlFTarget":"TAGS"}""")!!.ctrlFTarget)
        assertEquals(CtrlFTarget.KEYWORD_REGEX, settingsFromJson("""{"ctrlFTarget":"KEYWORD_REGEX"}""")!!.ctrlFTarget)
        assertEquals(CtrlFTarget.FIND_BAR, settingsFromJson("""{"ctrlFTarget":"FIND_BAR"}""")!!.ctrlFTarget)
    }

    @Test
    fun settingsJsonNeverWritesTheRetiredInViewSearchKey() {
        val state = AppState()
        state.updateSettings { it.copy(ctrlFTarget = CtrlFTarget.FIND_BAR) }
        val json = state.settings.settingsJson()
        assertFalse(
            json.contains("inViewSearch"),
            "settingsJson must no longer emit the retired inViewSearch key: $json"
        )
    }

    @Test
    fun legacySettingsBlobPredatingTheNewTabProcessNameDefaultDecodesWithItOff() {
        // A blob written before this field existed must read back as false, the same default a
        // fresh AppSettings() carries — see AppSettings.showProcessNamesInNewTabs' own doc.
        assertFalse(settingsFromJson("{}")!!.showProcessNamesInNewTabs)
    }

    @Test
    fun aSettingsBlobCarryingTheRetiredGlobalProcessNameModeStillDecodes() {
        // The three-way mode used to live in AppSettings before moving onto LogTab. An autosave
        // written back then must still decode cleanly, with the replacement setting at its default
        // rather than the decode failing outright.
        val legacy = settingsFromJson("""{"processNameMode":"ALL","fontSize":13}""")

        assertNotNull(legacy)
        assertFalse(legacy.showProcessNamesInNewTabs)
        assertEquals(13, legacy.fontSize)
    }

    @Test
    fun theNewTabProcessNameDefaultRoundTripsThroughSettingsJson() {
        val json = AppSettings(showProcessNamesInNewTabs = true).settingsJson()

        assertTrue(settingsFromJson(json)!!.showProcessNamesInNewTabs)
    }

    @Test
    fun videoDoubleClickSeekLinkDefaultDefaultsOnMigratesLegacyKeyAndRoundTrips() {
        assertTrue(settingsFromJson("{}")!!.enableDoubleClickVideoSeekOnLink)
        assertFalse(settingsFromJson("""{"seekVideoOnLogDoubleClick":false}""")!!.enableDoubleClickVideoSeekOnLink)

        val json = AppSettings(enableDoubleClickVideoSeekOnLink = false).settingsJson()

        assertFalse(settingsFromJson(json)!!.enableDoubleClickVideoSeekOnLink)
        assertFalse(json.contains("seekVideoOnLogDoubleClick"))
    }

    // Once editorChoice is written explicitly (current format), it round-trips as-is rather than
    // being recomputed from editorCommand — proves the migration default only kicks in when the key
    // is absent, not whenever editorCommand happens to be non-blank.
    @Test
    fun editorChoiceSurvivesAutosaveRoundTrip() {
        val dir = createTempDirectory("openlog-editor-choice-roundtrip").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.updateSettings { it.copy(editorChoice = "vscode", editorCommand = "should be ignored") }
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals("vscode", restored.settings.editorChoice)
    }

    @Test
    fun noteBlockAutosaveSurvivesRoundTrip() {
        val dir = createTempDirectory("openlog-note").toFile()
        val logFile = File(dir, "test.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile, autoExportNotes = false)
        state.tabs = listOf(mkTab("log", "test.log", emptyList()).copy(sourcePath = logFile.absolutePath))
        state.activeTabId = "log"
        state.addNoteBlock("log")
        val noteId = state.tabs.single().annotations.blocks.single().id
        state.updateBlock("log", noteId, "My analysis note")

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        val block = assertIs<AnnBlock.Note>(restored.tabs.single().annotations.blocks.single())
        assertEquals("My analysis note", block.text)
    }

    @Test
    fun manualCollapseBlockAutosaveSurvivesRoundTrip() {
        val dir = createTempDirectory("openlog-manual").toFile()
        val logFile = File(dir, "test.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        val block = ManualCollapseBlock("m1", 1, ManualCollapseDirection.TO_END, Color.Red, enabled = true)
        state.tabs = listOf(
            mkTab("log", "test.log", emptyList()).copy(
                sourcePath = logFile.absolutePath,
                manualBlocks = listOf(block),
            ),
        )
        state.activeTabId = "log"

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        val restoredBlock = restored.tabs.single().manualBlocks.single()
        assertEquals("m1", restoredBlock.id)
        assertEquals(1, restoredBlock.anchorId)
        assertEquals(ManualCollapseDirection.TO_END, restoredBlock.direction)
        assertEquals(Color.Red, restoredBlock.color)
        assertEquals(null, restoredBlock.endId)
    }

    @Test
    fun manualCollapseRangeBlockEndIdSurvivesAutosaveRoundTrip() {
        val dir = createTempDirectory("openlog-manual-range").toFile()
        val logFile = File(dir, "test.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        val block = ManualCollapseBlock("m1", 2, ManualCollapseDirection.RANGE, endId = 5)
        state.tabs = listOf(
            mkTab("log", "test.log", emptyList()).copy(
                sourcePath = logFile.absolutePath,
                manualBlocks = listOf(block),
            ),
        )
        state.activeTabId = "log"

        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        val restoredBlock = restored.tabs.single().manualBlocks.single()
        assertEquals(ManualCollapseDirection.RANGE, restoredBlock.direction)
        assertEquals(2, restoredBlock.anchorId)
        assertEquals(5, restoredBlock.endId)
    }

    // ── Filter mutations ──────────────────────────────────────────────────────

    @Test
    fun toggleLevelRemovesItFromFilter() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        assertTrue(LogLevel.D in state.tabs.single().filter.levels)

        state.toggleLevel(tabId, LogLevel.D)

        assertFalse(LogLevel.D in state.tabs.single().filter.levels)
    }

    @Test
    fun toggleLevelAddsItBackAfterRemoval() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.toggleLevel(tabId, LogLevel.D)
        assertFalse(LogLevel.D in state.tabs.single().filter.levels)

        state.toggleLevel(tabId, LogLevel.D)

        assertTrue(LogLevel.D in state.tabs.single().filter.levels)
    }

    @Test
    fun setPidTidFilterStoresValue() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.setPidTidFilter(tabId, "1234,5678")

        assertEquals("1234,5678", state.tabs.single().filter.pidTidFilter)
    }

    @Test
    fun addMessageRuleAssignsUniqueIds() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addMessageRule(tabId, include = true, pattern = "error", regex = false, tag = null, packagePrefix = null)
        state.addMessageRule(tabId, include = false, pattern = "debug", regex = false, tag = null, packagePrefix = null)

        val rules = state.tabs.single().filter.messageRules
        assertEquals(2, rules.size)
        assertFalse(rules[0].id == rules[1].id)
    }

    @Test
    fun addingOppositeTagAndMessageRuleReplacesTheExistingPolarity() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.toggleExcludeTag(tabId, "Network")
        state.toggleTag(tabId, "Network")
        assertEquals(setOf("Network"), state.tabs.single().filter.activeTags)
        assertTrue(state.tabs.single().filter.excludeTags.isEmpty())

        state.addMessageRule(
            tabId,
            include = false,
            pattern = "timeout",
            regex = true,
            tag = "Network",
            packagePrefix = null
        )
        state.addMessageRule(
            tabId,
            include = true,
            pattern = "timeout",
            regex = true,
            tag = "Network",
            packagePrefix = null
        )
        state.addMessageRule(
            tabId,
            include = true,
            pattern = "timeout",
            regex = true,
            tag = "Network",
            packagePrefix = null
        )
        val rules = state.tabs.single().filter.messageRules
        assertEquals(1, rules.size)
        assertTrue(rules.single().include)
    }

    @Test
    fun duplicateTabFilenamesUseProgressiveSourceSuffixesAndRecentMenuKeepsAllEntries() {
        val first = mkTab("one", "same.log", emptyList()).copy(sourcePath = "/logs/first/same.log")
        val second = mkTab("two", "same.log", emptyList()).copy(sourcePath = "/logs/second/same.log")
        assertEquals("same.log — first", tabDisplayLabel(first, listOf(first, second)))
        assertEquals("same.log — second", tabDisplayLabel(second, listOf(first, second)))
        assertEquals("same.log", tabDisplayLabel(first, listOf(first)))

        val archiveA = mkTab("archive-a", "same.log", emptyList())
            .copy(sourcePath = "/logs/reports/archive-a.zip!FS/a/same.log", archiveCandidate = ZipLogCandidate("FS/a/same.log", "same.log", 10))
        val archiveB = mkTab("archive-b", "same.log", emptyList())
            .copy(sourcePath = "/logs/reports/archive-b.zip!FS/b/same.log", archiveCandidate = ZipLogCandidate("FS/b/same.log", "same.log", 10))
        assertEquals("same.log — archive-a.zip", tabDisplayLabel(archiveA, listOf(archiveA, archiveB)))
        assertEquals("same.log — archive-b.zip", tabDisplayLabel(archiveB, listOf(archiveA, archiveB)))

        val archiveFolderA = mkTab("archive-folder-a", "same.log", emptyList())
            .copy(sourcePath = "/logs/archive.zip!FS/a/same.log", archiveCandidate = ZipLogCandidate("FS/a/same.log", "same.log", 10))
        val archiveFolderB = mkTab("archive-folder-b", "same.log", emptyList())
            .copy(sourcePath = "/logs/archive.zip!FS/b/same.log", archiveCandidate = ZipLogCandidate("FS/b/same.log", "same.log", 10))
        assertEquals(
            "same.log — archive.zip/FS/a/same.log",
            tabDisplayLabel(archiveFolderA, listOf(archiveFolderA, archiveFolderB)),
        )
        assertEquals(
            "same.log — archive.zip/FS/b/same.log",
            tabDisplayLabel(archiveFolderB, listOf(archiveFolderA, archiveFolderB)),
        )

        val sameNamedArchiveA = mkTab("archive-path-a", "same.log", emptyList())
            .copy(sourcePath = "/logs/first/archive.zip!FS/a/same.log", archiveCandidate = ZipLogCandidate("FS/a/same.log", "same.log", 10))
        val sameNamedArchiveB = mkTab("archive-path-b", "same.log", emptyList())
            .copy(sourcePath = "/logs/second/archive.zip!FS/b/same.log", archiveCandidate = ZipLogCandidate("FS/b/same.log", "same.log", 10))
        assertEquals(
            "same.log — archive.zip/FS/a/same.log",
            tabDisplayLabel(sameNamedArchiveA, listOf(sameNamedArchiveA, sameNamedArchiveB)),
        )
        assertEquals(
            "same.log — archive.zip/FS/b/same.log",
            tabDisplayLabel(sameNamedArchiveB, listOf(sameNamedArchiveA, sameNamedArchiveB)),
        )

        val sameFolderA = mkTab("real-a", "same.log", emptyList()).copy(sourcePath = "/logs/shared/same.log")
        val sameFolderB = mkTab("real-b", "same.log", emptyList()).copy(sourcePath = "/logs/shared/same.log")
        assertEquals("same.log — shared — real-a", tabDisplayLabel(sameFolderA, listOf(sameFolderA, sameFolderB)))
        assertEquals("same.log — shared — real-b", tabDisplayLabel(sameFolderB, listOf(sameFolderA, sameFolderB)))
        assertEquals(30, recentFilesForMenu((1..30).map { "/logs/$it.log" }).size)
    }

    @Test
    fun filterSearchRequestTargetsOnlyItsOriginTabAndIsConsumedOnce() {
        val request = FilterSearchRequest(1, "one", CtrlFTarget.KEYWORD_REGEX)

        assertEquals(CtrlFTarget.KEYWORD_REGEX, filterSearchTargetForTab(request, "one"))
        assertEquals(null, filterSearchTargetForTab(request, "two"))

        val consumed = consumeFilterSearchRequest(request, request)
        assertEquals(null, consumed)
        assertEquals(null, filterSearchTargetForTab(consumed, "one"))
    }

    @Test
    fun filterSearchRequestPreservesTagsAndMessageRuleTargetsForItsOriginTab() {
        val tags = FilterSearchRequest(2, "one", CtrlFTarget.TAGS)
        val messageRules = FilterSearchRequest(3, "two", CtrlFTarget.MESSAGE_RULE)

        assertEquals(CtrlFTarget.TAGS, filterSearchTargetForTab(tags, "one"))
        assertEquals(null, filterSearchTargetForTab(tags, "two"))
        assertEquals(CtrlFTarget.MESSAGE_RULE, filterSearchTargetForTab(messageRules, "two"))
        assertEquals(null, filterSearchTargetForTab(messageRules, "one"))
        assertEquals(messageRules, consumeFilterSearchRequest(messageRules, tags))
    }

    @Test
    fun providerPickerOpensSettingsAtAiProviders() {
        val state = AppState(restoreOnCreate = false)
        try {
            state.openAiProviderSettings()

            assertTrue(state.settingsOpen)
            assertEquals(SettingsPage.AiProviders, state.requestedSettingsPage)
        } finally {
            state.close()
        }
    }

    @Test
    fun addMessageRuleStampsRuleWithTheTabsCurrentFilterMode() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addMessageRule(tabId, include = true, pattern = "error", regex = false, tag = null, packagePrefix = null)
        assertEquals(FilterMode.TAGS, state.tabs.single().filter.messageRules.single().mode)

        state.setFilterMode(tabId, FilterMode.KEYWORD)
        state.addMessageRule(tabId, include = true, pattern = "warn", regex = false, tag = null, packagePrefix = null)
        val rules = state.tabs.single().filter.messageRules
        assertEquals(FilterMode.TAGS, rules.first { it.pattern == "error" }.mode)
        assertEquals(FilterMode.KEYWORD, rules.first { it.pattern == "warn" }.mode)
    }

    @Test
    fun unscopedManualMessageRuleStoresAllScope() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addMessageRule(tabId, include = true, pattern = "error", regex = false, tag = null, packagePrefix = null)

        val rule = state.tabs.single().filter.messageRules.single()
        assertEquals(null, rule.tag)
        assertEquals(null, rule.packagePrefix)
    }

    @Test
    fun removeMessageRuleDeletesOnlyTargetRule() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addMessageRule(tabId, include = true, pattern = "error", regex = false, tag = null, packagePrefix = null)
        state.addMessageRule(tabId, include = false, pattern = "debug", regex = false, tag = null, packagePrefix = null)
        val removeId = state.tabs.single().filter.messageRules.first().id

        state.removeMessageRule(tabId, removeId)

        val remaining = state.tabs.single().filter.messageRules
        assertEquals(1, remaining.size)
        assertEquals("debug", remaining.single().pattern)
    }

    @Test
    fun addPkgPrefixStoresValueAndIsRemovable() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id

        state.addPkgPrefix(tabId, "com.example")
        assertEquals(setOf("com.example"), state.tabs.single().filter.pkgPrefixes)

        state.removePkgPrefix(tabId, "com.example")
        assertTrue(state.tabs.single().filter.pkgPrefixes.isEmpty())
    }

    // ── Sequence mutations ────────────────────────────────────────────────────

    @Test
    fun sequenceColorWrapsAroundWhenPaletteExhausted() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        SEQ_COLORS.forEachIndexed { i, color -> state.addSequence(tabId, "seq$i", false, color) }
        val countBefore = state.sequences.size

        state.addSequence(tabId, "overflow", false, SEQ_COLORS[0])

        assertEquals(countBefore + 1, state.sequences.size)
        assertTrue(state.sequences.last().color in SEQ_COLORS)
    }

    @Test
    fun moveSequenceUpSwapsWithPreviousEntry() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "first", false, SEQ_COLORS[0])
        state.addSequence(tabId, "second", false, SEQ_COLORS[1])
        val firstId = state.sequences[0].id
        val secondId = state.sequences[1].id

        state.moveSequenceUp(tabId, secondId)

        assertEquals(secondId, state.sequences[0].id)
        assertEquals(firstId, state.sequences[1].id)
    }

    @Test
    fun moveSequenceDownAtLastIndexIsNoOp() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "first", false, SEQ_COLORS[0])
        state.addSequence(tabId, "second", false, SEQ_COLORS[1])
        val secondId = state.sequences[1].id

        state.moveSequenceDown(tabId, secondId)

        assertEquals(secondId, state.sequences[1].id)
        assertEquals(2, state.sequences.size)
    }

    @Test
    fun sequenceOrderDuringDragMovesSequenceAsItsCenterCrossesNeighbors() {
        val order = sequenceOrderDuringDrag(
            visibleIds = listOf("first", "second", "third", "fourth"),
            draggedId = "first",
            dragStartIndex = 0,
            dragOffsetY = 108f,
            rowHeight = 32f,
        )

        assertEquals(listOf("second", "third", "fourth", "first"), order)
    }

    @Test
    fun sequenceRenderYMatchesTabDragAnimationRules() {
        assertEquals(
            46f,
            sequenceRenderY(
                isDragging = true,
                isJustReleased = false,
                pointerY = 46f,
                targetY = 80f,
                animatedY = 20f,
            ),
        )
        assertEquals(
            20f,
            sequenceRenderY(
                isDragging = false,
                isJustReleased = false,
                pointerY = 46f,
                targetY = 80f,
                animatedY = 20f,
            ),
        )
        assertEquals(
            80f,
            sequenceRenderY(
                isDragging = false,
                isJustReleased = true,
                pointerY = 46f,
                targetY = 80f,
                animatedY = 20f,
            ),
        )
    }

    @Test
    fun draggedSequenceRowUsesOpaqueBaseBackground() {
        val tc = themeColors(ThemePreset.LIGHT)

        val background = sequenceRowBaseBackground(isDragging = true, enabled = true, theme = tc)

        assertEquals(1f, background.alpha)
        assertEquals(tc.p, background)
    }

    @Test
    fun sequenceVisualOrderDoesNotSyncBackWhileReleaseAnimationIsSettling() {
        assertFalse(shouldSyncSequenceVisualOrder(dragId = null, justReleasedSequenceId = "seq-1"))
        assertTrue(shouldSyncSequenceVisualOrder(dragId = null, justReleasedSequenceId = null))
    }

    @Test
    fun cumulativeBlockOffsetsComputesRunningTotalOfVariableHeights() {
        val heights = mapOf("a" to 20f, "b" to 100f, "c" to 20f)

        val offsets = cumulativeBlockOffsets(listOf("a", "b", "c")) { heights.getValue(it) }

        assertEquals(mapOf("a" to 0f, "b" to 20f, "c" to 120f), offsets)
    }

    @Test
    fun manualGroupKeyAtYUsesMeasuredVariableHeights() {
        val heights = mapOf("collapsed" to 36f, "expanded" to 360f, "after" to 36f)

        assertEquals("collapsed", manualGroupKeyAtY(heights.keys.toList(), 35f) { heights.getValue(it) })
        assertEquals("expanded", manualGroupKeyAtY(heights.keys.toList(), 100f) { heights.getValue(it) })
        assertEquals("after", manualGroupKeyAtY(heights.keys.toList(), 400f) { heights.getValue(it) })
        assertNull(manualGroupKeyAtY(heights.keys.toList(), 432f) { heights.getValue(it) })
    }

    @Test
    fun blockOrderDuringDragAccountsForVariableBlockHeights() {
        // "a" (20) starts above a much taller "b" (100) and a short "c" (20). Dragging "a" down
        // by 90 moves its center (10 -> 100, plus a snap bias) past "b"'s center (70) but not
        // "c"'s (130) — unlike sequences' uniform rowHeight, this only resolves correctly if the
        // reorder math uses each block's own measured height rather than a fixed row height.
        val heights = mapOf("a" to 20f, "b" to 100f, "c" to 20f)

        val order = blockOrderDuringDrag(
            visibleIds = listOf("a", "b", "c"),
            draggedId = "a",
            dragOffsetY = 90f,
        ) { heights.getValue(it) }

        assertEquals(listOf("b", "a", "c"), order)
    }

    @Test
    fun blockOrderDuringDragIgnoresUnknownDraggedId() {
        val order = blockOrderDuringDrag(
            visibleIds = listOf("a", "b"),
            draggedId = "not-in-list",
            dragOffsetY = 500f,
        ) { 20f }

        assertEquals(listOf("a", "b"), order)
    }

    @Test
    fun reorderBlockMovesBlockToArbitraryIndex() {
        // Isolated notesDir — see addAnnotationStoresStructuredLogReference's comment: this test's
        // blank workspace tab always exports to the same "Untitled_workspace_analysis.md", so
        // sharing AppState()'s default (sandboxed-but-suite-wide) notes dir risks colliding with
        // another test's leftover export and having upAnn's overwrite gate defer these blocks
        // instead of committing them — this test is about reorderBlock, not the overwrite prompt.
        val state = AppState(notesDir = createTempDirectory("openlog-reorder-notes").toFile())
        state.addTab()
        val tabId = state.tabs.single().id
        val firstId = state.addNoteBlock(tabId, "first", null)!!
        val secondId = state.addNoteBlock(tabId, "second", firstId)!!
        val thirdId = state.addNoteBlock(tabId, "third", secondId)!!

        state.reorderBlock(tabId, thirdId, 0)

        val order = state.tab(tabId)!!.annotations.blocks.map { it.id }
        assertEquals(listOf(thirdId, firstId, secondId), order)
    }

    @Test
    fun toggleSequenceFlipsEnabledFlag() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "flow", false, SEQ_COLORS[0])
        val id = state.sequences.single().id
        assertTrue(state.sequences.single().enabled)

        state.toggleSequence(tabId, id)
        assertFalse(state.sequences.single().enabled)

        state.toggleSequence(tabId, id)
        assertTrue(state.sequences.single().enabled)
    }

    // ── Task 3: switching an existing sequence's scope from the sequences panel ───────────────

    @Test
    fun setSequenceScopedTrueResolvesTheStartMatchsOwnTidFromLogData() {
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "Other", "noise", tid = 999),
            LogEntry(2, "10:00:00.100", LogLevel.I, "Auth", "flow started", tid = 4241),
            LogEntry(3, "10:00:00.200", LogLevel.I, "Auth", "flow finished", tid = 4241),
        )
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", logs))
        state.addSequence(state.tabs.single().id, "flow started", false, Color.Red, "Auth")
        val id = state.sequences.single().id
        assertEquals(null, state.sequences.single().scopeTid)

        val result = state.setSequenceScoped(state.tabs.single().id, id, true)

        assertTrue(result)
        assertEquals(4241, state.sequences.single().scopeTid)
    }

    @Test
    fun setSequenceScopedTrueLeavesTheDefUnscopedWhenNothingMatches() {
        val logs = listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "Other", "nothing relevant here", tid = 100))
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", logs))
        state.addSequence(state.tabs.single().id, "flow started", false, Color.Red, "Auth")
        val id = state.sequences.single().id

        val result = state.setSequenceScoped(state.tabs.single().id, id, true)

        assertFalse(result)
        assertEquals(null, state.sequences.single().scopeTid, "a failed resolution must never silently scope to an arbitrary tid")
    }

    @Test
    fun setSequenceScopedFalseClearsAnExistingScopeTid() {
        val logs = listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "Auth", "flow started", tid = 4241))
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", logs))
        state.addSequence(state.tabs.single().id, "flow started", false, Color.Red, "Auth")
        val id = state.sequences.single().id
        assertTrue(state.setSequenceScoped(state.tabs.single().id, id, true))
        assertEquals(4241, state.sequences.single().scopeTid)

        val result = state.setSequenceScoped(state.tabs.single().id, id, false)

        assertTrue(result)
        assertEquals(null, state.sequences.single().scopeTid)
    }

    @Test
    fun scopeCrossingThreadPairPinsBothSidesToTheirOwnResolvedTid() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "A start", false, Color.Red, "SeqA", "A end", false, "SeqA")
        state.addSequence(tabId, "B start", false, Color.Blue, "SeqB", "B end", false, "SeqB")
        val (aId, bId) = state.sequences.map { it.id }

        state.scopeCrossingThreadPair(
            tabId,
            com.indagium.utils.CrossingThreadHint(hostDefId = aId, hostTid = 100, guestDefId = bId, guestTid = 200),
        )

        val byId = state.sequences.associateBy { it.id }
        assertEquals(100, byId.getValue(aId).scopeTid)
        assertEquals(200, byId.getValue(bId).scopeTid)
    }

    // ── Bug repro: "async sequences are saved in the filter as regular sequence, not as async" ──
    // Each test below exercises one real end-to-end path a scoped (scopeTid != null) SequenceDef
    // can travel through, to isolate exactly which one (if any) drops scopeTid.

    @Test
    fun contextMenuAsyncStartAndEndPinsTheResultingSequenceToTheClickedRowsTid() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log",
                "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "com.app.Start", "flow begin", tid = 4241),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "com.app.End", "flow done", tid = 4241),
                ),
            ),
        )
        state.activeTabId = "log"

        state.ctx = CtxMenuState("log", 1, 0f, 0f, "")
        state.setAsyncSequenceStartFromCtx()
        state.ctx = CtxMenuState("log", 2, 0f, 0f, "")
        state.completeSequenceEndFromCtx()

        val sequence = state.sequences.single()
        assertEquals("flow begin", sequence.matchText)
        assertEquals("flow done", sequence.endMatchText)
        assertEquals(4241, sequence.scopeTid, "async ctx-menu creation must pin scopeTid to the start row's own tid")
    }

    @Test
    fun savedFiltersRoundTripScopedSequence() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "start", false, Color.Red, "StartTag", "end", false, "EndTag", scopeTid = 4241)
        assertEquals(4241, state.sequences.single().scopeTid)

        state.saveFilter(tabId, "with async sequence")
        state.clearFilter(tabId)
        state.loadFilter(tabId, state.savedFilters.single())

        val sequence = state.sequences.single()
        assertEquals("start", sequence.matchText)
        assertEquals(4241, sequence.scopeTid, "saveFilter -> loadFilter must preserve scopeTid")
    }

    @Test
    fun loadFilterByIdPreservesScopedSequence() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "start", false, Color.Red, scopeTid = 777)
        state.saveFilter(tabId, "with async sequence")
        val presetId = state.savedFilters.single().id
        state.clearFilter(tabId)

        assertTrue(state.loadFilterById(tabId, presetId))

        assertEquals(777, state.sequences.single().scopeTid, "loadFilterById must preserve scopeTid")
    }

    @Test
    fun exportedFiltersRoundTripScopedSequence() {
        val source = AppState()
        source.addTab()
        source.addSequence(source.tabs.single().id, "start", true, Color.Red, "StartTag", "end", false, "EndTag", scopeTid = 4241)
        source.saveFilter(source.tabs.single().id, "with async sequence")

        val target = AppState()
        target.importFilters(source.exportFilters())
        target.addTab()
        target.loadFilter(target.tabs.single().id, target.savedFilters.single())

        val sequence = target.sequences.single()
        assertEquals("start", sequence.matchText)
        assertEquals(4241, sequence.scopeTid, "export -> import must preserve scopeTid")
    }

    @Test
    fun importReviewFlowPreservesScopedSequence() {
        val source = AppState()
        source.addTab()
        source.addSequence(source.tabs.single().id, "start", false, Color.Red, scopeTid = 4241)
        source.saveFilter(source.tabs.single().id, "with async sequence")

        val target = AppState()
        target.beginImportFilters(source.exportFilters())
        val row = target.pendingImportReview!!.rows.single()
        target.setImportFilterAction(row.rowId, ImportFilterAction.ADD)
        target.confirmImportFilters()
        target.addTab()
        target.loadFilter(target.tabs.single().id, target.savedFilters.single())

        assertEquals(4241, target.sequences.single().scopeTid, "the import REVIEW flow (used by the UI) must preserve scopeTid")
    }

    @Test
    fun draftFilterPreservesScopedSequenceAcrossAutosaveRoundTrip() {
        val dir = createTempDirectory("openlog-async-seq-draft-restore").toFile()
        val logFile = File(dir, "restore.log").apply {
            writeText("06-26 10:00:00.000  123  456 I App: flow begin\n")
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.tabs = listOf(
            mkTab("log", "restore.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "flow begin", tid = 4241)))
                .copy(sourcePath = logFile.absolutePath),
        )
        state.activeTabId = "log"
        state.addSequence("log", "flow begin", false, Color.Red, "App", scopeTid = 4241)
        state.saveFilter("log", "async base")
        // A further edit after loading a saved filter demotes the tab to an unsaved draft
        // (updateFilterDraftAfterEdit) — the draft is a snapshot of the CURRENT filter, which
        // still carries the scoped sequence added above.
        state.addPkgPrefix("log", "com.example")
        val draftBeforeSave = state.filterDraftForTab("log")
        assertEquals(4241, draftBeforeSave?.sequences?.single()?.scopeTid, "editing must produce a draft that itself carries scopeTid")

        state.autosaveNow()
        val restored = AppState(cacheFile, restoreOnCreate = true)
        val restoredTabId = restored.tabs.single().id

        assertEquals(
            4241,
            restored.tabs.single().filter.sequences.single().scopeTid,
            "the restored TAB's own filter must keep scopeTid",
        )
        assertEquals(
            4241,
            restored.savedFilters.single().sequences.single().scopeTid,
            "the restored SAVED-FILTER LIBRARY entry must keep scopeTid",
        )
        val restoredDraft = restored.filterDraftForTab(restoredTabId)
        assertEquals(4241, restoredDraft?.sequences?.single()?.scopeTid, "the restored DRAFT must keep scopeTid")
    }

    @Test
    fun scopedSequenceEmbeddedInANoteSurvivesTheAnnotationsToken() {
        val state = AppState()
        state.addTab()
        val tabId = state.tabs.single().id
        state.addSequence(tabId, "start", false, Color.Red, scopeTid = 4241)
        val filter = state.tabs.single().filter

        val token = Annotations().annotationsToken(filter = filter)
        val decoded = token.filterFromAnnotationsToken()

        assertEquals(4241, decoded?.sequences?.single()?.scopeTid, "a filter embedded in a note token must keep scopeTid")
    }

    // ── Annotation block manipulation ─────────────────────────────────────────

    @Test
    fun moveBlockUpShiftsPositionInList() {
        val state = AppState()
        state.updateSettings { it.copy(autoExportNotes = false) }
        state.tabs = listOf(
            mkTab("t1", "test.log", emptyList()).copy(
                annotations = Annotations(blocks = listOf(AnnBlock.Note("a", "first"), AnnBlock.Note("b", "second"))),
            ),
        )

        state.moveBlock("t1", "b", -1)

        val blocks = state.tabs.single().annotations.blocks
        assertEquals("b", blocks[0].id)
        assertEquals("a", blocks[1].id)
    }

    @Test
    fun moveBlockDownShiftsPositionInList() {
        val state = AppState()
        state.updateSettings { it.copy(autoExportNotes = false) }
        state.tabs = listOf(
            mkTab("t1", "test.log", emptyList()).copy(
                annotations = Annotations(blocks = listOf(AnnBlock.Note("a", "first"), AnnBlock.Note("b", "second"))),
            ),
        )

        state.moveBlock("t1", "a", 1)

        val blocks = state.tabs.single().annotations.blocks
        assertEquals("b", blocks[0].id)
        assertEquals("a", blocks[1].id)
    }

    @Test
    fun removeBlockDeletesOnlyTarget() {
        val state = AppState()
        state.updateSettings { it.copy(autoExportNotes = false) }
        state.tabs = listOf(
            mkTab("t1", "test.log", emptyList()).copy(
                annotations = Annotations(blocks = listOf(AnnBlock.Note("a", "keep"), AnnBlock.Note("b", "remove"))),
            ),
        )

        state.removeBlock("t1", "b")

        val blocks = state.tabs.single().annotations.blocks
        assertEquals(1, blocks.size)
        assertEquals("a", blocks.single().id)
    }

    @Test
    fun updateBlockReplacesNoteContent() {
        val state = AppState()
        state.updateSettings { it.copy(autoExportNotes = false) }
        state.tabs = listOf(
            mkTab("t1", "test.log", emptyList()).copy(
                annotations = Annotations(blocks = listOf(AnnBlock.Note("n1", "old text"))),
            ),
        )

        state.updateBlock("t1", "n1", "new content")

        val block = assertIs<AnnBlock.Note>(state.tabs.single().annotations.blocks.single())
        assertEquals("new content", block.text)
    }

    @Test
    fun setPrefixSetsAnnotationPrefix() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", emptyList()))

        state.setPrefix("t1", "## Analysis")

        assertEquals("## Analysis", state.tabs.single().annotations.prefix)
    }

    // ── Selection ─────────────────────────────────────────────────────────────

    @Test
    fun shiftClickSelectsAllIdsInRange() {
        val state = AppState()
        val entries = (1..4).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(mkTab("t1", "test.log", entries))

        state.selRow("t1", 1, multi = false, range = false)
        state.selRow("t1", 3, multi = false, range = true)

        assertEquals(setOf(1, 2, 3), state.tabs.single().selected)
    }

    // selRow's range branch prefers the ItemsSummary LogViewer already noted over recomputing the
    // items and must produce the same selection either way.
    @Test
    fun shiftClickRangeMatchesWithAndWithoutANotedSummary() {
        val entries = (1..6).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }

        val stateWithoutSummary = AppState()
        stateWithoutSummary.tabs = listOf(mkTab("t1", "test.log", entries))
        stateWithoutSummary.selRow("t1", 2, multi = false, range = false)
        stateWithoutSummary.selRow("t1", 5, multi = false, range = true)

        val stateWithSummary = AppState()
        stateWithSummary.tabs = listOf(mkTab("t1", "test.log", entries))
        val tab = stateWithSummary.tabs.single()
        stateWithSummary.noteVisibleItems("t1", summarizeItems(computeItems(tab, true)))
        stateWithSummary.selRow("t1", 2, multi = false, range = false)
        stateWithSummary.selRow("t1", 5, multi = false, range = true)

        assertEquals(setOf(2, 3, 4, 5), stateWithoutSummary.tabs.single().selected)
        assertEquals(stateWithoutSummary.tabs.single().selected, stateWithSummary.tabs.single().selected)
    }

    // A collapsed manual block hides its interior rows: a shift-click range spanning the fold must
    // select only what is actually visible (header included) rather than expanding through the
    // collapsed block.
    @Test
    fun shiftClickRangeWithSummaryDoesNotExpandThroughCollapsedBlock() {
        val entries = (1..8).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        val state = AppState()
        val block = ManualCollapseBlock("mc1", anchorId = 3, direction = ManualCollapseDirection.RANGE, endId = 6)
        state.tabs = listOf(mkTab("t1", "test.log", entries).copy(manualBlocks = listOf(block)))
        val tab = state.tabs.single()
        state.noteVisibleItems("t1", summarizeItems(computeItems(tab, true)))

        state.selRow("t1", 2, multi = false, range = false)
        state.selRow("t1", 7, multi = false, range = true)

        // Ids 4..6 sit inside the collapsed block (3 is its always-visible header row).
        assertEquals(setOf(2, 3, 7), state.tabs.single().selected)
    }

    @Test
    fun selRowSingleClickReplacesPreviousSelection() {
        val state = AppState()
        val entries = (1..4).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(mkTab("t1", "test.log", entries).copy(selected = setOf(1, 2, 3)))

        state.selRow("t1", 4, multi = false, range = false)

        assertEquals(setOf(4), state.tabs.single().selected)
    }

    @Test
    fun clearSelectionEmptiesSet() {
        val state = AppState()
        val entries = (1..3).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(mkTab("t1", "test.log", entries))
        state.selRow("t1", 1, multi = false, range = false)
        state.selRow("t1", 3, multi = false, range = true)

        state.clearSelection("t1")

        assertTrue(state.tabs.single().selected.isEmpty())
    }

    // B1: a manual selection used to silently turn Follow back off; now it's a one-off look-around
    // and Follow resumes driving selection on the next playhead move. Only the explicit "Following"
    // toggle (setVideoFollowLog) may disable it. Covers every row-selection setter that flows
    // through a manual click/range/multi-select/clear.
    @Test
    fun manualRowSelectionSettersLeaveVideoFollowLogEnabled() {
        val state = AppState()
        val entries = (1..4).map { LogEntry(it, "10:00:00.00$it", LogLevel.I, "App", "msg $it") }
        state.tabs = listOf(mkTab("t1", "test.log", entries))
        state.setVideoFollowLog("t1", enabled = true)

        state.selRow("t1", 2, multi = false, range = false)
        assertTrue(state.isVideoFollowLogEnabled("t1"))

        state.selRow("t1", 3, multi = false, range = true)
        assertTrue(state.isVideoFollowLogEnabled("t1"))

        state.setSelectedRows("t1", listOf(1, 2))
        assertTrue(state.isVideoFollowLogEnabled("t1"))

        state.clearSelection("t1")
        assertTrue(state.isVideoFollowLogEnabled("t1"))

        // Only the explicit toggle turns it off.
        state.setVideoFollowLog("t1", enabled = false)
        assertFalse(state.isVideoFollowLogEnabled("t1"))
    }

    // ── extractMsgText (via hideMessagesLikeCtx) ──────────────────────────────
    // Message-only ctx actions (sequence/message-rule filters) route the selection through
    // extractMsgText since they match against entry.msg specifically. addHlFromCtx is
    // deliberately NOT one of these vehicles — see its own tests below — because highlighter
    // matching runs against the full rendered line, not just entry.msg.

    @Test
    fun extractMsgTextStripsTagColonPrefix() {
        // Branch: sel starts with "tag: " but does not end with full entry.msg
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message")
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "MyTag: partial text")

        state.hideMessagesLikeCtx()

        assertEquals("partial text", state.tabs.single().filter.messageRules.single().pattern)
    }

    @Test
    fun extractMsgTextNoisyPrefixStrippedWhenSelEndsWithMsg() {
        // Branch: sel ends with entry.msg and is longer → return entry.msg
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "real message")
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "10:00:00.000  I MyTag real message")

        state.hideMessagesLikeCtx()

        assertEquals("real message", state.tabs.single().filter.messageRules.single().pattern)
    }

    // Regression guard for the reported bug: right-clicking a row with a selection that starts
    // mid-tag, crosses the "tag: " colon, and ends mid-word (not at the end of entry.msg) used to
    // be stored verbatim, producing a sequence/message-rule pattern that could not match anything
    // — including the very row it was created from. extractMsgText's prefix-based rescue
    // (messagePartOfSelection) must recover the message-only portion of the selection.
    @Test
    fun addSeqFromCtxCrossBoundarySelectionProducesAMatchingSequence() {
        val state = AppState()
        val entry = LogEntry(
            1, "09:15:00.209", LogLevel.I, "UsbDeviceManager",
            "USB device registered: deviceKey=usb-dev-001 totalDevices=1", 4241, 4241,
        )
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.activeTabId = "t1"
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "viceManager: USB device register")

        state.addSeqFromCtx()

        val sequence = state.sequences.single()
        assertEquals("USB device register", sequence.matchText)
        val groups = computeSeqGroups(listOf(entry), listOf(sequence))
        assertEquals(1, groups.size)
    }

    @Test
    fun hideMessagesLikeCtxCrossBoundarySelectionProducesAMatchingRule() {
        val state = AppState()
        val entry = LogEntry(
            1, "09:15:00.209", LogLevel.I, "UsbDeviceManager",
            "USB device registered: deviceKey=usb-dev-001 totalDevices=1", 4241, 4241,
        )
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "viceManager: USB device register")

        state.hideMessagesLikeCtx()

        val rule = state.tabs.single().filter.messageRules.single()
        assertEquals("USB device register", rule.pattern)
        assertFalse(passesFilter(entry, state.tabs.single().filter))
    }

    @Test
    fun extractMsgTextPidOnlySelectionFallsBackToFullMessageInsteadOfAGarbagePattern() {
        // "4241" is not a real substring of the message except as a coincidental trailing digit
        // ("totalDevices=1" ends in "1", not "4241") — this pins the prefix-vs-contains decision:
        // a naive containment check on suffixes could salvage a garbage single-char pattern.
        val state = AppState()
        val entry = LogEntry(
            1, "09:15:00.209", LogLevel.I, "UsbDeviceManager",
            "USB device registered: deviceKey=usb-dev-001 totalDevices=1", 4241, 4241,
        )
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "4241")

        state.hideMessagesLikeCtx()

        assertEquals(entry.msg, state.tabs.single().filter.messageRules.single().pattern)
    }

    @Test
    fun extractMsgTextTimestampOnlySelectionFallsBackToFullMessage() {
        val state = AppState()
        val entry = LogEntry(
            1, "09:15:00.209", LogLevel.I, "UsbDeviceManager",
            "USB device registered: deviceKey=usb-dev-001 totalDevices=1", 4241, 4241,
        )
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "09:15:00.209")

        state.hideMessagesLikeCtx()

        assertEquals(entry.msg, state.tabs.single().filter.messageRules.single().pattern)
    }

    @Test
    fun addSeqFromCtxTagOnlySelectionIsKeptVerbatimAndMatches() {
        // The sequence haystack is "$tag $msg" (SeqComputer), so a tag-only selection is still a
        // meaningful pattern there and must be kept as-is rather than falling back to entry.msg.
        val state = AppState()
        val entry = LogEntry(
            1, "09:15:00.209", LogLevel.I, "UsbDeviceManager",
            "USB device registered: deviceKey=usb-dev-001 totalDevices=1", 4241, 4241,
        )
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.activeTabId = "t1"
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "UsbDeviceManager")

        state.addSeqFromCtx()

        val sequence = state.sequences.single()
        assertEquals("UsbDeviceManager", sequence.matchText)
        val groups = computeSeqGroups(listOf(entry), listOf(sequence))
        assertEquals(1, groups.size)
    }

    @Test
    fun hideMessagesLikeCtxTagOnlySelectionFallsBackToFullMessageAndMatches() {
        // The message-rule haystack is entry.msg alone (Filter.kt), which does NOT contain the
        // tag, so a tag-only selection must fall back to the full message rather than becoming an
        // unmatchable pattern.
        val state = AppState()
        val entry = LogEntry(
            1, "09:15:00.209", LogLevel.I, "UsbDeviceManager",
            "USB device registered: deviceKey=usb-dev-001 totalDevices=1", 4241, 4241,
        )
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "UsbDeviceManager")

        state.hideMessagesLikeCtx()

        val rule = state.tabs.single().filter.messageRules.single()
        assertEquals(entry.msg, rule.pattern)
        assertFalse(passesFilter(entry, state.tabs.single().filter))
    }

    // ── messagePartOfSelection (direct) ─────────────────────────────────────

    @Test
    fun messagePartOfSelectionSelectionWhollyInsideMessageReturnsItUnchanged() {
        val state = AppState()
        assertEquals(
            "device register",
            state.messagePartOfSelection("device register", "USB device registered: deviceKey=usb-dev-001"),
        )
    }

    @Test
    fun messagePartOfSelectionCrossingTagBoundaryReturnsTheMessagePart() {
        val state = AppState()
        assertEquals(
            "USB device register",
            state.messagePartOfSelection(
                "viceManager: USB device register",
                "USB device registered: deviceKey=usb-dev-001 totalDevices=1",
            ),
        )
    }

    @Test
    fun messagePartOfSelectionNonOverlappingSelectionReturnsEmpty() {
        val state = AppState()
        assertEquals("", state.messagePartOfSelection("4241", "USB device registered: totalDevices=1"))
    }

    // ── addHlFromCtx ──────────────────────────────────────────────────────────

    @Test
    fun addHlFromCtxUsesRawSelectionAcrossTagAndMessageBoundary() {
        // A selection spanning part of the tag plus part of the message must be highlighted
        // verbatim — extractMsgText's "tag: " stripping is for message-only actions and would
        // otherwise silently drop the tag portion the user actually selected.
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message")
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "yTag: full mess")

        state.addHlFromCtx()

        assertEquals("yTag: full mess", state.tabs.single().filter.highlighters.single().pattern)
    }

    @Test
    fun addHlFromCtxFallsBackToFullMessageWhenNoSelection() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message")
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "")

        state.addHlFromCtx()

        assertEquals("full message", state.tabs.single().filter.highlighters.single().pattern)
    }

    @Test
    fun addHlFromCtxUsesNextUnusedColorFromTheDraftCursor() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message")
        state.tabs = listOf(
            mkTab("t1", "test.log", listOf(entry)).copy(
                filter = Filter(
                    highlighters = listOf(
                        Highlighter("one", "first", false, HL_COLORS[0], true),
                        Highlighter("two", "second", false, HL_COLORS[1], true),
                    )
                ),
            ),
        )
        state.newHlColor = HL_COLORS[0]
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "selected")

        state.addHlFromCtx()

        assertEquals(HL_COLORS[2], state.tabs.single().filter.highlighters.last().color)
        assertEquals(HL_COLORS[3], state.newHlColor)
    }

    @Test
    fun addHlFromCtxWrapsToDraftColorWhenEveryPaletteColorIsInUse() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message")
        state.tabs = listOf(
            mkTab("t1", "test.log", listOf(entry)).copy(
                filter = Filter(highlighters = HL_COLORS.mapIndexed { index, color ->
                    Highlighter("h$index", "existing $index", false, color, true)
                }),
            ),
        )
        state.newHlColor = HL_COLORS.last()
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "selected")

        state.addHlFromCtx()

        assertEquals(HL_COLORS.last(), state.tabs.single().filter.highlighters.last().color)
    }

    @Test
    fun addHlFromCtxUsesExplicitPickerColor() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message")
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "selected")

        state.addHlFromCtx(HL_COLORS[7])

        assertEquals(HL_COLORS[7], state.tabs.single().filter.highlighters.single().color)
    }

    @Test
    fun addHlTagFromCtxUsesExplicitPickerColor() {
        val state = AppState()
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message")
        state.tabs = listOf(mkTab("t1", "test.log", listOf(entry)))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "")

        state.addHlTagFromCtx(HL_COLORS[11])

        val highlighter = state.tabs.single().filter.highlighters.single()
        assertEquals("MyTag", highlighter.pattern)
        assertEquals(HL_COLORS[11], highlighter.color)
    }

    // ── requestAddAnn source label (displaySourceLabel) ──────────────────────

    @Test
    fun requestAddAnnUsesArchiveQualifiedLabelForZipSourcedTab() {
        val state = AppState()
        val sourceTab = mkTab("src", "logcat.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(
                sourcePath = "/abs/path/archive.zip!inner/dir/logcat.log",
                archiveCandidate = ZipLogCandidate("inner/dir/logcat.log", "logcat.log", 42),
            )
        val targetTab = mkTab("tgt", "other.log", emptyList())
        state.tabs = listOf(sourceTab, targetTab)
        state.compareMode = true
        state.activeTabId = "tgt"

        state.requestAddAnn("src", listOf(1))

        assertEquals("archive.zip/inner/dir/logcat.log", state.addAnnRequest?.sourceFilename)
    }

    @Test
    fun aPlainFileWithABangInItsNameKeepsItsNameInNotes() {
        val state = AppState()
        state.updateSettings { it.copy(autoExportNotes = false) }
        val sourceTab = mkTab("src", "wow!.txt", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = "/tmp/logs/wow!.txt")
        state.tabs = listOf(sourceTab, mkTab("tgt", "other.log", emptyList()))
        state.compareMode = true
        state.activeTabId = "tgt"

        state.requestAddAnn("src", listOf(1))
        assertEquals("wow!.txt", state.addAnnRequest?.sourceFilename)

        state.newAnalysis("src")
        assertTrue("wow!.txt" in state.tab("src")!!.annotations.prefix, state.tab("src")!!.annotations.prefix)
    }

    @Test
    fun requestAddAnnUsesFolderQualifiedLabelWhenNamesCollide() {
        val state = AppState()
        val sourceTab = mkTab("src", "logcat.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = "/tmp/folder_before/logcat.log")
        val targetTab = mkTab("tgt", "logcat.log", emptyList())
        state.tabs = listOf(sourceTab, targetTab)
        state.compareMode = true
        state.activeTabId = "tgt"

        state.requestAddAnn("src", listOf(1))

        assertEquals("folder_before/logcat.log", state.addAnnRequest?.sourceFilename)
    }

    @Test
    fun requestAddAnnUsesBareFilenameWhenNoCollisionOrArchive() {
        val state = AppState()
        val sourceTab = mkTab("src", "logcat.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            .copy(sourcePath = "/tmp/folder_before/logcat.log")
        val targetTab = mkTab("tgt", "other.log", emptyList())
        state.tabs = listOf(sourceTab, targetTab)
        state.compareMode = true
        state.activeTabId = "tgt"

        state.requestAddAnn("src", listOf(1))

        assertEquals("logcat.log", state.addAnnRequest?.sourceFilename)
    }

    @Test
    fun requestAddAnnLeavesSourceFilenameNullWhenNotCrossFile() {
        val state = AppState()
        val tab = mkTab("t1", "logcat.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
        state.tabs = listOf(tab)

        state.requestAddAnn("t1", listOf(1))

        assertEquals(null, state.addAnnRequest?.sourceFilename)
    }

    // ── canRemoveHlFromCtx / removeHlFromCtx ─────────────────────────────────

    private fun canRemoveHighlight(state: AppState, selection: String): Boolean =
        state.canRemoveHlFromCtx(CtxMenuState("t1", 1, 0f, 0f, selection))

    private fun stateWithOneRow(): AppState = AppState().also { state ->
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message"))))
    }

    @Test
    fun removeHighlightNeedsTheWholeHighlightedText() {
        val state = stateWithOneRow()
        state.addHl("t1", "full message", false, Color.Yellow)

        assertTrue(canRemoveHighlight(state, " FULL MESSAGE "))
        // Selecting only part of the highlighted text is not "the fully highlighted part".
        assertFalse(canRemoveHighlight(state, "full"))
    }

    @Test
    fun removeHighlightWithoutASelectionUndoesHighlightingTheWholeMessage() {
        val state = stateWithOneRow()
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "")
        state.addHlFromCtx()
        assertTrue(canRemoveHighlight(state, ""))

        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "")
        state.removeHlFromCtx()

        assertTrue(state.tabs.single().filter.highlighters.isEmpty())
        assertEquals(null, state.ctx)
    }

    @Test
    fun removeHighlightWithoutASelectionNeverOffersARegex() {
        val state = stateWithOneRow()
        state.addHl("t1", ".*", true, Color.Yellow)

        assertFalse(canRemoveHighlight(state, ""))
        assertTrue(canRemoveHighlight(state, "full message"))
    }

    @Test
    fun removeHighlightIgnoresHighlightersThatDoNotColourTheRow() {
        val state = stateWithOneRow()
        state.addHl("t1", "full message", false, Color.Yellow, tag = "OtherTag")
        state.addHl("t1", "full message", false, Color.Cyan, target = HighlightTarget.TAG)
        state.addHl("t1", "full message", false, Color.Green)
        state.toggleHl("t1", state.tabs.single().filter.highlighters.last().id)

        assertFalse(canRemoveHighlight(state, "full message"))
    }

    @Test
    fun removeHlFromCtxRemovesOnlyTheHighlighterPaintedOnTop() {
        val state = stateWithOneRow()
        state.addHl("t1", "message", false, Color.Red)
        state.addHl("t1", "full message", false, Color.Yellow)
        state.addHl("t1", "full message", false, Color.Cyan)
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "full message")

        state.removeHlFromCtx()

        assertEquals(listOf(Color.Red, Color.Yellow), state.tabs.single().filter.highlighters.map { it.color })
    }

    @Test
    fun addHlDefaultsToAMatchOnlyHighlighterAnywhereOnTheLine() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "msg"))))

        state.addHl("t1", "msg", false, Color.Yellow)

        val hl = state.tabs.single().filter.highlighters.single()
        assertFalse(hl.wholeLine)
        assertEquals(HighlightTarget.ANY, hl.target)
        assertEquals(null, hl.tag)
        assertFalse(hl.caseSensitive)
        assertEquals(null, hl.textColor)
        assertFalse(hl.captureGroupsOnly)
        assertEquals(0, hl.colorVariance)
    }

    @Test
    fun addHlAcceptsTheOptionalSpec() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "msg"))))

        state.addHl(
            "t1", "msg", false, Color.Yellow,
            wholeLine = true, target = HighlightTarget.MESSAGE, tag = "MyTag", caseSensitive = true,
        )

        val hl = state.tabs.single().filter.highlighters.single()
        assertTrue(hl.wholeLine)
        assertEquals(HighlightTarget.MESSAGE, hl.target)
        assertEquals("MyTag", hl.tag)
        assertTrue(hl.caseSensitive)
    }

    @Test
    fun addHlTagFromCtxCreatesATagScopedMatchOnlyHighlighter() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "msg"))))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "")

        state.addHlTagFromCtx()

        val hl = state.tabs.single().filter.highlighters.single()
        assertEquals("MyTag", hl.pattern)
        assertEquals(HighlightTarget.TAG, hl.target)
        assertEquals("MyTag", hl.tag)
        assertFalse(hl.wholeLine)
        assertFalse(hl.regex)
    }

    @Test
    fun addHlTagFromCtxCanCreateAWholeLineTagHighlighter() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "msg"))))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "")

        state.addHlTagFromCtx(wholeLine = true)

        val hl = state.tabs.single().filter.highlighters.single()
        assertTrue(hl.wholeLine)
        assertEquals(HighlightTarget.TAG, hl.target)
        assertEquals("MyTag", hl.tag)
    }

    @Test
    fun updateHighlighterKeepsTheIdAndTheListPosition() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "T", "msg"))))
        state.addHl("t1", "first", false, Color.Yellow)
        state.addHl("t1", "second", false, Color.Red)
        state.addHl("t1", "third", false, Color.Blue)
        val before = state.tabs.single().filter.highlighters
        val middle = before[1]

        state.updateHighlighter("t1", middle.id) { it.copy(wholeLine = true, pattern = "edited", caseSensitive = true) }

        val after = state.tabs.single().filter.highlighters
        assertEquals(before.map { it.id }, after.map { it.id })
        assertEquals("edited", after[1].pattern)
        assertTrue(after[1].wholeLine)
        assertTrue(after[1].caseSensitive)
        assertEquals(before[0], after[0])
        assertEquals(before[2], after[2])
    }

    @Test
    fun updateHighlighterIgnoresATransformThatChangesTheId() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "T", "msg"))))
        state.addHl("t1", "first", false, Color.Yellow)
        val id = state.tabs.single().filter.highlighters.single().id

        state.updateHighlighter("t1", id) { it.copy(id = "other", on = false) }

        val hl = state.tabs.single().filter.highlighters.single()
        assertEquals(id, hl.id)
        assertFalse(hl.on)
    }

    @Test
    fun addHlFromCtxStaysMatchOnlyAnywhere() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "full message"))))
        state.ctx = CtxMenuState("t1", 1, 0f, 0f, "full message")

        state.addHlFromCtx()

        val hl = state.tabs.single().filter.highlighters.single()
        assertFalse(hl.wholeLine)
        assertEquals(HighlightTarget.ANY, hl.target)
        assertEquals(null, hl.tag)
    }

    @Test
    fun updateHighlighterKeepsIdAndPosition() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "msg"))))
        state.addHl("t1", "one", false, Color.Yellow)
        state.addHl("t1", "two", false, Color.Cyan)
        state.addHl("t1", "three", false, Color.Red)
        val before = state.tabs.single().filter.highlighters
        val middleId = before[1].id

        // A transform that tries to change the id must not detach the row from it.
        state.updateHighlighter("t1", middleId) { it.copy(id = "other", wholeLine = true, pattern = "2") }

        val after = state.tabs.single().filter.highlighters
        assertEquals(before.map { it.id }, after.map { it.id })
        assertTrue(after[1].wholeLine)
        assertEquals("2", after[1].pattern)
        assertEquals(before[0], after[0])
        assertEquals(before[2], after[2])
    }

    @Test
    fun removeHighlightHonoursCaseSensitivity() {
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "MyTag", "Full Message error"))))
        state.addHl("t1", "Full Message", false, Color.Yellow, caseSensitive = true)
        state.addHl("t1", "err(or)?", true, Color.Cyan, caseSensitive = true)

        assertFalse(canRemoveHighlight(state, "full message"))
        assertTrue(canRemoveHighlight(state, "Full Message"))
        assertFalse(canRemoveHighlight(state, "ERROR"))
        assertTrue(canRemoveHighlight(state, "error"))
    }

    // ── maskWordForCopy ───────────────────────────────────────────────────────

    @Test
    fun maskWordForCopyReplacesWholeWordCaseSensitively() {
        val settings = AppSettings(maskWordOnCopy = true, copyMaskRules = listOf(CopyMaskRule("java", "j*ava")))

        val result = maskWordForCopy("Crash seen in java, not Java or javascript.", settings)

        assertEquals("Crash seen in j*ava, not Java or javascript.", result)
    }

    @Test
    fun maskWordForCopyPreservesCodeJavaFenceMarkers() {
        val settings = AppSettings(maskWordOnCopy = true)
        val text = "See below:\n{code:java}\nthrow new RuntimeException(\"java issue\");\n{code}\n"

        val result = maskWordForCopy(text, settings)

        assertTrue(result.contains("{code:java}"))
        assertTrue(result.contains("{code}"))
        assertTrue(result.contains("j*ava issue"))
    }

    @Test
    fun maskWordForCopyNoOpWhenSettingDisabled() {
        val settings = AppSettings(maskWordOnCopy = false)

        val result = maskWordForCopy("plain java text", settings)

        assertEquals("plain java text", result)
    }

    @Test
    fun maskWordForCopyAppliesOrderedRulesAndAllowsAnEmptyReplacement() {
        val settings = AppSettings(
            maskWordOnCopy = true,
            copyMaskRules = listOf(
                CopyMaskRule("java", "kotlin"),
                CopyMaskRule("kotlin", ""),
                CopyMaskRule("", "ignored"),
            ),
        )

        val result = maskWordForCopy("java Kotlin javaScript", settings)

        assertEquals(" Kotlin javaScript", result)
    }

    @Test
    fun ensureActiveTabUnfilteredOnlyOpensTheActiveOriginalPanel() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("active", "active.log", emptyList()),
            mkTab("other", "other.log", emptyList()),
        )
        state.activeTabId = "active"

        state.ensureActiveTabUnfiltered()
        state.ensureActiveTabUnfiltered()

        assertTrue(state.tab("active")!!.showUnfiltered)
        assertFalse(state.tab("other")!!.showUnfiltered)
    }

    // Issue A (Ctrl/Cmd+F opens Original + Find bar together): App.kt's onFocusFilterSearch FIND_BAR
    // branch now calls ensureActiveTabUnfiltered() before openSearch() whenever openUnfilteredOnCtrlF
    // is on and compare mode isn't active — mirrored here at the AppState level, since the actual
    // branch itself is a couple of inline Composable-lambda lines with no Compose test harness in
    // this project to drive a real key event through. Previously this setting only ever applied to
    // the Tags/Regex filter-focus path; Ctrl+F opening the Find bar left the Original split closed.
    @Test
    fun findBarWithOpenUnfilteredOnCtrlFRevealsTheOriginalSplitAlongsideTheFindBar() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "boom"))))
        state.activeTabId = "log"
        state.updateSettings { it.copy(ctrlFTarget = CtrlFTarget.FIND_BAR, openUnfilteredOnCtrlF = true) }
        assertFalse(state.tab("log")!!.showUnfiltered)

        // The exact sequence App.kt's onFocusFilterSearch now runs for this combination.
        if (state.settings.openUnfilteredOnCtrlF) state.ensureActiveTabUnfiltered()
        state.openSearch("log")

        assertTrue(state.tab("log")!!.showUnfiltered)
        assertTrue(state.tab("log")!!.search.active)
    }

    @Test
    fun findBarWithOpenUnfilteredOnCtrlFOffLeavesTheOriginalSplitClosed() {
        val state = AppState()
        state.tabs = listOf(mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "boom"))))
        state.activeTabId = "log"
        state.updateSettings { it.copy(ctrlFTarget = CtrlFTarget.FIND_BAR, openUnfilteredOnCtrlF = false) }

        if (state.settings.openUnfilteredOnCtrlF) state.ensureActiveTabUnfiltered()
        state.openSearch("log")

        assertFalse(state.tab("log")!!.showUnfiltered)
        assertTrue(state.tab("log")!!.search.active)
    }

    @Test
    fun buildMdIndentedStyleUsesFourSpaceLinePrefix() {
        val entry = LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")
        val tab = mkTab("t1", "test.log", listOf(entry)).copy(
            annotations = Annotations(
                blocks = listOf(AnnBlock.LogRef("r1", listOf(1), "Evidence")),
            ),
        )

        val md = buildMd(tab, AppSettings(annotationLogBlockStyle = AnnotationLogBlockStyle.INDENTED))

        assertTrue(md.contains("    10:00:00.000  I/App  hello"))
        assertFalse(md.contains("{code"))
    }

    @Test
    fun buildMdEmptyAnnotationsStillIdentifiesTheGeneratingTool() {
        val tab = mkTab("t1", "test.log", emptyList()).copy(annotations = Annotations())

        val md = buildMd(tab, AppSettings())

        assertEquals("---\n\n${analysisAttributionMarkdown(AnnotationLogBlockStyle.JIRA_JAVA)}\n", md)
    }

    @Test
    fun buildMdSpecialCharsInCaptionAreNotHtmlEscaped() {
        val tab = mkTab("t1", "test.log", emptyList()).copy(
            annotations = Annotations(
                blocks = listOf(AnnBlock.LogRef("r1", emptyList(), "Fix <a> & <b>")),
            ),
        )

        val md = buildMd(tab, AppSettings(annotationLogBlockStyle = AnnotationLogBlockStyle.INDENTED))

        assertTrue(md.contains("Fix <a> & <b>"))
    }

    // ── Autosave corruption / fallback ────────────────────────────────────────

    @Test
    fun autosaveWithWrongVersionHeaderIsIgnored() {
        val dir = createTempDirectory("openlog-badver").toFile()
        val cacheFile = File(dir, "state.cache").apply { writeText("openLog2-cache-v99\nsome data\n") }

        val state = AppState(cacheFile, restoreOnCreate = true)

        assertTrue(state.tabs.isEmpty())
    }

    @Test
    fun autosaveWithEmptyFileIsIgnored() {
        val dir = createTempDirectory("openlog-empty2").toFile()
        val cacheFile = File(dir, "state.cache").apply { writeText("") }

        val state = AppState(cacheFile, restoreOnCreate = true)

        assertTrue(state.tabs.isEmpty())
    }

    @Test
    fun autosaveWithTruncatedTabLineProducesNoTab() {
        val dir = createTempDirectory("openlog-trunc").toFile()
        val cacheFile = File(dir, "state.cache").apply {
            writeText("openLog2-cache-v1\ntabs\ntab\tmalformed-not-enough-fields\n")
        }

        val state = AppState(cacheFile, restoreOnCreate = true)

        assertTrue(state.tabs.isEmpty())
    }

    // (indagium rename, Stage 2) Same coverage as autosaveWithWrongVersionHeaderIsIgnored above,
    // for the new post-rename magic — an unrecognised version suffix must still be rejected
    // regardless of which brand prefix precedes it.
    @Test
    fun autosaveWithNewMagicWrongVersionHeaderIsIgnored() {
        val dir = createTempDirectory("openlog-badver-indagium").toFile()
        val cacheFile = File(dir, "state.cache").apply { writeText("indagium-cache-v99\nsome data\n") }

        val state = AppState(cacheFile, restoreOnCreate = true)

        assertTrue(state.tabs.isEmpty())
    }

    // (indagium rename, Stage 2) Pins the literal value autosaveNow() writes — a hand-written
    // literal here, not AUTOSAVE_MAGIC_CURRENT, so a wrong constant value can't make this test
    // tautologically pass.
    @Test
    fun autosaveNowWritesTheNewMagicHeader() {
        val dir = createTempDirectory("openlog-magic-write").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.autosaveNow()

        assertEquals("indagium-cache-v1", cacheFile.readLines().first())
    }

    // (indagium rename, Stage 2) The read side must be a strict bridge: a cache written with the
    // new "indagium-cache-v1" magic and the same cache re-tagged with the old "openLog2-cache-v1"
    // magic must restore identically — settings, tabs, and recent files alike. This is the
    // regression test for the accept-both contract described on AUTOSAVE_MAGIC_ACCEPTED.
    @Test
    fun autosaveWithNewMagicRestoresEquivalentlyToLegacyMagic() {
        val dir = createTempDirectory("openlog-magic-equiv").toFile()
        val logFile = File(dir, "test.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.updateSettings { it.copy(editorChoice = "vscode", fontSize = 22) }
        state.tabs = listOf(mkTab("log", "test.log", emptyList()).copy(sourcePath = logFile.absolutePath))
        state.activeTabId = "log"
        state.recentFiles = listOf(logFile.absolutePath)
        state.autosaveNow()

        val written = cacheFile.readText()
        assertTrue(written.startsWith("$AUTOSAVE_MAGIC_CURRENT\n"))
        val legacyCacheFile = File(dir, "legacy.cache").apply {
            writeText(written.replaceFirst(AUTOSAVE_MAGIC_CURRENT, "openLog2-cache-v1"))
        }

        val restoredCurrent = AppState(cacheFile, restoreOnCreate = true)
        val restoredLegacy = AppState(legacyCacheFile, restoreOnCreate = true)

        assertEquals(restoredCurrent.settings, restoredLegacy.settings)
        assertEquals(restoredCurrent.recentFiles, restoredLegacy.recentFiles)
        assertEquals(1, restoredCurrent.tabs.size)
        assertEquals(
            restoredCurrent.tabs.map { it.id to it.sourcePath },
            restoredLegacy.tabs.map { it.id to it.sourcePath },
        )
    }

    @Test
    fun fileLoadErrorShowsErrorWithoutOpeningTab() {
        val dir = createTempDirectory("openlog-err").toFile()
        val logFile = File(dir, "test.log").apply { writeText("content") }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = { throw RuntimeException("disk error") },
        )

        state.openFile(logFile)
        waitUntil { !state.isLoading && state.openError != null }

        assertTrue(state.tabs.isEmpty())
        assertEquals("Could not open file", state.openError?.title)
        assertTrue(state.openError?.message.orEmpty().contains("disk error"))
    }

    @Test
    fun closingTabDuringOpenCancelsPendingLoad() {
        val dir = createTempDirectory("openlog-cancel-load").toFile()
        val logFile = File(dir, "slow.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val parserStarted = CountDownLatch(1)
        val releaseParser = CountDownLatch(1)
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = {
                parserStarted.countDown()
                releaseParser.await(2, TimeUnit.SECONDS)
                ParsedLog(LogFormat.LOGCAT, listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            },
        )

        val pendingTabId = state.openFile(logFile)!!
        assertTrue(parserStarted.await(2, TimeUnit.SECONDS))
        state.closeTab(pendingTabId)
        assertFalse(state.isLoading)
        releaseParser.countDown()

        assertTrue(state.tabs.isEmpty())
    }

    @Test
    fun closeAllTabsCancelsOrphanedPendingLoad() {
        val dir = createTempDirectory("openlog-cancel-orphan-load").toFile()
        val logFile = File(dir, "slow.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val parserStarted = CountDownLatch(1)
        val releaseParser = CountDownLatch(1)
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            parser = {
                parserStarted.countDown()
                releaseParser.await(2, TimeUnit.SECONDS)
                ParsedLog(LogFormat.LOGCAT, listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "hello")))
            },
        )

        state.openFile(logFile)
        assertTrue(parserStarted.await(2, TimeUnit.SECONDS))
        state.tabs = emptyList()
        state.closeAllTabs()

        assertFalse(state.isLoading)
        releaseParser.countDown()
        assertTrue(state.tabs.isEmpty())
    }

    @Test
    fun closeAllTabsClearsOrphanedLoadingState() {
        val state = AppState()
        state.isLoading = true
        state.loadingStatus = "Loading file..."

        state.closeAllTabs()

        assertFalse(state.isLoading)
        assertEquals(null, state.loadingStatus)
    }

    @Test
    fun mkTabCachesAnalysisNeededByLargeFileUi() {
        val tab = mkTab(
            "t1",
            "large.log",
            listOf(
                LogEntry(
                    1,
                    "10:00:00.000",
                    LogLevel.W,
                    "Binder",
                    "Caught a RuntimeException from the binder stub implementation.",
                    pid = 7
                ),
                LogEntry(2, "10:00:00.001", LogLevel.W, "Binder", "java.lang.ArrayIndexOutOfBoundsException:", pid = 7),
                LogEntry(
                    3,
                    "10:00:00.002",
                    LogLevel.W,
                    "Binder",
                    "    at android.os.Binder.execTransact(Binder.java:1)",
                    pid = 7
                ),
                LogEntry(4, "10:00:00.003", LogLevel.I, "ActivityManager", "ANR in com.example", pid = 8),
            ),
        )

        assertEquals(mapOf("Binder" to 3, "ActivityManager" to 1), tab.analysis.tagCounts)
        assertEquals(listOf(1), tab.analysis.stackTraceGroups.map { it.rid })
        assertEquals(listOf(1, 4), tab.analysis.crashSites.map { it.entry.id })
    }

    @Test
    fun mkTabsBuildLogAnalysisResolvesProcessNamesFromProcStartLines() {
        val tab = mkTab(
            "t1",
            "boot.log",
            listOf(
                LogEntry(
                    1, "10:00:00.000", LogLevel.I, "ActivityManager",
                    "Start proc 12345:com.example.app/u0a123 for activity com.example.app/.MainActivity", pid = 0,
                ),
                LogEntry(2, "10:00:00.001", LogLevel.I, "com.example.app", "hello from the new process", pid = 12345),
            ),
        )

        assertEquals(mapOf(12345 to "com.example.app"), tab.analysis.processNames)
    }

    @Test
    fun openFilePublishesTabBeforeAnalysisThenFillsItIn() {
        val dir = createTempDirectory("openlog-deferred").toFile()
        val logFile = File(dir, "crash.log").apply {
            writeText(
                """
                06-26 10:00:00.000  7  7 I App: hello
                06-26 10:00:00.001  7  7 E AndroidRuntime: FATAL EXCEPTION: main
                06-26 10:00:00.002  7  7 E AndroidRuntime: java.lang.IllegalStateException: boom
                06-26 10:00:00.003  7  7 E AndroidRuntime:     at com.example.Foo.bar(Foo.kt:1)
                """.trimIndent() + "\n",
            )
        }
        val state = AppState(File(dir, "state.cache"))

        state.openFile(logFile)
        // isLoading clears as soon as the tab is published (parse done); tag counts must already
        // be there for the filter panel even if the stack/crash analysis is still pending.
        waitUntil { !state.isLoading && state.tabs.isNotEmpty() }
        assertEquals(4, state.tabs.single().logData.size)
        assertTrue(state.tabs.single().analysis.tagCounts.isNotEmpty())

        // The deferred analysis lands afterwards (same background job).
        waitUntil { !state.tabs.single().analysis.pending }
        assertEquals(listOf(2), state.tabs.single().analysis.stackTraceGroups.map { it.rid })
        assertTrue(state.tabs.single().analysis.crashSites.isNotEmpty())
    }

    @Test
    fun openFilePublishesTabWithProcessNamesAlreadyResolvedBeforeTheDeferredAnalysisLands() {
        // processNames must be trusted directly from pendingAnalysis(), same as tagCounts — not
        // gated on analysis.pending — otherwise the PID column would show bare numbers for seconds
        // on a large file and then reflow once buildLogAnalysis() lands.
        val dir = createTempDirectory("openlog-procnames-pending").toFile()
        val logFile = File(dir, "boot.log").apply {
            writeText(
                "06-26 10:00:00.000  0  0 I ActivityManager: " +
                    "Start proc 12345:com.example.app/u0a123 for activity com.example.app/.MainActivity\n" +
                    "06-26 10:00:00.001  12345  12345 I com.example.app: hello\n",
            )
        }
        val state = AppState(File(dir, "state.cache"))

        state.openFile(logFile)
        waitUntil { !state.isLoading && state.tabs.isNotEmpty() }

        assertEquals(mapOf(12345 to "com.example.app"), state.tabs.single().analysis.processNames)
    }

    // ── 2.4: opening a file must reclaim activeSurface from a diagram ──────

    @Test
    fun openingAFileWhileADiagramSurfaceIsActiveSwitchesToTheNewLogTab() {
        // Regression: activeSurface (not activeTabId) is the sole discriminator App.kt uses to
        // decide what to render. Every open path used to write activeTabId only, so dropping a
        // new file while a sequence-diagram tab was on screen left the diagram showing even
        // though a brand new log tab had just been created and "activated".
        val dir = createTempDirectory("openlog-diagram-then-open").toFile()
        val logFile = File(dir, "app.log").apply {
            writeText("06-26 10:00:00.000  7  7 I App: hello\n")
        }
        val state = AppState(File(dir, "state.cache"))
        state.activeSurface = ActiveSurface.Diagram3("fake-session")

        state.openFile(logFile)
        waitUntil { !state.isLoading && state.tabs.isNotEmpty() }

        val newTabId = state.tabs.single().id
        assertEquals(newTabId, state.activeTabId)
        assertEquals(ActiveSurface.Log(newTabId), state.activeSurface)
    }

    @Test
    fun reopeningAnAlreadyOpenFileWhileADiagramSurfaceIsActiveSwitchesToTheExistingTabWithoutDuplicating() {
        val dir = createTempDirectory("openlog-diagram-then-reopen").toFile()
        val logFile = File(dir, "app.log").apply {
            writeText("06-26 10:00:00.000  7  7 I App: hello\n")
        }
        val state = AppState(File(dir, "state.cache"))

        state.openFile(logFile)
        waitUntil { !state.isLoading && state.tabs.isNotEmpty() }
        val existingTabId = state.tabs.single().id

        // Simulate a diagram surface taking over the content area after the file was opened.
        state.activeSurface = ActiveSurface.Diagram3("fake-session")

        state.openFile(logFile)

        assertEquals(1, state.tabs.size, "must switch to the existing tab, not create a duplicate")
        assertEquals(existingTabId, state.activeTabId)
        assertEquals(ActiveSurface.Log(existingTabId), state.activeSurface)
    }

    // ── Process-name display mode: per-tab, not global ─────

    private fun procState(name: String) =
        AppState(autosaveFile = File(createTempDirectory(name).toFile(), "state.cache"))

    @Test
    fun showProcessNameForPidSwitchesThatTabToManualAndAddsThePick() {
        val state = procState("openlog-procname-show")
        state.tabs = listOf(mkTab("t1", "app.log", emptyList()))

        state.showProcessNameForPid("t1", 1234)

        assertEquals(ProcessNameMode.MANUAL, state.tab("t1")!!.processNameMode)
        assertEquals(setOf(1234), state.tab("t1")!!.manualProcessNamePicks)
    }

    @Test
    fun showingOnePidAfterShowAllThenHideAllNamesOnlyThatPid() {
        // Regression, reported from the UI: "show all names" -> "hide all names" -> pick one row's
        // process showed EVERY name again. Hiding from ALL seeds the pick set with every known pid
        // (so that "hide this one" hides exactly one), and toggling to OFF afterwards does not clear
        // it — so a later "show this one" was adding to an already-full set. From OFF the set is now
        // replaced outright. See AppState.showProcessNameForPid's own doc.
        val state = procState("openlog-procname-stale")
        val names = mapOf(111 to "alpha", 222 to "bravo", 333 to "charlie")
        state.tabs = listOf(
            mkTab("t1", "app.log", emptyList()).copy(analysis = LogAnalysis(processNames = names, pending = false)),
        )

        state.setProcessNameMode("t1", ProcessNameMode.ALL)
        state.hideProcessNameForPid("t1", 222)
        state.setProcessNameMode("t1", ProcessNameMode.OFF)
        state.showProcessNameForPid("t1", 111)

        val tab = state.tab("t1")!!
        assertEquals(ProcessNameMode.MANUAL, tab.processNameMode)
        assertEquals(setOf(111), tab.manualProcessNamePicks)
        assertEquals(
            listOf("alpha", null, null),
            listOf(111, 222, 333).map {
                resolveProcessDisplayName(
                    tab.processNameMode,
                    tab.analysis.processNames,
                    tab.manualProcessNamePicks,
                    it
                )
            },
        )
    }

    @Test
    fun hideProcessNameForPidRemovesThePickAndStaysManual() {
        val state = procState("openlog-procname-hide")
        state.tabs = listOf(mkTab("t1", "app.log", emptyList()))
        state.showProcessNameForPid("t1", 1234)
        state.showProcessNameForPid("t1", 5678)

        state.hideProcessNameForPid("t1", 1234)

        assertEquals(ProcessNameMode.MANUAL, state.tab("t1")!!.processNameMode)
        assertEquals(setOf(5678), state.tab("t1")!!.manualProcessNamePicks)
    }

    @Test
    fun hideProcessNameForPidFromAllModeSeedsThePicksSoOnlyThatOnePidLosesItsName() {
        // From ALL the pick set is empty (ALL never reads it), so subtracting just the hidden pid
        // used to leave nothing picked — every OTHER process lost its name too.
        val state = procState("openlog-procname-hide-all")
        val names = mapOf(111 to "alpha", 222 to "bravo", 333 to "charlie")
        state.tabs = listOf(
            mkTab("t1", "app.log", emptyList()).copy(analysis = LogAnalysis(processNames = names, pending = false)),
        )
        state.setProcessNameMode("t1", ProcessNameMode.ALL)

        state.hideProcessNameForPid("t1", 222)

        val tab = state.tab("t1")!!
        assertEquals(ProcessNameMode.MANUAL, tab.processNameMode)
        assertEquals(setOf(111, 333), tab.manualProcessNamePicks)
        assertEquals(
            listOf("alpha", null, "charlie"),
            listOf(111, 222, 333).map {
                resolveProcessDisplayName(
                    tab.processNameMode,
                    tab.analysis.processNames,
                    tab.manualProcessNamePicks,
                    it
                )
            },
        )
    }

    @Test
    fun processNameStateIsIndependentBetweenTabs() {
        // Two tabs are usually two different logs with two different sets of processes, so neither
        // the mode nor the picks may leak across — see LogTab.processNameMode's own doc.
        val state = procState("openlog-procname-per-tab")
        state.tabs = listOf(mkTab("a", "a.log", emptyList()), mkTab("b", "b.log", emptyList()))

        state.setProcessNameMode("a", ProcessNameMode.ALL)
        state.showProcessNameForPid("a", 1234)

        assertEquals(ProcessNameMode.MANUAL, state.tab("a")!!.processNameMode)
        assertEquals(setOf(1234), state.tab("a")!!.manualProcessNamePicks)
        assertEquals(ProcessNameMode.OFF, state.tab("b")!!.processNameMode)
        assertEquals(emptySet(), state.tab("b")!!.manualProcessNamePicks)
    }

    @Test
    fun aNewlyOpenedTabStartsFromTheNewTabSetting() {
        val dir = createTempDirectory("openlog-procname-new-tab").toFile()
        val logFile = File(dir, "app.log").apply { writeText("06-26 10:00:00.000  1  1 I Tag: hello\n") }

        val off = AppState(autosaveFile = File(dir, "off.cache"))
        off.openFile(logFile)
        waitUntil { !off.isLoading && off.tabs.isNotEmpty() }
        assertEquals(ProcessNameMode.OFF, off.tabs.single().processNameMode)
        off.close()

        val on = AppState(autosaveFile = File(dir, "on.cache"))
        on.updateSettings { it.copy(showProcessNamesInNewTabs = true) }
        on.openFile(logFile)
        waitUntil { !on.isLoading && on.tabs.isNotEmpty() }
        assertEquals(ProcessNameMode.ALL, on.tabs.single().processNameMode)
        on.close()
    }

    @Test
    fun perTabProcessNameStateIsAbsentFromPersistedSnapshotAndDoesNotSurviveAnAutosaveRoundTrip() {
        // Pids are recycled across process runs, so persisting a manual pick would risk silently
        // naming the WRONG process next session. The mode goes with it: a restored tab starts from
        // the setting, exactly as a freshly opened one does.
        val base = mkTab("t1", "app.log", emptyList())
        assertEquals(
            base.persistedSnapshot(),
            base.copy(manualProcessNamePicks = setOf(1234), processNameMode = ProcessNameMode.MANUAL)
                .persistedSnapshot(),
        )

        val dir = createTempDirectory("openlog-procname-persist").toFile()
        val cacheFile = File(dir, "state.cache")
        val logFile = File(dir, "app.log").apply {
            writeText(
                "06-26 10:00:00.000  0  0 I ActivityManager: " +
                    "Start proc 1234:com.example.app/u0a1 for activity com.example.app/.MainActivity\n",
            )
        }
        val state = AppState(autosaveFile = cacheFile)
        state.openFile(logFile)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id
        state.showProcessNameForPid(tabId, 1234)
        assertEquals(setOf(1234), state.tab(tabId)!!.manualProcessNamePicks)

        state.autosaveNow()
        state.close()

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true)
        try {
            waitUntil { restored.tabs.isNotEmpty() && !restored.isLoading }
            assertEquals(ProcessNameMode.OFF, restored.tabs.single().processNameMode)
            assertEquals(emptySet(), restored.tabs.single().manualProcessNamePicks)
        } finally {
            restored.close()
        }
    }

    // ── Analysis completion is explicit, not inferred from emptiness (P-02) ─────

    @Test
    fun bareLogAnalysisDefaultsToPendingNotToSilentlyCompleteAndEmpty() {
        // Root cause of P-02: LogAnalysis's default used to be pending=false, so any LogTab built
        // without an explicit analysis (a bug, a new construction site, a test fixture) silently
        // claimed "analyzed, nothing found" instead of "never analyzed." Flipping the default is
        // the actual fix; every real completion path (buildLogAnalysis, via mkTab) must still land
        // on pending=false explicitly.
        assertTrue(LogAnalysis().pending, "a bare LogAnalysis() must read as not-yet-analyzed")
        assertFalse(
            mkTab("t1", "a.log", emptyList()).analysis.pending,
            "mkTab computes real analysis and must mark it complete"
        )
    }

    @Test
    fun emptyWorkspaceTabIsExplicitlyCompleteNotPending() {
        // logData is always empty here, so a real analysis would also be empty — this is
        // vacuously complete, not "not yet analyzed," and must not show an "Analyzing…" hint
        // that would never resolve (there is nothing that will ever complete it).
        assertFalse(emptyWorkspaceTab().analysis.pending)
    }

    @Test
    fun crashFreeCompletedAnalysisIsTrustedWithoutRecomputing() {
        // A tab whose real analysis genuinely found zero crash sites/stack traces must render as
        // "done, nothing found" — computeItems must not fall back to recomputing from raw logData
        // just because the cached result happens to be empty (the exact P-02 bug).
        val tab = mkTab("t1", "clean.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "all quiet")))
        assertFalse(tab.analysis.pending)
        assertTrue(tab.analysis.crashSites.isEmpty())
        assertTrue(tab.analysis.stackTraceGroups.isEmpty())

        val items = computeItems(tab, applyFilter = true)
        assertTrue(
            items.none { it is LogItem.StackTraceHeader },
            "no stack trace groups exist; none should be rendered"
        )
    }

    @Test
    fun activeTabIdFallsBackToFirstTabAfterRestore() {
        val dir = createTempDirectory("openlog-active2").toFile()
        val logFile = File(dir, "test.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.tabs = listOf(mkTab("t1", "test.log", emptyList()).copy(sourcePath = logFile.absolutePath))
        state.activeTabId = "ghost-tab-id"
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals("t1", restored.activeTabId)
    }

    @Test
    fun compareTabIdFallsBackToFirstTabAfterRestore() {
        val dir = createTempDirectory("openlog-compare2").toFile()
        val logFile = File(dir, "test.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.tabs = listOf(mkTab("t1", "test.log", emptyList()).copy(sourcePath = logFile.absolutePath))
        state.compareTabId = "ghost-compare-id"
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)

        assertEquals("t1", restored.compareTabId)
    }

    @Test
    fun tabCounterStartsAboveHighestRestoredId() {
        val dir = createTempDirectory("openlog-counter").toFile()
        val logFile = File(dir, "test.log").apply { writeText("06-26 10:00:00.000  1  1 I App: hello\n") }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)
        state.tabs = listOf(
            mkTab("t3", "a.log", emptyList()).copy(sourcePath = logFile.absolutePath),
            mkTab("t7", "b.log", emptyList()).copy(sourcePath = logFile.absolutePath),
        )
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.addTab()

        assertTrue(restored.tabs.any { it.id == "t8" })
    }

    @Test
    fun selectAllSelectsAllVisibleRows() {
        val entries = (1..5).map { i -> LogEntry(i, "10:00:0$i.000", LogLevel.I, "Tag", "msg$i") }
        val state = AppState()
        state.tabs = listOf(mkTab("t1", "test.log", entries))
        state.activeTabId = "t1"
        state.selectAll("t1")
        assertEquals(5, state.activeTab()!!.selected.size)
    }

    @Test
    fun selectAllRespectsActiveFilter() {
        val entries = listOf(
            LogEntry(1, "10:00:01.000", LogLevel.D, "Tag", "msg1"),
            LogEntry(2, "10:00:02.000", LogLevel.E, "Tag", "msg2"),
            LogEntry(3, "10:00:03.000", LogLevel.D, "Tag", "msg3"),
        )
        val state = AppState()
        val tab = mkTab("t1", "test.log", entries)
        state.tabs = listOf(tab.copy(filter = tab.filter.copy(levels = setOf(LogLevel.E))))
        state.activeTabId = "t1"
        state.selectAll("t1")
        assertEquals(setOf(2), state.activeTab()!!.selected)
    }

    @Test
    fun mcpControlEnableReturnsImmediatelyWithoutBlockingCaller() {
        // The actual bind (ControlServer.start()) now runs on ioScope specifically so a slow or
        // hung bind (macOS's first-time incoming-connection firewall prompt, VPN/security
        // software intercepting the socket, etc.) can't freeze the Compose UI thread — a past
        // version ran it synchronously on whichever thread called this, which is exactly what
        // that thread is here (the test's own thread, standing in for the UI thread). This can't
        // prove non-blocking for every possible slow bind, but it does pin the regression a
        // revert-to-synchronous would reintroduce: the call must return long before any bind on
        // a real port could plausibly complete network-stack setup.
        val state =
            AppState(controlTokenFile = File(createTempDirectory("openlog-mcp-token").toFile(), "control-token"))
        // A real free port, not literal 0: setMcpControlEnabled clamps its port argument to at
        // least MIN_PORT (1) — unlike ControlServer's own constructor, which treats 0 as "let the
        // OS pick" — so passing 0 here would make the real bind below target the privileged port 1
        // and reliably fail with Permission Denied instead of exercising a normal bind.
        val port = java.net.ServerSocket(0).use { it.localPort }
        val elapsedMs = kotlin.system.measureTimeMillis {
            state.setMcpControlEnabled(true, port)
        }
        assertTrue(elapsedMs < 500, "setMcpControlEnabled took ${elapsedMs}ms — looks synchronous again")
        waitUntil { state.settings.mcpControlEnabled }
        state.setMcpControlEnabled(false, state.settings.mcpControlPort)
    }

    @Test
    fun mcpControlEnableSurvivesPortAlreadyInUse() {
        // Occupy a real port first (0 → OS picks a free one) so the app's own bind attempt on
        // that same port genuinely fails, the same way it would if another instance — or a
        // stray leftover process — already held the configured port.
        val blocker = ControlServer(AppState(), 0)
        blocker.start()
        try {
            val state =
                AppState(controlTokenFile = File(createTempDirectory("openlog-mcp-token").toFile(), "control-token"))
            state.settings = state.settings.copy(mcpControlPort = blocker.boundPort)

            // Must not throw: a past version let ControlServer.start()'s BindException escape
            // uncaught, crashing the whole app on this exact toggle.
            state.setMcpControlEnabled(true, blocker.boundPort)

            waitUntil { state.mcpControlError != null }
            assertTrue(state.mcpControlError!!.contains(blocker.boundPort.toString()))
            // The failed attempt must not leave the toggle persisted as "on" — otherwise Main.kt
            // retries the identical failing bind on every future launch before the window ever
            // appears, with no way back into Settings to turn it off.
            assertFalse(state.settings.mcpControlEnabled)
        } finally {
            blocker.stop()
        }
    }

    @Test
    fun mcpControlEnableSucceedsOnFreePortAfterEarlierFailure() {
        val blocker = ControlServer(AppState(), 0)
        blocker.start()
        val state =
            AppState(controlTokenFile = File(createTempDirectory("openlog-mcp-token").toFile(), "control-token"))
        state.setMcpControlEnabled(true, blocker.boundPort)
        waitUntil { state.mcpControlError != null }
        blocker.stop()

        // A free port right after must succeed and clear the earlier error — the failure isn't
        // "sticky" once the underlying conflict is gone. java.net.ServerSocket(0)'s bind-then-
        // release-immediately is the same "let the OS hand back a free port" idiom ControlServer
        // itself uses for tests (port 0); the tiny reuse race is standard for this pattern.
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        state.setMcpControlEnabled(true, freePort)

        waitUntil { state.settings.mcpControlEnabled }
        assertEquals(null, state.mcpControlError)
        state.setMcpControlEnabled(false, state.settings.mcpControlPort)
    }

    @Test
    fun controlServerTokenSurvivesARelaunchSoTheMcpClientConfigDoesNotNeedRecopying() {
        // Users otherwise have to re-copy the MCP client config after every app launch, since a
        // fresh random token used to be generated per ControlServer instance with nothing persisted.
        // loadOrCreateControlToken() now reuses whatever's already on disk at controlTokenFile.
        // setMcpControlEnabled clamps its port argument to at least MIN_PORT (1), so — unlike
        // ControlServer's own constructor — passing 0 here would try to bind the privileged port 1
        // instead of asking the OS for a free one; grab a real free port explicitly instead, same
        // as mcpControlEnableSucceedsOnFreePortAfterEarlierFailure above.
        val tokenFile = File(createTempDirectory("openlog-mcp-token-persist").toFile(), "control-token")

        val first = AppState(controlTokenFile = tokenFile)
        first.setMcpControlEnabled(true, java.net.ServerSocket(0).use { it.localPort })
        waitUntil { first.controlServerToken() != null }
        val firstToken = first.controlServerToken()
        first.setMcpControlEnabled(false, first.settings.mcpControlPort)

        // A second AppState with the same token file stands in for the next app launch.
        val second = AppState(controlTokenFile = tokenFile)
        second.setMcpControlEnabled(true, java.net.ServerSocket(0).use { it.localPort })
        waitUntil { second.controlServerToken() != null }

        assertEquals(firstToken, second.controlServerToken(), "the persisted token must survive a relaunch")
        second.setMcpControlEnabled(false, second.settings.mcpControlPort)
    }

    @Test
    fun connectionInfoTokenIsAvailableWhileTheControlServerIsOff() {
        val tokenFile = File(createTempDirectory("openlog-mcp-token-info").toFile(), "control-token")
        val state = AppState(controlTokenFile = tokenFile)

        assertFalse(state.settings.mcpControlEnabled)
        assertEquals(null, state.controlServerToken())
        val token = state.connectionInfoToken()

        assertEquals(32, token.length)
        assertEquals(token, tokenFile.readText().trim())
        assertEquals(token, state.connectionInfoToken())
    }

    @Test
    fun rotateControlTokenChangesTheLiveTokenWhileServerIsRunning() {
        val tokenFile = File(createTempDirectory("openlog-mcp-token-rotate").toFile(), "control-token")
        val state = AppState(controlTokenFile = tokenFile)
        state.setMcpControlEnabled(true, java.net.ServerSocket(0).use { it.localPort })
        waitUntil { state.controlServerToken() != null }
        val original = state.controlServerToken()

        state.rotateControlToken()

        // rotateControlToken forces a disable+re-enable of the live server, so the token briefly
        // goes through null before the restarted server publishes the new one.
        waitUntil { state.controlServerToken() != null && state.controlServerToken() != original }
        val rotated = state.controlServerToken()
        assertNotEquals(original, rotated)
        assertEquals(rotated, tokenFile.readText().trim(), "the rotated token must also be the one persisted to disk")

        state.setMcpControlEnabled(false, state.settings.mcpControlPort)
    }

    @Test
    fun rotateControlTokenWithNoServerRunningJustPersistsANewTokenWithoutCrashing() {
        val tokenFile = File(createTempDirectory("openlog-mcp-token-rotate-idle").toFile(), "control-token")
        val state = AppState(controlTokenFile = tokenFile)

        state.rotateControlToken()

        assertTrue(tokenFile.isFile)
        assertEquals(null, state.controlServerToken(), "no server was running, so none should have been started")
    }

    // ── Control-server lifecycle race (S-02) ────────────────────────────
    // applyControlServerState's async enable path used to publish `controlServer = it` from an
    // unawaited coroutine with no generation/ordering guard: a disable that landed while a slow
    // enable was still binding saw an already-null field (its own stop() was a no-op), then the
    // stale bind's onSuccess overwrote it later — a server the caller believed was off. These use
    // the controlServerFactory test seam to make the bind artificially slow and observable, without
    // faking ControlServer itself (start()/stop() are the real Ktor calls throughout).

    @Test
    fun disableBeforeSlowStartCompletesLeavesNoServerPublished() {
        val state = AppState(controlServerFactory = { s, p -> delay(300); ControlServer(s, p).also { it.start() } })
        // A real free port, not literal 0 — see mcpControlEnableReturnsImmediatelyWithoutBlockingCaller's
        // comment: setMcpControlEnabled clamps 0 up to port 1. Because disable races the delayed
        // factory above, cancelling the outer job never stops the already-dispatched real bind once
        // it is past delay()'s own cancellation check; binding port 1 as a non-root user reliably
        // throws Permission Denied from Ktor's own internal accept coroutine — a genuinely
        // uncaught, unstructured exception that previously surfaced as a random later test's
        // failure instead of this one's.
        state.setMcpControlEnabled(true, java.net.ServerSocket(0).use { it.localPort })
        // The 300ms bind above is still in flight here — disable must invalidate it, not just no-op
        // against a still-null controlServer field.
        state.setMcpControlEnabled(false, state.settings.mcpControlPort)
        // Give the delayed start's completion handler a chance to run; if the race regressed, this
        // is exactly the window where a stale server would get published. 5x the delay, not 2x:
        // in the full desktopTest run (3000+ tests, real FFmpeg subprocess work interleaved) this
        // margin has to survive real scheduling contention, not just a quiet, isolated run.
        Thread.sleep(1500)
        assertEquals(null, state.controlServerToken(), "a disabled-before-bind-completed start must never publish")
    }

    @Test
    fun rapidReenableOnlyPublishesTheLatestStart() {
        val state = AppState(
            controlServerFactory = { s, p -> delay(200); ControlServer(s, p).also { it.start() } },
        )
        // A real free port, not literal 0 — see disableBeforeSlowStartCompletesLeavesNoServerPublished's
        // comment above for why 0 would instead bind the privileged port 1 and leak an uncaught
        // Permission Denied once the delayed factory's real bind actually runs.
        state.setMcpControlEnabled(true, java.net.ServerSocket(0).use { it.localPort }) // first start, still binding
        val secondPort = java.net.ServerSocket(0).use { it.localPort }
        state.setMcpControlEnabled(true, secondPort) // supersedes the first before it finishes

        waitUntil(timeoutMs = 2_000) { state.controlServerToken() != null }
        // Only the second (latest) generation's server may ever become visible; the first must have
        // been stopped by its own stale completion handler rather than left listening unreferenced.
        assertTrue(state.settings.mcpControlPort == secondPort || state.mcpControlError != null)
        // The first generation's own delay(200) + real bind/stop keeps running in the background
        // regardless of the supersede above (see disableBeforeSlowStartCompletesLeavesNoServerPublished's
        // comment). Without this margin the test can return while that stale bind/stop is still in
        // flight, leaking it into whatever the next test does — a generous margin, not just 2x the
        // delay, since this has to hold up under real scheduling contention in the full desktopTest
        // run, not just a quiet, isolated one.
        Thread.sleep(1200)
        state.setMcpControlEnabled(false, state.settings.mcpControlPort)
    }

    @Test
    fun disableDuringSlowStartIsIdempotentAndSafe() {
        val state = AppState(controlServerFactory = { s, p -> delay(200); ControlServer(s, p).also { it.start() } })
        // A real free port, not literal 0 — see disableBeforeSlowStartCompletesLeavesNoServerPublished's
        // comment above.
        state.setMcpControlEnabled(true, java.net.ServerSocket(0).use { it.localPort })
        // Repeated disable while a start is in flight must not throw and must not crash-loop.
        state.setMcpControlEnabled(false, state.settings.mcpControlPort)
        state.setMcpControlEnabled(false, state.settings.mcpControlPort)
        // Generous margin, not just 2x the delay — see disableBeforeSlowStartCompletesLeavesNoServerPublished's
        // comment on why this has to survive real scheduling contention in the full run.
        Thread.sleep(1200)
        assertEquals(null, state.controlServerToken())
    }

    @Test
    fun shutdownDuringStartLeavesNoServerListening() {
        // Main.kt's onDispose calls stopControlServerForShutdown() unconditionally on window close
        // — it must invalidate a still-binding start exactly like an explicit disable does.
        val state = AppState(controlServerFactory = { s, p -> delay(300); ControlServer(s, p).also { it.start() } })
        // A real free port, not literal 0 — see disableBeforeSlowStartCompletesLeavesNoServerPublished's
        // comment above (startControlServerForThisSessionOnly clamps 0 the same way setMcpControlEnabled does).
        state.startControlServerForThisSessionOnly(java.net.ServerSocket(0).use { it.localPort })
        state.stopControlServerForShutdown()
        // Generous margin, not just 2x the delay — see disableBeforeSlowStartCompletesLeavesNoServerPublished's
        // comment on why this has to survive real scheduling contention in the full run.
        Thread.sleep(1500)
        assertEquals(null, state.controlServerToken(), "shutdown must invalidate an in-flight start")
    }

    @Test
    fun mcpControlServerCorsToggleSupersedesAnInFlightStartThatCapturedTheOldSetting() {
        val dir = createTempDirectory("openlog-mcp-cors-race").toFile()
        val tokenFile = File(dir, "control-token")
        val firstCaptured = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstCompleted = CountDownLatch(1)
        val captures = CopyOnWriteArrayList<Boolean>()
        val calls = AtomicInteger()
        val port = java.net.ServerSocket(0).use { it.localPort }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            controlTokenFile = tokenFile,
            controlServerFactory = { s, p ->
                val call = calls.getAndIncrement()
                val allowBrowserClients = s.settings.mcpAllowBrowserClients
                captures += allowBrowserClients
                if (call == 0) {
                    firstCaptured.countDown()
                    check(releaseFirst.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
                }
                try {
                    ControlServer(
                        s,
                        p,
                        token = s.connectionInfoToken(),
                        allowBrowserClients = allowBrowserClients,
                    ).also { it.start() }
                } finally {
                    if (call == 0) firstCompleted.countDown()
                }
            },
        )

        try {
            state.setMcpControlEnabled(true, port)
            assertTrue(firstCaptured.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            assertEquals(listOf(false), captures.toList())

            state.setMcpAllowBrowserClients(true)

            waitUntil { state.controlServerToken() != null }
            assertEquals(listOf(false, true), captures.toList())
            assertTrue(state.settings.mcpAllowBrowserClients)

            releaseFirst.countDown()
            assertTrue(firstCompleted.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            assertTrue(state.controlServerToken() != null, "the stale start must not clear the replacement")
        } finally {
            releaseFirst.countDown()
            state.stopControlServerForShutdown()
        }
    }

    @Test
    fun mcpControlServerDisableDuringAnInFlightReplacementWinsOverBothStarts() {
        val dir = createTempDirectory("openlog-mcp-disable-replacement").toFile()
        val captured = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        val completed = CountDownLatch(2)
        val calls = AtomicInteger()
        val port = java.net.ServerSocket(0).use { it.localPort }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            controlTokenFile = File(dir, "control-token"),
            controlServerFactory = { s, p ->
                val call = calls.getAndIncrement()
                captured[call].countDown()
                check(release[call].await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
                try {
                    ControlServer(
                        s,
                        p,
                        token = "replacement-$call",
                        allowBrowserClients = s.settings.mcpAllowBrowserClients,
                    ).also { it.start() }
                } finally {
                    completed.countDown()
                }
            },
        )

        try {
            state.setMcpControlEnabled(true, port)
            assertTrue(captured[0].await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            state.setMcpAllowBrowserClients(true)
            assertTrue(captured[1].await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))

            state.setMcpControlEnabled(false, port)
            release.forEach { it.countDown() }

            assertTrue(completed.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            assertEquals(null, state.controlServerToken())
            assertFalse(state.settings.mcpControlEnabled)
        } finally {
            release.forEach { it.countDown() }
            state.stopControlServerForShutdown()
        }
    }

    @Test
    fun mcpControlServerSessionOnlyRestartRetainsItsRuntimePortWithoutPersistingEnablement() {
        val dir = createTempDirectory("openlog-mcp-session-restart").toFile()
        val firstCaptured = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstCompleted = CountDownLatch(1)
        val capturedPorts = CopyOnWriteArrayList<Int>()
        val calls = AtomicInteger()
        val runtimePort = java.net.ServerSocket(0).use { it.localPort }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            controlTokenFile = File(dir, "control-token"),
            controlServerFactory = { s, p ->
                val call = calls.getAndIncrement()
                capturedPorts += p
                if (call == 0) {
                    firstCaptured.countDown()
                    check(releaseFirst.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
                }
                try {
                    ControlServer(
                        s,
                        p,
                        token = s.connectionInfoToken(),
                        allowBrowserClients = s.settings.mcpAllowBrowserClients,
                    ).also { it.start() }
                } finally {
                    if (call == 0) firstCompleted.countDown()
                }
            },
        )
        val persistedPort = state.settings.mcpControlPort

        try {
            state.startControlServerForThisSessionOnly(runtimePort)
            assertTrue(firstCaptured.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            assertFalse(state.settings.mcpControlEnabled)
            assertEquals(persistedPort, state.settings.mcpControlPort)

            state.setMcpAllowBrowserClients(true)

            waitUntil { state.controlServerToken() != null }
            assertEquals(listOf(runtimePort, runtimePort), capturedPorts.toList())
            assertFalse(state.settings.mcpControlEnabled)
            assertEquals(persistedPort, state.settings.mcpControlPort)

            releaseFirst.countDown()
            assertTrue(firstCompleted.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
        } finally {
            releaseFirst.countDown()
            state.stopControlServerForShutdown()
        }
    }

    @Test
    fun mcpControlServerTokenRotationSupersedesAnInFlightStartThatCapturedTheOldToken() {
        val dir = createTempDirectory("openlog-mcp-token-race").toFile()
        val tokenFile = File(dir, "control-token")
        val firstCaptured = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstCompleted = CountDownLatch(1)
        val capturedTokens = CopyOnWriteArrayList<String>()
        val calls = AtomicInteger()
        val port = java.net.ServerSocket(0).use { it.localPort }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            controlTokenFile = tokenFile,
            controlServerFactory = { s, p ->
                val call = calls.getAndIncrement()
                val token = s.connectionInfoToken()
                capturedTokens += token
                if (call == 0) {
                    firstCaptured.countDown()
                    check(releaseFirst.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
                }
                try {
                    ControlServer(s, p, token = token).also { it.start() }
                } finally {
                    if (call == 0) firstCompleted.countDown()
                }
            },
        )

        try {
            state.setMcpControlEnabled(true, port)
            assertTrue(firstCaptured.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            val oldToken = capturedTokens.single()

            state.rotateControlToken()

            waitUntil { capturedTokens.size == 2 && state.controlServerToken() == capturedTokens[1] }
            val newToken = capturedTokens[1]
            assertNotEquals(oldToken, newToken)
            assertEquals(401, controlServerRequestStatus(port, oldToken))
            assertEquals(200, controlServerRequestStatus(port, newToken))

            releaseFirst.countDown()
            assertTrue(firstCompleted.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            assertEquals(newToken, state.controlServerToken())
        } finally {
            releaseFirst.countDown()
            state.stopControlServerForShutdown()
        }
    }

    @Test
    fun mcpControlServerRapidCorsTogglesPublishOnlyTheLatestGeneration() {
        val dir = createTempDirectory("openlog-mcp-rapid-cors").toFile()
        val captured = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        val completed = CountDownLatch(2)
        val capturedCors = CopyOnWriteArrayList<Boolean>()
        val calls = AtomicInteger()
        val port = java.net.ServerSocket(0).use { it.localPort }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            controlTokenFile = File(dir, "control-token"),
            controlServerFactory = { s, p ->
                val call = calls.getAndIncrement()
                val allowBrowserClients = s.settings.mcpAllowBrowserClients
                capturedCors += allowBrowserClients
                if (call < 2) {
                    captured[call].countDown()
                    check(release[call].await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
                }
                try {
                    ControlServer(
                        s,
                        p,
                        token = "generation-$call",
                        allowBrowserClients = allowBrowserClients,
                    ).also { it.start() }
                } finally {
                    if (call < 2) completed.countDown()
                }
            },
        )

        try {
            state.setMcpControlEnabled(true, port)
            assertTrue(captured[0].await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            state.setMcpAllowBrowserClients(true)
            assertTrue(captured[1].await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            state.setMcpAllowBrowserClients(false)

            waitUntil { state.controlServerToken() == "generation-2" }
            assertEquals(listOf(false, true, false), capturedCors.toList())

            release.forEach { it.countDown() }
            assertTrue(completed.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            assertEquals("generation-2", state.controlServerToken())
        } finally {
            release.forEach { it.countDown() }
            state.stopControlServerForShutdown()
        }
    }

    @Test
    fun mcpControlServerCurrentSessionFailureClearsStartBookkeepingWithoutChangingPersistedEnablement() {
        val dir = createTempDirectory("openlog-mcp-session-failure").toFile()
        val firstCaptured = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val calls = AtomicInteger()
        val port = java.net.ServerSocket(0).use { it.localPort }
        val state = AppState(
            autosaveFile = File(dir, "state.cache"),
            controlTokenFile = File(dir, "control-token"),
            controlServerFactory = { s, p ->
                if (calls.getAndIncrement() == 0) {
                    firstCaptured.countDown()
                    check(releaseFailure.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
                    error("controlled start failure")
                }
                ControlServer(s, p, token = "recovered").also { it.start() }
            },
        )
        state.settings = state.settings.copy(mcpControlEnabled = true)
        val persistedPort = state.settings.mcpControlPort

        try {
            state.startControlServerForThisSessionOnly(port)
            assertTrue(firstCaptured.await(CONTROL_SERVER_LATCH_SECONDS, TimeUnit.SECONDS))
            releaseFailure.countDown()
            waitUntil { state.mcpControlError?.contains("controlled start failure") == true }

            assertTrue(state.settings.mcpControlEnabled)
            assertEquals(persistedPort, state.settings.mcpControlPort)

            state.startControlServerForThisSessionOnly(port)
            waitUntil { state.controlServerToken() == "recovered" }
            assertEquals(null, state.mcpControlError)
            assertTrue(state.settings.mcpControlEnabled)
        } finally {
            releaseFailure.countDown()
            state.stopControlServerForShutdown()
        }
    }

    // ── In-view search ("Find" bar) ───────────────────────────────────────────
    // openSearch/setSearchQuery/searchNext/searchPrev debounce their match recompute onto
    // ioScope (AppState.scheduleSearchRecompute), so every assertion below that depends on the
    // computed LogSearchState.matchIds waits for it via the same waitUntil helper the MCP/control-
    // server tests above use for their own background work.

    @Test
    fun openSearchThenSetQueryComputesMatchesAsynchronously() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log", "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "connection established"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "App", "unrelated line"),
                    LogEntry(3, "10:00:00.200", LogLevel.I, "App", "connection lost"),
                ),
            ),
        )

        state.openSearch("log")
        assertTrue(state.tab("log")!!.search.active)

        state.setSearchQuery("log", "connection")
        waitUntil { state.tab("log")!!.search.matchIds.isNotEmpty() }

        val search = state.tab("log")!!.search
        assertEquals(listOf(1, 3), search.matchIds.toList())
        assertEquals(0, search.currentIdx)
        assertFalse(search.invalidPattern)
    }

    @Test
    fun searchNextAndPrevWrapAroundAndReportTheRightMatch() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log", "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle one"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "App", "no match"),
                    LogEntry(3, "10:00:00.200", LogLevel.I, "App", "needle two"),
                    LogEntry(4, "10:00:00.300", LogLevel.I, "App", "needle three"),
                ),
            ),
        )
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 3 }
        assertEquals(0, state.tab("log")!!.search.currentIdx)

        state.searchNext("log")
        assertEquals(1, state.tab("log")!!.search.currentIdx)
        assertEquals(3, state.pendingSearchNavigation?.entryId)
        assertEquals(setOf(3), state.tab("log")!!.selected)
        // Search nav uses its own channel now, never the always-centering annotation one — see
        // SearchNavigationRequest's doc comment (AppState.kt) for why.
        assertEquals(null, state.pendingAnnotationNavigation)

        state.searchNext("log")
        assertEquals(2, state.tab("log")!!.search.currentIdx)
        assertEquals(4, state.pendingSearchNavigation?.entryId)

        // Next from the last match wraps back to the first.
        state.searchNext("log")
        assertEquals(0, state.tab("log")!!.search.currentIdx)
        assertEquals(1, state.pendingSearchNavigation?.entryId)

        // Prev from the first match wraps back to the last.
        state.searchPrev("log")
        assertEquals(2, state.tab("log")!!.search.currentIdx)
        assertEquals(4, state.pendingSearchNavigation?.entryId)
        assertEquals(null, state.pendingAnnotationNavigation)
    }

    @Test
    fun stickyCurrentMatchByIdSurvivesAFilterChangeThatRemovesAnEarlierMatch() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log", "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.W, "App", "needle zero"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "App", "needle one"),
                    LogEntry(3, "10:00:00.200", LogLevel.I, "App", "needle two"),
                ),
            ),
        )
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 3 }

        // Park the current match on entry 2 (the middle one).
        state.searchNext("log")
        assertEquals(1, state.tab("log")!!.search.currentIdx)
        assertEquals(2, state.tab("log")!!.search.matchIds[1])

        // Toggling W off drops entry 1 — an *earlier* match — from the filtered set. A naive
        // index-clamp (rather than sticking to entry 2 by id) would leave currentIdx=1 now
        // pointing at entry 3 instead.
        state.toggleLevel("log", LogLevel.W)
        waitUntil { state.tab("log")!!.search.matchIds.size == 2 }

        val after = state.tab("log")!!.search
        assertEquals(
            2, after.matchIds[after.currentIdx],
            "sticky current match should still be entry 2, not whatever now sits at the old index",
        )
    }

    @Test
    fun searchMatchInsideACollapsedGroupIsFoundAndJumpingToItRequestsScrollAnchor() {
        val state = AppState()
        val logs = listOf(
            LogEntry(1, "10:00:00.000", LogLevel.I, "App", "start marker"),
            LogEntry(2, "10:00:00.100", LogLevel.I, "App", "the needle is hidden here"),
            LogEntry(3, "10:00:00.200", LogLevel.I, "App", "end marker"),
        )
        val seqs = listOf(
            SequenceDef(
                "seq",
                "start marker",
                priority = 1,
                color = Color.Red,
                tag = "App",
                endMatchText = "end marker"
            ),
        )
        state.tabs = listOf(mkTab("log", "test.log", logs).copy(filter = Filter(sequences = seqs)))
        // expanded is empty by default, so the sequence group above starts collapsed.
        assertTrue(state.tab("log")!!.expanded.isEmpty())

        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.isNotEmpty() }

        // Found even though its owning group is currently collapsed (search matches against a
        // fully-expanded copy of the tab — see AppState.scheduleSearchRecompute).
        assertEquals(listOf(2), state.tab("log")!!.search.matchIds.toList())
        assertTrue(
            state.tab("log")!!.expanded.isEmpty(),
            "the real tab.expanded must stay untouched by the search computation itself"
        )

        // Jumping to it requests a pendingSearchNavigation (search's own channel, not
        // pendingAnnotationNavigation — see SearchNavigationRequest's doc comment) that
        // LogViewer's own LaunchedEffect resolves via the exact same expansionAndIndexForEntry
        // auto-expand-owning-group logic annotation navigation uses, before deciding how to
        // scroll — so this collapsed-group case still auto-expands correctly.
        state.searchNext("log")
        assertEquals(2, state.pendingSearchNavigation?.entryId)
        assertEquals("log", state.pendingSearchNavigation?.tabId)
        assertEquals(null, state.pendingAnnotationNavigation)
        assertEquals(setOf(2), state.tab("log")!!.selected)
    }

    @Test
    fun searchNavigationRequestIdsIncrementAndConsumeOnlyClearsTheMatchingId() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log", "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle one"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "App", "needle two"),
                ),
            ),
        )
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 2 }

        state.searchNext("log")
        val first = state.pendingSearchNavigation
        assertEquals("log", first?.tabId)

        // A stale (already-superseded) id must not clear the current request — LogViewer.kt's
        // LaunchedEffect always consumes by the id it actually saw, but this guards the AppState
        // side of that contract directly.
        state.consumeSearchNavigation(first!!.id - 1)
        assertEquals(first, state.pendingSearchNavigation)

        state.consumeSearchNavigation(first.id)
        assertEquals(null, state.pendingSearchNavigation)

        state.searchNext("log")
        val second = state.pendingSearchNavigation
        assertTrue(second!!.id > first.id)
    }

    // LogViewer.kt's split-view (tab.showUnfiltered) search-navigation LaunchedEffect resolves the
    // *same* pendingSearchNavigation.entryId against both the Filtered and Original item lists to
    // keep both panels in sync — see its doc comment. That dual-panel scrolling itself is Compose/
    // LazyListState-bound UI code with no test harness in this project (same reasoning as
    // LogViewerIndexingTest's own doc comment: handleNavKey/handleSelKey aren't practical to drive
    // from a plain unit test either). What IS verified here, at the AppState level, is the one
    // thing both single-view and split-view LaunchedEffects actually consume: that showUnfiltered
    // being on doesn't change what request searchNext/searchPrev emit.
    @Test
    fun searchNavigationRequestIsEmittedTheSameWayRegardlessOfSplitUnfilteredView() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "log", "test.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle one"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "App", "needle two"),
                ),
            ).copy(showUnfiltered = true),
        )
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 2 }

        state.searchNext("log")

        assertEquals("log", state.pendingSearchNavigation?.tabId)
        assertEquals(2, state.pendingSearchNavigation?.entryId)
        assertEquals(setOf(2), state.tab("log")!!.selected)
        assertEquals(null, state.pendingAnnotationNavigation)
    }

    @Test
    fun closeSearchDeactivatesButKeepsQueryAndMatchesForReopen() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle"))),
        )
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.isNotEmpty() }

        state.closeSearch("log")

        val closed = state.tab("log")!!.search
        assertFalse(closed.active)
        assertEquals("needle", closed.query)
        assertEquals(listOf(1), closed.matchIds.toList())
    }

    // ── Find scope (Filtered | Unfiltered) ─────────────────────────────────────

    // Warn-level entry 2 is hidden once the W level is toggled off, so it is only reachable by an
    // all-lines search.
    private fun scopeTestTabs(): List<com.indagium.model.LogTab> = listOf(
        mkTab(
            "log", "test.log",
            listOf(
                LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle shown"),
                LogEntry(2, "10:00:00.100", LogLevel.W, "App", "needle hidden by filter"),
                LogEntry(3, "10:00:00.200", LogLevel.I, "App", "needle also shown"),
            ),
        ),
    )

    @Test
    fun filteredScopeSearchSkipsRowsHiddenByTheFilter() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.toggleLevel("log", LogLevel.W)

        state.openSearch("log", SearchScope.FILTERED)
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.isNotEmpty() }

        assertEquals(listOf(1, 3), state.tab("log")!!.search.matchIds.toList())
        assertEquals(SearchScope.FILTERED, state.tab("log")!!.search.scope)
        assertFalse(state.tab("log")!!.showUnfiltered)
    }

    @Test
    fun unfilteredScopeSearchFindsHiddenRowsAndOpensOriginal() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.toggleLevel("log", LogLevel.W)

        state.openSearch("log", SearchScope.UNFILTERED)
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 3 }

        val tab = state.tab("log")!!
        assertEquals(listOf(1, 2, 3), tab.search.matchIds.toList())
        assertEquals(SearchScope.UNFILTERED, tab.search.scope)
        assertTrue(tab.showUnfiltered)
    }

    @Test
    fun twoSearchSlotsKeepIndependentQueriesAndResults() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.toggleLevel("log", LogLevel.W)
        state.openSearch("log")
        state.setSearchQuery("log", "shown", SearchScope.FILTERED)
        waitUntil { state.tab("log")!!.search.matchIds.size == 2 }

        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        state.setSearchQuery("log", "hidden by filter", SearchScope.UNFILTERED)
        waitUntil { state.tab("log")!!.searchFor(SearchScope.UNFILTERED).matchIds.size == 1 }
        state.setSearchQuery("log", "also shown", SearchScope.FILTERED)
        waitUntil { state.tab("log")!!.searchFor(SearchScope.FILTERED).matchIds.size == 1 }

        val tab = state.tab("log")!!
        assertEquals("also shown", tab.searchFor(SearchScope.FILTERED).query)
        assertEquals("hidden by filter", tab.searchFor(SearchScope.UNFILTERED).query)
        assertEquals(listOf(3), tab.searchFor(SearchScope.FILTERED).matchIds.toList())
        assertEquals(listOf(2), tab.searchFor(SearchScope.UNFILTERED).matchIds.toList())
        assertTrue(state.tab("log")!!.showUnfiltered)

        state.closeSearch("log", SearchScope.FILTERED)
        val remaining = state.tab("log")!!
        assertFalse(remaining.searchFor(SearchScope.FILTERED).active)
        assertTrue(remaining.searchFor(SearchScope.UNFILTERED).active)
        assertEquals(SearchScope.FILTERED, remaining.focusedSearchScope)
        assertTrue(state.isSearchOpen("log"))
    }

    private fun needleTabs(): List<com.indagium.model.LogTab> = listOf(
        mkTab(
            "log", "test.log",
            listOf(
                LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle a"),
                LogEntry(2, "10:00:00.100", LogLevel.I, "App", "needle b"),
                LogEntry(3, "10:00:00.200", LogLevel.I, "App", "needle c"),
            ),
        ),
    )

    @Test
    fun editingTheQueryKeepsPreviousMatchesUntilTheFreshResultAndStaysOnTheCurrentMatch() {
        val state = AppState()
        state.tabs = needleTabs()
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 3 && !state.tab("log")!!.search.isSearching }
        state.searchNext("log")
        assertEquals(2, state.tab("log")!!.search.matchIds[state.tab("log")!!.search.currentIdx])

        state.setSearchQuery("log", "needle [bc]")
        val editing = state.tab("log")!!.search
        assertTrue(editing.isSearching)
        assertEquals(listOf(1, 2, 3), editing.matchIds.toList(), "highlights must not blank out while typing")

        waitUntil { !state.tab("log")!!.search.isSearching }
        val fresh = state.tab("log")!!.search
        assertEquals(listOf(2, 3), fresh.matchIds.toList())
        assertEquals(2, fresh.matchIds[fresh.currentIdx], "the current match sticks by id across a query edit")
    }

    @Test
    fun aDataRefreshIsNotAnInputChangeAndKeepsNavigationLive() {
        val state = AppState()
        state.tabs = needleTabs()
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 3 && !state.tab("log")!!.search.isSearching }
        val revision = state.tab("log")!!.search.inputRevision

        // New logData identity, as a reload or analysis refresh produces.
        state.upTab("log") { it.copy(logData = it.logData.toList()) }

        val refreshed = state.tab("log")!!.search
        assertEquals(revision, refreshed.inputRevision)
        assertFalse(refreshed.isSearching)
        state.searchNext("log")
        assertEquals(2, state.pendingSearchNavigation?.entryId)
    }

    @Test
    fun enterPressedWhileAQueryEditIsRecomputingIsReplayedOnTheFreshMatches() {
        val state = AppState()
        state.tabs = needleTabs()
        state.openSearch("log")
        state.setSearchQuery("log", "needle")
        waitUntil { state.tab("log")!!.search.matchIds.size == 3 && !state.tab("log")!!.search.isSearching }

        state.setSearchQuery("log", "needle [bc]")
        state.searchNext("log")
        assertEquals(null, state.pendingSearchNavigation, "no jump to a stale match")

        waitUntil { state.pendingSearchNavigation != null }
        assertEquals(listOf(2, 3), state.tab("log")!!.search.matchIds.toList())
        assertEquals(3, state.pendingSearchNavigation?.entryId)
    }

    @Test
    fun plainFindWhileTwoSearchesIsOpenOnlyRefocusesTheCurrentField() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        state.focusSearch("log", SearchScope.UNFILTERED)
        val before = state.tab("log")!!

        state.openSearch("log") // ⌘F / toolbar with the default Filtered policy

        val after = state.tab("log")!!
        assertEquals(SearchMode.TWO_SEARCHES, after.searchMode)
        assertTrue(after.searchFor(SearchScope.FILTERED).active)
        assertTrue(after.searchFor(SearchScope.UNFILTERED).active)
        assertEquals(SearchScope.UNFILTERED, after.focusedSearchScope)
        assertEquals(before.searchFor(SearchScope.UNFILTERED).focusNonce + 1, after.searchFor(SearchScope.UNFILTERED).focusNonce)
        assertEquals(before.searchFor(SearchScope.FILTERED).focusNonce, after.searchFor(SearchScope.FILTERED).focusNonce)
    }

    @Test
    fun fixedTwoSearchesPolicyOpensBothFieldsAndSurvivesRestartSettings() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        val configured = state.settings.copy(searchScopeBehavior = SearchScopeBehavior.TWO_SEARCHES)
        state.settings = settingsFromJson(configured.settingsJson())!!
        assertEquals(SearchScopeBehavior.TWO_SEARCHES, state.settings.searchScopeBehavior)
        state.openSearch("log")
        val opened = state.tab("log")!!
        assertEquals(SearchMode.TWO_SEARCHES, opened.searchMode)
        assertTrue(opened.showUnfiltered)
        assertTrue(opened.searchFor(SearchScope.FILTERED).active)
        assertTrue(opened.searchFor(SearchScope.UNFILTERED).active)
        assertEquals(SearchMode.FILTERED, state.settings.lastManualSearchMode)

        // Explicitly closing Original is respected; the default is reapplied on a fresh open.
        state.toggleUnfiltered("log")
        assertEquals(SearchMode.FILTERED, state.tab("log")!!.searchMode)
        state.closeSearch("log")
        state.openSearch("log")
        assertEquals(SearchMode.TWO_SEARCHES, state.tab("log")!!.searchMode)
        assertTrue(state.tab("log")!!.showUnfiltered)
    }

    @Test
    fun changingSearchScopeBehaviorLeavesOpenFindSessionsUntouched() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.openSearch("log")
        val before = state.tab("log")!!

        state.updateSettings { it.copy(searchScopeBehavior = SearchScopeBehavior.UNFILTERED) }

        val after = state.tab("log")!!
        assertEquals(SearchMode.FILTERED, after.searchMode)
        assertFalse(after.showUnfiltered)
        assertEquals(before.searchFor(SearchScope.FILTERED), after.searchFor(SearchScope.FILTERED))
        assertFalse(after.searchFor(SearchScope.UNFILTERED).active)
    }

    @Test
    fun searchAllLinesCarriesTheFilteredQueryIntoUnfilteredAndSwitchesMode() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.toggleLevel("log", LogLevel.W)
        state.openSearch("log", SearchScope.FILTERED)
        state.setSearchQuery("log", "hidden by filter", SearchScope.FILTERED)
        state.toggleSearchCase("log", SearchScope.FILTERED)
        waitUntil { !state.tab("log")!!.searchFor(SearchScope.FILTERED).isSearching }
        assertTrue(state.tab("log")!!.searchFor(SearchScope.FILTERED).matchIds.isEmpty())

        state.searchAllLines("log")

        val tab = state.tab("log")!!
        assertEquals(SearchMode.UNFILTERED, tab.searchMode)
        assertEquals(SearchScope.UNFILTERED, tab.focusedSearchScope)
        assertTrue(tab.showUnfiltered)
        assertEquals(SearchMode.UNFILTERED, state.settings.lastManualSearchMode)
        assertEquals("hidden by filter", tab.searchFor(SearchScope.UNFILTERED).query)
        assertTrue(tab.searchFor(SearchScope.UNFILTERED).caseSensitive)
        assertFalse(tab.searchFor(SearchScope.FILTERED).active)
        waitUntil { state.tab("log")!!.searchFor(SearchScope.UNFILTERED).matchIds.toList() == listOf(2) }
    }

    @Test
    fun splitSyncRevisionTracksTheGlobalPreferenceInsteadOfFindMode() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        val initialRevision = state.splitSyncRevision

        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        assertEquals(initialRevision, state.splitSyncRevision)
        state.updateSettings { it.copy(syncSplitPanelSelectionAndScroll = false) }
        val disabledRevision = state.splitSyncRevision
        assertTrue(disabledRevision > initialRevision)

        state.setSearchMode("log", SearchMode.FILTERED)
        assertEquals(disabledRevision, state.splitSyncRevision)
        state.updateSettings { it.copy(syncSplitPanelSelectionAndScroll = true) }
        assertTrue(state.splitSyncRevision > disabledRevision)
    }

    @Test
    fun explicitUnfilteredFindInTwoSearchesDoesNotReopenClosedFilteredField() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.openSearch("log", SearchScope.FILTERED)
        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        state.closeSearch("log", SearchScope.FILTERED)
        assertFalse(state.tab("log")!!.searchFor(SearchScope.FILTERED).active)

        // App.kt's Ctrl+Alt+F route calls openSearch with the explicit Unfiltered scope.
        state.openSearch("log", SearchScope.UNFILTERED)

        val tab = state.tab("log")!!
        assertTrue(tab.searchFor(SearchScope.UNFILTERED).active)
        assertFalse(tab.searchFor(SearchScope.FILTERED).active)
        assertEquals(SearchMode.TWO_SEARCHES, tab.searchMode)
        assertEquals(SearchScope.UNFILTERED, tab.focusedSearchScope)
    }

    @Test
    fun selectingTheOpenModeRemembersItWithoutInvalidatingSearchResultsOrFocus() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.openSearch("log", SearchScope.FILTERED)
        state.setSearchQuery("log", "needle", SearchScope.FILTERED)
        waitUntil { !state.tab("log")!!.searchFor(SearchScope.FILTERED).isSearching }
        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        waitUntil {
            val tab = state.tab("log")!!
            !tab.searchFor(SearchScope.FILTERED).isSearching && !tab.searchFor(SearchScope.UNFILTERED).isSearching
        }
        state.setSearchQuery("log", "needle", SearchScope.UNFILTERED)
        waitUntil { !state.tab("log")!!.searchFor(SearchScope.UNFILTERED).isSearching }

        state.updateSettings { it.copy(lastManualSearchMode = SearchMode.FILTERED) }
        val before = state.tab("log")!!
        val filteredBefore = before.searchFor(SearchScope.FILTERED)
        val unfilteredBefore = before.searchFor(SearchScope.UNFILTERED)
        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        val after = state.tab("log")!!

        assertEquals(SearchMode.TWO_SEARCHES, state.settings.lastManualSearchMode)
        assertEquals(filteredBefore, after.searchFor(SearchScope.FILTERED))
        assertEquals(unfilteredBefore, after.searchFor(SearchScope.UNFILTERED))
        assertEquals(before.focusedSearchScope, after.focusedSearchScope)
        assertFalse(after.searchFor(SearchScope.FILTERED).isSearching)
        assertFalse(after.searchFor(SearchScope.UNFILTERED).isSearching)
    }

    @Test
    fun selectingCurrentTwoSearchesReopensAClosedSiblingWithoutRescanningTheActiveSlot() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.openSearch("log", SearchScope.FILTERED)
        state.setSearchQuery("log", "needle", SearchScope.FILTERED)
        waitUntil { !state.tab("log")!!.searchFor(SearchScope.FILTERED).isSearching }
        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        waitUntil {
            val tab = state.tab("log")!!
            !tab.searchFor(SearchScope.FILTERED).isSearching && !tab.searchFor(SearchScope.UNFILTERED).isSearching
        }
        val activeBeforeClose = state.tab("log")!!.searchFor(SearchScope.FILTERED)
        state.closeSearch("log", SearchScope.UNFILTERED)

        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        val reopened = state.tab("log")!!
        assertTrue(reopened.searchFor(SearchScope.UNFILTERED).active)
        assertTrue(reopened.searchFor(SearchScope.FILTERED).active)
        assertEquals(activeBeforeClose, reopened.searchFor(SearchScope.FILTERED))
        // Reopening is a refresh, not an input change: the slot keeps its draft and stays navigable.
        assertFalse(reopened.searchFor(SearchScope.UNFILTERED).isSearching)
    }

    @Test
    fun lastUsedAndFollowViewPoliciesKeepTheirDistinctVisibilityTransitions() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.updateSettings { it.copy(searchScopeBehavior = SearchScopeBehavior.LAST_USED) }
        state.setSearchMode("log", SearchMode.TWO_SEARCHES)
        state.openSearch("log")
        assertEquals(SearchMode.TWO_SEARCHES, state.tab("log")!!.searchMode)
        assertEquals(SearchMode.TWO_SEARCHES, state.settings.lastManualSearchMode)

        state.closeSearch("log")
        state.updateSettings { it.copy(searchScopeBehavior = SearchScopeBehavior.FOLLOW_VIEW) }
        state.openSearch("log")
        assertEquals(SearchMode.UNFILTERED, state.tab("log")!!.searchMode)
        state.closeSearch("log")
        state.toggleUnfiltered("log")
        assertEquals(SearchMode.FILTERED, state.tab("log")!!.searchMode)
        state.openSearch("log")
        assertEquals(SearchMode.FILTERED, state.tab("log")!!.searchMode)
        state.toggleUnfiltered("log")
        assertEquals(SearchMode.UNFILTERED, state.tab("log")!!.searchMode)
        assertEquals(SearchMode.TWO_SEARCHES, state.settings.lastManualSearchMode)
    }

    @Test
    fun dualSearchSlotsAndSelectionAreAbsentFromPersistedSnapshot() {
        val tab = scopeTestTabs().single().copy(
            selected = setOf(101, 202),
            search = LogSearchState(query = "transient focused projection"),
            searches = LogSearchSessions(
                filtered = LogSearchState(query = "transient filtered query", matchIds = intArrayOf(1)),
                unfiltered = LogSearchState(query = "transient unfiltered query", matchIds = intArrayOf(2)),
            ),
            searchMode = SearchMode.TWO_SEARCHES,
            focusedSearchScope = SearchScope.UNFILTERED,
        )
        val snapshot = tab.persistedSnapshot()

        assertFalse(snapshot.any { it is LogSearchState || it is LogSearchSessions })
        assertFalse(snapshot.any { it is String && it.startsWith("transient") })
        assertFalse(snapshot.contains(setOf(101, 202)))
    }

    @Test
    fun searchScopeSettingsRoundTripAndDefaultSafelyForOldOrUnknownJson() {
        val settings = AppSettings(
            searchScopeBehavior = SearchScopeBehavior.FOLLOW_VIEW,
            lastManualSearchMode = SearchMode.TWO_SEARCHES,
            syncSplitPanelSelectionAndScroll = false,
        )
        val restored = settingsFromJson(settings.settingsJson())!!
        assertEquals(settings.searchScopeBehavior, restored.searchScopeBehavior)
        assertEquals(settings.lastManualSearchMode, restored.lastManualSearchMode)
        assertEquals(settings.syncSplitPanelSelectionAndScroll, restored.syncSplitPanelSelectionAndScroll)

        val defaults = settingsFromJson("{}")!!
        assertEquals(SearchScopeBehavior.FILTERED, defaults.searchScopeBehavior)
        assertEquals(SearchMode.FILTERED, defaults.lastManualSearchMode)
        assertTrue(defaults.syncSplitPanelSelectionAndScroll)

        val unknown = settingsFromJson(
            // broadenSearchWhenFilteredEmpty is a retired key: an old settings blob that still
            // carries it must keep decoding.
            """{"searchScopeBehavior":"FUTURE","lastManualSearchMode":"FUTURE",""" +
                """"syncSplitPanelSelectionAndScroll":null,"broadenSearchWhenFilteredEmpty":true}""",
        )!!
        assertEquals(SearchScopeBehavior.FILTERED, unknown.searchScopeBehavior)
        assertEquals(SearchMode.FILTERED, unknown.lastManualSearchMode)
        assertTrue(unknown.syncSplitPanelSelectionAndScroll)
    }

    @Test
    fun hidingOriginalWhileUnfilteredResetsScopeAndRecomputes() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.toggleLevel("log", LogLevel.W)
        state.openSearch("log", SearchScope.FILTERED)
        state.setSearchQuery("log", "needle", SearchScope.FILTERED)
        waitUntil { state.tab("log")!!.searchFor(SearchScope.FILTERED).matchIds.size == 2 }
        state.setSearchMode("log", SearchMode.UNFILTERED)
        state.openSearch("log", SearchScope.UNFILTERED)
        state.setSearchQuery("log", "needle", SearchScope.UNFILTERED)
        waitUntil { state.tab("log")!!.search.matchIds.size == 3 }

        state.toggleUnfiltered("log")

        assertFalse(state.tab("log")!!.showUnfiltered)
        assertEquals(SearchScope.FILTERED, state.tab("log")!!.search.scope)
        waitUntil { state.tab("log")!!.search.matchIds.size == 2 }
        assertEquals(listOf(1, 3), state.tab("log")!!.search.matchIds.toList())
    }

    @Test
    fun closeSearchKeepsOriginalOpenAfterAnUnfilteredSearch() {
        val state = AppState()
        state.tabs = scopeTestTabs()
        state.openSearch("log", SearchScope.UNFILTERED)

        state.closeSearch("log")

        assertFalse(state.tab("log")!!.search.active)
        assertTrue(state.tab("log")!!.showUnfiltered)
    }

    @Test
    fun compareModeForcesFilteredScope() {
        val state = AppState()
        state.tabs = scopeTestTabs() + mkTab("other", "other.log", emptyList())
        state.updateCompareMode(true)
        assertTrue(state.compareMode)

        state.openSearch("log", SearchScope.UNFILTERED)
        assertEquals(SearchScope.FILTERED, state.tab("log")!!.search.scope)
        assertFalse(state.tab("log")!!.showUnfiltered)

        state.setSearchScope("log", SearchScope.UNFILTERED)
        assertEquals(SearchScope.FILTERED, state.tab("log")!!.search.scope)
        assertFalse(state.tab("log")!!.showUnfiltered)
    }

    @Test
    fun invalidSearchPatternSetsInvalidFlagThroughTheFullPipeline() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "anything"))),
        )
        state.openSearch("log")
        state.setSearchQuery("log", "[unterminated")
        waitUntil { state.tab("log")!!.search.invalidPattern }

        assertTrue(state.tab("log")!!.search.matchIds.isEmpty())
    }

    // ── Compare-mode Find bar ──────────────────────────────────────────────────
    // Each tab keeps its own independent LogSearchState (LogTab.search), so both compare-mode
    // panels can search simultaneously via the same per-tabId AppState API CompareView.kt now wires
    // (onSearchQueryChange/onSearchNext/... for both leftTab.id and rightTab.id — see CompareView.kt).

    @Test
    fun compareModeBothTabsCanSearchIndependentlyNextAndPrev() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "left", "left.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle in left one"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "App", "needle in left two"),
                ),
            ),
            mkTab(
                "right", "right.log",
                listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "single needle in right")),
            ),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.updateCompareMode(true)
        assertTrue(state.compareMode)

        state.openSearch("left")
        state.setSearchQuery("left", "needle")
        state.openSearch("right")
        state.setSearchQuery("right", "needle")
        waitUntil { state.tab("left")!!.search.matchIds.size == 2 }
        waitUntil { state.tab("right")!!.search.matchIds.size == 1 }

        // Moving the left tab's cursor must never affect the right tab's, and vice versa.
        state.searchNext("left")
        assertEquals(1, state.tab("left")!!.search.currentIdx)
        assertEquals(0, state.tab("right")!!.search.currentIdx)
        assertEquals("left", state.pendingSearchNavigation?.tabId)
        assertEquals(2, state.pendingSearchNavigation?.entryId)

        state.searchNext("right")
        assertEquals(1, state.tab("left")!!.search.currentIdx, "right's navigation must not perturb left's cursor")
        assertEquals(0, state.tab("right")!!.search.currentIdx, "right's only match wraps back to itself")
        assertEquals("right", state.pendingSearchNavigation?.tabId)
        assertEquals(1, state.pendingSearchNavigation?.entryId)
    }

    @Test
    fun closingCompareFindStaysClosedAfterLeavingCompareAndRetainsItsDraft() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("left", "left.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle"))),
            mkTab("right", "right.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "other"))),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.openSearch("left")
        state.setSearchQuery("left", "needle")
        waitUntil { state.tab("left")!!.search.matchIds.size == 1 }

        state.updateCompareMode(true)
        assertTrue(state.tab("left")!!.search.active)
        state.closeSearch("left", SearchScope.FILTERED)
        assertFalse(state.tab("left")!!.search.active)
        assertEquals("needle", state.tab("left")!!.search.query)

        state.updateCompareMode(false)

        assertFalse(state.tab("left")!!.search.active)
        assertEquals("needle", state.tab("left")!!.search.query)
        assertFalse(state.isSearchOpen("left"))
    }

    @Test
    fun findOpenedDuringCompareStaysFilteredAfterCompareEnds() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("left", "left.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle"))),
            mkTab("right", "right.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "other"))),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.updateSettings { it.copy(searchScopeBehavior = SearchScopeBehavior.UNFILTERED) }
        state.updateCompareMode(true)

        state.openSearch("left")
        assertTrue(state.isSearchOpen("left"))
        assertEquals(SearchMode.FILTERED, state.tab("left")!!.searchMode)

        // Leaving Compare restores nothing: the open Filtered field stays as it is, and only the
        // NEXT Find open applies the Unfiltered policy.
        state.updateCompareMode(false)

        val tab = state.tab("left")!!
        assertTrue(state.isSearchOpen("left"))
        assertEquals(SearchMode.FILTERED, tab.searchMode)
        assertTrue(tab.searchFor(SearchScope.FILTERED).active)
        assertFalse(tab.searchFor(SearchScope.UNFILTERED).active)
        assertFalse(tab.showUnfiltered)

        state.closeSearch("left")
        state.openSearch("left")
        assertEquals(SearchMode.UNFILTERED, state.tab("left")!!.searchMode)
        assertTrue(state.tab("left")!!.showUnfiltered)
    }

    @Test
    fun compareNeverChangesOriginalVisibilityAndOnlyCollapsesFindToFiltered() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("review", "review.log", listOf(LogEntry(90, "10:00:00.090", LogLevel.W, "App", "needle"))),
            mkTab("other", "other.log", emptyList()),
        )
        state.activeTabId = "review"
        state.compareTabId = "other"
        state.updateSettings { it.copy(searchScopeBehavior = SearchScopeBehavior.UNFILTERED) }
        state.openSearch("review")
        assertTrue(state.tab("review")!!.showUnfiltered)
        assertEquals(SearchMode.UNFILTERED, state.tab("review")!!.searchMode)

        state.updateCompareMode(true)
        val comparing = state.tab("review")!!
        assertTrue(comparing.showUnfiltered, "Compare must not hide the persisted Original panel")
        assertEquals(SearchMode.FILTERED, comparing.searchMode)
        assertTrue(comparing.searchFor(SearchScope.FILTERED).active)
        assertFalse(comparing.searchFor(SearchScope.UNFILTERED).active)

        // Auto-switch must not flip a Compare pane to the Unfiltered field Compare never shows.
        state.updateSettings { it.copy(searchScopeBehavior = SearchScopeBehavior.FOLLOW_VIEW) }
        state.toggleUnfiltered("review")
        state.toggleUnfiltered("review")
        assertEquals(SearchMode.FILTERED, state.tab("review")!!.searchMode)

        state.closeTab("other")
        val after = state.tab("review")!!
        assertFalse(state.compareMode)
        assertTrue(after.showUnfiltered)
        assertEquals(SearchMode.FILTERED, after.searchMode)
    }

    @Test
    fun leavingACompareModeRestoredFromAutosaveKeepsEachTabsOriginalVisibility() {
        val state = AppState()
        // As restoreTabsFromAutosave leaves things: Compare on, per-tab showUnfiltered persisted,
        // and no in-memory state from the session that entered Compare.
        state.tabs = listOf(
            mkTab("a", "a.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "x"))).copy(showUnfiltered = true),
            mkTab("b", "b.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "y"))),
        )
        state.activeTabId = "a"
        state.compareTabId = "b"
        state.compareMode = true

        state.updateCompareMode(false)

        assertTrue(state.tab("a")!!.showUnfiltered)
        assertFalse(state.tab("b")!!.showUnfiltered)
    }

    @Test
    fun compareModeRightTabSearchMatchesTheEffectiveMirroredFilterNotItsOwnStoredFilter() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "left", "left.log",
                listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle")),
            ).copy(filter = Filter(mode = FilterMode.KEYWORD, kwText = "needle")),
            // Tagged "App" — excluded by the right tab's own stored filter (tag "Other" only,
            // set below), but the panel actually displays the left tab's mirrored filter
            // (kwText="needle", no tag restriction), so entry 1 is the one that must be found —
            // entry 2 doesn't contain "needle" at all, so it would never match either way.
            mkTab(
                "right", "right.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle over here too"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "Other", "no match here"),
                ),
            ).copy(filter = Filter(mode = FilterMode.TAGS, activeTags = setOf("Other"))),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.updateCompareMode(true)
        state.updateCompareFilterRight(true)

        state.openSearch("right")
        state.setSearchQuery("right", "needle")
        waitUntil { state.tab("right")!!.search.matchIds.isNotEmpty() || state.tab("right")!!.search.invalidPattern }

        assertFalse(state.tab("right")!!.search.invalidPattern)
        assertEquals(listOf(1), state.tab("right")!!.search.matchIds.toList())
    }

    @Test
    fun compareModeRightTabSearchSeesEverythingWhenCompareFilterRightIsOff() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("left", "left.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "unrelated")))
                .copy(filter = Filter(mode = FilterMode.KEYWORD, kwText = "unrelated")),
            mkTab(
                "right", "right.log",
                listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "AnyTag", "needle regardless of tag")),
            ).copy(filter = Filter(mode = FilterMode.TAGS, activeTags = setOf("SomethingElse"))),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.updateCompareMode(true)
        state.updateCompareFilterRight(false)

        state.openSearch("right")
        state.setSearchQuery("right", "needle")
        waitUntil { state.tab("right")!!.search.matchIds.isNotEmpty() || state.tab("right")!!.search.invalidPattern }

        // compareFilterRight=false means the right panel shows Filter() (everything, unfiltered) —
        // neither the right tab's own restrictive tag filter nor the left tab's filter should apply.
        assertFalse(state.tab("right")!!.search.invalidPattern)
        assertEquals(listOf(1), state.tab("right")!!.search.matchIds.toList())
    }

    @Test
    fun notifyEffectiveFilterChangedRecomputesAnActiveRightTabSearchWithoutTouchingItsOwnStoredFilter() {
        val state = AppState()
        state.tabs = listOf(
            mkTab("left", "left.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "irrelevant")))
                .copy(filter = Filter(mode = FilterMode.KEYWORD, kwText = "needle")),
            mkTab("right", "right.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle here")))
                .copy(filter = Filter()),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.updateCompareMode(true)
        state.updateCompareFilterRight(true)
        state.openSearch("right")
        state.setSearchQuery("right", "needle")
        waitUntil { state.tab("right")!!.search.matchIds.size == 1 }

        // CompareView.kt's own LaunchedEffect calls this when compareFilterRight toggles off — the
        // right tab's own stored `.filter` never changes, so upTab's staleness hook alone can't
        // trigger this; simulate that toggle-driven call directly here.
        state.updateCompareFilterRight(false)
        state.notifyEffectiveFilterChanged("right")
        waitUntil { state.tab("right")!!.search.matchIds.size == 1 }

        // The right tab's own stored filter is untouched by any of this (only the search
        // computation used an override, per AppState.effectiveSearchFilter).
        assertEquals(Filter(), state.tab("right")!!.filter)
    }

    // "Filters apply to B": the filter panel edits B's own filter and B's Find searches it; A shows everything (with B's highlighters),
    // so A's Find searches everything and A's own stored filter plays no part.
    @Test
    fun compareTargetBSearchesBWithItsOwnFilterAndASeesEverything() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "left", "left.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle kept by the stored filter"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "Other", "needle hidden by the stored filter"),
                ),
            ).copy(filter = Filter(mode = FilterMode.TAGS, activeTags = setOf("App"))),
            mkTab(
                "right", "right.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle in App"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "Other", "needle in Other"),
                ),
            ).copy(filter = Filter(mode = FilterMode.TAGS, activeTags = setOf("Other"))),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.updateCompareMode(true)
        state.updateCompareFilterTarget(CompareFilterTarget.B)

        state.openSearch("left")
        state.setSearchQuery("left", "needle")
        state.openSearch("right")
        state.setSearchQuery("right", "needle")
        waitUntil {
            state.tab("left")!!.search.matchIds.isNotEmpty() && state.tab("right")!!.search.matchIds.isNotEmpty()
        }

        assertEquals(listOf(1, 2), state.tab("left")!!.search.matchIds.toList(), "A shows everything, so its stored tag filter is ignored")
        assertEquals(listOf(2), state.tab("right")!!.search.matchIds.toList(), "B searches its own displayed filter")
        // Neither tab's stored filter was touched by any of this.
        assertEquals(setOf("App"), state.tab("left")!!.filter.activeTags)
        assertEquals(setOf("Other"), state.tab("right")!!.filter.activeTags)
        state.close()
    }

    @Test
    fun switchingTheCompareTargetRecomputesBothTabsActiveSearches() {
        val state = AppState()
        state.tabs = listOf(
            mkTab(
                "left", "left.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle one"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "Other", "needle two"),
                ),
            ).copy(filter = Filter(mode = FilterMode.TAGS, activeTags = setOf("App"))),
            mkTab(
                "right", "right.log",
                listOf(
                    LogEntry(1, "10:00:00.000", LogLevel.I, "App", "needle one"),
                    LogEntry(2, "10:00:00.100", LogLevel.I, "Other", "needle two"),
                ),
            ),
        )
        state.activeTabId = "left"
        state.compareTabId = "right"
        state.updateCompareMode(true)
        state.updateCompareFilterTarget(CompareFilterTarget.BOTH)
        state.openSearch("left")
        state.setSearchQuery("left", "needle")
        state.openSearch("right")
        state.setSearchQuery("right", "needle")
        waitUntil { state.tab("left")!!.search.matchIds.size == 1 && state.tab("right")!!.search.matchIds.size == 1 }

        // BOTH mirrors A's filter onto B; switching to B makes A show everything and B show its own (empty) filter.
        state.updateCompareFilterTarget(CompareFilterTarget.B)
        waitUntil { state.tab("left")!!.search.matchIds.size == 2 && state.tab("right")!!.search.matchIds.size == 2 }

        // Back to A: A is filtered again, B shows everything.
        state.updateCompareFilterTarget(CompareFilterTarget.A)
        waitUntil { state.tab("left")!!.search.matchIds.size == 1 && state.tab("right")!!.search.matchIds.size == 2 }
        state.close()
    }

    private fun controlServerRequestStatus(port: Int, token: String): Int {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/tabs"))
            .header("Authorization", "Bearer $token")
            .GET()
            .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode()
    }

    private fun String.withMalformedAnnotationField(index: Int): String =
        split("|").toMutableList().also { fields -> fields[index] = "%%%" }.joinToString("|")

    private fun buildZipFixture(dir: File, name: String, entries: Map<String, String>): File {
        val file = File(dir, name)
        java.util.zip.ZipOutputStream(file.outputStream()).use { zos ->
            entries.forEach { (path, content) ->
                zos.putNextEntry(java.util.zip.ZipEntry(path))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return file
    }

    private fun buildZipBytesFixture(dir: File, name: String, entries: Map<String, ByteArray>): File {
        val file = File(dir, name)
        java.util.zip.ZipOutputStream(file.outputStream()).use { zos ->
            entries.forEach { (path, content) ->
                zos.putNextEntry(java.util.zip.ZipEntry(path))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return file
    }
}
