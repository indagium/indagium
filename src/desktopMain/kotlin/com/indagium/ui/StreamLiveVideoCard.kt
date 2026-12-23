package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.LivePreviewFrame
import com.indagium.capture.LiveRecordingPreview
import com.indagium.capture.LiveRecordingPreviewState
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.model.DANGER_RED
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ImageInfo
import java.io.File

/** Why a running capture's video script has no picture to show. */
internal enum class LiveVideoProblemKind {
    /** The script ended before Stop. */
    EXITED,

    /** The script is running but has written nothing yet. */
    NO_OUTPUT,
}

/**
 * A recording a stream capture's video script is writing right now. [finishing] is set once Stop has begun finalizing it. [problem]
 * is what the capture noticed while it ran (the script exited, or wrote nothing for a while) and [problemKind] which of the two it
 * is; both are runtime state only and never persisted.
 */
internal data class LiveStreamVideo(
    val file: File,
    val container: CaptureVideoContainer,
    val finishing: Boolean = false,
    val problem: String? = null,
    val problemKind: LiveVideoProblemKind? = null,
    /**
     * Whether the video is surely still written now ([ScriptVideoCapture.writingNow]): its picture is the screen. The health poll sees
     * an exit only at its next look.
     */
    val writing: () -> Boolean = { true },
    /** Whether the file may still be written ([ScriptVideoCapture.stillWriting]): what is not known to have stopped may not have. */
    val mayStillWrite: () -> Boolean = writing,
    /**
     * With [problemKind] EXITED: a writer the script left may still write again (Windows, while its job runs), so the picture keeps
     * following the file and the problem clears when it grows again. False once nothing can write any more.
     */
    val writersMayResume: Boolean = false,
)

/** Whether the video is still recorded live (its picture is the screen now): not finishing, not seen to exit, and still written now. */
internal val LiveStreamVideo.stillRecording: Boolean
    get() = !finishing && problemKind != LiveVideoProblemKind.EXITED && writing()

/**
 * Whether the video file may still change: it is still written, or Stop is finishing it (an MP4 gets its index only then). A cut of it is
 * a live one until it is final.
 */
internal val LiveStreamVideo.fileMayStillChange: Boolean
    get() = finishing || mayStillWrite()

/** Whether no more video is coming: Stop is finishing it, its script ended and nothing can write it again, or nothing may write it. */
internal val LiveStreamVideo.endedForGood: Boolean
    get() = finishing || (problemKind == LiveVideoProblemKind.EXITED && !writersMayResume) || !mayStillWrite()

internal const val STREAM_LIVE_AUDIO_TOOLTIP = "Play the video script's audio on this computer (about 1 s behind)"

internal const val STREAM_LIVE_VIDEO_MP4_HINT = "Live preview needs an MKV recording. Set Video format to MKV in the video configuration."

/** The status word beside the card's title; [state] is null when there is no decoder (an MP4 recording). */
internal fun streamLiveVideoStatus(
    state: LiveRecordingPreviewState?,
    finishing: Boolean,
    problemKind: LiveVideoProblemKind? = null,
): String = when {
    // The script's exit is the news; a picture that then cannot be decoded is part of it.
    problemKind == LiveVideoProblemKind.EXITED && !finishing -> "Video script stopped"
    state is LiveRecordingPreviewState.Failed -> "Preview unavailable"
    finishing -> "Finalizing video…"
    state == LiveRecordingPreviewState.Ended -> "Preview ended"
    problemKind == LiveVideoProblemKind.NO_OUTPUT -> "No video yet"
    state == null -> "Recording"
    state == LiveRecordingPreviewState.Waiting -> "Waiting for video…"
    state == LiveRecordingPreviewState.CatchingUp -> "Catching up…"
    state == LiveRecordingPreviewState.Live -> "Live"
    else -> "Recording"
}

/**
 * The Video tile of a DLT or script capture while its video script is still recording and/or its control script is live: a picture about
 * a second behind the file, decoded by a [LiveRecordingPreview] this card holds a share of (a hidden tile with no other reader decodes
 * nothing), with the control bar under
 * it when the capture has a control script. Bounded to the tile like the Logcat capture card, with no scrolling of its own. The tile
 * switches to the normal player when Stop attaches the finished file. [live] is null for a control script without a video script.
 *
 * When the recording carries sound, the header has the speaker toggle of the device mirror's bar: [liveAudioEnabled] is the app-wide
 * "play live audio" setting and [onToggleLiveAudio] flips it. The sound plays only while this card is composed, the setting is on
 * and the capture is not finishing; leaving the composition switches it off, whoever else (the AI) still holds the picture.
 */
@Composable
internal fun StreamLiveVideoCard(
    live: LiveStreamVideo?,
    control: StreamControlState? = null,
    actions: StreamControlActions = StreamControlActions(),
    reclaimFocus: () -> Unit = {},
    liveAudioEnabled: Boolean = false,
    onToggleLiveAudio: () -> Unit = {},
    acquirePreview: (File) -> LivePreviewLease = ::standaloneLivePreviewLease,
) {
    val colors = tc()
    val mkv = live?.container == CaptureVideoContainer.MKV
    val lease = remember(live?.file, mkv) { if (live != null && mkv) acquirePreview(live.file) else null }
    // Releasing the share, not closing the decoder: the AI may be reading the same picture, and the last release stops it.
    DisposableEffect(lease) { onDispose { lease?.release() } }
    val preview = lease?.preview
    val finishing = live?.finishing == true
    val problemKind = live?.problemKind?.takeIf { live.problem != null }
    LaunchedEffect(preview, finishing) { if (finishing) preview?.finish() }
    // The video script has exited before Stop: nothing more is coming, so its sound stops (the status says it stopped, not Live).
    val ended = finishing || problemKind == LiveVideoProblemKind.EXITED
    // The sound belongs to this card alone: a hold the AI keeps on the picture never makes any.
    LaunchedEffect(preview, liveAudioEnabled, ended) { preview?.setAudioEnabled(liveAudioEnabled && !ended) }
    DisposableEffect(preview) { onDispose { preview?.setAudioEnabled(false) } }
    val hasAudio = preview?.hasAudio?.collectAsState()?.value == true
    val previewState = preview?.state?.collectAsState()?.value
    val status = streamLiveVideoStatus(previewState, finishing, problemKind)
    Column(Modifier.fillMaxSize().background(colors.p).clipToBounds().testTag("stream-live-video-card")) {
        DeviceHeaderRow(if (live != null) "VIDEO" else "CONTROL") {
            if (mkv) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (hasAudio) StreamLiveAudioToggle(liveAudioEnabled, onToggleLiveAudio)
                    Box(Modifier.size(8.dp).background(statusColor(previewState, finishing, problemKind, colors.td), RoundedCornerShape(50)))
                    AppText(status, color = colors.ts, fontSize = 10.sp, modifier = Modifier.testTag("stream-live-video-status"))
                }
            }
        }
        if (previewState is LiveRecordingPreviewState.Failed && problemKind != LiveVideoProblemKind.EXITED) {
            AppText(
                previewState.message,
                color = DANGER_RED,
                fontSize = 9.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
            when {
                live == null -> if (control?.capabilities?.canTouch == true) {
                    AppText(
                        STREAM_CONTROL_NO_PICTURE_HINT,
                        color = colors.td,
                        fontSize = 10.sp,
                        maxLines = 3,
                        modifier = Modifier.padding(12.dp).testTag("stream-control-hint"),
                    )
                }
                preview == null -> AppText(
                    STREAM_LIVE_VIDEO_MP4_HINT,
                    color = colors.td,
                    fontSize = 10.sp,
                    maxLines = 3,
                    modifier = Modifier.padding(12.dp).testTag("stream-live-video-hint"),
                )
                // A stopped decoder retains its last frame, even if the script is still recording.
                else -> LivePreviewPicture(
                    preview, control?.capabilities?.takeIf { !ended && previewState == LiveRecordingPreviewState.Live },
                    actions, live.problem, problemKind,
                )
            }
        }
        if (control != null) StreamControlBar(control, actions, reclaimFocus)
    }
}

/** The mirror bar's speaker button, on a patch of the bar's own dark colour because its tint is made for that. */
@Composable
private fun StreamLiveAudioToggle(enabled: Boolean, onToggle: () -> Unit) {
    Box(Modifier.background(MIRROR_CONTROL_BAR_BG, CORNER_MD).testTag("stream-live-audio-toggle")) {
        MirrorControlBarButton(
            icon = if (enabled) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff,
            tooltip = STREAM_LIVE_AUDIO_TOOLTIP,
            enabled = true,
            active = enabled,
            onClick = onToggle,
        )
    }
}

private fun statusColor(state: LiveRecordingPreviewState?, finishing: Boolean, problemKind: LiveVideoProblemKind?, idle: Color): Color = when {
    problemKind == LiveVideoProblemKind.EXITED && !finishing -> DANGER_RED
    state is LiveRecordingPreviewState.Failed -> DANGER_RED
    finishing -> MIRROR_STATUS_PENDING
    problemKind == LiveVideoProblemKind.EXITED -> DANGER_RED
    problemKind == LiveVideoProblemKind.NO_OUTPUT -> MIRROR_STATUS_PENDING
    state == LiveRecordingPreviewState.Live -> MIRROR_STATUS_LIVE
    state == LiveRecordingPreviewState.Waiting || state == LiveRecordingPreviewState.CatchingUp -> MIRROR_STATUS_PENDING
    else -> idle
}

/**
 * Its own composable so a new frame recomposes only the picture, not the header. While no frame has been shown, a [problem] takes
 * the place of the empty picture; once there is one, it sits above the last frame in a small translucent strip.
 */
@Composable
private fun LivePreviewPicture(
    preview: LiveRecordingPreview,
    capabilities: ScriptControlCapabilities?,
    actions: StreamControlActions,
    problem: String?,
    problemKind: LiveVideoProblemKind?,
) {
    val frame by preview.frame.collectAsState()
    // Once per new frame: its BGRA bytes go straight into a Skia bitmap, the only copy the UI makes.
    val bitmap = remember(frame) { frame?.toComposeBitmap() }
    val problemColor = if (problemKind == LiveVideoProblemKind.NO_OUTPUT) MIRROR_STATUS_PENDING else DANGER_RED
    if (bitmap != null) {
        Box(Modifier.fillMaxSize()) {
            StreamControlPicture(bitmap, capabilities, actions)
            if (problem != null) {
                AppText(
                    problem,
                    color = problemColor,
                    fontSize = 10.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.6f))
                        .padding(horizontal = 12.dp, vertical = 4.dp).testTag("stream-live-video-problem-strip"),
                )
            }
        }
    } else if (problem != null) {
        AppText(
            problem,
            color = problemColor,
            fontSize = 11.sp,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.padding(12.dp).testTag("stream-live-video-problem"),
        )
    }
}

/**
 * The frame as a Compose bitmap: [LivePreviewFrame.bgra] is already Skia's N32 layout (BGRA on a little-endian desktop), so Skia takes
 * the bytes as they are, with no per-pixel work. OPAQUE: live video has no transparency.
 */
internal fun LivePreviewFrame.toComposeBitmap(): ImageBitmap {
    val bitmap = Bitmap()
    check(bitmap.installPixels(ImageInfo.makeN32(width, height, ColorAlphaType.OPAQUE), bgra, width * Int.SIZE_BYTES)) {
        "could not install live preview pixels into a Skia bitmap"
    }
    return bitmap.asComposeImageBitmap()
}
