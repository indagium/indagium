package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties

private const val DROPDOWN_REOPEN_GUARD_MS = 200L
private val DROPDOWN_MENU_SHAPE = RoundedCornerShape(8.dp)
private val DROPDOWN_ROW_SHAPE = RoundedCornerShape(5.dp)

/**
 * Open state of one popup dropdown. The popup's outside-click dismiss also fires for a click back on the field, so the field's
 * own toggle is ignored for a moment after a [dismiss]; otherwise the two would cancel out and the popup would stay open.
 */
@Stable
internal class DropdownState(private val nowMs: () -> Long = System::currentTimeMillis) {
    var open by mutableStateOf(false)
        private set
    private var ignoreToggleUntilMs = 0L

    /** Opens or closes the popup; false when the click was ignored. */
    fun toggle(): Boolean {
        if (nowMs() < ignoreToggleUntilMs) return false
        open = !open
        return true
    }

    /** Closes after a pick: the field answers its next click at once. */
    fun close() {
        open = false
    }

    /** Closes from the popup's dismiss request. */
    fun dismiss() {
        open = false
        ignoreToggleUntilMs = nowMs() + DROPDOWN_REOPEN_GUARD_MS
    }
}

/** The filled closed field of a dropdown: [label] on the left and a ▼/▲ at the right. [modifier] comes after the field's own look. */
@Composable
internal fun FilledDropdownField(
    open: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    height: Dp = 28.dp,
    hoverEnabled: Boolean = true,
    label: @Composable RowScope.() -> Unit,
) {
    val tc = tc()
    HoverBox(
        modifier = Modifier.fillMaxWidth().height(height)
            .clip(CORNER_SM)
            .background(tc.p2, CORNER_SM)
            .border(1.dp, tc.br, CORNER_SM)
            .then(modifier),
        hoverEnabled = hoverEnabled,
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            label()
            AppText(if (open) "▲" else "▼", color = tc.td, fontSize = 9.sp)
        }
    }
}

/**
 * The themed option column below a dropdown field, [elevated] with a shadow. Not focusable, so keyboard focus stays where it is.
 */
@Composable
internal fun DropdownMenuPopup(
    width: Dp,
    offset: IntOffset,
    onDismissRequest: () -> Unit,
    elevated: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tc = tc()
    Popup(
        alignment = Alignment.TopStart,
        offset = offset,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = false),
    ) {
        // A Popup's content still registers with the ambient SelectionContainer (Popup isn't a selection boundary), but its
        // LayoutCoordinates live in a separate root: a text-selection drag anywhere in the panel then throws Compose Desktop's
        // "layouts are not part of the same hierarchy". DisableSelection opts this subtree out of that registrar.
        DisableSelection {
            Column(
                Modifier.width(width)
                    .then(if (elevated) Modifier.shadow(8.dp, DROPDOWN_MENU_SHAPE) else Modifier)
                    .background(tc.p, DROPDOWN_MENU_SHAPE)
                    .border(1.dp, tc.br, DROPDOWN_MENU_SHAPE)
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                content = content,
            )
        }
    }
}

/** One row of a [DropdownMenuPopup], washed with the accent when it is the chosen one. */
@Composable
internal fun DropdownOptionRow(active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    HoverBox(
        modifier = Modifier.fillMaxWidth().clip(DROPDOWN_ROW_SHAPE).then(modifier),
        baseBg = if (active) tc().abg else Color.Transparent,
        onClick = onClick,
        content = content,
    )
}
