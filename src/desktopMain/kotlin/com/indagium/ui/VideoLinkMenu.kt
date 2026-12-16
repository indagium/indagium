package com.indagium.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import com.indagium.model.CapabilityAvailability
import com.indagium.model.LogCapabilityStatus
import com.indagium.model.LogTab
import com.indagium.video.formatVideoTimeShort

/**
 * The Video entry of a log row's right-click menu, for a [tab] with a video attached. "Link to <time>" sets the tab's one anchor to
 * the current playhead position, whether or not there was one before: it is offered for every row that has a time, because before
 * the first link (or after one is cleared) no row maps to the video yet. Anyone wanting 0:00 seeks the video there first. Only
 * "Show" needs the row to map into the video already; until then it stays visible but disabled.
 */
internal fun videoLinkMenuEntry(state: AppState, tab: LogTab, logId: Int, linking: LogCapabilityStatus?): CtxMenuEntry {
    if (linking?.availability == CapabilityAvailability.UNAVAILABLE) {
        return CtxMenuEntry.Action(Icons.Outlined.PlayArrow, "Video linking unavailable: ${linking.reason}", enabled = false) {}
    }
    if (!state.canLinkVideoToRow(tab, logId)) {
        return CtxMenuEntry.Action(Icons.Outlined.PlayArrow, "No comparable timestamp is available for this row.", enabled = false) {}
    }
    val controller = state.videoController(tab.id)
    val mappedMs = state.logIdToVideoMs(tab, logId)?.takeIf { state.isVideoPositionValid(tab, it) }
    return CtxMenuEntry.VideoActions(
        linkLabel = "Link to ${formatVideoTimeShort(controller?.positionMs ?: 0L)}",
        onLink = {
            controller?.let { state.setVideoAnchor(tab.id, it.positionMs, logId) }
            state.ctx = null
        },
        showEnabled = mappedMs != null,
        onShow = {
            mappedMs?.let { controller?.seek(it) }
            state.ctx = null
        },
    )
}
