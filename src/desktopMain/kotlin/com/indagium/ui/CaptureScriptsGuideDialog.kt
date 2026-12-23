@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.indagium.model.DANGER_RED
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.rememberMarkdownState
import kotlinx.coroutines.delay
import org.intellij.markdown.ast.ASTNode
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File

private val GUIDE_DIALOG_WIDTH = 920.dp
private val GUIDE_DIALOG_HEIGHT = 700.dp
private val GUIDE_DIALOG_MARGIN = 24.dp
private const val GUIDE_COPIED_FEEDBACK_MS = 1_500L
private val GUIDE_TABLE_CELL_WIDTH = 120.dp
private val GUIDE_TABLE_CELL_PADDING = 8.dp

/** The guide dialog's design size, shrunk to leave [GUIDE_DIALOG_MARGIN] free on every side of a window of the given size. */
internal fun captureGuideDialogSize(windowWidth: Dp, windowHeight: Dp): DpSize {
    val width = if (windowWidth > 0.dp) (windowWidth - GUIDE_DIALOG_MARGIN * 2).coerceIn(0.dp, GUIDE_DIALOG_WIDTH) else GUIDE_DIALOG_WIDTH
    val height = if (windowHeight > 0.dp) (windowHeight - GUIDE_DIALOG_MARGIN * 2).coerceIn(0.dp, GUIDE_DIALOG_HEIGHT) else GUIDE_DIALOG_HEIGHT
    return DpSize(width, height)
}

/** What the guide's code blocks do outside the dialog: tests replace these so no system clipboard or file dialog is touched. */
internal class CaptureGuideActions(
    /** Puts text on the clipboard. */
    val copy: (String) -> Unit = { text -> runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) } },
    /** Asks the user where to save a script: the suggested file name and the folder to start in. Null when the user cancels. */
    val chooseSaveFile: (suggestedName: String, initialDirectory: File?) -> File? = { name, directory ->
        pickSaveFile("Save script", name, directory)
    },
    /** The folder the save dialog starts in. */
    val initialDirectory: () -> File? = { null },
)

private val LocalCaptureGuideActions = staticCompositionLocalOf { CaptureGuideActions() }

/** Gives a code block's buttons a way to take the dialog's keyboard focus back after a click. */
private val LocalCaptureGuideReclaimFocus = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * The Capture scripts guide: a same-window dialog laid on top of whatever opened it (a configuration dialog included), so closing it
 * returns to that dialog. [windowSize] is the main window's size in pixels; null uses this window's own.
 */
@Composable
internal fun CaptureScriptsGuideDialog(
    page: CaptureGuidePage,
    onSelectPage: (CaptureGuidePage) -> Unit,
    onClose: () -> Unit,
    actions: CaptureGuideActions = CaptureGuideActions(),
    windowSize: IntSize? = null,
    readPage: (CaptureGuidePage) -> String? = ::loadCaptureGuidePage,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CaptureScriptsGuideContent(page, onSelectPage, onClose, actions, windowSize, readPage)
    }
}

/** The dialog's body, without the dialog layer around it (the tests render this directly). */
@Composable
internal fun CaptureScriptsGuideContent(
    page: CaptureGuidePage,
    onSelectPage: (CaptureGuidePage) -> Unit,
    onClose: () -> Unit,
    actions: CaptureGuideActions = CaptureGuideActions(),
    windowSize: IntSize? = null,
    readPage: (CaptureGuidePage) -> String? = ::loadCaptureGuidePage,
) {
    val tc = tc()
    val shape = RoundedCornerShape(8.dp)
    val density = LocalDensity.current
    val windowPx = windowSize ?: LocalWindowInfo.current.containerSize
    val size = with(density) { captureGuideDialogSize(windowPx.width.toDp(), windowPx.height.toDp()) }
    // The dialog has clickable children, and a clicked one keeps keyboard focus. Taking it back after each click keeps Esc working.
    val rootFocus = remember { FocusRequester() }
    val reclaimFocus = remember { { runCatching { rootFocus.requestFocus() }; Unit } }
    LaunchedEffect(Unit) { reclaimFocus() }
    CompositionLocalProvider(
        LocalCaptureGuideActions provides actions,
        LocalCaptureGuideReclaimFocus provides reclaimFocus,
    ) {
        Column(
            Modifier.size(size.width, size.height)
                .clip(shape)
                .background(tc.p)
                .border(1.dp, tc.br, shape)
                .testTag("capture-guide")
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onClose()
                        true
                    } else {
                        false
                    }
                }
                .focusRequester(rootFocus)
                .focusable(),
        ) {
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(start = 20.dp, end = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppText("Capture scripts guide", color = tc.tx, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                CloseButton(onClick = onClose)
            }
            Divider()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier.width(180.dp).fillMaxHeight().background(tc.p).padding(vertical = 12.dp, horizontal = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    CaptureGuidePage.entries.forEach { entry ->
                        GuideNavItem(entry, selected = entry == page) {
                            onSelectPage(entry)
                            reclaimFocus()
                        }
                    }
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(tc.br))
                Box(Modifier.weight(1f).fillMaxHeight().background(tc.bg)) {
                    key(page) { GuidePageBody(page, readPage) }
                }
            }
            Divider()
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppButton("Close", onClose, ButtonVariant.Primary, modifier = Modifier.testTag("capture-guide-close"))
            }
        }
    }
}

@Composable
private fun GuideNavItem(page: CaptureGuidePage, selected: Boolean, onClick: () -> Unit) {
    val tc = tc()
    var hovered by remember { mutableStateOf(false) }
    val itemShape = RoundedCornerShape(6.dp)
    Row(
        Modifier.fillMaxWidth().height(28.dp)
            .testTag("capture-guide-nav-${page.name}")
            .clip(itemShape)
            .background(
                when {
                    selected -> tc.abg
                    hovered -> tc.hv
                    else -> Color.Transparent
                },
            )
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppText(
            page.title,
            color = if (selected) tc.tx else tc.ts,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@Composable
private fun GuidePageBody(page: CaptureGuidePage, readPage: (CaptureGuidePage) -> String?) {
    val tc = tc()
    val content = remember(page) { readPage(page) }
    ScrollColumnWithBar(
        Modifier.fillMaxSize().testTag("capture-guide-page-${page.name}"),
        contentPadding = PaddingValues(start = 24.dp, top = 16.dp, end = 12.dp, bottom = 20.dp),
        endGutter = 8.dp,
        showBarOnlyWhenScrollable = true,
    ) {
        if (content == null) {
            AppText("This page could not be loaded.", color = DANGER_RED, fontSize = 12.sp, maxLines = Int.MAX_VALUE)
        } else {
            val components = remember {
                markdownComponents(
                    codeFence = { model -> GuideCodeFenceBlock(model.content, model.node) },
                    table = { model -> GuideTable(model.content, model.node, model.typography.table) },
                )
            }
            Markdown(
                rememberMarkdownState(content = content),
                colors = updateMarkdownColors(tc),
                typography = updateMarkdownTypography(tc),
                dimens = markdownDimens(tableCellWidth = GUIDE_TABLE_CELL_WIDTH, tableCellPadding = GUIDE_TABLE_CELL_PADDING),
                components = components,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The library's table, with its cells allowed to wrap: its default clips each cell to one line, which would cut the guide's text. */
@Composable
private fun GuideTable(content: String, node: ASTNode, style: TextStyle) {
    MarkdownTable(
        content, node, style,
        headerBlock = { text, header, width, cellStyle ->
            MarkdownTableHeader(text, header, width, cellStyle, maxLines = Int.MAX_VALUE, overflow = TextOverflow.Clip)
        },
        rowBlock = { text, row, width, cellStyle ->
            MarkdownTableRow(text, row, width, cellStyle, maxLines = Int.MAX_VALUE, overflow = TextOverflow.Clip)
        },
    )
}

/** A fenced code block: a header with the file name (or the language) and Copy, plus Save as… for a block that names a file. */
@Composable
private fun GuideCodeFenceBlock(content: String, node: ASTNode) {
    val fence = remember(content, node) { guideCodeFence(content, node) } ?: return
    val tc = tc()
    val actions = LocalCaptureGuideActions.current
    val reclaim = LocalCaptureGuideReclaimFocus.current
    var copied by remember(fence) { mutableStateOf(false) }
    var saveMessage by remember(fence) { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(GUIDE_COPIED_FEEDBACK_MS)
            copied = false
        }
    }
    val blockShape = RoundedCornerShape(6.dp)
    Column(
        Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(blockShape).background(tc.p2).border(1.dp, tc.br, blockShape)
            .testTag("capture-guide-fence"),
    ) {
        Row(
            Modifier.fillMaxWidth().background(tc.hv).padding(start = 10.dp, end = 6.dp, top = 3.dp, bottom = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(
                fence.info.fileName ?: fence.info.language.orEmpty(),
                color = tc.ts, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).testTag("capture-guide-fence-title"),
            )
            fence.info.fileName?.let { fileName ->
                AppButton(
                    "Save as…",
                    {
                        saveMessage = saveGuideFence(actions, fileName, fence.code)
                        reclaim()
                    },
                    ButtonVariant.Secondary, modifier = Modifier.testTag("capture-guide-fence-save"),
                )
            }
            AppButton(
                if (copied) "Copied" else "Copy",
                {
                    actions.copy(fence.code)
                    copied = true
                    reclaim()
                },
                ButtonVariant.Secondary, modifier = Modifier.testTag("capture-guide-fence-copy"),
            )
        }
        saveMessage?.let { (message, ok) ->
            AppText(
                message, color = if (ok) tc.ts else DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp).testTag("capture-guide-fence-save-message"),
            )
        }
        SelectionContainer {
            AppText(
                fence.code, color = tc.tx, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = Int.MAX_VALUE,
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(10.dp).testTag("capture-guide-fence-code"),
            )
        }
    }
}

/** Asks where to save, then writes the script. Returns the line to show under the header, and whether it is a success. */
private fun saveGuideFence(actions: CaptureGuideActions, fileName: String, code: String): Pair<String, Boolean>? {
    val target = actions.chooseSaveFile(fileName, actions.initialDirectory()) ?: return null
    return saveGuideScript(target, code).fold(
        onSuccess = { "Saved to ${target.absolutePath}" to true },
        onFailure = { "Could not save ${target.name}: ${it.message ?: it::class.java.simpleName}" to false },
    )
}

/**
 * A link-style button that opens the Capture scripts guide on [page]. Used by the capture launcher's pickers and configuration dialogs.
 * [onReclaimFocus] gives the screen's own key handler its focus back, as the other launcher buttons do.
 */
@Composable
internal fun CaptureGuideLink(state: AppState, label: String, page: CaptureGuidePage, tag: String, onReclaimFocus: () -> Unit = {}) {
    AccentLink(label, onClick = { state.openCaptureGuide(page); onReclaimFocus() }, modifier = Modifier.testTag(tag))
}
