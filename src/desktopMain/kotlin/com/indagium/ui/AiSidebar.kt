@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
)
@file:Suppress("MaxLineLength")

package com.indagium.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import com.indagium.ai.AiChipCommand
import com.indagium.ai.AiConnectionState
import com.indagium.ai.AiContextRequest
import com.indagium.ai.AiEvidence
import com.indagium.ai.AiInvestigationContext
import com.indagium.ai.AiQuickAction
import com.indagium.ai.AiRun
import com.indagium.ai.AiRunEvent
import com.indagium.ai.AiStartResult
import com.indagium.ai.AiToolBudgetSnapshot
import com.indagium.ai.AiToolConfirmation
import com.indagium.ai.CustomAiCommand
import com.indagium.ai.ModelDiscoveryResult
import com.indagium.ai.isLoopbackHost
import com.indagium.ai.normalizeAiProviderProfiles
import com.indagium.model.AiProviderKind
import com.indagium.model.AiProviderProfile
import com.indagium.model.LogTab
import com.indagium.utils.formatDuration
import com.indagium.voice.VoiceInputSessionCoordinator
import com.indagium.voice.VoiceInputState
import com.indagium.voice.appendVoiceTranscript
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.rememberMarkdownState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import java.awt.Cursor as AwtCursor

/** Provider and Actions share one row as an accordion: opening one closes the other. */
internal enum class AiSidebarSection { PROVIDER, ACTIONS }

/**
 * Lets the embedded player release its sidebar height while shown in its detached window.
 * The player itself has no collapse state: removing the video removes its sidebar section.
 */
internal val LocalVideoSidebarExpandedChange = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

/** True while the tab's in-app AI run may write Notes. Notes remains readable, navigable, and
 * copyable during that window, but every manual mutation is disabled to avoid racing the agent. */
internal val LocalNotesEditLocked = staticCompositionLocalOf { false }

internal const val NOTES_EDIT_LOCK_MESSAGE = "AI is updating Notes — stop the run to edit."

/**
 * Whether [tab]'s in-app AI run is active, i.e. whether Notes must be locked ([LocalNotesEditLocked]). AiSidebarRuntime batches
 * active-run changes through a revision flow; observing it here is important: whoever hosts Notes (the Notes
 * tile) and AiSidebarPanel are siblings, so otherwise a run starting/stopping would not recompose the Notes subtree's lock state.
 */
@Composable
internal fun rememberNotesEditLocked(state: AppState, tab: LogTab): Boolean {
    val aiRevision by state.aiSidebarRuntime.revision.collectAsState()

    @Suppress("UNUSED_VARIABLE")
    val observedAiRevision = aiRevision
    return state.aiSessions.sessionFor(tab.id).activeRun != null
}

private fun AiSidebarSection?.toggled(section: AiSidebarSection): AiSidebarSection? =
    if (this == section) null else section

// Matches "/name" or "/name trailing text" typed at the very start of the prompt. Case-insensitive
// lookup against predefined actions and saved custom commands; no match => the raw text is sent
// unchanged (never blocks Send).
private val SLASH_COMMAND = Regex("^/([A-Za-z0-9_-]+)(\\s+(.*))?$", RegexOption.DOT_MATCHES_ALL)

internal fun resolveSlashCommand(
    raw: String,
    commands: List<CustomAiCommand>,
    actions: List<AiQuickAction> = AiQuickAction.entries,
): String {
    val trimmed = raw.trim()
    val match = SLASH_COMMAND.matchEntire(trimmed) ?: return raw
    val name = match.groupValues[1]
    val trailing = match.groupValues.getOrNull(3)?.trim().orEmpty()
    val template = commands.firstOrNull { it.name.equals(name, ignoreCase = true) }?.promptTemplate
        ?: actions.firstOrNull { it.slashName.equals(name, ignoreCase = true) }?.prompt
        ?: return raw
    return appendCommandPrompt(template, trailing)
}

private fun appendCommandPrompt(template: String, request: String): String =
    if (request.isBlank()) template else "$template\n\n${request.trim()}"

private fun AiChipCommand.expand(request: String): String = when (this) {
    is AiChipCommand.Predefined -> appendCommandPrompt(action.prompt, request)
    is AiChipCommand.Custom -> appendCommandPrompt(command.promptTemplate, request)
}

/** Identifies a fully typed slash command so its action context matches the autocomplete path. */
private fun typedSlashCommand(raw: String, commands: List<CustomAiCommand>): AiChipCommand? {
    val match = SLASH_COMMAND.matchEntire(raw.trim()) ?: return null
    val name = match.groupValues[1]
    return commands.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { AiChipCommand.Custom(it) }
        ?: AiQuickAction.entries.firstOrNull { it.slashName.equals(name, ignoreCase = true) }?.let { AiChipCommand.Predefined(it) }
}

private data class AiComposerSubmission(
    val request: String,
    val command: AiChipCommand?,
    val contextLineIds: List<Int>,
)

@Composable
internal fun AiSidebarPanel(
    state: AppState,
    tab: LogTab,
    focusRequester: FocusRequester,
    onPanelFocusChanged: (Boolean) -> Unit,
    // The height (dp) of the tile body the panel fills, which caps how tall the message box can be made; null where there is no such tile.
    bodyHeightDp: Float? = null,
) {
    val colors = tc()
    val runtime = state.aiSidebarRuntime
    // Reading this value subscribes composition to a batched update stream: assistant Markdown
    // is not recomposed for every provider token.
    val revision by runtime.revision.collectAsState()

    @Suppress("UNUSED_VARIABLE")
    val observedRevision = revision
    val profiles = normalizeAiProviderProfiles(state.settings.aiProviderProfiles)
    val profile = profiles.first { it.selected }
    val session = runtime.sessionFor(tab.id)
    val scope = rememberCoroutineScope()
    // WhisperJNI ships macOS/Windows/Linux native binaries; OS speech engines are optional
    // overlays, so the microphone remains available on every packaged desktop target.
    val voiceInputSupported = true
    val scroll = rememberScrollState()
    var panelFocused by remember { mutableStateOf(false) }
    var prompt by remember(tab.id) { mutableStateOf("") }
    // How tall the message box is (dp); session-only, like it was before the tile: dragging the handle on its top edge changes it.
    var promptEditorDp by remember { mutableStateOf(COMPOSER_EDITOR_HEIGHT_DP.toFloat()) }
    val promptEditorMaxDp = composerEditorMaxDp(bodyHeightDp)
    var modelDraft by remember(profile.id, profile.model) { mutableStateOf(profile.model) }
    var reasoningEffortDraft by remember(profile.id, profile.reasoningEffort) { mutableStateOf(profile.reasoningEffort) }
    var keyDraft by remember(profile.id) { mutableStateOf(state.aiProviderApiKey(profile.id)) }
    var error by remember(tab.id, profile.id) { mutableStateOf<String?>(null) }
    var modelDiscovery by remember(profile.id) { mutableStateOf<ModelDiscoveryResult?>(null) }
    val voiceUi = checkNotNull(LocalVoiceInputUi.current)
    val voiceTargetId = "ai:${tab.id}"
    val voiceSnapshot by voiceUi.coordinator.snapshot.collectAsState()
    val voiceState = if (voiceSnapshot.ownerId == voiceTargetId) voiceSnapshot.state else VoiceInputState.Idle
    val density = LocalDensity.current

    // Without this, switching providers and back showed the saved model but silently hid its
    // reasoning dropdown (modelDiscovery resets to null on every profile switch) until the model
    // dropdown was opened by hand, which is what used to trigger discovery.
    LaunchedEffect(profile.id) {
        modelDiscovery = runtime.discoverModels(profile.copy(model = modelDraft.trim()), keyDraft)
    }

    fun profileForRun(): com.indagium.model.AiProviderProfile? {
        val draft = profile.copy(model = modelDraft.trim(), reasoningEffort = reasoningEffortDraft)
        if (draft != profile) {
            val saveError = state.updateAiProviderProfile(draft)
            if (saveError != null) {
                error = saveError
                return null
            }
        }
        return state.settings.aiProviderProfiles.firstOrNull { it.id == draft.id } ?: draft
    }

    fun start(promptToSend: String, context: AiInvestigationContext = AiInvestigationContext(tab.id)): Boolean {
        val currentProfile = profileForRun() ?: return false
        state.setAiProviderApiKey(currentProfile.id, keyDraft)
        return when (val result = runtime.start(tab.id, currentProfile, keyDraft, promptToSend, context)) {
            is AiStartResult.Started -> {
                prompt = ""
                error = null
                true
            }
            is AiStartResult.Rejected -> {
                error = result.message
                false
            }
        }
    }

    // Context-menu requests are stored on AppState only long enough to reach the correct tab's
    // sidebar. The request itself carries the tab/line, so switching tabs before this effect runs
    // cannot make the model inspect whichever tab happened to become active.
    val pendingRequest = state.pendingAiPromptRequest
    LaunchedEffect(pendingRequest?.id, tab.id) {
        val request = pendingRequest ?: return@LaunchedEffect
        if (request.context.tabId != tab.id) return@LaunchedEffect
        start(request.prompt, request.context)
        state.consumeAiPromptRequest(request.id)
    }

    // Pins to the bottom while a request is in flight (streamed tokens, a new tool-trace row)
    // rather than on any content-size change: gating on activeRun, not a bare maxValue watch,
    // means expanding/collapsing an already-finished run's investigation block - which also
    // changes maxValue - no longer yanks the view back to the bottom.
    LaunchedEffect(scroll, session.activeRun) {
        if (session.activeRun == null) return@LaunchedEffect
        snapshotFlow { scroll.maxValue }.collect { max -> scroll.scrollTo(max) }
    }

    Column(
        Modifier.fillMaxSize().background(colors.p)
            .border(BorderStroke(1.dp, if (panelFocused && state.keyboardFocusVisible) colors.ac else colors.br))
            .focusRequester(focusRequester).focusGroup().focusable()
            .onFocusChanged { panelFocused = it.hasFocus; onPanelFocusChanged(it.hasFocus) }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    voiceInputSupported &&
                        event.key == Key.Escape &&
                        (voiceState is VoiceInputState.Recording || voiceState is VoiceInputState.Transcribing) -> {
                        voiceUi.coordinator.cancel(voiceTargetId); true
                    }
                    event.key == Key.Escape && session.activeRun != null -> {
                        runtime.cancel(session.activeRun!!); true
                    }
                    else -> false
                }
            },
    ) {
        // The conversation is the tile's flex part (TileFlexRegion.kt); the prompt composer under it stays at its own height.
        FlexRegion(scroll, Modifier.testTag("ai-conversation"), capDp = null, fill = Modifier.weight(1f).fillMaxWidth()) {
            SelectionContainer {
                Column(
                    // Side padding like the tile header's (8 dp) and room at the right for the thin scrollbar and its gap.
                    Modifier.fillMaxWidth().verticalScroll(scroll)
                        .padding(start = TILE_TOOLBAR_PADDING_DP.dp, top = 8.dp, end = TILE_TOOLBAR_PADDING_DP.dp + TILE_SCROLL_GUTTER_DP.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(TILE_HEADER_GAP_DP.dp),
                ) {
                    // Actions and Provider share one row as an accordion (opening one closes the
                    // other) rather than two independently-collapsible sections stacked on top of
                    // each other - besides being more compact, this keeps both tabs the same height
                    // regardless of what either section's content contains. The expanded section is
                    // tracked on AppState, not a local `remember`, so it survives the AI panel being
                    // toggled off and back on (see aiSidebarExpandedSection).
                    Row(horizontalArrangement = Arrangement.spacedBy(TILE_HEADER_GAP_DP.dp)) {
                        AiSectionTab(
                            "Commands",
                            expanded = state.aiSidebarExpandedSection == AiSidebarSection.ACTIONS,
                            onToggle = {
                                state.aiSidebarExpandedSection = state.aiSidebarExpandedSection
                                    .toggled(AiSidebarSection.ACTIONS)
                            },
                            modifier = Modifier.weight(1f),
                        )
                        AiSectionTab(
                            "Provider",
                            expanded = state.aiSidebarExpandedSection == AiSidebarSection.PROVIDER,
                            onToggle = {
                                state.aiSidebarExpandedSection = state.aiSidebarExpandedSection
                                    .toggled(AiSidebarSection.PROVIDER)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    when (state.aiSidebarExpandedSection) {
                        AiSidebarSection.ACTIONS -> AiQuickActionsContent(
                            tab = tab,
                            onAction = { action -> state.requestAiInvestigation(tab.id, action) },
                            customCommands = state.customAiCommands,
                            onCustomCommand = { command -> state.requestAiCustomCommand(tab.id, command) },
                        )
                        AiSidebarSection.PROVIDER -> AiProviderControls(
                            state = state,
                            profile = profile,
                            model = modelDraft,
                            onModelChange = { selectedModel ->
                                modelDraft = selectedModel
                                val supportedEfforts = (modelDiscovery as? ModelDiscoveryResult.Available)
                                    ?.models
                                    ?.firstOrNull { it.id == selectedModel }
                                    ?.reasoningEfforts
                                    .orEmpty()
                                if (reasoningEffortDraft !in supportedEfforts) reasoningEffortDraft = ""
                            },
                            reasoningEffort = reasoningEffortDraft,
                            onReasoningEffortChange = { reasoningEffortDraft = it },
                            apiKey = keyDraft,
                            onApiKeyChange = { keyDraft = it; state.setAiProviderApiKey(profile.id, it) },
                            discovery = modelDiscovery,
                            onDiscoverModels = {
                                scope.launch {
                                    modelDiscovery = runtime.discoverModels(profile.copy(model = modelDraft.trim()), keyDraft)
                                }
                            },
                            onTestConnection = {
                                scope.launch {
                                    state.setAiProviderApiKey(profile.id, keyDraft)
                                    runtime.testConnection(profile.copy(model = modelDraft.trim()), keyDraft)
                                }
                            },
                            onAddProvider = {
                                state.openAiProviderSettings()
                            },
                        )
                        null -> Unit
                    }
                    val connectionState = when (val status = runtime.connectionState(profile.id)) {
                        AiConnectionState.NotChecked -> "Not checked"
                        AiConnectionState.Checking -> "Checking"
                        AiConnectionState.Ready -> "Ready"
                        is AiConnectionState.Failed -> "${status.message}"
                    }
                    // Provider/model/reasoning appended on the same line so the active
                    // configuration is visible without opening the Provider section; the tooltip
                    // carries the full text for whenever the sidebar is too narrow to show it all.
                    val connectionDetail = buildString {
                        append("Connection: ")
                        append(connectionState)
                        append(" — ")
                        append(profile.displayName)
                        if (modelDraft.isNotBlank()) append(" / ").append(modelDraft)
                        if (reasoningEffortDraft.isNotBlank()) {
                            append(" / ").append(reasoningEffortDraft.replaceFirstChar(Char::uppercase))
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TooltipArea(
                            tooltip = {
                                // The tooltip renders in a Popup outside this panel's own layout
                                // hierarchy; without opting out, its text stays registered with the
                                // ambient SelectionContainer above and a selection drag anywhere in
                                // the panel crashes comparing coordinates across the two hierarchies
                                // ("layouts are not part of the same hierarchy" - see AiModelDropdown).
                                DisableSelection {
                                    Box(
                                        Modifier.background(colors.p2, RoundedCornerShape(4.dp))
                                            .border(0.5.dp, colors.br, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                    ) {
                                        AppText(connectionDetail, color = colors.tx, fontSize = 11.sp, maxLines = 3)
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            AppText(
                                connectionDetail,
                                color = colors.td,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (session.runs.isNotEmpty()) {
                            AppButton(
                                "Reset",
                                onClick = {
                                    runtime.resetSession(tab.id)
                                    prompt = ""
                                    error = null
                                },
                                variant = ButtonVariant.Ghost,
                                modifier = Modifier.height(22.dp),
                            )
                        }
                    }
                    error?.let { AppText(it, color = DANGER_RED, fontSize = 11.sp) }
                    if (session.runs.isEmpty()) {
                        AppText(
                            "Ask about the active log tab. The assistant can use the same log, filter, source, and notes tools as MCP.",
                            color = colors.td,
                            fontSize = 11.sp,
                            maxLines = 4,
                        )
                    }
                    // run.history is read here, in the scope that actually observes `revision`, and
                    // passed down as a plain List so Compose's skip check sees real structural
                    // change. AiRun itself mutates its history in place behind a synchronized list,
                    // so a composable that only takes `run` as a parameter can be skipped by Compose
                    // (same object reference) and never pick up new events until something else
                    // forces the whole subtree to recompose.
                    session.runs.forEach { run ->
                        AiRunCard(run, run.history, runtime::resolveConfirmation, state::navigateAiEvidence, state::copyToClipboard)
                    }
                }
            }
            Box(Modifier.matchParentSize()) {
                ThinVerticalScrollbar(scroll, Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp))
            }
        }
        // No splitter between the conversation and the composer: the composer is the tile's fixed part at its own height, the conversation
        // above it is the flex region (the tile itself is resized from its own handle).
        AiPromptComposer(
            tabId = tab.id,
            prompt = prompt,
            editorHeightDp = promptEditorDp.coerceIn(COMPOSER_EDITOR_HEIGHT_DP.toFloat(), promptEditorMaxDp),
            onEditorHeightChange = { promptEditorDp = it.coerceIn(COMPOSER_EDITOR_HEIGHT_DP.toFloat(), promptEditorMaxDp) },
            running = session.activeRun,
            retryAvailable = session.activeRun == null && session.lastPrompt != null,
            customCommands = state.customAiCommands,
            pendingContextRequest = state.pendingAiContextRequest,
            onConsumeContextRequest = state::consumeAiContextRequest,
            onPromptChange = { prompt = it },
            onSend = { submission ->
                val command = submission.command ?: typedSlashCommand(submission.request, state.customAiCommands)
                val action = (command as? AiChipCommand.Predefined)?.action
                val attachedIds = submission.contextLineIds
                val selectedLineId = attachedIds.firstOrNull() ?: tab.selected.minOrNull()
                if (action?.requiresLine == true && selectedLineId !in tab.rmap) {
                    error = "Select a log line before using /${action.slashName}."
                    false
                } else {
                    val context = AiInvestigationContext(
                        tabId = tab.id,
                        isDeviceCapture = tab.captureSessionId != null || tab.captureSourceSessionId != null,
                        isStreamCapture = state.isStreamCaptureTab(tab.id),
                        streamControl = state.streamControlGuidance(tab.id),
                        lineId = selectedLineId?.takeIf { action?.requiresLine == true || attachedIds.isNotEmpty() },
                        lineIds = attachedIds,
                        action = action,
                    )
                    val promptToSend = submission.command?.expand(submission.request)
                        ?: resolveSlashCommand(submission.request, state.customAiCommands)
                    start(promptToSend, context)
                }
            },
            onStop = { session.activeRun?.let(runtime::cancel) },
            voiceSupported = voiceInputSupported,
            voiceCoordinator = voiceUi.coordinator,
            voiceTargetId = voiceTargetId,
            voiceState = voiceState,
            onRetry = {
                val currentProfile = profileForRun() ?: return@AiPromptComposer
                state.setAiProviderApiKey(currentProfile.id, keyDraft)
                when (val result = runtime.retry(tab.id, currentProfile, keyDraft)) {
                    is AiStartResult.Started -> error = null
                    is AiStartResult.Rejected -> error = result.message
                }
            },
        )
    }
}

// Shared look for every collapsible section in this sidebar (Provider, Actions, and each run's
// Investigation trace) - a rounded, padded hover target rather than bare clickable text, so the
// toggle reads consistently and has a comfortable click area everywhere it appears.
@Composable
private fun AiCollapsibleHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = tc()
    HoverBox(
        modifier = Modifier.fillMaxWidth().clip(CORNER_SM)
            .pointerHoverIcon(PointerIcon(AwtCursor.getPredefinedCursor(AwtCursor.HAND_CURSOR)), overrideDescendants = true),
        onClick = onToggle,
    ) {
        DisableSelection {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppText(if (expanded) "▾" else "▸", color = colors.td, fontSize = 11.sp)
                AppText(
                    title,
                    color = colors.td,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                trailing?.invoke(this)
            }
        }
    }
}

// One segment of the Actions/Provider accordion row - same visual language as
// AiCollapsibleHeader (rounded hover target) but half-width and highlighted while selected, so
// both segments stay the same height regardless of what either section's content holds.
@Composable
private fun AiSectionTab(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = tc()
    HoverBox(
        modifier = modifier.clip(CORNER_SM)
            .background(if (expanded) colors.abg else Color.Transparent, CORNER_SM)
            .border(1.dp, if (expanded) colors.ac.copy(.4f) else colors.br, CORNER_SM),
        onClick = onToggle,
    ) {
        // See AppButton for why: this tab sits inside the panel's ambient SelectionContainer, and
        // without opting out its label shows an I-beam cursor instead of looking clickable.
        DisableSelection {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppText(if (expanded) "▾" else "▸", color = if (expanded) colors.ac else colors.td, fontSize = 11.sp)
                AppText(
                    title,
                    color = if (expanded) colors.ac else colors.td,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun AiQuickActionsContent(
    tab: LogTab,
    onAction: (AiQuickAction) -> Unit,
    customCommands: List<CustomAiCommand> = emptyList(),
    onCustomCommand: (CustomAiCommand) -> Unit = {},
) {
    val colors = tc()
    val hasSelectedLine = tab.selected.any { it in tab.rmap }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Keep each command at its natural label width. FlowRow fills the unused space beside a
        // short command and only starts a new line when another complete button will not fit.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf(
                AiQuickAction.SELECTED_ERROR,
                AiQuickAction.ROOT_CAUSE,
                AiQuickAction.TIMELINE,
                AiQuickAction.ISSUE_INVESTIGATION,
                AiQuickAction.SIMILAR_ISSUES,
            ).forEach { action ->
                AppButton(
                    action.label,
                    onClick = { onAction(action) },
                    enabled = !action.requiresLine || hasSelectedLine,
                    variant = ButtonVariant.Ghost,
                    modifier = Modifier.height(25.dp),
                )
            }
        }
        if (!hasSelectedLine) {
            AppText("Select a log line to enable line-based investigations.", color = colors.td, fontSize = 10.sp)
        }
        // User-defined commands use the same responsive wrapping as the predefined actions.
        if (customCommands.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                customCommands.forEach { command ->
                    // AppButton's label has no built-in truncation - shorten long command names
                    // so one command cannot force the whole flow beyond the sidebar's width.
                    val label = "/${command.name}".let { if (it.length > 20) it.take(18) + "…" else it }
                    AppButton(
                        label,
                        onClick = { onCustomCommand(command) },
                        variant = ButtonVariant.Ghost,
                        modifier = Modifier.height(25.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AiProviderControls(
    state: AppState,
    profile: com.indagium.model.AiProviderProfile,
    model: String,
    onModelChange: (String) -> Unit,
    reasoningEffort: String,
    onReasoningEffortChange: (String) -> Unit,
    apiKey: String,
    onApiKeyChange: (String) -> Unit,
    discovery: ModelDiscoveryResult?,
    onDiscoverModels: () -> Unit,
    onTestConnection: () -> Unit,
    onAddProvider: () -> Unit,
) {
    val colors = tc()
    val profiles = normalizeAiProviderProfiles(state.settings.aiProviderProfiles)
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            AiProviderDropdown(
                profiles = profiles,
                selected = profile,
                onSelect = { id -> state.selectAiProviderProfile(id) },
                modifier = Modifier.weight(1f),
            )
            // AppButton's fixed horizontal/vertical padding is sized for pill-shaped text labels,
            // not a single glyph in a 24dp square - it squeezed the "+" off-center. HoverBox with
            // no padding centers it exactly like CloseButton's "×" does.
            HoverBox(
                modifier = Modifier.size(24.dp).clip(CORNER_SM).border(1.dp, colors.br, CORNER_SM),
                onClick = onAddProvider,
            ) {
                AppText("+", color = colors.td, fontSize = 15.sp, modifier = Modifier.align(Alignment.Center))
            }
        }
        AppText(
            if (profile.kind.usesHttpEndpoint) profile.baseUrl else "Uses the signed-in local CLI account",
            color = colors.td,
            fontSize = 10.sp,
            maxLines = 1,
        )
        val endpointHost = runCatching { java.net.URI(profile.baseUrl).host.orEmpty() }.getOrDefault("")
        if (profile.kind.usesHttpEndpoint && !isLoopbackHost(endpointHost) && !profile.remoteDisclosureAcknowledged) {
            Box(Modifier.fillMaxWidth().background(DANGER_RED.copy(.10f), CORNER_SM).padding(7.dp)) {
                AppText(
                    "This provider is blocked until you acknowledge in Settings that device screen images and other AI evidence may leave this device.",
                    color = DANGER_RED,
                    fontSize = 10.sp,
                    maxLines = 3,
                )
            }
        }
        val discoveredModel = (discovery as? ModelDiscoveryResult.Available)
            ?.models
            ?.firstOrNull { it.id == model }
        val reasoningEfforts = discoveredModel?.reasoningEfforts.orEmpty()
        val showReasoningDropdown = discoveredModel != null && reasoningEfforts.isNotEmpty()
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AppText("Model", color = colors.td, fontSize = 10.sp, modifier = Modifier.weight(1f))
            if (showReasoningDropdown) {
                AppText("Reasoning", color = colors.td, fontSize = 10.sp, modifier = Modifier.weight(1f))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AiModelDropdown(
                model = model,
                discovery = discovery,
                onDiscoverModels = onDiscoverModels,
                onPickModel = onModelChange,
                modifier = Modifier.weight(1f),
            )
            if (showReasoningDropdown) {
                AiReasoningEffortDropdown(
                    efforts = reasoningEfforts,
                    selected = reasoningEffort,
                    onPick = onReasoningEffortChange,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (discoveredModel != null && reasoningEfforts.isEmpty() && profile.kind != AiProviderKind.CLAUDE_CODE_ACCOUNT) {
            AppText("This model does not expose configurable reasoning effort.", color = colors.td, fontSize = 10.sp, maxLines = 2)
        }
        if (profile.kind == AiProviderKind.CLAUDE_CODE_ACCOUNT) {
            AppText(
                "Claude Code supports Sonnet and Opus aliases or a full model id; it has no per-request reasoning control.",
                color = colors.td,
                fontSize = 10.sp,
                maxLines = 3,
            )
        }
        if (profile.kind.usesApiKey) {
            AppText("API key (this launch only)", color = colors.td, fontSize = 10.sp)
            InlineField(
                value = apiKey,
                onValue = onApiKeyChange,
                placeholder = "Optional for LM Studio",
                modifier = Modifier.fillMaxWidth(),
                fontSize = 11.sp,
                visualTransformation = PasswordVisualTransformation(),
            )
        }
        AppButton(
            if (profile.kind.usesHttpEndpoint) "Test connection" else "Check local CLI",
            onClick = onTestConnection,
            variant = ButtonVariant.Ghost,
            modifier = Modifier.height(26.dp),
        )
    }
}

// A picker's option list scrolls beyond this, so a long one never pushes its own popup's controls out of the window.
private val AI_PICKER_LIST_MAX_HEIGHT = 240.dp

// Same dropdown treatment as AiModelDropdown/CrashCategoryDropdown, for choosing which provider
// profile is active - consistent with "model choosing" now that both use the same interaction.
// Also reused by the Settings dialog's AI providers section so profile switching looks and
// behaves identically in both places. [settingsStyle] draws the closed field as the Settings pages'
// SettingsDropdownField (page-background fill, expand icon) instead of the sidebar's grey pill with
// its triangle glyph; the popup and the selection path are the same either way.
@Composable
internal fun AiProviderDropdown(
    profiles: List<com.indagium.model.AiProviderProfile>,
    selected: com.indagium.model.AiProviderProfile,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    settingsStyle: Boolean = false,
    // Runs after every toggle, dismiss and pick, so the Settings dialog can take back the keyboard focus the popup left.
    onInteraction: () -> Unit = {},
) {
    val tc = tc()
    val density = LocalDensity.current
    var open by remember { mutableStateOf(false) }
    var fieldWidth by remember { mutableStateOf(0.dp) }
    var suppressToggleUntilMs by remember { mutableStateOf(0L) }
    val popup: @Composable (Dp, IntOffset) -> Unit = { width, popupOffset ->
        Popup(
            alignment = Alignment.TopStart,
            offset = popupOffset,
            onDismissRequest = {
                open = false
                suppressToggleUntilMs = System.currentTimeMillis() + 200
                onInteraction()
            },
            properties = PopupProperties(focusable = false),
        ) {
            // A Popup's content still registers with the ambient SelectionContainer (Popup
            // isn't a selection boundary), but its LayoutCoordinates live in a separate root -
            // starting a text-selection drag anywhere in the panel then throws Compose
            // Desktop's "layouts are not part of the same hierarchy" when it tries to compare
            // this popup's selectable text against the panel's. DisableSelection opts this
            // subtree out of that registrar entirely.
            DisableSelection {
                Column(
                    Modifier.width(width)
                        .background(tc.p, RoundedCornerShape(8.dp))
                        .border(1.dp, tc.br, RoundedCornerShape(8.dp))
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    ScrollColumnWithBar(
                        Modifier.fillMaxWidth().heightIn(max = AI_PICKER_LIST_MAX_HEIGHT),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        showBarOnlyWhenScrollable = true,
                    ) {
                        profiles.forEach { item ->
                            val active = item.id == selected.id
                            HoverBox(
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)),
                                baseBg = if (active) tc.abg else Color.Transparent,
                                onClick = { open = false; onSelect(item.id); onInteraction() },
                            ) {
                                AppText(
                                    item.displayName,
                                    color = if (active) tc.ac else tc.tx,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (settingsStyle) {
        SettingsDropdownField(
            text = selected.displayName,
            open = open,
            onClick = {
                if (System.currentTimeMillis() >= suppressToggleUntilMs) {
                    open = !open
                    onInteraction()
                }
            },
            modifier = modifier,
            minWidth = 0.dp,
            popup = popup,
        )
        return
    }
    Box(
        modifier.onGloballyPositioned { coords ->
            fieldWidth = with(density) { coords.size.width.toDp() }
        },
    ) {
        HoverBox(
            modifier = Modifier.fillMaxWidth().height(28.dp)
                .clip(CORNER_SM)
                .background(tc.p2, CORNER_SM)
                .border(1.dp, tc.br, CORNER_SM),
            onClick = {
                if (System.currentTimeMillis() >= suppressToggleUntilMs) {
                    open = !open
                    onInteraction()
                }
            },
        ) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                AppText(
                    selected.displayName,
                    color = tc.tx,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                AppText(if (open) "▲" else "▼", color = tc.td, fontSize = 9.sp)
            }
        }
        if (open) popup(fieldWidth, IntOffset(0, with(density) { 32.dp.roundToPx() }))
    }
}

// Mirrors FilterPanel's CrashCategoryDropdown: a clickable field showing the current value that
// opens a themed option list on click, rather than the app's earlier free-text-field-plus-chips
// layout. Manual entry remains possible (the profile's manually entered model must stay usable
// even when discovery is unavailable) via the field at the bottom of the popup. [settingsStyle] draws the closed field as the
// Settings pages' SettingsDropdownField (see AiProviderDropdown); the popup is the same either way.
@Composable
internal fun AiModelDropdown(
    model: String,
    discovery: ModelDiscoveryResult?,
    onDiscoverModels: () -> Unit,
    onPickModel: (String) -> Unit,
    modifier: Modifier = Modifier,
    settingsStyle: Boolean = false,
    // Runs after every toggle, dismiss and pick, so the Settings dialog can take back the keyboard focus the popup left.
    onInteraction: () -> Unit = {},
) {
    val tc = tc()
    val density = LocalDensity.current
    var open by remember { mutableStateOf(false) }
    var fieldWidth by remember { mutableStateOf(0.dp) }
    // See CrashCategoryDropdown for why this guard is needed: the Popup's dismissOnClickOutside
    // also fires for a click back on the field itself, which would otherwise race the field's own
    // toggle and net out to "stayed open" instead of closing.
    var suppressToggleUntilMs by remember { mutableStateOf(0L) }
    var manualEntry by remember(open) { mutableStateOf(model) }
    val popup: @Composable (Dp, IntOffset) -> Unit = { width, popupOffset ->
        Popup(
            alignment = Alignment.TopStart,
            offset = popupOffset,
            onDismissRequest = {
                open = false
                suppressToggleUntilMs = System.currentTimeMillis() + 200
                onInteraction()
            },
            properties = PopupProperties(focusable = false),
        ) {
            // See the matching comment in AiProviderDropdown: Popup content stays registered
            // with the ambient SelectionContainer unless explicitly opted out, which crashes a
            // text-selection drag anywhere in the panel once this popup is open.
            DisableSelection {
                Column(
                    Modifier.width(width)
                        .background(tc.p, RoundedCornerShape(8.dp))
                        .border(1.dp, tc.br, RoundedCornerShape(8.dp))
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    HoverBox(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)),
                        onClick = onDiscoverModels,
                    ) {
                        AppText(
                            "↻ Find models",
                            color = tc.ac,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    when (discovery) {
                        is ModelDiscoveryResult.Available -> if (discovery.models.isNotEmpty()) {
                            // Only the list scrolls: "Find models" above and the manual entry below stay reachable.
                            ScrollColumnWithBar(
                                Modifier.fillMaxWidth().heightIn(max = AI_PICKER_LIST_MAX_HEIGHT),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                showBarOnlyWhenScrollable = true,
                            ) {
                                discovery.models.forEach { item ->
                                    val active = item.id == model
                                    HoverBox(
                                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)),
                                        baseBg = if (active) tc.abg else Color.Transparent,
                                        onClick = { open = false; onPickModel(item.id); onInteraction() },
                                    ) {
                                        AppText(
                                            item.displayName,
                                            color = if (active) tc.ac else tc.tx,
                                            fontSize = 11.sp,
                                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        } else {
                            AppText(
                                "No models were returned.",
                                color = tc.td,
                                fontSize = 10.sp,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                        is ModelDiscoveryResult.Unavailable -> AppText(
                            discovery.message,
                            color = tc.td,
                            fontSize = 10.sp,
                            maxLines = 3,
                            modifier = Modifier.padding(8.dp),
                        )
                        null -> AppText("Finding models…", color = tc.td, fontSize = 10.sp, modifier = Modifier.padding(8.dp))
                    }
                    Divider()
                    Row(
                        Modifier.fillMaxWidth().padding(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        InlineField(manualEntry, { manualEntry = it }, "Enter a model id", Modifier.weight(1f), fontSize = 11.sp)
                        AppButton("Use", onClick = { open = false; onPickModel(manualEntry.trim()); onInteraction() }, modifier = Modifier.height(26.dp))
                    }
                }
            }
        }
    }
    val toggle = {
        if (System.currentTimeMillis() >= suppressToggleUntilMs) {
            val opening = !open
            open = opening
            if (opening && discovery == null) onDiscoverModels()
            onInteraction()
        }
    }
    if (settingsStyle) {
        SettingsDropdownField(
            text = model.ifBlank { "Choose a model" },
            open = open,
            onClick = toggle,
            modifier = modifier,
            minWidth = 0.dp,
            textColor = if (model.isBlank()) tc.td else null,
            popup = popup,
        )
        return
    }
    Box(
        modifier.fillMaxWidth().onGloballyPositioned { coords ->
            fieldWidth = with(density) { coords.size.width.toDp() }
        },
    ) {
        HoverBox(
            modifier = Modifier.fillMaxWidth().height(28.dp)
                .clip(CORNER_SM)
                .background(tc.p2, CORNER_SM)
                .border(1.dp, tc.br, CORNER_SM),
            onClick = { toggle() },
        ) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                AppText(
                    model.ifBlank { "Choose a model" },
                    color = if (model.isBlank()) tc.td else tc.tx,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                AppText(if (open) "▲" else "▼", color = tc.td, fontSize = 9.sp)
            }
        }
        if (open) popup(fieldWidth, IntOffset(0, with(density) { 32.dp.roundToPx() }))
    }
}

/**
 * Compact choice menu for Codex model-provided reasoning efforts. [settingsStyle] draws the closed field as the Settings pages'
 * SettingsDropdownField (see AiProviderDropdown).
 */
@Composable
internal fun AiReasoningEffortDropdown(
    efforts: List<String>,
    selected: String,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    settingsStyle: Boolean = false,
    // Runs after every toggle, dismiss and pick, so the Settings dialog can take back the keyboard focus the popup left.
    onInteraction: () -> Unit = {},
) {
    val tc = tc()
    val density = LocalDensity.current
    var open by remember { mutableStateOf(false) }
    var fieldWidth by remember { mutableStateOf(0.dp) }
    var suppressToggleUntilMs by remember { mutableStateOf(0L) }
    val options = listOf("" to "Model default") + efforts.map { it to it.replaceFirstChar(Char::uppercase) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second ?: "Model default"
    val popup: @Composable (Dp, IntOffset) -> Unit = { width, popupOffset ->
        Popup(
            alignment = Alignment.TopStart,
            offset = popupOffset,
            onDismissRequest = {
                open = false
                suppressToggleUntilMs = System.currentTimeMillis() + 200
                onInteraction()
            },
            properties = PopupProperties(focusable = false),
        ) {
            DisableSelection {
                Column(
                    Modifier.width(width)
                        .background(tc.p, RoundedCornerShape(8.dp))
                        .border(1.dp, tc.br, RoundedCornerShape(8.dp))
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    options.forEach { (value, label) ->
                        val active = value == selected
                        HoverBox(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)),
                            baseBg = if (active) tc.abg else Color.Transparent,
                            onClick = { open = false; onPick(value); onInteraction() },
                        ) {
                            AppText(
                                label,
                                color = if (active) tc.ac else tc.tx,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
    if (settingsStyle) {
        SettingsDropdownField(
            text = selectedLabel,
            open = open,
            onClick = {
                if (System.currentTimeMillis() >= suppressToggleUntilMs) {
                    open = !open
                    onInteraction()
                }
            },
            modifier = modifier,
            minWidth = 0.dp,
            popup = popup,
        )
        return
    }
    Box(
        modifier.fillMaxWidth().onGloballyPositioned { coords ->
            fieldWidth = with(density) { coords.size.width.toDp() }
        },
    ) {
        HoverBox(
            modifier = Modifier.fillMaxWidth().height(28.dp)
                .clip(CORNER_SM)
                .background(tc.p2, CORNER_SM)
                .border(1.dp, tc.br, CORNER_SM),
            onClick = {
                if (System.currentTimeMillis() >= suppressToggleUntilMs) open = !open
            },
        ) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                AppText(
                    selectedLabel,
                    color = tc.tx,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                AppText(if (open) "▲" else "▼", color = tc.td, fontSize = 9.sp)
            }
        }
        if (open) popup(fieldWidth, IntOffset(0, with(density) { 32.dp.roundToPx() }))
    }
}

@Composable
private fun AiRunCard(
    run: AiRun,
    events: List<AiRunEvent>,
    onResolveConfirmation: (AiRun, AiToolConfirmation, Boolean) -> Boolean,
    onNavigateEvidence: (AiEvidence) -> Unit,
    onCopyText: (String) -> Unit,
) {
    val colors = tc()
    val assistantText = events.filterIsInstance<AiRunEvent.AssistantDelta>().joinToString(separator = "") { it.text }
    val traceEvents = events.filter {
        it !is AiRunEvent.AssistantDelta && it !is AiRunEvent.Usage && it !is AiRunEvent.ToolExecutionStarted && it !is AiRunEvent.UsageRequestStarted
    }
    val pendingConfirmationCount = events.filterIsInstance<AiRunEvent.ConfirmationRequired>()
        .count { run.isConfirmationPending(it.confirmation.id) }
    val usage = events.filterIsInstance<AiRunEvent.Usage>().lastOrNull()
    val isTerminal = events.any { it is AiRunEvent.Done || it is AiRunEvent.Error || it == AiRunEvent.Cancelled }

    // Closed by default - the trace is available on demand, but doesn't compete with the final
    // answer for attention while it's still visible.
    var expanded by remember(run.id) { mutableStateOf(false) }

    val traceScroll = rememberScrollState()
    // Same reasoning as the outer transcript scroll: only auto-follow while this run is still
    // adding steps, so reopening a finished run's trace later doesn't jump it to the bottom.
    LaunchedEffect(traceScroll, isTerminal) {
        if (isTerminal) return@LaunchedEffect
        snapshotFlow { traceScroll.maxValue }.collect { max -> traceScroll.scrollTo(max) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (run.userPrompt.isNotBlank()) {
            val promptLines = run.userPrompt.lines()
            var promptExpanded by remember(run.id) { mutableStateOf(false) }
            AiBubble("You", colors.ac.copy(.13f)) {
                val shownPrompt = if (promptLines.size <= 10 || promptExpanded) {
                    run.userPrompt
                } else {
                    promptLines.take(10).joinToString("\n")
                }
                AppText(shownPrompt, color = colors.tx, fontSize = 12.sp, maxLines = Int.MAX_VALUE)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppText(clockTimeLabel(run.sentAt), color = colors.td, fontSize = 9.sp)
                    if (promptLines.size > 10) {
                        HoverBox(
                            modifier = Modifier.clip(CORNER_SM)
                                .pointerHoverIcon(
                                    PointerIcon(AwtCursor.getPredefinedCursor(AwtCursor.HAND_CURSOR)),
                                    overrideDescendants = true,
                                ),
                            onClick = { promptExpanded = !promptExpanded },
                        ) {
                            DisableSelection {
                                AppText(
                                    if (promptExpanded) "See less" else "See more",
                                    color = colors.ac,
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        if (traceEvents.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                AiCollapsibleHeader(
                    "Investigation (${traceEvents.size} step${if (traceEvents.size == 1) "" else "s"})" +
                        if (pendingConfirmationCount > 0) " • Confirmation required ($pendingConfirmationCount)" else "",
                    expanded = expanded,
                    onToggle = { expanded = !expanded },
                )
                if (expanded) {
                    // In the tile the conversation is the one scrolling list: the investigation shows all its steps in it, with no scrollbar of its own.
                    val flat = LocalFlatLists.current
                    Box(Modifier.fillMaxWidth().then(if (flat) Modifier else Modifier.heightIn(max = 220.dp))) {
                        Column(
                            Modifier.then(if (flat) Modifier else Modifier.verticalScroll(traceScroll).padding(end = 10.dp)),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            traceEvents.forEach { event ->
                                when (event) {
                                    is AiRunEvent.ConfirmationRequired -> {
                                        if (run.isConfirmationPending(event.confirmation.id)) {
                                            AiConfirmationCard(run, event.confirmation, onResolveConfirmation)
                                        } else {
                                            AiTraceRow(event)
                                        }
                                    }
                                    is AiRunEvent.ToolCompleted -> {
                                        AiTraceRow(event)
                                        event.evidence.forEach { evidence -> AiEvidenceCard(evidence, onNavigateEvidence) }
                                    }
                                    else -> AiTraceRow(event)
                                }
                            }
                        }
                        if (!flat) ThinVerticalScrollbar(traceScroll, Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }
                }
            }
        }
        if (assistantText.isNotBlank()) {
            AiBubble("Assistant", colors.p2, onCopy = { onCopyText(assistantText) }) {
                // The renderer parses asynchronously. AiSidebarRuntime batches updates, so its
                // content only changes at a modest cadence while a provider is streaming.
                // retainState keeps the previously rendered Markdown visible while a reparse is in
                // flight - without it, each update briefly shows the loading placeholder, which
                // reads as the whole card flickering right as the final answer is written.
                val markdownState = rememberMarkdownState(content = assistantText, retainState = true)
                Markdown(
                    markdownState,
                    colors = aiMarkdownColors(colors),
                    typography = aiMarkdownTypography(colors),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        AiRunTimingRow(run, isTerminal, usage, run.toolCallBudget.snapshot())
    }
}

@Composable
private fun AiRunTimingRow(
    run: AiRun,
    isTerminal: Boolean,
    usage: AiRunEvent.Usage?,
    budget: AiToolBudgetSnapshot,
) {
    val colors = tc()
    // Ticks once a second while active so "running Xs" advances live; freezes once terminal since
    // run.completedAt is then fixed and no further ticks are scheduled.
    var liveNow by remember(run.id) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(run.id, isTerminal) {
        while (!isTerminal) {
            delay(1000)
            liveNow = System.currentTimeMillis()
        }
    }
    val firstResponseAt = run.firstResponseAt
    val elapsedEnd = run.completedAt ?: liveNow
    val parts = buildList {
        add("Sent ${clockTimeLabel(run.sentAt)}")
        firstResponseAt?.let { add("first reply after ${formatDuration(it - run.sentAt)}") }
        val elapsed = formatDuration(elapsedEnd - run.sentAt)
        add(if (run.completedAt != null) "took $elapsed" else "running $elapsed")
    }
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        AppText(parts.joinToString(" · "), color = colors.td, fontSize = 9.sp, maxLines = 2)
        AppText(
            "MCP calls: analysis/ops ${budget.evidenceUsed}/${budget.evidenceBudget} · " +
                "Notes writes unlimited (${budget.notesWritesUsed}) · annotation reads unlimited · " +
                "${budget.returnedChars} chars returned · ${budget.truncatedResults} truncated",
            color = colors.td,
            fontSize = 9.sp,
            maxLines = 2,
        )
        usage?.let {
            UsageTokenRows(it, colors)
        }
    }
}

@Composable
private fun UsageTokenRows(usage: AiRunEvent.Usage, colors: ThemeColors) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        usageTokenLines(usage).forEach { line ->
            AppText(line, color = colors.td, fontSize = 9.sp, maxLines = 2, overflow = TextOverflow.Clip)
        }
    }
}

private fun usageTokenLines(usage: AiRunEvent.Usage): List<String> = buildList {
    add(
        buildString {
            append("Input: ")
            append(usage.inputTokens?.let { "$it tokens" } ?: "unavailable")
            usage.cachedInputTokens?.takeIf { it > 0 && usage.cachedInputIncludedInInput == true }?.let { cached ->
                append(" (")
                append(cached)
                append(" cached)")
            }
        },
    )
    usage.cachedInputTokens?.takeIf { it > 0 && usage.cachedInputIncludedInInput == false }?.let { cached ->
        add("Cached input: $cached tokens (reported separately from input)")
    }
    usage.cacheCreationInputTokens?.takeIf { it > 0 }?.let { created -> add("Cache creation input: $created tokens") }
    add(
        buildString {
            append("Output: ")
            append(usage.outputTokens?.let { "$it tokens" } ?: "unavailable")
            usage.reasoningOutputTokens?.takeIf { it > 0 }?.let { reasoning ->
                append(" (")
                append(reasoning)
                append(" reasoning)")
            }
        },
    )
    add("Total: ${usage.totalTokens?.let { "$it tokens" } ?: "unavailable"}")
}

private fun clockTimeLabel(epochMs: Long): String =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(epochMs))

@Composable
private fun AiEvidenceCard(evidence: AiEvidence, onNavigate: (AiEvidence) -> Unit) {
    val colors = tc()
    val label = when (evidence) {
        is AiEvidence.LogRows -> {
            val preview = evidence.lineIds.take(3).joinToString(", ")
            "Evidence: log line${if (evidence.lineIds.size == 1) "" else "s"} $preview"
        }
        is AiEvidence.Source -> "Evidence: ${evidence.methodName} (${evidence.filePath.substringAfterLast('/')}:${evidence.callLine})"
        is AiEvidence.Note -> "Evidence: note ${evidence.blockId}"
    }
    Box(
        Modifier.fillMaxWidth().background(colors.ac.copy(.08f), CORNER_SM)
            .border(1.dp, colors.ac.copy(.35f), CORNER_SM).padding(5.dp),
    ) {
        AppButton(label, onClick = { onNavigate(evidence) }, variant = ButtonVariant.Ghost, modifier = Modifier.fillMaxWidth().height(25.dp))
    }
}

// The renderer's own defaults pull from MaterialTheme.colorScheme/typography, which resolve to
// Material3's stock light baseline (57sp display headings) since this app never installs a
// MaterialTheme - it has its own ThemeColors/tc() system instead. Map assistant Markdown onto
// that same compact scale so headings and body text read like the rest of the sidebar.
@Composable
private fun aiMarkdownColors(colors: ThemeColors) = markdownColor(
    text = colors.tx,
    codeBackground = colors.p2,
    inlineCodeBackground = colors.p2,
    dividerColor = colors.br,
    tableBackground = colors.p2,
)

@Composable
private fun aiMarkdownTypography(colors: ThemeColors): MarkdownTypography {
    val body = TextStyle(color = colors.tx, fontSize = 12.sp, fontFamily = LocalUiFontFamily.current)
    val code = TextStyle(color = colors.tx, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    val heading = body.copy(fontWeight = FontWeight.SemiBold)
    return markdownTypography(
        h1 = heading.copy(fontSize = 15.sp),
        h2 = heading.copy(fontSize = 14.sp),
        h3 = heading.copy(fontSize = 13.sp),
        h4 = heading.copy(fontSize = 12.sp),
        h5 = heading.copy(fontSize = 12.sp),
        h6 = heading.copy(fontSize = 12.sp),
        text = body,
        code = code,
        inlineCode = code,
        quote = body.copy(fontStyle = FontStyle.Italic),
        paragraph = body,
        ordered = body,
        bullet = body,
        list = body,
        table = body,
    )
}

@Composable
private fun AiBubble(
    label: String,
    background: Color,
    onCopy: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val colors = tc()
    Column(
        Modifier.fillMaxWidth().background(background, CORNER_MD).border(0.5.dp, colors.br, CORNER_MD).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(label, color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            onCopy?.let { copy ->
                HoverBox(modifier = Modifier.size(20.dp).clip(CORNER_SM), onClick = copy) {
                    Icon(
                        Icons.Outlined.ContentCopy,
                        contentDescription = "Copy",
                        tint = colors.td,
                        modifier = Modifier.size(13.dp).align(Alignment.Center),
                    )
                }
            }
        }
        content()
    }
}

@Composable
private fun AiTraceRow(event: AiRunEvent) {
    val colors = tc()
    val text = when (event) {
        is AiRunEvent.Status -> event.text
        is AiRunEvent.AgentProgress -> "Agent progress: ${event.text}"
        is AiRunEvent.ToolRequested -> "Using tool: ${event.call.name}"
        is AiRunEvent.ToolCompleted -> buildString {
            append("Tool finished: ${event.call.name}")
            append(" • Analysis/ops ${event.budget.evidenceUsed}/${event.budget.evidenceBudget}")
            append(" • Notes writes unlimited (${event.budget.notesWritesUsed}); annotation reads unlimited")
            append(" • ${event.resultChars} chars returned")
            if (event.resultTruncated) append(" • result truncated")
            append(" • ${event.budget.truncatedResults} truncated total")
        }
        is AiRunEvent.Error -> event.message
        AiRunEvent.Cancelled -> "Request stopped."
        AiRunEvent.Done -> "Done"
        else -> return
    }
    val color = if (event is AiRunEvent.Error) DANGER_RED else colors.td
    AppText(
        text,
        color = color,
        fontSize = 10.sp,
        maxLines = if (event is AiRunEvent.AgentProgress) 5 else 2,
        modifier = Modifier.padding(horizontal = 3.dp),
    )
}

@Composable
private fun AiConfirmationCard(
    run: AiRun,
    confirmation: AiToolConfirmation,
    onResolve: (AiRun, AiToolConfirmation, Boolean) -> Boolean,
) {
    val colors = tc()
    Column(
        Modifier.fillMaxWidth().background(DANGER_RED.copy(.10f), CORNER_SM)
            .border(1.dp, DANGER_RED.copy(.45f), CORNER_SM).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        AppText("Confirmation required", color = colors.tx, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        AppText(confirmation.description, color = colors.td, fontSize = 11.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AppButton("Allow", onClick = { onResolve(run, confirmation, true) }, variant = ButtonVariant.Primary)
            AppButton("Deny", onClick = { onResolve(run, confirmation, false) }, variant = ButtonVariant.Secondary)
        }
    }
}

@Composable
private fun AiPromptComposer(
    tabId: String,
    prompt: String,
    editorHeightDp: Float,
    onEditorHeightChange: (Float) -> Unit,
    running: AiRun?,
    retryAvailable: Boolean,
    customCommands: List<CustomAiCommand>,
    pendingContextRequest: AiContextRequest?,
    onConsumeContextRequest: (String) -> Unit,
    onPromptChange: (String) -> Unit,
    onSend: (AiComposerSubmission) -> Boolean,
    onStop: () -> Unit,
    voiceSupported: Boolean,
    voiceCoordinator: VoiceInputSessionCoordinator,
    voiceTargetId: String,
    voiceState: VoiceInputState,
    onRetry: () -> Unit,
) {
    val colors = tc()
    val density = LocalDensity.current
    // Custom commands intentionally win name collisions, matching resolveSlashCommand(). This
    // preserves an existing user's /name behavior after predefined commands were introduced.
    val availableCommands = remember(customCommands) {
        buildList {
            addAll(customCommands.map { AiChipCommand.Custom(it) })
            addAll(AiQuickAction.entries.filter { action ->
                customCommands.none { it.name.equals(action.slashName, ignoreCase = true) }
            }.map { AiChipCommand.Predefined(it) })
        }
    }
    // While the field holds only "/" plus a still-being-typed name (no space/newline yet), offer
    // matching commands. Accepted commands become chips, leaving this field for the user's
    // follow-up request rather than showing the slash token as ordinary text.
    val slashQuery = remember(prompt) {
        val typed = prompt.trimStart()
        if (typed.startsWith("/") && !typed.contains(' ') && !typed.contains('\n')) typed.drop(1) else null
    }
    val suggestions = remember(slashQuery, availableCommands) {
        if (slashQuery == null) emptyList() else availableCommands.filter {
            it.displayName.removePrefix("/").startsWith(slashQuery, ignoreCase = true)
        }
    }
    var selectedIndex by remember { mutableStateOf(0) }
    // Reset the keyboard highlight whenever the suggestion set itself changes (new query, list
    // reloaded) - keeps the highlight from pointing at a now-different item after the list shifts.
    LaunchedEffect(suggestions.map { it.displayName }) { selectedIndex = 0 }
    var fieldWidthPx by remember { mutableStateOf(0) }
    var popupHeightPx by remember { mutableStateOf(0) }
    val promptScroll = rememberScrollState()
    var promptViewportHeightPx by remember { mutableStateOf(0) }
    var promptLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var promptValue by remember(tabId) { mutableStateOf(TextFieldValue(prompt, TextRange(prompt.length))) }
    var selectedCommand by remember(tabId) { mutableStateOf<AiChipCommand?>(null) }
    var contextLineIds by remember(tabId) { mutableStateOf(emptyList<Int>()) }
    val replacePromptValue = rememberUpdatedState<(TextFieldValue) -> Unit> { updated ->
        promptValue = updated
        onPromptChange(updated.text)
    }
    val latestPromptValue = rememberUpdatedState(promptValue)
    // Registered for as long as the composer exists (not just while the microphone is drawn), so a transcript that finishes
    // after a run starts still lands in the prompt.
    val dictation = if (voiceSupported) {
        rememberDictationControl(
            targetId = voiceTargetId,
            enabled = true,
            onTranscript = { transcript ->
                val appended = appendVoiceTranscript(latestPromptValue.value.text, transcript)
                replacePromptValue.value(TextFieldValue(appended, TextRange(appended.length)))
            },
        )
    } else {
        null
    }

    // The string belongs to the tab-level composer state, while TextFieldValue keeps the cursor
    // location necessary to reveal the line currently being edited.
    LaunchedEffect(prompt) {
        if (prompt != promptValue.text) promptValue = TextFieldValue(prompt, TextRange(prompt.length))
    }
    LaunchedEffect(promptValue, promptLayout, promptViewportHeightPx) {
        val layout = promptLayout ?: return@LaunchedEffect
        if (promptViewportHeightPx == 0) return@LaunchedEffect
        val caretBottom = layout.getCursorRect(promptValue.selection.end).bottom
        val target = (caretBottom - promptViewportHeightPx + with(density) { 12.dp.toPx() })
            .roundToInt()
            .coerceIn(0, promptScroll.maxValue)
        promptScroll.animateScrollTo(target)
    }

    // Context-menu requests are deliberately consumed only by their owning tab's composer. They
    // merge so the user can add several selections before writing one question, and are rendered
    // as a removable chip rather than silently changing the next AI request.
    LaunchedEffect(pendingContextRequest?.id, tabId) {
        val request = pendingContextRequest ?: return@LaunchedEffect
        if (request.tabId != tabId) return@LaunchedEffect
        contextLineIds = (contextLineIds + request.lineIds).distinct().sorted()
        onConsumeContextRequest(request.id)
    }

    fun acceptSuggestion(command: AiChipCommand) {
        selectedCommand = command
        onPromptChange("")
    }

    fun send(): Boolean {
        val accepted = onSend(AiComposerSubmission(prompt, selectedCommand, contextLineIds))
        if (accepted) {
            selectedCommand = null
            contextLineIds = emptyList()
        }
        return accepted
    }

    // On the card, like the Notes tile's button bar and the log toolbar (TileToolbarStyle.kt): no band, no border of its own; the field,
    // the mic and the hint row use the toolbar controls' border, radius and TILE_HEADER_GAP_DP.
    Column(
        Modifier.fillMaxWidth().testTag("ai-composer").padding(horizontal = TILE_TOOLBAR_PADDING_DP.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(TILE_HEADER_GAP_DP.dp),
    ) {
        if (selectedCommand != null || contextLineIds.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                selectedCommand?.let { command ->
                    AiComposerChip(command.displayName, colors.ac) { selectedCommand = null }
                }
                if (contextLineIds.isNotEmpty()) {
                    val label = if (contextLineIds.size == 1) {
                        "Line ${contextLineIds.single()}"
                    } else {
                        "${contextLineIds.size} lines"
                    }
                    AiComposerChip(label, colors.ac) { contextLineIds = emptyList() }
                }
            }
        }
        Box(
            Modifier.fillMaxWidth().height(editorHeightDp.dp).testTag("ai-prompt-field")
                .onGloballyPositioned { fieldWidthPx = it.size.width }
                .onSizeChanged { promptViewportHeightPx = it.height },
        ) {
            androidx.compose.foundation.text.BasicTextField(
                value = promptValue,
                onValueChange = {
                    promptValue = it
                    onPromptChange(it.text)
                },
                textStyle = TextStyle(color = colors.tx, fontSize = 12.sp, fontFamily = LocalUiFontFamily.current),
                cursorBrush = SolidColor(colors.ac),
                onTextLayout = { promptLayout = it },
                modifier = Modifier.fillMaxSize()
                    .background(colors.bg, CORNER_MD).border(0.5.dp, colors.br, CORNER_MD)
                    .padding(start = 7.dp, top = 7.dp, end = 28.dp, bottom = 7.dp)
                    .verticalScroll(promptScroll)
                    // Runs before BasicTextField's own key handling (arrow-key cursor movement,
                    // Enter-inserts-newline), so it can steal command-list navigation and the
                    // composer-wide Ctrl/Cmd+Enter send shortcut.
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        if (event.key == Key.Escape && voiceCoordinator.isOwner(voiceTargetId)) {
                            voiceCoordinator.cancel(voiceTargetId)
                            true
                        } else if (event.key == Key.Escape && suggestions.isNotEmpty()) {
                            onPromptChange("")
                            true
                        } else if ((event.isCtrlPressed || event.isMetaPressed) && event.key == Key.Enter) {
                            send()
                            true
                        } else if (suggestions.isEmpty()) {
                            false
                        } else {
                            when (event.key) {
                                Key.DirectionDown -> {
                                    selectedIndex = (selectedIndex + 1).coerceAtMost(suggestions.lastIndex)
                                    true
                                }
                                Key.DirectionUp -> {
                                    selectedIndex = (selectedIndex - 1).coerceAtLeast(0)
                                    true
                                }
                                Key.Enter, Key.Tab -> {
                                    acceptSuggestion(suggestions[selectedIndex.coerceIn(0, suggestions.lastIndex)])
                                    true
                                }
                                else -> false
                            }
                        }
                    },
                decorationBox = { inner ->
                    if (prompt.isBlank()) AppText("Ask about this log tab…", color = colors.td, fontSize = 12.sp)
                    inner()
                },
            )
            ThinVerticalScrollbar(
                promptScroll,
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(top = if (prompt.isBlank()) 4.dp else 24.dp, bottom = 4.dp),
            )
            if (prompt.isNotBlank()) {
                SquareIconButton(
                    "×",
                    fontSize = 12.sp,
                    onClick = { onPromptChange("") },
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                    size = 16.dp,
                )
            }
            // The handle on the field's top edge: an invisible strip with the vertical-resize cursor, like the tile splitters. Dragging up makes the
            // field taller (the conversation above it gives way), double-click puts it back to its starting height. It stops short of the clear button.
            val currentHeight = rememberUpdatedState(editorHeightDp)
            val currentChange = rememberUpdatedState(onEditorHeightChange)
            Box(
                Modifier.align(Alignment.TopStart).fillMaxWidth().padding(end = 28.dp).height(COMPOSER_HANDLE_DP.dp)
                    .testTag("ai-prompt-resize")
                    .semantics { contentDescription = "Resize message box" }
                    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { currentChange.value(COMPOSER_EDITOR_HEIGHT_DP.toFloat()) }) },
            ) {
                VDivider(showLine = false) { delta -> currentChange.value(currentHeight.value - delta) }
            }
            if (suggestions.isNotEmpty()) {
                Popup(
                    alignment = Alignment.TopStart,
                    // Floats above the field: popup's own top-left is placed at the field's
                    // top-left, then shifted up by the popup's own measured height (plus a small
                    // gap) so its bottom edge lands just above the field instead of overlapping it.
                    offset = IntOffset(0, -(popupHeightPx + with(density) { 4.dp.roundToPx() })),
                    onDismissRequest = {},
                    properties = PopupProperties(focusable = false),
                ) {
                    DisableSelection {
                        Column(
                            Modifier
                                .width(with(density) { fieldWidthPx.toDp() })
                                .heightIn(max = 220.dp)
                                .onSizeChanged { popupHeightPx = it.height }
                                .background(colors.bg, RoundedCornerShape(8.dp))
                                .border(1.dp, colors.br, RoundedCornerShape(8.dp))
                                .verticalScroll(rememberScrollState())
                                .padding(4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            suggestions.forEachIndexed { index, command ->
                                val active = index == selectedIndex
                                HoverBox(
                                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)),
                                    baseBg = if (active) colors.abg else Color.Transparent,
                                    onClick = { acceptSuggestion(command) },
                                ) {
                                    AppText(
                                        command.displayName,
                                        color = if (active) colors.ac else colors.tx,
                                        fontSize = 11.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(TILE_HEADER_GAP_DP.dp), verticalAlignment = Alignment.CenterVertically) {
            if (running == null) {
                AppButton(
                    "Send",
                    onClick = { send() },
                    variant = ButtonVariant.Primary,
                    enabled = prompt.isNotBlank() || selectedCommand != null,
                )
                if (dictation != null) DictationMic(dictation, size = COMPOSER_MIC_SIZE, standalone = true, outlined = true)
                if (retryAvailable) AppButton("Retry", onClick = onRetry, variant = ButtonVariant.Secondary)
                ComposerHint(voiceSupported, voiceState, dictation)
            } else {
                AppButton("Stop", onClick = onStop, variant = ButtonVariant.Secondary, isDanger = true)
                AppText("Esc to stop", color = colors.td, fontSize = COMPOSER_HINT_SP.sp)
            }
        }
    }
}

/** The composer's text field starts this tall (dp) in every tile, and is never shorter: the conversation above it takes whatever the tile gives. */
private const val COMPOSER_EDITOR_HEIGHT_DP = 60

// The most the field is made tall: this share of the tile body (the conversation keeps the rest, with the buttons under the field).
private const val COMPOSER_MAX_BODY_SHARE = 0.6f
private const val COMPOSER_FALLBACK_BODY_DP = 440f

// The resize handle's height on the field's top edge.
private const val COMPOSER_HANDLE_DP = 8

/** The tallest (dp) the message box may be made in a tile body [bodyHeightDp] tall (a fixed body where there is no tile), never under its starting height. */
internal fun composerEditorMaxDp(bodyHeightDp: Float?): Float =
    ((bodyHeightDp?.takeIf { it > 0f } ?: COMPOSER_FALLBACK_BODY_DP) * COMPOSER_MAX_BODY_SHARE).coerceAtLeast(COMPOSER_EDITOR_HEIGHT_DP.toFloat())

// As tall as the buttons beside it (an AppButton is 24 dp: 12 sp text + 5 dp padding above and below).
private val COMPOSER_MIC_SIZE = 24.dp
private const val COMPOSER_HINT_SP = 11

/** The line beside the composer's buttons: the send shortcut, or the live dictation status with its elapsed time. */
@Composable
private fun RowScope.ComposerHint(voiceSupported: Boolean, voiceState: VoiceInputState, dictation: DictationControl?) {
    val colors = tc()
    val hint = if (!voiceSupported) "Ctrl/Cmd + Enter to send" else when (voiceState) {
        // Reading the elapsed time here keeps the ticking clock inside this small scope.
        is VoiceInputState.Recording -> "Recording ${formatDictationElapsed(dictation?.elapsedSeconds() ?: 0)} — click stop or Esc"
        VoiceInputState.Transcribing -> "Transcribing…"
        is VoiceInputState.Failed -> voiceState.message
        else -> "Ctrl/Cmd + Enter to send"
    }
    AppText(
        hint,
        color = if (voiceSupported && voiceState is VoiceInputState.Failed) DANGER_RED else colors.td,
        fontSize = COMPOSER_HINT_SP.sp,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f, fill = false),
    )
}

@Composable
private fun AiComposerChip(label: String, color: Color, onRemove: () -> Unit) {
    HoverBox(
        modifier = Modifier.clip(CORNER_SM)
            .background(color.copy(.13f), CORNER_SM)
            .border(1.dp, color.copy(.4f), CORNER_SM),
        onClick = onRemove,
    ) {
        Row(
            Modifier.padding(start = 7.dp, end = 5.dp, top = 2.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(label, color = color, fontSize = 11.sp, fontFamily = MONO, maxLines = 1, overflow = TextOverflow.Ellipsis)
            AppText("×", color = color.copy(.75f), fontSize = 14.sp)
        }
    }
}
