package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties

// The building blocks of the root window's small dialogs.

/** A dialog that is one [width]-wide card. */
@Composable
internal fun AppCardDialog(
    width: Dp,
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        val tc = tc()
        Column(
            Modifier.width(width).background(tc.p, RoundedCornerShape(8.dp))
                .border(1.dp, tc.br, RoundedCornerShape(8.dp)).padding(20.dp),
            content = content,
        )
    }
}

@Composable
internal fun AppDialogTitle(title: String) {
    AppText(title, color = tc().tx, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
}

/** Title and body text of a card dialog. */
@Composable
internal fun AppDialogHeading(title: String, message: String, maxLines: Int, messageColor: Color = tc().td) {
    AppDialogTitle(title)
    Spacer(Modifier.height(6.dp))
    AppText(message, color = messageColor, fontSize = 11.sp, maxLines = maxLines)
}

/** A full-width row of dialog buttons. */
@Composable
internal fun AppDialogButtons(alignment: Alignment.Horizontal = Alignment.CenterHorizontally, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, alignment),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** A dialog that only informs: its one button does what dismissing it does. [details] sits under the message. */
@Composable
internal fun AppMessageDialog(
    width: Dp,
    title: String,
    message: String,
    messageMaxLines: Int,
    onDismiss: () -> Unit,
    buttonLabel: String = "OK",
    details: @Composable ColumnScope.() -> Unit = {},
) {
    AppCardDialog(width, onDismiss) {
        AppDialogHeading(title, message, messageMaxLines)
        details()
        Spacer(Modifier.height(14.dp))
        AppDialogButtons { DialogActionButton(buttonLabel, active = true, onClick = onDismiss) }
    }
}

/** A dialog that asks before a destructive step: the red [confirmLabel] button, then Cancel. */
@Composable
internal fun AppConfirmDialog(
    width: Dp,
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    messageMaxLines: Int = 3,
    // Must-read text: secondary, never the dim colour.
    mustRead: Boolean = false,
    buttonAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
) {
    AppCardDialog(width, onCancel, properties) {
        AppDialogHeading(title, message, messageMaxLines, if (mustRead) tc().ts else tc().td)
        Spacer(Modifier.height(14.dp))
        AppDialogButtons(buttonAlignment) {
            DialogActionButton(confirmLabel, active = true, danger = true, onClick = onConfirm)
            DialogActionButton("Cancel", active = false, onClick = onCancel)
        }
    }
}
