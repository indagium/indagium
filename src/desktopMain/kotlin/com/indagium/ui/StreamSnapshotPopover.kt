package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.DltRecordScanner
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCutSupport
import com.indagium.capture.UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE
import com.indagium.capture.streamHasHeader
import com.indagium.capture.streamHeaderLines
import com.indagium.model.DANGER_RED
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogTab
import com.indagium.utils.logFormatProfileFromJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException

private const val MILLIS_PER_MINUTE = 60_000L
private const val DEFAULT_MINUTES_TEXT = "5"
private const val MAX_FIELD_DIGITS = 4
private const val CLOCK_FIELD_LENGTH = 8
private const val ROWS_SCANNED_FOR_SOURCE_LINES = 32
private const val POPOVER_MARGIN_DP = 8
private const val PROVISIONAL_OPTIONS_POLL_MS = 1_000L

/** What the popover needs from disk, read off the UI thread: the manifest as it is now, and what the recording can be cut to. */
@Suppress("LongParameterList") // A plain value read once per look: one named field per fact the popover shows.
internal class StreamSnapshotOptions(
    val manifest: StreamCaptureManifest,
    /** The recording is still being written. */
    val live: Boolean,
    val cutSupport: StreamCutSupport,
    /** The manifest names a video file that exists and has its host start time. */
    val videoAvailable: Boolean,
    val videoIsMp4: Boolean,
    /**
     * The recording has a video or can still get one: its manifest names a video file (a running video script writes the name at its
     * start). Without it the popover says nothing about video and offers no playhead ranges.
     */
    val videoPossible: Boolean,
    val dlt: Boolean,
    /** The recording's end: the manifest's, else its file's last write; null while live (it is "now"). */
    val endEpochMs: Long?,
    /** [cutSupport] may still change as the format becomes known or new script DLT frames arrive. */
    val provisional: Boolean = false,
    /** The first source line after the header lines (a CSV header and raw rows before it): rows before it are in every cut anyway. */
    val firstRecordLine: Long = 1L,
    /** The capture has a video script it has not started yet: the manifest names its video only once it starts. */
    val videoStarting: Boolean = false,
    /** A video script still writes the video (false once it exited, even while the log goes on): a live MP4 is cut only after it ends. */
    val videoLive: Boolean = live,
    /** The storage-header frames cannot be aligned to the script capture's host clock. */
    val unmappedDltClock: Boolean = false,
    /** Displayed time for the save cursor, using host time when the recording has a mapped DLT clock. */
    val cursorEpochMs: Long? = manifest.saveCursorEpochMs,
)

/** Whether a save now leaves the video out until Stop: a live MP4 has no index to cut by until its script finishes it. */
internal fun streamVideoWaitsForStop(options: StreamSnapshotOptions): Boolean = options.videoAvailable && options.videoLive && options.videoIsMp4

/** [loadStreamSnapshotOptions], or null when the recording cannot be read right now: a failed read must not end the popover's effect. */
private fun readStreamSnapshotOptions(state: AppState, tab: LogTab, clockScan: DltRecordScanner.ClockScan): StreamSnapshotOptions? = try {
    loadStreamSnapshotOptions(state, tab, clockScan)
} catch (_: IOException) {
    null
}

/** Reads [StreamSnapshotOptions] for [tab]; null for a tab without a readable manifest or profile. Blocks on disk: run it on IO. */
private fun loadStreamSnapshotOptions(state: AppState, tab: LogTab, clockScan: DltRecordScanner.ClockScan): StreamSnapshotOptions? {
    val recording = tab.sourcePath?.takeIf { '!' !in it }?.let(::File) ?: return null
    val live = streamCaptureIsLive(state, tab)
    // Before the manifest: a video that starts between the two looks is then named by the manifest, or still to come. Read after it,
    // a manifest read before the start would be taken with a capture already past it (named nowhere, never polled for).
    val videoStarting = live && state.streamCaptureVideoStarting(tab.id)
    val manifest = StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording)) ?: return null
    val profile = state.pinnedLogFormatProfile(tab.id) ?: logFormatProfileFromJson(manifest.profileJson) ?: return null
    val video = snapshotVideoFile(recording, manifest)
    // One sampled length for every answer about a growing recording: the cut choices and whether they are settled must describe the
    // same bytes, or a choice read before the header (or the JSON shape) arrived could be kept as settled by a look made after it.
    val length = if (recording.isFile) recording.length() else 0L
    val headerLines = if (streamHasHeader(profile)) streamHeaderLines(profile, recording, length, includeUnterminatedLastLine = !live) else 0
    val formatCuts = streamRecordingCutSupport(profile, recording, live, length)
    val dlt = profile.engine == LogFormatEngine.DLT
    val clock = clockScan.readScriptClock(recording, length, manifest, dlt, formatCuts)
    val end = streamRecordingEndEpochMs(recording, manifest, live)
    val clockOffset = clock?.offset(end, manifest.firstLogOutputEpochMs)
    val unmappedDltClock = clock != null && clockOffset == null
    return StreamSnapshotOptions(
        manifest = manifest,
        live = live,
        cutSupport = if (unmappedDltClock) StreamCutSupport.ALL_ONLY else formatCuts,
        videoAvailable = video != null && video.isFile && video.length() > 0 && manifest.videoStartEpochMs != null,
        videoIsMp4 = video?.extension.equals("mp4", ignoreCase = true),
        videoPossible = video != null,
        dlt = dlt,
        endEpochMs = if (live) null else end,
        provisional = (live && clock != null) || streamCutSupportProvisional(profile, recording, live, length),
        firstRecordLine = (headerLines ?: 0) + 1L,
        videoStarting = videoStarting,
        videoLive = live && state.streamVideoMayStillChange(recording),
        unmappedDltClock = unmappedDltClock,
        cursorEpochMs = streamSnapshotCursorEpochMs(manifest, end, clockOffset),
    )
}

private fun streamSnapshotCursorEpochMs(manifest: StreamCaptureManifest, end: Long, clockOffset: Long?): Long? =
    if (clockOffset == null) manifest.saveCursorEpochMs
    else scriptDltHostCursor(manifest.saveCursorEpochMs, manifest.startedEpochMs..end, clockOffset)

private fun snapshotVideoFile(recording: File, manifest: StreamCaptureManifest): File? =
    manifest.videoFileName?.takeIf { File(it).name == it }?.let { File(recording.absoluteFile.parentFile, it) }

private fun DltRecordScanner.ClockScan.readScriptClock(
    recording: File,
    length: Long,
    manifest: StreamCaptureManifest,
    dlt: Boolean,
    cutSupport: StreamCutSupport,
) = if (dlt && manifest.kind == StreamCaptureKind.SCRIPT && cutSupport == StreamCutSupport.PARTIAL) {
    read(recording, length, manifest.startedEpochMs)
} else {
    null
}

/**
 * Whether the popover can stop reading the options again: they no longer change while it is open. Not yet while the cut choices are
 * [StreamSnapshotOptions.provisional], while a live recording's manifest cannot be read yet ([loaded] null; its choices are not known
 * either), and while a live recording's video is still to come (a configured script not started yet, one that named its file but has
 * not written it or its start time), so Include video becomes available as soon as the video does; and while a live MP4 is still
 * written ([streamVideoWaitsForStop]), so its "after Stop" hint goes once its script finished it.
 */
internal fun streamSnapshotOptionsSettled(loaded: StreamSnapshotOptions?, live: Boolean): Boolean = when {
    loaded == null -> !live
    loaded.provisional -> false
    // A live MP4 is left out until its script finishes it: the hint saying so goes once the video ends, so the popover keeps looking.
    else -> !(loaded.live && (loaded.videoStarting || (loaded.videoPossible && !loaded.videoAvailable) || streamVideoWaitsForStop(loaded)))
}

/** Whether "Current selection" can be saved, and if not, why. */
internal enum class StreamSelectionState { AVAILABLE, NOTHING_SELECTED, NEEDS_SOURCE_LINES }

/** [firstRecordLine]: rows before it (the header lines, see [StreamSnapshotOptions.firstRecordLine]) select no record, as the save reads them. */
internal fun streamSelectionState(rows: List<LogEntry>, selected: Set<Int>, dlt: Boolean, firstRecordLine: Long = 1L): StreamSelectionState {
    val available = if (dlt) {
        anyDltFrameSelected(rows, selected)
    } else {
        streamSelectedRows(rows, selected, dlt = false, firstRecordLine = firstRecordLine).firstLine != null
    }
    return when {
        available -> StreamSelectionState.AVAILABLE
        !dlt && rows.isNotEmpty() && rows.take(ROWS_SCANNED_FOR_SOURCE_LINES).none { it.sourceStartLine != null } ->
            StreamSelectionState.NEEDS_SOURCE_LINES
        else -> StreamSelectionState.NOTHING_SELECTED
    }
}

/** The popover's editable fields, in the Logcat popover's units: minutes in the text fields, `mm:ss` for the explicit window. */
@Stable
internal class StreamSnapshotForm {
    var range by mutableStateOf(SnapshotRangeChoice.ALL)
    var minutesText by mutableStateOf(DEFAULT_MINUTES_TEXT)
    var beforeMinutesText by mutableStateOf(DEFAULT_MINUTES_TEXT)
    var afterMinutesText by mutableStateOf(DEFAULT_MINUTES_TEXT)
    var offsetMinutesText by mutableStateOf("0")
    var startText by mutableStateOf("00:00")
    var endText by mutableStateOf("00:00")
    var includeVideo by mutableStateOf(true)
    var format by mutableStateOf(CaptureExportFormat.ZIP)

    val minutes: Int get() = parseCaptureSnapshotMinutes(minutesText)

    fun choice(): StreamSnapshotChoice = StreamSnapshotChoice(
        range = range,
        customMinutes = minutes,
        beforeMs = minutesToMs(beforeMinutesText),
        afterMs = minutesToMs(afterMinutesText),
        offsetMs = minutesToMs(offsetMinutesText),
        explicitStartMs = parseCaptureElapsed(startText),
        explicitEndMs = parseCaptureElapsed(endText),
        includeVideo = includeVideo,
        format = format,
    )

    private fun minutesToMs(text: String): Long = (text.toLongOrNull()?.coerceAtLeast(0L) ?: 0L) * MILLIS_PER_MINUTE
}

private fun SnapshotRangeChoice.needsPlayhead() = this == SnapshotRangeChoice.AROUND_PLAYHEAD || this == SnapshotRangeChoice.START_TO_PLAYHEAD

/** What the form can be saved as right now; every disabled choice has a reason the popover shows. */
private class StreamSnapshotAvailability(
    val options: StreamSnapshotOptions?,
    val selection: StreamSelectionState,
    val playhead: Boolean,
) {
    val partial: Boolean get() = options?.cutSupport == StreamCutSupport.PARTIAL

    /** The recording has a video, or can still get one; the video wording and the playhead choices exist only then. */
    val videoPossible: Boolean get() = options?.videoPossible == true

    /** The range choices the popover lists: the playhead ones only for a recording with video. */
    val choices: List<SnapshotRangeChoice>
        get() = SnapshotRangeChoice.entries.filter { videoPossible || !it.needsPlayhead() }

    fun enabled(choice: SnapshotRangeChoice): Boolean = when {
        options == null -> false
        choice == SnapshotRangeChoice.ALL -> true
        !partial -> false
        choice == SnapshotRangeChoice.SELECTION -> selection == StreamSelectionState.AVAILABLE
        choice == SnapshotRangeChoice.AROUND_PLAYHEAD || choice == SnapshotRangeChoice.START_TO_PLAYHEAD -> playhead
        else -> true
    }
}

/**
 * The snapshot popover of a DLT or script recording: the same range choices, format choices, wording and order as
 * `CaptureSnapshotPopover`, without the Logcat preview and Extract. It saves the chosen range as a ZIP or Compact archive, live or
 * after Stop.
 */
@Composable
internal fun StreamSnapshotPopover(
    state: AppState,
    tab: LogTab,
    triggerBounds: Rect?,
    onDismiss: () -> Unit,
    onReturnFocus: () -> Unit,
) {
    // Refresh while the format or script DLT clock can still change, when the tab pins a new format profile, and once more when a
    // stopping capture has finished its files: only then does the manifest say whether the video was kept.
    val live = streamCaptureIsLive(state, tab)
    val writesFiles = state.isStreamCaptureActive(tab.id)
    val options by produceState<StreamSnapshotOptions?>(
        null, tab.id, live, writesFiles, state.captureExportBusy, tab.logFormatProfileSnapshot,
    ) {
        val clockScan = DltRecordScanner.ClockScan()
        while (true) {
            val loaded = runInterruptible(Dispatchers.IO) { readStreamSnapshotOptions(state, tab, clockScan) }
            value = loaded
            if (streamSnapshotOptionsSettled(loaded, live)) break
            delay(PROVISIONAL_OPTIONS_POLL_MS)
        }
    }
    val form = remember(tab.id) { StreamSnapshotForm() }
    LaunchedEffect(options?.videoAvailable) { form.includeVideo = options?.videoAvailable == true }
    val selection = remember(tab.id, tab.selected, tab.logData, options?.dlt, options?.firstRecordLine) {
        streamSelectionState(tab.logData, tab.selected, options?.dlt == true, options?.firstRecordLine ?: 1L)
    }
    val playhead = tab.attachedVideo != null && options?.manifest?.videoStartEpochMs != null && options?.live == false
    val availability = StreamSnapshotAvailability(options, selection, playhead)
    val colors = tc()
    val (positionProvider, popupWidth, popupHeight) = rememberStreamPopoverGeometry(triggerBounds)
    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = {
            onDismiss()
            onReturnFocus()
        },
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier.width(popupWidth).heightIn(max = popupHeight)
                .background(colors.p, RoundedCornerShape(8.dp))
                .border(1.dp, colors.br, RoundedCornerShape(8.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AppText("Capture snapshot", color = colors.tx, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                SquareIconButton("×", fontSize = 14.sp, onClick = {
                    onDismiss()
                    onReturnFocus()
                })
            }
            // Where the playhead ranges are measured from, as the save measures them: the open video's position, else the end.
            val playheadMs = streamPlayheadElapsedMs(availability.options, state.existingVideoPositionMs(tab.id))
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                StreamRangeSection(form, availability, onReturnFocus)
                StreamRangeFields(form, availability, playheadMs)
                StreamFormatSection(form, availability.videoPossible, onReturnFocus)
                StreamVideoSection(form, availability, onReturnFocus)
                StreamDestinationSection(state, tab, onReturnFocus)
                state.streamCaptureRecordingOwner(tab)?.let { CaptureExportStatusLine(state, it, onReturnFocus) }
            }
            StreamSnapshotActions(state, tab, form, availability, playheadMs, onDismiss, onReturnFocus)
        }
    }
}

/** The position provider, width and height limit of a popover under [triggerBounds], the way the Logcat popover places itself. */
@Composable
private fun rememberStreamPopoverGeometry(triggerBounds: Rect?): Triple<CaptureSnapshotPopupPositionProvider, Dp, Dp> {
    val density = LocalDensity.current
    val windowSize = LocalWindowInfo.current.containerSize
    val margin = with(density) { POPOVER_MARGIN_DP.dp.roundToPx() }
    val hostWidth = with(density) { windowSize.width.toDp() }
    val below = triggerBounds?.let { (windowSize.height - it.bottom.toInt() - 2 * margin - 2).coerceAtLeast(1) }
        ?: (windowSize.height - 2 * margin).coerceAtLeast(1)
    val above = triggerBounds?.let { (it.top.toInt() - 2 * margin - 2).coerceAtLeast(1) } ?: 0
    val placeAbove = above > below
    val centered = triggerBounds == null
    val available = if (centered) (windowSize.height - 2 * margin).coerceAtLeast(1) else if (placeAbove) above else below
    val provider = remember(density, placeAbove, centered) {
        CaptureSnapshotPopupPositionProvider(marginPx = margin, gapPx = margin, placeAbove = placeAbove, centered = centered)
    }
    val width = CAPTURE_SNAPSHOT_POPOVER_WIDTH.coerceAtMost((hostWidth - (2 * POPOVER_MARGIN_DP).dp).coerceAtLeast(1.dp))
    val height = with(density) { available.toDp() }.coerceAtMost(CAPTURE_SNAPSHOT_POPOVER_MAX_HEIGHT)
    return Triple(provider, width, height)
}

private fun rangeTag(choice: SnapshotRangeChoice): String = "stream-snapshot-range-" + choice.name.lowercase().replace('_', '-')

/** A control that tests and accessibility find by [tag] as one node that carries its clickable child's click, and says when it is [enabled]. */
private fun Modifier.tagged(tag: String, enabled: Boolean = true): Modifier = testTag(tag).semantics(mergeDescendants = true) {
    if (!enabled) disabled()
}

@Composable
private fun StreamRangeSection(
    form: StreamSnapshotForm,
    availability: StreamSnapshotAvailability,
    onReturnFocus: () -> Unit,
) {
    val colors = tc()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        AppText("Range", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        availability.choices.forEach { choice ->
            val enabled = availability.enabled(choice)
            RadioRow(
                selected = form.range == choice,
                onSelect = {
                    form.range = choice
                    if (choice == SnapshotRangeChoice.EXPLICIT) {
                        form.startText = "00:00"
                        form.endText = formatCaptureElapsed(streamDurationMs(availability.options))
                    }
                    onReturnFocus()
                },
                modifier = Modifier.tagged(rangeTag(choice), enabled),
                enabled = enabled,
            ) {
                AppText(choice.label, color = if (enabled) colors.ts else colors.td, fontSize = 11.sp)
            }
        }
        streamRangeHints(availability).forEach { AppText(it, color = colors.td, fontSize = 10.sp, maxLines = 2) }
    }
}

/** Why a range choice is unavailable, or what "Since last save" will save. */
private fun streamRangeHints(availability: StreamSnapshotAvailability): List<String> {
    val options = availability.options ?: return emptyList()
    if (!availability.partial) {
        return listOf(
            when {
                options.unmappedDltClock && options.live ->
                    "The script's DLT timestamps could not be mapped to the capture clock. Save the whole recording after Stop."
                options.unmappedDltClock -> UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE
                options.live -> "This format can be saved when the capture stops."
                else -> "This format can only be saved whole."
            },
        )
    }
    val cursor = options.cursorEpochMs
    val hints = mutableListOf(
        when {
            cursor != null -> "Saves everything received after ${formatCaptureElapsed(cursor - options.manifest.startedEpochMs)}"
            options.manifest.saveCursorByte != null -> "Saves records after the last save"
            else -> "Nothing saved yet; saves everything"
        },
    )
    when (availability.selection) {
        StreamSelectionState.NEEDS_SOURCE_LINES -> hints += "Selection needs a profile that records source lines"
        StreamSelectionState.NOTHING_SELECTED -> hints += "Select rows in the log to save only those"
        StreamSelectionState.AVAILABLE -> Unit
    }
    if (availability.videoPossible && !availability.playhead) hints += "Playhead choices need the recording's video, after Stop"
    return hints
}

/** How long the recording is, in ms from its start: now while recording. */
internal fun streamDurationMs(options: StreamSnapshotOptions?): Long {
    options ?: return 0L
    return ((options.endEpochMs ?: System.currentTimeMillis()) - options.manifest.startedEpochMs).coerceAtLeast(0L)
}

@Composable
private fun StreamRangeFields(form: StreamSnapshotForm, availability: StreamSnapshotAvailability, playheadMs: Long) {
    val colors = tc()
    when (form.range) {
        SnapshotRangeChoice.LAST_MINUTES -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AppText("Minutes", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            InlineField(
                value = form.minutesText,
                onValue = { value -> form.minutesText = value.filter(Char::isDigit).take(MAX_FIELD_DIGITS) },
                modifier = Modifier.width(64.dp).testTag("stream-snapshot-minutes"),
            )
            if (form.minutes == 0) AppText("Enter a positive number", color = DANGER_RED, fontSize = 10.sp)
        }
        SnapshotRangeChoice.AROUND_PLAYHEAD, SnapshotRangeChoice.START_TO_PLAYHEAD, SnapshotRangeChoice.EXPLICIT ->
            StreamWindowFields(form, availability, playheadMs)
        else -> Unit
    }
}

@Composable
private fun StreamWindowFields(form: StreamSnapshotForm, availability: StreamSnapshotAvailability, playheadMs: Long) {
    val colors = tc()
    val duration = streamDurationMs(availability.options)
    val bounds = streamWindowBounds(form, duration, playheadMs)
    when (form.range) {
        SnapshotRangeChoice.AROUND_PLAYHEAD -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AppText("Before/after min", color = colors.td, fontSize = 10.sp)
            DigitsField(form.beforeMinutesText, { form.beforeMinutesText = it }, Modifier.width(44.dp))
            DigitsField(form.afterMinutesText, { form.afterMinutesText = it }, Modifier.width(44.dp))
        }
        SnapshotRangeChoice.START_TO_PLAYHEAD -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText("Offset minutes", color = colors.td, fontSize = 10.sp)
            DigitsField(form.offsetMinutesText, { form.offsetMinutesText = it }, Modifier.width(64.dp))
            AppText("end ${formatCaptureElapsed(bounds?.second ?: 0L)}", color = colors.td, fontSize = 10.sp)
        }
        else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ClockField("Start (mm:ss or hh:mm:ss)", form.startText, { form.startText = it }, Modifier.weight(1f).testTag("stream-snapshot-start"))
            ClockField("End (mm:ss or hh:mm:ss)", form.endText, { form.endText = it }, Modifier.weight(1f).testTag("stream-snapshot-end"))
        }
    }
    if (!streamWindowValid(form, duration, playheadMs)) {
        AppText("Enter a non-empty range inside the capture duration.", color = DANGER_RED, fontSize = 10.sp)
    }
}

@Composable
private fun DigitsField(value: String, onValue: (String) -> Unit, modifier: Modifier) =
    InlineField(value = value, onValue = { onValue(it.filter(Char::isDigit).take(MAX_FIELD_DIGITS)) }, modifier = modifier)

@Composable
private fun ClockField(label: String, value: String, onValue: (String) -> Unit, modifier: Modifier) {
    Column(modifier) {
        AppText(label, color = tc().td, fontSize = 10.sp)
        InlineField(
            value = value,
            onValue = { onValue(it.filter { char -> char.isDigit() || char == ':' }.take(CLOCK_FIELD_LENGTH)) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Where the save measures the playhead ranges from ([resolveStreamSnapshot]): the open video's position [playheadVideoMs] on a stopped
 * recording, as elapsed time since its start; else the recording's end.
 */
internal fun streamPlayheadElapsedMs(options: StreamSnapshotOptions?, playheadVideoMs: Long?): Long {
    val duration = streamDurationMs(options)
    val videoStart = options?.manifest?.videoStartEpochMs
    if (options == null || options.live || videoStart == null || playheadVideoMs == null) return duration
    return (videoStart + playheadVideoMs - options.manifest.startedEpochMs).coerceIn(0L, duration)
}

/** The window the form's playhead or explicit choice shows, measured from [playheadMs]; null for other choices. */
internal fun streamWindowBounds(form: StreamSnapshotForm, durationMs: Long, playheadMs: Long): Pair<Long, Long>? {
    val choice = form.choice()
    return captureSnapshotExplicitBounds(
        choice = form.range, durationMs = durationMs, playheadElapsedMs = playheadMs,
        beforeMs = choice.beforeMs, afterMs = choice.afterMs, offsetMs = choice.offsetMs,
        explicitStartMs = choice.explicitStartMs, explicitEndMs = choice.explicitEndMs,
    )
}

/** True for a choice that needs no window, or one whose window is non-empty and starts inside the recording. */
internal fun streamWindowValid(form: StreamSnapshotForm, durationMs: Long, playheadMs: Long): Boolean {
    val bounds = streamWindowBounds(form, durationMs, playheadMs) ?: return true
    return bounds.first >= 0L && bounds.second > bounds.first && bounds.first < durationMs
}

/**
 * The Format choice, worded as the Logcat popover's: ZIP with the original video, or Compact with a zstd log and AV1 video. A recording
 * without a video ([videoPossible] false) reads "ZIP" and a zstd log, with no sentence about video.
 */
@Composable
private fun StreamFormatSection(form: StreamSnapshotForm, videoPossible: Boolean, onReturnFocus: () -> Unit) {
    val colors = tc()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        AppText("Format", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        RadioRow(
            selected = form.format == CaptureExportFormat.ZIP,
            onSelect = {
                form.format = CaptureExportFormat.ZIP
                onReturnFocus()
            },
            modifier = Modifier.tagged("stream-snapshot-format-zip"),
        ) {
            AppText(if (videoPossible) "ZIP · original video" else "ZIP", color = colors.ts, fontSize = 11.sp)
        }
        RadioRow(
            selected = form.format == CaptureExportFormat.COMPACT,
            onSelect = {
                form.format = CaptureExportFormat.COMPACT
                onReturnFocus()
            },
            modifier = Modifier.tagged("stream-snapshot-format-compact"),
        ) {
            AppText(
                if (videoPossible) "Indagium Compact (.ind) · zstd log + AV1" else "Indagium Compact (.ind) · zstd log",
                color = colors.ts,
                fontSize = 11.sp,
            )
        }
        if (form.format == CaptureExportFormat.COMPACT) {
            AppText(
                if (videoPossible) {
                    "Smaller log (zstd) and AV1 video when it is smaller; otherwise the original video is kept. " +
                        "Existing AV1 is copied. AV1 playback uses software decoding. " +
                        "Opens in Indagium; use ZIP for other tools."
                } else {
                    "Smaller log (zstd). Opens in Indagium; use ZIP for other tools."
                },
                color = colors.td,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun StreamVideoSection(form: StreamSnapshotForm, availability: StreamSnapshotAvailability, onReturnFocus: () -> Unit) {
    val colors = tc()
    val options = availability.options
    val videoAvailable = options?.videoAvailable == true
    // No video and none coming: no row and no note, as for a Logcat session recorded without video.
    if (options == null || !options.videoPossible) return
    CheckRow(
        form.includeVideo && videoAvailable,
        {
            if (videoAvailable) form.includeVideo = !form.includeVideo
            onReturnFocus()
        },
        modifier = Modifier.tagged("stream-snapshot-include-video", videoAvailable),
        enabled = videoAvailable,
    ) {
        AppText("Include video", color = if (videoAvailable) colors.ts else colors.td, fontSize = 11.sp)
    }
    if (!videoAvailable) {
        AppText("This recording has no video. The archive will contain the log only.", color = colors.td, fontSize = 10.sp)
    }
    if (streamVideoWaitsForStop(options)) {
        AppText("Video is included after Stop", color = colors.td, fontSize = 10.sp)
    }
}

@Composable
private fun StreamDestinationSection(state: AppState, tab: LogTab, onReturnFocus: () -> Unit) {
    val colors = tc()
    val folder = state.effectiveCaptureZipDir(fallback = File(tab.sourcePath.orEmpty()).absoluteFile.parentFile ?: File("."))
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        AppText("Destination", color = colors.td, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        AppText(folder.absolutePath, color = colors.ts, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
        AppButton(
            "Choose folder…",
            {
                state.pickSaveFolder(SaveFolderKind.ZIP)
                onReturnFocus()
            },
            ButtonVariant.Secondary,
            enabled = !state.captureExportBusy,
        )
    }
}

@Composable
private fun StreamSnapshotActions(
    state: AppState,
    tab: LogTab,
    form: StreamSnapshotForm,
    availability: StreamSnapshotAvailability,
    playheadMs: Long,
    onDismiss: () -> Unit,
    onReturnFocus: () -> Unit,
) {
    val duration = streamDurationMs(availability.options)
    // A recording that can only be saved whole cannot be saved while it is still being written.
    val savableNow = availability.options != null && !(availability.options.live && !availability.partial)
    // Nor can any recording between the end of its tailing and that of its files.
    val stopping = state.isStreamCaptureActive(tab.id) && !streamCaptureIsLive(state, tab)
    val canSave = savableNow && !stopping && availability.enabled(form.range) && !state.captureExportBusy &&
        (form.range != SnapshotRangeChoice.LAST_MINUTES || form.minutes > 0) && streamWindowValid(form, duration, playheadMs)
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
            DialogActionButton("Cancel", active = false) { onDismiss() }
            Box(Modifier.tagged("stream-snapshot-save", canSave)) {
                DialogActionButton(if (form.format == CaptureExportFormat.COMPACT) "Save Compact" else "Save ZIP", active = true, enabled = canSave) {
                    state.saveStreamCaptureSnapshot(tab.id, form.choice(), openAfter = false)
                    onReturnFocus()
                }
            }
            Box(Modifier.tagged("stream-snapshot-save-open", canSave)) {
                DialogActionButton("Save + open", active = false, enabled = canSave) {
                    state.saveStreamCaptureSnapshot(tab.id, form.choice(), openAfter = true)
                    onDismiss()
                }
            }
        }
    }
}
