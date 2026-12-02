package com.indagium.ui

import androidx.compose.foundation.Image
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.LiveRecordingPreview
import com.indagium.capture.LiveRecordingPreviewState
import java.io.File

/** A recording a stream capture's video script is writing right now. [finishing] is set once Stop has begun finalizing it. */
internal data class LiveStreamVideo(val file: File, val container: CaptureVideoContainer, val finishing: Boolean = false)

internal const val STREAM_LIVE_VIDEO_MP4_HINT = "Live preview needs an MKV recording. Set Video format to MKV in the video configuration."

/** The status word beside the card's title; [state] is null when there is no decoder (an MP4 recording). */
internal fun streamLiveVideoStatus(state: LiveRecordingPreviewState?, finishing: Boolean): String = when {
    state is LiveRecordingPreviewState.Failed -> "Preview unavailable"
    finishing -> "Finalizing video…"
    state == null -> "Recording"
    state == LiveRecordingPreviewState.Waiting -> "Waiting for video…"
    state == LiveRecordingPreviewState.CatchingUp -> "Catching up…"
    state == LiveRecordingPreviewState.Live -> "Live"
    else -> "Recording"
}

/**
 * The Video tile of a DLT or script capture while its video script is still recording: a picture about a second behind the file,
 * decoded by a [LiveRecordingPreview] this card owns (a hidden tile decodes nothing). Bounded to the tile like the Logcat capture
 * card, with no scrolling of its own. The tile switches to the normal player when Stop attaches the finished file.
 */
@Composable
internal fun StreamLiveVideoCard(
    live: LiveStreamVideo,
    previewFactory: (File) -> LiveRecordingPreview = { LiveRecordingPreview(it, "stream-live-video") },
) {
    val colors = tc()
    val mkv = live.container == CaptureVideoContainer.MKV
    val preview = remember(live.file, mkv) { if (mkv) previewFactory(live.file) else null }
    DisposableEffect(preview) { onDispose { preview?.close() } }
    LaunchedEffect(preview, live.finishing) { if (live.finishing) preview?.finish() }
    val previewState = preview?.state?.collectAsState()?.value
    val status = streamLiveVideoStatus(previewState, live.finishing)
    Column(Modifier.fillMaxSize().background(colors.p).clipToBounds().testTag("stream-live-video-card")) {
        DeviceHeaderRow("VIDEO") {
            if (mkv) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).background(statusColor(previewState, live.finishing, colors.td), RoundedCornerShape(50)))
                    AppText(status, color = colors.ts, fontSize = 10.sp, modifier = Modifier.testTag("stream-live-video-status"))
                }
            }
        }
        if (previewState is LiveRecordingPreviewState.Failed) {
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
            if (preview == null) {
                AppText(
                    STREAM_LIVE_VIDEO_MP4_HINT,
                    color = colors.td,
                    fontSize = 10.sp,
                    maxLines = 3,
                    modifier = Modifier.padding(12.dp).testTag("stream-live-video-hint"),
                )
            } else {
                LivePreviewPicture(preview)
            }
        }
    }
}

private fun statusColor(state: LiveRecordingPreviewState?, finishing: Boolean, idle: Color): Color = when {
    state is LiveRecordingPreviewState.Failed -> DANGER_RED
    finishing -> MIRROR_STATUS_PENDING
    state == LiveRecordingPreviewState.Live -> MIRROR_STATUS_LIVE
    state == LiveRecordingPreviewState.Waiting || state == LiveRecordingPreviewState.CatchingUp -> MIRROR_STATUS_PENDING
    else -> idle
}

/** Its own composable so a new frame recomposes only the picture, not the header. */
@Composable
private fun LivePreviewPicture(preview: LiveRecordingPreview) {
    val frame by preview.frame.collectAsState()
    // Same as the device mirror: convert once per new frame, straight into a Skia bitmap.
    val bitmap = remember(frame) { frame?.toComposeBitmap() }
    if (bitmap != null) {
        Image(bitmap, "Live video", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    }
}
