package com.indagium.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.VolumeDown
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.indagium.capture.ScriptControlAction
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.capture.isValidControlText
import com.indagium.model.DANGER_RED
import kotlin.math.hypot

// Controlling a DLT or script capture's target from the Video tile: taps and swipes on the live picture, one button per declared hard key,
// and a text field. Everything is sent through the capture's control script (see StreamControls); nothing here waits for it.

internal const val STREAM_CONTROL_NO_PICTURE_HINT = "No live picture: add a video script to tap on the screen."

/** What the tile does when the user acts; the real ones go to [AppState], tests pass recorders. Each returns false when nothing was sent. */
internal class StreamControlActions(
    val tap: (x: Int, y: Int) -> Boolean = { _, _ -> false },
    val swipe: (x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) -> Boolean = { _, _, _, _, _ -> false },
    val key: (String) -> Boolean = { false },
    val text: (String) -> Boolean = { false },
)

internal fun AppState.streamControlActions(tabId: String) = StreamControlActions(
    tap = { x, y -> streamControlTap(tabId, x, y) },
    swipe = { x1, y1, x2, y2, ms -> streamControlSwipe(tabId, x1, y1, x2, y2, ms) },
    key = { streamControlKey(tabId, it) },
    text = { streamControlText(tabId, it) },
)

private const val TAP_DOT_FADE_MS = 700
private val TAP_DOT_RADIUS = 14.dp
private val SWIPE_LINE_WIDTH = 3.dp
private val SWIPE_START_DOT_RADIUS = 4.dp
private val CONTROL_MARK_BLUE = Color(0xFF58A6FF)

/**
 * What the picture draws for a gesture: a ring at [start] (a tap, or a press held still), or, once the pointer moved past the tap slop,
 * a line from [start] to [end] with a small dot at the press point and the ring at the current point.
 */
private data class ControlMark(val start: Offset, val end: Offset? = null)

/**
 * The live picture with pointer input: a press and release under 10 px and 500 ms is a tap, anything else a swipe from the press point to
 * the release point. The positions are mapped through the picture's letterbox to the control script's screen
 * ([mapViewportToControl]); a press outside the drawn picture is ignored, a release outside it is pinned to the nearest edge.
 *
 * A press that starts on the drawn picture belongs to the picture until the pointer is released: every change of it is consumed, so a
 * parent (the tiling surface, a scrolling column) does not drag, scroll or resize because of it, and it keeps being followed outside the
 * picture. Only a pointer that vanishes without a release drops the gesture. While it is held the picture shows what will be sent: a
 * line from the press point once it moved past the tap slop, or a ring at a long press; a sent gesture fades out, an unsent one is
 * cleared at once.
 */
@Composable
internal fun StreamControlPicture(
    bitmap: ImageBitmap,
    capabilities: ScriptControlCapabilities?,
    actions: StreamControlActions,
    modifier: Modifier = Modifier,
) {
    val screenWidth = capabilities?.screenWidth
    val screenHeight = capabilities?.screenHeight
    val touch = capabilities != null && capabilities.canTouch && screenWidth != null && screenHeight != null
    val canTap = capabilities?.supports(ScriptControlAction.TAP) == true
    val canSwipe = capabilities?.supports(ScriptControlAction.SWIPE) == true
    // The caller may build a new actions object on every recomposition; a key on it would drop a gesture that is in progress.
    val currentActions by rememberUpdatedState(actions)
    var mark by remember { mutableStateOf<ControlMark?>(null) }
    var holding by remember { mutableStateOf(false) }
    var fadeSerial by remember { mutableIntStateOf(0) }
    val fade = remember { Animatable(0f) }
    LaunchedEffect(fadeSerial) {
        if (fadeSerial > 0) {
            fade.snapTo(1f)
            fade.animateTo(0f, tween(TAP_DOT_FADE_MS))
        }
    }
    val input = if (touch && screenWidth != null && screenHeight != null) {
        Modifier.pointerInput(bitmap.width, bitmap.height, screenWidth, screenHeight, canTap, canSwipe) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val width = size.width.toFloat()
                val height = size.height.toFloat()

                fun map(position: Offset, clamp: Boolean) = mapViewportToControl(
                    width, height, bitmap.width, bitmap.height, screenWidth, screenHeight, position.x, position.y, clamp,
                )
                // A press on the letterbox is not ours: leave it to whoever is behind it.
                val start = map(down.position, clamp = false) ?: return@awaitEachGesture
                val release = try {
                    followPress(down) { held ->
                        mark = ControlMark(down.position, held.at.takeIf { held.lineShown })
                        holding = true
                    }
                } finally {
                    holding = false
                }
                val end = release?.let { map(it.position, clamp = true) }
                val sent = release != null && end != null && when (
                    val gesture = classifyControlGesture(
                        down.position.x, down.position.y, release.position.x, release.position.y, release.uptimeMillis - down.uptimeMillis,
                    )
                ) {
                    ControlGesture.Tap -> canTap && currentActions.tap(start.x, start.y)
                    is ControlGesture.Swipe -> canSwipe && currentActions.swipe(start.x, start.y, end.x, end.y, gesture.durationMs)
                }
                if (sent && release != null) {
                    mark = ControlMark(down.position, release.position.takeIf { release.lineShown })
                    fadeSerial++
                } else {
                    mark = null
                }
            }
        }
    } else {
        Modifier
    }
    Box(modifier.fillMaxSize().then(input).testTag("stream-control-picture")) {
        Image(bitmap, "Live video", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        Box(
            Modifier.fillMaxSize().drawBehind {
                val shown = mark ?: return@drawBehind
                val alpha = if (holding) 1f else fade.value
                if (alpha > 0f) drawControlMark(shown, alpha)
            },
        )
        // Stable handles for tests: present exactly while the line or the held ring is shown for a press that is still down.
        val held = mark
        if (holding && held != null) Box(Modifier.testTag(if (held.end != null) "stream-control-swipe-line" else "stream-control-hold-ring"))
    }
}

/** Where a followed press has got to: [at] is the pointer now, [lineShown] whether it ever moved past the tap slop. */
private class HeldPress(val at: Offset, val lineShown: Boolean)

/** Where a press was released, and whether it ever moved past the tap slop. */
private class PressRelease(val position: Offset, val uptimeMillis: Long, val lineShown: Boolean)

/**
 * Follows the pointer of [down] until it is released and returns where, or null when it vanished from the events without a release (a
 * real cancellation). Every change of it is consumed, so no parent drags, scrolls or resizes because of it, and it is followed
 * wherever it goes, in or out of the picture. [onHeld] is told when the press has been still for as long as a tap may last (a long
 * press), and on every move once it has gone past the tap slop.
 */
private suspend fun AwaitPointerEventScope.followPress(down: PointerInputChange, onHeld: (HeldPress) -> Unit): PressRelease? {
    down.consume()
    var position = down.position
    var uptime = down.uptimeMillis
    var lineShown = false
    var holdShown = false
    while (true) {
        val event = if (lineShown || holdShown) {
            awaitPointerEvent()
        } else {
            withTimeoutOrNull((down.uptimeMillis + CONTROL_TAP_MAX_MS - uptime).coerceAtLeast(1L)) { awaitPointerEvent() }
        }
        if (event == null) {
            holdShown = true
            onHeld(HeldPress(position, lineShown = false))
            continue
        }
        val change = event.changes.firstOrNull { it.id == down.id } ?: return null
        change.consume()
        position = change.position
        uptime = change.uptimeMillis
        if (!lineShown && hypot(position.x - down.position.x, position.y - down.position.y) >= CONTROL_TAP_MAX_MOVE_PX) lineShown = true
        if (!change.pressed) return PressRelease(position, uptime, lineShown)
        if (lineShown) onHeld(HeldPress(position, lineShown = true))
    }
}

private fun DrawScope.drawControlMark(mark: ControlMark, alpha: Float) {
    val end = mark.end
    val ringAt = end ?: mark.start
    if (end != null) {
        drawLine(CONTROL_MARK_BLUE.copy(alpha = alpha), mark.start, end, strokeWidth = SWIPE_LINE_WIDTH.toPx(), cap = StrokeCap.Round)
        drawCircle(CONTROL_MARK_BLUE.copy(alpha = alpha), SWIPE_START_DOT_RADIUS.toPx(), mark.start)
    }
    drawCircle(Color.White.copy(alpha = alpha * 0.55f), TAP_DOT_RADIUS.toPx(), ringAt)
    drawCircle(CONTROL_MARK_BLUE.copy(alpha = alpha), TAP_DOT_RADIUS.toPx(), ringAt, style = Stroke(2.dp.toPx()))
}

private val KEY_ICONS: Map<String, ImageVector> = mapOf(
    "HOME" to Icons.Outlined.Home,
    "BACK" to Icons.AutoMirrored.Outlined.ArrowBack,
    "POWER" to Icons.Outlined.PowerSettingsNew,
    "VOLUME_UP" to Icons.AutoMirrored.Outlined.VolumeUp,
    "VOLUME_DOWN" to Icons.AutoMirrored.Outlined.VolumeDown,
)

private val CONTROL_BAR_HEIGHT = 30.dp
private val CONTROL_TEXT_ROW_HEIGHT = 34.dp
private val CONTROL_BAR_SIDE_DP = 8.dp
private const val CONTROL_BAR_RESERVED_DP = 60f

/**
 * The bar under the picture, in the mirror's dark style: one button per declared key (an icon for HOME, BACK, POWER and the volume
 * keys, a text chip for the rest) with the keys that do not fit behind a "⋯" menu, a text row when the script takes text, a busy light
 * while actions are queued, and the newest failure in small red text. [reclaimFocus] hands keyboard focus back to the log view after a
 * click or a dismissed menu, because a clicked control keeps focus and the view's own key handler would stop receiving keys.
 */
@Composable
internal fun StreamControlBar(
    control: StreamControlState,
    actions: StreamControlActions,
    reclaimFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val capabilities = control.capabilities
    Column(modifier.fillMaxWidth().testTag("stream-control-bar")) {
        if (capabilities != null) {
            ControlKeyRow(control, capabilities.keys, actions, reclaimFocus)
            if (capabilities.supports(ScriptControlAction.TEXT)) ControlTextRow(actions, reclaimFocus)
        } else {
            val message = when {
                control.describing -> "Control script: checking what it can do…"
                else -> "Control script: ${control.shownError ?: "unavailable"}"
            }
            AppText(
                message,
                color = if (control.describing) tc().ts else DANGER_RED,
                fontSize = 10.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("stream-control-describe"),
            )
        }
        control.shownLastError?.let {
            AppText(
                it,
                color = DANGER_RED,
                fontSize = 9.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp).testTag("stream-control-error"),
            )
        }
    }
}

@Composable
private fun ControlKeyRow(control: StreamControlState, keys: List<String>, actions: StreamControlActions, reclaimFocus: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(CONTROL_BAR_HEIGHT).background(MIRROR_CONTROL_BAR_BG).padding(horizontal = CONTROL_BAR_SIDE_DP)) {
        Row(Modifier.align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                val busy = control.busy
                Box(
                    Modifier.size(8.dp).background(if (busy) MIRROR_STATUS_PENDING else MIRROR_STATUS_LIVE, RoundedCornerShape(50))
                        .testTag(if (busy) "stream-control-busy" else "stream-control-ready"),
                )
            }
        }
        BoxWithConstraints(Modifier.align(Alignment.Center).padding(horizontal = 26.dp)) {
            val visible = visibleControlKeyCount(keys, maxWidth.value - CONTROL_BAR_RESERVED_DP)
            Row(horizontalArrangement = Arrangement.spacedBy(MIRROR_BAR_ICON_GAP), verticalAlignment = Alignment.CenterVertically) {
                keys.take(visible).forEach { key -> ControlKeyButton(key) { actions.key(key); reclaimFocus() } }
                if (visible < keys.size) ControlKeyOverflow(keys.drop(visible), actions, reclaimFocus)
            }
        }
    }
}

@Composable
private fun ControlKeyButton(key: String, onClick: () -> Unit) {
    Box(Modifier.testTag("stream-control-key-$key")) {
        val icon = KEY_ICONS[key]
        if (icon != null) MirrorControlBarButton(icon, "Send $key", enabled = true, onClick = onClick) else MirrorBarTextLink(key, onClick)
    }
}

@Composable
private fun ControlKeyOverflow(keys: List<String>, actions: StreamControlActions, reclaimFocus: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    Box {
        Box(Modifier.testTag("stream-control-more")) {
            MirrorControlBarButton(Icons.Outlined.MoreHoriz, "More keys", enabled = true, active = open) { open = !open }
        }
        if (open) {
            val dismiss = { open = false; reclaimFocus() }
            Popup(
                alignment = Alignment.TopEnd,
                offset = IntOffset(0, (CONTROL_BAR_HEIGHT.value * density).toInt()),
                onDismissRequest = dismiss,
                properties = PopupProperties(focusable = true),
            ) {
                val colors = tc()
                Column(
                    Modifier.width(150.dp).background(colors.p, RoundedCornerShape(7.dp)).border(1.dp, colors.br, RoundedCornerShape(7.dp))
                        .padding(vertical = 4.dp).testTag("stream-control-more-menu"),
                ) {
                    keys.forEach { key ->
                        AppText(
                            key,
                            fontSize = 11.sp,
                            modifier = Modifier.fillMaxWidth().clickable { actions.key(key); dismiss() }
                                .padding(horizontal = 12.dp, vertical = 5.dp).testTag("stream-control-more-key-$key"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlTextRow(actions: StreamControlActions, reclaimFocus: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val canSend = isValidControlText(text)
    val send = { if (canSend) { actions.text(text); reclaimFocus() } }
    Row(
        Modifier.fillMaxWidth().height(CONTROL_TEXT_ROW_HEIGHT).background(MIRROR_CONTROL_BAR_BG)
            .drawBehind { drawRect(MIRROR_CONTROL_BAR_TINT.copy(alpha = .12f), size = androidx.compose.ui.geometry.Size(size.width, 1.dp.toPx())) }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicTextField(
            value = text,
            onValueChange = { text = it },
            singleLine = true,
            textStyle = TextStyle(color = MIRROR_CONTROL_BAR_TINT, fontSize = 11.sp, fontFamily = LocalUiFontFamily.current),
            cursorBrush = SolidColor(MIRROR_CONTROL_BAR_TINT),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            modifier = Modifier.weight(1f).background(MIRROR_CONTROL_BAR_TINT.copy(alpha = .08f), CORNER_MD)
                .padding(horizontal = 8.dp, vertical = 5.dp).testTag("stream-control-text"),
            decorationBox = { inner ->
                if (text.isEmpty()) AppText("Text to send to the target", color = MIRROR_CONTROL_BAR_TINT.copy(alpha = .45f), fontSize = 11.sp)
                inner()
            },
        )
        Box(Modifier.testTag("stream-control-send")) { MirrorBarTextLink("Send", enabled = canSend, onClick = { send() }) }
    }
}
