@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
)

package com.indagium.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddAPhoto
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.indagium.capture.CAPTURE_NO_VIDEO_AFTER_MS
import com.indagium.capture.CaptureAvailabilityInterval
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.CaptureExportPreview
import com.indagium.capture.CaptureExportRequest
import com.indagium.capture.CaptureExportResult
import com.indagium.capture.CaptureExtractKind
import com.indagium.capture.CaptureExtractPlan
import com.indagium.capture.CaptureMarker
import com.indagium.capture.CaptureMirrorMode
import com.indagium.capture.CaptureRange
import com.indagium.capture.CaptureSession
import com.indagium.capture.CaptureStatus
import com.indagium.capture.MIRROR_AUDIO_FALLBACK_DIAGNOSTIC
import com.indagium.capture.RecorderSnapshot
import com.indagium.capture.RecorderState
import com.indagium.capture.captureExtractTargetName
import com.indagium.capture.effectiveMirrorMode
import com.indagium.capture.parseMarkerHeader
import com.indagium.capture.renderCaptureFilename
import com.indagium.capture.sinceSaveTimelineBaseElapsedMs
import com.indagium.model.AnnBlock
import com.indagium.model.DANGER_RED
import com.indagium.model.LogTab
import com.indagium.update.revealInFileManager
import com.indagium.utils.HeapPressure
import com.indagium.utils.MemoryShortfall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal const val CAPTURE_STRIP_HEIGHT_DP = 48

// Fits the snapshot dialog's three DialogActionButtons (132dp each, from Dialogs.kt) plus its own
// 20dp side padding and the 8dp gaps the centered action row uses between them.
internal val CAPTURE_SNAPSHOT_POPOVER_WIDTH = 480.dp
internal val CAPTURE_SNAPSHOT_POPOVER_MAX_HEIGHT = 680.dp
private const val CAPTURE_DIAGNOSTICS_ROW_LIMIT = 6
private const val CAPTURE_PREVIEW_REFRESH_INTERVAL_MS = 1_000L
private const val CAPTURE_BYTES_PER_KIB = 1024L
private const val CAPTURE_BYTES_PER_MIB = CAPTURE_BYTES_PER_KIB * 1024L
private const val CAPTURE_BYTES_PER_GIB = CAPTURE_BYTES_PER_MIB * 1024L
internal const val CAPTURE_MILLIS_PER_SECOND = 1_000L
internal const val CAPTURE_SECONDS_PER_MINUTE = 60L
internal const val CAPTURE_SECONDS_PER_HOUR = 3_600L
private const val CAPTURE_MAX_CLOCK_FIELD = 59
internal const val CAPTURE_DEFAULT_PLAYHEAD_WINDOW_MS = 5L * 60_000L

/** Right-aligns the panel to its trigger, keeps a gap, and flips above only when needed. */
internal class CaptureSnapshotPopupPositionProvider(
    private val marginPx: Int,
    private val gapPx: Int,
    private val placeAbove: Boolean,
    private val centered: Boolean = false,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val min = marginPx.coerceAtLeast(0)
        if (centered) {
            val maxX = (windowSize.width - popupContentSize.width - min).coerceAtLeast(min)
            val maxY = (windowSize.height - popupContentSize.height - min).coerceAtLeast(min)
            return IntOffset(
                ((windowSize.width - popupContentSize.width) / 2).coerceIn(min, maxX),
                ((windowSize.height - popupContentSize.height) / 2).coerceIn(min, maxY),
            )
        }
        val maxX = (windowSize.width - popupContentSize.width - min).coerceAtLeast(min)
        val requestedX = if (layoutDirection == LayoutDirection.Ltr) {
            anchorBounds.right - popupContentSize.width
        } else {
            anchorBounds.left
        }
        val x = requestedX.coerceIn(min, maxX)

        val maxY = (windowSize.height - popupContentSize.height - min).coerceAtLeast(min)
        val requestedY = if (placeAbove) {
            anchorBounds.top - popupContentSize.height - gapPx
        } else {
            anchorBounds.bottom + gapPx
        }
        val y = requestedY.coerceIn(min, maxY)
        return IntOffset(x, y)
    }
}

/** Pure display formatting kept separate from the Compose surface for focused regression tests. */
internal fun formatCaptureElapsed(elapsedMs: Long): String {
    val bounded = elapsedMs.coerceAtLeast(0L)
    val totalSeconds = bounded / CAPTURE_MILLIS_PER_SECOND
    val hours = totalSeconds / CAPTURE_SECONDS_PER_HOUR
    val minutes = (totalSeconds % CAPTURE_SECONDS_PER_HOUR) / CAPTURE_SECONDS_PER_MINUTE
    val seconds = totalSeconds % CAPTURE_SECONDS_PER_MINUTE
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

internal fun parseCaptureElapsed(value: String): Long? {
    val parts = value.trim().split(':')
    if (parts.size !in 2..3 || parts.any { it.isBlank() || it.any { char -> !char.isDigit() } }) return null
    val numbers = parts.map { it.toLongOrNull() ?: return null }
    val clockFields = 0..CAPTURE_MAX_CLOCK_FIELD
    if (numbers.last() !in clockFields || (parts.size == 3 && numbers[1] !in clockFields)) return null
    val seconds = if (parts.size == 2) numbers[0] * CAPTURE_SECONDS_PER_MINUTE + numbers[1]
    else numbers[0] * CAPTURE_SECONDS_PER_HOUR + numbers[1] * CAPTURE_SECONDS_PER_MINUTE + numbers[2]
    return seconds.takeIf { it <= Long.MAX_VALUE / CAPTURE_MILLIS_PER_SECOND }?.times(CAPTURE_MILLIS_PER_SECOND)
}

/** Compact byte formatting used by both the strip and status card. */
internal fun formatCaptureBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe >= CAPTURE_BYTES_PER_GIB -> String.format(Locale.US, "%.1f GiB", safe.toDouble() / CAPTURE_BYTES_PER_GIB)
        safe >= CAPTURE_BYTES_PER_MIB -> String.format(Locale.US, "%.1f MiB", safe.toDouble() / CAPTURE_BYTES_PER_MIB)
        safe >= CAPTURE_BYTES_PER_KIB -> String.format(Locale.US, "%.1f KiB", safe.toDouble() / CAPTURE_BYTES_PER_KIB)
        else -> "$safe B"
    }
}

/** Summary line for a stopped capture. Marker count leads when there is one — after a session ends
 *  it is the thing you came back for, and it is what the capture-screen design shows here. */
internal fun captureStoppedSummary(tab: LogTab, logBytes: Long): String {
    val markers = tab.annotations.blocks.count { it is AnnBlock.Note && parseMarkerHeader(it.text) != null }
    val rows = "${tab.logData.size} rows · ${formatCaptureBytes(logBytes)}"
    return if (markers > 0) "$markers marker${if (markers == 1) "" else "s"} · $rows" else rows
}

/** Live capture strip message while the log view is paused at critical heap pressure. */
internal fun captureLogPausedMessage(pausedAtRow: Int): String =
    "Log view paused at row $pausedAtRow to save memory — recording continues on disk"

/** Stopped capture strip note for a tab that stayed a prefix of the recording. */
internal fun captureLogTruncatedNote(shownRows: Int): String =
    "Showing the first $shownRows rows — the full log is in the saved capture / ZIP"

/**
 * Resume only makes sense once catching up cannot push the heap straight back to critical: the heap
 * must not be at CRITICAL, and the backlog recorded while paused ([backlogShortfall], the estimate of
 * loading it into the free heap, null = it fits) must fit. The ONE predicate behind both
 * [AppState.resumeCaptureLogView] and the strip's Resume button.
 */
internal fun captureLogResumeEnabled(level: HeapPressure, backlogShortfall: MemoryShortfall? = null): Boolean =
    level <= HeapPressure.WARNING && backlogShortfall == null

internal const val CAPTURE_LOG_RESUME_BLOCKED_HINT = "Free memory first (close other tabs)"

/** Why Resume is refused (tooltip / log line); only meaningful when [captureLogResumeEnabled] is false. */
internal fun captureLogResumeBlockedReason(level: HeapPressure, backlogShortfall: MemoryShortfall?): String = when {
    level > HeapPressure.WARNING -> CAPTURE_LOG_RESUME_BLOCKED_HINT
    backlogShortfall != null ->
        "Loading the rows recorded while paused needs about ${formatByteSize(backlogShortfall.neededBytes)} " +
            "of memory; about ${formatByteSize(backlogShortfall.freeBytes)} is free. Close other tabs first"
    else -> CAPTURE_LOG_RESUME_BLOCKED_HINT
}

internal fun captureLogCoverageLine(preview: CaptureExportPreview?): String = when {
    preview == null -> "Log …"
    preview.logStartMs == null -> "No complete log rows in this range"
    else -> "Log ${formatCaptureElapsed(preview.logStartMs)}–${formatCaptureElapsed(preview.logEndMs ?: preview.logStartMs)}"
}

internal fun captureVideoCoverageLine(preview: CaptureExportPreview?): String {
    val shortfall = preview?.videoShortfallMs
    return when {
        preview == null -> "Video …"
        shortfall == null || shortfall <= 0L -> "Video covers the whole range."
        preview.videoCoveredEndMs != null ->
            "Video coverage ends at ${formatCaptureElapsed(preview.videoCoveredEndMs)}; shortfall ${formatCaptureElapsed(shortfall)}."
        else -> "Video coverage unavailable; shortfall ${formatCaptureElapsed(shortfall)}."
    }
}

/** How long a capture that records video may run without a single video packet before the strip
 * says so. The device normally delivers its first packet within a second or two. Shared with the
 * capture-side one-shot diagnostic (`CAPTURE_NO_VIDEO_AFTER_MS`) so both fire at the same moment. */
internal const val CAPTURE_NO_VIDEO_WARNING_AFTER_MS = CAPTURE_NO_VIDEO_AFTER_MS

internal const val CAPTURE_NO_VIDEO_WARNING =
    "No video from the device yet — is its screen on and unlocked?"

/**
 * Non-null while a live capture that records video has run for [afterMs] without the recorder
 * having received its first video packet (`RecorderSnapshot.videoRecording` flips once the
 * `EmbeddedDeviceSession` muxer has one — the same moment CaptureRecorder logs "Video recording
 * received its first packet"). An Android screen that is off or locked produces no frames, so the
 * mirror stays black and the log alone gives no hint why. Clears itself the moment the first
 * packet arrives; never shown for video-off captures or a stopped/finished recorder. Driven purely
 * by the snapshot's own capture-clock elapsed time, so it needs no timer of its own.
 */
internal fun captureNoVideoWarning(
    snapshot: RecorderSnapshot,
    afterMs: Long = CAPTURE_NO_VIDEO_WARNING_AFTER_MS,
): String? {
    val session = snapshot.session ?: return null
    val waitingForVideo = snapshot.state == RecorderState.RECORDING &&
        session.settings.recordVideo &&
        !snapshot.videoRecording &&
        session.videoStartElapsedMs == null
    return if (waitingForVideo && session.elapsedMs >= afterMs) CAPTURE_NO_VIDEO_WARNING else null
}

internal fun captureVideoStatus(snapshot: RecorderSnapshot): String = when {
    snapshot.videoRecording -> "Video REC"
    snapshot.state == RecorderState.RECORDING && snapshot.session?.settings?.recordVideo == true &&
        snapshot.session.availabilityIntervals.lastOrNull()?.let { it.endElapsedMs == null } == true -> "Video retrying"
    snapshot.session?.settings?.recordVideo == true -> "Video idle"
    else -> "Video off"
}

internal fun captureDeviceUnavailable(snapshot: RecorderSnapshot): Boolean =
    snapshot.state == RecorderState.RECORDING &&
        snapshot.session?.availabilityIntervals?.lastOrNull()?.let { it.endElapsedMs == null } == true

/** Status only, not a toggle: video recording is decided when the session starts
 * (CaptureRecorder.kt:328 reads settings.recordVideo; there is no mid-session start/stop). Tapping
 * it opens Capture settings — the same action the gear ToolbarBtn used to offer directly before it
 * moved into the ⋯ overflow menu. 24dp fully-rounded pill; the camera icon swaps for a solid accent
 * dot and the border/background/label go accent once video is actually recording. */
@Composable
private fun CaptureVideoPill(snapshot: RecorderSnapshot, onClick: () -> Unit) =
    CaptureStatusPill(label = captureVideoStatus(snapshot), recording = snapshot.videoRecording, onClick = onClick)

/** The pill [CaptureVideoPill] draws, for any [label]: accent while [recording]. A null [onClick] makes it a plain status. */
@Composable
internal fun CaptureStatusPill(label: String, recording: Boolean, onClick: (() -> Unit)?) {
    val colors = tc()
    val borderColor = if (recording) colors.ac else colors.br
    val bgColor = if (recording) colors.ac.copy(alpha = .12f) else colors.p
    val labelColor = if (recording) colors.ac else colors.ts
    Row(
        Modifier
            .height(24.dp)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .background(bgColor, RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (recording) {
            Box(Modifier.size(6.dp).background(colors.ac, RoundedCornerShape(50)))
        } else {
            Icon(Icons.Outlined.Videocam, contentDescription = null, tint = colors.ts, modifier = Modifier.size(13.dp))
        }
        DisableSelection {
            AppText(
                label,
                color = labelColor,
                fontSize = 11.sp,
                fontWeight = if (recording) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}

/** Pure copy for [CaptureFollowBadge]'s tooltip, kept separate from Compose for a focused test.
 *  `settings.autoScrollWhileTailing` gates whether following can ever actually move a viewport (see
 *  LogViewer.kt's own follow LaunchedEffect) — a pill still shows and reports its raw per-panel
 *  [following] state rather than forcing "off" when that global setting is off, so toggling a pane
 *  on here pre-arms it to resume the moment the user re-enables the setting in Settings, instead of
 *  the click silently doing nothing. The tooltip says so explicitly. */
internal fun followBadgeTooltip(autoScrollEnabled: Boolean, following: Boolean, paneName: String): String = when {
    !autoScrollEnabled -> "Auto-scroll while tailing is off in Settings; this only pre-arms the $paneName pane."
    following -> "Following the newest $paneName line. Click to stop."
    else -> "Not following. Click to jump to the newest $paneName line."
}

/** "Follow filtered"/"Follow unfiltered" pill badges, shown only while a capture is ACTIVE (see
 *  [recorderIsActive]) — a stopped capture's tab behaves like any static log tab, where following is
 *  meaningless. Each pill mirrors one LogViewer panel's own
 *  [LogViewerScrollStateStore.followTailState] (":main" for the filtered pane, ":original" for the
 *  unfiltered one — see LogViewer.kt's panelKey convention), the same session-only state the log
 *  viewer's own scroll-position sampler already flips off when the user scrolls up and back on when
 *  they return to the last row. Clicking a pill toggles that state directly: on->off simply stops
 *  following, and off->on relies on LogViewer's own follow LaunchedEffect (keyed on
 *  `followTail.value`, see its own comment) to jump the panel to the newest row on the very next
 *  recomposition. The unfiltered pill only renders while [LogTab.showUnfiltered] is on — following an
 *  unfiltered pane that isn't even shown has nothing to report. */
@Composable
internal fun CaptureFollowBadges(state: AppState, tab: LogTab) {
    val mainFollow = state.logViewerScrollStateStore.followTailState("${tab.id}:main")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        CaptureFollowBadge(
            label = "↓ Filtered",
            tooltip = followBadgeTooltip(state.settings.autoScrollWhileTailing, mainFollow.value, "filtered"),
            following = mainFollow.value,
            onClick = { mainFollow.value = !mainFollow.value },
        )
        if (tab.showUnfiltered) {
            val originalFollow = state.logViewerScrollStateStore.followTailState("${tab.id}:original")
            CaptureFollowBadge(
                label = "↓ Unfiltered",
                tooltip = followBadgeTooltip(state.settings.autoScrollWhileTailing, originalFollow.value, "unfiltered"),
                following = originalFollow.value,
                onClick = { originalFollow.value = !originalFollow.value },
            )
        }
    }
}

private val CAPTURE_FOLLOW_BADGE_SHAPE = RoundedCornerShape(11.dp)

@Composable
private fun CaptureFollowBadge(label: String, tooltip: String, following: Boolean, onClick: () -> Unit) {
    val colors = tc()
    val tone = if (following) colors.ac else colors.td
    TooltipArea(tooltip = { ToolbarTooltip(tooltip) }) {
        Box(
            Modifier
                .height(22.dp)
                .border(1.dp, if (following) tone.copy(alpha = .5f) else colors.br, CAPTURE_FOLLOW_BADGE_SHAPE)
                .background(if (following) tone.copy(alpha = .12f) else Color.Transparent, CAPTURE_FOLLOW_BADGE_SHAPE)
                .clip(CAPTURE_FOLLOW_BADGE_SHAPE)
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            DisableSelection {
                AppText(label, color = tone, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
    }
}

/** SectionHeader's fixed row height — the part of the marker section that is always visible. */
private val SECTION_HEADER_HEIGHT = 32.dp

/** Initial height of the open marker list (about two rows); the divider above it changes it. */
private val MARKER_LIST_RESERVED_HEIGHT = 90.dp

private val MIN_MARKER_LIST_HEIGHT = 40.dp

/** The divider can't squeeze the picture below this. */
private val MIN_MIRROR_HEIGHT = 120.dp

/** VDivider's hit area height. */
private val DIVIDER_HEIGHT = 10.dp

private val CAPTURE_STORAGE_METER_TRACK_WIDTH = 84.dp
private val CAPTURE_STORAGE_METER_TRACK_HEIGHT = 5.dp

/** Fraction of the session storage limit already used, clamped to [0, 1]. A null/non-positive
 * limit (no session yet) reads as empty rather than crashing on the division. Pure and separate
 * from Compose so a focused test doesn't need a composition, matching formatCaptureElapsed/
 * formatCaptureBytes above (see CaptureStripTest). */
internal fun captureStorageMeterFraction(usedBytes: Long, limitBytes: Long?): Float {
    if (limitBytes == null || limitBytes <= 0L) return 0f
    return (usedBytes.toFloat() / limitBytes.toFloat()).coerceIn(0f, 1f)
}

internal const val CAPTURE_STORAGE_METER_WARN_THRESHOLD = 0.85f

internal fun captureStorageMeterIsWarn(usedBytes: Long, limitBytes: Long?): Boolean =
    captureStorageMeterFraction(usedBytes, limitBytes) >= CAPTURE_STORAGE_METER_WARN_THRESHOLD

/** Replaces the old "Storage x/y" monospace text (Problem 1 in the restyle plan: this fact was
 * printed twice, once here and once in the DEVICE card — Phase 2 removes the card's copy) with an
 * 84×5dp track plus the same formatCaptureBytes label. The track's fill colour is the only thing
 * that changes: colors.td normally, colors.warn once usage crosses
 * CAPTURE_STORAGE_METER_WARN_THRESHOLD of the session limit. */
@Composable
internal fun CaptureStorageMeter(usedBytes: Long, limitBytes: Long?) {
    val colors = tc()
    val fraction = captureStorageMeterFraction(usedBytes, limitBytes)
    val warn = captureStorageMeterIsWarn(usedBytes, limitBytes)
    val label = limitBytes?.let { "${formatCaptureBytes(usedBytes)} / ${formatCaptureBytes(it)}" }
        ?: formatCaptureBytes(usedBytes)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.width(CAPTURE_STORAGE_METER_TRACK_WIDTH).height(CAPTURE_STORAGE_METER_TRACK_HEIGHT)
                .background(colors.br, RoundedCornerShape(50)),
        ) {
            Box(
                Modifier.fillMaxHeight().fillMaxWidth(fraction)
                    .background(if (warn) colors.warn else colors.td, RoundedCornerShape(50)),
            )
        }
        AppText(
            label, color = colors.td, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun captureSinceSaveEnabled(
    session: CaptureSession?,
    atElapsedMs: Long = session?.elapsedMs ?: 0L,
    includeVideo: Boolean = session?.settings?.recordVideo == true,
): Boolean {
    if (session == null || !session.hasSnapshotCheckpoint) return false
    val end = atElapsedMs.coerceIn(0L, session.elapsedMs.coerceAtLeast(0L))
    val logCursor = session.effectiveSnapshotCheckpointMs
    // A cut before the log checkpoint is invalid even if a stale video cursor happens to lag it:
    // the archive contract requires the saved endpoint to be within the requested range.
    if (logCursor > end) return false
    val hasNewLogRange = logCursor >= 0L && logCursor < end
    val videoCursor = session.effectiveVideoCheckpointMs
    val hasVideoTail = logCursor == end && includeVideo && session.settings.recordVideo &&
        videoCursor >= 0L && videoCursor < end
    return hasNewLogRange || hasVideoTail
}

internal fun captureSinceSaveHint(
    session: CaptureSession?,
    atElapsedMs: Long = session?.elapsedMs ?: 0L,
    includeVideo: Boolean = session?.settings?.recordVideo == true,
): String {
    if (session == null || !session.hasSnapshotCheckpoint) {
        return "Since last save is unavailable until the first successful snapshot."
    }
    val end = atElapsedMs.coerceIn(0L, session.elapsedMs.coerceAtLeast(0L))
    val logCursor = session.effectiveSnapshotCheckpointMs
    val videoCursor = session.effectiveVideoCheckpointMs
    if (end < logCursor) {
        return "Since last save is unavailable: this range ends at ${formatCaptureElapsed(end)}, before the saved endpoint ${formatCaptureElapsed(logCursor)}."
    }
    val hasNewLogRange = logCursor >= 0L && logCursor < end
    val hasVideoTail = session.settings.recordVideo && videoCursor >= 0L && videoCursor < end
    if (hasNewLogRange) {
        return if (includeVideo && hasVideoTail) {
            "Logs saved through ${formatCaptureElapsed(logCursor)}; this cut ends at ${formatCaptureElapsed(end)} " +
                "and video remains unsaved from ${formatCaptureElapsed(videoCursor)}."
        } else {
            "Logs saved through ${formatCaptureElapsed(logCursor)}; this cut ends at ${formatCaptureElapsed(end)}."
        }
    }
    if (logCursor == end && hasVideoTail) {
        return if (includeVideo) {
            "Logs are saved through ${formatCaptureElapsed(logCursor)}; video remains unsaved from ${formatCaptureElapsed(videoCursor)}. " +
                "Include video and confirm coverage in the preview."
        } else {
            "Logs are saved through ${formatCaptureElapsed(logCursor)}; video remains unsaved from ${formatCaptureElapsed(videoCursor)}. " +
                "Include video to export it."
        }
    }
    return "Logs are saved through ${formatCaptureElapsed(logCursor)}; there is no later range at ${formatCaptureElapsed(end)}."
}

/** True when the exact Since-last-save preview contains something publishable. A time span alone
 * cannot enable Save: index rows, readable video coverage, or structured availability evidence
 * must actually be present. */
internal fun captureSinceSavePreviewHasContent(
    session: CaptureSession,
    request: CaptureExportRequest,
    preview: CaptureExportPreview,
): Boolean {
    if (request.range != CaptureRange.SINCE_SAVE) return true
    if (preview.logStartMs != null) return true
    val end = request.cutoffElapsedMs.coerceIn(0L, session.elapsedMs.coerceAtLeast(0L))
    val logCursor = session.effectiveSnapshotCheckpointMs
    val videoCursor = session.effectiveVideoCheckpointMs
    val timelineStart = sinceSaveTimelineBaseElapsedMs(
        logCheckpointMs = logCursor,
        videoCheckpointMs = videoCursor,
        includeVideo = request.includeVideo,
        videoConfigured = session.settings.recordVideo,
    )
    val hasAvailability = end > timelineStart && session.availabilityIntervals.any { interval ->
        val intervalEnd = interval.endElapsedMs ?: session.elapsedMs.coerceAtLeast(0L)
        timelineStart < intervalEnd && interval.startElapsedMs < end
    }
    val hasVideoCoverage = request.includeVideo && session.settings.recordVideo &&
        preview.videoCoveredEndMs?.let { it > videoCursor && it > 0L } == true
    return hasAvailability || hasVideoCoverage
}

/** Stable preview identity. A live range is polled on a bounded cadence, so its last completed
 * preview remains useful while the end advances; otherwise the 250ms recorder clock would make
 * every preview stale before the probe completes. Stopped captures include the exact cutoff so
 * seeking cannot reuse coverage from another range. */
internal data class CaptureExportPreviewIdentity(
    val sessionId: String,
    val status: CaptureStatus,
    val rangeChoice: SnapshotRangeChoice?,
    val rangeControls: String,
    val request: CaptureExportRequest,
    val logCheckpointMs: Long,
    val videoCheckpointMs: Long,
    val availabilityIntervals: List<CaptureAvailabilityInterval>,
)

internal fun captureExportPreviewIdentity(
    session: CaptureSession,
    request: CaptureExportRequest,
    rangeChoice: SnapshotRangeChoice? = null,
    rangeControls: String = "",
): CaptureExportPreviewIdentity = CaptureExportPreviewIdentity(
    sessionId = session.id,
    status = session.status,
    rangeChoice = rangeChoice,
    rangeControls = rangeControls,
    request = if (session.status == CaptureStatus.RECORDING) {
        request.copy(
            cutoffElapsedMs = 0L,
            explicitStartElapsedMs = if (
                rangeChoice == SnapshotRangeChoice.AROUND_PLAYHEAD || rangeChoice == SnapshotRangeChoice.START_TO_PLAYHEAD
            ) 0L else request.explicitStartElapsedMs,
            explicitEndElapsedMs = if (
                rangeChoice == SnapshotRangeChoice.AROUND_PLAYHEAD || rangeChoice == SnapshotRangeChoice.START_TO_PLAYHEAD
            ) 0L else request.explicitEndElapsedMs,
        )
    } else {
        request
    },
    logCheckpointMs = session.effectiveSnapshotCheckpointMs,
    videoCheckpointMs = session.effectiveVideoCheckpointMs,
    availabilityIntervals = session.availabilityIntervals,
)

/** No recorded video, or the file is missing/empty, for the range this snapshot would export. */
private fun captureVideoUnavailableForRange(session: CaptureSession): Boolean =
    session.videoStartElapsedMs == null || !session.videoFile.isFile || session.videoFile.length() <= 0L

internal fun capturePlayheadElapsedMs(state: AppState, tab: LogTab, session: CaptureSession): Long {
    val videoPositionMs = state.existingVideoPositionMs(tab.id) ?: return session.elapsedMs.coerceAtLeast(0L)
    val videoStart = session.videoStartElapsedMs ?: return session.elapsedMs.coerceAtLeast(0L)
    return (videoStart + videoPositionMs - session.manualOffsetMs).coerceIn(0L, session.elapsedMs.coerceAtLeast(0L))
}

/** Maps the current tab selection to source capture ordinals without assuming row ids start at 1. */
internal fun selectedCaptureOrdinals(tab: LogTab): IntRange? {
    if (tab.selected.isEmpty() || tab.logData.isEmpty()) return null
    val positions = tab.logData.mapIndexedNotNull { index, entry ->
        if (entry.id in tab.selected) index + 1 else null
    }
    if (positions.isEmpty()) return null
    return positions.minOrNull()!!..positions.maxOrNull()!!
}

/** Validates and normalizes the editable snapshot basename. */
internal fun captureArchiveName(
    input: String,
    format: CaptureExportFormat = CaptureExportFormat.ZIP,
): String? {
    val trimmed = input.trim()
    // Longest suffix first so "x.ind.zip" (a legacy Compact name) loses both parts; ".ind" is the current Compact extension.
    val stem = sequenceOf(".ind.zip", ".zip", ".ind")
        .firstOrNull { trimmed.endsWith(it, ignoreCase = true) }
        ?.let { trimmed.dropLast(it.length) }
        ?: trimmed
    if (stem.isBlank() || stem == "." || stem == "..") return null
    if (stem.contains('/') || stem.contains('\\')) return null
    return "$stem.${format.extension}"
}

/** Tab title for an opened capture archive: the file name without `.ind`, `.zip` or the legacy `.ind.zip`. */
internal fun captureArchiveTitle(file: File): String {
    val name = file.name
    val suffix = sequenceOf(".ind.zip", ".zip", ".ind").firstOrNull { name.endsWith(it, ignoreCase = true) }
    return suffix?.let { name.dropLast(it.length) }?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
}

internal fun parseCaptureSnapshotMinutes(input: String): Int =
    input.toIntOrNull()?.takeIf { it > 0 } ?: 0

private fun recorderIsActive(snapshot: RecorderSnapshot): Boolean = when (snapshot.state) {
    RecorderState.RECORDING, RecorderState.STOPPING -> true
    RecorderState.IDLE, RecorderState.STOPPED, RecorderState.INTERRUPTED -> false
}

private fun screenshotButtonEnabled(
    snapshot: RecorderSnapshot,
    capability: CaptureScreenshotCapability,
): Boolean = snapshot.state == RecorderState.RECORDING &&
    capability.availability == CaptureScreenshotAvailability.ENABLED

/** Model/serial split for [CaptureDeviceChip], which renders the two independently instead of one
 * fixed-width string (that was the truncation bug fixed in the strip's restyle). */
private fun captureSessionDeviceParts(session: CaptureSession?, fallback: String): Pair<String, String> {
    val device = session?.device ?: return fallback to ""
    val model = device.model.ifBlank { device.serial }
    val serial = if (device.serial.isNotBlank() && device.serial != device.model) device.serial else ""
    return model to serial
}

private fun captureSnapshotState(state: AppState, tabId: String): RecorderSnapshot {
    // This helper is used only when the controller is not available during the tiny startup/stop
    // transition. Once a controller exists, the composable below collects its StateFlow directly.
    return state.captureControllerFor(tabId)?.snapshot?.value ?: RecorderSnapshot()
}

@Composable
private fun rememberCaptureSnapshot(state: AppState, tab: LogTab): RecorderSnapshot {
    val controller = state.captureControllerFor(tab.id)
    val snapshotState = if (controller != null) {
        controller.snapshot.collectAsState()
    } else {
        remember(tab.id) { mutableStateOf(captureSnapshotState(state, tab.id)) }
    }
    val snapshot by snapshotState
    return snapshot
}

internal fun latestMicrophoneCaptureWarning(diagnostics: List<String>): String? = diagnostics.lastOrNull { line ->
    val lower = line.lowercase()
    "microphone" in lower && listOf("unavailable", "could not", "failed", "stopped", "denied").any(lower::contains)
}

/** Short strip notice once the visible scrcpy window was reopened without sound after an audio crash. */
internal fun latestMirrorAudioFallbackNotice(diagnostics: List<String>): String? =
    if (diagnostics.any { it.startsWith(MIRROR_AUDIO_FALLBACK_DIAGNOSTIC) }) {
        "scrcpy window reopened without sound (audio device error)"
    } else {
        null
    }

/** 48dp live-capture chrome rendered only above an active streaming log tab. */
@Composable
internal fun CaptureStrip(
    state: AppState,
    tab: LogTab,
    onReturnFocus: () -> Unit,
    deviceEvents: CaptureDeviceEventsModel? = null,
) {
    if (tab.captureSessionId == null) {
        state.captureFinalizationStatus(tab.id)?.let { status ->
            CaptureFinalizationBanner(status)
        }
        // Export becoming unreachable the instant a capture stops was the worst of the capture
        // regressions: captureSessionId is cleared on Stop (recording really is over), but the
        // tab's rows and its recorder session on disk are still there. captureSourceSessionId
        // (session-only, set by attachFinalizedCapture / stopCaptureTab's failure paths) is what
        // lets this strip keep offering Save ZIP / Open folder instead of disappearing along with
        // the live controller — see the field's doc in Model.kt.
        if (tab.captureSourceSessionId != null) {
            CaptureStoppedStrip(state = state, tab = tab, onReturnFocus = onReturnFocus, deviceEvents = deviceEvents)
        }
        return
    }

    val snapshot = rememberCaptureSnapshot(state, tab)
    LaunchedEffect(tab.id) { state.ensureScreenshotCapability(tab.id) }
    var diagnosticsOpen by remember(tab.id) { mutableStateOf(false) }
    val session = snapshot.session
    val active = recorderIsActive(snapshot)
    val screenshotCapability = state.screenshotCapability(tab.id)
    val colors = tc()
    val (deviceModel, deviceSerial) = captureSessionDeviceParts(session, tab.filename.removePrefix("Capture — "))
    var snapshotOpen by remember(tab.id) { mutableStateOf(false) }
    var snapshotTriggerBounds by remember(tab.id) { mutableStateOf<Rect?>(null) }

    fun dismissSnapshotPopover() {
        snapshotOpen = false
        onReturnFocus()
    }
    val finalizing = state.captureFinalizationStatus(tab.id) == CAPTURE_FINALIZING_STATUS
    var overflowOpen by remember(tab.id) { mutableStateOf(false) }
    var overflowHovered by remember(tab.id) { mutableStateOf(false) }
    val density = LocalDensity.current.density

    fun openCaptureSettings() {
        state.requestedSettingsPage = SettingsPage.CaptureVideo
        state.settingsOpen = true
        onReturnFocus()
    }

    Column(Modifier.fillMaxWidth().background(colors.p2)) {
        // Status cluster (device chip + rec/state + storage/video) sits on the left; the action
        // buttons are right-aligned and never shrink — narrow windows are handled by letting the
        // status text truncate instead of the strip scrolling sideways (see Problem 1 in the
        // restyle plan this strip follows).
        Row(
            Modifier.fillMaxWidth().height(CAPTURE_STRIP_HEIGHT_DP.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CaptureDeviceChip(model = deviceModel, serial = deviceSerial, live = active)
            when {
                finalizing -> AppText(
                    CAPTURE_FINALIZING_STATUS, color = colors.ts, fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                active -> CaptureRecordingIndicator(
                    elapsedMs = sessionElapsed(snapshot),
                    waitingForDevice = captureDeviceUnavailable(snapshot),
                )
                else -> AppText(
                    snapshot.state.name, color = colors.td, fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            CaptureStorageMeter(usedBytes = snapshot.logBytes, limitBytes = session?.settings?.sessionLimitBytes)
            CaptureVideoPill(snapshot = snapshot, onClick = ::openCaptureSettings)
            if (deviceEvents != null) {
                CaptureDeviceEventsDropdown(state, tab, deviceEvents, onReturnFocus)
            }
            if (active) CaptureFollowBadges(state = state, tab = tab)
            Spacer(Modifier.weight(1f))
            // Right action cluster: its own row with tighter 8dp spacing, every button a uniform
            // 30dp tall — deliberately kept as a nested Row (not folded into the outer 12dp
            // rhythm) so it reads as one grouped control cluster, right-aligned by the Spacer above.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CaptureMarkIssueButton(
                    enabled = active,
                    onClick = {
                        state.markIssue(tab.id)
                        onReturnFocus()
                    },
                )
                ToolbarBtn(
                    label = "Screenshot",
                    icon = Icons.Outlined.AddAPhoto,
                    showLabel = false,
                    tooltip = "Capture a device screenshot",
                    enabled = screenshotButtonEnabled(snapshot, screenshotCapability),
                    modifier = Modifier.height(30.dp),
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
                    onClick = {
                        state.screenshotCapture(tab.id)
                        onReturnFocus()
                    },
                )
                ToolbarBtn(
                    label = "Stop",
                    icon = Icons.Outlined.Stop,
                    tooltip = "Stop capture",
                    enabled = active,
                    modifier = Modifier.height(30.dp),
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
                    onClick = {
                        state.stopCaptureTab(tab.id)
                        onReturnFocus()
                    },
                )
                Box(Modifier.onGloballyPositioned { snapshotTriggerBounds = it.boundsInWindow() }) {
                    ToolbarBtn(
                        // Trailing caret rather than a split button: ToolbarBtn has no slot for a
                        // separate trailing element, so the simplest faithful rendering of "opens a
                        // popover" is baking the indicator into the label itself.
                        label = "Save snapshot ▾",
                        icon = Icons.Outlined.Save,
                        active = true,
                        tooltip = "Export a capture snapshot",
                        enabled = active,
                        modifier = Modifier.height(30.dp),
                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
                        onClick = {
                            if (snapshotOpen) {
                                dismissSnapshotPopover()
                            } else {
                                snapshotOpen = true
                            }
                        },
                    )
                    if (snapshotOpen) {
                        CaptureSnapshotPopover(
                            state = state,
                            tab = tab,
                            snapshot = snapshot,
                            triggerBounds = snapshotTriggerBounds,
                            onDismiss = ::dismissSnapshotPopover,
                            onReturnFocus = onReturnFocus,
                        )
                    }
                }
                Box {
                    TooltipArea(tooltip = { ToolbarTooltip("More capture actions") }) {
                        Box(
                            Modifier.size(30.dp)
                                .background(if (overflowHovered) colors.hv else Color.Transparent, CORNER_MD)
                                .clip(CORNER_MD)
                                .clickable {
                                    overflowOpen = !overflowOpen
                                    onReturnFocus()
                                }
                                .onPointerEvent(PointerEventType.Enter) { overflowHovered = true }
                                .onPointerEvent(PointerEventType.Exit) { overflowHovered = false },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Outlined.MoreHoriz,
                                contentDescription = "More capture actions",
                                tint = colors.ts,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (overflowOpen) {
                        // The gear ToolbarBtn and diagnostics PillBtn used to live in the strip itself;
                        // both are low-frequency actions, so they move here to make room for the
                        // storage meter/video pill/Mark issue button without the strip scrolling or
                        // shrinking (see the table in the restyle plan's Phase 1).
                        Popup(
                            alignment = Alignment.TopEnd,
                            offset = IntOffset(0, (CAPTURE_STRIP_HEIGHT_DP * density).toInt()),
                            onDismissRequest = {
                                overflowOpen = false
                                onReturnFocus()
                            },
                            properties = PopupProperties(focusable = true),
                        ) {
                            Column(
                                Modifier.width(220.dp)
                                    .background(colors.p, RoundedCornerShape(7.dp))
                                    .border(1.dp, colors.br, RoundedCornerShape(7.dp))
                                    .padding(vertical = 4.dp),
                            ) {
                                Seq3DropdownMenuItem("Capture settings…") {
                                    overflowOpen = false
                                    openCaptureSettings()
                                }
                                Seq3DropdownMenuItem("Open capture folder", enabled = session != null) {
                                    session?.let { state.openRetainedCaptureFolder(it.id) }
                                    overflowOpen = false
                                    onReturnFocus()
                                }
                                Seq3DropdownMenuItem(
                                    "Diagnostics (${snapshot.diagnostics.size})",
                                    active = diagnosticsOpen,
                                ) {
                                    diagnosticsOpen = !diagnosticsOpen
                                    overflowOpen = false
                                    onReturnFocus()
                                }
                            }
                        }
                    }
                }
            }
        }
        // One truncating status row replaces the previous ad hoc stack: the external-mirror error
        // (if any) takes priority since it signals a real failure, otherwise the last screenshot
        // status — the strip's only feedback for the Screenshot/Mark issue buttons now that
        // diagnostics live behind the ⋯ menu instead of always being in view.
        val mirrorError = state.captureService.error
            ?.takeIf { it.startsWith("External scrcpy mirror could not open:") }
        val microphoneWarning = latestMicrophoneCaptureWarning(snapshot.diagnostics)
        // A persistent condition (nothing is being recorded), so it outranks the transient
        // screenshot status but not the two real failures above.
        val noVideoWarning = captureNoVideoWarning(snapshot)
        val warning = mirrorError ?: microphoneWarning ?: noVideoWarning
        // Informational, not a failure: the window is up again, just silent. Lowest priority and not red.
        val mirrorAudioNotice = latestMirrorAudioFallbackNotice(snapshot.diagnostics)
        val statusLine = warning ?: mirrorAudioNotice ?: state.captureScreenshotStatus
        if (statusLine != null) {
            AppText(
                statusLine,
                color = if (warning != null) DANGER_RED else colors.ts,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
        if (!snapshotOpen) {
            CaptureExportStatusLine(
                state = state,
                sessionId = session?.id,
                onReturnFocus = onReturnFocus,
            )
        }
        // Its own row rather than a status-line candidate: the paused state is persistent and carries a
        // button, so it must not be hidden by (or hide) the transient screenshot status, and a real
        // failure (mirror error / microphone warning) above it stays visible alongside it.
        tab.tailPausedAtRow?.let { pausedAt ->
            val backlogShortfall = state.captureLogResumeBacklogShortfall(tab.id)
            val resumeEnabled = captureLogResumeEnabled(state.heapPressure, backlogShortfall)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppText(
                    captureLogPausedMessage(pausedAt),
                    color = if (state.heapPressure == HeapPressure.CRITICAL) DANGER_RED else colors.warn,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                ToolbarBtn(
                    label = "Resume",
                    tooltip = if (resumeEnabled) {
                        "Load the rows recorded while paused"
                    } else {
                        captureLogResumeBlockedReason(state.heapPressure, backlogShortfall)
                    },
                    enabled = resumeEnabled,
                    modifier = Modifier.height(24.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    onClick = {
                        state.resumeCaptureLogView(tab.id)
                        // The clickable took keyboard focus; hand it back (CLAUDE.md focus gotcha).
                        onReturnFocus()
                    },
                )
            }
        }
        if (diagnosticsOpen) {
            CaptureDiagnosticsDrawer(
                state = state,
                tab = tab,
                snapshot = snapshot,
                onDismiss = {
                    diagnosticsOpen = false
                    onReturnFocus()
                },
            )
        }
    }
}

/** Pill-shaped device identity chip (Problem 2 of the restyle plan): a state dot, the model
 * (truncated with an ellipsis if it must, via [widthIn]) and the full serial in monospace, which
 * never truncates — the serial is the identifying part a fixed-width column used to cut off. */
@Composable
internal fun CaptureDeviceChip(model: String, serial: String, live: Boolean, modifier: Modifier = Modifier) {
    val colors = tc()
    Row(
        modifier
            .background(colors.p, RoundedCornerShape(50))
            .border(1.dp, colors.br, RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(7.dp).background(if (live) colors.ok else colors.td, RoundedCornerShape(50)))
        AppText(
            model,
            color = colors.tx,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 130.dp),
        )
        if (serial.isNotBlank()) {
            AppText(serial, color = colors.td, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
    }
}

/** Recording indicator shown next to (not inside) the device chip while a capture is active. */
@Composable
internal fun CaptureRecordingIndicator(elapsedMs: Long, waitingForDevice: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).background(if (waitingForDevice) tc().warn else DANGER_RED, RoundedCornerShape(50)))
        AppText(
            if (waitingForDevice) "Waiting for device · ${formatCaptureElapsed(elapsedMs)}" else formatCaptureElapsed(elapsedMs),
            color = if (waitingForDevice) tc().warn else DANGER_RED,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
        )
    }
}

private val CAPTURE_MARK_ISSUE_CORNER = RoundedCornerShape(8.dp)

/** Not a plain [ToolbarBtn] call: that widget's icon slot is a fixed-size
 * [androidx.compose.material.icons.Icons] vector tinted from the row's normal palette, and this
 * control needs to read as a filled danger action with a 16dp radial-gradient "dome" rather than a
 * flat Material icon — so it copies ToolbarBtn's chrome (30dp tall, matching its Screenshot/Stop/
 * Save snapshot siblings) instead of reusing it directly. Enabled by `recorderIsActive(snapshot)`,
 * matching the Stop button's own gate exactly since a marker only makes sense while a capture is
 * running. */
@Composable
internal fun CaptureMarkIssueButton(enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = tc()
    var hovered by remember { mutableStateOf(false) }
    val mutedColor = colors.td.copy(alpha = .5f)
    val domeHighlight = remember { lerp(DANGER_RED, Color.White, 0.5f) }
    TooltipArea(tooltip = { ToolbarTooltip("Mark this moment as an issue") }) {
        Box(
            modifier
                .height(30.dp)
                .border(1.dp, if (enabled) DANGER_RED.copy(alpha = .6f) else colors.br, CAPTURE_MARK_ISSUE_CORNER)
                .background(
                    when {
                        enabled && hovered -> DANGER_RED.copy(alpha = .16f)
                        enabled -> DANGER_RED.copy(alpha = .10f)
                        else -> Color.Transparent
                    },
                    CAPTURE_MARK_ISSUE_CORNER,
                )
                .clip(CAPTURE_MARK_ISSUE_CORNER)
                .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) { hovered = false }
                .padding(start = 10.dp, end = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            DisableSelection {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(16.dp).drawBehind {
                            if (enabled) {
                                drawCircle(
                                    brush = Brush.radialGradient(
                                        colors = listOf(domeHighlight, DANGER_RED),
                                        center = Offset(size.width * 0.34f, size.height * 0.30f),
                                        radius = size.maxDimension * 0.75f,
                                    ),
                                )
                            } else {
                                drawCircle(color = mutedColor)
                            }
                        },
                    )
                    AppText(
                        "Mark issue",
                        color = if (enabled) DANGER_RED else mutedColor,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

/**
 * Chrome for a capture tab whose recording has stopped: no live controller/recorder exists any
 * more, so this reads the retained [CaptureSession] straight off disk (via [CaptureService],
 * already kept fresh by [AppState.stopCaptureTab]'s `updateSessions()` call) instead of collecting
 * a [RecorderSnapshot]. Save ZIP and Open folder deliberately reuse the exact same
 * [AppState.saveRetainedCapture] / [AppState.openRetainedCaptureFolder] calls the "Retained
 * sessions" list in [HomeCaptureSection] already uses for a session with no open tab — the
 * underlying export has never needed a live recorder (CaptureArchiveExporter.export takes a
 * CaptureSession, not a controller), only the previous wiring did.
 */
@Composable
private fun CaptureStoppedStrip(
    state: AppState,
    tab: LogTab,
    onReturnFocus: () -> Unit,
    deviceEvents: CaptureDeviceEventsModel? = null,
) {
    val sessionId = tab.captureSourceSessionId ?: return
    val session = state.captureSnapshotSessionFor(tab.id)
    val imported = state.isImportedCaptureSnapshot(tab.id)
    val colors = tc()
    var snapshotOpen by remember(tab.id) { mutableStateOf(false) }
    var snapshotTriggerBounds by remember(tab.id) { mutableStateOf<Rect?>(null) }
    val exportStatusOwner = captureExportStatusOwnerForSurface(
        session?.id,
        state.captureExportOwner,
        state.captureExportSessionId,
    )
    val exportStatus = captureExportStatusFor(
        session?.id, exportStatusOwner, state.captureExportBusy, state.captureExportResult, state.captureExportError,
        state.captureExportWarning, state.captureExportCancelled,
    )
    val (deviceModel, deviceSerial) = captureSessionDeviceParts(session, tab.filename.removePrefix("Capture — "))
    Column(Modifier.fillMaxWidth().background(colors.p2)) {
        Row(
            Modifier.fillMaxWidth().height(CAPTURE_STRIP_HEIGHT_DP.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CaptureDeviceChip(model = deviceModel, serial = deviceSerial, live = false)
            AppText(
                "Stopped · ${formatCaptureElapsed(session?.elapsedMs ?: 0L)}",
                color = colors.td, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            // No weight on this text. It used to carry weight(1f, fill = false) *and* be followed
            // by a Spacer(weight(1f)): two weighted children split the row's spare space in half,
            // which left a gap in the middle of the strip and pushed the actions hard against the
            // right edge, detached from everything else. The Spacer alone is what right-aligns the
            // cluster, exactly as in the live strip.
            AppText(
                captureStoppedSummary(tab, session?.logFile?.length() ?: 0L),
                color = colors.td, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (deviceEvents != null) {
                CaptureDeviceEventsDropdown(state, tab, deviceEvents, onReturnFocus)
            }
            Spacer(Modifier.weight(1f))
            Box(Modifier.onGloballyPositioned { snapshotTriggerBounds = it.boundsInWindow() }) {
                ToolbarBtn(
                    label = "Save snapshot ▾",
                    icon = Icons.Outlined.Save,
                    active = true,
                    tooltip = "Choose a time range and export ZIP or Indagium Compact (.ind)",
                    enabled = session != null,
                    modifier = Modifier.height(30.dp),
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
                    onClick = {
                        if (snapshotOpen) {
                            snapshotOpen = false
                        } else {
                            snapshotOpen = true
                        }
                        onReturnFocus()
                    },
                )
                if (snapshotOpen && session != null) {
                    CaptureSnapshotPopover(
                        state = state,
                        tab = tab,
                        snapshot = RecorderSnapshot(
                            state = RecorderState.STOPPED,
                            session = session,
                            logBytes = session.logFile.length(),
                            indexedRows = tab.logData.size,
                        ),
                        triggerBounds = snapshotTriggerBounds,
                        onDismiss = {
                            snapshotOpen = false
                            onReturnFocus()
                        },
                        onReturnFocus = onReturnFocus,
                    )
                }
            }
            ToolbarBtn(
                label = if (exportStatus.busy) "Saving…" else "Save ZIP",
                icon = Icons.Outlined.Save,
                tooltip = "Save the complete stopped capture as a ZIP archive",
                enabled = session != null && !state.captureExportBusy,
                modifier = Modifier.height(30.dp),
                contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
                onClick = {
                    state.saveRetainedCapture(sessionId, tab.id, CaptureExportFormat.ZIP)
                    onReturnFocus()
                },
            )
            ToolbarBtn(
                label = if (exportStatus.busy) "Saving…" else "Save Compact",
                icon = Icons.Outlined.Save,
                tooltip = "Save the complete capture as Indagium Compact (.ind, zstd log + AV1)",
                enabled = session != null && !state.captureExportBusy,
                modifier = Modifier.height(30.dp),
                contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
                onClick = {
                    state.saveRetainedCapture(sessionId, tab.id, CaptureExportFormat.COMPACT)
                    onReturnFocus()
                },
            )
            if (!imported) ToolbarBtn(
                label = "Open folder",
                icon = Icons.Outlined.FolderOpen,
                tooltip = "Open the capture's session folder",
                enabled = session != null,
                modifier = Modifier.height(30.dp),
                contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp),
                onClick = {
                    state.openRetainedCaptureFolder(sessionId)
                    onReturnFocus()
                },
            )
        }
        // The tab's log view was paused at critical heap pressure and never caught up: it shows only a
        // prefix, while Save ZIP / the archive read the session files and hold the whole recording.
        tab.tailPausedAtRow?.let { shown ->
            AppText(
                captureLogTruncatedNote(shown),
                color = colors.warn,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
        if (!snapshotOpen && exportStatus.busy) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppText(state.captureExportBusyMessage ?: "Saving ZIP…", color = colors.td, fontSize = 10.sp)
                IndeterminateLoadingLine(Modifier.weight(1f))
                AccentLink("Cancel", { state.cancelCaptureSnapshot(); onReturnFocus() })
            }
        }
        if (session == null) {
            AppText(
                "Session no longer on disk", color = DANGER_RED, fontSize = 10.sp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        if (!snapshotOpen) {
            CaptureExportNotice(
                result = exportStatus.result,
                error = exportStatus.error,
                onClose = { state.clearCaptureExportStatus() },
                onReclaimFocus = onReturnFocus,
                warning = exportStatus.warning,
                cancelled = exportStatus.cancelled,
            )
        }
    }
}

/** How long a successful ZIP save's "Saved …" line stays before it hides itself; errors never auto-hide. */
internal const val CAPTURE_EXPORT_NOTICE_MS = 8_000L

/** A Save ZIP that did nothing because [file] was already there: shown like a result (file name +
 * "Open folder", auto-hides) but styled as a warning, never as a failure. */
internal data class CaptureExportWarning(val message: String, val file: File)

/** What one surface (a stopped tab's strip, a launcher row, the snapshot popover) shows of the global
 * export status. */
internal data class CaptureExportStatusView(
    val busy: Boolean,
    val result: CaptureExportResult?,
    val error: String?,
    val warning: CaptureExportWarning? = null,
    val cancelled: Boolean = false,
)

/**
 * [AppState]'s export busy/result/error are global, so a surface shows them only when it is the
 * [owner] of the run: [sessionId] is the retained session it represents, or null for the live
 * snapshot popover (which owns exports started by exportCaptureSnapshot).
 */
internal fun captureExportStatusFor(
    sessionId: String?,
    owner: String?,
    busy: Boolean,
    result: CaptureExportResult?,
    error: String?,
    warning: CaptureExportWarning? = null,
    cancelled: Boolean = false,
): CaptureExportStatusView =
    if (sessionId == owner) CaptureExportStatusView(busy, result, error, warning, cancelled) else CaptureExportStatusView(false, null, null)

/** A stopped strip can recover an export that started in the live popover, whose owner is null,
 * once that popover is unmounted by Stop. Only the same source session may claim that status. */
internal fun captureExportStatusOwnerForSurface(
    sessionId: String?,
    owner: String?,
    sourceSessionId: String?,
): String? = owner ?: sourceSessionId?.takeIf { it == sessionId }

/**
 * The saved/failed line under a ZIP save: success shows the file name, "Open folder" and ×, and hides
 * itself after [CAPTURE_EXPORT_NOTICE_MS], as does the amber "Already saved" [warning]; a failure stays
 * until × is clicked. [onClose] clears the
 * status; [onReclaimFocus] runs only for a click, because a clicked control keeps keyboard focus (see
 * CLAUDE.md's Popup/clickable note) — an auto-hide has no click and must not steal focus from
 * whatever the user has since started typing in.
 */
@Composable
internal fun CaptureExportNotice(
    result: CaptureExportResult?,
    error: String?,
    onClose: () -> Unit,
    onReclaimFocus: () -> Unit,
    warning: CaptureExportWarning? = null,
    cancelled: Boolean = false,
) {
    if (result == null && error == null && warning == null && !cancelled) return
    val colors = tc()
    val latestOnClose by rememberUpdatedState(onClose)
    LaunchedEffect(result, warning, cancelled) {
        if (result != null || cancelled || (error == null && warning != null)) {
            delay(CAPTURE_EXPORT_NOTICE_MS)
            latestOnClose()
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (cancelled) {
            AppText(
                "Export cancelled", color = colors.ts, fontSize = 10.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
        } else if (error != null) {
            AppText(
                "Export failed: $error", color = DANGER_RED, fontSize = 10.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
        } else if (result != null) {
            AppText(
                if (result.extracted) "Extracted to ${result.file.name}" else "Saved ${result.file.name}",
                color = colors.ac, fontSize = 10.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
            AccentLink("Open folder", { revealInFileManager(result.file); onReclaimFocus() })
        } else if (warning != null) {
            AppText(
                warning.message, color = colors.warn, fontSize = 10.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
            AccentLink("Open folder", { revealInFileManager(warning.file); onReclaimFocus() })
        }
        // Right after the text (not pushed to the row's far end), so it reads as this notice's close.
        CloseButton(onClick = { onClose(); onReclaimFocus() })
    }
}

/** Single source-matched status surface for live and imported range exports when their editor is closed. */
@Composable
internal fun CaptureExportStatusLine(
    state: AppState,
    sessionId: String?,
    onReturnFocus: () -> Unit,
) {
    if (sessionId == null) return
    val owner = captureExportStatusOwnerForSurface(
        sessionId,
        state.captureExportOwner,
        state.captureExportSessionId,
    )
    val status = captureExportStatusFor(
        sessionId,
        owner,
        state.captureExportBusy,
        state.captureExportResult,
        state.captureExportError,
        state.captureExportWarning,
        state.captureExportCancelled,
    )
    if (status.busy) {
        val colors = tc()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AppText(state.captureExportBusyMessage ?: "Exporting capture…", color = colors.td, fontSize = 10.sp)
            IndeterminateLoadingLine(Modifier.weight(1f))
            AccentLink("Cancel", { state.cancelCaptureSnapshot(); onReturnFocus() })
        }
    } else {
        CaptureExportNotice(
            result = status.result,
            error = status.error,
            warning = status.warning,
            cancelled = status.cancelled,
            onClose = { state.clearCaptureExportStatus() },
            onReclaimFocus = onReturnFocus,
        )
    }
}

@Composable
private fun CaptureFinalizationBanner(status: String) {
    val colors = tc()
    Row(
        Modifier.fillMaxWidth().background(colors.p2).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppText(
            status,
            color = if (status == CAPTURE_FINALIZING_STATUS) colors.ts else DANGER_RED,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal enum class SnapshotRangeChoice(val label: String) {
    ALL("All"),
    LAST_MINUTES("Last N minutes"),
    SINCE_SAVE("Since last save"),
    SELECTION("Current selection"),
    AROUND_PLAYHEAD("Around playhead"),
    START_TO_PLAYHEAD("Start to playhead + offset"),
    EXPLICIT("Start and end"),
}

internal fun captureSnapshotCutoffForChoice(
    session: CaptureSession,
    choice: SnapshotRangeChoice,
    playheadElapsedMs: Long,
): Long = if (session.status != com.indagium.capture.CaptureStatus.RECORDING &&
    choice in setOf(SnapshotRangeChoice.LAST_MINUTES, SnapshotRangeChoice.SINCE_SAVE)
) {
    playheadElapsedMs.coerceIn(0L, session.elapsedMs.coerceAtLeast(0L))
} else {
    session.elapsedMs.coerceAtLeast(0L)
}

/** Resolves the editor's explicit-window choices against full capture bounds. Last N/Since Save
 * callers use [captureSnapshotCutoffForChoice] as their separate playhead cutoff; All and explicit
 * windows must still be able to include content after a stopped video's current playhead. */
internal fun captureSnapshotExplicitBounds(
    choice: SnapshotRangeChoice,
    durationMs: Long,
    playheadElapsedMs: Long,
    beforeMs: Long = CAPTURE_DEFAULT_PLAYHEAD_WINDOW_MS,
    afterMs: Long = CAPTURE_DEFAULT_PLAYHEAD_WINDOW_MS,
    offsetMs: Long = 0L,
    explicitStartMs: Long? = null,
    explicitEndMs: Long? = null,
): Pair<Long, Long>? {
    val endBound = durationMs.coerceAtLeast(0L)
    val playhead = playheadElapsedMs.coerceIn(0L, endBound)
    return when (choice) {
        SnapshotRangeChoice.AROUND_PLAYHEAD -> {
            val before = beforeMs.coerceAtLeast(0L)
            val after = afterMs.coerceAtLeast(0L)
            (playhead - before).coerceAtLeast(0L) to saturatedAdd(playhead, after).coerceAtMost(endBound)
        }
        SnapshotRangeChoice.START_TO_PLAYHEAD -> 0L to
            saturatedAdd(playhead, offsetMs.coerceAtLeast(0L)).coerceAtMost(endBound)
        SnapshotRangeChoice.EXPLICIT -> {
            val start = explicitStartMs ?: return -1L to -1L
            val end = explicitEndMs ?: return -1L to -1L
            start.coerceIn(0L, endBound) to end.coerceIn(0L, endBound)
        }
        else -> null
    }
}

private fun saturatedAdd(left: Long, right: Long): Long =
    if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

@Composable
internal fun CaptureSnapshotPopover(
    state: AppState,
    tab: LogTab,
    snapshot: RecorderSnapshot,
    triggerBounds: Rect?,
    onDismiss: () -> Unit,
    onReturnFocus: () -> Unit,
    editorTitle: String = "Capture snapshot",
) {
    DisposableEffect(state, tab.id) {
        onDispose { state.invalidateCaptureSnapshotPreview(tab.id) }
    }
    val colors = tc()
    val snapshotSessionId = snapshot.session?.id
    val matchingExportSource = snapshotSessionId != null && state.captureExportSessionId == snapshotSessionId
    val livePopover = state.captureControllerFor(tab.id) != null
    val popoverOwner = when {
        matchingExportSource -> state.captureExportOwner
        livePopover -> null
        else -> snapshotSessionId
    }
    // A running live-popover export keeps its null owner, with its source session tracked separately
    // so the stopped strip can recover the same status if Stop unmounts this popover.
    val exportStatus = if (livePopover && !matchingExportSource) {
        // Null is the live popover's owner only while its own source is recorded; otherwise it
        // would accidentally display an unrelated active snapshot's global null-owner status.
        CaptureExportStatusView(busy = false, result = null, error = null)
    } else {
        captureExportStatusFor(
            popoverOwner, state.captureExportOwner, state.captureExportBusy, state.captureExportResult, state.captureExportError,
            cancelled = state.captureExportCancelled,
        )
    }
    val density = LocalDensity.current
    val hostWindowSize = LocalWindowInfo.current.containerSize
    val hostWidth = with(density) { hostWindowSize.width.toDp() }
    val popupWidth = CAPTURE_SNAPSHOT_POPOVER_WIDTH.coerceAtMost((hostWidth - 16.dp).coerceAtLeast(1.dp))
    val marginPx = with(density) { 8.dp.roundToPx() }
    val gapPx = with(density) { 8.dp.roundToPx() }
    val belowSpacePx = triggerBounds?.let {
        (hostWindowSize.height - it.bottom.toInt() - marginPx - gapPx - 2).coerceAtLeast(1)
    } ?: (hostWindowSize.height - 2 * marginPx).coerceAtLeast(1)
    val aboveSpacePx = triggerBounds?.let {
        (it.top.toInt() - marginPx - gapPx - 2).coerceAtLeast(1)
    } ?: 0
    val placeAbove = aboveSpacePx > belowSpacePx
    val centered = triggerBounds == null
    val availableHeightPx = if (centered) {
        (hostWindowSize.height - 2 * marginPx).coerceAtLeast(1)
    } else if (placeAbove) {
        aboveSpacePx
    } else {
        belowSpacePx
    }
    val popupHeight = with(density) { availableHeightPx.toDp() }
        .coerceAtMost(CAPTURE_SNAPSHOT_POPOVER_MAX_HEIGHT)
    val popupPositionProvider = remember(density, placeAbove, centered) {
        with(density) {
            CaptureSnapshotPopupPositionProvider(
                marginPx = marginPx,
                gapPx = gapPx,
                placeAbove = placeAbove,
                centered = centered,
            )
        }
    }
    val bodyScroll = rememberScrollState()
    // This popover already resolves to the package-local `Popup` in MirrorOccludingLayers.kt,
    // which registers mirror occlusion for its own composition scope (see
    // RegisterMirrorOcclusionForCurrentWindow) — an explicit occlusion source here would only
    // double-register the same mask, so none is registered in this function.
    val session = snapshot.session
    val recordVideoConfigured = session?.settings?.recordVideo
    val canIncludeVideo = recordVideoConfigured == true
    val selection = remember(tab.id, tab.selected, tab.logData) { selectedCaptureOrdinals(tab) }
    var rangeChoice by remember(tab.id) { mutableStateOf(SnapshotRangeChoice.ALL) }
    var customMinutesText by remember(tab.id) { mutableStateOf("5") }
    var explicitStartText by remember(tab.id, session?.id) { mutableStateOf("00:00") }
    var explicitEndText by remember(tab.id, session?.id, snapshot.state) {
        mutableStateOf(formatCaptureElapsed(session?.elapsedMs ?: 0L))
    }
    var playheadOffsetMinutesText by remember(tab.id) { mutableStateOf("0") }
    var playheadBeforeMinutesText by remember(tab.id) { mutableStateOf("5") }
    var playheadAfterMinutesText by remember(tab.id) { mutableStateOf("5") }
    var includeVideo by remember(tab.id, recordVideoConfigured) { mutableStateOf(canIncludeVideo) }
    // The Format section's choice: an archive format, or (only for a tab opened from an archive) a plain-file extraction.
    var output by remember(tab.id) { mutableStateOf<SnapshotOutput>(SnapshotOutput.Archive(CaptureExportFormat.ZIP)) }
    val exportFormat = (output as? SnapshotOutput.Archive)?.format ?: CaptureExportFormat.ZIP
    // Not remembered: a restored archive tab links its source after its rows, and the read recomposes when it does.
    val extractSource = state.captureExtractSourceFor(tab.id)
    val extractKind = (output as? SnapshotOutput.Extract)?.kind?.takeIf { extractSource != null }
    val extracting = extractKind != null
    var overwriteConfirmed by remember(tab.id) { mutableStateOf(false) }
    val customMinutes = parseCaptureSnapshotMinutes(customMinutesText)
    val range = when (rangeChoice) {
        SnapshotRangeChoice.ALL -> CaptureRange.ALL
        SnapshotRangeChoice.LAST_MINUTES -> when (customMinutes) {
            5 -> CaptureRange.LAST_FIVE
            10 -> CaptureRange.LAST_TEN
            else -> CaptureRange.CUSTOM
        }
        SnapshotRangeChoice.SINCE_SAVE -> CaptureRange.SINCE_SAVE
        SnapshotRangeChoice.SELECTION -> CaptureRange.SELECTION
        SnapshotRangeChoice.AROUND_PLAYHEAD, SnapshotRangeChoice.START_TO_PLAYHEAD, SnapshotRangeChoice.EXPLICIT -> CaptureRange.EXPLICIT
    }
    val playheadElapsedMs = session?.let { capturePlayheadElapsedMs(state, tab, it) } ?: 0L
    val snapshotCutoffMs = session?.let { current ->
        captureSnapshotCutoffForChoice(current, rangeChoice, capturePlayheadElapsedMs(state, tab, current))
    } ?: 0L
    val explicitBounds = session?.let { current ->
        captureSnapshotExplicitBounds(
            choice = rangeChoice,
            durationMs = current.elapsedMs,
            playheadElapsedMs = playheadElapsedMs,
            beforeMs = (playheadBeforeMinutesText.toLongOrNull()?.coerceAtLeast(0L) ?: 0L) * 60_000L,
            afterMs = (playheadAfterMinutesText.toLongOrNull()?.coerceAtLeast(0L) ?: 0L) * 60_000L,
            offsetMs = (playheadOffsetMinutesText.toLongOrNull()?.coerceAtLeast(0L) ?: 0L) * 60_000L,
            explicitStartMs = parseCaptureElapsed(explicitStartText),
            explicitEndMs = parseCaptureElapsed(explicitEndText),
        )
    }
    val defaultFilename = session?.let {
        renderCaptureFilename(
            template = it.settings.filenameTemplate,
            device = it.device,
            startEpochMs = it.startedEpochMs,
            range = range,
            counter = it.exportCounter,
            label = it.settings.label,
        )
    } ?: "capture.zip"
    var basename by remember(tab.id, defaultFilename) {
        mutableStateOf(defaultFilename.removeSuffix(".zip"))
    }
    val extractVideoExtension = captureExtractVideoExtension(extractSource)
    val extractSuffix = extractKind?.let { captureExtractSuffix(it, extractVideoExtension) }.orEmpty()
    var extractName by remember(tab.id, extractSource?.archive) {
        mutableStateOf(extractSource?.let { captureExtractDefaultName(it.archive) }.orEmpty())
    }
    val destinationDirectory = state.effectiveCaptureSnapshotsDir()
    val filename = if (extracting) captureExtractTargetName(extractName, extractSuffix) else captureArchiveName(basename, exportFormat)
    val destination = filename?.let { File(destinationDirectory, it) }
        ?: File(destinationDirectory, if (extracting) "extracted" else "capture.${exportFormat.extension}")
    val sinceSaveCutoffMs = session?.let { current ->
        captureSnapshotCutoffForChoice(current, SnapshotRangeChoice.SINCE_SAVE, playheadElapsedMs)
    } ?: 0L
    val sinceSaveEnabled = captureSinceSaveEnabled(session, sinceSaveCutoffMs, includeVideo)
    val sinceSaveHint = captureSinceSaveHint(session, sinceSaveCutoffMs, includeVideo)
    val explicitRangeEnabled = explicitBounds?.let { (start, end) ->
        start >= 0L && end > start && start < session.elapsedMs
    } ?: true
    val rangeValid = session != null &&
        (rangeChoice != SnapshotRangeChoice.LAST_MINUTES || customMinutes > 0) &&
        (rangeChoice != SnapshotRangeChoice.SINCE_SAVE || sinceSaveEnabled) &&
        explicitRangeEnabled &&
        (rangeChoice != SnapshotRangeChoice.SELECTION || selection != null)
    val request = session?.let {
        buildCaptureSnapshotExportRequest(
            tab = tab,
            destination = destination,
            range = range,
            customMinutes = customMinutes,
            includeVideo = includeVideo,
            cutoffElapsedMs = snapshotCutoffMs,
            overwriteExisting = overwriteConfirmed,
            explicitStartElapsedMs = explicitBounds?.first,
            explicitEndElapsedMs = explicitBounds?.second,
            format = exportFormat,
        )
    }
    val latestRequest by rememberUpdatedState(request)
    val previewRangeControls = when (rangeChoice) {
        SnapshotRangeChoice.AROUND_PLAYHEAD -> "$playheadBeforeMinutesText/$playheadAfterMinutesText"
        SnapshotRangeChoice.START_TO_PLAYHEAD -> playheadOffsetMinutesText
        SnapshotRangeChoice.EXPLICIT -> "$explicitStartText/$explicitEndText"
        else -> ""
    }
    val latestRangeChoice by rememberUpdatedState(rangeChoice)
    val latestRangeControls by rememberUpdatedState(previewRangeControls)
    val previewKey = if (session != null && request != null) {
        captureExportPreviewIdentity(session, request, rangeChoice, previewRangeControls)
    } else {
        null
    }
    val previewMatchesCurrentRange = previewKey != null && previewKey == state.captureExportPreviewKey
    val preview = if (previewMatchesCurrentRange) state.captureExportPreview else null
    val previewError = if (previewMatchesCurrentRange) state.captureExportPreviewError else null
    val sinceSaveHasContent = if (rangeChoice == SnapshotRangeChoice.SINCE_SAVE && session != null && sinceSaveEnabled) {
        request != null && preview?.let { captureSinceSavePreviewHasContent(session, request, it) } == true
    } else {
        true
    }
    val baseEnabled = rangeValid && !state.captureExportBusy && filename != null
    val enabled = baseEnabled && sinceSaveHasContent
    // What is already at the target, named for what it is: a folder, or a file (only a file may be overwritten).
    val extractConflict = extractKind?.let { kind ->
        captureExtractConflict(kind, exists = filename != null && destination.exists(), isDirectory = destination.isDirectory)
    }
    val extractEnabled = extractKind != null && captureExtractEnabled(
        kind = extractKind,
        targetNameValid = filename != null,
        videoAvailable = captureExtractVideoAvailable(extractSource),
        conflict = extractConflict ?: CaptureExtractConflict.NONE,
        overwriteConfirmed = overwriteConfirmed,
        busy = state.captureExportBusy,
    )
    // Off the EDT: file sizes of the cache files and the codec probe of the video. Neither runs the sparse preview scan.
    val extractPlan by produceState<Pair<CaptureExtractPlan?, String?>?>(null, tab.id, extractKind) {
        value = null
        val kind = extractKind ?: return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching { state.captureExtractPlanFor(tab.id, kind) }
                .fold({ it to null }, { null to (it.message ?: "Cannot read the opened archive") })
        }
    }
    val extractAv1 by produceState<Boolean?>(null, tab.id, extractKind) {
        value = null
        if (extractKind == null || extractKind == CaptureExtractKind.LOG_ONLY || !captureExtractVideoAvailable(extractSource)) {
            return@produceState
        }
        value = withContext(Dispatchers.IO) { state.captureExtractVideoIsAv1(tab.id) }
    }
    LaunchedEffect(
        rangeChoice, customMinutes, previewRangeControls, includeVideo, selection, basename, exportFormat,
        rangeValid, state.captureExportBusy, extracting,
    ) {
        // Extract copies the whole archive from the files on disk: no sparse preview scan runs for it.
        if (extracting || !rangeValid || filename == null || latestRequest == null) {
            state.invalidateCaptureSnapshotPreview(tab.id)
            return@LaunchedEffect
        }
        if (state.captureExportBusy) return@LaunchedEffect
        // Recorder state is published every ~250ms. Previewing on that raw elapsed value starts
        // an unbounded stream of index scans/remuxes while the popover is open. Controls still
        // refresh immediately (effect keys above), while this bounded tick keeps growing-video
        // coverage reasonably current without coupling preview work to recorder publication.
        while (true) {
            latestRequest?.let { state.previewCaptureSnapshot(tab.id, it, latestRangeChoice, latestRangeControls) }
            delay(CAPTURE_PREVIEW_REFRESH_INTERVAL_MS)
        }
    }

    // Keep a fixed viewport and pin the action row so live preview/error changes cannot move the
    // popup or push its buttons below the screen. The provider places it below and right-aligned
    // with the trigger, flipping above only when the window has no room below.
    Popup(
        popupPositionProvider = popupPositionProvider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            // heightIn(max=), not height(): a fixed height made the panel as tall as the whole
            // window below the trigger (capped at 680dp) no matter how little it had to show, so
            // a three-radio range picker rendered as a mostly-empty column. The body's own
            // verticalScroll still handles the case where the content genuinely exceeds the space.
            Modifier.width(popupWidth).heightIn(max = popupHeight)
                .background(colors.p, RoundedCornerShape(8.dp))
                .border(1.dp, colors.br, RoundedCornerShape(8.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AppText(editorTitle, color = colors.tx, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                SquareIconButton("×", fontSize = 14.sp, onClick = {
                    onDismiss()
                    onReturnFocus()
                })
            }
            Column(
                // fill = false so the body takes only the height it needs; a plain weight(1f)
                // would stretch to the parent's max constraint and re-introduce the empty panel
                // that heightIn(max=) above exists to avoid.
                Modifier.weight(1f, fill = false).verticalScroll(bodyScroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    AppText("Range", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    // Range is mutually exclusive (exactly one of All/Last N minutes/Since last
                    // save/Current selection applies to the export), so this is a radio group — see
                    // RadioRow in Components.kt — not a checkbox list. A checkbox implies "choose any",
                    // which was the semantic bug here even though it happened to render one selection
                    // at a time.
                    SnapshotRangeChoice.entries.forEach { choice ->
                        val choiceEnabled = !extracting && when (choice) {
                            SnapshotRangeChoice.SELECTION -> selection != null
                            SnapshotRangeChoice.SINCE_SAVE -> sinceSaveEnabled
                            else -> true
                        }
                        RadioRow(
                            // Extract always copies everything: show All, greyed out, whatever was picked before.
                            selected = if (extracting) choice == SnapshotRangeChoice.ALL else rangeChoice == choice,
                            onSelect = {
                                rangeChoice = choice
                                if (choice == SnapshotRangeChoice.EXPLICIT) {
                                    explicitStartText = "00:00"
                                    explicitEndText = formatCaptureElapsed(session?.elapsedMs ?: 0L)
                                }
                                onReturnFocus()
                            },
                            enabled = choiceEnabled,
                        ) {
                            AppText(choice.label, color = if (choiceEnabled) colors.ts else colors.td, fontSize = 11.sp)
                        }
                    }
                    val displayedSinceSaveHint = when {
                        rangeChoice != SnapshotRangeChoice.SINCE_SAVE || !sinceSaveEnabled -> sinceSaveHint
                        preview == null && previewError != null -> "Preview failed: $previewError"
                        preview == null -> "Checking this range for new rows, video, or device-availability records…"
                        sinceSaveHasContent -> sinceSaveHint
                        else -> "No complete log rows, usable video coverage, or device-availability records are available " +
                            "after ${formatCaptureElapsed(session?.effectiveSnapshotCheckpointMs ?: 0L)}."
                    }
                    AppText(
                        if (extracting) CAPTURE_EXTRACT_RANGE_HINT else displayedSinceSaveHint,
                        color = if (sinceSaveEnabled || extracting) colors.td else colors.ts,
                        fontSize = 10.sp,
                    )
                }
                if (!extracting && rangeChoice == SnapshotRangeChoice.LAST_MINUTES) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppText("Minutes", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        InlineField(
                            value = customMinutesText,
                            onValue = { value -> customMinutesText = value.filter(Char::isDigit).take(4) },
                            modifier = Modifier.width(64.dp),
                        )
                        if (customMinutes == 0) AppText("Enter a positive number", color = DANGER_RED, fontSize = 10.sp)
                    }
                }
                if (!extracting && rangeChoice in setOf(
                        SnapshotRangeChoice.AROUND_PLAYHEAD,
                        SnapshotRangeChoice.START_TO_PLAYHEAD,
                        SnapshotRangeChoice.EXPLICIT,
                    )
                ) {
                    when (rangeChoice) {
                        SnapshotRangeChoice.AROUND_PLAYHEAD -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            AppText("Before/after min", color = colors.td, fontSize = 10.sp)
                            InlineField(
                                value = playheadBeforeMinutesText,
                                onValue = { playheadBeforeMinutesText = it.filter(Char::isDigit).take(4) },
                                modifier = Modifier.width(44.dp),
                            )
                            InlineField(
                                value = playheadAfterMinutesText,
                                onValue = { playheadAfterMinutesText = it.filter(Char::isDigit).take(4) },
                                modifier = Modifier.width(44.dp),
                            )
                            AppText(
                                "${formatCaptureElapsed(explicitBounds?.first ?: 0L)}–${formatCaptureElapsed(explicitBounds?.second ?: 0L)}",
                                color = colors.td,
                                fontSize = 10.sp,
                            )
                        }
                        SnapshotRangeChoice.START_TO_PLAYHEAD -> Row(verticalAlignment = Alignment.CenterVertically) {
                            AppText("Offset minutes", color = colors.td, fontSize = 10.sp)
                            Spacer(Modifier.width(8.dp))
                            InlineField(
                                value = playheadOffsetMinutesText,
                                onValue = { playheadOffsetMinutesText = it.filter(Char::isDigit).take(4) },
                                modifier = Modifier.width(64.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            AppText("end ${formatCaptureElapsed(explicitBounds?.second ?: 0L)}", color = colors.td, fontSize = 10.sp)
                        }
                        SnapshotRangeChoice.EXPLICIT -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                AppText("Start (mm:ss or hh:mm:ss)", color = colors.td, fontSize = 10.sp)
                                InlineField(
                                    value = explicitStartText,
                                    onValue = { explicitStartText = it.filter { c -> c.isDigit() || c == ':' }.take(8) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                AppText("End (mm:ss or hh:mm:ss)", color = colors.td, fontSize = 10.sp)
                                InlineField(
                                    value = explicitEndText,
                                    onValue = { explicitEndText = it.filter { c -> c.isDigit() || c == ':' }.take(8) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        else -> Unit
                    }
                    if (!explicitRangeEnabled) AppText("Enter a non-empty range inside the capture duration.", color = DANGER_RED, fontSize = 10.sp)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppText("Format", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    RadioRow(
                        selected = !extracting && exportFormat == CaptureExportFormat.ZIP,
                        onSelect = {
                            output = SnapshotOutput.Archive(CaptureExportFormat.ZIP)
                            overwriteConfirmed = false
                            onReturnFocus()
                        },
                    ) {
                        AppText("ZIP · original video", color = colors.ts, fontSize = 11.sp)
                    }
                    RadioRow(
                        selected = !extracting && exportFormat == CaptureExportFormat.COMPACT,
                        onSelect = {
                            output = SnapshotOutput.Archive(CaptureExportFormat.COMPACT)
                            overwriteConfirmed = false
                            onReturnFocus()
                        },
                    ) {
                        AppText("Indagium Compact (.ind) · zstd log + AV1", color = colors.ts, fontSize = 11.sp)
                    }
                    if (!extracting && exportFormat == CaptureExportFormat.COMPACT) {
                        AppText(
                            "Smaller log (zstd) and AV1 video when it is smaller; otherwise the original video is kept. " +
                                "Existing AV1 is copied. AV1 playback uses software decoding. " +
                                "Opens in Indagium; use ZIP for other tools.",
                            color = colors.td,
                            fontSize = 10.sp,
                        )
                    }
                    if (extractSource != null) {
                        val videoAvailable = captureExtractVideoAvailable(extractSource)
                        AppText(
                            "Extract from this archive",
                            color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        listOf(
                            CaptureExtractKind.ALL_FILES to "All files · folder",
                            CaptureExtractKind.LOG_ONLY to "Log only · .log (plain text)",
                            CaptureExtractKind.VIDEO_ONLY to "Video only · .${extractVideoExtension ?: "mkv"}",
                        ).forEach { (kind, label) ->
                            val kindEnabled = kind != CaptureExtractKind.VIDEO_ONLY || videoAvailable
                            RadioRow(
                                selected = extractKind == kind,
                                onSelect = {
                                    output = SnapshotOutput.Extract(kind)
                                    overwriteConfirmed = false
                                    onReturnFocus()
                                },
                                enabled = kindEnabled,
                            ) {
                                AppText(label, color = if (kindEnabled) colors.ts else colors.td, fontSize = 11.sp)
                            }
                        }
                        if (!videoAvailable) AppText(CAPTURE_EXTRACT_NO_VIDEO_HINT, color = colors.td, fontSize = 10.sp)
                        if (extractKind == CaptureExtractKind.ALL_FILES) {
                            AppText(CAPTURE_EXTRACT_NOTES_HINT, color = colors.td, fontSize = 10.sp)
                        }
                        if (extractKind != null && captureExtractShowsAv1Note(
                                extractKind, videoAvailable, captureExtractIsCompactArchive(extractSource.archive), extractAv1,
                            )
                        ) {
                            AppText(CAPTURE_EXTRACT_AV1_NOTE, color = colors.td, fontSize = 10.sp)
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppText(
                        if (extractKind != null) captureExtractNameLabel(extractKind) else "Archive name",
                        color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
                    )
                    if (extractKind != null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            InlineField(
                                value = extractName,
                                onValue = { extractName = it.take(180); overwriteConfirmed = false },
                                modifier = Modifier.weight(1f),
                            )
                            if (extractSuffix.isNotEmpty()) AppText(extractSuffix, color = colors.td, fontSize = 11.sp)
                        }
                    } else {
                        InlineField(
                            value = basename,
                            onValue = { basename = it.take(180) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (filename == null) {
                        AppText(
                            if (extractKind == CaptureExtractKind.ALL_FILES) "Enter a valid folder name"
                            else if (extractKind != null) "Enter a valid file name"
                            else "Enter a valid archive basename",
                            color = DANGER_RED, fontSize = 10.sp,
                        )
                    }
                }
                if (!extracting) CheckRow(
                    includeVideo,
                    {
                        if (canIncludeVideo) includeVideo = !includeVideo
                        onReturnFocus()
                    },
                    enabled = canIncludeVideo,
                ) {
                    AppText(
                        "Include video",
                        color = if (canIncludeVideo) colors.ts else colors.td,
                        fontSize = 11.sp,
                    )
                }
                if (!extracting && recordVideoConfigured == false) {
                    AppText(
                        "Video recording was disabled for this capture. This archive will contain logs only.",
                        color = colors.td,
                        fontSize = 10.sp,
                    )
                }
                if (!extracting && includeVideo && canIncludeVideo && captureVideoUnavailableForRange(session)) {
                    AppText(
                        "Video is unavailable for the current range; only new log rows or device-availability records can be saved.",
                        color = colors.ts,
                        fontSize = 10.sp,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppText("Destination", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    AppText(
                        destination.absolutePath,
                        color = colors.ts,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    AppButton(
                        "Choose folder…",
                        { state.pickSaveFolder(SaveFolderKind.SNAPSHOTS); onReturnFocus() },
                        ButtonVariant.Secondary,
                        enabled = !state.captureExportBusy,
                    )
                }
                if (!extracting && rangeChoice == SnapshotRangeChoice.SELECTION && selection != null) {
                    AppText("Rows ${selection.first}–${selection.last}; separators between those rows are included.", color = colors.td, fontSize = 10.sp)
                }
                // Coverage lines are always laid out (placeholder until the async preview lands), so the
                // content-sized popover doesn't grow right after opening; the video line exists exactly
                // when video is included, whatever its outcome.
                if (extracting) {
                    val (plan, planError) = extractPlan ?: (null to null)
                    when {
                        plan != null -> AppText(
                            "Preview · ${captureExtractSizeLine(plan)}",
                            color = colors.ts, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 2,
                        )
                        planError != null -> AppText("Cannot extract: $planError", color = DANGER_RED, fontSize = 10.sp, maxLines = 3)
                        else -> AppText("Preview · measuring…", color = colors.td, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    }
                } else {
                    AppText(
                        "Preview · ${captureLogCoverageLine(preview)}",
                        color = if (preview == null) colors.td else colors.ts,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (!extracting && includeVideo) {
                    AppText(
                        "Preview · ${captureVideoCoverageLine(preview)}",
                        color = if (preview == null) colors.td else colors.ts,
                        fontSize = 10.sp,
                        maxLines = 2,
                    )
                }
                if (!extracting && preview == null && previewError != null) {
                    AppText("Preview unavailable: $previewError", color = DANGER_RED, fontSize = 10.sp, maxLines = 2)
                }
                if (extracting) {
                    // A folder is never replaced or merged, and nothing replaces a folder: only a file offers overwrite.
                    val conflict = extractConflict ?: CaptureExtractConflict.NONE
                    if (!(conflict == CaptureExtractConflict.NEEDS_OVERWRITE && overwriteConfirmed)) {
                        captureExtractConflictMessage(conflict)?.let { AppText(it, color = DANGER_RED, fontSize = 10.sp) }
                    }
                    if (conflict == CaptureExtractConflict.NEEDS_OVERWRITE && !overwriteConfirmed) {
                        AppButton("Confirm overwrite", { overwriteConfirmed = true; onReturnFocus() }, ButtonVariant.Secondary)
                    }
                } else if (filename != null && destination.exists() && !overwriteConfirmed) {
                    AppText(
                        "An archive with this name already exists. Confirm overwrite to continue.",
                        color = DANGER_RED,
                        fontSize = 10.sp,
                    )
                    AppButton("Confirm overwrite", { overwriteConfirmed = true; onReturnFocus() }, ButtonVariant.Secondary)
                }
                if (exportStatus.busy) {
                    IndeterminateLoadingLine(Modifier.fillMaxWidth())
                    state.captureExportBusyMessage?.let {
                        AppText(it, color = colors.td, fontSize = 10.sp)
                    }
                }
                exportStatus.error?.let { error ->
                    AppText("Export failed: $error", color = DANGER_RED, fontSize = 10.sp, maxLines = 3)
                }
                if (exportStatus.cancelled) {
                    AppText("Export cancelled", color = colors.ts, fontSize = 10.sp)
                }
                exportStatus.result?.let { result ->
                    AppText("Last export: ${result.file.name}: ${result.message}", color = colors.ac, fontSize = 10.sp, maxLines = 2)
                    if (includeVideo && result.videoCoveredEndMs != null && result.videoCoveredEndMs < result.logCoveredEndMs) {
                        AppText(
                            "Last export video coverage ends at ${formatCaptureElapsed(result.videoCoveredEndMs)}; " +
                                "log coverage ends at ${formatCaptureElapsed(result.logCoveredEndMs)}.",
                            color = colors.ts,
                            fontSize = 10.sp,
                            maxLines = 2,
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.captureExportBusy) {
                    DialogActionButton("Cancel export", active = true, danger = true) {
                        state.cancelCaptureSnapshot()
                        onReturnFocus()
                    }
                } else {
                    DialogActionButton("Cancel", active = false) {
                        onDismiss()
                    }
                    if (extractKind != null) {
                        DialogActionButton("Extract", active = true, enabled = extractEnabled) {
                            state.extractImportedCapture(tab.id, extractKind, destination, overwrite = overwriteConfirmed)
                            onReturnFocus()
                        }
                    } else {
                        // "Save ZIP" is the primary action (active = true, the accent-filled style);
                        // "Save + open" is the secondary variant of the same action, matching
                        // DialogActionButton's active/inactive convention elsewhere (e.g.
                        // SplitPromptDialog's "Split"/"Do Not Split").
                        DialogActionButton(
                            if (exportFormat == CaptureExportFormat.COMPACT) "Save Compact" else "Save ZIP",
                            active = true,
                            enabled = enabled,
                        ) {
                            request?.let { state.exportCaptureSnapshot(tab.id, it, openAfterSuccess = false) }
                            onReturnFocus()
                        }
                        DialogActionButton("Save + open", active = false, enabled = enabled) {
                            request?.let { state.exportCaptureSnapshot(tab.id, it, openAfterSuccess = true) }
                            // Close the editor after starting the job; the source-matched status
                            // remains visible outside it and AppState owns the open-on-success intent.
                            onDismiss()
                        }
                    }
                }
            }
        }
    }
}

private fun sessionElapsed(snapshot: RecorderSnapshot): Long =
    snapshot.session?.elapsedMs?.coerceAtLeast(0L) ?: 0L

@Composable
private fun CaptureDiagnosticsDrawer(
    state: AppState,
    tab: LogTab,
    snapshot: RecorderSnapshot,
    onDismiss: () -> Unit,
) {
    val colors = tc()
    Column(
        Modifier.fillMaxWidth().border(1.dp, colors.br).background(colors.p).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AppText("Capture diagnostics", color = colors.tx, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            AppButton("Close", onDismiss, ButtonVariant.Ghost)
        }
        AppText("Recorder: ${snapshot.state.name} · rows: ${snapshot.indexedRows} · log: ${formatCaptureBytes(snapshot.logBytes)}",
            color = colors.td, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        state.captureToolStatus?.let {
            AppText(it, color = colors.td, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 4)
        }
        state.captureScreenshotStatus?.let { AppText(it, color = colors.ts, fontSize = 10.sp) }
        state.screenshotCapability(tab.id).reason?.let {
            AppText("Screenshot unavailable: $it", color = DANGER_RED, fontSize = 10.sp, maxLines = 2)
        }
        val diagnostics = snapshot.diagnostics.takeLast(CAPTURE_DIAGNOSTICS_ROW_LIMIT)
        if (diagnostics.isEmpty()) {
            AppText("No recorder diagnostics", color = colors.td, fontSize = 10.sp)
        } else {
            diagnostics.forEach { line ->
                AppText(line, color = colors.ts, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Right-sidebar card for a live capture. The embedded mirror is deliberately kept separate from
 * recorder state: a mirror failure only updates its own status and never stops log recording.
 *
 * Layout, top to bottom: when embedded and attached there is no header at all — the picture
 * starts at the top and the status dot, Connect/Disconnect and detach live in its attached control
 * bar, because every dp of a header came out of the picture. The other branches (external, off,
 * detached) have no picture to protect and keep a full-bleed [DeviceHeaderRow]. Then the mirror
 * surface + its attached control bar (still `weight(1f)`, see the `flexible` doc in
 * EmbeddedMirrorPanel.kt for why that must not change), whose bar also opens the text-to-device
 * row; then a bounded/scrollable marker list. */
@Composable
internal fun CaptureCard(state: AppState, tab: LogTab) {
    if (tab.captureSessionId == null) return
    val snapshot = rememberCaptureSnapshot(state, tab)
    val colors = tc()
    val session = snapshot.session
    val mirrorMode = session?.settings?.effectiveMirrorMode ?: CaptureMirrorMode.DISABLED
    LaunchedEffect(tab.id, session?.id, mirrorMode) {
        if (mirrorMode == CaptureMirrorMode.EMBEDDED) {
            state.ensureEmbeddedMirror(tab.id, autoStart = true)
        }
    }
    val mirror = state.embeddedMirrorFor(tab.id)
    val clipboardState = remember(tab.id) { MirrorClipboardState() }
    // Collapsed by default: the list is something you open when you want it, the picture is not.
    var markersExpanded by remember(tab.id) { mutableStateOf(false) }
    val toggleMarkers = { markersExpanded = !markersExpanded }
    // Height of the open marker list, set by dragging the divider above it; the picture gets the rest.
    var markerListHeight by remember(tab.id) { mutableStateOf(MARKER_LIST_RESERVED_HEIGHT) }
    var cardHeight by remember(tab.id) { mutableStateOf(0.dp) }
    // What the list actually has right now. A width-limited picture leaves spare height, so the
    // list can already be taller than markerListHeight; dragging starts from this, not from the
    // stored value, or the first part of every drag would do nothing.
    var markerListSpace by remember(tab.id) { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    val detached = state.isEmbeddedMirrorDetached(tab.id)
    // This card fills the Video tile, which has a fixed height in the sidebar (videoSplit, default
    // 0.42). Keep this body bounded to the tile; do not add an inner verticalScroll, which gives
    // children an infinite max height and made the mirror keep its full 420dp even when the slot
    // was smaller. The tiling surface may scroll the whole sidebar column, while this card keeps
    // its measured height. Resizing is the sidebar's video divider, one level up.
    // The live mirror goes through MirrorAboveMarkersLayout so opening the bar's text row pushes
    // the markers down instead of shrinking the picture.
    if (mirrorMode == CaptureMirrorMode.EMBEDDED && !detached) {
        MirrorAboveMarkersLayout(
            extraMirrorHeight = if (clipboardState.expanded) MIRROR_TEXT_ROW_HEIGHT else 0.dp,
            belowReserve = SECTION_HEADER_HEIGHT + if (markersExpanded) DIVIDER_HEIGHT + markerListHeight else 0.dp,
            mirror = {
                EmbeddedMirrorPanel(
                    handle = mirror,
                    setupError = state.embeddedMirrorSetupError(tab.id),
                    onConnect = { state.openCaptureMirror(tab.id) },
                    onDisconnect = { state.stopEmbeddedMirror(tab.id) },
                    onDetach = { state.detachEmbeddedMirror(tab.id) },
                    fillAvailableHeight = true,
                    clipboardState = clipboardState,
                    modifier = Modifier.fillMaxWidth(),
                    hasAudio = mirror?.hasLiveAudio == true,
                    liveAudioEnabled = state.settings.captureSettings.playAudioLive,
                    onToggleLiveAudio = { state.setEmbeddedMirrorLiveAudioEnabled(tab.id, !state.settings.captureSettings.playAudioLive) },
                )
            },
            below = {
                Column {
                    if (markersExpanded) {
                        VDivider { dy ->
                            // Up (negative dy) grows the list. Keep MIN_MIRROR_HEIGHT for the picture.
                            val maxList = (cardHeight - SECTION_HEADER_HEIGHT - DIVIDER_HEIGHT - MIN_MIRROR_HEIGHT)
                                .coerceAtLeast(MIN_MARKER_LIST_HEIGHT)
                            val current = maxOf(markerListHeight, markerListSpace)
                            markerListHeight = (current - dy.dp).coerceIn(MIN_MARKER_LIST_HEIGHT, maxList)
                        }
                    }
                    CaptureMarkerSection(state, tab, markersExpanded, toggleMarkers)
                }
            },
            onBelowSpace = { px -> markerListSpace = with(density) { px.toDp() } - SECTION_HEADER_HEIGHT - DIVIDER_HEIGHT },
            modifier = Modifier.fillMaxSize().background(colors.p).clipToBounds()
                .onSizeChanged { cardHeight = with(density) { it.height.toDp() } },
        )
        return
    }
    Column(Modifier.fillMaxSize().background(colors.p)) {
        when (mirrorMode) {
            // Embedded but detached — the attached case returned above.
            CaptureMirrorMode.EMBEDDED -> {
                DeviceHeaderRow("DEVICE")
                Box(
                    Modifier.fillMaxWidth().padding(12.dp).height(76.dp)
                        .border(1.dp, colors.br, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    AppText(
                        "Device mirror is open in its own window.",
                        color = colors.td,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
            CaptureMirrorMode.EXTERNAL -> {
                DeviceHeaderRow("DEVICE")
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText(
                        "Device display is running in an external scrcpy window.",
                        color = colors.td,
                        fontSize = 10.sp,
                        maxLines = 2,
                    )
                    AppButton("Open scrcpy window", { state.openExternalCaptureMirror(tab.id) }, ButtonVariant.Secondary)
                }
            }
            CaptureMirrorMode.DISABLED -> {
                DeviceHeaderRow("DEVICE")
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    AppText("Device display is off for this capture.", color = colors.td, fontSize = 10.sp)
                }
            }
        }
        CaptureMarkerSection(state, tab, markersExpanded, toggleMarkers)
    }
}

/**
 * The mirror panel above the marker section, in a fixed-height card, with the picture taking
 * priority. The markers always get [belowReserve] (their header, plus a couple of rows while the
 * list is open); the mirror may use everything else, and is measured at its natural height within
 * that. The markers then get whatever is left and scroll inside it. So adding markers never resizes
 * the picture — only opening or closing the list, or the card itself changing size, does.
 *
 * [extraMirrorHeight] is the bar's text row while it is open: the panel takes that row back out
 * before sizing the picture, so the row pushes the markers down rather than shrinking the picture,
 * and whatever then passes the card's bottom edge is clipped by the caller. Needs a bounded height,
 * which the sidebar slot always is.
 */
@Composable
private fun MirrorAboveMarkersLayout(
    extraMirrorHeight: Dp,
    belowReserve: Dp,
    mirror: @Composable () -> Unit,
    below: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onBelowSpace: (Int) -> Unit = {},
) {
    Layout(contents = listOf(mirror, below), modifier = modifier) { (mirrorMeasurables, belowMeasurables), constraints ->
        val width = constraints.maxWidth
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else MIRROR_DEFAULT_HEIGHT.roundToPx()
        val mirrorMax = (height - belowReserve.roundToPx()).coerceAtLeast(0) + extraMirrorHeight.roundToPx()
        val mirrorPlaceables = mirrorMeasurables.map {
            it.measure(Constraints(minWidth = width, maxWidth = width, maxHeight = mirrorMax))
        }
        val mirrorHeight = mirrorPlaceables.maxOfOrNull { it.height } ?: 0
        val belowMax = (height - mirrorHeight).coerceAtLeast(0)
        val belowPlaceables = belowMeasurables.map {
            it.measure(Constraints(minWidth = width, maxWidth = width, maxHeight = belowMax))
        }
        layout(width, height) {
            onBelowSpace(belowMax)
            mirrorPlaceables.forEach { it.placeRelative(0, 0) }
            var y = mirrorHeight
            belowPlaceables.forEach {
                it.placeRelative(0, y)
                y += it.height
            }
        }
    }
}

/** Device/Elapsed/Storage/Video moved into the strip itself (Problem 1 in the restyle plan: they
 * used to be printed twice); this freed space is for markers instead.
 *
 * The list is always DERIVED from `<!-- indagium:marker v1 ... -->` Note headers in
 * `tab.annotations.blocks` (capture/CaptureMarkerCodec.kt, mirroring `diagram3/Seq3Codec`'s
 * approach for diagrams) — nothing about a marker is stored anywhere else, so this is the only
 * place that needs to know the on-disk shape. Memoised on the block list's own identity so a
 * completely unrelated annotation edit (e.g. typing in the prefix) doesn't re-walk every block.
 *
 * The header collapses the list; the caller owns that state because it also decides how much room
 * the list gets (see MirrorAboveMarkersLayout). The header and the short-lived Undo row sit outside
 * the scroll area so they stay put, and an Undo stays reachable while the list is collapsed. The
 * list takes whatever height is left, scrolls, and follows a newly added marker to the bottom. */
@Composable
private fun ColumnScope.CaptureMarkerSection(state: AppState, tab: LogTab, expanded: Boolean, onToggle: () -> Unit) {
    val colors = tc()
    val entries = remember(tab.id, tab.annotations.blocks) { deriveMarkerEntries(tab.annotations.blocks) }
    var pendingDelete by remember(tab.id) { mutableStateOf<MarkerListEntry?>(null) }
    SectionHeader("MARKERS · ${entries.size}", expanded = expanded, onToggle = onToggle)
    val undo = state.markerUndoByTab[tab.id]
    if (undo != null) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppText("Marker added", color = colors.td, fontSize = 11.sp, modifier = Modifier.weight(1f))
            AppButton("Undo", { state.undoMarkIssue(tab.id) }, ButtonVariant.Secondary)
        }
    }
    pendingDelete?.let { entry ->
        ConfirmDeleteMarkerDialog(
            entry = entry,
            onConfirm = {
                entry.marker.noteBlockId?.let { state.deleteMarker(tab.id, it) }
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }
    if (!expanded) return
    val scroll = rememberScrollState()
    LaunchedEffect(entries.size) {
        withFrameNanos { } // let the new row lay out so maxValue includes it
        scroll.animateScrollTo(scroll.maxValue)
    }
    Box(Modifier.fillMaxWidth().weight(1f, fill = false).padding(bottom = 10.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 14.dp).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (entries.isEmpty()) {
                AppText("No markers yet", color = colors.td, fontSize = 11.sp)
            } else {
                entries.forEachIndexed { index, entry ->
                    CaptureMarkerRow(state, tab, entry, highlighted = index == entries.lastIndex, onDelete = { pendingDelete = entry })
                }
            }
        }
        // Only when the list overflows (an always-on track would read as a disabled control) — and
        // then this Box is already at its full height, so fillMaxHeight matches the visible list.
        if (scroll.maxValue > 0) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scroll),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 2.dp),
                style = appScrollbarStyle(colors),
            )
        }
    }
}

/** Asks before deleting: a marker is evidence, and its note may already hold typed analysis. */
@Composable
private fun ConfirmDeleteMarkerDialog(entry: MarkerListEntry, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colors = tc()
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.width(360.dp).background(colors.p, RoundedCornerShape(8.dp))
                .border(1.dp, colors.br, RoundedCornerShape(8.dp)).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppText("Delete marker?", color = colors.tx, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            AppText(
                "\"${entry.marker.label}\" at ${formatCaptureElapsed(entry.marker.elapsedMs.coerceAtLeast(0L))} — " +
                    "its note, screenshot and log excerpt are removed from Notes, including anything typed in that note.",
                color = colors.td,
                fontSize = 11.sp,
                maxLines = 4,
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                DialogActionButton("Cancel", active = false, onClick = onDismiss)
                DialogActionButton("Delete", active = true, danger = true, onClick = onConfirm)
            }
        }
    }
}

private val CAPTURE_MARKER_ROW_CORNER = RoundedCornerShape(7.dp)
private val CAPTURE_MARKER_THUMB_CORNER = RoundedCornerShape(4.dp)
private val CAPTURE_MARKER_THUMB_WIDTH = 26.dp
private val CAPTURE_MARKER_THUMB_HEIGHT = 20.dp

/** One marker: elapsed + label (+ "(collecting…)" while its trailing LogRef hasn't landed yet —
 * see AppState.finishMarkerWindow) and a screenshot thumbnail on the right when the press took
 * one, inside a one-line bordered card. Single-click is only wired once a LogRef exists — before
 * that there is nothing yet for [AppState.requestAnnotationNavigation] to select — but
 * double-click always reveals the marker's own note in Notes, via the same channel AI evidence
 * cards use ([AppState.revealNoteBlock]/`aiEvidenceNoteTarget`), since that works off the note
 * block id alone and needs no LogRef. [highlighted] marks the newest marker (last in note order). */
@Composable
private fun CaptureMarkerRow(state: AppState, tab: LogTab, entry: MarkerListEntry, highlighted: Boolean, onDelete: () -> Unit) {
    val colors = tc()
    val logRef = entry.logRef
    val borderColor = if (highlighted) DANGER_RED.copy(alpha = .35f) else colors.br
    val bgColor = if (highlighted) DANGER_RED.copy(alpha = .07f) else colors.p2
    val timeColor = if (highlighted) DANGER_RED else colors.ts
    Row(
        Modifier.fillMaxWidth()
            .background(bgColor, CAPTURE_MARKER_ROW_CORNER)
            .border(1.dp, borderColor, CAPTURE_MARKER_ROW_CORNER)
            .clip(CAPTURE_MARKER_ROW_CORNER)
            .combinedClickable(
                onClick = { if (logRef != null) state.requestAnnotationNavigation(tab.id, logRef) },
                onDoubleClick = { entry.marker.noteBlockId?.let { state.revealNoteBlock(tab.id, it) } },
            )
            .padding(horizontal = 7.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        AppText(
            formatCaptureElapsed(entry.marker.elapsedMs.coerceAtLeast(0L)),
            color = timeColor,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
        )
        AppText(
            if (logRef == null) "${entry.marker.label} (collecting…)" else entry.marker.label,
            color = colors.tx,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        entry.screenshot?.let { image ->
            val bitmap = remember(image.id) { decodeImageBlockBitmap(image.bytes) }
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(width = CAPTURE_MARKER_THUMB_WIDTH, height = CAPTURE_MARKER_THUMB_HEIGHT)
                        .clip(CAPTURE_MARKER_THUMB_CORNER),
                )
            }
        }
        MarkerDeleteButton(onDelete)
    }
}

@Composable
private fun MarkerDeleteButton(onClick: () -> Unit) {
    val colors = tc()
    var hovered by remember { mutableStateOf(false) }
    TooltipArea(tooltip = { ToolbarTooltip("Delete marker") }) {
        Box(
            Modifier.size(22.dp)
                .background(if (hovered) colors.hv else Color.Transparent, CORNER_MD)
                .clip(CORNER_MD)
                .clickable(onClick = onClick)
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) { hovered = false },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Outlined.DeleteOutline,
                contentDescription = "Delete marker",
                tint = if (hovered) DANGER_RED else colors.td,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

/** One derived marker plus the screenshot/LogRef blocks written alongside it — everything between
 * its Note and the next one (or the end of Notes), matching the exact insertion order
 * AppState.markIssue writes: Note, then optionally an Image, then eventually a LogRef. */
private data class MarkerListEntry(
    val marker: CaptureMarker,
    val screenshot: AnnBlock.Image?,
    val logRef: AnnBlock.LogRef?,
)

/** The blocks a marker owns: its Note, then the first Image and first LogRef before the next Note —
 * the same grouping [deriveMarkerEntries] shows as one row, so deleting a row removes exactly what
 * the row displayed. */
internal fun markerOwnedBlockIds(blocks: List<AnnBlock>, noteId: String): List<String> {
    val start = blocks.indexOfFirst { it.id == noteId }
    if (start < 0) return emptyList()
    val following = blocks.drop(start + 1).takeWhile { it !is AnnBlock.Note }
    return listOfNotNull(
        noteId,
        following.firstOrNull { it is AnnBlock.Image }?.id,
        following.firstOrNull { it is AnnBlock.LogRef }?.id,
    )
}

private fun deriveMarkerEntries(blocks: List<AnnBlock>): List<MarkerListEntry> {
    val entries = mutableListOf<MarkerListEntry>()
    var i = 0
    while (i < blocks.size) {
        val block = blocks[i]
        val marker = (block as? AnnBlock.Note)?.let { parseMarkerHeader(it.text) }
        if (marker != null) {
            var screenshot: AnnBlock.Image? = null
            var logRef: AnnBlock.LogRef? = null
            var j = i + 1
            while (j < blocks.size && blocks[j] !is AnnBlock.Note) {
                when (val sibling = blocks[j]) {
                    is AnnBlock.Image -> if (screenshot == null) screenshot = sibling
                    is AnnBlock.LogRef -> if (logRef == null) logRef = sibling
                    else -> Unit
                }
                j++
            }
            entries.add(MarkerListEntry(marker.copy(noteBlockId = block.id), screenshot, logRef))
        }
        i++
    }
    return entries
}
