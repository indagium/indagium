package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal const val SESSION_READ_ONLY_BANNER_TAG = "session-read-only-banner"

/**
 * Shown while this window lost the app-data lease (singleinstance/DataDirLease.kt) to another Indagium
 * process: the autosave is not written from here. Plain text is the whole contract, so it is one constant.
 */
internal const val SESSION_READ_ONLY_BANNER_TEXT =
    "Another Indagium window is already open. This window opened read-only: tabs, settings and filters " +
        "you change here won't be saved. Close this window and use the other one."

/**
 * Slim, non-blocking banner, drawn like [HeapPressureBanner] (same strip, warning colour, one ellipsised line)
 * directly above it. Deliberately has no "x": nothing the user can click makes this window writable, so there
 * is nothing to dismiss; the window must be closed.
 */
@Composable
internal fun SessionReadOnlyBanner(state: AppState) {
    if (state.sessionWritable) return
    val accent = tc().warn
    Row(
        Modifier
            .fillMaxWidth()
            .background(accent.copy(alpha = .12f))
            .padding(horizontal = 10.dp, vertical = 2.dp)
            .testTag(SESSION_READ_ONLY_BANNER_TAG),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppText(
            SESSION_READ_ONLY_BANNER_TEXT,
            color = accent,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
