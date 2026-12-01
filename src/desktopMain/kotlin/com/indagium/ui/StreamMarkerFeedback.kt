package com.indagium.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.model.LogTab

/**
 * What a "Mark issue" press shows under a DLT or script capture's strip row, like the Logcat marker card: while the press can still
 * be undone, "Marker added" with Undo, and the status line (for instance when the capture ended before the trailing window did).
 */
@Composable
internal fun StreamMarkerFeedback(state: AppState, tab: LogTab, onReturnFocus: () -> Unit) {
    val colors = tc()
    if (state.markerUndoByTab[tab.id] != null) {
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppText("Marker added", color = colors.td, fontSize = 11.sp, modifier = Modifier.weight(1f))
            AppButton("Undo", {
                state.undoMarkIssue(tab.id)
                onReturnFocus()
            }, ButtonVariant.Secondary, modifier = Modifier.testTag("capture-stream-marker-undo"))
        }
    }
    state.captureScreenshotStatus?.let { AppText(it, color = colors.ts, fontSize = 10.sp, modifier = Modifier.padding(top = 2.dp)) }
}
