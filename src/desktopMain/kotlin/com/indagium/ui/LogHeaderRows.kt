@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.indagium.ui

import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.model.DANGER_RED
import com.indagium.model.LogEntry
import com.indagium.model.LogItem
import com.indagium.model.LogLevel
import com.indagium.model.LogTab
import com.indagium.model.ManualCollapseDirection
import com.indagium.model.displaySeverityText
import com.indagium.model.entry
import com.indagium.utils.formatDelta
import com.indagium.utils.formatSignedDelta

// The collapsible group header rows of the log view (sequence, manual collapse, stack trace) and
// the gutter cells they share with plain rows.

// Δt gutter cell tints itself this color when the gap since the previous visible row is at least
// this long — a fixed v1 threshold; a user-configurable one is out of scope.
private const val DELTA_WARN_THRESHOLD_MS = 1000L

// Shared expand/collapse toggle for the group header rows and structured records — a rounded
// hover background gives it the same "clickable chip" affordance as other icon buttons in the app
// (e.g. HoverBox usages elsewhere), instead of a bare glyph with no feedback until the click lands.
@Composable
internal fun CollapseChevron(
    expanded: Boolean, color: Color, onClick: () -> Unit, modifier: Modifier = Modifier.size(24.dp),
) {
    HoverBox(
        modifier = modifier.clip(RoundedCornerShape(6.dp)),
        hoverBg = color.copy(alpha = 0.18f),
        onClick = onClick,
    ) {
        Icon(
            if (expanded) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight,
            contentDescription = null, tint = color,
            modifier = Modifier.align(Alignment.Center).size(16.dp),
        )
    }
}

// Shared, empty tid-map gutter reservation for the group header row —
// mirrors LogRow's own leading `hasTidMap` spacer (see its doc comment), first in the Row so the
// header's row-number/Δt gutters and text line up with the body rows below it exactly the way they
// already do for showRowNumbers/showTimeDelta.
@Composable
private fun HeaderTidMapGutterCell(hasTidMap: Boolean) {
    if (hasTidMap) Spacer(Modifier.width(TID_MAP_HIT_WIDTH))
}

// Row-number gutter of a group header row. The header entry is
// still a real log entry, so it uses its stable parse-order ID just like LogRow.
@Composable
private fun HeaderRowNumberCell(
    showRowNumbers: Boolean,
    entryId: Int,
    tab: LogTab,
    mono: FontFamily,
    tc: ThemeColors,
) {
    if (!showRowNumbers) return
    val fontSize = baseSp()
    val numColWidth = rowNumberColumnWidth(fontSize.value, tab.logData.size.toString().length)
    Box(Modifier.width(numColWidth + ROW_NUM_GAP).padding(end = ROW_NUM_GAP)) {
        AppText(
            entryId.toString(),
            color = tc.td, fontSize = fontSize, fontFamily = mono, maxLines = 1,
            overflow = TextOverflow.Clip,
            modifier = Modifier.align(Alignment.CenterStart),
        )
    }
}

// Δt gutter cell shared by plain log rows and group header rows: width from
// timeDeltaColumnWidth, a warning tint for a long gap, "—" when there is no baseline. A header
// uses its OWN entry (its ts is what deltaMs was already computed against upstream, same as any
// other item — see the itemsIndexed lambda's shared deltaMs block).
//
// Positioned immediately after the row-number gutter, so enabling both settings keeps the two
// gutters in the same order everywhere. LEFT-aligned, flush with this Box's own start (no leading
// padding) — deliberately, so the Δt VALUE's own left edge lands exactly where row content starts
// when the column is hidden (enabling Δt must not invent a new left margin). The box's own width
// still reserves deltaColWidth + ROW_NUM_GAP, same total footprint as the row-number gutter uses;
// since timeDeltaChars is fixed, that width remains stable while selecting a row, and the small
// difference (ROW_NUM_GAP) becomes the trailing gap before whatever comes next — the same gap the
// row-number gutter gets, just achieved by leaving the end open instead of an explicit
// end-padding, because THIS text is left- not right-aligned.
//
// Not restartable: it composes as part of the row that hosts it, on the log list's hottest path.
@Composable
@NonRestartableComposable
internal fun HeaderTimeDeltaCell(
    showTimeDelta: Boolean,
    deltaMs: Long?,
    deltaSelectionAnchored: Boolean,
    timeDeltaChars: Int,
    mono: FontFamily,
    tc: ThemeColors,
) {
    if (!showTimeDelta) return
    val fontSize = baseSp()
    val deltaColWidth = timeDeltaColumnWidth(fontSize.value, timeDeltaChars)
    Box(Modifier.width(deltaColWidth + ROW_NUM_GAP)) {
        AppText(
            deltaMs?.let { if (deltaSelectionAnchored) formatSignedDelta(it) else formatDelta(it) } ?: "—",
            color = if (!deltaSelectionAnchored && deltaMs != null && deltaMs >= DELTA_WARN_THRESHOLD_MS) {
                LogLevel.W.defaultColor
            } else {
                tc.td
            },
            fontSize = fontSize, fontFamily = mono, maxLines = 1,
            overflow = TextOverflow.Clip,
            modifier = Modifier.align(Alignment.CenterStart),
        )
    }
}

// PID/TID cell of a group header row. Body rows render their
// PID/TID inside LogRow's single BasicTextField (appendTsPidTid), so this is a separate composable
// rather than a shared helper called from both places — but it deliberately mirrors that same
// "pid tid" text shape (pid padStart to the tab's uniform pidFieldChars, tid always padStart(5))
// and sits in the same left-to-right slot (right after the timestamp+level text, before the tag),
// so a header's PID/TID lands in the same column body rows use. Unlike LogRow, a header never
// resolves a process display name here — headers already carry enough distinct text (chevron,
// tag, message, entry/frame count) that adding name resolution's own width churn wasn't worth it
// for a single anchor entry; the bare numbers are enough to show which thread/process this group's
// anchor line belongs to. `entry.pid <= 0` (RAW-fallback lines) omits the cell entirely, matching
// LogRow's own `if (entry.pid > 0)` guard in appendTsPidTid.
@Composable
private fun HeaderPidTidCell(entry: LogEntry, color: Color, mono: FontFamily, pidFieldChars: Int) {
    if (entry.pid <= 0) return
    AppText(
        "${entry.pid.toString().padStart(pidFieldChars)} ${entry.tid.toString().padStart(5)}",
        color = color, fontSize = 11.sp, fontFamily = mono, maxLines = 1, overflow = TextOverflow.Clip,
    )
}

// Compact "this run is pinned to one thread" marker for a thread-scoped (Wave 2.1 "async")
// SequenceDef's header — the ONLY visible cue that distinguishes it from an ordinary sequence
// before this, a user had no way to tell from the log view alone why two interleaved runs of the
// same flow rendered as separate groups. item.scopeTid is always the header entry's own tid when
// set (the start pattern only matches on that thread to begin with — see SeqComputer's
// matchesSeqText), so this doesn't need its own tid lookup, just item.scopeTid itself. Rendered in
// the sequence's own color (sc) with a filled pill background so it reads as a distinct badge next
// to the plain-text PID/TID cell rather than more of the same muted metadata.
@Composable
private fun ScopeTidBadge(scopeTid: Int?, color: Color, mono: FontFamily) {
    if (scopeTid == null) return
    Box(
        Modifier.background(color.copy(alpha = 0.18f), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    ) {
        AppText("tid $scopeTid", color = color, fontSize = 10.sp, fontFamily = mono, fontWeight = FontWeight.Bold)
    }
}

// Message cell of a group header row. Unlike LogRow's message
// (an AnnotatedString rendered through a real BasicTextField — see the comment above LogRow's
// autoWrap param), headers render msg as plain AppText, so it never picked up either of LogRow's
// two wrap behaviors: Auto mode's reliance on real font-measured width, or Manual mode's fixed-
// chars-per-line break. This mirrors both: in Auto mode msg is left untouched and AppText's own
// softWrap does the wrapping against the Row's real available width, same mechanism LogRow's Auto
// path uses (minus the zero-estimation-error nuance that only matters for BasicTextField's caret/
// selection math, which a header — not editable, not selectable text — doesn't need); in Manual
// mode msg is pre-broken with visualLogLineForWrapLimit at wrapLimitChars, the SAME helper LogRow's
// Manual path (AnnotatedString overload) uses, so a header wraps at the same fixed column the body
// rows below it do, rather than at whatever width happens to remain after the tag/timestamp
// columns eat into the Row. Capped at 3 lines with an ellipsis so one very long header can't
// dominate the visible row budget, and the full, un-wrapped, un-truncated line is always one hover
// away via the tooltip — same TooltipArea shape as VideoPanel.kt's fullPath tooltip.
@Composable
private fun RowScope.HeaderMessageCell(
    msg: String,
    color: Color,
    mono: FontFamily,
    tc: ThemeColors,
    autoWrap: Boolean,
    wrapLimitChars: Int,
) {
    val displayMsg = remember(msg, autoWrap, wrapLimitChars) {
        if (autoWrap) msg else visualLogLineForWrapLimit(msg, wrapLimitChars)
    }
    TooltipArea(
        tooltip = {
            Box(
                Modifier.background(tc.p2, CORNER_SM)
                    .border(0.5.dp, tc.br, CORNER_SM)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .widthIn(max = 480.dp),
            ) {
                AppText(msg, color = tc.tx, fontSize = 11.sp, maxLines = 16, overflow = TextOverflow.Ellipsis)
            }
        },
        modifier = Modifier.weight(1f),
    ) {
        AppText(
            displayMsg, color = color, fontSize = 12.sp, fontFamily = mono, fontWeight = FontWeight.Medium,
            maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
    }
}

// Group-header radius, matching AnnotationPanel's BlockCard note-card rounding.
private val HEADER_ROW_CORNER_RADIUS_DP = 6.dp
private val HEADER_ROW_BAR_WIDTH_DP = 3.dp

/**
 * Rounded-left-edge tinted background for a collapsible group header row, mirroring the
 * note-card look of AnnotationPanel's BlockCard: a colored bar sits inside a background region
 * whose LEFT corners are rounded, starting at the nested-indent guide line
 * (`indent * INDENT_STEP`, zero for a manual collapse header, which has no nesting). The area left of that guide — the gutter for shallower ancestor guide
 * lines — keeps its own square tint, unrounded, exactly as before.
 *
 * Collapsed rows ([collapsed] = true) round both the top-left and bottom-left corners. Expanded
 * rows round only the top-left, so the bar reads as visually continuous into the child rows
 * rendered directly below (each with their own guide line) rather than looking like a closed box.
 *
 * Built with [drawWithCache] so the [Path]/[RoundRect] — the only per-frame allocation risk here —
 * is rebuilt only when the row's size, [indent] or [collapsed] change (all read directly in the
 * cache-building block, so a change to any of them invalidates the cache exactly once). [tint] and
 * [barColor] are read inside `onDrawBehind` instead: they flip on hover/selection/search-match,
 * which happen far more often than a resize or an expand/collapse, and reading them at draw time
 * repaints without forcing a Path rebuild. LogViewer rows are LazyColumn items so this matters —
 * hundreds of them can be live at once while the pointer moves across the list.
 */
private fun Modifier.headerGroupBackground(
    indent: Int,
    collapsed: Boolean,
    tint: () -> Color,
    barColor: () -> Color,
): Modifier = drawWithCache {
    val guideX = indent * INDENT_STEP.toPx()
    val cornerPx = HEADER_ROW_CORNER_RADIUS_DP.toPx()
    val barWidthPx = HEADER_ROW_BAR_WIDTH_DP.toPx()
    val topLeftRadius = CornerRadius(cornerPx, cornerPx)
    val bottomLeftRadius = if (collapsed) CornerRadius(cornerPx, cornerPx) else CornerRadius.Zero
    val roundedRegionWidth = (size.width - guideX).coerceAtLeast(0f)
    val clipPathForRegion = Path().apply {
        addRoundRect(
            RoundRect(
                left = guideX, top = 0f, right = guideX + roundedRegionWidth, bottom = size.height,
                topLeftCornerRadius = topLeftRadius,
                topRightCornerRadius = CornerRadius.Zero,
                bottomRightCornerRadius = CornerRadius.Zero,
                bottomLeftCornerRadius = bottomLeftRadius,
            ),
        )
    }
    onDrawBehind {
        val t = tint()
        if (guideX > 0f) drawRect(t, topLeft = Offset.Zero, size = Size(guideX, size.height))
        clipPath(clipPathForRegion) {
            drawRect(t, topLeft = Offset(guideX, 0f), size = Size(roundedRegionWidth, size.height))
            drawRect(barColor(), topLeft = Offset(guideX, 0f), size = Size(barWidthPx, size.height))
        }
    }
}

/** What a header kind fixes besides the item's own fields: its pointer key, tint strength and count noun. */
private class HeaderKind(val pointerKey: String, val restTint: Float, val hoverTint: Float, val countNoun: String)

private val SEQ_HEADER_KIND = HeaderKind(pointerKey = "hd", restTint = .07f, hoverTint = .15f, countNoun = "entries")
private val MANUAL_HEADER_KIND = HeaderKind(pointerKey = "manual", restTint = .06f, hoverTint = .13f, countNoun = "entries")
private val STACK_HEADER_KIND = HeaderKind(pointerKey = "st", restTint = .07f, hoverTint = .15f, countNoun = "frames")

/**
 * The header row of one group: a sequence, a manual collapse or a stack trace. Draws nothing for a
 * plain [LogItem.Row]. A stack-trace header has no backing definition to take a color from, so it is
 * always DANGER_RED (crash/exception semantics).
 */
@Composable
internal fun GroupHeaderRow(
    item: LogItem,
    tab: LogTab,
    mono: FontFamily,
    tc: ThemeColors,
    onSelRow: (Int, Boolean, Boolean) -> Unit,
    onCtxMenu: (Int, Float, Float, String) -> Unit,
    onToggleGroup: (String) -> Unit,
    rowBoundsAbs: HashMap<Int, Pair<Float, Float>>,
    // Header rows render tag/msg as plain AppText, not an AnnotatedString built by
    // buildFullLineAnnotation, so a Find match here gets a whole-row background tint instead of
    // the per-substring span a LogRow match gets — a coarser but much simpler way to still surface
    // "this header's line matched" (computeSearchMatches walks header entries too, see
    // utils/LogSearch.kt) without reworking every header composable onto AnnotatedString rendering.
    isSearchMatch: Boolean,
    isCurrentSearchMatch: Boolean,
    showRowNumbers: Boolean,
    showTimeDelta: Boolean,
    deltaMs: Long?,
    deltaSelectionAnchored: Boolean,
    timeDeltaChars: Int,
    hasTidMap: Boolean,
    // Threaded in from the same settings.autoLogRowWrap / effectiveWrapLimitChars the LazyColumn's
    // itemsIndexed lambda already computes for LogRow (see the call site) — see
    // HeaderMessageCell's own doc for why the header message needs both to wrap "the same way body
    // rows do" instead of the plain-AppText single-line clip it used to get.
    autoWrap: Boolean,
    wrapLimitChars: Int,
    // Same per-tab uniform width LogRow's own PID cell uses (LogViewer's pidFieldCharWidth) — see
    // HeaderPidTidCell's own doc for why this stays a bare-number cell rather than also resolving
    // a process display name.
    pidFieldChars: Int,
    showPidTid: Boolean,
) {
    val entry = item.entry
    val kind: HeaderKind
    val gid: String
    val expanded: Boolean
    val count: Int
    val sc: Color
    // Manual collapse headers have no nesting.
    val indent: Int
    val label: String?
    val scopeTid: Int?
    when (item) {
        is LogItem.SeqHeader -> {
            kind = SEQ_HEADER_KIND
            gid = item.gid
            expanded = item.expanded
            count = item.count
            sc = item.color
            indent = item.indent
            label = null
            scopeTid = item.scopeTid
        }
        is LogItem.ManualHeader -> {
            kind = MANUAL_HEADER_KIND
            gid = item.gid
            expanded = item.expanded
            count = item.count
            sc = item.color
            indent = 0
            label = when (item.direction) {
                ManualCollapseDirection.TO_START -> "Collapsed to file start"
                ManualCollapseDirection.TO_END -> "Collapsed to file end"
                ManualCollapseDirection.RANGE -> "Collapsed selection"
            }
            scopeTid = null
        }
        is LogItem.StackTraceHeader -> {
            kind = STACK_HEADER_KIND
            gid = item.gid
            expanded = item.expanded
            count = item.count
            sc = DANGER_RED
            indent = item.indent
            label = null
            scopeTid = null
        }
        is LogItem.Row -> return
    }
    val density = LocalDensity.current.density
    val latestOnSelRow by rememberUpdatedState(onSelRow)
    val latestOnCtxMenu by rememberUpdatedState(onCtxMenu)
    val isSel = entry.id in tab.selected
    var hov by remember { mutableStateOf(false) }
    var rowRoot by remember { mutableStateOf(Offset.Zero) }
    var lastClickMs by remember { mutableStateOf(0L) }
    DisposableEffect(entry.id, rowBoundsAbs) {
        onDispose { rowBoundsAbs.remove(entry.id) }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .headerGroupBackground(
                indent = indent,
                collapsed = !expanded,
                tint = {
                    when {
                        isSel -> tc.sl
                        isCurrentSearchMatch -> tc.searchCurrentBg
                        isSearchMatch -> tc.searchMatchBg
                        hov -> sc.copy(kind.hoverTint)
                        else -> sc.copy(kind.restTint)
                    }
                },
                barColor = { sc },
            )
            .onGloballyPositioned { coords ->
                val pos = coords.positionInRoot()
                rowBoundsAbs[entry.id] = pos.y to (pos.y + coords.size.height)
                rowRoot = pos
            }
            .pointerInput(kind.pointerKey, tab.id, gid) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        when (ev.type) {
                            PointerEventType.Enter -> hov = true
                            PointerEventType.Exit -> hov = false
                            PointerEventType.Press -> {
                                val mods = ev.keyboardModifiers
                                when {
                                    ev.buttons.isSecondaryPressed -> {
                                        ev.changes.forEach { it.consume() }
                                        val ch = ev.changes.firstOrNull() ?: continue
                                        latestOnCtxMenu(entry.id, (rowRoot.x + ch.position.x) / density, (rowRoot.y + ch.position.y) / density, "")
                                    }
                                    ev.buttons.isPrimaryPressed && (mods.isShiftPressed || mods.isCtrlPressed || mods.isMetaPressed) -> {
                                        ev.changes.forEach { it.consume() }
                                        latestOnSelRow(entry.id, mods.isCtrlPressed || mods.isMetaPressed, mods.isShiftPressed)
                                    }
                                    ev.buttons.isPrimaryPressed -> {
                                        val now = System.currentTimeMillis()
                                        if (now - lastClickMs < 350) onToggleGroup(gid)
                                        else latestOnSelRow(entry.id, false, false)
                                        lastClickMs = now
                                    }
                                }
                            }
                            else -> {}
                        }
                    }
                }
            }
            .padding(start = ROW_START_PAD, end = 8.dp, top = ROW_V_PAD, bottom = ROW_V_PAD),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HeaderTidMapGutterCell(hasTidMap)
        HeaderRowNumberCell(showRowNumbers, entry.id, tab, mono, tc)
        HeaderTimeDeltaCell(showTimeDelta, deltaMs, deltaSelectionAnchored, timeDeltaChars, mono, tc)
        if (indent > 0) Spacer(Modifier.width(INDENT_STEP * indent))
        CollapseChevron(expanded = expanded, color = sc, onClick = { onToggleGroup(gid) })
        if (label != null) AppText(label, color = sc, fontSize = 11.sp, fontFamily = mono, fontWeight = FontWeight.SemiBold)
        AppText("${entry.ts}  ${entry.displaySeverityText}", color = sc.copy(.7f), fontSize = 11.sp, fontFamily = mono)
        if (showPidTid) HeaderPidTidCell(entry, sc.copy(.7f), mono, pidFieldChars)
        ScopeTidBadge(scopeTid, sc, mono)
        AppText("${entry.tag}:", color = sc, fontSize = 11.sp, fontFamily = mono,
            modifier = Modifier.widthIn(min = 120.dp, max = 520.dp), overflow = TextOverflow.Clip)
        HeaderMessageCell(entry.msg, sc, mono, tc, autoWrap, wrapLimitChars)
        if (!expanded) AppText("$count ${kind.countNoun}", color = sc.copy(.6f), fontSize = 11.sp)
    }
}
