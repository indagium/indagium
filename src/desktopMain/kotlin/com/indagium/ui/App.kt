@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.indagium.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallMerge
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FormatColorFill
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schema
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.indagium.model.*
import com.indagium.proofread.EnglishProofreadingService
import com.indagium.source.SourceCodeView
import com.indagium.ui.holiday.*
import com.indagium.ui.holiday.play.LocalPlayStage
import com.indagium.ui.holiday.play.PlayBehind
import com.indagium.ui.holiday.play.PlayFront
import com.indagium.ui.holiday.play.addPlayRecord
import com.indagium.ui.holiday.play.handleKey
import com.indagium.ui.holiday.play.playInput
import com.indagium.ui.holiday.play.rememberPlayStage
import com.indagium.utils.hasRecordDetails
import com.indagium.utils.tidMapProcessLabel
import com.indagium.voice.VoiceInputControllerFactory
import com.indagium.voice.VoiceInputSessionCoordinator
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.Toolkit
import java.io.File
import java.net.URI

/** The popup is bounded visually, but every retained path stays reachable by scrolling. */
internal fun recentFilesForMenu(recentFiles: List<String>): List<String> = recentFiles

// Grouped out of appHasNativeMirrorOccludingOverlay to keep it under detekt's cyclomatic-
// complexity threshold; the grouping is cosmetic only — every flag below still contributes to
// the same OR chain, evaluated in the same order group-by-group.
private fun appHasOpenContextMenuOrPicker(state: AppState): Boolean =
    state.ctx != null || state.tabCtx != null || state.logFormatDetailsTabId != null || state.addAnnRequest != null ||
        state.pendingZipPicker != null || state.pendingFolderPicker != null ||
        state.sourceCodeView != null || state.recordDetailsEntry != null || state.caseLibraryManager.caseLibraryTabId != null ||
        state.customCommandEditorTarget != null || state.sourceFolderInfoEditorTarget != null ||
        state.recentNotesMenuOpen || (state.recentMenuOpen && state.recentFiles.isNotEmpty())

// How long isLoading must stay continuously true before the "Loading file…" cover is drawn. Opening
// a small file takes a few frames; covering the window for that long is a flash, not feedback.
internal const val LOADING_OVERLAY_DELAY_MS = 250L

private fun appHasOpenFilterDialog(state: AppState): Boolean =
    state.sfDialog || state.pendingDuplicateFilterSave != null || state.pendingClearFilterTabId != null ||
        state.pendingTagPrefixConflict != null || state.pendingDeleteFilterId != null ||
        state.pendingDeleteSavedFilterFolderId != null || state.pendingFilterRename != null ||
        state.filterExportDialogOpen || state.mergeTabsDialogOpen || state.pendingSplitPrompt != null

private fun appHasOpenLogOrNoteDialog(state: AppState): Boolean =
    state.pendingNoteOverwrite != null || state.pendingLogRelink != null || state.pendingDiagramNotice != null || state.sharedNoteDialog != null ||
        state.pendingImportReview != null || state.importError != null || state.workspaceProfileError != null || state.logViewLayoutError != null ||
        state.openError != null ||
        state.retraceDialogState != null

private fun appHasOpenAppLevelDialog(state: AppState): Boolean =
    state.isLoading || state.settingsOpen || state.licenseAgreementOpen || state.needsLicenseAcceptance ||
        state.externalDeviceAiApprovals.isNotEmpty() || state.supportPromptManager.supportDialogOpen || state.setupAssistantManager.setupAssistantOpen ||
        state.releaseAnnouncementManager.releaseAnnouncementStep != null ||
        state.updateManager.updateDialogVisible || state.cacheClearConfirmOpen ||
        state.resetAppDataConfirmOpen || state.shortcutsOpen || state.mcpInfoOpen || state.captureGuidePage != null

/** Root-owned overlays can cover the embedded mirror's elevated native layer. */
internal fun appHasNativeMirrorOccludingOverlay(state: AppState): Boolean =
    appHasOpenContextMenuOrPicker(state) || appHasOpenFilterDialog(state) ||
        appHasOpenLogOrNoteDialog(state) || appHasOpenAppLevelDialog(state)

/**
 * Files dropped by Linux file managers are not consistently exposed through AWT's
 * [DragData.FilesList].  In particular, some Wayland/X11 combinations offer the standard
 * `text/uri-list` flavour instead.  Keep this conversion local-file-only: a remote URI or an
 * arbitrary text selection must never be mistaken for a file-open request.
 */
internal fun localFilesFromUriList(uriList: String): List<File> =
    uriList.lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith('#') }
        .mapNotNull(::localFileFromDropUri)
        .toList()

private fun localFileFromDropUri(value: String): File? = runCatching {
    URI.create(value)
        .takeIf { it.scheme.equals("file", ignoreCase = true) }
        ?.let(::File)
}.getOrNull()

internal fun isFileDropData(data: DragData): Boolean = when (data) {
    is DragData.FilesList -> true
    is DragData.Text -> data.bestMimeType.substringBefore(';').trim()
        .equals("text/uri-list", ignoreCase = true)
    else -> false
}

internal fun localFilesFromDropData(data: DragData): List<File> = when (data) {
    is DragData.FilesList -> runCatching { data.readFiles().mapNotNull(::localFileFromDropUri) }
        .getOrDefault(emptyList())
    is DragData.Text -> if (isFileDropData(data)) {
        runCatching { localFilesFromUriList(data.readText()) }.getOrDefault(emptyList())
    } else {
        emptyList()
    }
    else -> emptyList()
}

/**
 * Candidate mitigation for a reported Linux/XFCE symptom: a drag from an external file manager
 * dropped onto this window sometimes does nothing at all — no onDrop, no visible rejection —
 * apparently depending on whether the window already had input focus at drop time. That lines up
 * with a long-documented category of X11/XDND quirks in AWT's Motif/X11 drop-target
 * implementation, where some window managers only deliver the XdndDrop message to a window that's
 * already focused/raised. Same mechanism as [raiseWindow] in Main.kt (used there for GNOME/Mutter
 * ignoring a bare toFront() under focus-stealing prevention): a brief isAlwaysOnTop toggle forces
 * the compositor to actually raise+focus the window, run here on [DragAndDropTarget.onStarted] —
 * the earliest point a drag is recognized as eligible for this target — so the window is focused
 * before the drop message would need to be delivered. Harmless no-op-ish on platforms/WMs that
 * already deliver drops correctly (macOS/Windows never pass a non-null window here at all — see
 * App's `window` parameter).
 *
 * Unverified against a real X11/XFCE session (no Linux desktop available to reproduce this on) —
 * a reasonable, low-risk thing to try given the reported symptom, not a confirmed fix.
 */
internal fun raiseWindowForIncomingDrag(window: java.awt.Window?) {
    if (window == null || !isLinuxOs) return
    if (window is java.awt.Frame && window.extendedState and java.awt.Frame.ICONIFIED != 0) {
        window.extendedState = window.extendedState and java.awt.Frame.ICONIFIED.inv()
    }
    window.toFront()
    window.requestFocus()
    window.isAlwaysOnTop = true
    window.isAlwaysOnTop = false
}

@Composable
fun App(
    state: AppState = remember {
        AppState(
            restoreOnCreate = true,
            filterBackupsDir = DesktopStorage.filterBackupsDir(),
            platformDefaultSaveRootDir = DesktopStorage.processDefaultSaveRootDir(),
        )
    },
    onLicenseDeclined: () -> Unit = {},
    onResetAppData: () -> Unit = {},
    // Null in tests (no real AWT window there) and unused on macOS/Windows — see
    // raiseWindowForIncomingDrag's own KDoc for why this is Linux-only.
    window: java.awt.Window? = null,
) {
    val holidayNow by rememberHolidayNow()
    val previewPack = state.releaseAnnouncementManager.releaseAnnouncementPreviewPack
    val previewDark = state.releaseAnnouncementManager.releaseAnnouncementPreviewDark
    val edition by state.editionService.current.collectAsState()
    val holiday = remember(state.settings.holiday, state.settings.theme, holidayNow, previewPack, previewDark, edition) {
        resolveHolidayLook(state.releaseAnnouncementManager.settingsForReleaseThemePreview(), holidayNow, holidayThemesFor(edition))
    }
    val theme = holiday?.colors ?: themeColors(state.settings.theme)
    val uiCorners = remember(state.settings.shapeStyle, state.settings.effectiveToolbarShapeStyle, holiday) {
        resolveUiCorners(state.settings.shapeStyle, state.settings.effectiveToolbarShapeStyle, holiday)
    }
    val holidayExclusions = remember { HolidayExclusions() }
    val holidayLandingAreas = remember { HolidayLandingAreas() }
    val holidayPaused by remember(state) { derivedStateOf { state.settings.holiday.pauseWhileBusy && state.holidayBusy() } }
    // The window's content area (set by ChromeScaffold) and the one clock of the seasonal art passes (no frame loop while no art has a place).
    val holidayArtFrame = remember { HolidayArtFrame() }
    val logViewMeasurementMemory = remember(state) { LogViewMeasurementMemory() }
    val holidayArtClock = rememberHolidayArtClock(holiday, holidayArtFrame, holidayPaused)
    val holidayEffectsClock = rememberHolidayClock(
        running = holiday?.effects?.activeEffects?.any { it.moves } == true && !holidayPaused && LocalWindowInfo.current.isWindowFocused,
    )
    val platformDensity = LocalDensity.current
    val mainWindowSize = LocalWindowInfo.current.containerSize
    val voiceSettings = state.settings.voiceInput
    val voiceScope = rememberCoroutineScope()
    val voiceRuntime = remember(state, voiceSettings.recognitionEngine, voiceSettings.modelId) {
        VoiceInputControllerFactory.create(
            settings = { state.settings.voiceInput },
            modelsDirectory = DesktopStorage.voiceModelsDir(),
            scope = voiceScope,
        )
    }
    LaunchedEffect(voiceRuntime) {
        while (true) {
            if (voiceRuntime.engine == com.indagium.model.VoiceRecognitionEngine.WHISPER) {
                voiceRuntime.modelInstaller.requestVerification(voiceScope)
            }
            delay(5_000)
        }
    }
    val voiceCoordinator = remember(voiceRuntime) { VoiceInputSessionCoordinator(voiceRuntime.controller, voiceScope) }
    DisposableEffect(voiceCoordinator) { onDispose { voiceCoordinator.close() } }
    val voiceUi = remember(voiceRuntime, voiceCoordinator, voiceSettings) {
        VoiceInputUi(
            runtime = voiceRuntime,
            coordinator = voiceCoordinator,
            settings = voiceSettings,
            updateSettings = { updated -> state.updateSettings { it.copy(voiceInput = updated) } },
        )
    }
    val proofreadingService = remember { EnglishProofreadingService() }
    val ignoredProofreadingSuggestions = remember { mutableStateSetOf<String>() }
    DisposableEffect(proofreadingService) { onDispose { proofreadingService.close() } }
    val proofreadingScope = rememberCoroutineScope()
    val proofreadingSettings = state.settings.proofreading
    val vocabulary = remember(proofreadingSettings.vocabulary) { ProofreadingVocabularyCache(proofreadingSettings.vocabulary) }
    val proofreadingUi = remember(state, proofreadingService, proofreadingSettings, vocabulary) {
        ProofreadingUi(
            proofreadingService,
            proofreadingSettings,
            ignoredProofreadingSuggestions,
            sharedVocabulary = vocabulary,
        ) { word -> proofreadingScope.launch { state.addEditorVocabularyWord(word, vocabulary) } }
    }
    // The runtime revision is the single Compose invalidation source for active AI runs. App-level
    // dialogs (such as Add Annotation) sit outside the Notes/AI tiles, so they observe it here too.
    val aiRevision by state.aiSidebarRuntime.revision.collectAsState()

    @Suppress("UNUSED_VARIABLE")
    val observedAiRevision = aiRevision
    val interfaceScale = state.settings.interfaceScalePercent / 100f
    val scaledDensity = remember(platformDensity, interfaceScale) {
        Density(
            density = platformDensity.density * interfaceScale,
            // `sp` converts through both density and fontScale. Scaling density once makes text
            // and dp-based UI geometry grow by the same percentage while preserving the platform
            // accessibility font preference; multiplying fontScale too would scale text twice.
            fontScale = platformDensity.fontScale,
        )
    }
    val playStage = rememberPlayStage(
        holiday, holidayNow.hour, scaledDensity.density, state.settings.holiday.playSound, holidayPaused, holidayArtFrame, holidayLandingAreas,
        records = holiday?.theme?.pack?.let(state.settings.holiday.playRecords::get).orEmpty(),
        onRecord = { record -> holiday?.theme?.pack?.let { state.addPlayRecord(it, record) } },
    )
    val rootFocusRequester = remember { FocusRequester() }
    val chromeAnchors = remember { ChromeAnchors() }
    var editingTabGroup by remember { mutableStateOf<TabGroupEditorRequest?>(null) }
    var pendingPanelFocus by remember { mutableStateOf<KeyboardPanel?>(null) }
    var nextFilterSearchRequestNonce by remember { mutableStateOf(0L) }
    var pendingFilterSearchRequest by remember { mutableStateOf<FilterSearchRequest?>(null) }

    // Hoisted above the provider so focusable popups can reach it too (LocalFileDropTarget).
    val dropTarget = remember(state, window) {
        object : DragAndDropTarget {
            override fun onStarted(event: DragAndDropEvent) {
                raiseWindowForIncomingDrag(window)
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                val dropped = runCatching { localFilesFromDropData(event.dragData()) }
                    .getOrDefault(emptyList())
                if (dropped.isEmpty()) return false
                // Keep the pairing decision in AppState: opening a log publishes its tab
                // asynchronously, so attaching here would race it and bind the video to the
                // previously active tab instead.
                state.openDroppedFiles(dropped)
                return true
            }
        }
    }

    CompositionLocalProvider(
        LocalTheme provides theme,
        LocalHoliday provides holiday,
        LocalUiCorners provides uiCorners,
        LocalHolidayPaused provides holidayPaused,
        LocalHolidayExclusions provides holidayExclusions,
        LocalHolidayLandingAreas provides holidayLandingAreas,
        LocalHolidayArtFrame provides holidayArtFrame,
        LocalPlayStage provides playStage,
        LocalHolidayArtClock provides holidayArtClock,
        LocalLogViewMeasurementMemory provides logViewMeasurementMemory,
        LocalHolidayEffectClock provides holidayEffectsClock,
        LocalFontBase provides state.settings.fontSize,
        LocalUseMono provides state.settings.fontMono,
        LocalUiFontFamily provides state.settings.resolvedInterfaceFontFamily(),
        LocalLogFontFamily provides state.settings.resolvedLogFontFamily(),
        LocalRecordFieldNameStyle provides state.settings.recordFieldNameStyle(),
        LocalRecordValueAlignment provides state.settings.recordValueAlignment,
        LocalDensity provides scaledDensity,
        LocalContextMenuRepresentation provides IndagiumContextMenuRepresentation,
        LocalTextContextMenu provides IndagiumTextContextMenu,
        LocalMirrorOverlayAppState provides state,
        LocalFileDropTarget provides dropTarget,
        LocalVoiceInputUi provides voiceUi,
        LocalProofreadingUi provides proofreadingUi,
    ) {
        val tc = tc()
        val nativeMirrorOccluded = appHasNativeMirrorOccludingOverlay(state)
        DisposableEffect(state, nativeMirrorOccluded) {
            state.setEmbeddedMirrorGlobalOverlayOccluded("app-root-overlays", nativeMirrorOccluded)
            onDispose { state.setEmbeddedMirrorGlobalOverlayOccluded("app-root-overlays", false) }
        }
        // PERF-4: keyed on each tab's persistedSnapshot() (id/filename/sourcePath/filter/
        // annotations/showAnnMd/showUnfiltered/expanded/manualBlocks/archiveCandidate — exactly
        // what tabToken() serializes), not on state.tabs itself. state.tabs changes identity on
        // ANY tab field write, including session-only ones like `selected`/`analysis` that
        // tabToken() never persists — keying on the raw list meant every row click re-armed this
        // effect and, 400ms later, did a synchronous full-session serialize+write on the UI
        // thread. The .map { } preserves tab order, which is itself part of the persisted state
        // (tabs serialize in list order).
        LaunchedEffect(
            state.tabs.map { it.persistedSnapshot() },
            state.sharedNoteHosts.map { it.persistedSnapshot() },
            state.savedFilters,
            state.savedFilterFolders,
            state.settings,
            state.activeSavedFilterIds,
            state.filterDraftOriginIds,
            state.recentFiles,
            state.recentNotes,
            // User-observed correction: dragging a diagram tab to a new position in the strip
            // doesn't necessarily change state.tabs' own snapshot list (only its INTERLEAVING with
            // diagram tabs may have moved) — without this key, that reorder would only ever get
            // captured by the synchronous flush on quit (Main.kt's onCloseRequest), not this
            // debounced background save, unlike every other tab edit.
            state.tabOrder,
            state.tabGroups,
        ) {
            kotlinx.coroutines.delay(400)
            // Suppressed while any tab is actively tailing — a fast-growing logData would
            // otherwise keep rewriting the whole autosave.cache every ~400ms for the tailing
            // session's entire duration. stopTailing() explicitly autosaveNow()s once the tab
            // settles, so nothing is lost, just deferred.
            // autosaveInBackground (not autosaveNow): nothing here needs the write to complete
            // synchronously — Main.kt's onCloseRequest already flushes synchronously on exit, so
            // this path can debounce and run entirely off the UI thread instead.
            if (state.tabs.none { it.tailing }) state.autosaveInBackground()
        }
        LaunchedEffect(Unit) {
            runCatching { rootFocusRequester.requestFocus() }
        }
        LaunchedEffect(state) {
            state.startPendingRestoredTabLoads()
        }
        // Auto-opens the home tab whenever there is nothing else to show: start-up with nothing
        // restored, or the last tab/diagram just closed. Lives here, not inside AppState.init or
        // closeTabsById, deliberately — see ensureHomeTab's own KDoc for why. isLoading gates a
        // command-line file argument still being parsed, so home never flashes open underneath it.
        LaunchedEffect(state.tabs.isEmpty(), state.seq3Sessions.sessions.isEmpty(), state.testsTabOpen, state.isLoading) {
            state.ensureHomeTab()
        }
        val dc by dragCursorOverride
        Box(
            Modifier.fillMaxSize().background(tc.bg)
                .dragAndDropTarget(
                    shouldStartDragAndDrop = { event ->
                        runCatching { isFileDropData(event.dragData()) }.getOrDefault(false)
                    },
                    target = dropTarget,
                )
                .then(
                    if (dc != null) Modifier.pointerHoverIcon(
                        PointerIcon(dc!!),
                        overrideDescendants = true
                    ) else Modifier
                )
                .focusRequester(rootFocusRequester)
                .focusable()
                // Any mouse click anywhere hides the keyboard focus-visible outline; panel
                // focus shortcuts below turn it back on. Runs on the Initial pass so it fires
                // before the click's own focus side effects.
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
                    state.keyboardFocusVisible = false
                }
                // Bubble phase — see handleGlobalImagePaste's doc comment for why this one must
                // NOT join the onPreviewKeyEvent chain below.
                .onKeyEvent { ev -> handleGlobalImagePaste(ev, state) }
                .playInput(playStage) { !state.isLoading && !appHasNativeMirrorOccludingOverlay(state) }
                .onPreviewKeyEvent { ev ->
                    // Esc drops the fields picked in a record's tree (only when there are some, so every other Esc is untouched).
                    playStage.handleKey(ev) || state.handleRecordFieldEscape(ev) || handleGlobalKey(
                        ev = ev,
                        state = state,
                        onFocusPanel = { panel -> state.keyboardFocusVisible = true; pendingPanelFocus = panel },
                        onFocusFilterSearch = { scope ->
                            state.keyboardFocusVisible = true
                            // A maximized Original/Log tile is the user's explicit target for plain
                            // Ctrl/Cmd+F. Keep this override scoped to that chord: Ctrl/Cmd+Alt+F
                            // remains the existing explicit "Search all lines" shortcut.
                            if (scope != SearchScope.FILTERED || !state.openSearchInMaximizedLogView()) {
                                // Settings.ctrlFTarget (FIND_BAR by default) routes Ctrl/Cmd+F to the
                                // non-destructive in-view Find bar instead of focusing a filter input —
                                // see AppState.openSearch and ui/SearchBar.kt. TAGS/KEYWORD_REGEX (and
                                // the still-routable-but-not-selectable MESSAGE_RULE) fall through to
                                // exactly the pre-existing filter-focus path below. openUnfilteredOnCtrlF
                                // applies to BOTH branches now — it means "Ctrl+F reveals the Original
                                // split", independent of which of the two things Ctrl+F then does with
                                // that revealed panel. Ctrl/Cmd+Alt+F (scope UNFILTERED) is always the
                                // Find bar, whatever ctrlFTarget says: it exists to search all lines.
                                if (scope == SearchScope.UNFILTERED || state.settings.ctrlFTarget == CtrlFTarget.FIND_BAR) {
                                    // Single-tab mode only: ensureActiveTabUnfiltered operates on
                                    // activeTabId, and compare mode has no Original/Filtered split to
                                    // reveal in the first place (its left/right panels are two whole
                                    // separate tabs, not one tab's showUnfiltered flag) — the Find bar
                                    // still opens fine there via searchFocusTabId-aware targetTabId
                                    // below, just without this step.
                                    if (state.settings.openUnfilteredOnCtrlF && !state.compareMode) {
                                        state.ensureActiveTabUnfiltered()
                                    }
                                    // No pendingPanelFocus here (unlike the filter-focus branch below):
                                    // the Find bar isn't one of FileView's F6-roving panel targets, and
                                    // ui/SearchBar.kt's own LaunchedEffect(focusNonce) already requests
                                    // keyboard focus on the find field itself once AppState.openSearch
                                    // flips tab.search.active — routing through KeyboardPanel here too
                                    // would just race that effect for no benefit.
                                    //
                                    // In compare mode, activeTabId always names the left panel only —
                                    // searchFocusTabId (last panel to actually hold keyboard focus,
                                    // updated by both CompareView panels) is what lets this target
                                    // whichever of the two the user was actually in. Guarded to only
                                    // the two tabs compare mode currently shows so a stale value from a
                                    // previous compare session (or one whose tab has since closed) can
                                    // never silently open Find on some other, no-longer-visible tab;
                                    // single-tab mode always uses activeTab() regardless, since a plain
                                    // tab switch there doesn't necessarily refocus the log panel.
                                    val targetTabId = if (state.compareMode) {
                                        state.searchFocusTabId
                                            ?.takeIf { it == state.activeTabId || it == state.compareTabId }
                                            ?: state.activeTab()?.id
                                    } else {
                                        state.activeTab()?.id
                                    }
                                    targetTabId?.let { tabId ->
                                        if (scope == SearchScope.FILTERED) state.openSearch(tabId)
                                        else state.openSearch(tabId, scope)
                                    }
                                } else {
                                    if (state.settings.openUnfilteredOnCtrlF) state.ensureActiveTabUnfiltered()
                                    state.revealFilterTiles()
                                    pendingPanelFocus = KeyboardPanel.FILTERS
                                    state.activeTab()?.id?.let { tabId ->
                                        nextFilterSearchRequestNonce += 1
                                        pendingFilterSearchRequest = FilterSearchRequest(
                                            nonce = nextFilterSearchRequestNonce,
                                            tabId = tabId,
                                            target = state.settings.ctrlFTarget,
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
        ) {
            // The seasonal pack's picture and companion in the content area's bottom corners, behind everything: they show wherever the window
            // background does. Input-transparent. The faint wash over everything is below, with the effects overlay.
            HolidayArtsBehind()
            PlayBehind(playStage)
            HolidayEffectsOverlay(Modifier.fillMaxSize(), behindContent = true)
            // The visible "Loading file…" cover only appears once loading has been continuously true
            // for LOADING_OVERLAY_DELAY_MS, so a quick open (a small file from the New tab) never
            // flashes it. Input is blocked from the very start of loading by the transparent layer
            // below, so the grace period only defers the visuals.
            var showLoadingOverlay by remember { mutableStateOf(false) }
            // The effect decides on the value it is keyed on, never on a fresh read: a load that starts and ends between two
            // frames would otherwise raise the cover with no key change left to take it down again.
            val loading = state.isLoading
            LaunchedEffect(loading) {
                if (loading) {
                    kotlinx.coroutines.delay(LOADING_OVERLAY_DELAY_MS)
                    showLoadingOverlay = true
                } else {
                    showLoadingOverlay = false
                }
            }
            // The tab strip and the toolbar sit on the edges Settings › Tabs & toolbar chooses; everything else is the content.
            CompositionLocalProvider(LocalOpenTabGroupEditor provides { request -> editingTabGroup = request }) {
                ChromeScaffold(
                    state = state,
                    onReclaimFocus = { runCatching { rootFocusRequester.requestFocus() } },
                    anchors = chromeAnchors,
                ) {
                    Column(Modifier.fillMaxSize()) {
                        SessionReadOnlyBanner(state)
                        HeapPressureBanner(state, onReclaimFocus = { runCatching { rootFocusRequester.requestFocus() } })
                        val activeTab = state.activeTab()
                        val activeSurface = state.activeSurface ?: activeTab?.id?.let(ActiveSurface::Log)
                        // The content area. The loading cover lives inside it (not at the window root) so the
                        // tab bar stays visible while a file loads.
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when {
                                // The home tab (see AppState.ensureHomeTab) now opens itself the instant there
                                // is nothing else to show, so this only ever paints for the one frame between
                                // that condition becoming true and the LaunchedEffect below reacting to it —
                                // an empty Box, not the old static text, since the text would otherwise flash
                                // and immediately be replaced by the home tab.
                                state.tabs.isEmpty() && state.seq3Sessions.sessions.isEmpty() && !state.testsTabOpen ->
                                    Box(Modifier.fillMaxSize())

                                // The single AI test-suites workspace tab: like a diagram it owns the whole content area
                                // and no log tab. Its selection/search state lives in AppState.testsView, so leaving
                                // composition here (switching tabs) does not reset it.
                                activeSurface is ActiveSurface.Tests && state.testsTabOpen -> TestsWorkspace(state)

                                // Keyed on the session id — matching the log path's key(activeTab.id) just
                                // below — so Seq3Workspace's remembered viewport/scroll/focus state is fully
                                // per-session instead of leaking whatever the previously active diagram tab
                                // left behind (Part B task note, carried over from the v1/v2 surface it replaces).
                                activeSurface is ActiveSurface.Diagram3 -> key(activeSurface.sessionId) {
                                    Seq3Workspace(state, activeSurface.sessionId)
                                }
                                // Routed here (not inside FileView) so filter/notes/capture-strip chrome never
                                // mounts for the home tab — FileView's own isCaptureLauncher branches are gone
                                // (step 7), this is the only place that still knows about the home tab at all.
                                activeTab != null && activeTab.isCaptureLauncher -> key(activeTab.id) {
                                    HomeScreen(
                                        state = state,
                                        tab = activeTab,
                                        onReclaimFocus = { runCatching { rootFocusRequester.requestFocus() } },
                                    )
                                }
                                state.compareMode -> CompareView(
                                    state = state,
                                    requestedPanelFocus = pendingPanelFocus,
                                    filterSearchRequest = pendingFilterSearchRequest,
                                    onFilterSearchRequestConsumed = { request ->
                                        pendingFilterSearchRequest = consumeFilterSearchRequest(pendingFilterSearchRequest, request)
                                    },
                                    onPanelFocusConsumed = { pendingPanelFocus = null },
                                )
                                activeTab != null -> key(activeTab.id) {
                                    FileView(
                                        state = state,
                                        tab = activeTab,
                                        requestedPanelFocus = pendingPanelFocus,
                                        filterSearchRequest = pendingFilterSearchRequest,
                                        onFilterSearchRequestConsumed = { request ->
                                            pendingFilterSearchRequest = consumeFilterSearchRequest(pendingFilterSearchRequest, request)
                                        },
                                        onPanelFocusConsumed = { pendingPanelFocus = null },
                                    )
                                }
                            }
                            if (showLoadingOverlay) {
                                Box(
                                    Modifier.fillMaxSize().background(loadingOverlayBackground(tc)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        AppText("Loading file…", color = tc.ts, fontSize = 14.sp)
                                        Spacer(Modifier.height(12.dp))
                                        IndeterminateLoadingLine(Modifier.width(180.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // This belongs above FileView's active-tab key: a detached mirror owns the one native
            // Canvas while the user moves through other tabs or hides the sidebar.
            DetachedEmbeddedMirrorWindows(state)

            // The seasonal pack's faint wash of its corner arts, then its bats, embers and lightning: over the content, under the loading blocker
            // and dialogs, and input-transparent. Deliberately not embedded-mirror occluders, so a native mirror surface stays above them.
            HolidayArtsWash()
            PlayFront(playStage)
            HolidayEffectsOverlay(Modifier.fillMaxSize())

            // ── Loading input block ───────────────────────────────────
            // Transparent, over the tab bar and the content alike, for the whole of isLoading
            // (including the grace period before the cover above is drawn): pointer input stays
            // blocked while a file loads, only the visuals are deferred and kept off the tab bar.
            if (state.isLoading) {
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    },
                )
            }

            // ── Stuck-loading watchdog ─────────────────────────────────
            // A load that never finishes (a genuine hang, not just a big file) otherwise leaves
            // no way back into the app short of force-quitting — this surfaces after a long
            // stretch of continuous isLoading and offers real escape hatches instead. This can
            // only catch hangs in BACKGROUND work that's still reporting isLoading=true but never
            // completing; it can't do anything for the UI thread itself being blocked (nothing
            // running on that same thread could), which is a separate class of bug fixed instead
            // by making sure the UI thread is never handed blocking work in the first place (see
            // AppState.applyControlServerState's ioScope move).
            var stuckPromptSnoozeCount by remember { mutableStateOf(0) }
            var showStuckPrompt by remember { mutableStateOf(false) }
            LaunchedEffect(state.isLoading, stuckPromptSnoozeCount) {
                showStuckPrompt = false
                if (state.isLoading) {
                    kotlinx.coroutines.delay(STUCK_LOADING_PROMPT_DELAY_MS)
                    if (state.isLoading) showStuckPrompt = true
                }
            }
            if (showStuckPrompt) {
                StuckLoadingDialog(
                    status = state.loadingStatus,
                    onCancelLoading = { state.cancelAllLoads(); showStuckPrompt = false },
                    onCloseAllTabs = { state.closeAllTabs(); showStuckPrompt = false },
                    onClearCache = { state.requestClearCache(); showStuckPrompt = false },
                    onKeepWaiting = { showStuckPrompt = false; stuckPromptSnoozeCount++ },
                )
            }

            // ── Context menu ──────────────────────────────────────────
            state.ctx?.let { ctx ->
                val ctxTab = state.tab(ctx.tabId)
                val entry = ctxTab?.rmap?.get(ctx.entryId)
                // Transparent backdrop — no indication (shadow) added
                BoxWithConstraints(
                    Modifier.fillMaxSize().clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = { state.ctx = null },
                    )
                ) {
                    if (entry != null) {
                        // panelSelectedIds is non-empty when the right-click came from a panel
                        // with its own local selection (e.g. the "Original" unfiltered panel).
                        val selectedIds = ctx.panelSelectedIds.ifEmpty { ctxTab.selected }
                        val annotationIds = ctx.annotationCapture?.rows?.map { it.id } ?: selectedIds.sorted().ifEmpty { listOf(ctx.entryId) }
                        val selCount = selectedIds.size
                        val ctxCapabilities = state.logCapabilitiesForTab(ctxTab)
                        val foldingStatus = ctxCapabilities[LogCapability.MANUAL_FOLDING]
                        val canUseManualFolding = foldingStatus?.availability != CapabilityAvailability.UNAVAILABLE
                        // manualCollapseAvailability re-derives a range (and re-scans every existing
                        // manual block) each call — remember it per menu-open so unrelated
                        // recompositions of this scope (e.g. AI sidebar state ticking) don't re-pay
                        // that cost. Keyed on ctxTab + entryId + selectedIds so a genuine change to
                        // any of those (new manual block, selection edited from another panel while
                        // the menu is open) still recomputes.
                        val canCollapseToStart = remember(ctxTab, ctx.entryId, canUseManualFolding) {
                            canUseManualFolding &&
                                manualCollapseAvailability(ctxTab, ctx.entryId, ManualCollapseDirection.TO_START) ==
                                ManualCollapseAvailability.AVAILABLE
                        }
                        val canCollapseToEnd = remember(ctxTab, ctx.entryId, canUseManualFolding) {
                            canUseManualFolding &&
                                manualCollapseAvailability(ctxTab, ctx.entryId, ManualCollapseDirection.TO_END) ==
                                ManualCollapseAvailability.AVAILABLE
                        }
                        val canCollapseSelection = remember(ctxTab, ctx.entryId, selectedIds, canUseManualFolding) {
                            canUseManualFolding && selectedIds.size > 1 &&
                                manualCollapseAvailability(
                                    ctxTab,
                                    selectedIds.minOrNull() ?: ctx.entryId,
                                    ManualCollapseDirection.RANGE,
                                    selectedIds.maxOrNull(),
                                ) == ManualCollapseAvailability.AVAILABLE
                        }
                        // Keep the grouped action rows wide enough for three equal-width
                        // buttons, including the longest Highlight/Selected labels.
                        val menuWidth = 276.dp
                        // Tid map — resolved once here (not inline in the buildList below) since
                        // both the height estimate and the entries themselves need to agree on
                        // exactly the same "is a map active, does it match this row" facts.
                        val activeTidMap = ctxTab.tidMap
                        val tidMapTargetHere = TidMapTarget(entry.pid, entry.tid)
                        val processMapStatus = ctxCapabilities[LogCapability.PROCESS_MAP]
                        val canUseProcessMap = processMapStatus?.availability != CapabilityAvailability.UNAVAILABLE
                        val processNamesStatus = ctxCapabilities[LogCapability.PROCESS_NAMES]
                        val canUseProcessNames = processNamesStatus?.availability != CapabilityAvailability.UNAVAILABLE
                        // Same availability rules the merged "Process" block itself computes below
                        // (run{} block, before the CtxMenuEntry.ProcessActions add()) — duplicated
                        // here, like every other conditional block's height cost, so the height
                        // estimate and the entries agree on exactly the same facts.
                        val hasShowMapAction = canUseProcessMap && entry.pid > 0 && activeTidMap?.target?.pid != tidMapTargetHere.pid
                        val hasHideMapAction = canUseProcessMap && activeTidMap != null
                        val hasNameAction = canUseProcessNames && ctxTab.analysis.processNames[entry.pid] != null
                        // Estimate full menu height from items that will actually render:
                        //   header(37) + divider(9) + preview(63) + 1 item(32) + divider(9)
                        //   + labeled row-block(64) [sequence actions] + 1 item(32) [Add as sequence]
                        //   + 1 item(32) [Sequence diagram] + divider(9)
                        //   + 2 items(64) [collapse-to-start/end]
                        //   + divider(9) + 2 items(64) [hide/show] + divider(9) + 1 row(32) [tags] = 490
                        // Selection text adds a preview extension line(15) on top of that. The merged
                        // "Process" block (CtxProcessActions — tid map + process name, formerly two
                        // separate blocks) is a fixed-shape header+one-row+divider costing 73, same as
                        // every other single-row block below, for 1 or 2 buttons (CtxActionSlot's
                        // fixed-width slots hold at most 2 per row — see that composable's own doc).
                        // The only way to reach a 3rd button is both map actions AND the name action
                        // all being available at once, which wraps that 3rd button onto its own
                        // second row, costing +28 on top — mirrors this same block's own pre-merge
                        // two-row shape.
                        val hasProcessBlock = hasShowMapAction || hasHideMapAction || hasNameAction
                        val hasProcessSecondRow = hasShowMapAction && hasHideMapAction && hasNameAction
                        // This estimate only decides where the menu is anchored, but an
                        // under-estimate lets it open off-screen. The "sequence actions" row (Start /
                        // Async start / End — CtxSequenceActions in Components.kt) replaced what used
                        // to be a single 32dp "Set sequence ▶" flyout row with a taller, always-visible
                        // labeled row-block (header + one row of buttons, same 64dp shape as the Tag
                        // and Collapse blocks below), now folded into the 490 base above. Whether a
                        // sequence start is pending only toggles its "End" button between
                        // enabled/disabled — the block renders the same three buttons and the same
                        // height either way, so (unlike hasProcessBlock/hasProcessSecondRow) no
                        // separate pendingSequenceStart term is needed here.
                        // Fields picked (or text-selected) in this row's record tree: the menu can add them too.
                        val fieldsEntry = state.recordFieldsMenuEntry(ctx.tabId, ctx.entryId)
                        val inspectable = entry.hasRecordDetails()
                        val identityAction = ctxTab.componentActionName()
                        val hasIdentityAction = entry.contextFilterIdentity(ctxTab.logFormat) != null &&
                            ctxTab.canUseProfileCapability(LogCapability.COMPONENT_FILTER, ctxCapabilities)
                        val canRemoveHighlight = state.canRemoveHlFromCtx(ctx)
                        val estimatedMenuHeight = (490 +
                            (if (ctx.selText.isNotBlank()) 15 else 0) +
                            (if (hasProcessBlock) 73 else 0) +
                            (if (hasProcessSecondRow) 28 else 0) +
                            // Video block: 2 Action rows (32 each) + a trailing divider (9).
                            (if (ctxTab.attachedVideo != null) 73 else 0) +
                            (if (inspectable) 32 else 0) - (if (hasIdentityAction) 0 else 100) +
                            (if (fieldsEntry != null) 32 else 0) +
                            (if (canRemoveHighlight) 32 else 0) +
                            (if (state.settings.sourceFolders.isNotEmpty()) 76 else 0)).dp
                        val menuScroll = rememberScrollState()
                        val x = ctx.x.dp.coerceIn(8.dp, (maxWidth - menuWidth - 8.dp).coerceAtLeast(8.dp))
                        val y = ctx.y.dp.coerceIn(8.dp, (maxHeight - estimatedMenuHeight - 8.dp).coerceAtLeast(8.dp))
                        // Not enough room for the submenu to the right of the whole menu — open it
                        // to the left instead (see CtxItemWithSubmenu's preferLeft).
                        val submenuOpensLeft = (x + menuWidth + CTX_SUBMENU_WIDTH) > maxWidth

                        val ruleVariants = state.messageRuleVariantsFromCtx()
                        // Resolved once per menu open (cheap — indexed lookup) rather than per
                        // item, so both the enabled/disabled source actions below and their
                        // onClick agree on the same match list.
                        val sourceLookupStatus = ctxCapabilities[LogCapability.SOURCE_LOOKUP]
                        val canUseSourceLookup = sourceLookupStatus?.availability != CapabilityAvailability.UNAVAILABLE
                        val srcMatches = if (state.settings.sourceFolders.isEmpty() || !canUseSourceLookup) {
                            emptyList()
                        } else {
                            state.sourceIndexManager.resolveForLine(ctx.tabId, ctx.entryId)
                        }
                        val menuEntries = buildList<CtxMenuEntry> {
                            add(
                                CtxMenuEntry.ActionHeader(
                                    if (annotationIds.size > 1) "Add annotation for ${annotationIds.size} lines" else "Add annotation",
                                ) {
                                    state.requestAddAnn(
                                        ctx.tabId,
                                        annotationIds,
                                        ctx.annotationCapture,
                                    )
                                },
                            )
                            fieldsEntry?.let { add(it) }
                            add(CtxMenuEntry.Divider)
                            add(CtxMenuEntry.Preview)
                            // Block order: selection, hide/show, tags, sequence, collapse.
                            run {
                                val selectionIds = if (selCount > 1) selectedIds.toSortedSet().toList() else listOf(ctx.entryId)
                                add(
                                    CtxMenuEntry.SelectionActions(
                                        onAskAi = { state.requestAiContext(ctx.tabId, selectionIds) },
                                        onCopy = {
                                            if (selCount > 1) {
                                                state.copySelectedLines(ctx.tabId, selectionIds.toSet())
                                            } else {
                                                state.copySelectedLines(ctx.tabId, setOf(entry.id))
                                            }
                                            state.ctx = null
                                        },
                                        onHighlight = { state.addHlFromCtx() },
                                        onHighlightColor = { color -> state.addHlFromCtx(color) },
                                        highlightAutoColor = state.nextAvailableHighlighterColor(ctx.tabId),
                                        preferPickerLeft = submenuOpensLeft,
                                    ),
                                )
                                if (canRemoveHighlight) {
                                    add(CtxMenuEntry.Action(Icons.Outlined.Block, "Remove highlight") { state.removeHlFromCtx() })
                                }
                                add(CtxMenuEntry.Divider)
                            }
                            add(
                                CtxMenuEntry.ActionWithSubmenu(
                                    Icons.Outlined.VisibilityOff,
                                    "Hide messages like this",
                                    onClick = { state.hideMessagesLikeCtx() },
                                    submenu = ruleVariants.map { v -> CtxSubmenuOption(v.label) { state.hideMessagesLikeVariant(v) } },
                                ),
                            )
                            add(
                                CtxMenuEntry.ActionWithSubmenu(
                                    Icons.Outlined.Visibility,
                                    "Show messages like this",
                                    onClick = { state.showOnlyMessagesLikeCtx() },
                                    submenu = ruleVariants.map { v -> CtxSubmenuOption(v.label) { state.showOnlyMessagesLikeVariant(v) } },
                                ),
                            )
                            if (hasIdentityAction) {
                                add(CtxMenuEntry.Divider)
                                add(
                                    CtxMenuEntry.TagActions(
                                        label = identityAction,
                                        onInclude = { state.addTagFilterFromCtx() },
                                        onExclude = { state.addExcludeTagFromCtx() },
                                        onHighlight = { state.addHlTagFromCtx() },
                                        onHighlightColor = { color -> state.addHlTagFromCtx(color) },
                                        highlightAutoColor = state.nextAvailableHighlighterColor(ctx.tabId),
                                        preferPickerLeft = submenuOpensLeft,
                                    ),
                                )
                                add(
                                    CtxMenuEntry.Action(Icons.Outlined.FormatColorFill, "Highlight lines with this ${identityAction.lowercase()}") {
                                        state.addHlTagFromCtx(wholeLine = true)
                                    },
                                )
                            }
                            add(CtxMenuEntry.Divider)
                            // Sequence actions — own block, "Add as sequence" pulled out of the
                            // highlight block above to sit next to the rest of the sequence
                            // workflow instead of next to an unrelated highlight toggle.
                            run {
                                // Inline segmented row (matching the "Tag" and "Collapse" blocks
                                // above — CtxSequenceActions/CtxCollapseActions in Components.kt)
                                // instead of a "Set sequence ▶" flyout: Start / Async start / End,
                                // in that order, all always visible. "Async start" pins the
                                // resulting sequence to this entry's thread (tid) so two interleaved
                                // runs of the same start/end pattern from different threads don't
                                // merge into one crossing group. "End" is only actionable while a
                                // start is actually pending — shown but disabled (not omitted)
                                // otherwise, so the option is visibly unavailable rather than
                                // silently doing nothing (CLAUDE.md's enabled-vs-active rule).
                                add(
                                    CtxMenuEntry.SequenceActions(
                                        onStart = { state.setSequenceStartFromCtx() },
                                        onAsyncStart = { state.setAsyncSequenceStartFromCtx() },
                                        onEnd = state.pendingSequenceStart?.let { { state.completeSequenceEndFromCtx() } },
                                    ),
                                )
                                add(
                                    CtxMenuEntry.ActionWithSubmenu(
                                        Icons.Outlined.Layers,
                                        "Add as sequence",
                                        onClick = { state.addSeqFromCtx() },
                                        submenu = ruleVariants.map { v -> CtxSubmenuOption(v.label) { state.addSequenceVariant(v) } },
                                    ),
                                )
                                add(
                                    CtxMenuEntry.Action(Icons.Outlined.Schema, "Sequence diagram…") {
                                        state.ctx = null
                                        state.seq3Sessions.begin(ctx.tabId, selectedIds.toSet())
                                    },
                                )
                                // Only for rows that carry parsed fields or a raw record (profile formats), never Logcat.
                                if (inspectable) {
                                    add(
                                        CtxMenuEntry.Action(Icons.Outlined.Info, "Record details…") {
                                            state.ctx = null
                                            state.recordDetailsEntry = entry
                                        },
                                    )
                                }
                                add(CtxMenuEntry.Divider)
                            }
                            // Collapse actions — own block. Every entry is conditional on
                            // availability, so the divider after is guarded on at least one
                            // having rendered (an empty block would otherwise leave two dividers
                            // back to back with nothing between them, here right before Copy).
                            run {
                                val hasCollapseAction = canCollapseSelection || canCollapseToStart || canCollapseToEnd
                                if (hasCollapseAction) {
                                    add(
                                        CtxMenuEntry.CollapseActions(
                                            onToStart = canCollapseToStart.takeIf { it }?.let { { state.collapseToStartFromCtx() } },
                                            onToEnd = canCollapseToEnd.takeIf { it }?.let { { state.collapseToEndFromCtx() } },
                                            onSelected = canCollapseSelection.takeIf { it }?.let {
                                                { state.collapseSelectedLinesFromCtx(ctx.tabId, selectedIds) }
                                            },
                                        ),
                                    )
                                }
                                if (hasCollapseAction) add(CtxMenuEntry.Divider)
                            }
                            // Process (tid map + process name, merged) — one Collapse-shaped block
                            // ("Process" header + up to two rows of Ghost buttons: Show/Hide map,
                            // Show/Hide name), inserted here (after Collapse, before Source) per the
                            // approved design. These used to be two adjacent blocks — "Threads" and
                            // "Process name" — for the same process; merged into one section since a
                            // user right-clicking one row has no reason to read two headers naming
                            // the same process back to back (see CtxProcessActions' own doc).
                            //
                            // Map: Hide is offered whenever a map is active, from ANY row — not just
                            // the row it was originally opened for — since requiring the user to find
                            // their way back to that exact row before they could close it was a real
                            // dead end (the row can easily have scrolled out of view). Show is
                            // offered whenever the right-clicked row's pid differs from the currently
                            // active target's (including when nothing is active), so switching to a
                            // new process's map never requires closing the old one first —
                            // RAW-fallback rows carry no real pid at all (LogParser.kt's RAW-fallback
                            // branch never populates one, defaulting to 0), so a "map" of a fake
                            // shared pid=0 across unrelated lines would be actively misleading, and
                            // Show is omitted rather than disabled (same null-to-omit convention
                            // CollapseActions itself uses).
                            //
                            // Name: offered only when this row's OWN pid resolves to a known name;
                            // Show/Hide always switch THIS TAB's processNameMode to MANUAL (see
                            // AppState.showProcessNameForPid/hideProcessNameForPid's own doc) — this
                            // control is fundamentally a MANUAL-mode picker, so invoking it from OFF
                            // or ALL must switch into the mode where the pick actually matters.
                            //
                            // The whole block (and its header) is omitted when NONE of the four
                            // actions apply — same "an empty header with no buttons under it must
                            // not render" rule the pre-merge Threads block already followed for a
                            // pid-less row with no map active.
                            run {
                                val onShowMap = (canUseProcessMap && activeTidMap?.target?.pid != tidMapTargetHere.pid)
                                    .takeIf { it && entry.pid > 0 }
                                    ?.let { { state.toggleTidMap(ctx.tabId, entry.pid, entry.tid); state.ctx = null } }
                                val onHideMap = activeTidMap?.takeIf { canUseProcessMap }
                                    ?.let { { state.closeTidMap(ctx.tabId); state.ctx = null } }
                                val processName = ctxTab.analysis.processNames[entry.pid].takeIf { canUseProcessNames }
                                val currentlyShown = when (ctxTab.processNameMode) {
                                    ProcessNameMode.OFF -> false
                                    ProcessNameMode.ALL -> true
                                    ProcessNameMode.MANUAL -> entry.pid in ctxTab.manualProcessNamePicks
                                }
                                val onShowName = (processName != null && !currentlyShown)
                                    .takeIf { it }
                                    ?.let { { state.showProcessNameForPid(ctxTab.id, entry.pid); state.ctx = null } }
                                val onHideName = (processName != null && currentlyShown)
                                    .takeIf { it }
                                    ?.let { { state.hideProcessNameForPid(ctxTab.id, entry.pid); state.ctx = null } }
                                if (onShowMap != null || onHideMap != null || onShowName != null || onHideName != null) {
                                    // The header names THIS row's own resolved process when known —
                                    // matching the Show/Hide name buttons exactly, and matching the
                                    // map buttons too in the common case where they act on the same
                                    // process. Only when this row's own name is unknown does it fall
                                    // back to whichever process the map buttons actually act on
                                    // (labelTarget: the ACTIVE map's own target when one is open,
                                    // since Hide always closes THAT map even from an unrelated row —
                                    // same fallback the pre-merge Threads block already used).
                                    val labelTarget = activeTidMap?.target ?: tidMapTargetHere
                                    val processLabel = processName ?: tidMapProcessLabel(labelTarget, ctxTab.analysis.processNames)
                                    add(
                                        CtxMenuEntry.ProcessActions(
                                            onShowMap = onShowMap, onHideMap = onHideMap,
                                            onShowName = onShowName, onHideName = onHideName,
                                            processLabel = processLabel,
                                        ),
                                    )
                                    add(CtxMenuEntry.Divider)
                                }
                            }
                            // Only offered when this tab has a video attached at all; see videoLinkMenuEntry for what it shows.
                            if (ctxTab.attachedVideo != null) {
                                add(videoLinkMenuEntry(state, ctxTab, entry.id, ctxCapabilities[LogCapability.VIDEO_LINKING]))
                                add(CtxMenuEntry.Divider)
                            }
                            // Only offered once source folders are configured; if they are but this
                            // particular line has no resolved call site, the actions still render
                            // disabled rather than disappearing.
                            if (state.settings.sourceFolders.isNotEmpty()) {
                                if (!canUseSourceLookup) {
                                    add(
                                        CtxMenuEntry.Action(
                                            Icons.Outlined.Visibility,
                                            "Source lookup unavailable: ${sourceLookupStatus?.reason ?: "No source resolver is configured."}",
                                            enabled = false,
                                        ) {},
                                    )
                                } else {
                                    val sourceActionEnabled = srcMatches.isNotEmpty() && selCount <= 1
                                    add(
                                        CtxMenuEntry.SourceActions(
                                            // Both actions resolve a single line (ctx.entryId) regardless of
                                            // selection — with multiple lines selected there's no single call
                                            // site to show/open, so disable rather than silently acting on
                                            // just the right-clicked row.
                                            enabled = sourceActionEnabled,
                                            onShowCode = {
                                                if (sourceActionEnabled) {
                                                    state.sourceCodeView = SourceCodeView(srcMatches)
                                                    state.ctx = null
                                                }
                                            },
                                            onOpenFile = {
                                                if (sourceActionEnabled) {
                                                    srcMatches.firstOrNull()?.let { match ->
                                                        state.openInEditor(match.site.filePath, match.site.callLine)
                                                        state.ctx = null
                                                    }
                                                }
                                            },
                                        ),
                                    )
                                    if (!sourceActionEnabled) {
                                        add(
                                            CtxMenuEntry.Action(
                                                Icons.Outlined.Visibility,
                                                if (srcMatches.isEmpty()) "No indexed source match for this row."
                                                else "Select one row to use source lookup.",
                                                enabled = false,
                                            ) {},
                                        )
                                    }
                                }
                            }
                        }.withoutTrailingDividers()
                        val selectableEntries = menuEntries.filter {
                            it is CtxMenuEntry.ActionHeader || it is CtxMenuEntry.Action ||
                                it is CtxMenuEntry.TagActions || it is CtxMenuEntry.CollapseActions ||
                                it is CtxMenuEntry.SequenceActions ||
                                it is CtxMenuEntry.ProcessActions ||
                                it is CtxMenuEntry.VideoActions ||
                                it is CtxMenuEntry.SelectionActions || it is CtxMenuEntry.SourceActions ||
                                it is CtxMenuEntry.ActionWithSubmenu
                        }
                        var selectedIdx by remember(ctx) { mutableStateOf(0) }
                        val selectedEntry = selectableEntries.getOrNull(selectedIdx)
                        val menuFr = remember(ctx) { FocusRequester() }
                        LaunchedEffect(ctx) { runCatching { menuFr.requestFocus() } }

                        // Position is already in dp (converted from px in LogRow)
                        Box(
                            Modifier
                                .offset(x = x, y = y)
                                .shadow(8.dp, RoundedCornerShape(7.dp))
                                .background(tc.p, RoundedCornerShape(7.dp))
                                .border(1.dp, tc.br, RoundedCornerShape(7.dp))
                                .width(menuWidth)
                                .heightIn(max = (maxHeight - y - 8.dp).coerceAtLeast(160.dp))
                                .focusRequester(menuFr)
                                .focusable()
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (ev.key) {
                                        Key.DirectionDown -> {
                                            selectedIdx = (selectedIdx + 1).mod(selectableEntries.size.coerceAtLeast(1))
                                            true
                                        }
                                        Key.DirectionUp -> {
                                            selectedIdx = (selectedIdx - 1).mod(selectableEntries.size.coerceAtLeast(1))
                                            true
                                        }
                                        Key.Enter, Key.NumPadEnter -> {
                                            selectedEntry?.let {
                                                when (it) {
                                                    is CtxMenuEntry.ActionHeader -> it.onClick()
                                                    is CtxMenuEntry.Action -> it.onClick()
                                                    is CtxMenuEntry.TagActions -> it.onInclude()
                                                    is CtxMenuEntry.CollapseActions -> it.onToStart?.invoke()
                                                    is CtxMenuEntry.SequenceActions -> it.onStart()
                                                    is CtxMenuEntry.ProcessActions ->
                                                        it.onShowMap?.invoke() ?: it.onHideMap?.invoke()
                                                            ?: it.onShowName?.invoke() ?: it.onHideName?.invoke()
                                                    is CtxMenuEntry.VideoActions -> it.onLink()
                                                    is CtxMenuEntry.SelectionActions -> it.onAskAi()
                                                    is CtxMenuEntry.SourceActions -> it.onShowCode()
                                                    is CtxMenuEntry.ActionWithSubmenu -> it.onClick()
                                                    else -> {}
                                                }
                                            }
                                            true
                                        }
                                        Key.Escape -> { state.ctx = null; true }
                                        else -> false
                                    }
                                },
                        ) {
                            ScrollColumnWithBar(state = menuScroll) {
                                menuEntries.forEach { e ->
                                    when (e) {
                                        is CtxMenuEntry.ActionHeader -> {
                                            HoverBox(
                                                modifier = Modifier.fillMaxWidth(),
                                                baseBg = tc.p2,
                                                forceHover = e === selectedEntry,
                                                onClick = e.onClick,
                                            ) {
                                                Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                                    AppText(e.label, color = tc.ac, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                                }
                                            }
                                        }
                                        is CtxMenuEntry.Action ->
                                            CtxItem(e.icon, e.label, highlighted = e === selectedEntry, enabled = e.enabled, onClick = e.onClick)
                                        is CtxMenuEntry.TagActions ->
                                            CtxTagActions(
                                                label = e.label,
                                                highlighted = e === selectedEntry,
                                                onInclude = e.onInclude,
                                                onExclude = e.onExclude,
                                                onHighlight = e.onHighlight,
                                                onHighlightColor = e.onHighlightColor,
                                                highlightAutoColor = e.highlightAutoColor,
                                                preferPickerLeft = e.preferPickerLeft,
                                                customColors = customHighlightColors(state.settings.highlighterCustomColors),
                                                onDeleteCustomColor = { color ->
                                                    state.updateSettings { settings ->
                                                        settings.copy(
                                                            highlighterCustomColors = settings.highlighterCustomColors.filterNot {
                                                                parseHighlightHex(it) == color
                                                            },
                                                        )
                                                    }
                                                },
                                                paletteColumns = state.settings.highlighterPaletteColumns,
                                                onPaletteColumnsChange = { columns ->
                                                    state.updateSettings { it.copy(highlighterPaletteColumns = if (columns >= 10) 10 else 5) }
                                                },
                                            )
                                        is CtxMenuEntry.CollapseActions ->
                                            CtxCollapseActions(
                                                highlighted = e === selectedEntry,
                                                onToStart = e.onToStart,
                                                onToEnd = e.onToEnd,
                                                onSelected = e.onSelected,
                                            )
                                        is CtxMenuEntry.SequenceActions ->
                                            CtxSequenceActions(
                                                highlighted = e === selectedEntry,
                                                onStart = e.onStart,
                                                onAsyncStart = e.onAsyncStart,
                                                onEnd = e.onEnd,
                                            )
                                        is CtxMenuEntry.ProcessActions ->
                                            CtxProcessActions(
                                                highlighted = e === selectedEntry,
                                                onShowMap = e.onShowMap,
                                                onHideMap = e.onHideMap,
                                                onShowName = e.onShowName,
                                                onHideName = e.onHideName,
                                                processLabel = e.processLabel,
                                            )
                                        is CtxMenuEntry.VideoActions ->
                                            CtxVideoActions(
                                                highlighted = e === selectedEntry,
                                                linkLabel = e.linkLabel,
                                                onLink = e.onLink,
                                                showEnabled = e.showEnabled,
                                                onShow = e.onShow,
                                            )
                                        is CtxMenuEntry.SelectionActions ->
                                            CtxSelectionActions(
                                                highlighted = e === selectedEntry,
                                                onAskAi = e.onAskAi,
                                                onCopy = e.onCopy,
                                                onHighlight = e.onHighlight,
                                                onHighlightColor = e.onHighlightColor,
                                                highlightAutoColor = e.highlightAutoColor,
                                                preferPickerLeft = e.preferPickerLeft,
                                                customColors = customHighlightColors(state.settings.highlighterCustomColors),
                                                onDeleteCustomColor = { color ->
                                                    state.updateSettings { settings ->
                                                        settings.copy(
                                                            highlighterCustomColors = settings.highlighterCustomColors.filterNot {
                                                                parseHighlightHex(it) == color
                                                            },
                                                        )
                                                    }
                                                },
                                                paletteColumns = state.settings.highlighterPaletteColumns,
                                                onPaletteColumnsChange = { columns ->
                                                    state.updateSettings { it.copy(highlighterPaletteColumns = if (columns >= 10) 10 else 5) }
                                                },
                                            )
                                        is CtxMenuEntry.SourceActions ->
                                            CtxSourceActions(
                                                highlighted = e === selectedEntry,
                                                enabled = e.enabled,
                                                onShowCode = e.onShowCode,
                                                onOpenFile = e.onOpenFile,
                                            )
                                        is CtxMenuEntry.ActionWithSubmenu ->
                                            CtxItemWithSubmenu(
                                                e.icon, e.label, e.submenu,
                                                highlighted = e === selectedEntry,
                                                preferLeft = submenuOpensLeft,
                                                onClick = e.onClick,
                                            )
                                        CtxMenuEntry.Divider -> CtxDivider()
                                        CtxMenuEntry.Preview -> Column(
                                            Modifier.fillMaxWidth()
                                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                                .background(tc.p2, CORNER_MD)
                                                .border(BorderStroke(0.5.dp, tc.br.copy(alpha = 0.5f)), CORNER_MD)
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                        ) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                LevelBadge(entry.level)
                                                AppText(
                                                    entry.tag, color = tc.td, fontSize = 10.sp, fontFamily = MONO,
                                                    modifier = Modifier.weight(1f), overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Spacer(Modifier.height(2.dp))
                                            AppText(
                                                entry.msg,
                                                color = tc.ts,
                                                fontSize = 10.sp,
                                                fontFamily = MONO,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (ctx.selText.isNotBlank()) {
                                                Spacer(Modifier.height(2.dp))
                                                AppText("Selected: \"${ctx.selText}\"", color = tc.ac, fontSize = 9.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── Tab context menu ───────────────────────────────────────
            state.tabCtx?.let { tctx ->
                val ttab = state.tab(tctx.tabId)
                if (ttab != null) {
                    BoxWithConstraints(
                        Modifier.fillMaxSize().clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                            onClick = { state.tabCtx = null },
                        ),
                    ) {
                        // Keep this action for plain-file source tabs, including profiles and
                        // encodings that cannot tail; AppState supplies the current capability and
                        // reason. Archive entries and merged tabs have no watchable source path.
                        // Capture tabs are omitted because their recording owns the live updates.
                        val tabCapabilities = state.logCapabilitiesForTab(ttab)
                        val tailStatus = tabCapabilities[LogCapability.INCREMENTAL_TAIL]
                        val hasPlainFileSource = ttab.captureSessionId == null && ttab.plainFilePath() != null
                        val showTailAction = ttab.captureSessionId == null && (ttab.tailing || hasPlainFileSource)
                        val canUseTail = ttab.tailing || tailStatus?.availability != CapabilityAvailability.UNAVAILABLE
                        val splitStatus = tabCapabilities[LogCapability.RECORD_SPLIT]
                        val hasSplitSource = remember(ttab.sourcePath, ttab.archiveCandidate) {
                            ttab.archiveCandidate != null || (ttab.archiveSource()?.archive ?: ttab.sourcePath?.let(::File))?.isFile == true
                        }
                        val showSplitAction = ttab.sourcePath != null && hasSplitSource
                        val canUseSplit = splitStatus?.availability != CapabilityAvailability.UNAVAILABLE
                        val groupRef = TabRef.Log(ttab.id)
                        val hasGroupActions = !ttab.isCaptureLauncher
                        val groupActionHeight = if (!hasGroupActions) {
                            0
                        } else {
                            42 + (if (state.tabGroups.isNotEmpty()) 42 else 0) + (if (state.tabGroupOf(groupRef) != null) 42 else 0)
                        }
                        val menuWidth = 200.dp
                        val estimatedMenuHeight = (268 + (if (!ttab.isCaptureLauncher) 42 else 0) + groupActionHeight +
                            (if (showTailAction) 44 + (if (canUseTail) 0 else 24) else 0) +
                            (if (showSplitAction) 44 + (if (canUseSplit) 0 else 24) else 0)).dp
                        val x = tctx.x.dp.coerceIn(8.dp, (maxWidth - menuWidth - 8.dp).coerceAtLeast(8.dp))
                        val y = tctx.y.dp.coerceIn(8.dp, (maxHeight - estimatedMenuHeight - 8.dp).coerceAtLeast(8.dp))
                        Column(
                            Modifier.offset(x = x, y = y).width(menuWidth)
                                .background(tc.p, RoundedCornerShape(7.dp))
                                .border(1.dp, tc.br, RoundedCornerShape(7.dp))
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                ) {}
                                .padding(vertical = 4.dp),
                        ) {
                            CtxItem(
                                icon = Icons.Outlined.ContentCopy,
                                label = "Copy tab name",
                                onClick = {
                                    state.copyToClipboard(ttab.filename)
                                    state.tabCtx = null
                                },
                            )
                            CtxItem(
                                icon = Icons.Outlined.ContentCopy,
                                label = "Copy full path",
                                onClick = {
                                    // Two tabs can share a filename (same file opened twice, or two
                                    // files with the same name from different folders) — the full
                                    // path is what actually disambiguates them, e.g. for an MCP
                                    // client asked to "analyze the tab named X".
                                    state.copyToClipboard(ttab.sourcePath ?: ttab.filename)
                                    state.tabCtx = null
                                },
                            )
                            if (!ttab.isCaptureLauncher) {
                                LogFormatTabContextAction(state, ttab)
                            }
                            CtxDivider()
                            if (showTailAction) {
                                CtxItem(
                                    icon = Icons.Outlined.PlayArrow,
                                    label = if (ttab.tailing) "Stop Live Watching" else "Start Live Watching",
                                    enabled = canUseTail,
                                    onClick = {
                                        if (ttab.tailing) {
                                            state.stopTailing(ttab.id)
                                            state.tabCtx = null
                                        } else if (canUseTail) {
                                            state.startTailing(ttab.id)
                                            state.tabCtx = null
                                        }
                                    },
                                )
                                if (!canUseTail) {
                                    AppText(
                                        tailStatus?.reason ?: "This source cannot be tailed.",
                                        color = tc.ts,
                                        fontSize = 9.sp,
                                        maxLines = 2,
                                        modifier = Modifier.padding(start = 36.dp, end = 8.dp, bottom = 3.dp),
                                    )
                                }
                            }
                            if (showSplitAction) {
                                CtxItem(
                                    icon = Icons.Outlined.Layers,
                                    label = "Split…",
                                    enabled = canUseSplit,
                                    onClick = {
                                        if (canUseSplit) {
                                            state.requestSplitForTab(ttab.id)
                                            state.tabCtx = null
                                        }
                                    },
                                )
                                if (!canUseSplit) {
                                    AppText(
                                        splitStatus?.reason ?: "This profile cannot preserve split record boundaries.",
                                        color = tc.ts,
                                        fontSize = 9.sp,
                                        maxLines = 2,
                                        modifier = Modifier.padding(start = 36.dp, end = 8.dp, bottom = 3.dp),
                                    )
                                }
                            }
                            CtxItem(
                                icon = Icons.AutoMirrored.Outlined.CallMerge,
                                label = "Merge…",
                                onClick = {
                                    state.mergeTabsPreselectedId = ttab.id
                                    state.mergeTabsDialogOpen = true
                                    state.tabCtx = null
                                },
                            )
                            TabGroupContextActions(
                                state = state,
                                ref = TabRef.Log(ttab.id),
                                onDismiss = {
                                    state.tabCtx = null
                                    runCatching { rootFocusRequester.requestFocus() }
                                },
                                onEdit = { request -> editingTabGroup = request },
                            )
                            CtxDivider()
                            CtxItem(
                                icon = Icons.Outlined.Block,
                                label = "Close other tabs",
                                onClick = {
                                    state.closeOtherTabs(ttab.id)
                                    state.tabCtx = null
                                },
                            )
                            CtxItem(
                                icon = Icons.Outlined.Block,
                                label = "Close to right",
                                onClick = {
                                    state.closeTabsToRight(ttab.id)
                                    state.tabCtx = null
                                },
                            )
                            CtxItem(
                                icon = Icons.Outlined.Block,
                                label = "Close to left",
                                onClick = {
                                    state.closeTabsToLeft(ttab.id)
                                    state.tabCtx = null
                                },
                            )
                            CtxItem(
                                icon = Icons.Outlined.Block,
                                label = "Close all",
                                onClick = {
                                    state.closeAllTabs()
                                    state.tabCtx = null
                                },
                            )
                        }
                    }
                }
            }

            editingTabGroup?.let { request ->
                TabGroupEditorDialog(
                    state = state,
                    request = request,
                    onDismiss = {
                        editingTabGroup = null
                        runCatching { rootFocusRequester.requestFocus() }
                    },
                )
            }

            // ── Add annotation dialog ─────────────────────────────────
            state.addAnnRequest?.let { req ->
                val rows = req.capture?.rows ?: req.logIds.mapNotNull { state.tab(req.sourceTabId)?.rmap?.get(it) }
                Dialog(
                    onDismissRequest = { state.addAnnRequest = null },
                    properties = DialogProperties(
                        usePlatformDefaultWidth = false,
                        dismissOnClickOutside = false,
                    ),
                ) {
                    AddAnnDialog(
                        rows = rows,
                        windowSize = mainWindowSize,
                        fileLabel = req.sourceFilename ?: state.tab(req.sourceTabId)?.filename,
                        locked = state.aiSessions.sessionFor(req.targetTabId).activeRun != null,
                        sessionKey = "${req.targetTabId}:new-note",
                        rewriteState = state,
                        initialPresentation = req.capture?.presentation,
                        citesChosenFields = req.recordFields != null,
                        offersSourceLine = state.settings.groupNoteSourceLines &&
                            req.sourceTabId != req.targetTabId && req.sourceFilename != null,
                        onConfirm = { caption, options ->
                            state.confirmAddAnn(req, caption, options)
                        },
                        onDismiss = { state.addAnnRequest = null },
                    )
                }
            }

            // Dialogs, in composition order: a later one draws over an earlier one.
            AppFilterPresetDialogs(state)
            AppNoteFileDialogs(state)
            AppFilterEditDialogs(state)
            AppDiagramNoticeDialog(state)
            SharedNoteDialogHost(state)
            AppSavedFilterDialogs(state)
            AppLayoutErrorDialogs(state)
            AppOpenFileDialogs(state)

            // ── Recent files popup ────────────────────────────────────
            if (state.recentMenuOpen && state.recentFiles.isNotEmpty()) {
                BoxWithConstraints(
                    Modifier.fillMaxSize().clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = { state.recentMenuOpen = false },
                    )
                ) {
                    val menuWidth = 320.dp
                    // Beside the Recent button wherever the toolbar is docked; under a top toolbar it is where it always was.
                    val arrangement = chromeArrangement(state.settings, state.toolbarHostedInLayout())
                    val place = recentMenuPlacement(
                        recentMenuEdge(arrangement, chromeAnchors.recentButton, maxWidth.value), chromeAnchors.recentButton, maxWidth.value, maxHeight.value,
                    )
                    Box(
                        Modifier
                            .align(
                                when {
                                    place.alignBottom -> if (place.alignEnd) Alignment.BottomEnd else Alignment.BottomStart
                                    else -> if (place.alignEnd) Alignment.TopEnd else Alignment.TopStart
                                },
                            )
                            .offset(
                                x = if (place.alignEnd) (-place.dx).dp else place.dx.dp,
                                y = if (place.alignBottom) (-place.dy).dp else place.dy.dp,
                            )
                            .width(menuWidth)
                            .background(tc.p, RoundedCornerShape(7.dp))
                            .border(1.dp, tc.br, RoundedCornerShape(7.dp)),
                    ) {
                        Column {
                            Box(
                                Modifier.fillMaxWidth().background(tc.p2)
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            ) {
                                AppText(
                                    "Recent Files (${state.recentFiles.size})",
                                    color = tc.ts,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Box(Modifier.fillMaxWidth().height(1.dp).background(tc.br))
                            // All retained entries are reachable; keep the popup bounded and
                            // scroll the full list rather than showing an unusable "N more" hint.
                            val displayFiles = recentFilesForMenu(state.recentFiles)
                            val listH = (displayFiles.size * 46).coerceAtMost(460).dp
                            val recentScroll = rememberScrollState()
                            Box(Modifier.fillMaxWidth().height(listH)) {
                                Column(
                                    Modifier.fillMaxSize().verticalScroll(recentScroll).padding(end = 10.dp),
                                ) {
                                    displayFiles.forEach { path ->
                                        val file = File(path)
                                        val exists = file.exists()
                                        HoverBox(
                                            modifier = Modifier.fillMaxWidth(),
                                            onClick = { state.openPath(file) },
                                        ) {
                                            Column(
                                                Modifier.fillMaxWidth()
                                                    .padding(horizontal = 14.dp, vertical = 7.dp),
                                            ) {
                                                AppText(
                                                    file.name,
                                                    color = if (exists) tc.tx else tc.td,
                                                    fontSize = 12.sp,
                                                    fontFamily = MONO,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                AppText(
                                                    file.parent ?: path,
                                                    color = tc.td,
                                                    fontSize = 10.sp,
                                                    fontFamily = MONO,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                                VerticalScrollbar(
                                    adapter = rememberScrollbarAdapter(recentScroll),
                                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp),
                                    style = appScrollbarStyle(tc),
                                )
                            }
                        }
                    }
                }
            }

            AppOpenResultDialogs(state)
            AppStartupDialogs(state, mainWindowSize, onLicenseDeclined)
            AppDetailDialogs(state, onReclaimFocus = { runCatching { rootFocusRequester.requestFocus() } })
            AppDataDialogs(state, onResetAppData)
            AppToolDialogs(state, mainWindowSize)
            AppDeviceApprovalDialog(state)
        }
    }
}

/**
 * Cmd/Ctrl+V anywhere in the window drops a clipboard image straight into Notes, so a screenshot
 * can be pasted without first clicking into the Notes panel.
 *
 * Deliberately wired on the root Box's BUBBLE phase (`onKeyEvent`), never the preview phase the
 * neighbouring [handleGlobalKey] uses. Preview runs root→leaf and would beat AnnotationPanel's own
 * paste handler, losing that panel's smarter insertion point (imageInsertionAfterId() puts the
 * image beside the block being edited). Bubbling runs leaf→root: the panel keeps winning while it
 * has focus, and this only fires from everywhere else.
 *
 * Returns false whenever the clipboard holds no image, so an ordinary text paste is untouched.
 */
private fun handleGlobalImagePaste(ev: KeyEvent, state: AppState): Boolean {
    if (ev.type != KeyEventType.KeyDown || !ev.isActionKey || ev.key != Key.V) return false
    val tabId = state.activeTab()?.id ?: return false
    val bytes = runCatching { Toolkit.getDefaultToolkit().systemClipboard.getContents(null) }
        .getOrNull()
        ?.let(::imageBytesFromTransferable) ?: return false
    // Appended at the end: with focus outside Notes there is no "block being edited" to anchor to.
    state.addImageBlock(state.notesTargetFor(tabId), bytes, "pasted from clipboard", null) ?: return false
    state.showLogViewTile(LogViewSectionId.NOTES)
    return true
}

private fun handleGlobalKey(
    ev: KeyEvent,
    state: AppState,
    onFocusPanel: (KeyboardPanel) -> Unit,
    onFocusFilterSearch: (SearchScope) -> Unit,
): Boolean {
    if (ev.type != KeyEventType.KeyDown) return false
    if (ev.isCtrlPressed && ev.key == Key.Tab) {
        navigateTab(state, if (ev.isShiftPressed) -1 else +1)
        return true
    }
    // Diagram undo accepts either platform chord even when it is received through a nested
    // editor. Text controls and the detached source draft keep their own undo history.
    if (handleDiagramUndoKey(ev, state)) return true
    // Find and comment toggle belong to the diagram source editor while it has the keyboard.
    if (diagramSourceOwnsChord(ev, state)) return false
    if (!ev.isActionKey) return false
    return when {
        ev.isShiftPressed && ev.key == Key.F -> { state.updateFilterVisible(!state.filterVisible); true }
        ev.isShiftPressed && ev.key == Key.A -> { state.updateAnnotationVisible(!state.annotationVisible); true }
        ev.isShiftPressed && ev.key == Key.D && state.canCompare -> { state.updateCompareMode(!state.compareMode); true }
        // Corpus-wide, not tab-scoped like AnnotationPanel's own plain ⌘O ("Open Note") — a
        // distinct chord so the two never collide (checked against Shortcuts.kt's whole catalogue).
        ev.isShiftPressed && ev.key == Key.O  -> { state.activeTab()?.id?.let(state.caseLibraryManager::openCaseLibrary); true }
        ev.isAltPressed && ev.key == Key.F   -> { onFocusFilterSearch(SearchScope.UNFILTERED); true }
        ev.key == Key.F                      -> { onFocusFilterSearch(SearchScope.FILTERED); true }
        ev.key == Key.One                    -> { state.revealFilterTiles(); onFocusPanel(KeyboardPanel.FILTERS); true }
        ev.key == Key.Two                    -> { onFocusPanel(KeyboardPanel.LOG_VIEW); true }
        ev.key == Key.Three                  -> { state.showLogViewTile(LogViewSectionId.NOTES); onFocusPanel(KeyboardPanel.NOTES); true }
        ev.key == Key.RightBracket           -> { navigateTab(state, +1); true }
        ev.key == Key.LeftBracket            -> { navigateTab(state, -1); true }
        ev.key == Key.W && state.testsSurfaceActive -> { state.closeTestsTab(); true }
        ev.key == Key.W                      -> { state.activeTab()?.id?.let(state::closeTab); true }
        ev.key == Key.Slash                  -> { state.shortcutsOpen = true; true }
        else -> false
    }
}

private fun isDiagramUndoChord(event: KeyEvent): Boolean =
    (event.isCtrlPressed || event.isMetaPressed) && !event.isShiftPressed && event.key == Key.Z

/** Shared by the app key router and its focused Compose interaction tests. Returning false lets
 *  text fields and detached source drafts own the same platform undo chord. */
internal fun handleDiagramUndoKey(event: KeyEvent, state: AppState): Boolean {
    if (event.type != KeyEventType.KeyDown || !isDiagramUndoChord(event)) return false
    if (state.activeSurface !is ActiveSurface.Diagram3) return false
    val sessionId = state.seq3Sessions.activeSessionId
    val view = sessionId?.let(state.seq3Sessions::viewState)
    if (view?.textFieldFocused == true) return false
    state.seq3Sessions.undoActive()
    return true
}

/** Cmd/Ctrl+F (find) and Cmd/Ctrl+/ (toggle comment) while the diagram source editor or its find bar
 *  holds focus: the editor handles them itself, so the window's global handler (the log Find, the
 *  shortcuts sheet) must let them through. */
internal fun diagramSourceOwnsChord(event: KeyEvent, state: AppState): Boolean {
    if (event.type != KeyEventType.KeyDown || !(event.isCtrlPressed || event.isMetaPressed)) return false
    if (event.isShiftPressed || event.isAltPressed || (event.key != Key.F && event.key != Key.Slash)) return false
    if (state.activeSurface !is ActiveSurface.Diagram3) return false
    val view = state.seq3Sessions.activeSessionId?.let(state.seq3Sessions::viewState)
    return view?.sourceEditorFocused == true
}

private fun navigateTab(state: AppState, delta: Int) {
    val ids = state.tabs.map { it.id }
    val cur = ids.indexOf(state.activeTabId)
    if (cur < 0 || ids.size < 2) return
    state.activateTab(ids[(cur + delta).mod(ids.size)])
}
